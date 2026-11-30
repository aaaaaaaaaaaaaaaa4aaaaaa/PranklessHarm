package com.pranklab.calibrator

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.LightingColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Picture
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import java.util.Arrays
import java.util.Locale
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Full-screen renderer for the 150 s calibration sequence.
 *
 * Each frame the current scene (benchmark UI, thermal-kill collapse, or fake recovery screen) is
 * recorded into a [Picture], then composited "direct" (crisp with displaced tear bands) or "sliced"
 * (rebuilt from a half-resolution capture into 6–28 px horizontal slices that shift, smear, wrap
 * and get chromatic offsets, with real luminance pixel-sorting).
 *
 * On top of the composite the renderer draws elements that must stay readable: a simulated status
 * bar, stacking crash pop-ups (up to 16), phantom "TOUCH_GHOST" ripples, false-calm banners, the
 * fake ANR card and live scanlines.
 *
 * Live inputs: [audioLevel] (engine PCM peak) scales tear width and scanline density; [setMotion]
 * (accelerometer) steers the RGB aberration and smear direction and shake adds tears; [onShake]
 * spawns a pop-up and boosts slicing; [triggerBlackout] blacks the screen momentarily.
 *
 * Everything is pixels inside this View's own window. Nothing touches the system or other apps.
 */
class ChaosCanvasView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    interface Listener {
        fun onEscapeGesture()
        fun onSystemDialogButton(closeApp: Boolean)

        /** Fired about every 36 px of finger travel; [speed] is normalised 0..1. */
        fun onDragFriction(speed: Float)

        /** A drag produced a very large tear. */
        fun onHeavyTear()

        /** The maze mini-game ended: [win] true if the exit was reached, false on hitting a wall. */
        fun onMazeOutcome(win: Boolean)
    }

    private class Tear {
        var y = 0f
        var halfHeight = 0f
        var dx = 0f
        var stretch = 1f
        var life = 0f
        var maxLife = 1f
    }

    private class Slice {
        var top = 0f
        var bottom = 0f
        var dx = 0f
        var smear = false
        var smearSrcX = 0f
        var smearSrcW = 0f
        var smearDir = 1f
        var chroma = 0f
    }

    var listener: Listener? = null

    /** Timeline clock in ms (owned by the activity so it can be fast-forwarded). */
    var clock: () -> Long = { 0L }

    /** Live audio peak level (0..~1) from the synthesis thread. */
    var audioLevel: () -> Float = { 0f }

    private val metrics = resources.displayMetrics
    private val dp = metrics.density
    private var rng = Random(RNG_SEED)
    private var running = false

    // ---- device info (set by configure) ----
    private var deviceLabel = ""
    private var manufacturerLabel = "ANDROID"
    private var panelHz = 60f
    private var baseTempC = 31f
    private var batteryPercent = 76
    private var charging = false
    private var recoveryLines: List<String> = emptyList()

    // ---- frame timing ----
    private var lastFrameNs = 0L
    private var lastFrameUptime = 0L
    private var frameEmaNs = 0f
    private var jitterEmaNs = 0f
    private var frameCount = 0L
    private var measuredHz = 60f

    // ---- live inputs ----
    private var rawLevel = 0f
    private var liveLevel = 0f
    private var tiltX = 0f
    private var tiltY = 0f
    private var shake = 0f
    private var chromaDirX = 1f
    private var chromaDirY = 0f
    private var blackoutUntil = 0L
    private var shakeBoostUntil = 0L

    // ---- scene recording / capture ----
    private val picture = Picture()
    private var captureBitmap: Bitmap? = null
    private var captureCanvas: Canvas? = null
    private var rowBuf = IntArray(0)
    private var keyBuf = LongArray(0)

    // ---- tears ----
    private val tears = Array(MAX_TEARS) { Tear() }
    private var tearCursor = 0
    private var tearDxOut = 0f
    private var tearStretchOut = 1f

    // ---- direct-mode bands ----
    private val bandTop = FloatArray(MAX_BANDS)
    private val bandBottom = FloatArray(MAX_BANDS)
    private val bandDx = FloatArray(MAX_BANDS)
    private val bandStretch = FloatArray(MAX_BANDS)

    // ---- sliced-mode state ----
    private val slices = Array(MAX_SLICES) { Slice() }
    private var sliceCount = 0
    private var nextSliceRebuildAt = 0L
    private val sortRow = IntArray(MAX_SORT)
    private val sortRows = IntArray(MAX_SORT)
    private val sortX0 = IntArray(MAX_SORT)
    private val sortLen = IntArray(MAX_SORT)
    private val sortDescending = BooleanArray(MAX_SORT)
    private var sortCount = 0

    // ---- breakdown geometry (cracked LCD + stuck blocks), generated once per size ----
    private var breakdownW = 0
    private var breakdownH = 0
    private val crackPath = Path()
    private val blockX = FloatArray(MAX_BLOCKS)
    private val blockY = FloatArray(MAX_BLOCKS)
    private val blockW = FloatArray(MAX_BLOCKS)
    private val blockH = FloatArray(MAX_BLOCKS)
    private val blockColor = IntArray(MAX_BLOCKS)
    private var blockCount = 0

    // ---- ripples (real touch) ----
    private val rippleX = FloatArray(MAX_RIPPLES)
    private val rippleY = FloatArray(MAX_RIPPLES)
    private val rippleBorn = LongArray(MAX_RIPPLES)
    private var rippleCursor = 0
    private var lastRippleAt = 0L

    // ---- phantom "ghost" touches ----
    private val ghostX = FloatArray(MAX_GHOSTS)
    private val ghostY = FloatArray(MAX_GHOSTS)
    private val ghostBorn = LongArray(MAX_GHOSTS)
    private var ghostCursor = 0
    private var nextGhostAt = 0L

    // ---- stacking pop-ups ----
    private val popupBorn = LongArray(MAX_POPUPS)
    private val popupX = FloatArray(MAX_POPUPS)
    private val popupY = FloatArray(MAX_POPUPS)
    private val popupAngle = FloatArray(MAX_POPUPS)
    private val popupText = IntArray(MAX_POPUPS)
    private val popupActive = BooleanArray(MAX_POPUPS)
    private var popupCursor = 0
    private var nextPopupAt = 0L

    // ---- touch ----
    private var trackingPointerId = INVALID_POINTER
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastMoveEventTime = 0L
    private var dragTravel = 0f
    private val frictionStepPx = max(36f, 12f * dp)
    private var lastHeavyTearAt = 0L
    private var escapeTaps = 0
    private var lastEscapeTapAt = 0L
    private val escapeZonePx = 96f * dp

    // ---- maze mini-game ----
    private var mazeGenW = 0
    private var mazeGenH = 0
    private val mazePts = FloatArray(MAZE_MAX_PTS * 2)
    private var mazePtCount = 0
    private var mazeHalfW = 0f
    private var mazeStartRadius = 0f
    private var mazeExitRadius = 0f
    private var mazeArmed = false
    private var mazeReported = false
    private var mazePlayerX = 0f
    private var mazePlayerY = 0f
    private var mazeProgress = 0f
    private var mazeFadeInStart = 0L

    // ---- overlays / events ----
    private var snapUntil = 0L
    private var burstUntil = 0L
    private var overrideFlashUntil = 0L
    private var dialogDismissed = false
    private var dialogVisible = false
    private val closeRect = RectF()
    private val waitRect = RectF()

    // ---- reusable geometry ----
    private val rectF = RectF()
    private val dstRect = RectF()
    private val srcRect = Rect()
    private val path = Path()

    // ---- paints ----
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val labelPaint = textPaint(11f, MUTED, Typeface.DEFAULT_BOLD).apply { letterSpacing = 0.16f }
    private val bodyPaint = textPaint(15f, TEXT, Typeface.DEFAULT)
    private val bigPaint = textPaint(64f, TEXT, Typeface.create("sans-serif", Typeface.BOLD))
    private val unitPaint = textPaint(22f, MUTED, Typeface.DEFAULT)
    private val monoPaint = textPaint(12f, MUTED, Typeface.MONOSPACE)
    private val tempPaint = textPaint(28f, TEXT, Typeface.DEFAULT_BOLD)
    private val warnPaint = textPaint(26f, RED, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD))
    private val statusPaint = textPaint(12f, STATUS_TEXT, Typeface.DEFAULT_BOLD)
    private val dialogTitlePaint = textPaint(20f, DIALOG_TEXT, Typeface.DEFAULT)
    private val dialogItemPaint = textPaint(16f, DIALOG_TEXT, Typeface.DEFAULT)
    private val popupTitlePaint = textPaint(13f, DIALOG_TEXT, Typeface.DEFAULT_BOLD)
    private val popupBodyPaint = textPaint(12f, 0xFFC7CDD4.toInt(), Typeface.DEFAULT)
    private val popupBtnPaint = textPaint(13f, CYAN, Typeface.DEFAULT_BOLD).apply { textAlign = Paint.Align.CENTER }
    private val ghostPaint = textPaint(9f, 0xFF66FFD0.toInt(), Typeface.MONOSPACE)
    private val bannerPaint = textPaint(22f, MINT, Typeface.create("sans-serif", Typeface.BOLD)).apply {
        textAlign = Paint.Align.CENTER
    }
    private val bannerSubPaint = textPaint(12f, MUTED, Typeface.MONOSPACE).apply { textAlign = Paint.Align.CENTER }
    private val shutdownPaint = textPaint(26f, Color.WHITE, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)).apply {
        textAlign = Paint.Align.CENTER
    }
    private val countdownPaint = textPaint(120f, Color.WHITE, Typeface.create("sans-serif", Typeface.BOLD)).apply {
        textAlign = Paint.Align.CENTER
    }
    private val recoveryTextPaint = textPaint(18f, 0xFFE0E0E0.toInt(), Typeface.DEFAULT).apply {
        textAlign = Paint.Align.CENTER
    }
    private val logPaint = textPaint(11f, 0xFF9E9E9E.toInt(), Typeface.MONOSPACE)
    private val logoPaint = textPaint(30f, Color.WHITE, Typeface.create("sans-serif", Typeface.BOLD)).apply {
        textAlign = Paint.Align.CENTER
        letterSpacing = 0.2f
    }
    private val bangPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }
    private val overridePaint = textPaint(18f, RED, Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)).apply {
        textAlign = Paint.Align.CENTER
    }

    private val slicePaint = Paint().apply { isFilterBitmap = false }
    private val redPaint = Paint().apply {
        isFilterBitmap = false
        colorFilter = LightingColorFilter(0xFF0000, 0)
        xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
        alpha = 170
    }
    private val cyanPaint = Paint().apply {
        isFilterBitmap = false
        colorFilter = LightingColorFilter(0x00FFFF, 0)
        xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD)
        alpha = 150
    }
    private val invertFilter = ColorMatrixColorFilter(
        ColorMatrix(
            floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f
            )
        )
    )

    init {
        isClickable = true
        isFocusable = true
    }

    // ==========================================================================================
    // Public API
    // ==========================================================================================

    fun configure(snapshot: TelemetryProvider.Snapshot) {
        deviceLabel = snapshot.deviceLabel
        manufacturerLabel = snapshot.manufacturer.ifBlank { "Android" }.uppercase(Locale.US)
        panelHz = if (snapshot.refreshRateHz > 1f) snapshot.refreshRateHz else 60f
        val temp = snapshot.batteryTempC
        baseTempC = if (!temp.isNaN() && temp in 10f..55f) temp else 31f
        batteryPercent = if (snapshot.batteryPercent in 0..100) snapshot.batteryPercent else 76
        charging = snapshot.isCharging
        val hw = snapshot.hardware.ifBlank { "unknown" }
        val model = snapshot.model.ifBlank { "device" }
        recoveryLines = listOf(
            "Android Recovery",
            "${snapshot.manufacturer}/${snapshot.product}/${snapshot.device}",
            "${snapshot.androidRelease}/${snapshot.buildId}/${snapshot.buildIncremental}",
            "${snapshot.buildType}/${snapshot.buildTags}",
            "Use volume up/down and power.",
            "-- Calibration watchdog tripped on $hw",
            String.format(Locale.US, "-- thermal_zone0: %.1fC (limit 68.0C)", baseTempC + 37f),
            "Supported API: 3",
            "[    0.000] mdss_dsi_panel: link training failed",
            "Finding update package...",
            "Opening update package...",
            "Verifying update package...",
            "E:footer is wrong",
            "E:Signature verification failed",
            "E:Failed to mount /cache (simulated)",
            "Installation aborted.",
            "-- Wiping cache... (simulation only)",
            "-- Rebooting $model ($hw)...",
            "[    2.418] $hw: display pipeline reset",
            "[    2.502] mdss_fb: vsync timeout, retrying",
            "No command."
        )
    }

    fun start() {
        running = true
        rng = Random(RNG_SEED)
        for (t in tears) t.life = 0f
        tearCursor = 0
        for (i in rippleBorn.indices) rippleBorn[i] = 0L
        for (i in ghostBorn.indices) ghostBorn[i] = 0L
        for (i in popupActive.indices) popupActive[i] = false
        sliceCount = 0
        sortCount = 0
        nextSliceRebuildAt = 0L
        nextGhostAt = 0L
        nextPopupAt = 0L
        snapUntil = 0L
        burstUntil = 0L
        overrideFlashUntil = 0L
        blackoutUntil = 0L
        shakeBoostUntil = 0L
        dialogDismissed = false
        dialogVisible = false
        mazeGenW = 0
        mazeGenH = 0
        mazeArmed = false
        mazeReported = false
        mazeProgress = 0f
        mazeFadeInStart = 0L
        escapeTaps = 0
        trackingPointerId = INVALID_POINTER
        dragTravel = 0f
        lastHeavyTearAt = 0L
        lastFrameNs = 0L
        lastFrameUptime = 0L
        frameEmaNs = 0f
        jitterEmaNs = 0f
        frameCount = 0L
        measuredHz = panelHz
        rawLevel = 0f
        liveLevel = 0f
        tiltX = 0f
        tiltY = 0f
        shake = 0f
        breakdownW = 0
        breakdownH = 0
        postInvalidateOnAnimation()
    }

    fun stop() {
        running = false
        dialogVisible = false
        blackoutUntil = 0L
        for (t in tears) t.life = 0f
    }

    fun setMotion(x: Float, y: Float, shakeAmount: Float) {
        tiltX = x.coerceIn(-1f, 1f)
        tiltY = y.coerceIn(-1f, 1f)
        shake = shakeAmount.coerceIn(0f, 2f)
    }

    /** Shake surge: spawn an extra pop-up and briefly boost slice-tear intensity. */
    fun onShake(strength: Float) {
        if (!running) return
        val now = SystemClock.uptimeMillis()
        shakeBoostUntil = now + SHAKE_BOOST_MS
        val phase = Timeline.phaseAt(clock())
        if (Timeline.allowsPopups(phase)) spawnPopup(now)
        val w = width.toFloat()
        val h = height.toFloat()
        val s = strength.coerceIn(0.3f, 2f)
        repeat(2 + (s * 2).toInt()) {
            spawnTear(
                y = rng.nextFloat() * h,
                halfHeight = (6f + rng.nextFloat() * 20f) * dp,
                dx = (rng.nextFloat() * 2f - 1f) * w * 0.3f * s,
                stretch = if (rng.nextFloat() < 0.3f) 1.5f + rng.nextFloat() * 3f else 1f,
                life = 0.6f
            )
        }
    }

    fun triggerBlackout(durationMs: Long) {
        if (!running) return
        val now = SystemClock.uptimeMillis()
        blackoutUntil = now + durationMs
        burstUntil = blackoutUntil + BURST_MS
    }

    fun triggerBackTear() {
        if (!running) return
        val now = SystemClock.uptimeMillis()
        val w = width.toFloat()
        val h = height.toFloat()
        val count = 6 + rng.nextInt(5)
        repeat(count) {
            spawnTear(
                y = rng.nextFloat() * h,
                halfHeight = (8f + rng.nextFloat() * 30f) * dp,
                dx = (rng.nextFloat() * 2f - 1f) * w * 0.35f,
                stretch = if (rng.nextFloat() < 0.3f) 1.5f + rng.nextFloat() * 3f else 1f,
                life = 0.7f
            )
        }
        burstUntil = now + BURST_MS
        overrideFlashUntil = now + OVERRIDE_FLASH_MS
    }

    // ==========================================================================================
    // View lifecycle
    // ==========================================================================================

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        releaseCapture()
        if (w > 0 && h > 0) allocateCapture(w, h)
    }

    override fun onDetachedFromWindow() {
        running = false
        releaseCapture()
        super.onDetachedFromWindow()
    }

    private fun allocateCapture(w: Int, h: Int) {
        val bw = max(1, (w * CAPTURE_SCALE).toInt())
        val bh = max(1, (h * CAPTURE_SCALE).toInt())
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        captureBitmap = bmp
        captureCanvas = Canvas(bmp)
        rowBuf = IntArray(bw)
        keyBuf = LongArray(bw)
        sliceCount = 0
        nextSliceRebuildAt = 0L
    }

    private fun releaseCapture() {
        captureCanvas = null
        captureBitmap?.recycle()
        captureBitmap = null
    }

    // ==========================================================================================
    // Drawing
    // ==========================================================================================

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width == 0 || height == 0) return
        val w = width.toFloat()
        val h = height.toFloat()
        val now = SystemClock.uptimeMillis()
        val t = clock()
        val phase = Timeline.phaseAt(t)

        trackFrameTiming()
        val dt = if (lastFrameUptime == 0L) 0f else ((now - lastFrameUptime).coerceIn(0L, 100L)) / 1000f
        lastFrameUptime = now
        decayTears(dt)
        ensureBreakdownGeometry(width, height)
        sampleLiveInputs(phase, w, h)
        updateSchedules(now, t, phase, w, h)

        if (now < blackoutUntil) {
            canvas.drawColor(Color.BLACK)
            if (running) scheduleNextFrame(phase, t)
            return
        }

        // The thermal-kill collapse owns the whole frame.
        if (phase == Timeline.PHASE_SHUTDOWN) {
            drawShutdownFrame(canvas, t, now, w, h)
            if (running) scheduleNextFrame(phase, t)
            return
        }

        // The ending stages own the whole frame.
        when (phase) {
            Timeline.PHASE_MAZE -> {
                drawMazeFrame(canvas, t, now, w, h)
                if (running) postInvalidateOnAnimation()
                return
            }
            Timeline.PHASE_JUMPSCARE -> {
                drawJumpscare(canvas, t, now, w, h)
                if (running) postInvalidateOnAnimation()
                return
            }
            Timeline.PHASE_REBOOT -> {
                drawReboot(canvas, t, w, h)
                if (running) postInvalidateOnAnimation()
                return
            }
        }

        // 1) Record the scene.
        val rec = picture.beginRecording(width, height)
        if (phase == Timeline.PHASE_RECOVERY) drawRecovery(rec, t, w, h) else drawBenchmark(rec, t, phase, w, h, now)
        picture.endRecording()

        // 2) Composite.
        val snapping = now < snapUntil
        val bursting = now < burstUntil
        val recoveryGlitch = t >= Timeline.GLITCH_LOOP_START && t < Timeline.GLITCH_LOOP_START + RECOVERY_GLITCH_SLICE_MS
        var sliced = false
        if (Timeline.isChaosLike(phase) || snapping || bursting || recoveryGlitch) {
            val boost = if (now < shakeBoostUntil) 0.3f else 0f
            val intensity = if (snapping || bursting || recoveryGlitch) {
                1f
            } else {
                (chaosIntensity(t) + shake * 0.2f + boost).coerceAtMost(1f)
            }
            val invert = snapping && (now / 45L) % 2L == 0L
            sliced = composeSliced(canvas, now, intensity, invert, w, h)
        }
        if (!sliced) composeDirect(canvas, t, phase, w, h)

        // 3) Crisp overlays.
        drawLiveScanlines(canvas, t, phase, w, h)
        drawGhostTouches(canvas, now, w, h)
        if (phase == Timeline.PHASE_CHAOS) drawSystemDialog(canvas, t, w, h) else dialogVisible = false
        drawPopups(canvas, now, w, h)
        drawCalmBanner(canvas, t, phase, w, h)
        if (now < overrideFlashUntil) drawOverrideFlash(canvas, now, w, h)

        if (running) scheduleNextFrame(phase, t)
    }

    private fun scheduleNextFrame(phase: Int, t: Long) {
        val stall: Long = when {
            phase == Timeline.PHASE_CHAOS || phase == Timeline.PHASE_SURGE -> {
                val chaos = chaosIntensity(t)
                val window = t / STARVATION_WINDOW_MS
                when {
                    hash01(window + 901L) < 0.25f * chaos && (t % STARVATION_WINDOW_MS) < 60L ->
                        180L + (hash01(window) * 90f).toLong()
                    rng.nextFloat() < 0.12f + 0.40f * chaos ->
                        24L + (rng.nextFloat() * (40f + 120f * chaos)).toLong()
                    else -> 0L
                }
            }
            phase == Timeline.PHASE_RECOVERY -> if (rng.nextFloat() < 0.06f) 60L + rng.nextLong(120L) else 0L
            else -> 0L
        }
        if (stall > 0L) postInvalidateDelayed(stall) else postInvalidateOnAnimation()
    }

    /** Rough chaos intensity 0..1 for a timeline position; shared shape with the engine. */
    private fun chaosIntensity(t: Long): Float = when (Timeline.phaseAt(t)) {
        Timeline.PHASE_CREEP -> 0.05f + 0.12f * Timeline.fraction(t, Timeline.CREEP_START, Timeline.BREAK1_START)
        Timeline.PHASE_BREAK1 -> 0.32f + 0.48f * Timeline.fraction(t, Timeline.BREAK1_START, Timeline.CALM1_START)
        Timeline.PHASE_CALM1 -> 0.05f
        Timeline.PHASE_CHAOS -> 0.7f + 0.3f * Timeline.fraction(t, Timeline.CHAOS_START, Timeline.SHUTDOWN_START)
        Timeline.PHASE_SHUTDOWN -> 1f
        Timeline.PHASE_RECOVERY -> if (t in Timeline.GLITCH_LOOP_START until Timeline.GLITCH_LOOP_END) 1f else 0.2f
        Timeline.PHASE_CALM2 -> 0.03f
        Timeline.PHASE_SURGE -> 0.6f + 0.4f * Timeline.fraction(t, Timeline.SURGE_START, Timeline.MAZE_START)
        else -> 0f
    }

    private fun sampleLiveInputs(phase: Int, w: Float, h: Float) {
        rawLevel = audioLevel().coerceIn(0f, 1f)
        liveLevel = (rawLevel * AUDIO_VISUAL_GAIN).coerceIn(0f, 1f)

        val mag = sqrt(tiltX * tiltX + tiltY * tiltY)
        if (mag > TILT_DEADZONE) {
            chromaDirX = tiltX / mag
            chromaDirY = tiltY / mag
        } else {
            chromaDirX = 1f
            chromaDirY = 0f
        }

        if (Timeline.isChaosLike(phase) && shake > SHAKE_THRESHOLD && rng.nextFloat() < shake * 0.35f) {
            spawnTear(
                y = rng.nextFloat() * h,
                halfHeight = (4f + rng.nextFloat() * 18f) * dp,
                dx = (rng.nextFloat() * 2f - 1f + tiltX) * w * 0.25f * shake,
                stretch = 1f,
                life = 0.5f
            )
        }
    }

    private fun updateSchedules(now: Long, t: Long, phase: Int, w: Float, h: Float) {
        // Pop-ups accumulate during breakdown/chaos/surge; false calms clear them.
        if (Timeline.allowsPopups(phase)) {
            if (now >= nextPopupAt) {
                val chaos = chaosIntensity(t)
                // Spawn in bursts so the screen fills fast; more at a time as chaos rises.
                val burst = 1 + (chaos * 2.5f).toInt()
                repeat(burst) { spawnPopup(now) }
                nextPopupAt = now + (650L - (420 * chaos).toLong()) + rng.nextLong(260L)
            }
        } else if (phase == Timeline.PHASE_CALM1 || phase == Timeline.PHASE_CALM2 || phase == Timeline.PHASE_CLEAN) {
            clearPopups()
        }

        // Phantom touches during mid/late chaos.
        if ((phase == Timeline.PHASE_CHAOS || phase == Timeline.PHASE_SURGE) && now >= nextGhostAt) {
            spawnGhost(rng.nextFloat() * w, rng.nextFloat() * h, now)
            nextGhostAt = now + 240L + rng.nextLong(500L)
        }
    }

    private fun trackFrameTiming() {
        val ns = System.nanoTime()
        if (lastFrameNs != 0L) {
            val interval = ns - lastFrameNs
            if (interval in 2_000_000L..300_000_000L) {
                frameEmaNs = if (frameEmaNs == 0f) interval.toFloat() else frameEmaNs * 0.92f + interval * 0.08f
                jitterEmaNs = jitterEmaNs * 0.9f + abs(interval - frameEmaNs) * 0.1f
            }
        }
        lastFrameNs = ns
        frameCount++
        measuredHz = if (frameEmaNs > 0f) 1_000_000_000f / frameEmaNs else panelHz
    }

    // ---------------------------------------------------------------- direct composition

    private fun composeDirect(canvas: Canvas, t: Long, phase: Int, w: Float, h: Float) {
        canvas.drawPicture(picture)

        var n = 0
        for (tear in tears) {
            if (tear.life <= 0f || n >= MAX_BANDS - 4) continue
            val k = tear.life / tear.maxLife
            bandTop[n] = tear.y - tear.halfHeight
            bandBottom[n] = tear.y + tear.halfHeight
            bandDx[n] = tear.dx * k
            bandStretch[n] = 1f + (tear.stretch - 1f) * k
            n++
        }

        var scanY = -1f
        if (phase == Timeline.PHASE_CREEP) {
            val local = t - Timeline.CREEP_START
            val cycle = local / SCANLINE_PERIOD_MS
            if (local % SCANLINE_PERIOD_MS < SCANLINE_FLASH_MS) {
                scanY = hash01(cycle) * h
                val half = (2f + liveLevel * 10f) * dp
                bandTop[n] = scanY - half
                bandBottom[n] = scanY + half
                bandDx[n] = (hash01(cycle + 77L) - 0.5f) * 28f * dp * (1f + 2f * liveLevel)
                bandStretch[n] = 1f
                n++
            }
        } else if (phase == Timeline.PHASE_RECOVERY) {
            val cycle = Timeline.recoveryFlickerCycle(t)
            if (cycle >= 0L) {
                val y = hash01(cycle + 311L) * h
                val half = (5f + hash01(cycle + 17L) * 20f) * dp
                bandTop[n] = y - half
                bandBottom[n] = y + half
                bandDx[n] = (hash01(cycle + 5L) - 0.5f) * 80f * dp
                bandStretch[n] = 1f
                n++
                val y2 = hash01(cycle + 913L) * h
                bandTop[n] = y2 - 3f * dp
                bandBottom[n] = y2 + 3f * dp
                bandDx[n] = -bandDx[n - 1] * 1.6f
                bandStretch[n] = 1f
                n++
            }
        }

        val bg = if (phase == Timeline.PHASE_RECOVERY) Color.BLACK else BG
        for (i in 0 until n) {
            val top = bandTop[i]
            val bottom = bandBottom[i]
            val dx = bandDx[i]
            val stretch = bandStretch[i]
            canvas.save()
            canvas.clipRect(0f, top, w, bottom)
            canvas.drawColor(bg)
            canvas.translate(dx, 0f)
            if (stretch > 1.01f) {
                canvas.scale(stretch, 1f, w * 0.5f, (top + bottom) * 0.5f)
                canvas.drawPicture(picture)
            } else {
                canvas.drawPicture(picture)
                if (abs(dx) > 0.5f) {
                    canvas.translate(if (dx > 0f) -w else w, 0f)
                    canvas.drawPicture(picture)
                }
            }
            canvas.restore()
        }

        if (scanY >= 0f) {
            fillPaint.color = Color.argb(170, 220, 245, 255)
            canvas.drawRect(0f, scanY - 0.75f * dp, w, scanY + 0.75f * dp, fillPaint)
        }
    }

    // ---------------------------------------------------------------- sliced composition

    private fun composeSliced(
        canvas: Canvas,
        now: Long,
        intensity: Float,
        invert: Boolean,
        w: Float,
        h: Float
    ): Boolean {
        if (captureBitmap == null && width > 0 && height > 0) allocateCapture(width, height)
        val bmp = captureBitmap ?: return false
        val cc = captureCanvas ?: return false
        val bw = bmp.width
        val bh = bmp.height

        cc.save()
        cc.scale(bw / w, bh / h)
        cc.drawPicture(picture)
        cc.restore()

        if (now >= nextSliceRebuildAt || sliceCount == 0) {
            rebuildSlices(intensity, w, h, bw, bh)
            nextSliceRebuildAt = now + 50L + rng.nextLong(90L)
        }

        pixelSort(bmp)

        slicePaint.colorFilter = if (invert) invertFilter else null
        canvas.drawColor(Color.BLACK)
        dstRect.set(0f, 0f, w, h)
        canvas.drawBitmap(bmp, null, dstRect, slicePaint)

        val sx = bw / w
        val sy = bh / h
        val audioScale = 0.6f + 1.6f * liveLevel
        val chromaScale = 1f + liveLevel + shake * 1.5f
        val tiltSmearDir = if (abs(tiltX) > TILT_DEADZONE) sign(tiltX) else 0f

        for (i in 0 until sliceCount) {
            val s = slices[i]
            tearAt((s.top + s.bottom) * 0.5f)
            val dx = s.dx * audioScale + tearDxOut
            val stretch = tearStretchOut
            if (dx == 0f && !s.smear && stretch <= 1.01f && s.chroma == 0f) continue

            val srcTop = (s.top * sy).toInt().coerceIn(0, bh - 1)
            val srcBottom = max(srcTop + 1, (s.bottom * sy).toInt()).coerceAtMost(bh)

            if (stretch > 1.01f) {
                val srcW = bw / stretch
                val srcX = ((bw - srcW) * 0.5f - dx * sx).coerceIn(0f, max(0f, bw - srcW))
                val left = srcX.toInt()
                srcRect.set(left, srcTop, max(left + 1, (srcX + srcW).toInt()), srcBottom)
                dstRect.set(0f, s.top, w, s.bottom)
                canvas.drawBitmap(bmp, srcRect, dstRect, slicePaint)
            } else {
                srcRect.set(0, srcTop, bw, srcBottom)
                dstRect.set(dx, s.top, dx + w, s.bottom)
                canvas.drawBitmap(bmp, srcRect, dstRect, slicePaint)
                if (abs(dx) > 0.5f) {
                    dstRect.offset(if (dx > 0f) -w else w, 0f)
                    canvas.drawBitmap(bmp, srcRect, dstRect, slicePaint)
                }
            }

            if (s.smear) {
                val left = s.smearSrcX.toInt()
                srcRect.set(left, srcTop, max(left + 1, (s.smearSrcX + s.smearSrcW).toInt()), srcBottom)
                val anchor = (s.smearSrcX / sx + dx).coerceIn(0f, w)
                val dir = if (tiltSmearDir != 0f) tiltSmearDir else s.smearDir
                if (dir > 0f) dstRect.set(anchor, s.top, w, s.bottom) else dstRect.set(0f, s.top, anchor, s.bottom)
                if (dstRect.width() > 1f) canvas.drawBitmap(bmp, srcRect, dstRect, slicePaint)
            }

            if (s.chroma > 0f) {
                val m = s.chroma * chromaScale
                val ox = chromaDirX * m
                val oy = chromaDirY * m
                srcRect.set(0, srcTop, bw, srcBottom)
                dstRect.set(dx + ox, s.top + oy, dx + ox + w, s.bottom + oy)
                canvas.drawBitmap(bmp, srcRect, dstRect, redPaint)
                dstRect.offset(-2f * ox, -2f * oy)
                canvas.drawBitmap(bmp, srcRect, dstRect, cyanPaint)
            }
        }

        val bars = (intensity * 5f).toInt()
        for (b in 0 until bars) {
            if (rng.nextFloat() >= 0.35f) continue
            fillPaint.color = FLASH_COLORS[rng.nextInt(FLASH_COLORS.size)]
            fillPaint.alpha = 60 + rng.nextInt(90)
            val y = rng.nextFloat() * h
            canvas.drawRect(0f, y, w, y + (2f + rng.nextFloat() * 14f) * dp, fillPaint)
        }
        val blocks = (intensity * 6f).toInt()
        for (b in 0 until blocks) {
            if (rng.nextFloat() >= 0.3f) continue
            val g = rng.nextInt(256)
            fillPaint.color = Color.rgb(g, g, g)
            val bx = rng.nextFloat() * w
            val by = rng.nextFloat() * h
            canvas.drawRect(bx, by, bx + (8f + rng.nextFloat() * 60f) * dp, by + (2f + rng.nextFloat() * 10f) * dp, fillPaint)
        }
        return true
    }

    private fun rebuildSlices(intensity: Float, w: Float, h: Float, bw: Int, bh: Int) {
        val unit = max(1f, dp / 2f)
        var y = 0f
        var n = 0
        var runLeft = 0
        var runDx = 0f
        var runSmear = false
        var runDir = 1f
        while (y < h && n < MAX_SLICES) {
            val s = slices[n]
            val bandH = (6 + rng.nextInt(23)) * unit
            s.top = y
            s.bottom = min(h, y + bandH)
            if (runLeft <= 0) {
                runLeft = 1 + rng.nextInt(6)
                val displaced = rng.nextFloat() < 0.15f + 0.65f * intensity
                runDx = if (displaced) {
                    val far = if (rng.nextFloat() < 0.15f) 2.2f else 1f
                    (rng.nextFloat() * 2f - 1f + tiltX * 0.8f) * w * (0.03f + 0.27f * intensity) * far
                } else {
                    0f
                }
                runSmear = displaced && rng.nextFloat() < 0.10f + 0.35f * intensity
                runDir = if (rng.nextBoolean()) 1f else -1f
            }
            runLeft--
            s.dx = if (runDx != 0f) runDx + (rng.nextFloat() - 0.5f) * 6f * dp else 0f
            s.smear = runSmear
            s.smearDir = runDir
            if (s.smear) {
                s.smearSrcW = max(1f, bw * (0.002f + rng.nextFloat() * 0.01f))
                s.smearSrcX = rng.nextFloat() * (bw - s.smearSrcW)
            }
            s.chroma = if (rng.nextFloat() < 0.06f + 0.22f * intensity) (2f + rng.nextFloat() * 10f) * dp else 0f
            y = s.bottom
            n++
        }
        sliceCount = n

        sortCount = min(MAX_SORT, 1 + (intensity * 7f).toInt())
        for (i in 0 until sortCount) {
            sortRow[i] = rng.nextInt(bh)
            sortRows[i] = 2 + rng.nextInt(10)
            sortX0[i] = rng.nextInt(max(1, bw / 2))
            sortLen[i] = max(8, ((bw - sortX0[i]) * (0.4f + 0.6f * rng.nextFloat())).toInt())
                .coerceAtMost(bw - sortX0[i])
            sortDescending[i] = if (abs(tiltX) > TILT_DEADZONE) tiltX < 0f else rng.nextBoolean()
        }
    }

    private fun pixelSort(bmp: Bitmap) {
        val bh = bmp.height
        for (i in 0 until sortCount) {
            val x0 = sortX0[i]
            val len = sortLen[i]
            if (len <= 1 || len > rowBuf.size) continue
            val end = min(bh, sortRow[i] + sortRows[i])
            for (row in sortRow[i] until end) {
                bmp.getPixels(rowBuf, 0, len, x0, row, len, 1)
                for (p in 0 until len) {
                    val c = rowBuf[p]
                    val lum = (((c shr 16) and 0xFF) * 77 + ((c shr 8) and 0xFF) * 151 + (c and 0xFF) * 28) shr 8
                    keyBuf[p] = (lum.toLong() shl 32) or (c.toLong() and 0xFFFFFFFFL)
                }
                Arrays.sort(keyBuf, 0, len)
                if (sortDescending[i]) {
                    for (p in 0 until len) rowBuf[p] = keyBuf[len - 1 - p].toInt()
                } else {
                    for (p in 0 until len) rowBuf[p] = keyBuf[p].toInt()
                }
                bmp.setPixels(rowBuf, 0, len, x0, row, len, 1)
            }
        }
    }

    private fun drawLiveScanlines(c: Canvas, t: Long, phase: Int, w: Float, h: Float) {
        if (phase < Timeline.PHASE_BREAK1) return
        if (phase == Timeline.PHASE_RECOVERY && t - Timeline.RECOVERY_START < Timeline.RECOVERY_BLACK_MS) return
        if (phase == Timeline.PHASE_CALM1 || phase == Timeline.PHASE_CALM2) return
        val count = (liveLevel * MAX_LIVE_SCANLINES).toInt()
        for (i in 0 until count) {
            val y = rng.nextFloat() * h
            val thick = (0.6f + rng.nextFloat() * 1.6f) * dp
            fillPaint.color = if (phase == Timeline.PHASE_RECOVERY) Color.WHITE else SCANLINE_COLORS[i % SCANLINE_COLORS.size]
            fillPaint.alpha = (40f + 140f * liveLevel * rng.nextFloat()).toInt()
            val x0 = if (rng.nextFloat() < 0.3f) rng.nextFloat() * w * 0.5f else 0f
            c.drawRect(x0, y, w, y + thick, fillPaint)
        }
    }

    // ---------------------------------------------------------------- benchmark scene

    private fun drawBenchmark(c: Canvas, t: Long, phase: Int, w: Float, h: Float, now: Long) {
        val chaosPhase = phase >= Timeline.PHASE_BREAK1 && phase != Timeline.PHASE_CALM1 && phase != Timeline.PHASE_CALM2
        val chaos = if (chaosPhase) chaosIntensity(t) else 0f
        val pad = 20f * dp
        c.drawColor(BG)

        drawStatusBar(c, t, phase, w)
        val top0 = STATUS_BAR_DP * dp

        // ---- header
        var y = top0 + 34f * dp
        val throttled = chaosPhase
        labelPaint.color = if (throttled && blink(t, 260L)) RED else CYAN
        c.drawText(
            if (throttled) "THERMAL THROTTLING ACTIVE" else "DISPLAY Hz & THERMAL CALIBRATION",
            pad, y, labelPaint
        )
        y += 24f * dp
        bodyPaint.color = TEXT
        c.drawText(deviceLabel, pad, y, bodyPaint)

        // ---- Hz readout
        y += 76f * dp
        val glitchHz = chaosPhase && hash01(t / 110L) < 0.25f + 0.6f * chaos
        val hz = if (glitchHz) 3f + hash01(t / 110L + 9L) * 237f else measuredHz
        val hzText = String.format(Locale.US, "%.1f", hz)
        bigPaint.color = if (glitchHz) RED else TEXT
        c.drawText(hzText, pad, y, bigPaint)
        c.drawText("Hz", pad + bigPaint.measureText(hzText) + 8f * dp, y, unitPaint)

        monoPaint.textAlign = Paint.Align.RIGHT
        monoPaint.color = MUTED
        c.drawText(String.format(Locale.US, "PANEL %.0f Hz", panelHz), w - pad, y - 38f * dp, monoPaint)
        c.drawText(String.format(Locale.US, "JITTER %.2f ms", jitterEmaNs / 1_000_000f), w - pad, y - 20f * dp, monoPaint)
        c.drawText("FRAME #$frameCount", w - pad, y - 2f * dp, monoPaint)
        monoPaint.textAlign = Paint.Align.LEFT

        // ---- refresh sweep / motion grid
        val gTop = h * 0.30f
        val gBottom = h * 0.58f
        rectF.set(pad, gTop, w - pad, gBottom)
        fillPaint.color = PANEL
        c.drawRoundRect(rectF, 14f * dp, 14f * dp, fillPaint)
        c.save()
        c.clipRect(rectF)

        val cell = 28f * dp
        val offset = (t * 0.045f * dp) % cell
        strokePaint.color = GRID
        strokePaint.strokeWidth = 1f * dp
        var gx = rectF.left - cell + offset
        while (gx < rectF.right) {
            c.drawLine(gx, rectF.top, gx, rectF.bottom, strokePaint)
            gx += cell
        }
        var gy = rectF.top - cell + offset * 0.5f
        while (gy < rectF.bottom) {
            c.drawLine(rectF.left, gy, rectF.right, gy, strokePaint)
            gy += cell
        }

        val laneH = rectF.height() / 4f
        val sq = 18f * dp
        val travel = rectF.width() + sq
        for (lane in 0..2) {
            val speed = (0.96f / (1 shl lane)) * dp
            val x = rectF.left - sq + ((t * speed) % travel)
            val cy = rectF.top + laneH * (lane + 1)
            val color = LANE_COLORS[lane]
            for (k in 4 downTo 1) {
                fillPaint.color = color
                fillPaint.alpha = 70 / k
                val tx = x - k * sq * 0.6f
                c.drawRect(tx, cy - sq / 2f, tx + sq, cy + sq / 2f, fillPaint)
            }
            fillPaint.color = color
            c.drawRect(x, cy - sq / 2f, x + sq, cy + sq / 2f, fillPaint)
            monoPaint.color = MUTED
            c.drawText("${960 shr lane} dp/s", rectF.left + 8f * dp, cy - sq / 2f - 6f * dp, monoPaint)
        }

        val sweepX = rectF.left + ((t % SWEEP_PERIOD_MS) / SWEEP_PERIOD_MS.toFloat()) * rectF.width()
        for (k in 0..5) {
            fillPaint.color = CYAN
            fillPaint.alpha = 140 - k * 22
            c.drawRect(sweepX - (k + 1) * 6f * dp, rectF.top, sweepX - k * 6f * dp, rectF.bottom, fillPaint)
        }
        fillPaint.color = Color.WHITE
        c.drawRect(sweepX - 1.5f * dp, rectF.top, sweepX + 1.5f * dp, rectF.bottom, fillPaint)

        if (chaosPhase && blink(t, 180L)) {
            warnPaint.textAlign = Paint.Align.CENTER
            c.drawText("VSYNC LOST", rectF.centerX(), rectF.centerY(), warnPaint)
            warnPaint.textAlign = Paint.Align.LEFT
        }
        c.restore()

        labelPaint.color = MUTED
        c.drawText("REFRESH SWEEP · MOTION CLARITY · TOUCH RESPONSE", pad, gBottom + 20f * dp, labelPaint)

        // ---- thermal panel
        val tTop = h * 0.64f
        val tBottom = h * 0.80f
        rectF.set(pad, tTop, w - pad, tBottom)
        fillPaint.color = PANEL
        c.drawRoundRect(rectF, 14f * dp, 14f * dp, fillPaint)
        val temp = simTemp(t)
        val tempColor = when {
            temp < baseTempC + 6f -> MINT
            temp < baseTempC + 16f -> AMBER
            else -> RED
        }
        labelPaint.color = MUTED
        c.drawText("THERMAL LOAD", pad + 16f * dp, tTop + 26f * dp, labelPaint)
        tempPaint.color = tempColor
        tempPaint.textAlign = Paint.Align.RIGHT
        c.drawText(String.format(Locale.US, "%.1f °C", temp), w - pad - 16f * dp, tTop + 34f * dp, tempPaint)
        tempPaint.textAlign = Paint.Align.LEFT

        val gl = pad + 16f * dp
        val gr = w - pad - 16f * dp
        val gt = tTop + 46f * dp
        val gb = tBottom - 30f * dp
        if (gb > gt) {
            val minT = baseTempC - 2f
            val maxT = baseTempC + 42f
            path.reset()
            for (i in 0 until GRAPH_POINTS) {
                val ts = t - GRAPH_WINDOW_MS + i * GRAPH_WINDOW_MS / (GRAPH_POINTS - 1)
                val v = simTemp(max(0L, ts))
                val px = gl + (gr - gl) * i / (GRAPH_POINTS - 1)
                val py = gb - (gb - gt) * ((v - minT) / (maxT - minT)).coerceIn(0f, 1f)
                if (i == 0) path.moveTo(px, py) else path.lineTo(px, py)
            }
            strokePaint.color = tempColor
            strokePaint.strokeWidth = 2f * dp
            c.drawPath(path, strokePaint)
        }

        val headroom = (1f - (temp - baseTempC) / 40f).coerceIn(0f, 1f)
        val barTop = tBottom - 18f * dp
        rectF.set(gl, barTop, gr, barTop + 6f * dp)
        fillPaint.color = GRID
        c.drawRoundRect(rectF, 3f * dp, 3f * dp, fillPaint)
        rectF.right = gl + (gr - gl) * (1f - headroom)
        fillPaint.color = tempColor
        c.drawRoundRect(rectF, 3f * dp, 3f * dp, fillPaint)

        // ---- progress footer
        val pTop = h * 0.86f
        val status = when (phase) {
            Timeline.PHASE_CLEAN -> "Pass 1/6 · Refresh sweep"
            Timeline.PHASE_CREEP -> "Pass 2/6 · Sustained thermal load"
            Timeline.PHASE_CALM1 -> "Pass 4/6 · Re-syncing panel timing"
            Timeline.PHASE_CALM2 -> "Pass 6/6 · Attempting recovery"
            else -> if (blink(t, 400L)) "ERR_THERMAL_TRIP 0x7F · panel fault" else "Frame pacing unstable"
        }
        bodyPaint.color = if (chaosPhase) RED else TEXT
        c.drawText(status, pad, pTop, bodyPaint)
        val progress = when (phase) {
            Timeline.PHASE_CLEAN, Timeline.PHASE_CREEP ->
                (t / Timeline.BREAK1_START.toFloat()).coerceIn(0f, 0.4f)
            Timeline.PHASE_CALM1 -> 0.6f
            Timeline.PHASE_CALM2 -> 0.9f
            else -> (0.45f + hash01(t / 300L) * 0.45f).coerceIn(0f, 0.99f)
        }
        rectF.set(pad, pTop + 12f * dp, w - pad, pTop + 18f * dp)
        fillPaint.color = GRID
        c.drawRoundRect(rectF, 3f * dp, 3f * dp, fillPaint)
        rectF.right = pad + (w - 2f * pad) * progress
        fillPaint.color = if (chaosPhase) RED else CYAN
        c.drawRoundRect(rectF, 3f * dp, 3f * dp, fillPaint)
        monoPaint.color = MUTED
        c.drawText(
            String.format(Locale.US, "%d%% · do not interrupt calibration", (progress * 100f).toInt()),
            pad, pTop + 38f * dp, monoPaint
        )

        // ---- real touch-response ripples
        for (i in 0 until MAX_RIPPLES) {
            val born = rippleBorn[i]
            if (born == 0L) continue
            val age = now - born
            if (age > RIPPLE_MS) continue
            val k = 1f - age / RIPPLE_MS.toFloat()
            val rx = rippleX[i]
            val ry = rippleY[i]
            strokePaint.color = CYAN
            strokePaint.alpha = (200 * k).toInt()
            strokePaint.strokeWidth = 2f * dp
            c.drawCircle(rx, ry, 10f * dp + age * 0.12f * dp, strokePaint)
            strokePaint.strokeWidth = 1f * dp
            strokePaint.alpha = (90 * k).toInt()
            c.drawLine(0f, ry, w, ry, strokePaint)
            c.drawLine(rx, 0f, rx, h, strokePaint)
            if (age < 260L) {
                monoPaint.color = CYAN
                val latency = 1000f / max(1f, measuredHz) + 2.1f + hash01(born) * 3f
                c.drawText(String.format(Locale.US, "%.1f ms", latency), rx + 14f * dp, ry - 14f * dp, monoPaint)
            }
        }

        // ---- breakdown overlay (baked into the picture so slicing smears it)
        if (chaosPhase) drawBreakdown(c, chaos, w, h)
    }

    private fun simTemp(t: Long): Float {
        val base = baseTempC
        return when (Timeline.phaseAt(t)) {
            Timeline.PHASE_CLEAN -> base + 0.3f * sin(t / 700f)
            Timeline.PHASE_CREEP -> {
                val p = smooth(Timeline.fraction(t, Timeline.CREEP_START, Timeline.BREAK1_START))
                base + 11f * p + 0.2f * sin(t / 500f)
            }
            Timeline.PHASE_CALM1 -> base + 9f + 0.4f * sin(t / 400f) // "settled"
            Timeline.PHASE_CALM2 -> base + 7f
            else -> {
                val p = chaosIntensity(t)
                base + 11f + 30f * p + (hash01(t / 120L) - 0.5f) * 7f * p
            }
        }
    }

    // ---------------------------------------------------------------- status bar

    private fun drawStatusBar(c: Canvas, t: Long, phase: Int, w: Float) {
        val barH = STATUS_BAR_DP * dp
        fillPaint.color = if (phase == Timeline.PHASE_CLEAN || phase == Timeline.PHASE_CREEP) STATUS_BG else 0xFF140A0E.toInt()
        c.drawRect(0f, 0f, w, barH, fillPaint)

        val corrupt = phase >= Timeline.PHASE_BREAK1 && phase != Timeline.PHASE_CALM1 && phase != Timeline.PHASE_CALM2
        val cy = barH * 0.5f + statusPaint.textSize * 0.36f
        val padX = 14f * dp

        // Clock (left).
        val clockStr = clockString(corrupt, t)
        statusPaint.textAlign = Paint.Align.LEFT
        statusPaint.color = STATUS_TEXT
        if (corrupt && hash01(t / 90L) < 0.4f) {
            statusPaint.color = 0xFFFF5566.toInt()
            c.drawText(clockStr, padX + (hash01(t / 90L) - 0.5f) * 6f * dp, cy, statusPaint)
            statusPaint.color = 0xFF33E0FF.toInt()
            c.drawText(clockStr, padX - (hash01(t / 90L) - 0.5f) * 6f * dp, cy, statusPaint)
        } else {
            c.drawText(clockStr, padX, cy, statusPaint)
        }

        // Right cluster: signal, wifi, battery %.
        var rx = w - padX
        statusPaint.textAlign = Paint.Align.RIGHT
        statusPaint.color = STATUS_TEXT
        val battStr = if (corrupt) {
            when (((t / 300L) % 4L).toInt()) {
                0 -> "-1%"
                1 -> "666%"
                2 -> "??%"
                else -> "${(batteryPercent + (hash01(t / 120L) * 40 - 20).toInt()).coerceIn(0, 99)}%"
            }
        } else {
            "${batteryPercent}%${if (charging) "⚡" else ""}"
        }
        c.drawText(battStr, rx, cy, statusPaint)
        rx -= statusPaint.measureText(battStr) + 10f * dp

        // Battery body.
        val bw = 22f * dp
        val bh = 11f * dp
        val bx = rx - bw
        val by = barH * 0.5f - bh * 0.5f
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeWidth = 1.4f * dp
        strokePaint.color = if (corrupt && blink(t, 140L)) RED else STATUS_TEXT
        rectF.set(bx, by, bx + bw, by + bh)
        c.drawRoundRect(rectF, 2f * dp, 2f * dp, strokePaint)
        fillPaint.color = strokePaint.color
        c.drawRect(bx + bw, by + bh * 0.3f, bx + bw + 2f * dp, by + bh * 0.7f, fillPaint)
        val fillFrac = if (corrupt) hash01(t / 200L) else batteryPercent / 100f
        c.drawRect(bx + 1.5f * dp, by + 1.5f * dp, bx + 1.5f * dp + (bw - 3f * dp) * fillFrac, by + bh - 1.5f * dp, fillPaint)
        strokePaint.style = Paint.Style.STROKE
        rx = bx - 10f * dp

        // Wi-Fi arcs.
        val wifiCx = rx - 6f * dp
        strokePaint.color = if (corrupt && hash01(t / 160L) < 0.3f) RED else STATUS_TEXT
        strokePaint.strokeWidth = 1.6f * dp
        for (k in 1..3) {
            val r = k * 3.2f * dp
            rectF.set(wifiCx - r, barH * 0.5f - r, wifiCx + r, barH * 0.5f + r)
            c.drawArc(rectF, 225f, 90f, false, strokePaint)
        }
        fillPaint.color = strokePaint.color
        c.drawCircle(wifiCx, barH * 0.5f + 1f * dp, 1.4f * dp, fillPaint)
        rx = wifiCx - 12f * dp

        // Signal bars.
        val bars = if (corrupt) (hash01(t / 220L) * 5).toInt() else 4
        for (k in 0 until 4) {
            val barW = 3f * dp
            val x = rx - (3 - k) * (barW + 2f * dp)
            val bHt = (4f + k * 2.4f) * dp
            fillPaint.color = if (k < bars) STATUS_TEXT else 0xFF444A52.toInt()
            if (corrupt && k >= bars) fillPaint.color = 0xFF442222.toInt()
            c.drawRect(x, barH * 0.5f + 5f * dp - bHt, x + barW, barH * 0.5f + 5f * dp, fillPaint)
        }
        statusPaint.textAlign = Paint.Align.LEFT
    }

    private fun clockString(corrupt: Boolean, t: Long): String {
        if (corrupt && hash01(t / 250L) < 0.35f) {
            return String.format(Locale.US, "%02d:%02d", rng.nextInt(60), rng.nextInt(60))
        }
        val cal = java.util.Calendar.getInstance()
        return String.format(Locale.US, "%d:%02d", cal.get(java.util.Calendar.HOUR).let { if (it == 0) 12 else it }, cal.get(java.util.Calendar.MINUTE))
    }

    // ---------------------------------------------------------------- breakdown overlay

    private fun ensureBreakdownGeometry(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || (w == breakdownW && h == breakdownH)) return
        breakdownW = w
        breakdownH = h
        val gen = Random(0x5EED1)
        // Cracked LCD: fractures from a random impact point.
        crackPath.reset()
        val ix = gen.nextFloat() * w * 0.6f + w * 0.2f
        val iy = gen.nextFloat() * h * 0.5f + h * 0.25f
        val spokes = 7 + gen.nextInt(4)
        for (s in 0 until spokes) {
            var ang = (s / spokes.toFloat()) * 6.2832f + gen.nextFloat() * 0.5f
            var x = ix
            var y = iy
            crackPath.moveTo(x, y)
            val segs = 3 + gen.nextInt(4)
            var len = (0.10f + gen.nextFloat() * 0.18f) * h
            for (seg in 0 until segs) {
                ang += (gen.nextFloat() - 0.5f) * 0.9f
                x += cos(ang) * len
                y += sin(ang) * len
                crackPath.lineTo(x, y)
                len *= 0.7f
                if (gen.nextFloat() < 0.4f) {
                    // branch
                    val bx = x + cos(ang + 1f) * len
                    val by = y + sin(ang + 1f) * len
                    crackPath.moveTo(x, y)
                    crackPath.lineTo(bx, by)
                    crackPath.moveTo(x, y)
                }
            }
        }
        // Stuck / dead blocks.
        blockCount = 10 + gen.nextInt(MAX_BLOCKS - 10)
        for (i in 0 until blockCount) {
            blockW[i] = (6f + gen.nextFloat() * 26f) * dp
            blockH[i] = (6f + gen.nextFloat() * 20f) * dp
            blockX[i] = gen.nextFloat() * (w - blockW[i])
            blockY[i] = gen.nextFloat() * (h - blockH[i])
            blockColor[i] = BLOCK_COLORS[gen.nextInt(BLOCK_COLORS.size)]
        }
    }

    private fun drawBreakdown(c: Canvas, intensity: Float, w: Float, h: Float) {
        // Stuck pixel blocks reveal progressively.
        val show = (blockCount * intensity).toInt()
        for (i in 0 until show) {
            fillPaint.color = blockColor[i]
            c.drawRect(blockX[i], blockY[i], blockX[i] + blockW[i], blockY[i] + blockH[i], fillPaint)
            // vertical streak below a stuck block
            if (i % 3 == 0) {
                fillPaint.alpha = (120 * intensity).toInt()
                c.drawRect(blockX[i], blockY[i] + blockH[i], blockX[i] + blockW[i], h, fillPaint)
                fillPaint.alpha = 255
            }
        }
        // Cracked LCD fracture lines.
        if (intensity > 0.25f) {
            strokePaint.style = Paint.Style.STROKE
            strokePaint.color = 0xCC000000.toInt()
            strokePaint.strokeWidth = 2.4f * dp
            c.drawPath(crackPath, strokePaint)
            strokePaint.color = (0x66FFFFFF).toInt()
            strokePaint.strokeWidth = 1f * dp
            c.drawPath(crackPath, strokePaint)
        }
    }

    // ---------------------------------------------------------------- phantom touches

    private fun drawGhostTouches(c: Canvas, now: Long, w: Float, h: Float) {
        for (i in 0 until MAX_GHOSTS) {
            val born = ghostBorn[i]
            if (born == 0L) continue
            val age = now - born
            if (age > GHOST_MS) {
                ghostBorn[i] = 0L
                continue
            }
            val k = 1f - age / GHOST_MS.toFloat()
            val gx = ghostX[i]
            val gy = ghostY[i]
            strokePaint.style = Paint.Style.STROKE
            strokePaint.color = 0xFF66FFD0.toInt()
            strokePaint.alpha = (200 * k).toInt()
            strokePaint.strokeWidth = 2f * dp
            c.drawCircle(gx, gy, 8f * dp + age * 0.08f * dp, strokePaint)
            strokePaint.strokeWidth = 1f * dp
            strokePaint.alpha = (120 * k).toInt()
            c.drawLine(gx - 16f * dp, gy, gx + 16f * dp, gy, strokePaint)
            c.drawLine(gx, gy - 16f * dp, gx, gy + 16f * dp, strokePaint)
            ghostPaint.alpha = (220 * k).toInt()
            c.drawText("TOUCH_GHOST", gx + 12f * dp, gy - 10f * dp, ghostPaint)
            c.drawText(String.format(Locale.US, "x%.0f y%.0f", gx, gy), gx + 12f * dp, gy + 2f * dp, ghostPaint)
        }
    }

    private fun spawnGhost(x: Float, y: Float, now: Long) {
        ghostX[ghostCursor] = x
        ghostY[ghostCursor] = y
        ghostBorn[ghostCursor] = now
        ghostCursor = (ghostCursor + 1) % MAX_GHOSTS
    }

    // ---------------------------------------------------------------- stacking pop-ups

    private fun spawnPopup(now: Long) {
        var slot = -1
        for (i in 0 until MAX_POPUPS) {
            if (!popupActive[i]) {
                slot = i
                break
            }
        }
        if (slot == -1) {
            slot = popupCursor
            popupCursor = (popupCursor + 1) % MAX_POPUPS
        }
        popupActive[slot] = true
        popupBorn[slot] = now
        popupX[slot] = hash01(now * 31L + slot) // 0..1 fraction, resolved at draw
        popupY[slot] = hash01(now * 17L + slot * 7L)
        popupAngle[slot] = (hash01(now * 13L + slot) - 0.5f) * 10f // crooked, degrees
        popupText[slot] = rng.nextInt(POPUP_APPS.size)
    }

    private fun clearPopups() {
        for (i in 0 until MAX_POPUPS) popupActive[i] = false
    }

    /**
     * Stacking crash dialogs styled like real Android "<app> keeps stopping" / "isn't responding"
     * cards. They are non-interactive clutter — the run continues on its timer regardless.
     */
    private fun drawPopups(c: Canvas, now: Long, w: Float, h: Float) {
        val cardW = min(w * 0.86f, 330f * dp)
        val spanX = w - cardW
        val spanY = h * 0.60f
        val top0 = h * 0.14f
        for (i in 0 until MAX_POPUPS) {
            if (!popupActive[i]) continue
            val idx = popupText[i]
            val anr = idx % 3 == 0
            val app = POPUP_APPS[idx]
            val cardH = if (anr) 150f * dp else 120f * dp
            val age = now - popupBorn[i]
            val appear = (age / 160f).coerceIn(0f, 1f)
            val left = popupX[i] * spanX
            val top = top0 + popupY[i] * spanY
            c.save()
            c.rotate(popupAngle[i], left + cardW / 2f, top + cardH / 2f)
            c.translate(0f, (1f - appear) * 10f * dp)

            // elevation shadow
            fillPaint.color = 0x55000000
            rectF.set(left - 2f * dp, top + 4f * dp, left + cardW + 2f * dp, top + cardH + 6f * dp)
            c.drawRoundRect(rectF, 28f * dp, 28f * dp, fillPaint)
            // Material surface
            fillPaint.color = DIALOG_BG
            rectF.set(left, top, left + cardW, top + cardH)
            c.drawRoundRect(rectF, 28f * dp, 28f * dp, fillPaint)

            val padL = left + 24f * dp
            // app icon (rounded square with the first letter)
            val iconC = APP_COLORS[idx % APP_COLORS.size]
            fillPaint.color = iconC
            val iy = top + 24f * dp
            rectF.set(padL, iy, padL + 34f * dp, iy + 34f * dp)
            c.drawRoundRect(rectF, 9f * dp, 9f * dp, fillPaint)
            bangPaint.color = Color.WHITE
            bangPaint.textSize = 18f * dp
            c.drawText(app.first().uppercase(Locale.US), padL + 17f * dp, iy + 24f * dp, bangPaint)

            // title
            popupTitlePaint.color = DIALOG_TEXT
            val title = if (anr) "$app isn't responding" else "$app keeps stopping"
            c.drawText(title, padL + 46f * dp, top + 34f * dp, popupTitlePaint)

            // message
            popupBodyPaint.color = 0xFFC7C5CA.toInt()
            if (anr) {
                c.drawText("Do you want to close it?", padL + 46f * dp, top + 56f * dp, popupBodyPaint)
            }

            // flat text buttons, bottom-right
            val btnY = top + cardH - 20f * dp
            val accent = POPUP_ACCENT
            val muted = 0xFFC7C5CA.toInt()
            popupBtnPaint.textAlign = Paint.Align.RIGHT
            val primary = if (anr) "Close app" else "Close"
            val secondary = if (anr) "Wait" else "App info"
            popupBtnPaint.color = accent
            c.drawText(primary, left + cardW - 24f * dp, btnY, popupBtnPaint)
            val pw = popupBtnPaint.measureText(primary)
            popupBtnPaint.color = muted
            c.drawText(secondary, left + cardW - 24f * dp - pw - 28f * dp, btnY, popupBtnPaint)
            popupBtnPaint.textAlign = Paint.Align.LEFT
            c.restore()
        }
    }

    // ---------------------------------------------------------------- false-calm banners

    private fun drawCalmBanner(c: Canvas, t: Long, phase: Int, w: Float, h: Float) {
        when (phase) {
            Timeline.PHASE_CALM1 -> {
                val a = Timeline.fraction(t, Timeline.CALM1_START, Timeline.CALM1_START + 400L)
                fillPaint.color = 0xAA0A140E.toInt()
                fillPaint.alpha = (150 * a).toInt()
                c.drawRect(0f, h * 0.42f, w, h * 0.58f, fillPaint)
                bannerPaint.color = MINT
                bannerPaint.alpha = (255 * a).toInt()
                c.drawText("DIAGNOSTIC_OK", w / 2f, h * 0.5f, bannerPaint)
                bannerSubPaint.alpha = (255 * a).toInt()
                c.drawText("panel re-synced · thermal nominal · resuming", w / 2f, h * 0.5f + 22f * dp, bannerSubPaint)
            }
            Timeline.PHASE_CALM2 -> {
                bannerPaint.color = CYAN
                bannerPaint.alpha = 200
                c.drawText("RESET OK", w / 2f, h * 0.5f, bannerPaint)
                bannerSubPaint.alpha = 200
                c.drawText("reinitialising display driver...", w / 2f, h * 0.5f + 22f * dp, bannerSubPaint)
            }
        }
    }

    // ---------------------------------------------------------------- thermal-kill collapse

    /**
     * PHASE_SHUTDOWN: a red "CRITICAL THERMAL SHUTDOWN" warning with a 3-2-1 countdown, then the
     * whole picture collapses like a dying CRT — vertical squash to a bright line, then that line
     * shrinks to a dot, then black — handing off to the recovery bootloop. Never leaves the window.
     */
    private fun drawShutdownFrame(canvas: Canvas, t: Long, now: Long, w: Float, h: Float) {
        val local = t - Timeline.SHUTDOWN_START
        val dur = Timeline.RECOVERY_START - Timeline.SHUTDOWN_START
        val collapseStart = dur - COLLAPSE_MS

        // Record the (chaotic) benchmark so the collapse has real content to crush.
        val rec = picture.beginRecording(width, height)
        drawBenchmark(rec, Timeline.SHUTDOWN_START - 1, Timeline.PHASE_CHAOS, w, h, now)
        picture.endRecording()

        if (local < collapseStart) {
            // Warning phase: chaotic picture under a pulsing red overlay + countdown.
            composeSliced(canvas, now, 1f, false, w, h)
            val pulse = 0.5f + 0.5f * sin(local / 70f)
            fillPaint.color = Color.RED
            fillPaint.alpha = (90 + 90 * pulse).toInt()
            canvas.drawRect(0f, 0f, w, h, fillPaint)
            // vignette
            fillPaint.color = Color.BLACK
            fillPaint.alpha = 120
            canvas.drawRect(0f, 0f, w, h * 0.12f, fillPaint)
            canvas.drawRect(0f, h * 0.88f, w, h, fillPaint)

            val cy = h * 0.42f
            shutdownPaint.textSize = 24f * dp
            canvas.drawText("⚠ CRITICAL THERMAL SHUTDOWN", w / 2f, cy, shutdownPaint)
            shutdownPaint.textSize = 14f * dp
            canvas.drawText("junction temp exceeded safe limit", w / 2f, cy + 26f * dp, shutdownPaint)
            val remain = 3 - (local * 3 / collapseStart).toInt()
            countdownPaint.alpha = 255
            canvas.drawText(remain.coerceAtLeast(1).toString(), w / 2f, h * 0.68f, countdownPaint)
        } else {
            canvas.drawColor(Color.BLACK)
            val k = ((local - collapseStart).toFloat() / COLLAPSE_MS).coerceIn(0f, 1f)
            if (k < 0.62f) {
                // Vertical squash to a thin bright band at centre.
                val kk = k / 0.62f
                val scaleY = (1f - kk).coerceAtLeast(0.012f)
                val bandH = h * scaleY
                canvas.save()
                canvas.clipRect(0f, h / 2f - bandH / 2f, w, h / 2f + bandH / 2f)
                canvas.save()
                canvas.scale(1f, scaleY, w / 2f, h / 2f)
                canvas.drawPicture(picture)
                canvas.restore()
                // brighten toward white as it thins
                fillPaint.color = Color.WHITE
                fillPaint.alpha = (kk * 210).toInt()
                canvas.drawRect(0f, h / 2f - bandH / 2f, w, h / 2f + bandH / 2f, fillPaint)
                canvas.restore()
            } else {
                // Bright horizontal line shrinking to a dot.
                val kk = (k - 0.62f) / 0.38f
                val lineW = w * (1f - kk)
                val cxp = w / 2f
                val cyp = h / 2f
                val half = max(1f * dp, 3f * dp * (1f - kk))
                fillPaint.color = Color.WHITE
                fillPaint.alpha = 255
                canvas.drawRect(cxp - lineW / 2f, cyp - half, cxp + lineW / 2f, cyp + half, fillPaint)
                // glow
                fillPaint.alpha = 90
                canvas.drawRect(cxp - lineW / 2f, cyp - half * 3f, cxp + lineW / 2f, cyp + half * 3f, fillPaint)
                if (kk > 0.9f) {
                    val dot = (1f - kk) / 0.1f
                    fillPaint.alpha = (255 * dot).toInt()
                    canvas.drawCircle(cxp, cyp, 3f * dp * dot, fillPaint)
                }
            }
        }
    }

    // ---------------------------------------------------------------- maze mini-game

    private fun generateMaze(w: Float, h: Float) {
        mazeGenW = w.toInt()
        mazeGenH = h.toInt()
        mazeHalfW = (min(w, h) * 0.045f).coerceIn(15f * dp, 26f * dp)
        mazeStartRadius = mazeHalfW * 1.7f
        mazeExitRadius = mazeHalfW * 1.5f
        val gen = Random(0x1A2E + w.toInt() * 31L + h.toInt())
        val margin = 26f * dp + mazeHalfW
        val left = margin
        val right = w - margin
        val topY = h * 0.17f
        val exitY = h * 0.85f
        fun lane(j: Float) = topY + (exitY - topY) * j + (gen.nextFloat() - 0.5f) * (exitY - topY) * 0.06f
        val y0 = topY
        val y1 = lane(0.26f)
        val y2 = lane(0.52f)
        val y3 = lane(0.78f)
        val y4 = exitY
        // Snake: top-right down to bottom-left. Start node is top-right (clear of the escape zone).
        val pts = floatArrayOf(
            right, y0, right, y1, left, y1, left, y2,
            right, y2, right, y3, left, y3, left, y4
        )
        System.arraycopy(pts, 0, mazePts, 0, pts.size)
        mazePtCount = pts.size / 2
        mazePlayerX = pts[0]
        mazePlayerY = pts[1]
        mazeArmed = false
        mazeProgress = 0f
    }

    private fun mazeStartX() = mazePts[0]
    private fun mazeStartY() = mazePts[1]
    private fun mazeExitX() = mazePts[(mazePtCount - 1) * 2]
    private fun mazeExitY() = mazePts[(mazePtCount - 1) * 2 + 1]

    private fun mazeDown(x: Float, y: Float) {
        if (mazeReported || mazePtCount == 0) return
        if (hypot(x - mazeStartX(), y - mazeStartY()) <= mazeStartRadius) {
            mazeArmed = true
            mazePlayerX = x
            mazePlayerY = y
        }
    }

    private fun mazeMove(x: Float, y: Float) {
        if (!mazeArmed || mazeReported || mazePtCount == 0) return
        mazePlayerX = x
        mazePlayerY = y
        val d = distToPath(x, y)
        if (hypot(x - mazeExitX(), y - mazeExitY()) <= mazeExitRadius) {
            reportMaze(true)
        } else if (d > mazeHalfW) {
            reportMaze(false)
        }
    }

    private fun mazeUp() {
        // Lifting off before the exit isn't death — grab the start node to try again.
        if (!mazeReported) mazeArmed = false
    }

    private fun reportMaze(win: Boolean) {
        if (mazeReported) return
        mazeReported = true
        mazeArmed = false
        listener?.onMazeOutcome(win)
    }

    /** Min distance from (x,y) to the corridor polyline; also updates [mazeProgress] 0..1. */
    private fun distToPath(x: Float, y: Float): Float {
        var best = Float.MAX_VALUE
        var bestProgress = 0f
        val segs = mazePtCount - 1
        for (i in 0 until segs) {
            val ax = mazePts[i * 2]
            val ay = mazePts[i * 2 + 1]
            val bx = mazePts[i * 2 + 2]
            val by = mazePts[i * 2 + 3]
            val dx = bx - ax
            val dy = by - ay
            val len2 = dx * dx + dy * dy
            val tt = if (len2 <= 0f) 0f else (((x - ax) * dx + (y - ay) * dy) / len2).coerceIn(0f, 1f)
            val px = ax + dx * tt
            val py = ay + dy * tt
            val d = hypot(x - px, y - py)
            if (d < best) {
                best = d
                bestProgress = (i + tt) / segs
            }
        }
        mazeProgress = bestProgress
        return best
    }

    private fun drawMazeFrame(c: Canvas, t: Long, now: Long, w: Float, h: Float) {
        if (mazeGenW != w.toInt() || mazeGenH != h.toInt()) {
            generateMaze(w, h)
            mazeFadeInStart = now
        }
        c.drawColor(0xFF05070A.toInt())

        // Creeping static at the edges, worse as the deadline nears.
        val remain = ((Timeline.JUMPSCARE_START - t) / 1000f).coerceAtLeast(0f)
        val urgency = (1f - (remain / 28f)).coerceIn(0f, 1f)
        val edge = (6 + (urgency * 22f).toInt())
        for (i in 0 until edge) {
            fillPaint.color = if (rng.nextBoolean()) 0xFF101418.toInt() else Color.BLACK
            val ex = rng.nextFloat() * w
            val ey = rng.nextFloat() * h
            val near = min(min(ex, w - ex), min(ey, h - ey))
            if (near > w * 0.12f && rng.nextFloat() > urgency) continue
            c.drawRect(ex, ey, ex + (4f + rng.nextFloat() * 30f) * dp, ey + (2f + rng.nextFloat() * 6f) * dp, fillPaint)
        }

        // Corridor (the "safe" channel).
        path.reset()
        path.moveTo(mazePts[0], mazePts[1])
        for (i in 1 until mazePtCount) path.lineTo(mazePts[i * 2], mazePts[i * 2 + 1])
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeJoin = Paint.Join.ROUND
        strokePaint.strokeWidth = mazeHalfW * 2f
        strokePaint.color = 0xFF141E28.toInt()
        c.drawPath(path, strokePaint)
        strokePaint.strokeWidth = mazeHalfW * 1.1f
        strokePaint.color = 0xFF1E2E3C.toInt()
        c.drawPath(path, strokePaint)
        // travelling "signal" pulse along the path
        strokePaint.strokeWidth = 2f * dp
        strokePaint.color = CYAN
        strokePaint.alpha = 60
        c.drawPath(path, strokePaint)
        strokePaint.alpha = 255

        // Lurking eyes near the exit that open as you progress (dread).
        if (mazeArmed && mazeProgress > 0.25f) {
            val a = ((mazeProgress - 0.25f) / 0.75f).coerceIn(0f, 1f)
            val ex = mazeExitX()
            val ey = mazeExitY() + 60f * dp
            fillPaint.color = RED
            fillPaint.alpha = (120 * a * (0.5f + 0.5f * sin(now / 120f))).toInt().coerceIn(0, 255)
            c.drawCircle(ex - 10f * dp, ey, 4f * dp, fillPaint)
            c.drawCircle(ex + 10f * dp, ey, 4f * dp, fillPaint)
            fillPaint.alpha = 255
        }

        // Exit node.
        fillPaint.color = 0xFF3A0E12.toInt()
        c.drawCircle(mazeExitX(), mazeExitY(), mazeExitRadius, fillPaint)
        strokePaint.color = RED
        strokePaint.strokeWidth = 2f * dp
        c.drawCircle(mazeExitX(), mazeExitY(), mazeExitRadius, strokePaint)
        monoPaint.color = RED
        monoPaint.textAlign = Paint.Align.CENTER
        c.drawText("EXIT", mazeExitX(), mazeExitY() + mazeExitRadius + 16f * dp, monoPaint)
        monoPaint.textAlign = Paint.Align.LEFT

        // Start node (pulses until grabbed).
        val pulse = 0.5f + 0.5f * sin(now / 200f)
        fillPaint.color = MINT
        fillPaint.alpha = if (mazeArmed) 120 else (160 + 80 * pulse).toInt().coerceIn(0, 255)
        c.drawCircle(mazeStartX(), mazeStartY(), mazeStartRadius * (if (mazeArmed) 0.6f else 0.8f + 0.2f * pulse), fillPaint)
        fillPaint.alpha = 255

        // Player node.
        if (mazeArmed) {
            fillPaint.color = CYAN
            fillPaint.alpha = 70
            c.drawCircle(mazePlayerX, mazePlayerY, mazeHalfW * 1.4f, fillPaint)
            fillPaint.alpha = 255
            c.drawCircle(mazePlayerX, mazePlayerY, 7f * dp, fillPaint)
        }

        // Fade-in from black.
        val fade = ((now - mazeFadeInStart) / 500f).coerceIn(0f, 1f)
        if (fade < 1f) {
            fillPaint.color = Color.BLACK
            fillPaint.alpha = ((1f - fade) * 255f).toInt()
            c.drawRect(0f, 0f, w, h, fillPaint)
            fillPaint.alpha = 255
        }

        // HUD.
        bannerSubPaint.color = if (urgency > 0.78f && blink(t, 180L)) RED else MUTED
        val hud = if (mazeArmed) "KEEP THE NODE ON THE PATH — DON'T LET GO" else "HOLD THE NODE · TRACE THE PATH TO THE EXIT"
        c.drawText(hud, w / 2f, h * 0.09f, bannerSubPaint)
        monoPaint.color = if (urgency > 0.78f) RED else MUTED
        monoPaint.textAlign = Paint.Align.CENTER
        c.drawText(String.format(Locale.US, "SIGNAL LOST IN %02ds", remain.toInt()), w / 2f, h * 0.12f, monoPaint)
        monoPaint.textAlign = Paint.Align.LEFT
    }

    // ---------------------------------------------------------------- jumpscare

    private fun drawJumpscare(c: Canvas, t: Long, now: Long, w: Float, h: Float) {
        val local = t - Timeline.JUMPSCARE_START
        // Strobe between a bright face and inverted noise.
        val bright = (now / 45L) % 2L == 0L
        c.drawColor(if (bright) 0xFF120000.toInt() else Color.BLACK)

        // full-screen noise
        val n = 90
        for (i in 0 until n) {
            val g = rng.nextInt(256)
            fillPaint.color = Color.rgb(g, g, g)
            fillPaint.alpha = 40 + rng.nextInt(120)
            val y = rng.nextFloat() * h
            c.drawRect(0f, y, w, y + (1f + rng.nextFloat() * 5f) * dp, fillPaint)
        }
        fillPaint.alpha = 255

        val cx = w / 2f + (rng.nextFloat() - 0.5f) * 14f * dp
        val cy = h * 0.44f + (rng.nextFloat() - 0.5f) * 14f * dp
        val u = min(w, h) / 200f
        val jumpDur = (Timeline.REBOOT_START - Timeline.JUMPSCARE_START).toFloat()
        val grow = 1f + (local / jumpDur) * 0.4f
        c.save()
        c.translate(cx, cy)
        c.scale(grow, grow)

        // Head.
        fillPaint.color = if (bright) 0xFFE8E2D0.toInt() else 0xFF20242A.toInt()
        rectF.set(-55f * u, -70f * u, 55f * u, 55f * u)
        c.drawRoundRect(rectF, 30f * u, 36f * u, fillPaint)
        // Jaw.
        path.reset()
        path.moveTo(-40f * u, 40f * u)
        path.lineTo(0f, 80f * u)
        path.lineTo(40f * u, 40f * u)
        path.close()
        c.drawPath(path, fillPaint)

        // Eyes: hollow glowing sockets.
        fillPaint.color = Color.BLACK
        c.drawOval(rectFof(-38f * u, -34f * u, -8f * u, 4f * u), fillPaint)
        c.drawOval(rectFof(8f * u, -34f * u, 38f * u, 4f * u), fillPaint)
        fillPaint.color = if (bright) RED else 0xFFFF2020.toInt()
        c.drawCircle(-23f * u, -15f * u, 7f * u, fillPaint)
        c.drawCircle(23f * u, -15f * u, 7f * u, fillPaint)
        // glow
        fillPaint.alpha = 90
        c.drawCircle(-23f * u, -15f * u, 14f * u, fillPaint)
        c.drawCircle(23f * u, -15f * u, 14f * u, fillPaint)
        fillPaint.alpha = 255

        // Mouth: jagged teeth.
        fillPaint.color = Color.BLACK
        rectF.set(-34f * u, 14f * u, 34f * u, 44f * u)
        c.drawRect(rectF, fillPaint)
        fillPaint.color = if (bright) 0xFFD8D2C0.toInt() else 0xFF30343A.toInt()
        var tx = -34f * u
        var downTooth = true
        while (tx < 34f * u) {
            path.reset()
            if (downTooth) {
                path.moveTo(tx, 14f * u)
                path.lineTo(tx + 6f * u, 30f * u)
                path.lineTo(tx + 12f * u, 14f * u)
            } else {
                path.moveTo(tx, 44f * u)
                path.lineTo(tx + 6f * u, 28f * u)
                path.lineTo(tx + 12f * u, 44f * u)
            }
            path.close()
            c.drawPath(path, fillPaint)
            tx += 12f * u
            downTooth = !downTooth
        }

        // Cracks across the face.
        strokePaint.style = Paint.Style.STROKE
        strokePaint.color = Color.BLACK
        strokePaint.strokeWidth = 1.6f * u
        c.drawLine(-20f * u, -70f * u, -10f * u, 55f * u, strokePaint)
        c.drawLine(30f * u, -60f * u, 10f * u, 20f * u, strokePaint)
        c.restore()

        // Chromatic tear bars over the whole thing.
        for (i in 0 until 10) {
            fillPaint.color = if (rng.nextBoolean()) 0xFFFF0040.toInt() else 0xFF00FFFF.toInt()
            fillPaint.alpha = 50 + rng.nextInt(90)
            val y = rng.nextFloat() * h
            c.drawRect(0f, y, w, y + (3f + rng.nextFloat() * 16f) * dp, fillPaint)
        }
        fillPaint.alpha = 255
    }

    private fun rectFof(l: Float, t: Float, r: Float, b: Float): RectF {
        rectF.set(l, t, r, b)
        return rectF
    }

    // ---------------------------------------------------------------- fake reboot

    private fun drawReboot(c: Canvas, t: Long, w: Float, h: Float) {
        c.drawColor(Color.BLACK)
        val local = t - Timeline.REBOOT_START
        if (local < 500L) return // screen "off"

        val cx = w / 2f
        // Manufacturer wordmark.
        c.drawText(manufacturerLabel, cx, h * 0.42f, logoPaint)

        // Spinner.
        val cy = h * 0.60f
        val r = min(w, h) * 0.05f
        strokePaint.style = Paint.Style.STROKE
        strokePaint.strokeCap = Paint.Cap.ROUND
        strokePaint.strokeWidth = 3f * dp
        strokePaint.color = 0xFF3A3A3A.toInt()
        c.drawCircle(cx, cy, r, strokePaint)
        strokePaint.color = Color.WHITE
        val sweep = 70f
        val start = (local / 3f) % 360f
        rectF.set(cx - r, cy - r, cx + r, cy + r)
        c.drawArc(rectF, start, sweep, false, strokePaint)

        monoPaint.color = 0xFF9AA0A6.toInt()
        monoPaint.textAlign = Paint.Align.CENTER
        val dots = ".".repeat(((local / 400L) % 4L).toInt())
        c.drawText("Starting Android$dots", cx, h * 0.72f, monoPaint)
        monoPaint.textAlign = Paint.Align.LEFT

        // Fade to black right before the reveal.
        val dur = Timeline.REVEAL_AT - Timeline.REBOOT_START
        val fadeStart = dur - 400L
        if (local > fadeStart) {
            fillPaint.color = Color.BLACK
            fillPaint.alpha = (((local - fadeStart) / 400f) * 255f).toInt().coerceIn(0, 255)
            c.drawRect(0f, 0f, w, h, fillPaint)
            fillPaint.alpha = 255
        }
    }

    // ---------------------------------------------------------------- fake system dialog

    private fun drawSystemDialog(c: Canvas, t: Long, w: Float, h: Float) {
        dialogVisible = t >= Timeline.DIALOG_AT && t < Timeline.DIALOG_AT + DIALOG_WINDOW_MS && !dialogDismissed
        if (!dialogVisible) return
        val appear = ((t - Timeline.DIALOG_AT) / 180f).coerceIn(0f, 1f)

        fillPaint.color = Color.BLACK
        fillPaint.alpha = (130 * appear).toInt()
        c.drawRect(0f, 0f, w, h, fillPaint)

        val cardW = min(w - 48f * dp, 340f * dp)
        val cardH = 160f * dp
        val jitter = if (hash01(t / 70L + 1234L) < 0.08f) (hash01(t / 70L) - 0.5f) * 10f * dp else 0f
        val left = (w - cardW) / 2f + jitter
        val top = (h - cardH) / 2f + (1f - appear) * 12f * dp
        rectF.set(left, top, left + cardW, top + cardH)
        fillPaint.color = DIALOG_BG
        fillPaint.alpha = (255 * appear).toInt()
        c.drawRoundRect(rectF, 28f * dp, 28f * dp, fillPaint)

        val a = (255 * appear).toInt()
        dialogTitlePaint.color = DIALOG_TEXT
        dialogTitlePaint.alpha = a
        c.drawText("System UI isn't responding", left + 24f * dp, top + 44f * dp, dialogTitlePaint)
        dialogItemPaint.color = 0xFFC7C5CA.toInt()
        dialogItemPaint.alpha = a
        c.drawText("Do you want to close it?", left + 24f * dp, top + 74f * dp, dialogItemPaint)

        // Flat text buttons, bottom-right (Material).
        val btnBaseline = top + cardH - 22f * dp
        popupBtnPaint.textAlign = Paint.Align.RIGHT
        popupBtnPaint.alpha = a
        popupBtnPaint.color = POPUP_ACCENT
        val closeLabel = "Close app"
        c.drawText(closeLabel, left + cardW - 24f * dp, btnBaseline, popupBtnPaint)
        val closeW = popupBtnPaint.measureText(closeLabel)
        popupBtnPaint.color = 0xFFC7C5CA.toInt()
        val waitLabel = "Wait"
        c.drawText(waitLabel, left + cardW - 24f * dp - closeW - 28f * dp, btnBaseline, popupBtnPaint)
        val waitW = popupBtnPaint.measureText(waitLabel)
        popupBtnPaint.textAlign = Paint.Align.LEFT
        popupBtnPaint.alpha = 255

        // Generous tap targets around each label.
        val btnTop = top + cardH - 46f * dp
        val btnBottom = top + cardH
        val closeRight = left + cardW - 8f * dp
        val closeLeft = closeRight - closeW - 32f * dp
        closeRect.set(closeLeft, btnTop, closeRight, btnBottom)
        val waitRight = closeLeft - 8f * dp
        waitRect.set(waitRight - waitW - 32f * dp, btnTop, waitRight, btnBottom)
    }

    // ---------------------------------------------------------------- recovery scene

    private fun drawRecovery(c: Canvas, t: Long, w: Float, h: Float) {
        c.drawColor(Color.BLACK)
        val local = t - Timeline.RECOVERY_START
        if (local < Timeline.RECOVERY_BLACK_MS) return

        if (t >= Timeline.GLITCH_LOOP_START && t < Timeline.GLITCH_LOOP_END) {
            val g = t - Timeline.GLITCH_LOOP_START
            if (g < Timeline.GLITCH_FLASH_MS) {
                c.drawColor(0xFFDADADA.toInt())
                return
            }
            if (g < Timeline.GLITCH_FLASH_MS + Timeline.GLITCH_BLACK_MS) return
            c.drawText(manufacturerLabel, w / 2f, h / 2f, logoPaint)
            return
        }

        val cx = w / 2f
        val cy = h * 0.40f
        val u = min(w, h) / 240f
        drawRobot(c, cx, cy, u, t)
        c.drawText("No command.", cx, cy + 52f * u, recoveryTextPaint)

        val shown = if (t >= Timeline.GLITCH_LOOP_END) {
            ((t - Timeline.GLITCH_LOOP_END) / 110L).toInt() + 1
        } else {
            ((local - Timeline.RECOVERY_BLACK_MS) / 240L).toInt() + 1
        }
        val visible = min(recoveryLines.size, shown)
        val first = max(0, visible - MAX_LOG_LINES)
        val lineH = logPaint.textSize * 1.4f
        var y = h - 36f * dp - (visible - first - 1) * lineH
        for (i in first until visible) {
            val line = recoveryLines[i]
            logPaint.color = if (line.startsWith("E:")) 0xFFFFC107.toInt() else 0xFF9E9E9E.toInt()
            c.drawText(line, 16f * dp, y, logPaint)
            y += lineH
        }

        val fadeStart = Timeline.CALM2_START - Timeline.FADE_OUT_MS
        if (t > fadeStart) {
            fillPaint.color = Color.BLACK
            fillPaint.alpha = (((t - fadeStart) / Timeline.FADE_OUT_MS.toFloat()) * 255f).toInt().coerceIn(0, 255)
            c.drawRect(0f, 0f, w, h, fillPaint)
        }
    }

    private fun drawRobot(c: Canvas, cx: Float, cy: Float, u: Float, t: Long) {
        c.save()
        c.translate(cx, cy)

        fillPaint.color = ROBOT_GREEN
        rectF.set(-40f * u, -12f * u, 40f * u, 22f * u)
        c.drawRoundRect(rectF, 8f * u, 8f * u, fillPaint)
        rectF.set(-60f * u, -11f * u, -28f * u, 21f * u)
        c.drawArc(rectF, 90f, 180f, true, fillPaint)
        rectF.set(42f * u, -8f * u, 54f * u, 1f * u)
        c.drawRoundRect(rectF, 4f * u, 4f * u, fillPaint)
        rectF.set(42f * u, 9f * u, 54f * u, 18f * u)
        c.drawRoundRect(rectF, 4f * u, 4f * u, fillPaint)
        rectF.set(-34f * u, -22f * u, -22f * u, -14f * u)
        c.drawRoundRect(rectF, 4f * u, 4f * u, fillPaint)
        rectF.set(-34f * u, 24f * u, -22f * u, 32f * u)
        c.drawRoundRect(rectF, 4f * u, 4f * u, fillPaint)

        strokePaint.style = Paint.Style.STROKE
        strokePaint.color = ROBOT_GREEN
        strokePaint.strokeWidth = 2.2f * u
        c.drawLine(-57f * u, -4f * u, -66f * u, -10f * u, strokePaint)
        c.drawLine(-57f * u, 14f * u, -66f * u, 20f * u, strokePaint)

        fillPaint.color = Color.BLACK
        c.drawCircle(-50f * u, -1f * u, 2.2f * u, fillPaint)
        c.drawCircle(-50f * u, 11f * u, 2.2f * u, fillPaint)

        fillPaint.color = 0xFF1B2410.toInt()
        c.drawRect(-14f * u, -12f * u, 14f * u, -5f * u, fillPaint)

        c.save()
        c.rotate(-40f, -14f * u, -12f * u)
        fillPaint.color = ROBOT_GREEN_LIGHT
        c.drawRect(-14f * u, -15f * u, 14f * u, -12f * u, fillPaint)
        c.restore()

        val bob = sin(t / 320f) * 1.5f * u
        path.reset()
        path.moveTo(0f, -60f * u + bob)
        path.lineTo(-15f * u, -34f * u + bob)
        path.lineTo(15f * u, -34f * u + bob)
        path.close()
        fillPaint.color = WARNING_RED
        c.drawPath(path, fillPaint)
        bangPaint.color = Color.WHITE
        bangPaint.textSize = 18f * u
        c.drawText("!", 0f, -37f * u + bob, bangPaint)

        c.restore()
    }

    // ---------------------------------------------------------------- overlays

    private fun drawOverrideFlash(c: Canvas, now: Long, w: Float, h: Float) {
        if ((now / 60L) % 3L == 0L) return
        val top = h * 0.30f
        fillPaint.color = Color.BLACK
        fillPaint.alpha = 230
        c.drawRect(0f, top, w, top + 56f * dp, fillPaint)
        overridePaint.color = if ((now / 90L) % 2L == 0L) RED else Color.WHITE
        c.drawText("INPUT_OVERRIDDEN", w / 2f, top + 26f * dp, overridePaint)
        monoPaint.color = MUTED
        monoPaint.textAlign = Paint.Align.CENTER
        c.drawText("KEYCODE_BACK → calibration_lock", w / 2f, top + 46f * dp, monoPaint)
        monoPaint.textAlign = Paint.Align.LEFT
    }

    // ==========================================================================================
    // Touch
    // ==========================================================================================

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!running) return super.onTouchEvent(event)
        val now = SystemClock.uptimeMillis()
        val inMaze = Timeline.phaseAt(clock()) == Timeline.PHASE_MAZE
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                val x = event.getX(i)
                val y = event.getY(i)
                // The hidden escape is always checked first, in every phase.
                if (x <= escapeZonePx && y <= escapeZonePx) {
                    registerEscapeTap(now)
                    return true
                }
                if (inMaze) {
                    mazeDown(x, y)
                    return true
                }
                if (dialogVisible) {
                    if (closeRect.contains(x, y)) {
                        pressDialog(closeApp = true, now = now)
                        return true
                    }
                    if (waitRect.contains(x, y)) {
                        pressDialog(closeApp = false, now = now)
                        return true
                    }
                }
                addRipple(x, y, now)
                if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                    trackingPointerId = event.getPointerId(i)
                    lastTouchX = x
                    lastTouchY = y
                    lastMoveEventTime = event.eventTime
                    dragTravel = 0f
                }
            }

            MotionEvent.ACTION_MOVE -> {
                if (inMaze) {
                    val idx = event.findPointerIndex(event.getPointerId(0))
                    if (idx >= 0) {
                        for (hIdx in 0 until event.historySize) {
                            mazeMove(event.getHistoricalX(idx, hIdx), event.getHistoricalY(idx, hIdx))
                        }
                        mazeMove(event.getX(idx), event.getY(idx))
                    }
                    return true
                }
                val idx = event.findPointerIndex(trackingPointerId)
                if (idx >= 0) {
                    for (hIdx in 0 until event.historySize) {
                        handleDrag(
                            event.getHistoricalX(idx, hIdx),
                            event.getHistoricalY(idx, hIdx),
                            event.getHistoricalEventTime(hIdx),
                            now
                        )
                    }
                    handleDrag(event.getX(idx), event.getY(idx), event.eventTime, now)
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == trackingPointerId) {
                    trackingPointerId = INVALID_POINTER
                }
            }

            MotionEvent.ACTION_UP -> {
                if (inMaze) mazeUp()
                trackingPointerId = INVALID_POINTER
                performClick()
            }

            MotionEvent.ACTION_CANCEL -> {
                if (inMaze) mazeUp()
                trackingPointerId = INVALID_POINTER
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    private fun registerEscapeTap(now: Long) {
        if (now - lastEscapeTapAt > ESCAPE_WINDOW_MS) escapeTaps = 0
        escapeTaps++
        lastEscapeTapAt = now
        if (escapeTaps >= ESCAPE_TAPS) {
            escapeTaps = 0
            listener?.onEscapeGesture()
        }
    }

    private fun pressDialog(closeApp: Boolean, now: Long) {
        dialogDismissed = true
        dialogVisible = false
        snapUntil = now + SNAP_MS
        val w = width.toFloat()
        val h = height.toFloat()
        repeat(10) {
            spawnTear(
                y = rng.nextFloat() * h,
                halfHeight = (6f + rng.nextFloat() * 26f) * dp,
                dx = (rng.nextFloat() * 2f - 1f) * w * 0.5f,
                stretch = if (rng.nextFloat() < 0.4f) 2f + rng.nextFloat() * 4f else 1f,
                life = 0.6f
            )
        }
        listener?.onSystemDialogButton(closeApp)
    }

    private fun handleDrag(x: Float, y: Float, eventTime: Long, now: Long) {
        val mdx = x - lastTouchX
        val mdy = y - lastTouchY
        val dtMs = (eventTime - lastMoveEventTime).coerceAtLeast(1L)
        lastTouchX = x
        lastTouchY = y
        lastMoveEventTime = eventTime
        val dist = hypot(mdx, mdy)
        val speedNorm = ((dist / dtMs) / (2.5f * dp)).coerceIn(0f, 1f)
        val t = clock()
        val phase = Timeline.phaseAt(t)

        if (phase in Timeline.PHASE_CREEP..Timeline.PHASE_SURGE) {
            dragTravel += dist
            if (dragTravel >= frictionStepPx) {
                dragTravel %= frictionStepPx
                listener?.onDragFriction(max(0.15f, speedNorm))
            }
        }

        val audioBoost = 1f + 2f * liveLevel
        when {
            phase == Timeline.PHASE_CLEAN -> if (now - lastRippleAt > 70L) addRipple(x, y, now)

            phase == Timeline.PHASE_CREEP || phase == Timeline.PHASE_CALM1 || phase == Timeline.PHASE_CALM2 ->
                if (dist > 2f) {
                    val dir = if (mdx == 0f) 1f else sign(mdx)
                    spawnTear(
                        y = y,
                        halfHeight = (3f * dp + rng.nextFloat() * 3f * dp) * (1f + liveLevel),
                        dx = ((mdx * 0.4f + dir * 2f * dp) * audioBoost).coerceIn(-16f * dp, 16f * dp),
                        stretch = 1f,
                        life = 1.1f
                    )
                }

            Timeline.isChaosLike(phase) -> if (dist > 1f) {
                val chaos = chaosIntensity(t)
                val dir = if (mdx == 0f) (if (rng.nextBoolean()) 1f else -1f) else sign(mdx)
                val mainDx = (mdx * 2.2f + dir * (20f + rng.nextFloat() * 70f) * dp * (0.5f + chaos)) * audioBoost
                spawnTear(
                    y = y,
                    halfHeight = (6f + rng.nextFloat() * 14f) * dp * (1f + liveLevel),
                    dx = mainDx,
                    stretch = if (rng.nextFloat() < 0.35f) 1.5f + rng.nextFloat() * 4f else 1f,
                    life = 0.8f
                )
                repeat(1 + rng.nextInt(3)) {
                    spawnTear(
                        y = y + (rng.nextFloat() * 2f - 1f) * 40f * dp,
                        halfHeight = (3f + rng.nextFloat() * 10f) * dp,
                        dx = -mainDx * rng.nextFloat(),
                        stretch = 1f,
                        life = 0.6f
                    )
                }
                if (abs(mainDx) > width * HEAVY_TEAR_FRACTION && now - lastHeavyTearAt > HEAVY_TEAR_COOLDOWN_MS) {
                    lastHeavyTearAt = now
                    listener?.onHeavyTear()
                }
            }

            phase == Timeline.PHASE_RECOVERY -> if (dist > 2f) {
                spawnTear(
                    y = y,
                    halfHeight = 4f * dp + rng.nextFloat() * 8f * dp,
                    dx = mdx * 0.8f * audioBoost,
                    stretch = 1f,
                    life = 0.6f
                )
            }
        }
    }

    private fun addRipple(x: Float, y: Float, now: Long) {
        rippleX[rippleCursor] = x
        rippleY[rippleCursor] = y
        rippleBorn[rippleCursor] = now
        rippleCursor = (rippleCursor + 1) % MAX_RIPPLES
        lastRippleAt = now
    }

    // ==========================================================================================
    // Tears
    // ==========================================================================================

    private fun spawnTear(y: Float, halfHeight: Float, dx: Float, stretch: Float, life: Float) {
        var slot: Tear? = null
        for (tear in tears) {
            if (tear.life <= 0f) {
                slot = tear
                break
            }
        }
        val tear = slot ?: tears[tearCursor].also { tearCursor = (tearCursor + 1) % MAX_TEARS }
        tear.y = y
        tear.halfHeight = halfHeight
        tear.dx = dx
        tear.stretch = stretch
        tear.life = life
        tear.maxLife = life
    }

    private fun decayTears(dt: Float) {
        if (dt <= 0f) return
        for (tear in tears) if (tear.life > 0f) tear.life -= dt
    }

    private fun tearAt(y: Float) {
        var dx = 0f
        var stretch = 1f
        for (tear in tears) {
            if (tear.life <= 0f) continue
            if (abs(y - tear.y) > tear.halfHeight) continue
            val k = tear.life / tear.maxLife
            dx += tear.dx * k
            stretch = max(stretch, 1f + (tear.stretch - 1f) * k)
        }
        tearDxOut = dx
        tearStretchOut = stretch
    }

    // ==========================================================================================
    // Helpers
    // ==========================================================================================

    private fun textPaint(sizeSp: Float, color: Int, typeface: Typeface): Paint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.typeface = typeface
            textSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sizeSp, metrics)
        }

    private fun blink(t: Long, period: Long): Boolean = (t / period) % 2L == 0L

    private fun smooth(x: Float): Float {
        val c = x.coerceIn(0f, 1f)
        return c * c * (3f - 2f * c)
    }

    private fun hash01(n: Long): Float {
        var x = n * -0x61C8864680B583EBL
        x = x xor (x ushr 29)
        x *= -0x40A7B892E31B1A47L
        x = x xor (x ushr 32)
        return (x ushr 40).toFloat() / (1L shl 24).toFloat()
    }

    private companion object {
        const val RNG_SEED = 0xC0FFEE
        const val CAPTURE_SCALE = 0.5f
        const val MAX_TEARS = 48
        const val MAX_BANDS = MAX_TEARS + 4
        const val MAX_SLICES = 420
        const val MAX_SORT = 8
        const val MAX_RIPPLES = 12
        const val MAX_GHOSTS = 8
        const val MAX_POPUPS = 22
        const val MAZE_MAX_PTS = 16
        const val MAX_BLOCKS = 18
        const val MAX_LOG_LINES = 9
        const val MAX_LIVE_SCANLINES = 18
        const val INVALID_POINTER = -1

        const val STATUS_BAR_DP = 26f
        const val AUDIO_VISUAL_GAIN = 1.4f
        const val TILT_DEADZONE = 0.12f
        const val SHAKE_THRESHOLD = 0.25f
        const val SHAKE_BOOST_MS = 900L
        const val HEAVY_TEAR_FRACTION = 0.22f
        const val HEAVY_TEAR_COOLDOWN_MS = 250L
        const val STARVATION_WINDOW_MS = 700L
        const val COLLAPSE_MS = 900L

        const val ESCAPE_TAPS = 4
        const val ESCAPE_WINDOW_MS = 1500L
        const val RIPPLE_MS = 650L
        const val GHOST_MS = 700L
        const val SWEEP_PERIOD_MS = 1600L
        const val SCANLINE_PERIOD_MS = 1500L
        const val SCANLINE_FLASH_MS = 110L
        const val SNAP_MS = 320L
        const val BURST_MS = 220L
        const val OVERRIDE_FLASH_MS = 900L
        const val DIALOG_WINDOW_MS = 9_000L
        const val RECOVERY_GLITCH_SLICE_MS = 260L
        const val GRAPH_POINTS = 48
        const val GRAPH_WINDOW_MS = 8000L

        val BG = 0xFF0A0E13.toInt()
        val PANEL = 0xFF121A23.toInt()
        val GRID = 0xFF1C2733.toInt()
        val TEXT = 0xFFE6EDF3.toInt()
        val MUTED = 0xFF7D8A99.toInt()
        val CYAN = 0xFF34D1FF.toInt()
        val MINT = 0xFF4BE3A6.toInt()
        val AMBER = 0xFFFFB547.toInt()
        val RED = 0xFFFF4D5E.toInt()
        val STATUS_BG = 0xFF0C1218.toInt()
        val STATUS_TEXT = 0xFFD7DEE6.toInt()
        val DIALOG_BG = 0xFF2B2930.toInt()
        val DIALOG_TEXT = 0xFFECE6EC.toInt()
        val POPUP_ACCENT = 0xFFA8C7FA.toInt()
        val ROBOT_GREEN = 0xFF9FC43A.toInt()
        val ROBOT_GREEN_LIGHT = 0xFFB5D65A.toInt()
        val WARNING_RED = 0xFFE53935.toInt()
        val LANE_COLORS = intArrayOf(MINT, AMBER, CYAN)
        val FLASH_COLORS = intArrayOf(0xFFFF0040.toInt(), 0xFF00FF66.toInt(), 0xFF2060FF.toInt(), Color.WHITE)
        val SCANLINE_COLORS = intArrayOf(Color.WHITE, 0xFFFF3060.toInt(), 0xFF30FFD0.toInt())
        val BLOCK_COLORS = intArrayOf(
            Color.WHITE, Color.BLACK, 0xFFFF0040.toInt(), 0xFF00FF66.toInt(),
            0xFF2060FF.toInt(), 0xFFFFE000.toInt(), 0xFFFF00FF.toInt()
        )
        val POPUP_APPS = arrayOf(
            "System UI", "Settings", "Phone", "Google Play services", "Messages",
            "Camera", "Android System", "System UI", "Chrome", "Gboard",
            "Contacts", "Clock", "Files", "Calendar"
        )
        val APP_COLORS = intArrayOf(
            0xFF4285F4.toInt(), 0xFF5F6368.toInt(), 0xFF34A853.toInt(), 0xFF1A73E8.toInt(),
            0xFF1E88E5.toInt(), 0xFF8E24AA.toInt(), 0xFF3DDC84.toInt(), 0xFFEA4335.toInt(),
            0xFFFBBC05.toInt(), 0xFF00897B.toInt()
        )
    }
}
