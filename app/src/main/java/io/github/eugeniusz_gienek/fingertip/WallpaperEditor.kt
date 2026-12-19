package io.github.eugeniusz_gienek.fingertip

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.ImageView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Where a picture sits on the screen-sized output: its centre ([cx], [cy], output pixels) and
 * how many output pixels one picture pixel takes ([scale]).
 */
internal data class Placement(val scale: Float, val cx: Float, val cy: Float)

/** The maths of the crop and scale editor, kept apart from the view so it can be tested. */
internal object Framing {

    /** Whole picture visible; bars where it doesn't reach. */
    fun fit(imgW: Int, imgH: Int, outW: Int, outH: Int) =
        Placement(min(outW.toFloat() / imgW, outH.toFloat() / imgH), outW / 2f, outH / 2f)

    /** Screen filled; whatever sticks out is cut. */
    fun fill(imgW: Int, imgH: Int, outW: Int, outH: Int) =
        Placement(max(outW.toFloat() / imgW, outH.toFloat() / imgH), outW / 2f, outH / 2f)

    /** From fit down to a fifth of it (lots of bars), up to ten times fill (a close crop). */
    fun clampScale(scale: Float, imgW: Int, imgH: Int, outW: Int, outH: Int): Float =
        scale.coerceIn(fit(imgW, imgH, outW, outH).scale / 5f, fill(imgW, imgH, outW, outH).scale * 10f)

    /** The picture's centre stays on the screen, so it can't be dragged away and lost. */
    fun clamp(p: Placement, imgW: Int, imgH: Int, outW: Int, outH: Int) = Placement(
        clampScale(p.scale, imgW, imgH, outW, outH),
        p.cx.coerceIn(0f, outW.toFloat()),
        p.cy.coerceIn(0f, outH.toFloat()),
    )

    /** Zoom by [factor] around the output point ([fx], [fy]), which stays where it is. */
    fun zoom(p: Placement, factor: Float, fx: Float, fy: Float, imgW: Int, imgH: Int, outW: Int, outH: Int): Placement {
        val scale = clampScale(p.scale * factor, imgW, imgH, outW, outH)
        val k = scale / p.scale
        return clamp(Placement(scale, fx + (p.cx - fx) * k, fy + (p.cy - fy) * k), imgW, imgH, outW, outH)
    }

    fun isFill(p: Placement, imgW: Int, imgH: Int, outW: Int, outH: Int): Boolean {
        val f = fill(imgW, imgH, outW, outH)
        return abs(p.scale - f.scale) < f.scale * 0.01f && abs(p.cx - f.cx) < 1f && abs(p.cy - f.cy) < 1f
    }

    fun matrix(p: Placement, imgW: Int, imgH: Int): Matrix = Matrix().apply {
        postTranslate(-imgW / 2f, -imgH / 2f)
        postScale(p.scale, p.scale)
        postTranslate(p.cx, p.cy)
    }

    /** The final picture, exactly screen-sized, with [bars] wherever the picture doesn't reach. */
    fun render(src: Bitmap, p: Placement, outW: Int, outH: Int, bars: Int): Bitmap {
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(bars or 0xFF000000.toInt())
        c.drawBitmap(src, matrix(p, src.width, src.height), Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG))
        return out
    }

    /**
     * Portrait output in the screen's own shape, at the panel's native resolution (so nothing is
     * upscaled on a 4K screen), but no more than [maxSide] on the long side.
     */
    fun outputSize(w: Int, h: Int, maxSide: Int = 4096): Pair<Int, Int> {
        val short = min(w, h).coerceAtLeast(1)
        val long = max(w, h).coerceAtLeast(1)
        if (long <= maxSide) return short to long
        val k = maxSide.toFloat() / long
        return (short * k).roundToInt().coerceAtLeast(1) to maxSide
    }
}

/**
 * The editing surface: a screen-shaped frame with the picture inside. Pinch to zoom, drag to
 * move, double-tap to switch between fit and fill. Outside the frame the picture is dimmed so
 * you see what gets cut.
 */
@SuppressLint("ViewConstructor")
internal class WallpaperEditorView(
    context: Context,
    private val picture: Bitmap,
    private val outW: Int,
    private val outH: Int,
    var bars: Int,
) : View(context) {

    var placement: Placement = Framing.fill(picture.width, picture.height, outW, outH)
        set(value) {
            field = Framing.clamp(value, picture.width, picture.height, outW, outH)
            invalidate()
        }

    /** A picture of the home screen laid over the frame, to see how clock and apps will sit. */
    var overlay: Bitmap? = null
        set(value) {
            field = value
            invalidate()
        }

    private val frame = RectF()
    private var f = 1f // view pixels per output pixel
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)
    private val dimPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply { alpha = 70 }
    private val framePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = 0xCCFFFFFF.toInt()
        strokeWidth = context.resources.displayMetrics.density
    }
    private val overlayPaint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun fit() {
        placement = Framing.fit(picture.width, picture.height, outW, outH)
    }

    fun fill() {
        placement = Framing.fill(picture.width, picture.height, outW, outH)
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        val margin = 20 * resources.displayMetrics.density
        val availW = (w - 2 * margin).coerceAtLeast(1f)
        val availH = (h - 2 * margin).coerceAtLeast(1f)
        f = min(availW / outW, availH / outH)
        val fw = outW * f
        val fh = outH * f
        frame.set((w - fw) / 2, (h - fh) / 2, (w + fw) / 2, (h + fh) / 2)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(BACKDROP)
        val m = Framing.matrix(placement, picture.width, picture.height).apply {
            postScale(f, f)
            postTranslate(frame.left, frame.top)
        }
        canvas.drawBitmap(picture, m, dimPaint)
        canvas.save()
        canvas.clipRect(frame)
        canvas.drawColor(bars or 0xFF000000.toInt())
        canvas.drawBitmap(picture, m, imagePaint)
        overlay?.let { canvas.drawBitmap(it, null, frame, overlayPaint) }
        canvas.restore()
        canvas.drawRect(frame, framePaint)
    }

    private var lastFocusX = 0f
    private var lastFocusY = 0f

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            lastFocusX = d.focusX
            lastFocusY = d.focusY
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            // Two fingers both zoom and move: follow the point between them.
            val moved = placement.copy(
                cx = placement.cx + (d.focusX - lastFocusX) / f,
                cy = placement.cy + (d.focusY - lastFocusY) / f,
            )
            lastFocusX = d.focusX
            lastFocusY = d.focusY
            val fx = (d.focusX - frame.left) / f
            val fy = (d.focusY - frame.top) / f
            placement = Framing.zoom(moved, d.scaleFactor, fx, fy, picture.width, picture.height, outW, outH)
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (scaler.isInProgress || e2.pointerCount > 1) return false
            placement = placement.copy(cx = placement.cx - dx / f, cy = placement.cy - dy / f)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (Framing.isFill(placement, picture.width, picture.height, outW, outH)) fit() else fill()
            return true
        }
    })

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaler.onTouchEvent(event)
        gestures.onTouchEvent(event)
        return true
    }

    private companion object {
        val BACKDROP = Color.rgb(16, 16, 16)
    }
}

/** A thumbnail cell in the screen's own shape (height = width × [ratio]). */
@SuppressLint("ViewConstructor")
internal class AspectImageView(context: Context, private val ratio: Float) : ImageView(context) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(w, (w * ratio).roundToInt())
    }
}
