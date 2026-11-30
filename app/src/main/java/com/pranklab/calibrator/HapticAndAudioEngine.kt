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
 * Sound, vibration and (optional) flashlight effects for the 150 s calibration sequence.
 *
 * - Audio: a dedicated thread synthesises 16-bit PCM into a streaming [AudioTrack]. The texture
 *   (coil whine, hum, static bursts, rumble, buffer-stutter buzz) is swept by the timeline, with
 *   brief "dead-air" silence drops right before sharp burst hits. The live peak level of every
 *   buffer is published in [audioLevel] so the renderer and the haptics can follow the waveform.
 * - Haptics + torch: a [HandlerThread] schedules amplitude-shaped [VibrationEffect] waveforms
 *   (creep ticks, drag friction, chaos surges, recovery thuds, audio-coupled bursts) and LED pulses.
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

    /**
     * Live output level (0..~1): peak |sample| of the most recent synthesised buffer, with
     * instant attack and a short release. Written by the audio thread, readable from any thread.
     */
    val audioLevel: Float
        get() = audioLevelValue

    @Volatile
    private var audioLevelValue = 0f

    @Volatile
    private var running = false

    @Volatile
    private var activeTrack: AudioTrack? = null
    private var audioThread: Thread? = null

    // One-shot audio requests, in samples. Written by any thread, consumed by the audio thread.
    private val snapRequest = AtomicInteger(0)
    private val thudRequest = AtomicInteger(0)
    private val scratchRequest = AtomicInteger(0)

    // Haptic-thread-confined scheduling state.
    private var nextCreepTickAt = 0L
    private var nextSurgeAt = 0L
    private var lastSurgeAt = 0L
    private var lastFrictionAt = 0L
    private var lastAudioHapticAt = 0L
    private var torchPulses = 0
    private var lastTorchPulseAt = 0L

    @Volatile
    private var torchOn = false

    private val torchOffRunnable = Runnable { setTorch(false) }

    // ------------------------------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------------------------------

    fun start() {
        if (running) return
        running = true
        timelineMs = 0L
        audioLevelValue = 0f
        snapRequest.set(0)
        thudRequest.set(0)
        scratchRequest.set(0)
        hapticHandler.post {
            nextCreepTickAt = 0L
            nextSurgeAt = 0L
            lastSurgeAt = 0L
            lastFrictionAt = 0L
            lastAudioHapticAt = 0L
            torchPulses = 0
            lastTorchPulseAt = 0L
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
        audioLevelValue = 0f
    }

    fun release() {
        stopAll()
        hapticThread.quitSafely()
    }

    // ------------------------------------------------------------------------------------------
    // Tactile profiles (all posted to the haptic thread)
    // ------------------------------------------------------------------------------------------

    /**
     * Touch-drag friction tick, fired by the view roughly every 36 px of finger travel.
     * [speed] is 0..1 (normalised drag speed) and scales the amplitude. 70 ms cooldown.
     */
    fun frictionTick(speed: Float) {
        if (!running) return
        val s = speed.coerceIn(0f, 1f)
        hapticHandler.post {
            val now = SystemClock.uptimeMillis()
            if (now - lastFrictionAt < FRICTION_COOLDOWN_MS) return@post
            lastFrictionAt = now
            vibrateWaveform(
                longArrayOf(0, 8L + (6 * s).toLong()),
                intArrayOf(0, (50 + 205 * s).toInt())
            )
        }
        scratchRequest.set((SAMPLE_RATE * (0.02f + 0.03f * s)).toInt())
    }

    /** Chaos surge: sharp double pulse for heavy tears. Cooldown-limited. */
    fun surge() {
        if (!running) return
        hapticHandler.post { surgeNow(force = false) }
    }

    /** Back gesture intercepted: surge pulse (never skipped) + low audio thud. */
    fun backSurge() {
        if (!running) return
        hapticHandler.post { surgeNow(force = true) }
        thudRequest.set((SAMPLE_RATE * 0.22f).toInt())
    }

    /** Heavy double-thump that accompanies a flicker of the "No command." screen. */
    fun recoveryThud() {
        if (!running) return
        hapticHandler.post {
            vibrateWaveform(longArrayOf(0, 70, 90, 110), intArrayOf(0, 255, 0, 210))
        }
        thudRequest.set((SAMPLE_RATE * 0.3f).toInt())
    }

    /** Jumpscare: a long, loud noise hit with a heavy sustained vibration. */
    fun jumpscare() {
        if (!running) return
        hapticHandler.post {
            vibrateWaveform(
                longArrayOf(0, 500, 60, 350, 60, 250),
                intArrayOf(0, 255, 0, 255, 0, 230)
            )
        }
        snapRequest.set((SAMPLE_RATE * 0.9f).toInt())
    }

    /** Sharp glitch snap (fake dialog buttons, shake surge). */
    fun snap() {
        if (!running) return
        hapticHandler.post {
            vibrateWaveform(longArrayOf(0, 12, 18, 12, 18, 60), intArrayOf(0, 255, 0, 255, 0, 200))
        }
        snapRequest.set((SAMPLE_RATE * 0.16f).toInt())
    }

    /** Longer static crackle + jolt for the proximity blackout / thermal-kill collapse. */
    fun staticSnap() {
        if (!running) return
        hapticHandler.post {
            vibrateWaveform(longArrayOf(0, 25, 35, 25, 35, 50), intArrayOf(0, 200, 0, 160, 0, 255))
        }
        snapRequest.set((SAMPLE_RATE * 0.38f).toInt())
    }

    private fun surgeNow(force: Boolean) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastSurgeAt < SURGE_COOLDOWN_MS) return
        lastSurgeAt = now
        vibrateWaveform(longArrayOf(0, 35, 50, 85), intArrayOf(0, 180, 0, 255))
    }

    // ------------------------------------------------------------------------------------------
    // Haptic / torch scheduler
    // ------------------------------------------------------------------------------------------

    private val hapticLoop: Runnable = object : Runnable {
        override fun run() {
            if (!running) return
            val t = timelineMs
            val now = SystemClock.uptimeMillis()
            val delay: Long = when {
                t < Timeline.CREEP_START -> 200L

                t < Timeline.BREAK1_START -> {
                    if (now >= nextCreepTickAt) {
                        // Subtle creep tick: 12–18 ms, amplitude 40–70.
                        vibrateWaveform(
                            longArrayOf(0, 12L + hapticRng.nextInt(7)),
                            intArrayOf(0, 40 + hapticRng.nextInt(31))
                        )
                        nextCreepTickAt = now + 1100L + hapticRng.nextInt(600)
                    }
                    50L
                }

                // Calm phases: almost nothing, let the quiet sell the fake-out.
                t in Timeline.CALM1_START until Timeline.CHAOS_START ||
                    t in Timeline.CALM2_START until Timeline.SURGE_START -> 120L

                Timeline.isChaosLike(Timeline.phaseAt(t)) -> {
                    val p = chaosIntensityFor(t)
                    audioCoupledBurst(now)
                    if (now >= nextSurgeAt) {
                        surgeNow(force = false)
                        nextSurgeAt = now + (2200L - (1200 * p).toLong()) + hapticRng.nextInt(500)
                    }
                    maybePulseTorch()
                    AUDIO_POLL_MS
                }

                t < Timeline.REVEAL_AT -> {
                    // Recovery idle: thuds are driven by the activity; still follow the glitch loop.
                    if (t in Timeline.GLITCH_LOOP_START until Timeline.GLITCH_LOOP_END) audioCoupledBurst(now)
                    AUDIO_POLL_MS
                }

                else -> return
            }
            hapticHandler.postDelayed(this, delay)
        }
    }

    /** Vibration that follows the waveform: gated by a level threshold AND a 110 ms cooldown. */
    private fun audioCoupledBurst(now: Long) {
        val level = audioLevelValue
        if (level < AUDIO_HAPTIC_THRESHOLD) return
        if (now - lastAudioHapticAt < AUDIO_HAPTIC_COOLDOWN_MS) return
        lastAudioHapticAt = now
        val l = level.coerceAtMost(1f)
        vibrateWaveform(
            longArrayOf(0, 12L + (30 * l).toLong()),
            intArrayOf(0, (70 + 185 * l).toInt())
        )
    }

    private fun maybePulseTorch() {
        if (!torchEnabled || torchCameraId == null) return
        if (torchPulses >= MAX_TORCH_PULSES) return
        if (!hasCameraPermission()) return
        val now = SystemClock.uptimeMillis()
        if (now - lastTorchPulseAt < TORCH_COOLDOWN_MS) return
        if (hapticRng.nextFloat() > 0.02f) return // polled every 25 ms → roughly one chance per ~1.2 s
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

    /**
     * Amplitude-shaped waveform (API 26+). Devices without amplitude control fall back to the
     * on/off timing pattern alone.
     */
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

    /** Rough chaos intensity 0..1 for a timeline position; shared shape with the renderer. */
    private fun chaosIntensityFor(t: Long): Float = when (Timeline.phaseAt(t)) {
        Timeline.PHASE_BREAK1 -> 0.35f + 0.45f * Timeline.fraction(t, Timeline.BREAK1_START, Timeline.CALM1_START)
        Timeline.PHASE_CHAOS -> 0.7f + 0.3f * Timeline.fraction(t, Timeline.CHAOS_START, Timeline.SHUTDOWN_START)
        Timeline.PHASE_SHUTDOWN -> 1f
        Timeline.PHASE_SURGE -> 0.6f + 0.4f * Timeline.fraction(t, Timeline.SURGE_START, Timeline.MAZE_START)
        Timeline.PHASE_JUMPSCARE -> 1f
        else -> 0.2f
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
        when (Timeline.phaseAt(t)) {
            Timeline.PHASE_CLEAN -> Unit

            Timeline.PHASE_CREEP -> {
                val p = Timeline.fraction(t, Timeline.CREEP_START, Timeline.BREAK1_START)
                out.whine = 0.010f + 0.028f * p
                out.whineHz = 11_800f + 700f * p
                out.hum = 0.012f * p
            }

            Timeline.PHASE_BREAK1 -> {
                val p = Timeline.fraction(t, Timeline.BREAK1_START, Timeline.CALM1_START)
                out.whine = 0.040f + 0.015f * p
                out.whineHz = 12_400f + 700f * p
                out.hum = 0.02f
                out.static = 0.10f + 0.26f * p
                out.burstRatePerSec = 1.5f + 7f * p
                out.rumble = 0.05f + 0.25f * p
                out.buzz = 0.12f + 0.30f * p
                out.stutterProbability = 0.01f + 0.08f * p
            }

            Timeline.PHASE_CALM1 -> {
                // False calm: the whine settles and almost everything drops out.
                out.whine = 0.012f
                out.hum = 0.015f
            }

            Timeline.PHASE_CHAOS -> {
                val p = Timeline.fraction(t, Timeline.CHAOS_START, Timeline.SHUTDOWN_START)
                out.whine = 0.050f + 0.020f * p
                out.whineHz = 12_600f + 1000f * p
                out.hum = 0.02f
                out.static = 0.22f + 0.30f * p
                out.burstRatePerSec = 5f + 11f * p
                out.rumble = 0.18f + 0.30f * p
                out.buzz = 0.25f + 0.35f * p
                out.stutterProbability = 0.05f + 0.12f * p
            }

            Timeline.PHASE_SHUTDOWN -> {
                out.static = 0.5f
                out.burstRatePerSec = 30f
                out.rumble = 0.4f
                out.buzz = 0.5f
                out.stutterProbability = 0.5f
            }

            Timeline.PHASE_RECOVERY -> {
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

            Timeline.PHASE_CALM2 -> {
                // Second false calm: near silence, a dim hum.
                out.hum = 0.03f
            }

            Timeline.PHASE_SURGE -> {
                val p = Timeline.fraction(t, Timeline.SURGE_START, Timeline.MAZE_START)
                out.whine = 0.045f + 0.02f * p
                out.whineHz = 12_800f + 1200f * p
                out.hum = 0.02f
                out.static = 0.25f + 0.35f * p
                out.burstRatePerSec = 6f + 16f * p
                out.rumble = 0.25f + 0.35f * p
                out.buzz = 0.3f + 0.4f * p
                out.stutterProbability = 0.08f + 0.18f * p
            }

            Timeline.PHASE_MAZE -> {
                // Low dread hum + a faint sub-bass pulse; quiet so the jumpscare lands.
                out.hum = 0.05f
                out.rumble = 0.06f
                out.whine = 0.006f
            }

            Timeline.PHASE_JUMPSCARE -> {
                // Wall of noise under the one-shot scream burst.
                out.static = 0.6f
                out.burstRatePerSec = 55f
                out.rumble = 0.5f
                out.buzz = 0.6f
                out.stutterProbability = 0.4f
            }

            Timeline.PHASE_REBOOT -> {
                // Near silence, a faint power hum fading in.
                out.hum = 0.02f
            }

            else -> Unit
        }
    }

    /**
     * Dead-air gate: during chaos-like phases the output briefly mutes right before a cycle
     * boundary, then a burst hits at the boundary. Returns a 0..1 gain for the whole buffer.
     */
    private fun deadAirGain(t: Long): Float {
        if (!Timeline.isChaosLike(Timeline.phaseAt(t))) return 1f
        val pos = t % DEAD_AIR_PERIOD_MS
        return if (pos >= DEAD_AIR_PERIOD_MS - DEAD_AIR_SILENCE_MS) 0.04f else 1f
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
        var levelFollower = 0f
        var gainFollower = 1f
        var lastDeadAirGain = 1f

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
                val tl = timelineMs
                computeTargets(tl, targets)
                whineLvl += (targets.whine - whineLvl) * LEVEL_SMOOTHING
                humLvl += (targets.hum - humLvl) * LEVEL_SMOOTHING
                staticLvl += (targets.static - staticLvl) * LEVEL_SMOOTHING
                rumbleLvl += (targets.rumble - rumbleLvl) * LEVEL_SMOOTHING
                buzzLvl += (targets.buzz - buzzLvl) * LEVEL_SMOOTHING

                // Dead-air: fast mute on the way down, sharp burst on the way back up.
                val targetGain = deadAirGain(tl)
                if (targetGain < lastDeadAirGain) {
                    gainFollower += (targetGain - gainFollower) * 0.5f
                } else {
                    if (lastDeadAirGain < 0.2f && targetGain >= 1f) {
                        // Just left dead air: punch a static burst in.
                        burstLeft = (SAMPLE_RATE * (0.06f + rnd.nextFloat() * 0.12f)).toInt()
                        burstGain = 0.9f + rnd.nextFloat() * 0.4f
                    }
                    gainFollower = targetGain
                }
                lastDeadAirGain = targetGain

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
                        s += n * max(staticLvl, 0.25f) * burstGain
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

                    // One-shots (not affected by dead-air gate).
                    var oneShot = 0f
                    if (snapLeft > 0) {
                        val env = snapLeft.toFloat() / snapTotal
                        oneShot += (rnd.nextFloat() * 2f - 1f) * 0.75f * env
                        snapLeft--
                    }
                    if (thudLeft > 0) {
                        val env = thudLeft.toFloat() / thudTotal
                        thudPhase += TWO_PI * 62.0 / SAMPLE_RATE
                        oneShot += (sin(thudPhase) * 0.8 * env * env).toFloat()
                        thudLeft--
                    }
                    if (scratchLeft > 0) {
                        val env = scratchLeft.toFloat() / scratchTotal
                        val n = rnd.nextFloat() * 2f - 1f
                        oneShot += (n - lastScratchNoise) * 0.18f * env // high-passed noise "scratch"
                        lastScratchNoise = n
                        scratchLeft--
                    }

                    mix[i] = s * gainFollower + oneShot
                }

                if (!stuttering) System.arraycopy(mix, 0, history, 0, FRAMES)

                var peak = 0f
                for (i in 0 until FRAMES) {
                    var v = mix[i] * MASTER_GAIN
                    // Gentle soft clip so stacked effects never hard-clip.
                    v = v / (1f + abs(v) * 0.6f)
                    v = v.coerceIn(-1f, 1f)
                    val a = abs(v)
                    if (a > peak) peak = a
                    out[i] = (v * Short.MAX_VALUE).toInt().toShort()
                }

                // Publish the live level: instant attack, ~120 ms release.
                levelFollower = if (peak > levelFollower) peak else levelFollower * LEVEL_RELEASE + peak * (1f - LEVEL_RELEASE)
                audioLevelValue = levelFollower

                val written = track.write(out, 0, FRAMES)
                if (written < 0) break
            }
        } catch (_: RuntimeException) {
            // Audio is cosmetic; never crash the app over it.
        } finally {
            activeTrack = null
            audioLevelValue = 0f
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
        const val LEVEL_RELEASE = 0.82f
        const val MASTER_GAIN = 0.8f
        const val AUDIO_JOIN_TIMEOUT_MS = 500L

        const val DEAD_AIR_PERIOD_MS = 2_600L
        const val DEAD_AIR_SILENCE_MS = 260L

        const val FRICTION_COOLDOWN_MS = 70L
        const val SURGE_COOLDOWN_MS = 250L
        const val AUDIO_POLL_MS = 25L
        const val AUDIO_HAPTIC_THRESHOLD = 0.38f
        const val AUDIO_HAPTIC_COOLDOWN_MS = 110L

        const val MAX_TORCH_PULSES = 8
        const val TORCH_COOLDOWN_MS = 2200L
        const val TORCH_PULSE_MS = 90L
    }
}
