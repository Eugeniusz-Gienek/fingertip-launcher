package io.github.eugeniusz_gienek.fingertip.monitor

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.TextView

/** The pieces the dark full-screen pages are made of. */
internal class Kit(private val activity: Activity, val font: Typeface) {
    fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density + 0.5f).toInt()

    fun label(sizeSp: Float, color: Int, s: String = "") = TextView(activity).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        typeface = font
        includeFontPadding = false
        setLineSpacing(0f, 1.12f)
        text = s
    }

    fun pill(color: Int) = RippleDrawable(
        ColorStateList.valueOf(0x44808080),
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(24).toFloat()
        },
        null,
    )

    /** A small quiet button, as at the top of the pages. */
    fun chip(s: String, onClick: () -> Unit) = label(13f, MonitorColors.INK, s).apply {
        gravity = Gravity.CENTER
        minHeight = dp(40)
        setPadding(dp(14), dp(4), dp(14), dp(4))
        background = pill(MonitorColors.PILL)
        setOnClickListener { onClick() }
    }

    /** The one to press. */
    fun button(s: String, onClick: () -> Unit) = label(15f, MonitorColors.BACKGROUND, s).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        background = pill(MonitorColors.PILL_ON)
        setOnClickListener { onClick() }
    }

    /** Title and explanation on the left; number and bar on the right. */
    fun row(title: String, sub: String, value: String, fraction: Float, color: Int, onClick: (() -> Unit)? = null): View = LinearLayout(activity).apply {
        setPadding(0, dp(8), 0, dp(8))
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(16f, MonitorColors.INK, title).apply {
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            })
            addView(label(12.5f, MonitorColors.DIM, sub))
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(16) })
        addView(LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(16f, MonitorColors.INK, value).apply { gravity = Gravity.END }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(BarView(activity).apply { set(fraction, color) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(6)).apply { topMargin = dp(6) })
        }, LinearLayout.LayoutParams(dp(128), WRAP_CONTENT))
        if (onClick != null) setOnClickListener { onClick() }
    }
}
