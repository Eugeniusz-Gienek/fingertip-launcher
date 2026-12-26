package io.github.eugeniusz_gienek.fingertip.monitor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Icon
import kotlin.math.roundToInt

/**
 * A number for the status bar. That only takes the shape of an icon, not its colours, so the digits are
 * cut out of a badge: bare ones next to the clock look like its seconds. The battery's level gets a badge
 * that looks like a battery, or there would be two numbers and no telling which is which.
 *
 * One picture, painted over again and again. Not thread-safe.
 */
internal class Badge(density: Float) {
    private val bitmap: Bitmap = Bitmap.createBitmap((24 * density).roundToInt(), (24 * density).roundToInt(), Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bitmap)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val bounds = Rect()
    private val digits = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    }

    fun icon(text: String, battery: Boolean = false): Icon {
        bitmap.eraseColor(Color.TRANSPARENT)
        val side = bitmap.width.toFloat()
        val top = side * if (battery) 0.15f else 0.04f
        val bottom = side * if (battery) 1f else 0.96f
        if (battery) canvas.drawRoundRect(side * 0.3f, 0f, side * 0.7f, side * 0.3f, side * 0.07f, side * 0.07f, paint)
        canvas.drawRoundRect(0f, top, side, bottom, side * 0.2f, side * 0.2f, paint)
        val room = side * 0.86f
        digits.textScaleX = 1f
        digits.textSize = side * if (battery) 0.92f else 0.98f // digits are about 0.7 of that
        val width = digits.measureText(text)
        if (width > room) digits.textScaleX = room / width
        // Squeezing has its limits; past them the digits get smaller.
        if (digits.textScaleX < 0.75f) {
            digits.textSize *= digits.textScaleX / 0.75f
            digits.textScaleX = 0.75f
        }
        digits.getTextBounds(text, 0, text.length, bounds)
        canvas.drawText(text, side / 2, (top + bottom) / 2 - bounds.exactCenterY(), digits)
        return Icon.createWithBitmap(bitmap)
    }
}
