package com.example.universalmediainstaller.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Rect
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import com.example.universalmediainstaller.convert.TrimMedia
import com.google.android.material.color.MaterialColors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The whole file as pictures and sound waves. The two handles choose the part to keep, dragging what
 * is between them moves it whole, touching anywhere else moves the playhead, and two fingers zoom in to cut with precision.
 */
class TrimView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    /** [atMs] is where the finger is; [done] when it is lifted. */
    var onRange: ((atMs: Long, done: Boolean) -> Unit)? = null
    var onSeek: ((ms: Long, done: Boolean) -> Unit)? = null

    var durationMs = 1L
        private set
    var startMs = 0L
        private set
    var endMs = 1L
        private set
    var positionMs = 0L
        set(value) { field = value.coerceIn(0L, durationMs); invalidate() }

    /** FRAME: only one moment matters. */
    var single = false
        set(value) { field = value; invalidate() }

    private var peaks: ShortArray? = null
    private var thumbs: Array<Bitmap?> = emptyArray()

    fun setMedia(durationMs: Long, peaks: ShortArray?, thumbs: Array<Bitmap?>) {
        this.durationMs = max(1L, durationMs)
        this.peaks = peaks
        this.thumbs = thumbs
        startMs = 0
        endMs = this.durationMs
        positionMs = 0
        fromMs = 0.0
        spanMs = this.durationMs.toDouble()
        requestLayout()
        invalidate()
    }

    fun clearPeaks() { peaks = null; requestLayout(); invalidate() }

    /** Keeps at least [MIN_MS] between the edges. */
    fun setRange(start: Long, end: Long) {
        startMs = start.coerceIn(0L, max(0L, durationMs - MIN_MS))
        endMs = end.coerceIn(min(startMs + MIN_MS, durationMs), durationMs)
        invalidate()
    }

    // What is seen: from [fromMs], for [spanMs].
    private var fromMs = 0.0
    private var spanMs = 1.0

    private val dp = resources.displayMetrics.density
    private fun color(attr: Int) = MaterialColors.getColor(this, attr)
    private val accent = color(com.google.android.material.R.attr.colorPrimary)
    private val onAccent = color(com.google.android.material.R.attr.colorOnPrimary)
    private val lane = color(com.google.android.material.R.attr.colorPrimaryContainer)
    private val wave = color(com.google.android.material.R.attr.colorOnPrimaryContainer)
    private val back = MaterialColors.compositeARGBWithAlpha(color(com.google.android.material.R.attr.colorSurface), 185)
    private val head = color(com.google.android.material.R.attr.colorOnSurface)
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val picture = Paint(Paint.FILTER_BITMAP_FLAG)
    private val path = Path()
    private val cut = Rect()
    private val box = RectF()
    private val handleW = 16 * dp

    private val left get() = handleW + 2 * dp
    private val right get() = width - left
    private fun xOf(ms: Double) = (left + (ms - fromMs) / spanMs * (right - left)).toFloat()
    private fun msAt(x: Float) = fromMs + (x - left) / (right - left) * spanMs

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val h = 8 + (if (thumbs.isNotEmpty()) 48 else 0) + when {
            peaks == null -> 0
            thumbs.isEmpty() -> 112
            else -> 64
        }
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), resolveSize((max(h, 56) * dp).toInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val top = 4 * dp
        val bottom = height - 4 * dp
        val save = canvas.save()
        path.rewind()
        path.addRoundRect(left, top, right, bottom, 6 * dp, 6 * dp, Path.Direction.CW)
        canvas.clipPath(path)
        fill.color = lane
        canvas.drawRect(left, top, right, bottom, fill)
        val waveTop = if (thumbs.isNotEmpty()) top + 48 * dp else top
        if (thumbs.isNotEmpty()) drawThumbs(canvas, top, 48 * dp)
        peaks?.let { drawWave(canvas, it, waveTop + 2 * dp, bottom - 2 * dp) }
        if (!single) {
            fill.color = back
            canvas.drawRect(left, top, xOf(startMs.toDouble()), bottom, fill)
            canvas.drawRect(xOf(endMs.toDouble()), top, right, bottom, fill)
        }
        canvas.restoreToCount(save)
        if (!single) {
            // The block is one piece, from handle to handle.
            val a = max(left, xOf(startMs.toDouble()) - handleW / 2)
            val z = min(right, xOf(endMs.toDouble()) + handleW / 2)
            if (z > a) {
                fill.color = accent
                canvas.drawRect(a, top, z, top + 3 * dp, fill)
                canvas.drawRect(a, bottom - 3 * dp, z, bottom, fill)
            }
            drawHandle(canvas, xOf(startMs.toDouble()) - handleW, top, bottom)
            drawHandle(canvas, xOf(endMs.toDouble()), top, bottom)
        }
        val x = xOf(positionMs.toDouble())
        if (x in left - 1..right + 1) {
            fill.color = head
            canvas.drawRoundRect(x - dp, 0f, x + dp, height.toFloat(), dp, dp, fill)
            canvas.drawCircle(x, 4 * dp, 4 * dp, fill)
        }
    }

    private fun drawHandle(canvas: Canvas, x: Float, top: Float, bottom: Float) {
        if (x + handleW < 0 || x > width) return
        fill.color = accent
        canvas.drawRoundRect(x, top, x + handleW, bottom, 5 * dp, 5 * dp, fill)
        fill.color = onAccent
        val mid = (top + bottom) / 2
        canvas.drawRoundRect(x + handleW / 2 - dp, mid - 9 * dp, x + handleW / 2 + dp, mid + 9 * dp, dp, dp, fill)
    }

    private fun drawThumbs(canvas: Canvas, top: Float, h: Float) {
        val w = (right - left) / thumbs.size
        for (i in thumbs.indices) {
            val x = left + i * w
            val at = (msAt(x + w / 2) / durationMs * thumbs.size).toInt().coerceIn(thumbs.indices)
            val b = thumbs[at] ?: continue
            // Fill the space, cutting what is left over.
            val k = max(w / b.width, h / b.height)
            val cw = min(b.width.toFloat(), w / k).toInt()
            val ch = min(b.height.toFloat(), h / k).toInt()
            cut.set((b.width - cw) / 2, (b.height - ch) / 2, (b.width + cw) / 2, (b.height + ch) / 2)
            box.set(x, top, x + w, top + h)
            canvas.drawBitmap(b, cut, box, picture)
        }
    }

    private fun drawWave(canvas: Canvas, p: ShortArray, top: Float, bottom: Float) {
        val mid = (top + bottom) / 2
        val half = (bottom - top) / 2
        val bar = 2 * dp
        val pitch = 3 * dp
        val perPx = spanMs / (right - left) / TrimMedia.BIN_MS
        fill.color = wave
        // Bars belong to the file, not to the screen, so they do not flicker while zooming out or moving.
        val shift = ((fromMs / TrimMedia.BIN_MS / perPx) % pitch).toFloat()
        var x = left - shift
        while (x < right) {
            val from = ((fromMs / TrimMedia.BIN_MS) + (x - left) * perPx).toInt()
            val to = max(from + 1, ((fromMs / TrimMedia.BIN_MS) + (x - left + pitch) * perPx).toInt())
            var top1 = 0
            for (i in max(0, from) until min(to, p.size)) if (p[i] > top1) top1 = p[i].toInt()
            val h = max(dp / 2, half * sqrt(top1 / 32767f))
            canvas.drawRect(x, mid - h, x + bar, mid + h, fill)
            x += pitch
        }
    }

    // ------------------------------------------------------------------ touch

    private enum class Grab { NONE, START, END, HEAD, ZOOM, INSIDE, BLOCK }

    private var grab = Grab.NONE
    private var grabOffset = 0f
    private var downX = 0f
    /** From the start of the block to the finger. */
    private var blockMs = 0.0
    private val slop = android.view.ViewConfiguration.get(context).scaledTouchSlop
    private var pinchSpan = 0f
    private var pinchMs = 0.0
    private var pinchStartSpan = 0.0

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val a = xOf(startMs.toDouble()) - handleW / 2
                val b = xOf(endMs.toDouble()) + handleW / 2
                val reach = handleW / 2 + 12 * dp
                grab = when {
                    single -> Grab.HEAD
                    abs(e.x - a) <= reach && abs(e.x - a) <= abs(e.x - b) -> Grab.START
                    abs(e.x - b) <= reach -> Grab.END
                    // With everything chosen there is nowhere to move it.
                    e.x > a && e.x < b && endMs - startMs < durationMs && abs(e.x - xOf(positionMs.toDouble())) > 10 * dp -> Grab.INSIDE
                    else -> Grab.HEAD
                }
                grabOffset = when (grab) { Grab.START -> e.x - xOf(startMs.toDouble()); Grab.END -> e.x - xOf(endMs.toDouble()); else -> 0f }
                downX = e.x
                blockMs = msAt(e.x) - startMs
                if (grab == Grab.INSIDE) return true // a tap or a drag: not known yet
                if (grab != Grab.HEAD) performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                else move(e.x, false)
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) {
                grab = Grab.ZOOM
                pinchSpan = spread(e)
                pinchStartSpan = spanMs
                pinchMs = msAt((e.getX(0) + e.getX(1)) / 2)
            }
            MotionEvent.ACTION_MOVE -> {
                if (grab == Grab.INSIDE && abs(e.x - downX) > slop) {
                    grab = Grab.BLOCK
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                }
                if (grab == Grab.ZOOM && e.pointerCount >= 2) zoom(e) else move(e.x, false)
            }
            MotionEvent.ACTION_UP -> {
                performClick()
                if (grab == Grab.INSIDE) grab = Grab.HEAD
                move(e.x, true)
                grab = Grab.NONE
            }
            MotionEvent.ACTION_CANCEL -> grab = Grab.NONE
        }
        return true
    }

    private fun spread(e: MotionEvent) = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0)).coerceAtLeast(20 * dp)

    private fun zoom(e: MotionEvent) {
        val x = (e.getX(0) + e.getX(1)) / 2
        spanMs = (pinchStartSpan * pinchSpan / spread(e)).coerceIn(min(500.0, durationMs.toDouble()), durationMs.toDouble())
        // The moment that was between the fingers stays there.
        look(pinchMs - (x - left) / (right - left) * spanMs)
    }

    private fun look(from: Double) {
        fromMs = from.coerceIn(0.0, durationMs - spanMs)
        invalidate()
    }

    private fun move(x: Float, done: Boolean) {
        // Holding near a side slides what is seen.
        if (spanMs < durationMs && !done && grab != Grab.INSIDE) {
            if (x < left + 8 * dp) look(fromMs - spanMs * 0.03) else if (x > right - 8 * dp) look(fromMs + spanMs * 0.03)
        }
        val ms = msAt((x - grabOffset).coerceIn(left, right)).toLong().coerceIn(0L, durationMs)
        when (grab) {
            Grab.START -> { startMs = ms.coerceIn(0L, max(0L, endMs - MIN_MS)); positionMs = startMs; onRange?.invoke(startMs, done) }
            Grab.END -> { endMs = ms.coerceIn(min(startMs + MIN_MS, durationMs), durationMs); positionMs = endMs; onRange?.invoke(endMs, done) }
            Grab.BLOCK -> {
                val length = endMs - startMs
                startMs = (msAt(x.coerceIn(left, right)) - blockMs).toLong().coerceIn(0L, durationMs - length)
                endMs = startMs + length
                positionMs = startMs
                onRange?.invoke(startMs, done)
            }
            Grab.HEAD -> { positionMs = ms; onSeek?.invoke(ms, done) }
            else -> Unit
        }
        invalidate()
    }

    companion object {
        const val MIN_MS = 50L
    }
}
