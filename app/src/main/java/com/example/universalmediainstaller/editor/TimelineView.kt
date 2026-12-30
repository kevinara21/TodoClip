package com.example.universalmediainstaller.editor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.OverScroller
import com.example.universalmediainstaller.R
import com.example.universalmediainstaller.convert.SpeedOption
import com.example.universalmediainstaller.util.FormatHelper
import com.google.android.material.color.MaterialColors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * The tracks, with thumbnails and waveforms. The playhead stays in the middle and the content
 * slides under it. Tap selects, the edges of the selected clip trim it, a long press moves it
 * and two fingers zoom.
 */
class TimelineView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    interface Listener {
        fun onSelect(id: Long?)
        fun onScrubStart()
        /** [done] is true when the content stops moving. */
        fun onScrub(ms: Long, done: Boolean)
        fun onTrim(id: Long, inMs: Long, outMs: Long, atStart: Boolean)
        fun onMoveMain(id: Long, index: Int)
        fun onTrimLayer(id: Long, startMs: Long, endMs: Long)
        /** Audio over the video, and layers. */
        fun onMoveFree(id: Long, startMs: Long)
        /** A keyframe was tapped. */
        fun onJump(ms: Long)
    }

    var listener: Listener? = null
    var visuals: Map<String, MediaVisuals> = emptyMap()
    var project = EditorProject()
        set(value) {
            field = value
            draft = null
            if (mode != Mode.NONE) mode = Mode.CANCELED
            val before = rowCount
            rows = assignRows(value.layers)
            rowCount = if (value.hasVideo) (rows.values.maxOrNull() ?: -1) + 1 else 0
            if (rowCount != before) requestLayout()
            invalidate()
        }
    var selected: Long? = null
        set(value) { field = value; invalidate() }

    /** Time under the playhead. Ignored while the user is moving the timeline. */
    var positionMs: Long
        get() = scrollMs.toLong()
        set(value) {
            if (scrubbing || mode != Mode.NONE) return
            scrollMs = value.toDouble()
            invalidate()
        }

    /** CANCELED waits for the finger to be lifted after the project changed under it. */
    private enum class Mode { NONE, TRIM_START, TRIM_END, MOVE, CANCELED }

    private val dp = resources.displayMetrics.density
    private var scrollMs = 0.0
    private var pxPerMs = 0.04 * dp
    private var mode = Mode.NONE
    private var draft: EditorProject? = null
    private var scrubbing = false
    private var downX = 0f
    private var dragX = 0f
    private var scrollAtDown = 0.0
    private var moveIndex = 0
    private var moveStart = 0L

    private val shown get() = draft ?: project
    private val handleW = 14 * dp

    private fun color(attr: Int) = MaterialColors.getColor(this, attr)
    private val accent = color(com.google.android.material.R.attr.colorPrimary)
    private val onAccent = color(com.google.android.material.R.attr.colorOnPrimary)
    private val laneColor = color(com.google.android.material.R.attr.colorSurfaceVariant)
    private val clipColor = color(com.google.android.material.R.attr.colorPrimaryContainer)
    private val waveColor = color(com.google.android.material.R.attr.colorOnPrimaryContainer)
    private val textColor = color(com.google.android.material.R.attr.colorOnSurfaceVariant)
    private val headColor = color(com.google.android.material.R.attr.colorOnSurface)
    private val backColor = color(com.google.android.material.R.attr.colorSurface)

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * dp; color = accent }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 11 * dp * resources.configuration.fontScale; color = textColor }
    private val picture = Paint(Paint.FILTER_BITMAP_FLAG)
    private val rect = RectF()
    private val path = Path()

    // ------------------------------------------------------------------ geometry

    private val rulerH = 24 * dp
    private fun mainTop() = rulerH + 4 * dp
    private fun mainHeight() = if (shown.hasVideo) 72 * dp else 88 * dp
    private fun overlayTop() = mainTop() + mainHeight() + 10 * dp
    private val overlayHeight = 48 * dp

    private fun xOf(ms: Long) = (width / 2 + (ms - scrollMs) * pxPerMs).toFloat()
    private fun msAt(x: Float) = (scrollMs + (x - width / 2) / pxPerMs).toLong()

    // Layers that overlap in time go on different rows; many rows get thinner.
    private var rows: Map<Long, Int> = emptyMap()
    private var rowCount = 0
    private fun rowPitch() = min(30 * dp, 120 * dp / max(1, rowCount))
    private fun layersTop() = overlayTop() + overlayHeight + 8 * dp

    private fun assignRows(layers: List<Layer>): Map<Long, Int> {
        val ends = mutableListOf<Long>()
        return layers.sortedBy { it.startMs }.associate { l ->
            var row = ends.indexOfFirst { it <= l.startMs }
            if (row < 0) { row = ends.size; ends += 0L }
            ends[row] = l.endMs
            l.id to row
        }
    }

    private fun boundsOf(l: Layer, out: RectF) {
        val top = layersTop() + (rows[l.id] ?: 0) * rowPitch()
        out.set(xOf(l.startMs), top, xOf(l.endMs), top + rowPitch() - 4 * dp)
    }

    /** Any clip or layer; false when there is no such item. */
    private fun boundsOf(p: EditorProject, id: Long?, out: RectF): Boolean {
        p.layer(id)?.let { boundsOf(it, out); return p.hasVideo }
        val c = p.clip(id) ?: return false
        boundsOf(c, p.isMain(c.id), out)
        return true
    }

    private fun boundsOf(c: Clip, main: Boolean, out: RectF) {
        val top = if (main) mainTop() else overlayTop()
        out.set(xOf(c.startMs), top, xOf(c.endMs), top + if (main) mainHeight() else overlayHeight)
    }

    private fun itemAt(x: Float, y: Float): Long? {
        val ms = msAt(x)
        val p = shown
        if (rowCount > 0 && y >= layersTop()) {
            val row = ((y - layersTop()) / rowPitch()).toInt()
            return p.layers.firstOrNull { rows[it.id] == row && it.isActiveAt(ms) }?.id
        }
        val lane = when (y) {
            in mainTop()..mainTop() + mainHeight() -> p.main
            in overlayTop()..overlayTop() + overlayHeight -> p.overlay
            else -> return null
        }
        return lane.firstOrNull { ms >= it.startMs && ms < it.endMs }?.id
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val wanted = (24 + 4 + 72 + 10 + 48 + 6) * dp + if (rowCount > 0) 4 * dp + rowCount * rowPitch() else 0f
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), resolveSize(wanted.toInt(), heightMeasureSpec))
    }

    // ------------------------------------------------------------------ drawing

    override fun onDraw(canvas: Canvas) {
        val p = shown
        drawRuler(canvas)
        val total = p.durationMs
        fill.color = laneColor
        canvas.drawRoundRect(xOf(0), mainTop(), max(xOf(total), xOf(0) + 1), mainTop() + mainHeight(), 8 * dp, 8 * dp, fill)
        if (p.hasVideo) {
            canvas.drawRoundRect(xOf(0), overlayTop(), xOf(total), overlayTop() + overlayHeight, 8 * dp, 8 * dp, fill)
            if (p.overlay.isEmpty()) {
                canvas.drawText(resources.getString(R.string.editor_audio_lane), max(xOf(0), 0f) + 12 * dp, overlayTop() + overlayHeight / 2 + 4 * dp, text)
            }
        }
        p.main.forEach { drawClip(canvas, p, it, true) }
        p.overlay.forEach { drawClip(canvas, p, it, false) }
        if (p.hasVideo) p.layers.forEach { drawLayer(canvas, it) }

        // Audio after the end of the video is not exported: fade it.
        if (p.hasVideo && xOf(total) < width) {
            fill.color = MaterialColors.compositeARGBWithAlpha(backColor, 170)
            canvas.drawRect(xOf(total), overlayTop() - 1, width.toFloat(), height.toFloat(), fill)
        }
        if (mode != Mode.MOVE && boundsOf(p, selected, rect)) {
            drawHandles(canvas, (p.layer(selected)?.durationMs ?: p.clip(selected)?.durationMs ?: 0L))
        }
        drawKeys(canvas, p)
        if (mode == Mode.MOVE) drawMove(canvas, p)

        fill.color = headColor
        val cx = width / 2f
        canvas.drawRoundRect(cx - dp, rulerH - 6 * dp, cx + dp, height.toFloat(), dp, dp, fill)
        canvas.drawCircle(cx, rulerH - 6 * dp, 4 * dp, fill)
    }

    private fun drawRuler(canvas: Canvas) {
        val p = shown
        // One mark for every picture as soon as they fit.
        val picture = 1000.0 / p.fps
        val frameTicks = picture * pxPerMs >= 6 * dp
        if (frameTicks) {
            fill.color = textColor
            fill.alpha = 110
            var n = max(0L, p.frameOf(max(0L, msAt(0f))))
            while (true) {
                val x = xOf(p.msOf(n))
                if (x > width || p.msOf(n) > p.durationMs) break
                canvas.drawRect(x, 18 * dp, x + dp, rulerH, fill)
                n++
            }
            fill.alpha = 255
        }
        // Between seconds the labels count pictures.
        val part = (1..p.fps / 2).firstOrNull { p.fps % it == 0 && it * picture * pxPerMs >= 44 * dp }
        if (part != null) {
            var n = max(0L, p.frameOf(max(0L, msAt(0f))) / part * part)
            while (true) {
                val t = p.msOf(n)
                val x = xOf(t)
                if (x > width || t > p.durationMs) break
                val whole = n % p.fps == 0L
                text.alpha = if (whole) 255 else 170
                canvas.drawText(if (whole) FormatHelper.secondsToHuman(n / p.fps) else "${n % p.fps}f", x + 3 * dp, 14 * dp, text)
                fill.color = textColor
                canvas.drawRect(x, 4 * dp, x + dp, 16 * dp, fill)
                n += part
            }
            text.alpha = 255
            return
        }
        val steps = longArrayOf(1000, 2000, 5000, 10_000, 15_000, 30_000, 60_000, 120_000, 300_000, 600_000, 1_800_000)
        val step = steps.firstOrNull { it * pxPerMs >= 56 * dp } ?: 3_600_000L
        var t = max(0L, msAt(0f) / step * step)
        while (true) {
            val x = xOf(t)
            if (x > width || t > shown.durationMs + step) break
            canvas.drawText(FormatHelper.secondsToHuman(t / 1000), x + 3 * dp, 14 * dp, text)
            fill.color = textColor
            canvas.drawRect(x, 4 * dp, x + dp, 16 * dp, fill)
            t += step
        }
    }

    private fun drawClip(canvas: Canvas, p: EditorProject, c: Clip, main: Boolean) {
        boundsOf(c, main, rect)
        if (rect.right < 0 || rect.left > width) return
        val moving = mode == Mode.MOVE && c.id == selected
        val left = rect.left; val right = rect.right; val top = rect.top; val bottom = rect.bottom
        val save = canvas.save()
        path.rewind()
        path.addRoundRect(left + dp / 2, top, max(right - dp / 2, left + dp), bottom, 8 * dp, 8 * dp, Path.Direction.CW)
        canvas.clipPath(path)
        fill.color = clipColor
        canvas.drawRect(left, top, right, bottom, fill)

        val m = p.mediaOf(c)
        val v = visuals[c.mediaId]
        val isPicture = main && p.hasVideo
        val waveTop = if (isPicture) top + 46 * dp else top + 16 * dp
        if (isPicture && v != null) drawThumbs(canvas, c, m, v, left, right, top, 46 * dp)
        val peaks = v?.peaks
        when {
            peaks != null -> drawWave(canvas, c, peaks, left, right, waveTop, bottom - 2 * dp)
            m.hasAudio && !isPicture ->
                canvas.drawText(resources.getString(R.string.editor_reading_audio), max(left, 0f) + 8 * dp, bottom - 12 * dp, text)
        }
        if (!isPicture) {
            text.color = waveColor
            canvas.drawText(listOfNotNull(speedLabel(c.speed, c.pitch), m.name).joinToString(" · "), max(left, 0f) + 8 * dp, top + 13 * dp, text)
            text.color = textColor
        }
        if (isPicture) speedLabel(c.speed, c.pitch)?.let { drawBadge(canvas, it, max(left, 0f) + 6 * dp, top + 4 * dp) }
        if (moving) canvas.drawColor(MaterialColors.compositeARGBWithAlpha(backColor, 150))
        canvas.restoreToCount(save)
    }

    private fun speedLabel(speed: Float, pitch: Float) = SpeedOption(speed, pitch).takeIf { !it.isNone }?.label

    private fun drawBadge(canvas: Canvas, label: String, x: Float, y: Float) {
        fill.color = 0xB3000000.toInt()
        canvas.drawRoundRect(x, y, x + text.measureText(label) + 10 * dp, y + 17 * dp, 5 * dp, 5 * dp, fill)
        text.color = -1
        canvas.drawText(label, x + 5 * dp, y + 12.5f * dp, text)
        text.color = textColor
    }

    private fun drawLayer(canvas: Canvas, l: Layer) {
        boundsOf(l, rect)
        if (rect.right < 0 || rect.left > width) return
        if (l.kind.isMedia) return drawMediaLayer(canvas, l)
        fill.color = if (!l.kind.isShape) accent else l.color
        fill.alpha = if (mode == Mode.MOVE && l.id == selected) 70 else 255
        canvas.drawRoundRect(rect, 6 * dp, 6 * dp, fill)
        val label = when (l.kind) {
            LayerKind.TEXT -> l.text.replace('\n', ' ')
            LayerKind.IMAGE -> resources.getString(R.string.editor_add_image)
            LayerKind.DRAW -> resources.getString(R.string.editor_add_drawing)
            else -> resources.getString(R.string.editor_add_shape)
        }
        val save = canvas.save()
        canvas.clipRect(rect)
        text.color = if (!l.kind.isShape || MaterialColors.isColorLight(fill.color)) onAccentOver(fill.color) else -1
        canvas.drawText(label, max(rect.left, 0f) + 8 * dp, rect.centerY() + 4 * dp, text)
        text.color = textColor
        canvas.restoreToCount(save)
        fill.alpha = 255
    }

    /** Pictures or sound of a layer that plays a file. */
    private fun drawMediaLayer(canvas: Canvas, l: Layer) {
        val left = rect.left; val right = rect.right; val top = rect.top; val bottom = rect.bottom
        val m = shown.media[l.mediaId] ?: return
        val v = visuals[l.mediaId]
        val save = canvas.save()
        path.rewind()
        path.addRoundRect(left, top, max(right, left + dp), bottom, 6 * dp, 6 * dp, Path.Direction.CW)
        canvas.clipPath(path)
        fill.color = clipColor
        canvas.drawRect(left, top, right, bottom, fill)
        if (l.kind == LayerKind.VIDEO) v?.let { drawThumbs(canvas, l.asClip(), m, it, left, right, top, bottom - top) }
        else v?.peaks?.let { drawWave(canvas, l.asClip(), it, left, right, top + dp, bottom - dp) }
        speedLabel(l.speed, l.pitch)?.let { drawBadge(canvas, it, max(left, 0f) + 6 * dp, top + 2 * dp) }
        if (mode == Mode.MOVE && l.id == selected) canvas.drawColor(MaterialColors.compositeARGBWithAlpha(backColor, 150))
        canvas.restoreToCount(save)
    }

    private fun onAccentOver(color: Int) = if (MaterialColors.isColorLight(color)) 0xFF000000.toInt() else -1

    /** Where the keyframes of an item are, in timeline time. */
    private fun keyTimes(p: EditorProject, id: Long?): List<Long> {
        p.layer(id)?.let { l -> return l.keys.map { l.startMs + it.atMs }.filter { it in l.startMs..l.endMs } }
        val c = p.clip(id) ?: return emptyList()
        return c.keys.map { c.timeOf(it.atMs) }.filter { it in c.startMs..c.endMs }
    }

    private fun drawKeys(canvas: Canvas, p: EditorProject) {
        if (mode == Mode.MOVE || !p.hasVideo) return
        for (id in p.video.map { it.id } + p.layers.map { it.id }) {
            val times = keyTimes(p, id)
            if (times.isEmpty() || !boundsOf(p, id, rect)) continue
            val r = if (id == selected) 7 * dp else 4.5f * dp
            val y = if (p.layer(id) != null) rect.centerY() else rect.top + 34 * dp
            for (t in times) {
                val x = xOf(t)
                path.rewind()
                path.moveTo(x, y - r); path.lineTo(x + r, y); path.lineTo(x, y + r); path.lineTo(x - r, y); path.close()
                fill.color = 0xFF000000.toInt()
                stroke.color = 0xFF000000.toInt()
                canvas.drawPath(path, stroke)
                fill.color = if (abs(t - scrollMs) <= KEY_REACH_MS) KEY_HERE else -1
                canvas.drawPath(path, fill)
                stroke.color = accent
            }
        }
    }

    private fun drawThumbs(canvas: Canvas, c: Clip, m: EditorMedia, v: MediaVisuals, left: Float, right: Float, top: Float, h: Float) {
        if (v.thumbs.isEmpty()) return
        val ratio = if (m.width > 0 && m.height > 0) m.width.toFloat() / m.height else 16f / 9
        val w = h * ratio.coerceIn(0.4f, 3f)
        var x = left + if (left < 0) (-left / w).toInt() * w else 0f
        val end = min(right, width.toFloat())
        while (x < end) {
            val source = c.inMs + ((x + w / 2 - left) / pxPerMs * c.speed).toLong()
            v.thumbs[(source / v.thumbStepMs).toInt().coerceIn(0, v.thumbs.size - 1)]?.let {
                rect.set(x, top, x + w, top + h)
                canvas.drawBitmap(it, null, rect, picture)
            }
            x += w
        }
    }

    private fun drawWave(canvas: Canvas, c: Clip, peaks: ShortArray, left: Float, right: Float, top: Float, bottom: Float) {
        val bar = 2 * dp
        val mid = (top + bottom) / 2
        val half = (bottom - top) / 2
        fill.color = waveColor
        fill.alpha = (60 + 160 * c.volume).toInt()
        // Bars stay fixed to the clip, so they do not flicker while scrolling.
        var n = if (left < 0) (-left / (bar * 1.5f)).toInt() else 0
        while (true) {
            val x = left + n * bar * 1.5f
            if (x >= min(right, width.toFloat())) break
            val from = ((c.inMs + (x - left) / pxPerMs * c.speed) / Waveform.BIN_MS).toInt()
            val to = max(from + 1, ((c.inMs + (x - left + bar * 1.5f) / pxPerMs * c.speed) / Waveform.BIN_MS).toInt())
            var peak = 0
            for (i in from until min(to, peaks.size)) if (peaks[i] > peak) peak = peaks[i].toInt()
            // Square root: quiet sounds stay visible next to loud ones.
            val h = max(dp / 2, half * sqrt(peak / Short.MAX_VALUE.toFloat()) * (0.2f + 0.8f * c.volume))
            canvas.drawRect(x, mid - h, x + bar, mid + h, fill)
            n++
        }
        fill.alpha = 255
    }

    /** Around [rect]. */
    private fun drawHandles(canvas: Canvas, durationMs: Long) {
        val l = rect.left; val r = rect.right; val t = rect.top; val b = rect.bottom
        val grip = min(9 * dp, (b - t) / 3)
        canvas.drawRoundRect(l, t, r, b, 8 * dp, 8 * dp, stroke)
        for (x in floatArrayOf(l - handleW, r)) {
            fill.color = accent
            canvas.drawRoundRect(x, t, x + handleW, b, 5 * dp, 5 * dp, fill)
            fill.color = onAccent
            canvas.drawRoundRect(x + handleW / 2 - dp, (t + b) / 2 - grip, x + handleW / 2 + dp, (t + b) / 2 + grip, dp, dp, fill)
        }
        if (mode == Mode.TRIM_START || mode == Mode.TRIM_END) {
            val label = shown.timecode(durationMs)
            fill.color = accent
            val w = text.measureText(label) + 12 * dp
            val x = ((l + r) / 2 - w / 2).coerceIn(4 * dp, max(4 * dp, width - w - 4 * dp))
            canvas.drawRoundRect(x, t + 2 * dp, x + w, t + 20 * dp, 9 * dp, 9 * dp, fill)
            text.color = onAccent
            canvas.drawText(label, x + 6 * dp, t + 15 * dp, text)
            text.color = textColor
        }
    }

    /** Where the clip being moved would land. */
    private fun drawMove(canvas: Canvas, p: EditorProject) {
        val layer = p.layer(selected)
        val c = p.clip(selected)
        if (layer != null) {
            boundsOf(layer.copy(startMs = moveStart), rect)
        } else if (c == null) {
            return
        } else if (p.isMain(c.id)) {
            val others = p.main.filter { it.id != c.id }
            val x = when {
                others.isEmpty() -> xOf(0)
                moveIndex < others.size -> xOf(others[moveIndex].startMs)
                else -> xOf(others.last().endMs)
            }
            fill.color = accent
            canvas.drawRoundRect(x - 2 * dp, mainTop() - 4 * dp, x + 2 * dp, mainTop() + mainHeight() + 4 * dp, 2 * dp, 2 * dp, fill)
            boundsOf(c, true, rect)
            rect.offset(dragX - downX, 0f)
        } else {
            boundsOf(c.copy(startMs = moveStart), false, rect)
        }
        fill.color = accent
        fill.alpha = 90
        canvas.drawRoundRect(rect, 8 * dp, 8 * dp, fill)
        fill.alpha = 255
        canvas.drawRoundRect(rect, 8 * dp, 8 * dp, stroke)
    }

    // ------------------------------------------------------------------ touch

    private val scroller = OverScroller(context)

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            performClick()
            val key = keyAt(e.x, e.y)
            if (key != null) listener?.onJump(key) else listener?.onSelect(itemAt(e.x, e.y))
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (mode != Mode.NONE) return true
            beginScrub()
            scrollTo(scrollMs + dx / pxPerMs)
            return true
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (mode != Mode.NONE || !scrubbing) return true
            scroller.fling((scrollMs * pxPerMs).toInt(), 0, -vx.toInt(), 0, 0, (project.durationMs * pxPerMs).toInt(), 0, 0)
            postInvalidateOnAnimation()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (mode != Mode.NONE || zooming) return
            val id = itemAt(e.x, e.y) ?: return
            listener?.onScrubStart()
            listener?.onSelect(id)
            selected = id
            mode = Mode.MOVE
            downX = e.x
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            updateMove(e.x)
        }
    })

    private var zooming = false
    private val zoom = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            zooming = true
            return mode == Mode.NONE
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            val fit = width * 0.8 / max(1000L, project.durationMs)
            pxPerMs = (pxPerMs * d.scaleFactor).coerceIn(min(fit, 0.04 * dp), 2.0 * dp)
            invalidate()
            return true
        }
    })

    private fun beginScrub() {
        if (scrubbing) return
        scrubbing = true
        parent?.requestDisallowInterceptTouchEvent(true)
        listener?.onScrubStart()
    }

    private fun scrollTo(ms: Double) {
        scrollMs = ms.coerceIn(0.0, project.durationMs.toDouble())
        listener?.onScrub(scrollMs.toLong(), done = false)
        invalidate()
    }

    private fun endScrub() {
        if (!scrubbing) return
        scrubbing = false
        listener?.onScrub(scrollMs.toLong(), done = true)
    }

    override fun computeScroll() {
        if (!scrubbing || scroller.isFinished) return
        if (scroller.computeScrollOffset()) {
            scrollTo(scroller.currX / pxPerMs)
            if (scroller.isFinished) endScrub() else postInvalidateOnAnimation()
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true)
                zooming = false
                mode = handleAt(e.x, e.y)
                downX = e.x
                scrollAtDown = scrollMs
                if (mode != Mode.NONE) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    listener?.onScrubStart()
                    performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    return true
                }
            }
            MotionEvent.ACTION_MOVE -> when (mode) {
                Mode.TRIM_START, Mode.TRIM_END -> { updateTrim(e.x); return true }
                Mode.MOVE -> { updateMove(e.x); return true }
                Mode.CANCELED -> return true
                Mode.NONE -> Unit
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> if (mode != Mode.NONE) {
                finishDrag(commit = e.actionMasked == MotionEvent.ACTION_UP)
                // Lets the detector forget the long press.
                val cancel = MotionEvent.obtain(e).apply { action = MotionEvent.ACTION_CANCEL }
                gestures.onTouchEvent(cancel)
                cancel.recycle()
                return true
            }
        }
        if (mode == Mode.NONE) zoom.onTouchEvent(e)
        if (!zooming) gestures.onTouchEvent(e)
        if ((e.actionMasked == MotionEvent.ACTION_UP || e.actionMasked == MotionEvent.ACTION_CANCEL) && scroller.isFinished) endScrub()
        return true
    }

    /** Only the selected item's keyframes answer. */
    private fun keyAt(x: Float, y: Float): Long? {
        if (!project.hasVideo || !boundsOf(project, selected, rect) || y < rect.top || y > rect.bottom) return null
        return keyTimes(project, selected).minByOrNull { abs(xOf(it) - x) }?.takeIf { abs(xOf(it) - x) < 14 * dp }
    }

    private fun handleAt(x: Float, y: Float): Mode {
        if (!boundsOf(project, selected, rect)) return Mode.NONE
        if (y < rect.top || y > rect.bottom) return Mode.NONE
        val reach = 12 * dp
        // Mostly outside the clip, so short clips can still be tapped.
        val inside = min(8 * dp, rect.width() / 4)
        return when (x) {
            in rect.left - handleW - reach..rect.left + inside -> Mode.TRIM_START
            in rect.right - inside..rect.right + handleW + reach -> Mode.TRIM_END
            else -> Mode.NONE
        }
    }

    private fun updateTrim(x: Float) {
        val delta = ((x - downX) / pxPerMs).toLong()
        // Layers and the tracks count the time of the timeline; the edges of a clip, that of its file.
        project.layer(selected)?.let { l ->
            draft = if (mode == Mode.TRIM_START) project.trimLayer(l.id, l.startMs + delta, l.endMs) else project.trimLayer(l.id, l.startMs, l.endMs + delta)
            invalidate()
            return
        }
        val c = project.clip(selected) ?: return
        val inFile = fileTime(delta, c.speed)
        val p = if (mode == Mode.TRIM_START) project.trim(c.id, c.inMs + inFile, c.outMs) else project.trim(c.id, c.inMs, c.outMs + inFile)
        draft = p
        // On the main track the start is fixed, so slide the view to keep the edge under the finger.
        if (mode == Mode.TRIM_START && project.isMain(c.id)) {
            scrollMs = scrollAtDown + ((p.clip(c.id)?.durationMs ?: c.durationMs) - c.durationMs)
        }
        invalidate()
    }

    private fun updateMove(x: Float) {
        dragX = x
        project.layer(selected)?.let { l ->
            moveStart = snap(l.id, l.durationMs, max(0L, l.startMs + ((x - downX) / pxPerMs).toLong()))
            invalidate()
            return
        }
        val c = project.clip(selected) ?: return
        if (project.isMain(c.id)) {
            val at = msAt(x)
            moveIndex = project.main.filter { it.id != c.id }.count { at > (it.startMs + it.endMs) / 2 }
        } else {
            moveStart = snap(c.id, c.durationMs, max(0L, c.startMs + ((x - downX) / pxPerMs).toLong()))
        }
        invalidate()
    }

    /** Sticks to the start, the playhead and the edges of other clips. */
    private fun snap(id: Long, durationMs: Long, start: Long): Long {
        val marks = listOf(0L, scrollMs.toLong()) + project.main.map { it.endMs } +
            project.overlay.filter { it.id != id }.flatMap { listOf(it.startMs, it.endMs) } +
            project.layers.filter { it.id != id }.flatMap { listOf(it.startMs, it.endMs) }
        val near = marks.flatMap { listOf(it, it - durationMs) }.filter { it >= 0 }.minByOrNull { abs(it - start) } ?: return start
        return if (abs(near - start) * pxPerMs < 8 * dp) near else start
    }

    private fun finishDrag(commit: Boolean) {
        val was = mode
        val id = selected
        val result = draft
        mode = Mode.NONE
        draft = null
        if (was == Mode.TRIM_START) scrollMs = scrollAtDown
        invalidate()
        if (!commit || id == null) return
        when (was) {
            Mode.TRIM_START, Mode.TRIM_END ->
                result?.layer(id)?.let { listener?.onTrimLayer(id, it.startMs, it.endMs) } ?: result?.clip(id)?.let { listener?.onTrim(id, it.inMs, it.outMs, was == Mode.TRIM_START) }
            Mode.MOVE -> when {
                abs(dragX - downX) < 4 * dp -> Unit
                project.isMain(id) -> listener?.onMoveMain(id, moveIndex)
                else -> listener?.onMoveFree(id, moveStart)
            }
            else -> Unit
        }
    }

    private companion object {
        /** Keyframe under the playhead. */
        const val KEY_HERE = 0xFFFFD60A.toInt()
    }
}
