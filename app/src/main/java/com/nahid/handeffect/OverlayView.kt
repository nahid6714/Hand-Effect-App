package com.nahid.handeffect

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.os.SystemClock
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

enum class EffectMode { XRAY, DRAW, GUITAR }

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

    var mirrorX: Boolean = true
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
        hands = if (raw.size == hands.size) {
            raw.mapIndexed { i, hand ->
                val old = hands[i]
                FloatArray(hand.size) { j -> old[j] + 0.65f * (hand[j] - old[j]) }
            }
        } else {
            raw
        }
        when (mode) {
            EffectMode.DRAW -> handleDrawMode()
            EffectMode.GUITAR -> handleGuitarMode()
            EffectMode.XRAY -> Unit
        }
        invalidate()
    }

    // ---------- coordinate mapping ----------

    private fun mapX(nx: Float): Float {
        val scale = max(width.toFloat() / imageWidth, height.toFloat() / imageHeight)
        val offsetX = (width - imageWidth * scale) / 2f
        val x = if (mirrorX) 1f - nx else nx
        return offsetX + x * imageWidth * scale
    }

    private fun mapY(ny: Float): Float {
        val scale = max(width.toFloat() / imageWidth, height.toFloat() / imageHeight)
        val offsetY = (height - imageHeight * scale) / 2f
        return offsetY + ny * imageHeight * scale
    }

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
        when (mode) {
            EffectMode.XRAY -> drawXray(canvas)
            EffectMode.DRAW -> drawDrawMode(canvas)
            EffectMode.GUITAR -> drawGuitar(canvas)
        }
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
            val fill = Paint().apply { color = Color.argb(46, 10, 30, 46) }
            canvas.drawRect(minX, minY, maxX, maxY, fill)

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
        val path = Path()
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
            val path = Path()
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
