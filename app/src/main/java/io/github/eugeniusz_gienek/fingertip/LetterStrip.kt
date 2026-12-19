package io.github.eugeniusz_gienek.fingertip

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.TypedValue
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View

/**
 * Vertical A–Z strip for jumping through the app list, the same idea as in the Kodi app: touch or drag
 * over a letter to jump to the first app starting with it. Only letters that exist are shown.
 */
class LetterStrip(context: Context) : View(context) {

    /** [index] into the letters given to [setLetters]; [touching] is false once the finger lifts. */
    var onLetter: ((index: Int, touching: Boolean) -> Unit)? = null

    var letters: List<String> = emptyList()
        private set

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val maxTextSize = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 13f, resources.displayMetrics)
    private var color = Color.WHITE
    private var activeIndex = -1
    private var font: Typeface = Typeface.DEFAULT

    init {
        val vertical = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 8f, resources.displayMetrics).toInt()
        setPadding(0, vertical, 0, vertical)
    }

    fun setLetters(newLetters: List<String>) {
        if (newLetters == letters) return
        letters = newLetters
        activeIndex = -1
        invalidate()
    }

    fun setStyle(textColor: Int, typeface: Typeface) {
        color = textColor
        font = typeface
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (letters.isEmpty()) return
        val cell = (height - paddingTop - paddingBottom) / letters.size.toFloat()
        paint.textSize = min(maxTextSize, cell * 0.85f)
        val fm = paint.fontMetrics
        val baselineOffset = -(fm.ascent + fm.descent) / 2f
        val x = width / 2f
        for (i in letters.indices) {
            val active = i == activeIndex
            paint.color = color
            paint.alpha = if (active) 255 else 190
            paint.typeface = if (active) Typeface.create(font, Typeface.BOLD) else font
            canvas.drawText(letters[i], x, paddingTop + cell * i + cell / 2f + baselineOffset, paint)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (letters.isEmpty()) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                if (event.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
                val cell = (height - paddingTop - paddingBottom) / letters.size.toFloat()
                val index = ((event.y - paddingTop) / cell).toInt().coerceIn(0, letters.size - 1)
                if (index != activeIndex) {
                    activeIndex = index
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    invalidate()
                    onLetter?.invoke(index, true)
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                parent?.requestDisallowInterceptTouchEvent(false)
                if (activeIndex >= 0) onLetter?.invoke(activeIndex, false)
                activeIndex = -1
                invalidate()
            }
        }
        return true
    }

    private fun min(a: Float, b: Float) = if (a < b) a else b
}
