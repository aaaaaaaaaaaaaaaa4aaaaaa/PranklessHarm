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
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sign
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Full-screen renderer for the whole calibration sequence.
 *
 * Each frame the current scene (benchmark UI or fake recovery screen) is recorded into a
 * [Picture]. It is then composited one of two ways:
 *  - "direct": the picture is drawn crisp, and only the torn bands are re-drawn displaced
 *    (phases 0, 1 and 3).
 *  - "sliced": the picture is rasterised into a half-resolution capture bitmap, some rows are
 *    pixel-sorted, and the whole frame is re-assembled from 6–28 px horizontal slices that shift,
 *    smear, wrap and get chromatic offsets (phase 2 and short glitch bursts).
 *
 * Live inputs:
 *  - [audioLevel]: the engine's live PCM peak scales slice/tear displacement and scanline density.
 *  - [setMotion]: accelerometer tilt steers the RGB aberration vector and smear direction;
 *    shaking adds tears.
 *  - [triggerBlackout]: momentary blackout (proximity sensor covered).
 *
 * Frame pacing is smooth (vsync) in phase 0 and deliberately irregular in phase 2.
 * Touch drags add "tears" under the finger. A 4-tap hidden escape lives in the top-left corner.
 * Nothing here touches the system: it is all pixels on a View.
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

    // ---- scene recording / capture ----
    private val picture = Picture()
    private var captureBitmap: Bitmap? = null
    private var captureCanvas: Canvas? = null
    private var rowBuf = IntArray(0)
    private var keyBuf = LongArray(0)

    // ---- tears (touch + back + scripted) ----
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

    // ---- ripples (touch-response test) ----
    private val rippleX = FloatArray(MAX_RIPPLES)
    private val rippleY = FloatArray(MAX_RIPPLES)
    private val rippleBorn = LongArray(MAX_RIPPLES)
    private var rippleCursor = 0
    private var lastRippleAt = 0L

    // ---- touch ----
    private var trackingPointerId = INVALID_POINTER
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var lastMoveEventTime = 0L
    private var dragTravel = 0f
    private val frictionStepPx = max(36f, 12f * dp) // ≈36 px on most phones
    private var lastHeavyTearAt = 0L
    private var escapeTaps = 0
    private var lastEscapeTapAt = 0L
    private val escapeZonePx = 96f * dp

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
    private val dialogTitlePaint = textPaint(20f, DIALOG_TEXT, Typeface.DEFAULT)
    private val dialogItemPaint = textPaint(16f, DIALOG_TEXT, Typeface.DEFAULT)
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
        val hw = snapshot.hardware.ifBlank { "unknown" }
        val model = snapshot.model.ifBlank { "device" }
        recoveryLines = listOf(
            "Android Recovery",
            "${snapshot.manufacturer}/${snapshot.product}/${snapshot.device}",
            "${snapshot.androidRelease}/${snapshot.buildId}/${snapshot.buildIncremental}",
            "${snapshot.buildType}/${snapshot.buildTags}",
            "Use volume up/down and power.",
            "-- Calibration watchdog tripped on $hw",
            String.format(Locale.US, "-- thermal_zone0: %.1fC (limit 68.0C)", baseTempC + 33f),
            "Supported API: 3",
            "Finding update package...",
            "Opening update package...",
            "Verifying update package...",
            "E:footer is wrong",
            "E:Signature verification failed",
            "Installation aborted.",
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
        sliceCount = 0
        sortCount = 0
        nextSliceRebuildAt = 0L
        snapUntil = 0L
        burstUntil = 0L
        overrideFlashUntil = 0L
        blackoutUntil = 0L
        dialogDismissed = false
        dialogVisible = false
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
        postInvalidateOnAnimation()
    }

    fun stop() {
        running = false
        dialogVisible = false
        blackoutUntil = 0L
        for (t in tears) t.life = 0f
    }

    /**
     * Accelerometer input, relative to the pose at the start of the run.
     * [x]/[y] are tilt in -1..1 (right edge down = +x, top tipped away = +y); [shakeAmount] is 0..~2.
     */
    fun setMotion(x: Float, y: Float, shakeAmount: Float) {
        tiltX = x.coerceIn(-1f, 1f)
        tiltY = y.coerceIn(-1f, 1f)
        shake = shakeAmount.coerceIn(0f, 2f)
    }

    /** Momentary blackout (proximity covered); a slice burst follows when the picture returns. */
    fun triggerBlackout(durationMs: Long) {
        if (!running) return
        val now = SystemClock.uptimeMillis()
        blackoutUntil = now + durationMs
        burstUntil = blackoutUntil + BURST_MS
    }

    /** Back gesture intercepted: violent tear burst + "INPUT_OVERRIDDEN" flash. */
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

        trackFrameTiming()
        val dt = if (lastFrameUptime == 0L) 0f else ((now - lastFrameUptime).coerceIn(0L, 100L)) / 1000f
        lastFrameUptime = now
        decayTears(dt)

        val phase = min(Timeline.phaseAt(t), Timeline.PHASE_RECOVERY)
        sampleLiveInputs(phase, w, h)

        if (now < blackoutUntil) {
            canvas.drawColor(Color.BLACK)
            if (running) scheduleNextFrame(phase, t)
            return
        }

        val rec = picture.beginRecording(width, height)
        if (phase == Timeline.PHASE_RECOVERY) drawRecovery(rec, t, w, h) else drawBenchmark(rec, t, phase, w, h, now)
        picture.endRecording()

        val snapping = now < snapUntil
        val bursting = now < burstUntil
        val recoveryGlitch = t >= Timeline.GLITCH_LOOP_START && t < Timeline.GLITCH_LOOP_START + RECOVERY_GLITCH_SLICE_MS
        var sliced = false
        if (phase == Timeline.PHASE_CHAOS || snapping || bursting || recoveryGlitch) {
            val chaos = Timeline.fraction(t, Timeline.CHAOS_START, Timeline.RECOVERY_START)
            val intensity = if (snapping || bursting || recoveryGlitch) {
                1f
            } else {
                (0.08f + 0.92f * chaos * chaos + shake * 0.25f).coerceAtMost(1f)
            }
            val invert = snapping && (now / 45L) % 2L == 0L
            sliced = composeSliced(canvas, now, intensity, invert, w, h)
        }
        if (!sliced) composeDirect(canvas, t, phase, w, h)

        drawLiveScanlines(canvas, t, phase, w, h)
        if (phase == Timeline.PHASE_CHAOS) drawSystemDialog(canvas, t, w, h) else dialogVisible = false
        if (now < overrideFlashUntil) drawOverrideFlash(canvas, now, w, h)

        if (running) scheduleNextFrame(phase, t)
    }

    /**
     * Frame pacing: vsync-locked in phases 0–1, deliberately irregular (driver-starved) in phase 2,
     * with occasional hitches during recovery. Touch input keeps arriving during a stall, so drags
     * land late and in chunks, which is what makes them feel sluggish.
     */
    private fun scheduleNextFrame(phase: Int, t: Long) {
        val stall: Long = when (phase) {
            Timeline.PHASE_CHAOS -> {
                val chaos = Timeline.fraction(t, Timeline.CHAOS_START, Timeline.RECOVERY_START)
                val window = t / STARVATION_WINDOW_MS
                when {
                    // Long "driver starvation" hitch in some windows, rarer early on.
                    hash01(window + 901L) < 0.25f * chaos && (t % STARVATION_WINDOW_MS) < 60L ->
                        180L + (hash01(window) * 90f).toLong()
                    rng.nextFloat() < 0.12f + 0.40f * chaos ->
                        24L + (rng.nextFloat() * (40f + 120f * chaos)).toLong()
                    else -> 0L
                }
            }
            Timeline.PHASE_RECOVERY -> if (rng.nextFloat() < 0.06f) 60L + rng.nextLong(120L) else 0L
            else -> 0L
        }
        if (stall > 0L) postInvalidateDelayed(stall) else postInvalidateOnAnimation()
    }

    private fun sampleLiveInputs(phase: Int, w: Float, h: Float) {
        rawLevel = audioLevel().coerceIn(0f, 1f)
        liveLevel = (rawLevel * AUDIO_VISUAL_GAIN).coerceIn(0f, 1f)

        // RGB aberration vector follows tilt; with the phone held still it rests horizontal.
        val mag = sqrt(tiltX * tiltX + tiltY * tiltY)
        if (mag > TILT_DEADZONE) {
            chromaDirX = tiltX / mag
            chromaDirY = tiltY / mag
        } else {
            chromaDirX = 1f
            chromaDirY = 0f
        }

        // Shaking the phone shakes the picture apart.
        if (phase >= Timeline.PHASE_CREEP && shake > SHAKE_THRESHOLD && rng.nextFloat() < shake * 0.35f) {
            val strength = if (phase == Timeline.PHASE_CREEP) 0.04f else 0.25f
            spawnTear(
                y = rng.nextFloat() * h,
                halfHeight = (4f + rng.nextFloat() * 18f) * dp,
                dx = (rng.nextFloat() * 2f - 1f + tiltX) * w * strength * shake,
                stretch = 1f,
                life = 0.5f
            )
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
                // Band width follows the live waveform.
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
                // Second, thinner band, displaced the other way.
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

    /** Returns false if the capture bitmap is unavailable (caller falls back to direct). */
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

        // 1) Rasterise the scene into the low-res capture buffer.
        cc.save()
        cc.scale(bw / w, bh / h)
        cc.drawPicture(picture)
        cc.restore()

        // 2) Re-roll slice layout at a jittery cadence.
        if (now >= nextSliceRebuildAt || sliceCount == 0) {
            rebuildSlices(intensity, w, h, bw, bh)
            nextSliceRebuildAt = now + 50L + rng.nextLong(90L)
        }

        // 3) Pixel-sort a few rows directly in the capture.
        pixelSort(bmp)

        // 4) Assemble the frame from slices.
        slicePaint.colorFilter = if (invert) invertFilter else null
        canvas.drawColor(Color.BLACK)
        dstRect.set(0f, 0f, w, h)
        canvas.drawBitmap(bmp, null, dstRect, slicePaint)

        val sx = bw / w
        val sy = bh / h
        // Tear width follows the live waveform.
        val audioScale = 0.6f + 1.6f * liveLevel
        val chromaScale = 1f + liveLevel + shake * 1.5f
        // Tilt overrides the per-slice smear direction once it is clearly felt.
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
                // Touch tear: the band is stretched horizontally around the displaced centre.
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
                // Pixel-sort style streak: a thin source column dragged out to one edge.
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

        // 5) RGB flash bars and dead-pixel blocks.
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
            val bandH = (6 + rng.nextInt(23)) * unit // 6–28 px bands (scaled on dense screens)
            s.top = y
            s.bottom = min(h, y + bandH)
            if (runLeft <= 0) {
                runLeft = 1 + rng.nextInt(6)
                val displaced = rng.nextFloat() < 0.15f + 0.65f * intensity
                runDx = if (displaced) {
                    val far = if (rng.nextFloat() < 0.15f) 2.2f else 1f
                    // Tilt biases which way the bands slide.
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

    /** Real pixel sorting: sort each selected row segment by luminance, in place. */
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

    /** Scanline density driven directly by the live audio level (phases 2–3). */
    private fun drawLiveScanlines(c: Canvas, t: Long, phase: Int, w: Float, h: Float) {
        if (phase < Timeline.PHASE_CHAOS) return
        if (phase == Timeline.PHASE_RECOVERY && t - Timeline.RECOVERY_START < Timeline.RECOVERY_BLACK_MS) return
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
        val chaos = if (phase >= Timeline.PHASE_CHAOS) {
            Timeline.fraction(t, Timeline.CHAOS_START, Timeline.RECOVERY_START)
        } else {
            0f
        }
        val pad = 20f * dp
        c.drawColor(BG)

        // ---- header
        var y = 52f * dp
        val throttled = phase >= Timeline.PHASE_CHAOS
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
        val glitchHz = phase >= Timeline.PHASE_CHAOS && hash01(t / 110L) < 0.25f + 0.6f * chaos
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
        val gTop = h * 0.27f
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

        // motion-clarity lanes (960 / 480 / 240 dp/s)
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

        // refresh sweep bar with trail
        val sweepX = rectF.left + ((t % SWEEP_PERIOD_MS) / SWEEP_PERIOD_MS.toFloat()) * rectF.width()
        for (k in 0..5) {
            fillPaint.color = CYAN
            fillPaint.alpha = 140 - k * 22
            c.drawRect(sweepX - (k + 1) * 6f * dp, rectF.top, sweepX - k * 6f * dp, rectF.bottom, fillPaint)
        }
        fillPaint.color = Color.WHITE
        c.drawRect(sweepX - 1.5f * dp, rectF.top, sweepX + 1.5f * dp, rectF.bottom, fillPaint)

        if (phase >= Timeline.PHASE_CHAOS && blink(t, 180L)) {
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
            val maxT = baseTempC + 38f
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

        val headroom = (1f - (temp - baseTempC) / 36f).coerceIn(0f, 1f)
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
            Timeline.PHASE_SETUP -> "Pass 1/4 · Refresh sweep"
            Timeline.PHASE_CREEP -> "Pass 2/4 · Sustained thermal load"
            else -> if (blink(t, 400L)) "Pass 3/4 · ERR_THERMAL_TRIP 0x7F" else "Pass 3/4 · Frame pacing unstable"
        }
        bodyPaint.color = if (phase >= Timeline.PHASE_CHAOS) RED else TEXT
        c.drawText(status, pad, pTop, bodyPaint)
        val progress = if (phase < Timeline.PHASE_CHAOS) {
            (t / Timeline.RECOVERY_START.toFloat()).coerceIn(0f, 1f)
        } else {
            (0.55f + hash01(t / 300L) * 0.4f).coerceIn(0f, 0.99f)
        }
        rectF.set(pad, pTop + 12f * dp, w - pad, pTop + 18f * dp)
        fillPaint.color = GRID
        c.drawRoundRect(rectF, 3f * dp, 3f * dp, fillPaint)
        rectF.right = pad + (w - 2f * pad) * progress
        fillPaint.color = if (phase >= Timeline.PHASE_CHAOS) RED else CYAN
        c.drawRoundRect(rectF, 3f * dp, 3f * dp, fillPaint)
        monoPaint.color = MUTED
        c.drawText(
            String.format(Locale.US, "%d%% · do not interrupt calibration", (progress * 100f).toInt()),
            pad, pTop + 38f * dp, monoPaint
        )

        // ---- touch-response ripples (anywhere on screen)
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
    }

    private fun simTemp(t: Long): Float {
        val base = baseTempC
        return when {
            t < Timeline.CREEP_START -> base + 0.3f * sin(t / 700f)
            t < Timeline.CHAOS_START -> {
                val p = smooth(Timeline.fraction(t, Timeline.CREEP_START, Timeline.CHAOS_START))
                base + 9f * p + 0.2f * sin(t / 500f)
            }
            else -> {
                val p = Timeline.fraction(t, Timeline.CHAOS_START, Timeline.RECOVERY_START)
                base + 9f + 24f * smooth(p) + (hash01(t / 120L) - 0.5f) * 6f * p
            }
        }
    }

    // ---------------------------------------------------------------- fake system dialog

    private fun drawSystemDialog(c: Canvas, t: Long, w: Float, h: Float) {
        dialogVisible = t >= Timeline.DIALOG_AT && t < Timeline.RECOVERY_START && !dialogDismissed
        if (!dialogVisible) return
        val appear = ((t - Timeline.DIALOG_AT) / 180f).coerceIn(0f, 1f)

        fillPaint.color = Color.BLACK
        fillPaint.alpha = (130 * appear).toInt()
        c.drawRect(0f, 0f, w, h, fillPaint)

        val cardW = min(w - 48f * dp, 340f * dp)
        val cardH = 196f * dp
        val jitter = if (hash01(t / 70L + 1234L) < 0.08f) (hash01(t / 70L) - 0.5f) * 12f * dp else 0f
        val left = (w - cardW) / 2f + jitter
        val top = (h - cardH) / 2f + (1f - appear) * 12f * dp
        rectF.set(left, top, left + cardW, top + cardH)
        fillPaint.color = DIALOG_BG
        fillPaint.alpha = (255 * appear).toInt()
        c.drawRoundRect(rectF, 28f * dp, 28f * dp, fillPaint)

        dialogTitlePaint.alpha = (255 * appear).toInt()
        dialogItemPaint.alpha = (255 * appear).toInt()
        c.drawText("System UI isn't responding", left + 24f * dp, top + 44f * dp, dialogTitlePaint)

        closeRect.set(left, top + 70f * dp, left + cardW, top + 126f * dp)
        waitRect.set(left, top + 126f * dp, left + cardW, top + 182f * dp)

        val iconX = left + 38f * dp
        strokePaint.color = DIALOG_TEXT
        strokePaint.alpha = (255 * appear).toInt()
        strokePaint.strokeWidth = 2f * dp

        // "Close app" (circle with X)
        var cy = closeRect.centerY()
        c.drawCircle(iconX, cy, 10f * dp, strokePaint)
        c.drawLine(iconX - 4f * dp, cy - 4f * dp, iconX + 4f * dp, cy + 4f * dp, strokePaint)
        c.drawLine(iconX + 4f * dp, cy - 4f * dp, iconX - 4f * dp, cy + 4f * dp, strokePaint)
        c.drawText("Close app", left + 72f * dp, cy + 6f * dp, dialogItemPaint)

        // "Wait" (clock)
        cy = waitRect.centerY()
        c.drawCircle(iconX, cy, 10f * dp, strokePaint)
        c.drawLine(iconX, cy, iconX, cy - 6f * dp, strokePaint)
        c.drawLine(iconX, cy, iconX + 5f * dp, cy + 2f * dp, strokePaint)
        c.drawText("Wait", left + 72f * dp, cy + 6f * dp, dialogItemPaint)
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
            if (g < Timeline.GLITCH_FLASH_MS + 120L) return
            c.drawText(manufacturerLabel, w / 2f, h / 2f, logoPaint)
            return
        }

        val cx = w / 2f
        val cy = h * 0.40f
        val u = min(w, h) / 240f
        drawRobot(c, cx, cy, u, t)
        c.drawText("No command.", cx, cy + 52f * u, recoveryTextPaint)

        // Scrolling diagnostic lines (restart quickly after the glitch loop "reboot").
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

        val fadeStart = Timeline.REVEAL_AT - Timeline.FADE_OUT_MS
        if (t > fadeStart) {
            fillPaint.color = Color.BLACK
            fillPaint.alpha = (((t - fadeStart) / Timeline.FADE_OUT_MS.toFloat()) * 255f).toInt().coerceIn(0, 255)
            c.drawRect(0f, 0f, w, h, fillPaint)
        }
    }

    /** Stylised robot lying on its back with an open chest hatch and a warning badge. */
    private fun drawRobot(c: Canvas, cx: Float, cy: Float, u: Float, t: Long) {
        c.save()
        c.translate(cx, cy)

        fillPaint.color = ROBOT_GREEN
        rectF.set(-40f * u, -12f * u, 40f * u, 22f * u)
        c.drawRoundRect(rectF, 8f * u, 8f * u, fillPaint) // body
        rectF.set(-60f * u, -11f * u, -28f * u, 21f * u)
        c.drawArc(rectF, 90f, 180f, true, fillPaint) // head (dome facing left)
        rectF.set(42f * u, -8f * u, 54f * u, 1f * u)
        c.drawRoundRect(rectF, 4f * u, 4f * u, fillPaint) // legs
        rectF.set(42f * u, 9f * u, 54f * u, 18f * u)
        c.drawRoundRect(rectF, 4f * u, 4f * u, fillPaint)
        rectF.set(-34f * u, -22f * u, -22f * u, -14f * u)
        c.drawRoundRect(rectF, 4f * u, 4f * u, fillPaint) // arms
        rectF.set(-34f * u, 24f * u, -22f * u, 32f * u)
        c.drawRoundRect(rectF, 4f * u, 4f * u, fillPaint)

        strokePaint.color = ROBOT_GREEN
        strokePaint.strokeWidth = 2.2f * u
        c.drawLine(-57f * u, -4f * u, -66f * u, -10f * u, strokePaint) // antennae
        c.drawLine(-57f * u, 14f * u, -66f * u, 20f * u, strokePaint)

        fillPaint.color = Color.BLACK
        c.drawCircle(-50f * u, -1f * u, 2.2f * u, fillPaint) // eyes
        c.drawCircle(-50f * u, 11f * u, 2.2f * u, fillPaint)

        fillPaint.color = 0xFF1B2410.toInt()
        c.drawRect(-14f * u, -12f * u, 14f * u, -5f * u, fillPaint) // open hatch

        c.save()
        c.rotate(-40f, -14f * u, -12f * u)
        fillPaint.color = ROBOT_GREEN_LIGHT
        c.drawRect(-14f * u, -15f * u, 14f * u, -12f * u, fillPaint) // hatch lid
        c.restore()

        val bob = sin(t / 320f) * 1.5f * u
        path.reset()
        path.moveTo(0f, -60f * u + bob)
        path.lineTo(-15f * u, -34f * u + bob)
        path.lineTo(15f * u, -34f * u + bob)
        path.close()
        fillPaint.color = WARNING_RED
        c.drawPath(path, fillPaint)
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
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val i = event.actionIndex
                val x = event.getX(i)
                val y = event.getY(i)
                // The hidden escape is checked first and always works, in every phase.
                if (x <= escapeZonePx && y <= escapeZonePx) {
                    registerEscapeTap(now)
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
                trackingPointerId = INVALID_POINTER
                performClick()
            }

            MotionEvent.ACTION_CANCEL -> trackingPointerId = INVALID_POINTER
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
        val speedNorm = ((dist / dtMs) / (2.5f * dp)).coerceIn(0f, 1f) // 2.5 dp/ms ≈ a fast flick
        val t = clock()
        val phase = Timeline.phaseAt(t)

        // Friction ticks every ~36 px of travel (phases 1–3); the engine adds a 70 ms cooldown.
        if (phase in Timeline.PHASE_CREEP..Timeline.PHASE_RECOVERY) {
            dragTravel += dist
            if (dragTravel >= frictionStepPx) {
                dragTravel %= frictionStepPx
                listener?.onDragFriction(max(0.15f, speedNorm))
            }
        }

        // Live waveform widens the tears.
        val audioBoost = 1f + 2f * liveLevel
        when (phase) {
            Timeline.PHASE_SETUP -> if (now - lastRippleAt > 70L) addRipple(x, y, now)

            Timeline.PHASE_CREEP -> if (dist > 2f) {
                val dir = if (mdx == 0f) 1f else sign(mdx)
                spawnTear(
                    y = y,
                    halfHeight = (3f * dp + rng.nextFloat() * 3f * dp) * (1f + liveLevel),
                    dx = ((mdx * 0.4f + dir * 2f * dp) * audioBoost).coerceIn(-14f * dp, 14f * dp),
                    stretch = 1f,
                    life = 1.1f
                )
            }

            Timeline.PHASE_CHAOS -> if (dist > 1f) {
                val chaos = Timeline.fraction(t, Timeline.CHAOS_START, Timeline.RECOVERY_START)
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

            Timeline.PHASE_RECOVERY -> if (dist > 2f) {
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

    /** Sums tear displacement at [y] into [tearDxOut] / [tearStretchOut] (no allocation). */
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

    /** Deterministic hash → [0, 1). Keeps glitch patterns stable for a given timeline position. */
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
        const val MAX_LOG_LINES = 9
        const val MAX_LIVE_SCANLINES = 18
        const val INVALID_POINTER = -1

        const val AUDIO_VISUAL_GAIN = 1.4f
        const val TILT_DEADZONE = 0.12f
        const val SHAKE_THRESHOLD = 0.25f
        const val HEAVY_TEAR_FRACTION = 0.22f
        const val HEAVY_TEAR_COOLDOWN_MS = 250L
        const val STARVATION_WINDOW_MS = 700L

        const val ESCAPE_TAPS = 4
        const val ESCAPE_WINDOW_MS = 1500L
        const val RIPPLE_MS = 650L
        const val SWEEP_PERIOD_MS = 1600L
        const val SCANLINE_PERIOD_MS = 1500L
        const val SCANLINE_FLASH_MS = 110L
        const val SNAP_MS = 320L
        const val BURST_MS = 220L
        const val OVERRIDE_FLASH_MS = 900L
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
        val DIALOG_BG = 0xFF2D2F34.toInt()
        val DIALOG_TEXT = 0xFFE3E3E3.toInt()
        val ROBOT_GREEN = 0xFF9FC43A.toInt()
        val ROBOT_GREEN_LIGHT = 0xFFB5D65A.toInt()
        val WARNING_RED = 0xFFE53935.toInt()
        val LANE_COLORS = intArrayOf(MINT, AMBER, CYAN)
        val FLASH_COLORS = intArrayOf(0xFFFF0040.toInt(), 0xFF00FF66.toInt(), 0xFF2060FF.toInt(), Color.WHITE)
        val SCANLINE_COLORS = intArrayOf(Color.WHITE, 0xFFFF3060.toInt(), 0xFF30FFD0.toInt())
    }
}
