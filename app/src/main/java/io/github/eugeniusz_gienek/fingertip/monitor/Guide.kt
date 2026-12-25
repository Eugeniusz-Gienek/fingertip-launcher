package io.github.eugeniusz_gienek.fingertip.monitor

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.Uri
import android.provider.Settings
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import io.github.eugeniusz_gienek.fingertip.R

/**
 * A page that leads somewhere instead of just saying what's missing. It keeps an eye on [state] (is it
 * installed, is it switched on...) and is drawn anew when that changes, so when you come back from the
 * store or the settings it's already at the next step.
 */
internal class Guide(
    private val activity: Activity,
    builder: AlertDialog.Builder,
    private val leave: (Intent) -> Unit,
    private val state: () -> Any,
    private val fill: Guide.() -> Unit,
) {
    private val ctx = builder.context
    private val box = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(24), dp(8), dp(24), dp(4))
    }
    private var seen: Any = state()
    val dialog: AlertDialog

    init {
        fill()
        dialog = builder.setView(ScrollView(ctx).apply { addView(box) }).show()
    }

    /** Has something changed out there? */
    fun update() {
        if (!dialog.isShowing) return
        val now = state()
        if (now == seen) return
        seen = now
        box.removeAllViews()
        fill()
    }

    // ---------------------------------------------------------------- what a page is made of

    fun paragraph(s: String) = add(small(s))

    fun code(s: String) = add(small(s).apply {
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = GradientDrawable().apply {
            setColor(0x22808080)
            cornerRadius = dp(8).toFloat()
        }
    })

    /** One step of several: ticked off when [done], with what to do ([now]) only for the one that's next. */
    fun step(number: Int, title: Int, done: Boolean, current: Boolean, now: Guide.() -> Unit) {
        add(TextView(ctx).apply {
            text = (if (done) "✓" else "$number.") + "  " + activity.getString(title)
            textSize = 16f
            setTextColor(if (current) MonitorColors.INK else MonitorColors.DIM)
            if (current) setTypeface(typeface, Typeface.BOLD)
        }, below = if (current) 6 else 12)
        if (current) now()
    }

    /** Buttons side by side, each going somewhere. */
    fun buttons(vararg all: Pair<String, () -> Unit>) {
        val row = LinearLayout(ctx)
        all.forEachIndexed { i, (label, action) ->
            row.addView(TextView(ctx).apply {
                text = label
                textSize = 14f
                gravity = Gravity.CENTER
                minHeight = dp(44)
                setPadding(dp(8), dp(6), dp(8), dp(6))
                setTextColor(MonitorColors.BACKGROUND)
                background = RippleDrawable(
                    ColorStateList.valueOf(0x44808080),
                    GradientDrawable().apply {
                        setColor(MonitorColors.PILL_ON)
                        cornerRadius = dp(22).toFloat()
                    },
                    null,
                )
                setOnClickListener { action() }
            }, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f).apply { if (i > 0) marginStart = dp(8) })
        }
        box.addView(row, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(16) })
    }

    fun go(intent: Intent) = leave(intent)

    private fun small(s: String) = TextView(ctx).apply {
        setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Small)
        text = s
    }

    private fun add(v: TextView, below: Int = 12) =
        box.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = dp(below) })

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val SHIZUKU_ON_GITHUB = "https://github.com/RikkaApps/Shizuku"
        private const val PLAY_STORE = "com.android.vending"

        fun developerOptionsOn(activity: Activity) = on(activity, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED)
        fun usbDebuggingOn(activity: Activity) = on(activity, Settings.Global.ADB_ENABLED)
        private fun on(activity: Activity, key: String) = Settings.Global.getInt(activity.contentResolver, key, 0) == 1

        /**
         * Where Shizuku can be had, by name: the app store and Obtainium if this phone has them, its
         * releases on GitHub in any case. All of them are Shizuku's own.
         */
        fun shizukuSources(activity: Activity): List<Pair<String, Intent>> {
            val pm = activity.packageManager
            val out = mutableListOf<Pair<String, Intent>>()
            val store = view("market://details?id=${HelperStarter.SHIZUKU_PACKAGE}")
            val stores = pm.queryIntentActivities(store, PackageManager.MATCH_DEFAULT_ONLY).map { it.activityInfo }
            (stores.firstOrNull { it.packageName == PLAY_STORE } ?: stores.firstOrNull())?.let {
                val name = if (it.packageName == PLAY_STORE) "Google Play" else it.applicationInfo.loadLabel(pm).toString()
                out += name to store.setPackage(it.packageName)
            }
            out += "GitHub" to view("$SHIZUKU_ON_GITHUB/releases/latest")
            val obtainium = view("obtainium://add/$SHIZUKU_ON_GITHUB")
            if (pm.queryIntentActivities(obtainium, PackageManager.MATCH_DEFAULT_ONLY).isNotEmpty()) out += "Obtainium" to obtainium
            return out
        }

        private fun view(uri: String) = Intent(Intent.ACTION_VIEW, Uri.parse(uri))
    }
}
