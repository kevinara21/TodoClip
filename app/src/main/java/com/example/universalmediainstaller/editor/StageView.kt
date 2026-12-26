package com.example.universalmediainstaller.editor

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewConfiguration
import com.google.android.material.color.MaterialColors
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.min

/**
 * Covers the preview: draws the layers and lets the fingers move, resize and turn the selected
 * layer or video clip.
 */
class StageView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    interface Listener {
        fun onStageTap(hit: Long?)
        fun onStageDragStart(id: Long)
        /** While dragging, so the video under this view can follow. */
        fun onStageLive(id: Long, pose: Pose)
        fun onStagePose(id: Long, pose: Pose)
        /** The outline of a mask was drawn. */
        fun onSketchDone()
    }

    enum class Tool(val label: String) { FREE("Trazo libre"), CURVE("Puntos con curvas"), LINES("Puntos con rectas") }

    /**
     * A drawing in progress: a new layer, the lines of [layerId], or the mask of [maskOf].
     * [toView] turns the item's own units into this view's pixels; [box] is the item in its own units.
     */
    class Sketch(val layerId: Long?, val maskOf: Long?, val toView: Matrix, val box: RectF) {
        val strokes = mutableListOf<Stroke>()
        /** The last stroke still takes points. */
        var open = false
    }

    var sketch: Sketch? = null
        set(value) { field = value; invalidate() }
    var tool = Tool.FREE
        set(value) { field = value; sketch?.open = false; invalidate() }
    var penColor = -1
    var penWidth = 14f
    var penFilled = false

    /** False when the item cannot be seen now. */
    fun startSketch(layer: Layer?, maskOf: Long?): Boolean {
        val unit = min(width, height) / LayerRenderer.UNIT
        val m = Matrix()
        val box = RectF()
        if (layer != null) {
            val pose = layer.poseAt(positionMs)
            if (pose.scale <= 0.01f) return false
            m.postScale(pose.scale * unit, pose.scale * unit)
            m.postRotate(pose.rotation)
            m.postTranslate(pose.x * width, pose.y * height)
        } else if (maskOf != null) {
            if (!place(project, maskOf)) return false
            m.set(matrix2)
            box.set(rect)
        } else {
            m.postScale(unit, unit)
            m.postTranslate(width / 2f, height / 2f)
        }
        sketch = Sketch(layer?.id, maskOf, m, box).also { it.strokes += layer?.strokes.orEmpty() }
        return true
    }

    fun undoSketch() {
        val k = sketch ?: return
        val last = k.strokes.removeLastOrNull() ?: return
        if (k.open && last.count > 1) k.strokes += last.copy(points = last.points.dropLast(2)) else k.open = false
        invalidate()
    }

    /** Shown instead of [project] while something is being adjusted. */
    var draft: EditorProject? = null
        set(value) { field = value; invalidate() }

    /** Where the video is playing, to draw clips with effects from its pictures. */
    var video: () -> TextureView? = { null }
    private var picture: Bitmap? = null
    private var grabbing = false
    private val grab = object : Runnable {
        override fun run() {
            grabbing = false
            if (!isAttachedToWindow || !isShown || clipWithEffects() == null) return
            val v = video()
            if (v != null && v.isAvailable && v.width > 0 && v.height > 0) {
                val k = min(1f, 540f / min(v.width, v.height))
                val w = (v.width * k).toInt().coerceAtLeast(1)
                val h = (v.height * k).toInt().coerceAtLeast(1)
                val b = picture?.takeIf { it.width == w && it.height == h } ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                v.getBitmap(b)
                picture = b
            }
            invalidate()
        }
    }

    private fun clipWithEffects(): Clip? {
        val p = shown()
        if (!p.hasVideo) return null
        return p.mainClipAt(positionMs)?.takeIf { it.mask != null || !it.poseAt(positionMs).fx.isNone }
    }

    /** Covers the video with the same picture, effects included. */
    private fun drawClip(canvas: Canvas) {
        val c = clipWithEffects() ?: return
        if (!grabbing) {
            grabbing = true
            postDelayed(grab, 30)
        }
        val b = picture ?: return
        if (!place(shown(), c.id)) return
        canvas.drawColor(Color.BLACK)
        renderer.drawPicture(canvas, width, height, b, rect.width(), rect.height(), c, c.poseAt(positionMs))
    }

    var listener: Listener? = null
    var project = EditorProject()
        set(value) { field = value; live = null; invalidate() }
    var selected: Long? = null
        set(value) { field = value; invalidate() }
    var positionMs = 0L
        set(value) { field = value; invalidate() }

    /** An unsaved change to one item. */
    private var live: Pair<Long, Pose>? = null

    fun showLive(id: Long, pose: Pose?) {
        live = pose?.let { id to it }
        invalidate()
    }

    private val renderer = LayerRenderer().apply { videoFrame = { layerPicture(it) } }

    /** What a video layer shows now. */
    var layerPicture: (Layer) -> Bitmap? = { null }
    private val dp = resources.displayMetrics.density
    private val frame = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2 * dp
        color = MaterialColors.getColor(this@StageView, com.google.android.material.R.attr.colorPrimary)
    }
    private val rect = RectF()
    private val matrix2 = Matrix()

    private fun shown(): EditorProject {
        val base = draft ?: project
        val (id, pose) = live ?: return base
        return base.setPose(id, positionMs, pose)
    }

    override fun onDraw(canvas: Canvas) {
        val p = shown()
        if (!p.hasVideo) return
        drawClip(canvas)
        val k = sketch
        if (k != null) {
            renderer.draw(canvas, width, height, p.layers.filter { it.id != k.layerId }, positionMs)
            return drawSketch(canvas, k)
        }
        renderer.draw(canvas, width, height, p.layers, positionMs)
        val id = selected ?: return
        if (!place(p, id)) return
        val save = canvas.save()
        canvas.concat(matrix2)
        val values = FloatArray(9).also { matrix2.getValues(it) }
        frame.strokeWidth = 2 * dp / hypot(values[0], values[3]).coerceAtLeast(0.001f)
        canvas.drawRect(rect, frame)
        canvas.restoreToCount(save)
        frame.strokeWidth = dp
        if (snappedX) canvas.drawLine(width / 2f, 0f, width / 2f, height.toFloat(), frame)
        if (snappedY) canvas.drawLine(0f, height / 2f, width.toFloat(), height / 2f, frame)
    }

    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)

    private fun drawSketch(canvas: Canvas, k: Sketch) {
        val save = canvas.save()
        canvas.concat(k.toView)
        renderer.drawStrokes(canvas, k.strokes)
        canvas.restoreToCount(save)
        val s = k.strokes.lastOrNull()?.takeIf { k.open } ?: return
        val pts = s.points.toFloatArray().also { k.toView.mapPoints(it) }
        for (i in 0 until s.count) {
            dot.color = Color.BLACK
            canvas.drawCircle(pts[2 * i], pts[2 * i + 1], 7 * dp, dot)
            dot.color = if (i == 0) frame.color else Color.WHITE
            canvas.drawCircle(pts[2 * i], pts[2 * i + 1], 5.5f * dp, dot)
        }
    }

    private var heldPoint = -1
    private var heldIsNew = false

    private fun sketchTouch(e: MotionEvent, k: Sketch) {
        val inverse = Matrix()
        if (!k.toView.invert(inverse)) return
        val at = floatArrayOf(e.x, e.y).also { inverse.mapPoints(it) }
        val reach = inverse.mapRadius(1f)
        val free = tool == Tool.FREE || k.maskOf != null
        val last = k.strokes.lastOrNull()
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> if (free) {
                // Masks are outlined with a line that can be seen at any size.
                if (k.maskOf != null) k.strokes.clear()
                k.strokes += if (k.maskOf != null) Stroke(at.toList(), frame.color, 3 * dp * reach) else Stroke(at.toList(), penColor, penWidth)
            } else {
                heldPoint = -1
                if (k.open && last != null) {
                    heldPoint = (0 until last.count).minByOrNull { hypot(last.points[2 * it] - at[0], last.points[2 * it + 1] - at[1]) }
                        ?.takeIf { hypot(last.points[2 * it] - at[0], last.points[2 * it + 1] - at[1]) < 22 * dp * reach } ?: -1
                }
                heldIsNew = heldPoint < 0
                if (heldIsNew) {
                    if (k.open && last != null) k.strokes[k.strokes.lastIndex] = last.copy(points = last.points + at.toList())
                    else k.strokes += Stroke(at.toList(), penColor, penWidth, smooth = tool == Tool.CURVE)
                    k.open = true
                    heldPoint = k.strokes.last().count - 1
                }
                downX = e.x
                downY = e.y
                dragging = false
            }
            MotionEvent.ACTION_MOVE -> if (last == null) return else if (free) {
                val n = last.points.size
                if (hypot(last.points[n - 2] - at[0], last.points[n - 1] - at[1]) > 3 * dp * reach) {
                    k.strokes[k.strokes.lastIndex] = last.copy(points = last.points + at.toList())
                }
            } else if (heldPoint in 0 until last.count) {
                if (!dragging && hypot(e.x - downX, e.y - downY) < ViewConfiguration.get(context).scaledTouchSlop) return
                dragging = true
                k.strokes[k.strokes.lastIndex] = last.copy(points = last.points.toMutableList().also {
                    it[2 * heldPoint] = at[0]
                    it[2 * heldPoint + 1] = at[1]
                })
            }
            MotionEvent.ACTION_UP -> {
                performClick()
                if (last == null) return
                if (free) {
                    if (penFilled && k.maskOf == null) k.strokes[k.strokes.lastIndex] = last.copy(closed = true, filled = true)
                    if (k.maskOf != null) listener?.onSketchDone()
                } else if (!heldIsNew && !dragging) {
                    // Tapping the first point closes the shape; tapping the last one leaves it open.
                    if (heldPoint == 0 && last.count > 2) {
                        k.strokes[k.strokes.lastIndex] = last.copy(closed = true, filled = penFilled)
                        k.open = false
                    } else if (heldPoint == last.count - 1) {
                        k.open = false
                    }
                }
            }
        }
        invalidate()
    }

    /** Fills [rect] with the item's own box and [matrix2] with where it is; false when it is not on screen now. */
    private fun place(p: EditorProject, id: Long): Boolean {
        val layer = p.layer(id)
        val pose: Pose
        val unit: Float
        if (layer != null) {
            if (!layer.isActiveAt(positionMs) || layer.kind == LayerKind.AUDIO) return false
            pose = layer.shownAt(positionMs).pose
            unit = min(width, height) / LayerRenderer.UNIT
            renderer.boundsOf(layer, width / unit, rect)
        } else {
            val c = p.video.firstOrNull { it.id == id } ?: return false
            if (p.mainClipAt(positionMs)?.id != id) return false
            pose = c.poseAt(positionMs)
            unit = 1f
            val m = p.mediaOf(c)
            val mw = if (m.width > 0) m.width.toFloat() else width.toFloat()
            val mh = if (m.height > 0) m.height.toFloat() else height.toFloat()
            val fit = min(width / mw, height / mh)
            rect.set(-mw * fit / 2, -mh * fit / 2, mw * fit / 2, mh * fit / 2)
        }
        matrix2.reset()
        matrix2.postScale(pose.scale * unit, pose.scale * unit)
        matrix2.postRotate(pose.rotation)
        matrix2.postTranslate(pose.x * width, pose.y * height)
        return true
    }

    private fun hit(x: Float, y: Float): Long? = project.layers.lastOrNull { l ->
        if (!place(project, l.id)) return@lastOrNull false
        val inverse = Matrix()
        if (!matrix2.invert(inverse)) return@lastOrNull false
        val pt = floatArrayOf(x, y)
        inverse.mapPoints(pt)
        rect.contains(pt[0], pt[1])
    }?.id

    // ------------------------------------------------------------------ touch

    private var target: Long? = null
    private var hitAtDown: Long? = null
    private var start = Pose()
    private var dragging = false
    private var downX = 0f
    private var downY = 0f
    private var startSpan = 0f
    private var startAngle = 0f
    private var snappedX = false
    private var snappedY = false

    private fun centre(e: MotionEvent): Pair<Float, Float> =
        if (e.pointerCount < 2) e.x to e.y else (e.getX(0) + e.getX(1)) / 2 to (e.getY(0) + e.getY(1)) / 2

    private fun span(e: MotionEvent) = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0)).coerceAtLeast(1f)
    private fun angle(e: MotionEvent) = Math.toDegrees(atan2(e.getY(1) - e.getY(0), e.getX(1) - e.getX(0)).toDouble()).toFloat()

    /** Fingers were added or lifted: go on from what is shown. */
    private fun rebase(x: Float, y: Float) {
        downX = x
        downY = y
        target?.let { id -> start = live?.second ?: project.posed(id)?.poseAt(positionMs) ?: Pose() }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (!project.hasVideo || width == 0) return false
        sketch?.let {
            parent?.requestDisallowInterceptTouchEvent(true)
            sketchTouch(e, it)
            return true
        }
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                hitAtDown = hit(e.x, e.y)
                // An item too small to pinch can be handled from anywhere once selected.
                target = selected?.takeIf { place(project, it) } ?: hitAtDown
                if (hitAtDown != null && project.layer(selected) == null) target = hitAtDown
                dragging = false
                rebase(e.x, e.y)
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) {
                val (x, y) = centre(e)
                rebase(x, y)
                startSpan = span(e)
                startAngle = angle(e)
            }
            MotionEvent.ACTION_POINTER_UP -> if (e.pointerCount == 2) {
                val left = 1 - e.actionIndex
                rebase(e.getX(left), e.getY(left))
            }
            MotionEvent.ACTION_MOVE -> drag(e)
            MotionEvent.ACTION_UP -> {
                val id = target
                val pose = live?.second
                snappedX = false
                snappedY = false
                if (dragging && id != null && pose != null) {
                    listener?.onStagePose(id, pose)
                } else if (!dragging) {
                    performClick()
                    listener?.onStageTap(hitAtDown)
                }
                live = null
                invalidate()
            }
            MotionEvent.ACTION_CANCEL -> {
                val id = target
                live = null
                snappedX = false
                snappedY = false
                if (dragging && id != null) project.posed(id)?.let { listener?.onStageLive(id, it.poseAt(positionMs)) }
                invalidate()
            }
        }
        return true
    }

    private fun drag(e: MotionEvent) {
        val id = target ?: return
        val (x, y) = centre(e)
        if (!dragging) {
            if (e.pointerCount < 2 && hypot(x - downX, y - downY) < ViewConfiguration.get(context).scaledTouchSlop) return
            dragging = true
            listener?.onStageDragStart(id)
            // Pausing may have moved the playhead a little.
            rebase(x, y)
            if (e.pointerCount >= 2) { startSpan = span(e); startAngle = angle(e) }
        }
        var pose = start.copy(x = start.x + (x - downX) / width, y = start.y + (y - downY) / height)
        if (e.pointerCount >= 2) {
            var turn = angle(e) - startAngle
            if (turn > 180) turn -= 360 else if (turn < -180) turn += 360
            var rotation = start.rotation + turn
            val straight = Math.round(rotation / 90) * 90f
            if (abs(rotation - straight) < 3) rotation = straight
            pose = pose.copy(scale = (start.scale * span(e) / startSpan).coerceIn(MIN_SCALE, MAX_SCALE), rotation = rotation)
        }
        snappedX = abs(pose.x - 0.5f) * width < 6 * dp
        snappedY = abs(pose.y - 0.5f) * height < 6 * dp
        if (snappedX) pose = pose.copy(x = 0.5f)
        if (snappedY) pose = pose.copy(y = 0.5f)
        live = id to pose
        listener?.onStageLive(id, pose)
        invalidate()
    }

    companion object {
        const val MIN_SCALE = 0.05f
        const val MAX_SCALE = 8f
    }
}
