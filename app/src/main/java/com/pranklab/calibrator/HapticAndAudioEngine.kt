package com.pranklab.calibrator

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin
import kotlin.random.Random

/**
 * Sound, vibration and (optional) flashlight effects for the calibration sequence.
 *
 * - Audio: a dedicated thread synthesises 16-bit PCM into a streaming [AudioTrack]
 *   (coil whine, static bursts, rumble, buffer-stutter buzz, plus one-shot snap/thud/scratch).
 * - Haptics + torch: a [HandlerThread] schedules [VibrationEffect] waveforms and LED pulses.
 *
 * Every effect follows [timelineMs], which the activity updates. [stopAll] silences everything
 * immediately and [release] tears down the threads.
 */
class HapticAndAudioEngine(context: Context) {

    private val appContext = context.applicationContext

    private val vibrator: Vibrator? = obtainVibrator()
    private val hasAmplitudeControl = vibrator?.hasAmplitudeControl() == true

    private val hapticThread = HandlerThread("calibrator-haptics").apply { start() }
    private val hapticHandler = Handler(hapticThread.looper)
    private val hapticRng = Random(0x4A11)

    private val cameraManager: CameraManager? = appContext.getSystemService(CameraManager::class.java)
    private val torchCameraId: String? = findTorchCamera()

    /** Current position in the scripted timeline, in milliseconds. Written by the UI thread. */
    @Volatile
    var timelineMs: Long = 0L

    /** User opted in to the LED pulse (the permission is re-checked before every pulse). */
    @Volatile
    var torchEnabled: Boolean = false

    val hasTorch: Boolean
        get() = torchCameraId != null

    @Volatile
    private var running = false

    @Volatile
    private var activeTrack: AudioTrack? = null
    private var audioThread: Thread? = null

    // One-shot audio requests, in samples. Written by any thread, consumed by the audio thread.
    private val snapRequest = AtomicInteger(0)
    private val thudRequest = AtomicInteger(0)
    private val scratchRequest = AtomicInteger(0)

    // Torch state (touched from the haptic thread and from stopAll()).
    @Volatile
    private var torchOn = false
    private var torchPulses = 0
    private var lastTorchPulseAt = 0L
    private var lastDragTickAt = 0L

    private val torchOffRunnable = Runnable { setTorch(false) }

    // ------------------------------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------------------------------

    fun start() {
        if (running) return
        running = true
        timelineMs = 0L
        snapRequest.set(0)
        thudRequest.set(0)
        scratchRequest.set(0)
        hapticHandler.post {
            torchPulses = 0
            lastTorchPulseAt = 0L
            lastDragTickAt = 0L
        }
        audioThread = Thread(::audioLoop, "calibrator-audio").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
        hapticHandler.post(hapticLoop)
    }

    /** Immediately silences audio, cancels vibration and switches the torch off. Safe to call repeatedly. */
    fun stopAll() {
        running = false
        hapticHandler.removeCallbacksAndMessages(null)
        try {
            vibrator?.cancel()
        } catch (_: RuntimeException) {
        }
        if (torchOn) setTorch(false)

        // Unblock a pending AudioTrack.write() so the audio thread notices running == false.
        activeTrack?.let { track ->
            try {
                track.pause()
                track.flush()
            } catch (_: IllegalStateException) {
            }
        }
        audioThread?.let { thread ->
            try {
                thread.join(AUDIO_JOIN_TIMEOUT_MS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        audioThread = null
    }

    fun release() {
        stopAll()
        hapticThread.quitSafely()
    }

    // ------------------------------------------------------------------------------------------
    // One-shot effects
    // ------------------------------------------------------------------------------------------

    /** Crisp tick while the user's finger tears the screen. Throttled. */
    fun dragTick(intensity: Float) {
        if (!running) return
        hapticHandler.post {
            val now = SystemClock.uptimeMillis()
            if (now - lastDragTickAt < DRAG_TICK_MIN_INTERVAL_MS) return@post
            lastDragTickAt = now
            val amp = (90 + 165 * intensity.coerceIn(0f, 1f)).toInt()
            vibrateWaveform(longArrayOf(0, 7), intArrayOf(0, amp))
        }
        scratchRequest.set((SAMPLE_RATE * 0.035f).toInt())
    }

    /** Heavy thud used when the Back gesture is intercepted. */
    fun thud() {
        if (!running) return
        hapticHandler.post {
            vibrateWaveform(longArrayOf(0, 45, 25, 20), intArrayOf(0, 255, 0, 140))
        }
        thudRequest.set((SAMPLE_RATE * 0.22f).toInt())
    }

    /** Sharp glitch snap (fake dialog buttons). */
    fun snap() {
        if (!running) return
        hapticHandler.post {
            vibrateWaveform(longArrayOf(0, 12, 18, 12, 18, 60), intArrayOf(0, 255, 0, 255, 0, 200))
        }
        snapRequest.set((SAMPLE_RATE * 0.16f).toInt())
    }

    // ------------------------------------------------------------------------------------------
    // Haptic / torch scheduler
    // ------------------------------------------------------------------------------------------

    private val hapticLoop: Runnable = object : Runnable {
        override fun run() {
            if (!running) return
            val t = timelineMs
            val delay: Long = when {
                t < Timeline.CREEP_START -> 200L

                t < Timeline.CHAOS_START -> {
                    // Tiny, spaced 10–20 ms ticks.
                    vibrateWaveform(longArrayOf(0, 10L + hapticRng.nextInt(11)), intArrayOf(0, 50))
                    1100L + hapticRng.nextInt(600)
                }

                t < Timeline.RECOVERY_START -> {
                    val p = Timeline.fraction(t, Timeline.CHAOS_START, Timeline.RECOVERY_START)
                    when (hapticRng.nextInt(3)) {
                        0 -> vibrateWaveform(
                            longArrayOf(0, 18, 40, 12, 60, 25),
                            intArrayOf(0, 200, 0, 140, 0, 255)
                        )
                        1 -> vibrateWaveform(
                            longArrayOf(0, 40L + (60 * p).toLong()),
                            intArrayOf(0, (110 + 145 * p).toInt())
                        )
                        else -> vibrateWaveform(
                            longArrayOf(0, 8, 22, 8, 22, 8, 22, 8),
                            intArrayOf(0, 255, 0, 230, 0, 210, 0, 180)
                        )
                    }
                    maybePulseTorch()
                    (700L - (480 * p).toLong()) + hapticRng.nextInt(180)
                }

                t < Timeline.REVEAL_AT -> {
                    if (t in Timeline.GLITCH_LOOP_START until Timeline.GLITCH_LOOP_END) {
                        vibrateWaveform(longArrayOf(0, 120, 30, 200), intArrayOf(0, 255, 0, 180))
                        420L
                    } else {
                        // Slow "heartbeat" while the fake recovery screen idles.
                        vibrateWaveform(longArrayOf(0, 30, 110, 45), intArrayOf(0, 90, 0, 60))
                        1400L
                    }
                }

                else -> return
            }
            hapticHandler.postDelayed(this, delay)
        }
    }

    private fun maybePulseTorch() {
        if (!torchEnabled || torchCameraId == null) return
        if (torchPulses >= MAX_TORCH_PULSES) return
        if (!hasCameraPermission()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastTorchPulseAt < TORCH_COOLDOWN_MS) return
        if (hapticRng.nextFloat() > 0.45f) return
        lastTorchPulseAt = now
        torchPulses++
        setTorch(true)
        hapticHandler.postDelayed(torchOffRunnable, TORCH_PULSE_MS)
    }

    private fun setTorch(on: Boolean) {
        val id = torchCameraId ?: return
        val manager = cameraManager ?: return
        try {
            manager.setTorchMode(id, on)
            torchOn = on
        } catch (_: CameraAccessException) {
            torchOn = false
        } catch (_: IllegalArgumentException) {
            torchOn = false
        } catch (_: SecurityException) {
            torchOn = false
        } catch (_: RuntimeException) {
            torchOn = false
        }
    }

    private fun hasCameraPermission(): Boolean =
        ContextCompat.checkSelfPermission(appContext, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED

    private fun findTorchCamera(): String? {
        val manager = cameraManager ?: return null
        return try {
            var fallback: String? = null
            for (id in manager.cameraIdList) {
                val chars = manager.getCameraCharacteristics(id)
                if (chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) != true) continue
                if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    return id
                }
                if (fallback == null) fallback = id
            }
            fallback
        } catch (_: CameraAccessException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    private fun vibrateWaveform(timings: LongArray, amplitudes: IntArray) {
        val v = vibrator ?: return
        if (!running) return
        try {
            val effect = if (hasAmplitudeControl) {
                VibrationEffect.createWaveform(timings, amplitudes, -1)
            } else {
                VibrationEffect.createWaveform(timings, -1)
            }
            v.vibrate(effect)
        } catch (_: RuntimeException) {
        }
    }

    private fun obtainVibrator(): Vibrator? {
        val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            appContext.getSystemService(VibratorManager::class.java)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        return if (v?.hasVibrator() == true) v else null
    }

    // ------------------------------------------------------------------------------------------
    // Audio synthesis
    // ------------------------------------------------------------------------------------------

    private class AudioTargets {
        var whine = 0f
        var whineHz = 12_000f
        var hum = 0f
        var static = 0f
        var burstRatePerSec = 0f
        var rumble = 0f
        var buzz = 0f
        var stutterProbability = 0f
    }

    private fun computeTargets(t: Long, out: AudioTargets) {
        out.whine = 0f
        out.whineHz = 12_000f
        out.hum = 0f
        out.static = 0f
        out.burstRatePerSec = 0f
        out.rumble = 0f
        out.buzz = 0f
        out.stutterProbability = 0f
        when {
            t < Timeline.CREEP_START -> Unit

            t < Timeline.CHAOS_START -> {
                val p = Timeline.fraction(t, Timeline.CREEP_START, Timeline.CHAOS_START)
                out.whine = 0.010f + 0.025f * p
                out.whineHz = 11_800f + 600f * p
                out.hum = 0.012f * p
            }

            t < Timeline.RECOVERY_START -> {
                val p = Timeline.fraction(t, Timeline.CHAOS_START, Timeline.RECOVERY_START)
                out.whine = 0.040f + 0.020f * p
                out.whineHz = 12_400f + 900f * p
                out.hum = 0.02f
                out.static = 0.10f + 0.28f * p
                out.burstRatePerSec = 1.5f + 9f * p
                out.rumble = 0.05f + 0.28f * p
                out.buzz = 0.15f + 0.35f * p
                out.stutterProbability = 0.01f + 0.10f * p
            }

            t < Timeline.REVEAL_AT -> {
                out.whine = 0.008f
                out.hum = 0.06f
                if (t in Timeline.GLITCH_LOOP_START until Timeline.GLITCH_LOOP_END) {
                    out.static = 0.40f
                    out.burstRatePerSec = 40f
                    out.buzz = 0.55f
                    out.stutterProbability = 0.5f
                    out.rumble = 0.2f
                }
            }
        }
    }

    private fun audioLoop() {
        val minBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
        )
        val track: AudioTrack = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_GAME)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(max(minBytes, FRAMES * 2 * 4))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (_: RuntimeException) {
            return
        }
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            return
        }
        activeTrack = track

        val rnd = Random(0xA0D10)
        val targets = AudioTargets()
        val out = ShortArray(FRAMES)
        val mix = FloatArray(FRAMES)
        val history = FloatArray(FRAMES)

        var whinePhase = 0.0
        var wobblePhase = 0.0
        var humPhase = 0.0
        var rumblePhase = 0.0
        var buzzPhase = 0.0
        var thudPhase = 0.0

        var whineLvl = 0f
        var humLvl = 0f
        var staticLvl = 0f
        var rumbleLvl = 0f
        var buzzLvl = 0f
        var rumbleNoise = 0f
        var lastScratchNoise = 0f

        var burstLeft = 0
        var burstGain = 0f
        var stutterBuffers = 0
        var stutterLen = 256

        var snapLeft = 0
        var snapTotal = 1
        var thudLeft = 0
        var thudTotal = 1
        var scratchLeft = 0
        var scratchTotal = 1

        try {
            track.play()
            while (running) {
                computeTargets(timelineMs, targets)
                whineLvl += (targets.whine - whineLvl) * LEVEL_SMOOTHING
                humLvl += (targets.hum - humLvl) * LEVEL_SMOOTHING
                staticLvl += (targets.static - staticLvl) * LEVEL_SMOOTHING
                rumbleLvl += (targets.rumble - rumbleLvl) * LEVEL_SMOOTHING
                buzzLvl += (targets.buzz - buzzLvl) * LEVEL_SMOOTHING

                // Plain locals (no lambdas) so the sample loop below never touches boxed captures.
                val newSnap = snapRequest.getAndSet(0)
                if (newSnap > 0) {
                    snapLeft = newSnap
                    snapTotal = newSnap
                }
                val newThud = thudRequest.getAndSet(0)
                if (newThud > 0) {
                    thudLeft = newThud
                    thudTotal = newThud
                    thudPhase = 0.0
                }
                val newScratch = scratchRequest.getAndSet(0)
                if (newScratch > 0) {
                    scratchLeft = newScratch
                    scratchTotal = newScratch
                }

                if (stutterBuffers > 0) {
                    stutterBuffers--
                } else if (rnd.nextFloat() < targets.stutterProbability) {
                    stutterBuffers = 2 + rnd.nextInt(5)
                    stutterLen = 180 + rnd.nextInt(560)
                }
                val stuttering = stutterBuffers > 0
                val burstChance = targets.burstRatePerSec / SAMPLE_RATE
                val whineBaseHz = targets.whineHz.toDouble()

                for (i in 0 until FRAMES) {
                    // Coil whine: high sine with a slow wobble.
                    wobblePhase += TWO_PI * 3.1 / SAMPLE_RATE
                    if (wobblePhase > TWO_PI) wobblePhase -= TWO_PI
                    val whineHz = whineBaseHz + 140.0 * sin(wobblePhase)
                    whinePhase += TWO_PI * whineHz / SAMPLE_RATE
                    if (whinePhase > TWO_PI) whinePhase -= TWO_PI
                    var s = (sin(whinePhase) * whineLvl).toFloat()

                    // Mains-like hum (50 Hz + 150 Hz harmonic).
                    humPhase += TWO_PI * 50.0 / SAMPLE_RATE
                    if (humPhase > TWO_PI) humPhase -= TWO_PI
                    s += ((sin(humPhase) * 0.7 + sin(3.0 * humPhase) * 0.3) * humLvl).toFloat()

                    // Static bursts.
                    if (burstLeft <= 0 && staticLvl > 0.001f && rnd.nextFloat() < burstChance) {
                        burstLeft = (SAMPLE_RATE * (0.03f + rnd.nextFloat() * 0.19f)).toInt()
                        burstGain = 0.5f + rnd.nextFloat() * 0.5f
                    }
                    if (burstLeft > 0) {
                        burstLeft--
                        var n = rnd.nextFloat() * 2f - 1f
                        if (rnd.nextFloat() < 0.004f) n *= 3f // crackle spikes
                        s += n * staticLvl * burstGain
                    }

                    // Low-end rumble: 48 Hz tone + 2nd harmonic + low-passed noise.
                    if (rumbleLvl > 0.001f) {
                        rumblePhase += TWO_PI * 48.0 / SAMPLE_RATE
                        if (rumblePhase > TWO_PI) rumblePhase -= TWO_PI
                        rumbleNoise += ((rnd.nextFloat() * 2f - 1f) - rumbleNoise) * 0.02f
                        s += ((sin(rumblePhase) * 0.7 + sin(2.0 * rumblePhase) * 0.3) * rumbleLvl).toFloat()
                        s += rumbleNoise * rumbleLvl * 1.5f
                    }

                    // Buffer-stutter buzz: replay a frozen slice of the previous buffer over a square buzz.
                    if (stuttering) {
                        buzzPhase += 110.0 / SAMPLE_RATE
                        if (buzzPhase >= 1.0) buzzPhase -= 1.0
                        val square = if (buzzPhase < 0.5) 1f else -1f
                        s = s * 0.35f + history[i % stutterLen] * 0.9f + square * buzzLvl * 0.35f
                    }

                    // One-shots.
                    if (snapLeft > 0) {
                        val env = snapLeft.toFloat() / snapTotal
                        s += (rnd.nextFloat() * 2f - 1f) * 0.75f * env
                        snapLeft--
                    }
                    if (thudLeft > 0) {
                        val env = thudLeft.toFloat() / thudTotal
                        thudPhase += TWO_PI * 62.0 / SAMPLE_RATE
                        s += (sin(thudPhase) * 0.8 * env * env).toFloat()
                        thudLeft--
                    }
                    if (scratchLeft > 0) {
                        val env = scratchLeft.toFloat() / scratchTotal
                        val n = rnd.nextFloat() * 2f - 1f
                        s += (n - lastScratchNoise) * 0.18f * env // high-passed noise "scratch"
                        lastScratchNoise = n
                        scratchLeft--
                    }

                    mix[i] = s
                }

                if (!stuttering) System.arraycopy(mix, 0, history, 0, FRAMES)

                for (i in 0 until FRAMES) {
                    var v = mix[i] * MASTER_GAIN
                    // Gentle soft clip so stacked effects never hard-clip.
                    v = v / (1f + abs(v) * 0.6f)
                    out[i] = (v.coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt().toShort()
                }

                val written = track.write(out, 0, FRAMES)
                if (written < 0) break
            }
        } catch (_: RuntimeException) {
            // Audio is cosmetic; never crash the app over it.
        } finally {
            activeTrack = null
            try {
                track.pause()
                track.flush()
                track.stop()
            } catch (_: IllegalStateException) {
            }
            track.release()
        }
    }

    private companion object {
        const val SAMPLE_RATE = 44_100
        const val FRAMES = 1024
        const val TWO_PI = 2.0 * PI
        const val LEVEL_SMOOTHING = 0.08f
        const val MASTER_GAIN = 0.8f
        const val AUDIO_JOIN_TIMEOUT_MS = 500L

        const val DRAG_TICK_MIN_INTERVAL_MS = 45L
        const val MAX_TORCH_PULSES = 5
        const val TORCH_COOLDOWN_MS = 1800L
        const val TORCH_PULSE_MS = 90L
    }
}
