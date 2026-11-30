package com.pranklab.calibrator

import android.Manifest
import android.app.ActivityManager
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** The scripted, deterministic timeline (milliseconds since "Run Calibration"). */
object Timeline {
    const val CREEP_START = 4_000L
    const val CHAOS_START = 10_000L
    const val DIALOG_AT = 15_000L
    const val RECOVERY_START = 19_000L
    const val GLITCH_LOOP_START = 25_000L
    const val GLITCH_LOOP_END = 25_900L
    const val REVEAL_AT = 28_000L

    /** Black gap before "No command." first appears. */
    const val RECOVERY_BLACK_MS = 500L

    /** "No command." flickers: [RECOVERY_FLICKER_MS] long, every [RECOVERY_FLICKER_PERIOD_MS]. */
    const val RECOVERY_FLICKER_PERIOD_MS = 2_300L
    const val RECOVERY_FLICKER_MS = 140L

    /** White flash at the start of the glitch loop, then a short black gap. */
    const val GLITCH_FLASH_MS = 160L
    const val GLITCH_BLACK_MS = 120L

    /** Fade to black before the reveal. */
    const val FADE_OUT_MS = 450L

    const val PHASE_SETUP = 0
    const val PHASE_CREEP = 1
    const val PHASE_CHAOS = 2
    const val PHASE_RECOVERY = 3
    const val PHASE_REVEAL = 4

    fun phaseAt(t: Long): Int = when {
        t < CREEP_START -> PHASE_SETUP
        t < CHAOS_START -> PHASE_CREEP
        t < RECOVERY_START -> PHASE_CHAOS
        t < REVEAL_AT -> PHASE_RECOVERY
        else -> PHASE_REVEAL
    }

    /** Linear progress of [t] through [start, end), clamped to 0..1. */
    fun fraction(t: Long, start: Long, end: Long): Float =
        ((t - start).toFloat() / (end - start).toFloat()).coerceIn(0f, 1f)

    /**
     * Index of the "No command." flicker active at [t], or -1. Shared by the renderer (tear bands),
     * the activity (backlight flicker) and the haptics (recovery thud) so they stay in sync.
     */
    fun recoveryFlickerCycle(t: Long): Long {
        if (t < RECOVERY_START || t >= REVEAL_AT - FADE_OUT_MS) return -1L
        if (t >= GLITCH_LOOP_START && t < GLITCH_LOOP_END) return -1L
        val local = t - RECOVERY_START
        if (local <= RECOVERY_BLACK_MS) return -1L
        return if (local % RECOVERY_FLICKER_PERIOD_MS < RECOVERY_FLICKER_MS) local / RECOVERY_FLICKER_PERIOD_MS else -1L
    }
}

class MainActivity : AppCompatActivity(), ChaosCanvasView.Listener {

    private enum class Screen { SETUP, RUNNING, REVEAL }

    private enum class EndReason(val label: String) {
        TIMER("28 s auto-reveal timer"),
        ESCAPE("hidden 4-tap escape"),
        LEFT_APP("app was left mid-run")
    }

    private lateinit var telemetry: TelemetryProvider
    private lateinit var engine: HapticAndAudioEngine

    private lateinit var setupPanel: View
    private lateinit var revealPanel: View
    private lateinit var chaosView: ChaosCanvasView
    private lateinit var torchCheck: CheckBox
    private lateinit var revealStats: TextView
    private lateinit var valueDevice: TextView
    private lateinit var valueAndroid: TextView
    private lateinit var valueHardware: TextView
    private lateinit var valueRam: TextView
    private lateinit var valueBattery: TextView
    private lateinit var valueDisplay: TextView

    private val mainHandler = Handler(Looper.getMainLooper())

    private var screen = Screen.SETUP
    private var runStartUptime = 0L
    private var timeShiftMs = 0L
    private var currentPhase = -1
    private var lockTaskRequested = false
    private var backIntercepts = 0
    private var proximityBlackouts = 0
    private var dialogChoice: String? = null

    // ---- recovery thud bookkeeping ----
    private var lastFlickerCycle = -1L
    private var appearThudDone = false
    private var glitchThudDone = false

    // ---- backlight flicker ----
    private var appliedBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
    private var spikeStartAt = 0L
    private var spikeLowMs = 0L
    private var spikeHighMs = 0L
    private var spikeLowValue = BRIGHTNESS_LOW
    private var nextSpikeAllowedAt = 0L

    // ---- sensors ----
    private var sensorManager: SensorManager? = null
    private var accelerometer: Sensor? = null
    private var proximity: Sensor? = null
    private var sensorsRegistered = false
    private val gravity = FloatArray(3)
    private val baseline = FloatArray(3)
    private var accelSamples = 0
    private var hasBaseline = false
    private var shakeLevel = 0f
    private var proximityNear: Boolean? = null
    private var lastProximityBlackoutAt = 0L

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            if (screen != Screen.RUNNING) return
            when (event.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> onAccelerometer(event.values)
                Sensor.TYPE_PROXIMITY -> onProximity(event.values[0], event.sensor.maximumRange)
            }
        }

        override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) = Unit
    }

    private val backCallback = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            onBackIntercepted()
        }
    }

    private val cameraPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            torchCheck.isChecked = granted
            if (!granted) Toast.makeText(this, R.string.torch_denied, Toast.LENGTH_SHORT).show()
        }

    private val tickRunnable = object : Runnable {
        override fun run() {
            if (screen != Screen.RUNNING) return
            onTick()
            if (screen == Screen.RUNNING) mainHandler.postDelayed(this, TICK_MS)
        }
    }

    /** Hard real-time guarantee: the reveal happens 28 s after start no matter what. */
    private val failsafeRevealRunnable = Runnable {
        if (screen == Screen.RUNNING) showReveal(EndReason.TIMER)
    }

    /** After a fake-dialog button: fast-forward straight into the recovery bootloop. */
    private val accelerateRunnable = Runnable {
        if (screen != Screen.RUNNING) return@Runnable
        val t = elapsed()
        if (t < Timeline.RECOVERY_START) timeShiftMs += Timeline.RECOVERY_START - t
    }

    // ==========================================================================================
    // Lifecycle
    // ==========================================================================================

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        telemetry = TelemetryProvider(this)
        engine = HapticAndAudioEngine(this)

        sensorManager = getSystemService(SensorManager::class.java)
        accelerometer = sensorManager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        proximity = sensorManager?.getDefaultSensor(Sensor.TYPE_PROXIMITY)

        setupPanel = findViewById(R.id.setupPanel)
        revealPanel = findViewById(R.id.revealPanel)
        chaosView = findViewById(R.id.chaosView)
        torchCheck = findViewById(R.id.torchCheck)
        revealStats = findViewById(R.id.revealStats)
        valueDevice = findViewById(R.id.valueDevice)
        valueAndroid = findViewById(R.id.valueAndroid)
        valueHardware = findViewById(R.id.valueHardware)
        valueRam = findViewById(R.id.valueRam)
        valueBattery = findViewById(R.id.valueBattery)
        valueDisplay = findViewById(R.id.valueDisplay)

        chaosView.listener = this
        chaosView.clock = { elapsed() }
        chaosView.audioLevel = { engine.audioLevel }

        onBackPressedDispatcher.addCallback(this, backCallback)

        if (!engine.hasTorch) {
            torchCheck.visibility = View.GONE
        } else {
            torchCheck.isChecked = false
            torchCheck.setOnCheckedChangeListener { _, checked ->
                if (checked && !hasCameraPermission()) {
                    cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
                }
            }
        }

        findViewById<Button>(R.id.runButton).setOnClickListener { startRun() }
        findViewById<Button>(R.id.runAgainButton).setOnClickListener { startRun() }
        findViewById<Button>(R.id.exitButton).setOnClickListener { finishAndRemoveTask() }

        showSetup()
    }

    override fun onResume() {
        super.onResume()
        if (screen == Screen.SETUP) refreshTelemetry()
    }

    override fun onPause() {
        // Leaving mid-run (Home, Recents, screen off): stop everything at once, land on the reveal.
        if (screen == Screen.RUNNING) showReveal(EndReason.LEFT_APP)
        unregisterSensors()
        resetBrightness()
        super.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && screen == Screen.RUNNING) enterImmersive()
    }

    override fun onDestroy() {
        haltEverything()
        mainHandler.removeCallbacksAndMessages(null)
        chaosView.listener = null
        engine.release()
        super.onDestroy()
    }

    // ==========================================================================================
    // State machine
    // ==========================================================================================

    private fun showSetup() {
        screen = Screen.SETUP
        setupPanel.visibility = View.VISIBLE
        chaosView.visibility = View.GONE
        revealPanel.visibility = View.GONE
        backCallback.isEnabled = false
        refreshTelemetry()
    }

    private fun startRun() {
        if (screen == Screen.RUNNING) return
        val snapshot = telemetry.snapshot()
        chaosView.configure(snapshot)

        screen = Screen.RUNNING
        runStartUptime = SystemClock.uptimeMillis()
        timeShiftMs = 0L
        currentPhase = -1
        backIntercepts = 0
        proximityBlackouts = 0
        dialogChoice = null
        lastFlickerCycle = -1L
        appearThudDone = false
        glitchThudDone = false
        spikeStartAt = 0L
        nextSpikeAllowedAt = 0L

        setupPanel.visibility = View.GONE
        revealPanel.visibility = View.GONE
        chaosView.visibility = View.VISIBLE

        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enterImmersive()
        tryStartLockTask()

        engine.torchEnabled = torchCheck.visibility == View.VISIBLE && torchCheck.isChecked && hasCameraPermission()
        engine.timelineMs = 0L
        engine.start()
        chaosView.start()
        registerSensors()

        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.removeCallbacks(failsafeRevealRunnable)
        mainHandler.post(tickRunnable)
        mainHandler.postDelayed(failsafeRevealRunnable, Timeline.REVEAL_AT)
    }

    private fun onTick() {
        val t = elapsed()
        val now = SystemClock.uptimeMillis()
        engine.timelineMs = t
        val phase = Timeline.phaseAt(t)
        if (phase != currentPhase) {
            currentPhase = phase
            // Back is intercepted only during phases 1–3.
            backCallback.isEnabled = phase in Timeline.PHASE_CREEP..Timeline.PHASE_RECOVERY
        }
        if (t >= Timeline.REVEAL_AT) {
            showReveal(EndReason.TIMER)
            return
        }
        updateRecoveryThuds(t)
        updateBrightness(t, now, phase)
    }

    private fun showReveal(reason: EndReason) {
        if (screen == Screen.REVEAL) return
        val ranForMs = SystemClock.uptimeMillis() - runStartUptime
        haltEverything()
        screen = Screen.REVEAL

        setupPanel.visibility = View.GONE
        chaosView.visibility = View.GONE
        revealPanel.visibility = View.VISIBLE

        val lines = buildList {
            add(String.format(Locale.US, "Ran for:          %.1f s", ranForMs / 1000f))
            add("Ended by:         ${reason.label}")
            add("Back intercepts:  $backIntercepts")
            add("Sensor blackouts: $proximityBlackouts")
            add("Fake dialog tap:  ${dialogChoice ?: "none"}")
            add("Network / files:  never used")
        }
        revealStats.text = lines.joinToString("\n")
    }

    /**
     * Stops every loop and restores the system: audio, vibration, torch, lock task, sensors,
     * brightness, system bars and keep-screen-on. Idempotent.
     */
    private fun haltEverything() {
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.removeCallbacks(failsafeRevealRunnable)
        mainHandler.removeCallbacks(accelerateRunnable)
        if (::engine.isInitialized) engine.stopAll()
        if (::chaosView.isInitialized) chaosView.stop()
        unregisterSensors()
        resetBrightness()
        backCallback.isEnabled = false
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        stopLockTaskSafely()
        exitImmersive()
    }

    private fun elapsed(): Long =
        if (screen == Screen.RUNNING) SystemClock.uptimeMillis() - runStartUptime + timeShiftMs else 0L

    // ==========================================================================================
    // ChaosCanvasView.Listener
    // ==========================================================================================

    override fun onEscapeGesture() {
        if (screen == Screen.RUNNING) showReveal(EndReason.ESCAPE)
    }

    override fun onSystemDialogButton(closeApp: Boolean) {
        if (screen != Screen.RUNNING) return
        dialogChoice = if (closeApp) "Close app" else "Wait"
        engine.snap()
        startBrightnessSpike(SystemClock.uptimeMillis(), 90L, 70L, BRIGHTNESS_LOW, force = true)
        mainHandler.removeCallbacks(accelerateRunnable)
        mainHandler.postDelayed(accelerateRunnable, ACCELERATE_DELAY_MS)
    }

    override fun onDragFriction(speed: Float) {
        if (screen == Screen.RUNNING) engine.frictionTick(speed)
    }

    override fun onHeavyTear() {
        if (screen == Screen.RUNNING) engine.surge()
    }

    private fun onBackIntercepted() {
        if (screen != Screen.RUNNING) return
        backIntercepts++
        chaosView.triggerBackTear()
        engine.backSurge()
        startBrightnessSpike(SystemClock.uptimeMillis(), 80L, 60L, BRIGHTNESS_LOW, force = false)
    }

    // ==========================================================================================
    // Recovery thuds
    // ==========================================================================================

    /** Heavy double-thump each time the "No command." screen flickers or glitches. */
    private fun updateRecoveryThuds(t: Long) {
        if (t < Timeline.RECOVERY_START) return
        if (!appearThudDone && t >= Timeline.RECOVERY_START + Timeline.RECOVERY_BLACK_MS) {
            appearThudDone = true
            engine.recoveryThud()
        }
        if (!glitchThudDone && t >= Timeline.GLITCH_LOOP_START) {
            glitchThudDone = true
            engine.recoveryThud()
        }
        val cycle = Timeline.recoveryFlickerCycle(t)
        if (cycle >= 0L && cycle != lastFlickerCycle) engine.recoveryThud()
        lastFlickerCycle = cycle
    }

    // ==========================================================================================
    // Backlight "voltage" flicker
    // ==========================================================================================

    /**
     * Drives window brightness from the timeline. Flickers are brief (≈130–200 ms) and spaced at
     * least [SPIKE_MIN_GAP_MS] apart; outside a flicker the override is released to the system.
     */
    private fun updateBrightness(t: Long, now: Long, phase: Int) {
        var target = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

        if (phase == Timeline.PHASE_CHAOS && engine.audioLevel > BRIGHTNESS_AUDIO_THRESHOLD) {
            startBrightnessSpike(now, 70L, 60L, BRIGHTNESS_LOW, force = false)
        }

        val sinceSpike = now - spikeStartAt
        if (spikeStartAt > 0L && sinceSpike < spikeLowMs) {
            target = spikeLowValue
        } else if (spikeStartAt > 0L && sinceSpike < spikeLowMs + spikeHighMs) {
            target = BRIGHTNESS_HIGH
        } else if (phase == Timeline.PHASE_RECOVERY) {
            val g = t - Timeline.GLITCH_LOOP_START
            target = when {
                g in 0L until Timeline.GLITCH_FLASH_MS -> BRIGHTNESS_HIGH
                g in Timeline.GLITCH_FLASH_MS until Timeline.GLITCH_FLASH_MS + Timeline.GLITCH_BLACK_MS -> BRIGHTNESS_LOW
                Timeline.recoveryFlickerCycle(t) >= 0L ->
                    if ((t / RECOVERY_FLICKER_STEP_MS) % 2L == 0L) BRIGHTNESS_LOW else BRIGHTNESS_HIGH
                else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        }
        setWindowBrightness(target)
    }

    private fun startBrightnessSpike(now: Long, lowMs: Long, highMs: Long, lowValue: Float, force: Boolean) {
        if (screen != Screen.RUNNING) return
        if (!force && now < nextSpikeAllowedAt) return
        spikeStartAt = now
        spikeLowMs = lowMs
        spikeHighMs = highMs
        spikeLowValue = lowValue
        nextSpikeAllowedAt = now + lowMs + highMs + SPIKE_MIN_GAP_MS
        setWindowBrightness(lowValue)
    }

    private fun setWindowBrightness(value: Float) {
        if (value == appliedBrightness) return
        appliedBrightness = value
        window.attributes = window.attributes.apply { screenBrightness = value }
    }

    private fun resetBrightness() {
        spikeStartAt = 0L
        appliedBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = window.attributes.apply {
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
    }

    // ==========================================================================================
    // Sensors
    // ==========================================================================================

    private fun registerSensors() {
        val sm = sensorManager ?: return
        if (sensorsRegistered) return
        accelSamples = 0
        hasBaseline = false
        shakeLevel = 0f
        proximityNear = null
        lastProximityBlackoutAt = 0L
        accelerometer?.let { sm.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_GAME) }
        proximity?.let { sm.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_NORMAL) }
        sensorsRegistered = true
    }

    private fun unregisterSensors() {
        sensorManager?.unregisterListener(sensorListener)
        sensorsRegistered = false
    }

    /**
     * Low-pass gravity → tilt relative to the pose at the start of the run; high-pass residue →
     * shake energy. Both are handed to the renderer.
     */
    private fun onAccelerometer(v: FloatArray) {
        if (accelSamples == 0) {
            gravity[0] = v[0]
            gravity[1] = v[1]
            gravity[2] = v[2]
        } else {
            for (i in 0..2) gravity[i] = gravity[i] * GRAVITY_ALPHA + v[i] * (1f - GRAVITY_ALPHA)
        }
        accelSamples++
        if (!hasBaseline && accelSamples >= BASELINE_SAMPLES) {
            gravity.copyInto(baseline)
            hasBaseline = true
        }

        val lx = v[0] - gravity[0]
        val ly = v[1] - gravity[1]
        val lz = v[2] - gravity[2]
        val linear = sqrt(lx * lx + ly * ly + lz * lz) / SensorManager.GRAVITY_EARTH
        shakeLevel = max(linear, shakeLevel * SHAKE_DECAY)

        if (!hasBaseline) return
        val g = SensorManager.GRAVITY_EARTH
        // Right edge dipping down reads as negative x on the accelerometer.
        val tiltX = -(gravity[0] - baseline[0]) / g * TILT_GAIN
        // Top tipping away: y falls while z rises.
        val tiltY = ((gravity[2] - baseline[2]) - (gravity[1] - baseline[1])) / g * TILT_GAIN * 0.5f
        chaosView.setMotion(tiltX, tiltY, shakeLevel)
    }

    /** Covering the proximity sensor (far → near) causes a momentary blackout + static snap. */
    private fun onProximity(distance: Float, maxRange: Float) {
        val near = maxRange > 0f && distance < min(maxRange, PROXIMITY_NEAR_CM)
        val previous = proximityNear
        proximityNear = near
        if (previous != false || !near) return // only on a far → near edge (never on the first reading)
        if (currentPhase !in Timeline.PHASE_CREEP..Timeline.PHASE_RECOVERY) return
        val now = SystemClock.uptimeMillis()
        if (now - lastProximityBlackoutAt < PROXIMITY_COOLDOWN_MS) return
        lastProximityBlackoutAt = now
        proximityBlackouts++
        chaosView.triggerBlackout(PROXIMITY_BLACKOUT_MS)
        engine.staticSnap()
        startBrightnessSpike(now, PROXIMITY_BLACKOUT_MS, 90L, BRIGHTNESS_DEEP_LOW, force = true)
    }

    // ==========================================================================================
    // System UI / lock task
    // ==========================================================================================

    private fun enterImmersive() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun exitImmersive() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
            }
        }
        WindowCompat.setDecorFitsSystemWindows(window, true)
        WindowCompat.getInsetsController(window, window.decorView)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    /**
     * Best-effort screen pinning. For a normal app Android shows its own "Pin app?" confirmation
     * (or ignores the request if pinning is disabled); the user can always decline or unpin.
     */
    private fun tryStartLockTask() {
        lockTaskRequested = try {
            startLockTask()
            true
        } catch (_: IllegalArgumentException) {
            false
        } catch (_: IllegalStateException) {
            false
        } catch (_: SecurityException) {
            false
        } catch (_: RuntimeException) {
            false
        }
    }

    private fun stopLockTaskSafely() {
        val activityManager = getSystemService(ActivityManager::class.java)
        val pinned = activityManager != null &&
            activityManager.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
        if (lockTaskRequested || pinned) {
            try {
                stopLockTask()
            } catch (_: RuntimeException) {
                // Not pinned or not allowed: nothing to undo.
            }
        }
        lockTaskRequested = false
    }

    // ==========================================================================================
    // Helpers
    // ==========================================================================================

    private fun refreshTelemetry() {
        val s = telemetry.snapshot()
        valueDevice.text = s.deviceLabel
        valueAndroid.text = s.androidLabel
        valueHardware.text = s.hardware.ifBlank { "unknown" }
        valueRam.text = s.ramLabel
        valueBattery.text = s.batteryLabel
        valueDisplay.text = s.displayLabel
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private companion object {
        const val TICK_MS = 30L
        const val ACCELERATE_DELAY_MS = 320L

        const val BRIGHTNESS_DEEP_LOW = 0.01f
        const val BRIGHTNESS_LOW = 0.12f
        const val BRIGHTNESS_HIGH = 1.0f
        const val BRIGHTNESS_AUDIO_THRESHOLD = 0.5f
        const val SPIKE_MIN_GAP_MS = 650L
        const val RECOVERY_FLICKER_STEP_MS = 45L

        const val GRAVITY_ALPHA = 0.85f
        const val BASELINE_SAMPLES = 8
        const val TILT_GAIN = 1.6f
        const val SHAKE_DECAY = 0.9f

        const val PROXIMITY_NEAR_CM = 5f
        const val PROXIMITY_COOLDOWN_MS = 1500L
        const val PROXIMITY_BLACKOUT_MS = 450L
    }
}
