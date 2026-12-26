package io.github.eugeniusz_gienek.fingertip.battery

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import io.github.eugeniusz_gienek.fingertip.monitor.MonitorColors
import io.github.eugeniusz_gienek.fingertip.monitor.MonitorView
import io.github.eugeniusz_gienek.fingertip.monitor.Sideways
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** Frame, scale and the texts below, shared by both graphs. */
@SuppressLint("ViewConstructor")
internal abstract class PlotView(context: Context, font: Typeface, private val heightDp: Float) : MonitorView(context, font) {
    protected val plot = RectF()
    private var upper = ""
    private var lower = ""
    private var left = ""
    private var right = ""
    private val axis = text(12f, MonitorColors.DIM, Paint.Align.RIGHT)
    private val below = text(12f, MonitorColors.DIM)
    private val line = Paint().apply {
        color = MonitorColors.LINE
        strokeWidth = dp(1f)
    }

    protected fun labels(upper: String, lower: String, left: String, right: String) {
        this.upper = upper
        this.lower = lower
        this.left = left
        this.right = right
        place()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), dp(heightDp).roundToInt() + sp(16f).roundToInt())

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = place()

    private fun place() {
        val scale = max(axis.measureText("100%"), max(axis.measureText(upper), axis.measureText(lower)))
        plot.set(scale + dp(8f), sp(12f) / 2 + dp(2f), width.toFloat(), height - sp(12f) - dp(10f))
    }

    override fun onDraw(canvas: Canvas) {
        val middle = (axis.ascent() + axis.descent()) / 2
        canvas.drawLine(plot.left, plot.top, plot.right, plot.top, line)
        canvas.drawLine(plot.left, plot.bottom, plot.right, plot.bottom, line)
        canvas.drawText(upper, plot.left - dp(8f), plot.top - middle, axis)
        canvas.drawText(lower, plot.left - dp(8f), plot.bottom - middle, axis)
        val base = height - below.descent()
        below.textAlign = Paint.Align.LEFT
        canvas.drawText(left, plot.left, base, below)
        below.textAlign = Paint.Align.RIGHT
        canvas.drawText(right, plot.right, base, below)
    }
}

/** Columns next to each other. Touch one to read it ([onMoment] gets its number, or null when the finger lifts). */
@SuppressLint("ViewConstructor")
internal class ColumnsView(context: Context, font: Typeface, private val color: Int) : PlotView(context, font, 92f) {
    var onMoment: ((Int?) -> Unit)? = null
    private var values = FloatArray(0)
    private var top = 1f
    private var touched: Int? = null
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)

    fun set(values: FloatArray, top: Float, upper: String, lower: String, left: String, right: String) {
        this.values = values
        this.top = max(top, 0.001f)
        labels(upper, lower, left, right)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (values.isEmpty()) return
        val step = plot.width() / values.size
        val gap = if (step > dp(5f)) dp(2f) else dp(0.5f)
        for (i in values.indices) {
            if (values[i] <= 0) continue
            val x = plot.left + i * step
            val y = plot.bottom - plot.height() * (values[i] / top).coerceAtMost(1f)
            fill.color = if (touched == null || touched == i) color else MonitorColors.OTHERS
            canvas.drawRect(x, y, x + step - gap, plot.bottom, fill)
        }
    }

    private val sideways = Sideways(this)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val now = when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                if (values.isEmpty()) return false
                sideways.track(event)
                ((event.x - plot.left) / plot.width() * values.size).toInt().coerceIn(values.indices)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> null
            else -> return true
        }
        if (now != touched) {
            touched = now
            onMoment?.invoke(now)
            invalidate()
        }
        return true
    }
}

/** The battery's health over the years: a dot per charge that could tell, and a line through the middle of them. */
@SuppressLint("ViewConstructor")
internal class HealthView(context: Context, font: Typeface) : PlotView(context, font, 72f) {
    private var points = FloatArray(0)
    private var bottom = 80f
    private var top = 100f
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = MonitorColors.DIM }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = MonitorColors.APPS[0]
        style = Paint.Style.STROKE
        strokeWidth = dp(2f)
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()

    /** [points]: % of the capacity when new, oldest first. */
    fun set(points: FloatArray, left: String, right: String, format: (Float) -> String) {
        this.points = points
        bottom = scaleBottom(points.minOrNull() ?: 80f)
        top = scaleTop(points.maxOrNull() ?: 100f)
        labels(format(top), format(bottom), left, right)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (points.isEmpty()) return
        fun x(i: Int) = if (points.size == 1) plot.centerX() else plot.left + dp(3f) + (plot.width() - dp(6f)) * i / (points.size - 1)
        fun y(v: Float) = plot.bottom - plot.height() * (v - bottom) / (top - bottom)
        for (i in points.indices) canvas.drawCircle(x(i), y(points[i]), dp(2.5f), dot)
        if (points.size < 3) return
        path.rewind()
        smooth(points).forEachIndexed { i, v -> if (i == 0) path.moveTo(x(i), y(v)) else path.lineTo(x(i), y(v)) }
        canvas.drawPath(path, stroke)
    }

    companion object {
        fun scaleBottom(lowest: Float) = (kotlin.math.floor((lowest - 1) / 10) * 10).coerceIn(0f, 90f)
        fun scaleTop(highest: Float) = max(100f, kotlin.math.ceil(highest / 10) * 10)

        /** The average of each point's neighbourhood: single charges are off by a percent or two. */
        fun smooth(points: FloatArray): FloatArray {
            val reach = (points.size / 6).coerceIn(1, 7)
            return FloatArray(points.size) { i ->
                var sum = 0f
                var n = 0f
                for (k in points.indices) {
                    val w = reach + 1 - abs(k - i)
                    if (w <= 0) continue
                    sum += points[k] * w
                    n += w
                }
                sum / n
            }
        }
    }
}
