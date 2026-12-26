package com.example.universalmediainstaller.editor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import com.google.android.material.color.MaterialColors
import kotlin.math.hypot

/** The graph of a curve (time across, progress up). Drag the two points to shape it. */
class CurveView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    var curve = Curve.SMOOTH
        set(value) {
            field = value
            // The square fills the graph; only curves that go past the end get room above and below.
            val past = value.shape == Curve.Shape.ELASTIC || value.y1 !in 0f..1f || value.y2 !in 0f..1f
            low = if (past) -0.5f else 0f
            high = if (past) 1.5f else 1f
            invalidate()
        }
    private var low = 0f
    private var high = 1f
    /** Called when the user drags a point. */
    var onEdited: ((Curve) -> Unit)? = null

    private val dp = resources.displayMetrics.density
    private fun color(attr: Int) = MaterialColors.getColor(this, attr)
    private val accent = color(com.google.android.material.R.attr.colorPrimary)
    private val soft = color(com.google.android.material.R.attr.colorOutline)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private var held = 0

    // The margins fit a whole point, so none is ever cut.
    private val left get() = 20 * dp
    private val right get() = width - 20 * dp
    private val graphBottom get() = height - 14 * dp
    private val graphTop get() = 14 * dp
    private fun px(x: Float) = left + x * (right - left)
    private fun py(y: Float) = graphBottom - (y - low) / (high - low) * (graphBottom - graphTop)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), resolveSize((242 * dp).toInt(), heightMeasureSpec))

    override fun onDraw(canvas: Canvas) {
        line.color = soft
        line.strokeWidth = dp
        for (i in 0..4) {
            line.alpha = if (i % 4 == 0) 200 else 70
            canvas.drawLine(px(i / 4f), py(0f), px(i / 4f), py(1f), line)
            canvas.drawLine(px(0f), py(i / 4f), px(1f), py(i / 4f), line)
        }
        path.rewind()
        for (i in 0..100) {
            val t = i / 100f
            if (i == 0) path.moveTo(px(0f), py(0f)) else path.lineTo(px(t), py(curve.at(t)))
        }
        line.color = accent
        line.strokeWidth = 3 * dp
        canvas.drawPath(path, line)
        fill.color = accent
        if (curve.shape == Curve.Shape.BEZIER) {
            line.strokeWidth = 1.5f * dp
            canvas.drawLine(px(0f), py(0f), px(curve.x1), py(curve.y1), line)
            canvas.drawLine(px(1f), py(1f), px(curve.x2), py(curve.y2), line)
            canvas.drawCircle(px(curve.x1), py(curve.y1), 9 * dp, fill)
            canvas.drawCircle(px(curve.x2), py(curve.y2), 9 * dp, fill)
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                // Touching a formula turns it into a curve that can be shaped.
                if (curve.shape != Curve.Shape.BEZIER) curve = Curve.SMOOTH
                val a = hypot(e.x - px(curve.x1), e.y - py(curve.y1))
                val b = hypot(e.x - px(curve.x2), e.y - py(curve.y2))
                held = if (a <= b) 1 else 2
                move(e)
            }
            MotionEvent.ACTION_MOVE -> move(e)
            MotionEvent.ACTION_UP -> performClick()
        }
        return true
    }

    private fun move(e: MotionEvent) {
        val x = ((e.x - left) / (right - left)).coerceIn(0f, 1f)
        val y = (low + (graphBottom - e.y) / (graphBottom - graphTop) * (high - low)).coerceIn(low, high)
        val (l, h) = low to high
        curve = if (held == 1) curve.copy(x1 = x, y1 = y) else curve.copy(x2 = x, y2 = y)
        // The scale stays still under the finger.
        low = l
        high = h
        onEdited?.invoke(curve)
    }
}
