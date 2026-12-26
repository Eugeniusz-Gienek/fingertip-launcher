package io.github.eugeniusz_gienek.fingertip.monitor

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.util.TypedValue
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

internal object MonitorColors {
    val BACKGROUND = Color.rgb(16, 24, 25)
    val INK = Color.rgb(239, 239, 239)
    val DIM = Color.rgb(154, 166, 167)
    val LINE = Color.rgb(38, 48, 47)
    val TRACK = Color.rgb(43, 53, 54)
    val PILL = Color.rgb(28, 38, 39)
    val PILL_ON = Color.rgb(223, 239, 240)
    val ACCENT = Color.rgb(127, 227, 238)

    /** Android itself, and all the apps too small for a colour: greys, so they stay in the background. */
    val SYSTEM = Color.rgb(121, 135, 137)
    val OTHERS = Color.rgb(62, 73, 74)

    /** Four colours that stay apart for colour-blind eyes too, on this background, in this order. */
    val APPS = intArrayOf(Color.rgb(51, 140, 237), Color.rgb(231, 102, 36), Color.rgb(0, 168, 136), Color.rgb(210, 142, 5))
}

/**
 * Which app has which colour. An app keeps its colour as long as it's among the biggest, whatever
 * its place, so the graph doesn't change colours under your eyes.
 */
internal class ColorSlots(private val size: Int = MonitorColors.APPS.size) {
    private val slots = arrayOfNulls<Int>(size)

    /** [biggest]: apps, biggest first. Returns app → slot for the first [size] of them. */
    fun update(biggest: List<Int>): Map<Int, Int> {
        val top = biggest.take(size)
        for (i in slots.indices) if (slots[i] !in top) slots[i] = null
        for (app in top) if (app !in slots) slots[slots.indexOfFirst { it == null }] = app
        return slots.withIndex().mapNotNull { (i, app) -> app?.let { it to i } }.toMap()
    }
}

internal abstract class MonitorView(context: Context, protected val font: Typeface) : View(context) {
    protected fun dp(v: Float) = v * resources.displayMetrics.density
    protected fun sp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)
    protected fun text(size: Float, color: Int, align: Paint.Align = Paint.Align.LEFT) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = sp(size)
        this.color = color
        textAlign = align
        typeface = font
    }
}

/** One htop-like line: name, a row of ticks, the numbers. */
@SuppressLint("ViewConstructor")
internal class MeterView(context: Context, font: Typeface, private val name: String) : MonitorView(context, font) {
    private var fraction: Float? = null
    private var value = ""
    private val namePaint = text(14f, MonitorColors.DIM)
    private val valuePaint = text(14f, MonitorColors.INK, Paint.Align.RIGHT)
    private val tick = Paint()

    /** Widths shared by the meters under each other, so their ticks line up. */
    var nameWidth = 0f
    var valueWidth = 0f

    fun naturalNameWidth() = namePaint.measureText(name)
    fun naturalValueWidth() = valuePaint.measureText(value)

    fun set(fraction: Float?, value: String) {
        this.fraction = fraction
        this.value = value
        contentDescription = "$name $value"
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), sp(14f).roundToInt() + dp(12f).roundToInt())

    override fun onDraw(canvas: Canvas) {
        val base = height / 2f - (namePaint.ascent() + namePaint.descent()) / 2
        canvas.drawText(name, 0f, base, namePaint)
        canvas.drawText(value, width.toFloat(), base, valuePaint)
        val from = nameWidth + dp(14f)
        val to = width - valueWidth - dp(14f)
        val step = dp(6f)
        val count = floor((to - from) / step).toInt()
        val f = fraction ?: 0f
        for (i in 0 until count) {
            tick.color = if (i < f * count) MonitorColors.INK else MonitorColors.TRACK
            canvas.drawRect(from + i * step, height / 2f - dp(6.5f), from + i * step + dp(3f), height / 2f + dp(6.5f), tick)
        }
    }
}

/** One coloured layer of the graph. */
internal class Layer(val color: Int, val values: FloatArray)

/**
 * One bar per slice, as wide as the time it covers. What an app used stands on what the others used,
 * with a hairline in between unless the piece is too thin to give any of it away. [top]: the % at the
 * upper edge of [plot].
 */
internal fun drawStack(canvas: Canvas, plot: RectF, top: Float, starts: LongArray, ends: LongArray, layers: List<Layer>, hairline: Float, fill: Paint) {
    fun x(ago: Long) = plot.right - plot.width() * ago / Recorder.KEEP_MS
    fun y(percent: Float) = plot.bottom - plot.height() * percent / top
    for (i in ends.indices) {
        val left = x(starts[i])
        val right = (x(ends[i]) - hairline).coerceAtLeast(left + 1f)
        var sum = 0f
        for (layer in layers) {
            val value = layer.values[i]
            if (value <= 0f) continue
            val from = y(sum)
            sum += value
            val to = y(sum)
            fill.color = layer.color
            canvas.drawRect(left, if (from - to > hairline * 3) to + hairline else to, right, from, fill)
        }
    }
}

/**
 * CPU of the last five minutes, apps stacked on each other. Touch it to see one moment
 * ([onMoment] gets the slice, or null when the finger lifts).
 */
@SuppressLint("ViewConstructor")
internal class StackView(context: Context, font: Typeface, private val labels: List<String>) : MonitorView(context, font) {
    var onMoment: ((Int?) -> Unit)? = null

    private var starts = LongArray(0)
    private var ends = LongArray(0)
    private var layers: List<Layer> = emptyList()
    private var top = 20f
    private var touched: Int? = null

    private val axis = text(12f, MonitorColors.DIM, Paint.Align.RIGHT)
    private val below = text(12f, MonitorColors.DIM)
    private val line = Paint().apply {
        color = MonitorColors.LINE
        strokeWidth = dp(1f)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val hairline = dp(1f)
    private val marker = Paint().apply {
        color = MonitorColors.INK
        strokeWidth = dp(1f)
    }
    private val plot = RectF()

    /** [starts], [ends]: milliseconds ago, oldest first. [layers]: from the bottom up. */
    fun set(starts: LongArray, ends: LongArray, layers: List<Layer>, total: FloatArray) {
        this.starts = starts
        this.ends = ends
        this.layers = layers
        top = scaleFor(total.maxOrNull() ?: 0f)
        touched?.let { if (it >= ends.size) touched = null }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), dp(176f).roundToInt() + sp(16f).roundToInt())

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) =
        plot.set(axis.measureText("100%") + dp(8f), sp(12f) / 2 + dp(2f), w.toFloat(), h - sp(12f) - dp(10f))

    private fun x(ago: Long) = plot.right - plot.width() * ago / Recorder.KEEP_MS
    private fun y(percent: Float) = plot.bottom - plot.height() * percent / top

    override fun onDraw(canvas: Canvas) {
        for (i in 0..GRID) {
            val v = top * i / GRID
            canvas.drawLine(plot.left, y(v), plot.right, y(v), line)
            canvas.drawText("${v.roundToInt()}%", plot.left - dp(8f), y(v) - (axis.ascent() + axis.descent()) / 2, axis)
        }
        val base = height - below.descent()
        labels.forEachIndexed { i, s ->
            below.textAlign = when (i) {
                0 -> Paint.Align.LEFT
                labels.lastIndex -> Paint.Align.RIGHT
                else -> Paint.Align.CENTER
            }
            canvas.drawText(s, plot.left + plot.width() * i / labels.lastIndex.coerceAtLeast(1), base, below)
        }
        if (ends.isEmpty()) return
        canvas.save()
        canvas.clipRect(plot)
        drawStack(canvas, plot, top, starts, ends, layers, hairline, fill)
        touched?.let { i -> x((starts[i] + ends[i]) / 2).let { canvas.drawLine(it, plot.top, it, plot.bottom, marker) } }
        canvas.restore()
    }

    private val sideways = Sideways(this)

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                if (ends.isEmpty()) return false
                sideways.track(event)
                val i = ends.indices.minByOrNull { abs(x((starts[it] + ends[it]) / 2) - event.x) }
                if (i != touched) {
                    touched = i
                    onMoment?.invoke(i)
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                touched = null
                onMoment?.invoke(null)
                invalidate()
            }
        }
        return true
    }

    companion object {
        private const val GRID = 4

        /** The top of the scale: a round number a bit above the highest point, 20% at least. */
        fun scaleFor(highest: Float): Float = floatArrayOf(20f, 40f, 60f, 80f, 100f).first { highest <= it || it == 100f }
    }
}

/** A single line on its own scale (battery temperature). NaN leaves a gap. */
@SuppressLint("ViewConstructor")
internal class LineView(context: Context, font: Typeface) : MonitorView(context, font) {
    private var ago = LongArray(0)
    private var values = FloatArray(0)
    private var low = 25f
    private var high = 40f

    private val axis = text(12f, MonitorColors.DIM, Paint.Align.RIGHT)
    private val grid = Paint().apply {
        color = MonitorColors.LINE
        strokeWidth = dp(1f)
    }
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = MonitorColors.INK
        strokeWidth = dp(2f)
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val path = Path()

    fun set(ago: LongArray, values: FloatArray) {
        this.ago = ago
        this.values = values
        val known = values.filter { !it.isNaN() }
        if (known.isNotEmpty()) {
            // Ten degrees at least, so ordinary flicker doesn't look like a fever.
            low = floor((known.min() - 1) / 5) * 5
            high = max(ceil((known.max() + 1) / 5) * 5, low + 10)
        }
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), dp(52f).roundToInt() + sp(12f).roundToInt())

    override fun onDraw(canvas: Canvas) {
        // The same left edge as the graph above, so the times line up.
        val left = axis.measureText("100%") + dp(8f)
        val top = sp(12f) / 2 + dp(2f)
        val bottom = height - sp(12f) / 2 - dp(2f)
        fun y(v: Float) = bottom - (bottom - top) * (v - low) / (high - low)
        for (v in floatArrayOf(low, high)) {
            canvas.drawLine(left, y(v), width.toFloat(), y(v), grid)
            canvas.drawText("${v.roundToInt()}°", left - dp(8f), y(v) - (axis.ascent() + axis.descent()) / 2, axis)
        }
        path.rewind()
        var pen = false
        for (i in values.indices) {
            if (values[i].isNaN()) {
                pen = false
                continue
            }
            val x = width - (width - left) * ago[i] / Recorder.KEEP_MS
            if (pen) path.lineTo(x, y(values[i])) else path.moveTo(x, y(values[i]))
            pen = true
        }
        canvas.save()
        canvas.clipRect(left, 0f, width.toFloat(), height.toFloat())
        canvas.drawPath(path, stroke)
        canvas.restore()
    }
}

/** The bar at the right of an app's row. */
@SuppressLint("ViewConstructor")
internal class BarView(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var fraction = 0f
    private var color = MonitorColors.OTHERS

    fun set(fraction: Float, color: Int) {
        this.fraction = fraction.coerceIn(0f, 1f)
        this.color = color
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val r = height / 2f
        paint.color = MonitorColors.PILL
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, paint)
        if (fraction <= 0f) return
        paint.color = color
        canvas.drawRoundRect(0f, 0f, max(width * fraction, height.toFloat()), height.toFloat(), r, r, paint)
    }
}

/** Coloured squares with names, wrapped over as many lines as they need. */
@SuppressLint("ViewConstructor")
internal class LegendView(context: Context, font: Typeface) : MonitorView(context, font) {
    private var items: List<Pair<Int, String>> = emptyList()
    private val label = text(12.5f, MonitorColors.DIM)
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG)

    fun set(items: List<Pair<Int, String>>) {
        if (items == this.items) return
        this.items = items
        contentDescription = items.joinToString(", ") { it.second }
        requestLayout()
        invalidate()
    }

    /** Runs over the items' places; returns the height they take. */
    private fun place(width: Int, draw: ((x: Float, y: Float, item: Pair<Int, String>, name: String) -> Unit)?): Float {
        val square = dp(10f)
        val lineHeight = sp(12.5f) + dp(8f)
        var x = 0f
        var y = 0f
        for (item in items) {
            val room = width - square - dp(6f)
            val name = android.text.TextUtils.ellipsize(item.second, android.text.TextPaint(label), room, android.text.TextUtils.TruncateAt.END).toString()
            val w = square + dp(6f) + label.measureText(name)
            if (x > 0 && x + w > width) {
                x = 0f
                y += lineHeight
            }
            draw?.invoke(x, y, item, name)
            x += w + dp(14f)
        }
        return if (items.isEmpty()) 0f else y + lineHeight
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, ceil(place(w, null)).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val square = dp(10f)
        val middle = sp(12.5f) / 2 + dp(2f)
        place(width) { x, y, item, name ->
            mark.color = item.first
            canvas.drawRoundRect(x, y + middle - square / 2, x + square, y + middle + square / 2, dp(2f), dp(2f), mark)
            canvas.drawText(name, x + square + dp(6f), y + middle - (label.ascent() + label.descent()) / 2, label)
        }
    }
}

/**
 * For a chart on a page that scrolls: a finger moving sideways is after the chart, which then keeps it. Up or
 * down it's after the page, wherever it began.
 */
internal class Sideways(private val view: View) {
    private val slop = ViewConfiguration.get(view.context).scaledTouchSlop
    private var x = 0f
    private var y = 0f

    fun track(event: MotionEvent) {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            x = event.x
            y = event.y
        } else if (abs(event.x - x) > slop && abs(event.x - x) >= abs(event.y - y)) {
            view.parent?.requestDisallowInterceptTouchEvent(true)
        }
    }
}

/** Next to each other, as wide as their words, and on to the next line when there's no more room. */
@SuppressLint("ViewConstructor")
internal class ChipsView(context: Context, private val gap: Int) : ViewGroup(context) {
    /** Where each one goes; returns how tall it all gets. */
    private fun place(width: Int, put: (View, Int, Int) -> Unit): Int {
        var x = 0
        var y = 0
        var tall = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (x > 0 && x + c.measuredWidth > width) {
                x = 0
                y += tall + gap
                tall = 0
            }
            put(c, x, y)
            x += c.measuredWidth + gap
            tall = max(tall, c.measuredHeight)
        }
        return y + tall
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val any = MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        for (i in 0 until childCount) getChildAt(i).measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.AT_MOST), any)
        setMeasuredDimension(width, place(width) { _, _, _ -> })
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        place(r - l) { c, x, y -> c.layout(x, y, x + c.measuredWidth, y + c.measuredHeight) }
    }
}
