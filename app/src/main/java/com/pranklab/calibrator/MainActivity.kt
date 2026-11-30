package com.pranklab.calibrator

import android.Manifest
import android.app.ActivityManager
import android.content.pm.PackageManager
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

/** The scripted, deterministic timeline (milliseconds since "Run Calibration"). */
object Timeline {
    const val CREEP_START = 4_000L
    const val CHAOS_START = 10_000L
    const val DIALOG_AT = 15_000L
    const val RECOVERY_START = 19_000L
    const val GLITCH_LOOP_START = 25_000L
    const val GLITCH_LOOP_END = 25_900L
    const val REVEAL_AT = 28_000L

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
    private var dialogChoice: String? = null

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
        dialogChoice = null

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

        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.removeCallbacks(failsafeRevealRunnable)
        mainHandler.post(tickRunnable)
        mainHandler.postDelayed(failsafeRevealRunnable, Timeline.REVEAL_AT)
    }

    private fun onTick() {
        val t = elapsed()
        engine.timelineMs = t
        val phase = Timeline.phaseAt(t)
        if (phase != currentPhase) {
            currentPhase = phase
            // Back is intercepted only during phases 1–3.
            backCallback.isEnabled = phase in Timeline.PHASE_CREEP..Timeline.PHASE_RECOVERY
        }
        if (t >= Timeline.REVEAL_AT) showReveal(EndReason.TIMER)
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
            add("Fake dialog tap:  ${dialogChoice ?: "none"}")
            add("Network / files:  never used")
        }
        revealStats.text = lines.joinToString("\n")
    }

    /** Stops every loop and restores the system UI. Idempotent. */
    private fun haltEverything() {
        mainHandler.removeCallbacks(tickRunnable)
        mainHandler.removeCallbacks(failsafeRevealRunnable)
        mainHandler.removeCallbacks(accelerateRunnable)
        if (::engine.isInitialized) engine.stopAll()
        if (::chaosView.isInitialized) chaosView.stop()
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
        mainHandler.removeCallbacks(accelerateRunnable)
        mainHandler.postDelayed(accelerateRunnable, ACCELERATE_DELAY_MS)
    }

    override fun onDragTear(intensity: Float) {
        if (screen == Screen.RUNNING) engine.dragTick(intensity)
    }

    private fun onBackIntercepted() {
        if (screen != Screen.RUNNING) return
        backIntercepts++
        chaosView.triggerBackTear()
        engine.thud()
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
        const val TICK_MS = 50L
        const val ACCELERATE_DELAY_MS = 320L
    }
}
