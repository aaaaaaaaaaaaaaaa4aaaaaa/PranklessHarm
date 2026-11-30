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

/**
 * The scripted, deterministic 120 s timeline (milliseconds since "Run Calibration").
 * Front-loaded so the chaos arrives quickly.
 *
 *  0–6 s    CLEAN      real telemetry calibration UI (quick hook)
 *  6–16 s   CREEP      sparse edge warnings, faint whine, light smear
 *  16–34 s  BREAK1     display breakdown #1 (cracks, stuck blocks, streaks, pop-up pile-up)
 *  34–38 s  CALM1      false calm #1 ("DIAGNOSTIC_OK")
 *  38–66 s  CHAOS      heavy pop-up pile-up + full sensor/audio/brightness chaos
 *  66–68 s  SHUTDOWN   "critical thermal shutdown" + dying-CRT collapse
 *  68–90 s  RECOVERY   fake "No command." recovery, flickers and loops once
 *  90–94 s  CALM2      false calm #2 (dim reset illusion)
 *  94–100 s SURGE      final surge
 *  100–128 s MAZE      "trace the path" maze mini-game (drag to the exit; wall = death)
 *  128–129.6 s JUMPSCARE  drawn glitch-face + scream (only reached on death / timeout)
 *  129.6–133.2 s REBOOT   fake "Starting Android…" reboot animation
 *  133.2 s  REVEAL
 *
 * Winning the maze skips the jumpscare and goes straight to the reboot, then the reveal.
 */
object Timeline {
    const val CREEP_START = 6_000L
    const val BREAK1_START = 16_000L
    const val CALM1_START = 34_000L
    const val CHAOS_START = 38_000L
    const val DIALOG_AT = 46_000L
    const val SHUTDOWN_START = 66_000L
    const val RECOVERY_START = 68_000L
    const val GLITCH_LOOP_START = 82_000L
    const val GLITCH_LOOP_END = 83_200L
    const val CALM2_START = 90_000L
    const val SURGE_START = 94_000L
    const val MAZE_START = 100_000L
    const val JUMPSCARE_START = 128_000L
    const val REBOOT_START = 129_600L
    const val REVEAL_AT = 133_200L

    const val RECOVERY_BLACK_MS = 600L
    const val RECOVERY_FLICKER_PERIOD_MS = 2_300L
    const val RECOVERY_FLICKER_MS = 140L
    const val GLITCH_FLASH_MS = 160L
    const val GLITCH_BLACK_MS = 120L
    const val FADE_OUT_MS = 500L

    const val PHASE_CLEAN = 0
    const val PHASE_CREEP = 1
    const val PHASE_BREAK1 = 2
    const val PHASE_CALM1 = 3
    const val PHASE_CHAOS = 4
    const val PHASE_SHUTDOWN = 5
    const val PHASE_RECOVERY = 6
    const val PHASE_CALM2 = 7
    const val PHASE_SURGE = 8
    const val PHASE_MAZE = 9
    const val PHASE_JUMPSCARE = 10
    const val PHASE_REBOOT = 11
    const val PHASE_REVEAL = 12

    fun phaseAt(t: Long): Int = when {
        t < CREEP_START -> PHASE_CLEAN
        t < BREAK1_START -> PHASE_CREEP
        t < CALM1_START -> PHASE_BREAK1
        t < CHAOS_START -> PHASE_CALM1
        t < SHUTDOWN_START -> PHASE_CHAOS
        t < RECOVERY_START -> PHASE_SHUTDOWN
        t < CALM2_START -> PHASE_RECOVERY
        t < SURGE_START -> PHASE_CALM2
        t < MAZE_START -> PHASE_SURGE
        t < JUMPSCARE_START -> PHASE_MAZE
        t < REBOOT_START -> PHASE_JUMPSCARE
        t < REVEAL_AT -> PHASE_REBOOT
        else -> PHASE_REVEAL
    }

    /** Phases driven by the sliced "glitch" compositor and breakdown overlay. */
    fun isChaosLike(phase: Int): Boolean =
        phase == PHASE_BREAK1 || phase == PHASE_CHAOS || phase == PHASE_SHUTDOWN || phase == PHASE_SURGE

    /** Phases where crash pop-ups accumulate (false calms clear them). */
    fun allowsPopups(phase: Int): Boolean =
        phase == PHASE_BREAK1 || phase == PHASE_CHAOS || phase == PHASE_SURGE

    fun fraction(t: Long, start: Long, end: Long): Float =
        ((t - start).toFloat() / (end - start).toFloat()).coerceIn(0f, 1f)

    /**
     * Index of the "No command." flicker active at [t], or -1. Shared by the renderer (tear bands),
     * the activity (backlight flicker) and the haptics (recovery thud) so they stay in sync.
     */
    fun recoveryFlickerCycle(t: Long): Long {
        if (t < RECOVERY_START || t >= CALM2_START - FADE_OUT_MS) return -1L
        if (t >= GLITCH_LOOP_START && t < GLITCH_LOOP_END) return -1L
        val local = t - RECOVERY_START
        if (local <= RECOVERY_BLACK_MS) return -1L
        return if (local % RECOVERY_FLICKER_PERIOD_MS < RECOVERY_FLICKER_MS) local / RECOVERY_FLICKER_PERIOD_MS else -1L
    }
}

class MainActivity : AppCompatActivity(), ChaosCanvasView.Listener {

    private enum class Screen { SETUP, RUNNING, REVEAL }

    private enum class EndReason(val label: String) {
        TIMER("auto-reveal timer"),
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
    private var shakeSurges = 0
    private var dialogChoice: String? = null
    private var mazeResolved = false
    private var mazeWon = false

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
    private var lastShakeSurgeAt = 0L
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

    /** Hard real-time guarantee: the reveal happens 150 s after start no matter what. */
    private val failsafeRevealRunnable = Runnable {
        if (screen == Screen.RUNNING) showReveal(EndReason.TIMER)
    }

    /** After a fake-dialog button: fast-forward into the thermal-shutdown collapse. */
    private val accelerateRunnable = Runnable {
        if (screen != Screen.RUNNING) return@Runnable
        val t = elapsed()
        if (t < Timeline.SHUTDOWN_START) timeShiftMs += Timeline.SHUTDOWN_START - t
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
        shakeSurges = 0
        dialogChoice = null
        mazeResolved = false
        mazeWon = false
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
            onPhaseChanged(phase)
            currentPhase = phase
        }
        if (t >= Timeline.REVEAL_AT) {
            showReveal(EndReason.TIMER)
            return
        }
        updateRecoveryThuds(t)
        updateBrightness(t, now, phase)
    }

    private fun onPhaseChanged(phase: Int) {
        // Back is intercepted across every chaotic/recovery phase (not the clean intro).
        backCallback.isEnabled = phase in Timeline.PHASE_CREEP..Timeline.PHASE_REBOOT
        when (phase) {
            Timeline.PHASE_SHUTDOWN -> {
                // Thermal-kill: hard crash jolt as the picture starts to collapse.
                engine.staticSnap()
                engine.recoveryThud()
            }
            Timeline.PHASE_JUMPSCARE -> engine.jumpscare()
            else -> Unit
        }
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
            add("Shake surges:     $shakeSurges")
            add("Sensor blackouts: $proximityBlackouts")
            add("Fake dialog tap:  ${dialogChoice ?: "none"}")
            add("Maze:             ${if (!mazeResolved) "not reached" else if (mazeWon) "solved" else "hit a wall"}")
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

    override fun onMazeOutcome(win: Boolean) {
        if (screen != Screen.RUNNING || mazeResolved) return
        mazeResolved = true
        mazeWon = win
        // Win → straight to the fake reboot; lose → jumpscare first, then reboot.
        val target = if (win) Timeline.REBOOT_START else Timeline.JUMPSCARE_START
        val t = elapsed()
        if (t < target) timeShiftMs += target - t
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

    private fun updateRecoveryThuds(t: Long) {
        if (t < Timeline.RECOVERY_START || t >= Timeline.CALM2_START) return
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

    private fun updateBrightness(t: Long, now: Long, phase: Int) {
        var target = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE

        if ((phase == Timeline.PHASE_BREAK1 || phase == Timeline.PHASE_CHAOS || phase == Timeline.PHASE_SURGE) &&
            engine.audioLevel > BRIGHTNESS_AUDIO_THRESHOLD
        ) {
            startBrightnessSpike(now, 70L, 60L, BRIGHTNESS_LOW, force = false)
        }

        val sinceSpike = now - spikeStartAt
        if (spikeStartAt > 0L && sinceSpike < spikeLowMs) {
            target = spikeLowValue
        } else if (spikeStartAt > 0L && sinceSpike < spikeLowMs + spikeHighMs) {
            target = BRIGHTNESS_HIGH
        } else if (phase == Timeline.PHASE_SHUTDOWN) {
            val local = t - Timeline.SHUTDOWN_START
            val collapseStart = (Timeline.RECOVERY_START - Timeline.SHUTDOWN_START) - COLLAPSE_MS
            target = if (local < collapseStart) {
                if ((t / 90L) % 2L == 0L) BRIGHTNESS_HIGH else BRIGHTNESS_LOW // red strobe
            } else {
                val k = (local - collapseStart).toFloat() / COLLAPSE_MS
                if (k > 0.85f) BRIGHTNESS_DEEP_LOW else BRIGHTNESS_HIGH // bright collapse → snap dark
            }
        } else if (phase == Timeline.PHASE_RECOVERY) {
            val g = t - Timeline.GLITCH_LOOP_START
            target = when {
                g in 0L until Timeline.GLITCH_FLASH_MS -> BRIGHTNESS_HIGH
                g in Timeline.GLITCH_FLASH_MS until Timeline.GLITCH_FLASH_MS + Timeline.GLITCH_BLACK_MS -> BRIGHTNESS_LOW
                Timeline.recoveryFlickerCycle(t) >= 0L ->
                    if ((t / RECOVERY_FLICKER_STEP_MS) % 2L == 0L) BRIGHTNESS_LOW else BRIGHTNESS_HIGH
                else -> WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            }
        } else if (phase == Timeline.PHASE_JUMPSCARE) {
            // Hard strobe for the scare.
            target = if ((t / 40L) % 2L == 0L) BRIGHTNESS_HIGH else BRIGHTNESS_DEEP_LOW
        } else if (phase == Timeline.PHASE_REBOOT) {
            // Screen "off" then a dim boot.
            val local = t - Timeline.REBOOT_START
            target = if (local < 500L) BRIGHTNESS_DEEP_LOW else BRIGHTNESS_LOW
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
        lastShakeSurgeAt = 0L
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

        // Shake surge: spawn a pop-up + slice boost, with a cooldown.
        val now = SystemClock.uptimeMillis()
        if (shakeLevel > SHAKE_SURGE_THRESHOLD &&
            now - lastShakeSurgeAt > SHAKE_SURGE_COOLDOWN_MS &&
            currentPhase in Timeline.PHASE_BREAK1..Timeline.PHASE_SURGE
        ) {
            lastShakeSurgeAt = now
            shakeSurges++
            chaosView.onShake(shakeLevel)
            engine.snap()
        }

        if (!hasBaseline) return
        val g = SensorManager.GRAVITY_EARTH
        val tiltX = -(gravity[0] - baseline[0]) / g * TILT_GAIN
        val tiltY = ((gravity[2] - baseline[2]) - (gravity[1] - baseline[1])) / g * TILT_GAIN * 0.5f
        chaosView.setMotion(tiltX, tiltY, shakeLevel)
    }

    private fun onProximity(distance: Float, maxRange: Float) {
        val near = maxRange > 0f && distance < min(maxRange, PROXIMITY_NEAR_CM)
        val previous = proximityNear
        proximityNear = near
        if (previous != false || !near) return
        if (currentPhase !in Timeline.PHASE_CREEP..Timeline.PHASE_SURGE) return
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
        const val COLLAPSE_MS = 900L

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
        const val SHAKE_SURGE_THRESHOLD = 0.9f
        const val SHAKE_SURGE_COOLDOWN_MS = 900L

        const val PROXIMITY_NEAR_CM = 5f
        const val PROXIMITY_COOLDOWN_MS = 1500L
        const val PROXIMITY_BLACKOUT_MS = 450L
    }
}
