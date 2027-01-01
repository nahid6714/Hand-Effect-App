package com.nahid.handeffect

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RectF
import android.os.SystemClock
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class EffectMode { XRAY, DRAW, GUITAR, MASK }

enum class MaskStyle(val label: String) {
    SUPERHERO("সুপারহিরো"), CAT("বিড়াল"), SKULL("কঙ্কাল"),
    ROBOT("রোবট"), JOKER("জোকার"), SUNGLASSES("সানগ্লাস+দাড়ি")
}

/**
 * Draws the hand effects over the camera preview and owns the interaction
 * logic (pinch-draw strings, plucking, guitar strings).
 *
 * Landmarks arrive normalized (0..1) in the analysis-image space.
 * [imageWidth]/[imageHeight] describe that image so the overlay can apply
 * the same center-crop the PreviewView (FILL_CENTER) applies.
 */
class OverlayView(context: Context) : View(context) {

    var mode: EffectMode = EffectMode.XRAY
        set(value) {
            field = value
            invalidate()
        }

    var mirrorX: Boolean = false
    var maskStyle: MaskStyle = MaskStyle.SUPERHERO
        set(value) { field = value; invalidate() }
    private var face: FloatArray? = null

    fun updateFace(raw: FloatArray?) {
        val old = face
        if (raw == null) {
            face = null
        } else if (old != null && old.size == raw.size) {
            // In place into our own array: raw is a reused buffer owned by
            // the caller, and allocating 936 floats per result fed the GC.
            for (j in raw.indices) old[j] += 0.6f * (raw[j] - old[j])
        } else {
            face = raw.copyOf()
        }
        invalidate()
    }
    var imageWidth: Int = 480
    var imageHeight: Int = 640

    // Smoothed hands: each hand is 21 (x,y) pairs.
    private var hands: List<FloatArray> = emptyList()

    // Draw mode state
    private class DrawnString(val points: MutableList<PointF>) {
        var lastPluckMs: Long = 0
        var vibrateUntilMs: Long = 0
        fun length(): Float {
            var sum = 0f
            for (i in 1 until points.size) {
                sum += hypot(points[i].x - points[i - 1].x, points[i].y - points[i - 1].y)
            }
            return sum
        }
    }

    private val drawnStrings = mutableListOf<DrawnString>()
    private var activeStroke: DrawnString? = null
    private var drawingHandIndex: Int = -1

    // Guitar mode state: one string per fingertip pair between the two hands.
    private val guitarTips = intArrayOf(4, 8, 12, 16, 20)
    private val guitarFreqs = doubleArrayOf(82.41, 110.0, 146.83, 196.0, 246.94) // E A D G B
    private val guitarLastPluck = LongArray(guitarTips.size)
    private val guitarVibrateUntil = LongArray(guitarTips.size)
    private var prevTips: Array<PointF?> = arrayOfNulls(guitarTips.size * 2)

    private val bonePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 79, 216)
        strokeWidth = 7f
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val boneGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 79, 216)
        strokeWidth = 16f
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val jointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(125, 249, 255)
        style = Paint.Style.FILL
    }
    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(125, 249, 255)
        strokeWidth = 4f
        style = Paint.Style.STROKE
    }
    private val scanPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(160, 125, 249, 255)
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }
    private val stringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 214, 64)
        strokeWidth = 5f
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }
    private val reusablePath = Path()
    private val scanFillPaint = Paint().apply { color = Color.argb(46, 10, 30, 46) }
    private val maskFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val maskStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val stringGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(80, 255, 214, 64)
        strokeWidth = 13f
        strokeCap = Paint.Cap.ROUND
        style = Paint.Style.STROKE
    }

    fun clearStrings() {
        drawnStrings.clear()
        activeStroke = null
        invalidate()
    }

    /**
     * Called on the UI thread with fresh landmarks. Light smoothing only
     * (alpha 0.65 toward the new point) so the overlay stays glued to the
     * hand instead of trailing behind it.
     */
    fun updateHands(raw: List<FloatArray>) {
        if (raw.size == hands.size) {
            // Adaptive smoothing, in place: slow movement -> heavier
            // smoothing (steady), fast movement -> almost no smoothing
            // (no trailing behind the hand, which read as lag).
            for (i in raw.indices) {
                val hand = raw[i]
                val old = hands[i]
                if (old.size != hand.size) continue
                var move = 0f
                for (j in hand.indices step 2) {
                    move += abs(hand[j] - old[j]) + abs(hand[j + 1] - old[j + 1])
                }
                val avgMove = move / (hand.size / 2)
                val alpha = (0.45f + avgMove * 14f).coerceIn(0.45f, 0.95f)
                for (j in hand.indices) old[j] += alpha * (hand[j] - old[j])
            }
        } else {
            hands = raw.map { it.copyOf() }
        }
        when (mode) {
            EffectMode.DRAW -> handleDrawMode()
            EffectMode.GUITAR -> handleGuitarMode()
            EffectMode.XRAY, EffectMode.MASK -> Unit
        }
        invalidate()
    }

    // ---------- coordinate mapping ----------
    // Scale/offsets cached: mapX/mapY run hundreds of times per frame and
    // used to recompute divisions on every single call.
    private var cachedScale = 0f
    private var cachedOffsetX = 0f
    private var cachedOffsetY = 0f
    private var cachedForW = -1
    private var cachedForH = -1
    private var cachedForImageW = -1
    private var cachedForImageH = -1

    private fun refreshMapping() {
        if (cachedForW == width && cachedForH == height &&
            cachedForImageW == imageWidth && cachedForImageH == imageHeight
        ) return
        cachedForW = width; cachedForH = height
        cachedForImageW = imageWidth; cachedForImageH = imageHeight
        cachedScale = max(width.toFloat() / imageWidth, height.toFloat() / imageHeight)
        cachedOffsetX = (width - imageWidth * cachedScale) / 2f
        cachedOffsetY = (height - imageHeight * cachedScale) / 2f
    }

    private fun mapX(nx: Float): Float {
        val x = if (mirrorX) 1f - nx else nx
        return cachedOffsetX + x * imageWidth * cachedScale
    }

    private fun mapY(ny: Float): Float =
        cachedOffsetY + ny * imageHeight * cachedScale

    private fun point(hand: FloatArray, landmark: Int): PointF =
        PointF(mapX(hand[landmark * 2]), mapY(hand[landmark * 2 + 1]))

    private fun normPoint(hand: FloatArray, landmark: Int): PointF {
        val x = hand[landmark * 2]
        return PointF(if (mirrorX) 1f - x else x, hand[landmark * 2 + 1])
    }

    // ---------- draw mode ----------

    private fun handleDrawMode() {
        val now = SystemClock.uptimeMillis()
        var pinchHand = -1
        var pinchPoint: PointF? = null
        for ((i, hand) in hands.withIndex()) {
            val thumb = normPoint(hand, 4)
            val index = normPoint(hand, 8)
            if (hypot(thumb.x - index.x, thumb.y - index.y) < 0.05f) {
                pinchHand = i
                pinchPoint = PointF((thumb.x + index.x) / 2f, (thumb.y + index.y) / 2f)
                break
            }
        }

        if (pinchHand >= 0 && pinchPoint != null) {
            if (activeStroke == null) {
                activeStroke = DrawnString(mutableListOf(pinchPoint))
                drawingHandIndex = pinchHand
            } else {
                val pts = activeStroke!!.points
                val last = pts.last()
                if (hypot(pinchPoint.x - last.x, pinchPoint.y - last.y) > 0.008f) {
                    pts.add(pinchPoint)
                }
            }
        } else if (activeStroke != null) {
            val stroke = activeStroke!!
            if (stroke.points.size >= 4 && stroke.length() > 0.08f) {
                drawnStrings.add(stroke)
                PluckSynth.pluck(freqForLength(stroke.length()), 0.5f)
            }
            activeStroke = null
            drawingHandIndex = -1
        }

        // Pluck: a fingertip of the other hand (or any hand when not
        // drawing) touching a finished string.
        if (drawnStrings.isEmpty()) return
        for ((hi, hand) in hands.withIndex()) {
            if (hi == drawingHandIndex) continue
            for (tip in intArrayOf(8, 12, 16, 20)) {
                val p = normPoint(hand, tip)
                for (s in drawnStrings) {
                    if (now - s.lastPluckMs < 300) continue
                    if (distanceToPath(p, s.points) < 0.022f) {
                        s.lastPluckMs = now
                        s.vibrateUntilMs = now + 450
                        PluckSynth.pluck(freqForLength(s.length()), 0.95f)
                    }
                }
            }
        }
    }

    private fun freqForLength(len: Float): Double {
        // Longer string -> lower note. Pentatonic-ish range ~110..440 Hz.
        val t = (len.coerceIn(0.1f, 1.2f) - 0.1f) / 1.1f
        return 440.0 * Math.pow(0.25, t.toDouble())
    }

    private fun distanceToPath(p: PointF, pts: List<PointF>): Float {
        var best = Float.MAX_VALUE
        for (i in 1 until pts.size) {
            best = min(best, distanceToSegment(p, pts[i - 1], pts[i]))
        }
        return best
    }

    private fun distanceToSegment(p: PointF, a: PointF, b: PointF): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val len2 = dx * dx + dy * dy
        if (len2 == 0f) return hypot(p.x - a.x, p.y - a.y)
        val t = (((p.x - a.x) * dx + (p.y - a.y) * dy) / len2).coerceIn(0f, 1f)
        return hypot(p.x - (a.x + t * dx), p.y - (a.y + t * dy))
    }

    // ---------- guitar mode ----------

    private fun handleGuitarMode() {
        if (hands.size < 2) {
            prevTips = arrayOfNulls(guitarTips.size * 2)
            return
        }
        val now = SystemClock.uptimeMillis()
        for ((si, tip) in guitarTips.withIndex()) {
            for (side in 0..1) {
                val p = normPoint(hands[side], tip)
                val idx = si * 2 + side
                val prev = prevTips[idx]
                if (prev != null && now - guitarLastPluck[si] > 280) {
                    val speed = hypot(p.x - prev.x, p.y - prev.y)
                    // A fast fingertip flick = a strum/pluck of that string.
                    if (speed > 0.028f) {
                        guitarLastPluck[si] = now
                        guitarVibrateUntil[si] = now + 500
                        PluckSynth.pluck(guitarFreqs[si], (0.5f + speed * 8f).coerceAtMost(1f))
                    }
                }
                prevTips[idx] = p
            }
        }
    }

    // ---------- drawing ----------

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        refreshMapping()
        when (mode) {
            EffectMode.XRAY -> drawXray(canvas)
            EffectMode.DRAW -> drawDrawMode(canvas)
            EffectMode.GUITAR -> drawGuitar(canvas)
            EffectMode.MASK -> drawMask(canvas)
        }
        // Scan line / string vibration animate at display refresh, not only
        // when a new tracking result lands (that made motion look steppy).
        val now = SystemClock.uptimeMillis()
        val animating = (mode == EffectMode.XRAY && hands.isNotEmpty()) ||
            drawnStrings.any { it.vibrateUntilMs > now } ||
            guitarVibrateUntil.any { it > now }
        if (animating) postInvalidateOnAnimation()
    }

    private fun drawSkeleton(canvas: Canvas, hand: FloatArray, glow: Paint, bone: Paint) {
        for ((a, b) in CONNECTIONS) {
            val pa = point(hand, a)
            val pb = point(hand, b)
            canvas.drawLine(pa.x, pa.y, pb.x, pb.y, glow)
            canvas.drawLine(pa.x, pa.y, pb.x, pb.y, bone)
        }
        for (i in 0 until 21) {
            val p = point(hand, i)
            canvas.drawCircle(p.x, p.y, 7f, jointPaint)
        }
    }

    private fun drawXray(canvas: Canvas) {
        val now = SystemClock.uptimeMillis()
        for (hand in hands) {
            var minX = Float.MAX_VALUE; var minY = Float.MAX_VALUE
            var maxX = -Float.MAX_VALUE; var maxY = -Float.MAX_VALUE
            for (i in 0 until 21) {
                val p = point(hand, i)
                minX = min(minX, p.x); minY = min(minY, p.y)
                maxX = max(maxX, p.x); maxY = max(maxY, p.y)
            }
            val pad = 46f
            minX -= pad; minY -= pad; maxX += pad; maxY += pad

            // Translucent dark scan window
            canvas.drawRect(minX, minY, maxX, maxY, scanFillPaint)

            // Corner brackets
            val c = 44f
            canvas.drawLine(minX, minY + c, minX, minY, boxPaint)
            canvas.drawLine(minX, minY, minX + c, minY, boxPaint)
            canvas.drawLine(maxX - c, minY, maxX, minY, boxPaint)
            canvas.drawLine(maxX, minY, maxX, minY + c, boxPaint)
            canvas.drawLine(maxX, maxY - c, maxX, maxY, boxPaint)
            canvas.drawLine(maxX, maxY, maxX - c, maxY, boxPaint)
            canvas.drawLine(minX + c, maxY, minX, maxY, boxPaint)
            canvas.drawLine(minX, maxY, minX, maxY - c, boxPaint)

            // Moving scan line
            val phase = ((now % 1600) / 1600f)
            val scanY = minY + phase * (maxY - minY)
            canvas.drawLine(minX, scanY, maxX, scanY, scanPaint)

            drawSkeleton(canvas, hand, boneGlowPaint, bonePaint)
        }
    }

    private fun drawStringPath(canvas: Canvas, pts: List<PointF>, vibrateUntilMs: Long) {
        if (pts.size < 2) return
        val now = SystemClock.uptimeMillis()
        val remaining = (vibrateUntilMs - now).coerceAtLeast(0)
        val amp = if (remaining > 0) 10f * (remaining / 500f) else 0f
        val path = reusablePath
        path.reset()
        for ((i, p) in pts.withIndex()) {
            val t = i.toFloat() / (pts.size - 1)
            val wobble = amp * sin(t * Math.PI).toFloat() * sin(now / 28.0).toFloat()
            val x = mapX(if (mirrorX) 1f - p.x else p.x)
            val y = mapY(p.y) + wobble
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        canvas.drawPath(path, stringGlowPaint)
        canvas.drawPath(path, stringPaint)
    }

    private fun drawDrawMode(canvas: Canvas) {
        for (hand in hands) drawSkeleton(canvas, hand, boneGlowPaint, bonePaint)
        for (s in drawnStrings) drawStringPath(canvas, s.points, s.vibrateUntilMs)
        activeStroke?.let { drawStringPath(canvas, it.points, 0) }
    }

    private fun drawGuitar(canvas: Canvas) {
        for (hand in hands) drawSkeleton(canvas, hand, boneGlowPaint, bonePaint)
        if (hands.size < 2) return
        val now = SystemClock.uptimeMillis()
        for ((si, tip) in guitarTips.withIndex()) {
            val a = point(hands[0], tip)
            val b = point(hands[1], tip)
            val remaining = (guitarVibrateUntil[si] - now).coerceAtLeast(0)
            val amp = if (remaining > 0) 16f * (remaining / 500f) else 0f
            val path = reusablePath
            path.reset()
            val steps = 24
            for (i in 0..steps) {
                val t = i.toFloat() / steps
                val wobble = amp * sin(t * Math.PI).toFloat() * sin(now / 24.0 + si).toFloat()
                val x = a.x + (b.x - a.x) * t
                val y = a.y + (b.y - a.y) * t + wobble
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            canvas.drawPath(path, stringGlowPaint)
            canvas.drawPath(path, stringPaint)
            canvas.drawCircle(a.x, a.y, 10f, jointPaint)
            canvas.drawCircle(b.x, b.y, 10f, jointPaint)
        }
    }


    // ---------- face masks ----------
    // Local mask space: origin between the eyes, unit = half face width.
    private fun drawMask(canvas: Canvas) {
        val f = face ?: return
        if (f.size < 468 * 2) return
        fun fp(i: Int) = PointF(mapX(f[i * 2]), mapY(f[i * 2 + 1]))
        val leftEye = fp(33); val rightEye = fp(263)
        val forehead = fp(10); val chin = fp(152)
        val cx = (leftEye.x + rightEye.x) / 2f
        val cy = (leftEye.y + rightEye.y) / 2f
        val eyeDist = hypot(rightEye.x - leftEye.x, rightEye.y - leftEye.y)
        if (eyeDist < 10f) return
        val unit = eyeDist * 0.95f
        val angle = Math.toDegrees(
            kotlin.math.atan2((rightEye.y - leftEye.y).toDouble(), (rightEye.x - leftEye.x).toDouble())
        ).toFloat()
        val faceH = hypot(chin.x - forehead.x, chin.y - forehead.y)
        canvas.save()
        canvas.translate(cx, cy)
        canvas.rotate(angle)
        canvas.scale(unit, unit)
        val lw = 0.045f
        // Reused paints: fill()/stroke() used to allocate a new Paint for
        // every mask part, every frame.
        fun fill(color: Int): Paint = maskFillPaint.apply { this.color = color }
        fun stroke(color: Int, w: Float = lw): Paint = maskStrokePaint.apply {
            this.color = color; strokeWidth = w
        }
        val eyeY = 0f; val eyeX = 0.52f
        val mouthY = (faceH / unit) * 0.42f
        when (maskStyle) {
            MaskStyle.SUPERHERO -> {
                val path = Path().apply {
                    moveTo(-1.05f, -0.55f); quadTo(0f, -0.95f, 1.05f, -0.55f)
                    quadTo(1.0f, 0.25f, 0.55f, 0.38f); quadTo(0f, 0.05f, -0.55f, 0.38f)
                    quadTo(-1.0f, 0.25f, -1.05f, -0.55f); close()
                }
                canvas.drawPath(path, fill(Color.rgb(20, 40, 160)))
                canvas.drawPath(path, stroke(Color.rgb(255, 210, 0), 0.06f))
                for (sx in floatArrayOf(-eyeX, eyeX)) {
                    canvas.drawOval(RectF(sx - 0.30f, eyeY - 0.17f, sx + 0.30f, eyeY + 0.17f), fill(Color.WHITE))
                }
            }
            MaskStyle.CAT -> {
                for (sx in floatArrayOf(-0.75f, 0.75f)) {
                    val ear = Path().apply {
                        moveTo(sx - 0.34f, -0.95f); lineTo(sx, -1.75f); lineTo(sx + 0.34f, -0.95f); close()
                    }
                    canvas.drawPath(ear, fill(Color.rgb(40, 40, 48)))
                    val inner = Path().apply {
                        moveTo(sx - 0.17f, -1.05f); lineTo(sx, -1.5f); lineTo(sx + 0.17f, -1.05f); close()
                    }
                    canvas.drawPath(inner, fill(Color.rgb(255, 140, 180)))
                }
                canvas.drawOval(RectF(-1.02f, -1.05f, 1.02f, mouthY + 0.55f), fill(Color.argb(215, 40, 40, 48)))
                for (sx in floatArrayOf(-eyeX, eyeX)) {
                    canvas.drawOval(RectF(sx - 0.24f, eyeY - 0.15f, sx + 0.24f, eyeY + 0.15f), fill(Color.rgb(120, 255, 140)))
                    canvas.drawOval(RectF(sx - 0.05f, eyeY - 0.14f, sx + 0.05f, eyeY + 0.14f), fill(Color.BLACK))
                }
                canvas.drawCircle(0f, mouthY - 0.28f, 0.11f, fill(Color.rgb(255, 120, 170)))
                for (side in floatArrayOf(-1f, 1f)) for (i in 0..2) {
                    canvas.drawLine(side * 0.25f, mouthY - 0.3f + i * 0.12f,
                        side * 1.25f, mouthY - 0.45f + i * 0.18f, stroke(Color.WHITE, 0.03f))
                }
            }
            MaskStyle.SKULL -> {
                canvas.drawOval(RectF(-1.0f, -1.15f, 1.0f, mouthY + 0.6f), fill(Color.argb(235, 240, 238, 225)))
                for (sx in floatArrayOf(-eyeX, eyeX)) {
                    canvas.drawOval(RectF(sx - 0.30f, eyeY - 0.28f, sx + 0.30f, eyeY + 0.28f), fill(Color.BLACK))
                }
                val nose = Path().apply { moveTo(0f, mouthY - 0.55f); lineTo(-0.16f, mouthY - 0.15f); lineTo(0.16f, mouthY - 0.15f); close() }
                canvas.drawPath(nose, fill(Color.BLACK))
                for (i in -3..3) {
                    canvas.drawLine(i * 0.16f, mouthY + 0.05f, i * 0.16f, mouthY + 0.5f, stroke(Color.BLACK, 0.035f))
                }
                canvas.drawLine(-0.55f, mouthY + 0.05f, 0.55f, mouthY + 0.05f, stroke(Color.BLACK, 0.035f))
                canvas.drawLine(-0.55f, mouthY + 0.5f, 0.55f, mouthY + 0.5f, stroke(Color.BLACK, 0.035f))
            }
            MaskStyle.ROBOT -> {
                canvas.drawRoundRect(RectF(-1.02f, -1.2f, 1.02f, mouthY + 0.62f), 0.22f, 0.22f, fill(Color.argb(235, 150, 165, 180)))
                canvas.drawRoundRect(RectF(-1.02f, -1.2f, 1.02f, mouthY + 0.62f), 0.22f, 0.22f, stroke(Color.rgb(70, 85, 100), 0.05f))
                canvas.drawLine(0f, -1.2f, 0f, -1.7f, stroke(Color.rgb(70, 85, 100), 0.06f))
                canvas.drawCircle(0f, -1.82f, 0.13f, fill(Color.rgb(255, 60, 60)))
                for (sx in floatArrayOf(-eyeX, eyeX)) {
                    canvas.drawRoundRect(RectF(sx - 0.3f, eyeY - 0.2f, sx + 0.3f, eyeY + 0.2f), 0.08f, 0.08f, fill(Color.rgb(20, 30, 40)))
                    canvas.drawCircle(sx, eyeY, 0.11f, fill(Color.rgb(0, 230, 255)))
                }
                for (i in 0..4) {
                    canvas.drawLine(-0.45f + i * 0.225f, mouthY, -0.45f + i * 0.225f, mouthY + 0.42f, stroke(Color.rgb(70, 85, 100), 0.05f))
                }
                canvas.drawRoundRect(RectF(-0.55f, mouthY - 0.08f, 0.55f, mouthY + 0.5f), 0.06f, 0.06f, stroke(Color.rgb(70, 85, 100), 0.04f))
            }
            MaskStyle.JOKER -> {
                canvas.drawOval(RectF(-1.0f, -1.15f, 1.0f, mouthY + 0.62f), fill(Color.argb(225, 250, 248, 245)))
                for (sx in floatArrayOf(-eyeX, eyeX)) {
                    canvas.drawOval(RectF(sx - 0.3f, eyeY - 0.34f, sx + 0.3f, eyeY + 0.34f), fill(Color.argb(200, 40, 40, 60)))
                    canvas.drawOval(RectF(sx - 0.2f, eyeY - 0.12f, sx + 0.2f, eyeY + 0.12f), fill(Color.WHITE))
                }
                canvas.drawCircle(0f, mouthY - 0.35f, 0.17f, fill(Color.rgb(220, 30, 40)))
                val smile = Path().apply {
                    moveTo(-0.75f, mouthY - 0.05f); quadTo(0f, mouthY + 0.75f, 0.75f, mouthY - 0.05f)
                    quadTo(0f, mouthY + 0.25f, -0.75f, mouthY - 0.05f); close()
                }
                canvas.drawPath(smile, fill(Color.rgb(220, 30, 40)))
                for (sx in floatArrayOf(-0.8f, 0.8f)) {
                    canvas.drawCircle(sx, -1.05f, 0.34f, fill(Color.rgb(30, 160, 80)))
                }
                canvas.drawCircle(0f, -1.3f, 0.38f, fill(Color.rgb(30, 160, 80)))
            }
            MaskStyle.SUNGLASSES -> {
                for (sx in floatArrayOf(-eyeX, eyeX)) {
                    canvas.drawRoundRect(RectF(sx - 0.42f, eyeY - 0.26f, sx + 0.42f, eyeY + 0.26f), 0.12f, 0.12f, fill(Color.BLACK))
                    canvas.drawLine(sx - 0.3f, eyeY + 0.12f, sx + 0.05f, eyeY - 0.16f, stroke(Color.argb(170, 255, 255, 255), 0.07f))
                }
                canvas.drawLine(-0.14f, eyeY - 0.1f, 0.14f, eyeY - 0.1f, stroke(Color.BLACK, 0.08f))
                val beard = Path().apply {
                    moveTo(-0.95f, mouthY - 0.35f); quadTo(-0.9f, mouthY + 0.95f, 0f, mouthY + 1.05f)
                    quadTo(0.9f, mouthY + 0.95f, 0.95f, mouthY - 0.35f)
                    quadTo(0.45f, mouthY + 0.05f, 0f, mouthY - 0.02f)
                    quadTo(-0.45f, mouthY + 0.05f, -0.95f, mouthY - 0.35f); close()
                }
                canvas.drawPath(beard, fill(Color.argb(240, 45, 32, 24)))
                canvas.drawOval(RectF(-0.28f, mouthY - 0.05f, 0.28f, mouthY + 0.22f), fill(Color.rgb(190, 90, 90)))
            }
        }
        canvas.restore()
    }

    companion object {
        // MediaPipe hand connections (21 landmarks).
        private val CONNECTIONS = listOf(
            0 to 1, 1 to 2, 2 to 3, 3 to 4,
            0 to 5, 5 to 6, 6 to 7, 7 to 8,
            5 to 9, 9 to 10, 10 to 11, 11 to 12,
            9 to 13, 13 to 14, 14 to 15, 15 to 16,
            13 to 17, 17 to 18, 18 to 19, 19 to 20,
            0 to 17
        )
    }
}
