package io.github.eugeniusz_gienek.fingertip.battery

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.icu.text.NumberFormat
import android.icu.util.MeasureUnit
import android.net.Uri
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.eugeniusz_gienek.fingertip.R
import io.github.eugeniusz_gienek.fingertip.monitor.Formats
import io.github.eugeniusz_gienek.fingertip.monitor.HeatLog
import io.github.eugeniusz_gienek.fingertip.monitor.HelperClient
import io.github.eugeniusz_gienek.fingertip.monitor.Kit
import io.github.eugeniusz_gienek.fingertip.monitor.LiveSettings
import io.github.eugeniusz_gienek.fingertip.monitor.MonitorColors
import java.time.ZoneId
import java.util.Locale
import kotlin.math.roundToInt

/**
 * The battery: how it's doing now, how much of it is left compared to when it was new, what the last
 * charge did, and what has used it since. Everything but the present comes from [BatteryLog], which
 * only writes if you switched it on here.
 */
internal class BatteryScreen(
    private val activity: Activity,
    font: Typeface,
    private val dialogTheme: Int,
    /** An app's name as the launcher shows it. */
    private val nameOf: (packageName: String) -> String?,
    private val openAppInfo: (packageName: String) -> Unit,
    private val openMonitor: () -> Unit,
    /** The settings of the battery notification. */
    private val openNote: () -> Unit,
) {
    private val kit = Kit(activity, font)
    private val formats = Formats(activity)
    private val settings = BatterySettings(activity)
    private val main = Handler(Looper.getMainLooper())
    private val locale: Locale get() = activity.resources.configuration.locales[0] ?: Locale.getDefault()

    private var screen: Dialog? = null
    private var popup: AlertDialog? = null
    private var visible = false
    private var touching = false
    private var report: BatteryReport? = null
    private var androidHealth: Int? = null

    /** Names of apps that aren't in the launcher's list. */
    private var otherNames = emptyMap<String, String>()
    private var ticks = 0

    private lateinit var bell: ImageView
    private lateinit var level: TextView
    private lateinit var now: TextView
    private lateinit var remaining: TextView
    private lateinit var body: LinearLayout

    /** Sent you to Android's settings and expects you back. */
    var awaited = false
        private set

    val isShowing: Boolean get() = screen?.isShowing == true

    private val tick = object : Runnable {
        override fun run() {
            main.removeCallbacks(this)
            if (!visible || !isShowing) return
            showNow()
            if (ticks++ % RELOAD_EVERY == 0) load()
            main.postDelayed(this, REFRESH_MS)
        }
    }

    // ---------------------------------------------------------------- showing and hiding

    fun show() {
        if (isShowing) return
        val d = Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar)
        d.setContentView(build(d))
        d.window?.apply {
            setLayout(MATCH_PARENT, MATCH_PARENT)
            setBackgroundDrawable(ColorDrawable(MonitorColors.BACKGROUND))
        }
        d.setOnDismissListener {
            popup?.dismiss()
            visible = false
            main.removeCallbacks(tick)
            screen = null
            report = null
        }
        screen = d
        visible = true
        ticks = 0
        d.show()
        tick.run()
    }

    fun dismiss() {
        popup?.dismiss()
        screen?.dismiss()
    }

    fun setVisible(on: Boolean) {
        visible = on
        ticks = 0
        if (on) tick.run() else main.removeCallbacks(tick)
    }

    fun arrived() {
        awaited = false
    }

    // ---------------------------------------------------------------- the frame

    private fun build(d: Dialog): View {
        val ctx = d.context
        val page = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(20), kit.dp(12), kit.dp(20), kit.dp(24))
        }
        bell = ImageView(ctx).apply {
            setImageResource(R.drawable.ms_notifications)
            contentDescription = text(R.string.bat_note_title)
            scaleType = ImageView.ScaleType.CENTER
            setOnClickListener { openNote() }
        }
        showBell()
        page.addView(LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = kit.dp(40)
            addView(kit.label(24f, MonitorColors.INK, text(R.string.bat_title)), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(bell, LinearLayout.LayoutParams(kit.dp(40), kit.dp(40)).apply { marginEnd = kit.dp(8) })
            addView(kit.chip(text(R.string.mon_title), openMonitor))
        })
        level = kit.label(44f, MonitorColors.INK)
        now = kit.label(14.5f, MonitorColors.INK)
        remaining = kit.label(12.5f, MonitorColors.DIM)
        page.addView(LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, kit.dp(10), 0, 0)
            addView(level, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = kit.dp(16) })
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                addView(now)
                addView(remaining, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = kit.dp(3) })
            }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        })
        body = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        page.addView(body)
        fill()
        return FrameLayout(ctx).apply {
            setBackgroundColor(MonitorColors.BACKGROUND)
            addView(ScrollView(ctx).apply {
                isVerticalScrollBarEnabled = false
                addView(page)
            }, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
    }

    /** Lit while the battery notification is on. */
    fun showBell() {
        if (!::bell.isInitialized) return
        val on = LiveSettings(activity).batteryOn
        bell.background = kit.pill(if (on) MonitorColors.PILL_ON else MonitorColors.PILL)
        bell.setColorFilter(if (on) MonitorColors.BACKGROUND else MonitorColors.INK)
        bell.isSelected = on
    }

    /** Something changed that didn't happen in here. */
    fun reload() {
        if (isShowing) load()
    }

    // ---------------------------------------------------------------- filling in

    private fun showNow() {
        val b = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val percent = b.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / b.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        level.text = formats.percent(percent.toFloat(), 0)
        val heat = HeatLog.now(activity)
        now.text = listOfNotNull(
            heat.watts?.let { text(if (heat.charging) R.string.mon_power_charging else R.string.mon_power_using, formats.measure(it, MeasureUnit.WATT, 1)) },
            heat.amps?.let { (if (heat.charging) "+" else "−") + number((it * 1000).roundToInt()) + " mA" },
            heat.celsius?.let(formats::celsius),
        ).joinToString(" · ")

        val r = report
        val on = lasts(percent, r?.onRate ?: 0.0)
        val off = lasts(percent, r?.offRate ?: 0.0)
        remaining.text = when {
            heat.charging || on == 0L -> ""
            off == 0L -> text(R.string.bat_left_on, formats.duration(on))
            else -> text(R.string.bat_left, formats.duration(on), formats.duration(off))
        }
        remaining.visibility = if (remaining.text.isEmpty()) View.GONE else View.VISIBLE
    }

    /** ms until empty, in steps of ten minutes: more exact would be made up. 0 if unknown. */
    private fun lasts(percent: Int, rate: Double): Long = if (rate <= 0) 0 else (percent / rate * 6).roundToInt().coerceAtLeast(1) * 600_000L

    private fun load() {
        val design = Battery.design(activity)
        BatteryLog.read(activity) { samples, charges ->
            val r = BatteryReport.make(samples, charges, design, ZoneId.systemDefault()) { from, to -> Battery.usage(activity, from, to) }
            val health = HelperClient.batteryHealth()
            val names = r.drain?.apps.orEmpty().take(MAX_APPS * 2).associate { it.app to nameElsewhere(it.app) }
            main.post {
                if (!isShowing || touching) return@post
                report = r
                androidHealth = health
                otherNames = names
                fill()
                showNow()
            }
        }
    }

    private fun fill() {
        body.removeAllViews()
        val r = report ?: return
        if (!settings.record && r.since == 0L) {
            askToRecord()
            return
        }
        health(r)
        lastCharge(r)
        drain(r)
        history(r)
        recorder(r)
    }

    private fun section(title: Int, aside: String = "") {
        body.addView(View(activity).apply { setBackgroundColor(MonitorColors.LINE) }, LinearLayout.LayoutParams(MATCH_PARENT, kit.dp(1)).apply { topMargin = kit.dp(18) })
        body.addView(LinearLayout(activity).apply {
            setPadding(0, kit.dp(16), 0, kit.dp(6))
            addView(kit.label(17f, MonitorColors.INK, text(title)), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = kit.dp(12) })
            addView(kit.label(12.5f, MonitorColors.DIM, aside).apply { gravity = Gravity.END })
        })
    }

    private fun note(s: String, above: Int = 4): TextView = kit.label(13f, MonitorColors.DIM, s).also { add(it, above) }

    private fun add(v: View, above: Int = 0) = body.addView(v, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = kit.dp(above) })

    /** Next to each other, as wide as their words. */
    private fun chips(vararg chips: View) = LinearLayout(activity).apply {
        for (c in chips) addView(c, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = kit.dp(8) })
    }

    private fun askToRecord() {
        section(R.string.bat_record_title)
        note(text(R.string.bat_record_text))
        add(kit.button(text(R.string.bat_record_start)) { record(true) }, 14)
        androidSays()?.let { note(it, 14) }
    }

    // ---------------------------------------------------------------- health

    private fun health(r: BatteryReport) {
        val measured = r.measured
        section(R.string.bat_health, if (measured.isEmpty()) "" else text(R.string.bat_measured, number(measured.size)))
        if (!r.tells && r.since > 0 && r.charges.isNotEmpty()) {
            note(text(R.string.bat_no_counter))
        } else if (r.capacity <= 0) {
            note(text(R.string.bat_health_wait, formats.percent(BatteryMath.MEASURE_POINTS.toFloat(), 0)))
        }
        if (r.capacity > 0 && r.design <= 0) note(mah(r.capacity.toDouble()))
        if (r.capacity > 0 && r.design > 0) {
            add(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(kit.label(32f, MonitorColors.INK, formats.percent(r.capacity * 100f / r.design, 0)), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginEnd = kit.dp(16) })
                addView(kit.label(14f, MonitorColors.INK, text(R.string.bat_capacity, mah(r.capacity.toDouble()), mah(r.design.toDouble()))), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            })
            if (measured.size > 1) {
                add(HealthView(activity, kit.font).apply {
                    set(
                        FloatArray(measured.size) { measured[it].capacity * 100f / r.design }, date(measured.first().from), date(measured.last().from),
                    ) { formats.percent(it, 0) }
                    contentDescription = text(R.string.bat_health)
                }, 10)
            }
        }
        androidSays()?.let { note(it, 8) }
        if (r.capacity <= 0 && !HelperClient.connected) {
            note(text(R.string.bat_health_helper))
            add(chips(kit.chip(text(R.string.mon_title), openMonitor)), 8)
        }
        if (r.tells) {
            val words = if (r.design > 0) text(R.string.bat_design, mah(r.design.toDouble())) else text(R.string.bat_design_unknown)
            add(kit.label(13f, MonitorColors.DIM, words).apply {
                setPadding(0, kit.dp(10), 0, kit.dp(4))
                setOnClickListener { askDesign(r.design / 1000) }
            })
        }
    }

    /** What Android itself knows: the charge cycles, and with the helper its own idea of the battery's health. */
    private fun androidSays(): String? {
        val cycles = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, 0) ?: 0
        val parts = listOfNotNull(
            androidHealth?.let { text(R.string.bat_android_health, formats.percent(it.toFloat(), 0)) },
            cycles.takeIf { it > 0 }?.let { text(R.string.bat_android_cycles, number(it)) },
        )
        return if (parts.isEmpty()) null else text(R.string.bat_android, parts.joinToString(", "))
    }

    /** What the phone's maker wrote down isn't always right. */
    private fun askDesign(mah: Int) {
        val builder = AlertDialog.Builder(activity, dialogTheme).setTitle(R.string.bat_design_title).setMessage(R.string.bat_design_text)
        val field = EditText(builder.context).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            if (mah > 0) setText(mah.toString())
            selectAll()
        }
        popup = builder
            .setView(FrameLayout(builder.context).apply {
                setPadding(kit.dp(24), 0, kit.dp(24), 0)
                addView(field)
            })
            .setNegativeButton(R.string.back, null)
            .setNeutralButton(R.string.bat_design_auto) { _, _ -> setDesign(0) }
            .setPositiveButton(R.string.save) { _, _ -> setDesign(field.text.toString().toIntOrNull()?.takeIf { it in 500..50_000 } ?: settings.design) }
            .show()
    }

    private fun setDesign(mah: Int) {
        settings.design = mah
        load()
    }

    // ---------------------------------------------------------------- the last charge

    private fun lastCharge(r: BatteryReport) {
        val c = r.lastCharge
        val ongoing = r.charging && c != null
        section(
            if (ongoing) R.string.bat_charge_now else R.string.bat_charge_last,
            c?.let { listOf(moment(it.from), formats.duration(it.ms)).joinToString(", ") } ?: "",
        )
        if (c == null) {
            note(text(R.string.bat_charge_none))
            return
        }
        val summary = listOfNotNull(
            formats.percent(c.fromLevel.toFloat(), 0) + " → " + formats.percent(c.toLevel.toFloat(), 0),
            if (r.tells) "+" + mah(c.gained.toDouble()) else null,
            c.peakWatts.takeIf { it > 0 }?.let { text(R.string.bat_up_to, formats.measure(it, MeasureUnit.WATT, 0)) },
            c.maxTenths.takeIf { it > 0 }?.let { text(R.string.bat_up_to, formats.celsius(it / 10f)) },
        ).joinToString(" · ")
        if (c.power.size > 2) {
            val columns = columns(c)
            val top = columns.max().coerceAtLeast(1f)
            val words = note(summary)
            add(ColumnsView(activity, kit.font, MonitorColors.APPS[2]).apply {
                set(columns, top, formats.measure(top, MeasureUnit.WATT, 0), "0", formats.percent(c.fromLevel.toFloat(), 0), formats.percent(c.toLevel.toFloat(), 0))
                contentDescription = summary
                onMoment = { i ->
                    touching = i != null
                    words.text = if (i == null) summary else {
                        formats.duration(c.ms * i / columns.size) + ": " + formats.measure(columns[i], MeasureUnit.WATT, 1)
                    }
                }
            }, 6)
        } else {
            note(summary)
        }
        // What it would have cost to stop earlier, or to go on.
        val other = if (c.toLevel < 95) 100 else 80
        note(
            listOfNotNull(
                text(R.string.bat_wear, cycles(BatteryMath.wear(c.fromLevel, c.toLevel))),
                if (c.fromLevel < other - 5) text(R.string.bat_wear_to, formats.percent(other.toFloat(), 0), cycles(BatteryMath.wear(c.fromLevel, other))) else null,
            ).joinToString(" "),
        )
    }

    /** The charging power as evenly spaced columns. */
    private fun columns(c: Charge): FloatArray {
        val n = 48
        val out = FloatArray(n)
        var k = 0
        for (i in 0 until n) {
            val at = c.ms * i / n
            while (k + 1 < c.power.size && c.power[k + 1].first <= at) k++
            out[i] = c.power[k].second.toFloat()
        }
        return out
    }

    // ---------------------------------------------------------------- what used it

    private fun drain(r: BatteryReport) {
        val d = r.drain
        val time = d?.let { it.on.ms + it.off.ms } ?: 0
        section(if (r.charging) R.string.bat_before else if (r.wholeDrain) R.string.bat_since else R.string.bat_since_record, if (time < 60_000) "" else formats.duration(time))
        if (d == null || time < 60_000) {
            note(text(R.string.bat_drain_none))
            return
        }
        val blue = MonitorColors.APPS[0]
        val fastest = maxOf(d.on.rate, d.off.rate, 1.0)
        fun rate(p: Part) = text(R.string.bat_per_hour, formats.percent(r.percent(p.rate).toFloat(), 1))
        fun used(p: Part) = formats.duration(p.ms) + " · " + formats.percent(r.percent(p.used).toFloat(), 0)
        if (d.on.ms > 0) add(kit.row(text(R.string.bat_screen_on), used(d.on), rate(d.on), (d.on.rate / fastest).toFloat(), blue))
        if (d.off.ms > 0) {
            val asleep = text(R.string.bat_asleep, formats.percent(d.off.asleep * 100f / d.off.ms, 0))
            add(kit.row(text(R.string.bat_screen_off), used(d.off) + " · " + asleep, rate(d.off), (d.off.rate / fastest).toFloat(), blue))
        }

        section(R.string.bat_apps)
        if (!Battery.usageAllowed(activity)) {
            askUsage()
            return
        }
        val apps = d.apps.filter { r.percent(it.used) >= 0.05 }.take(MAX_APPS)
        if (apps.isEmpty()) {
            note(text(R.string.bat_apps_none))
            return
        }
        note(text(R.string.bat_apps_note))
        val most = apps.first().used
        for (a in apps) {
            val perHour = if (a.ms > 0) r.percent(a.used) / (a.ms / 3_600_000.0) else 0.0
            val sub = formats.duration(a.ms) + if (a.ms >= 60_000) " · " + text(R.string.bat_per_hour, formats.percent(perHour.toFloat(), 0)) else ""
            add(kit.row(nameOf(a.app) ?: otherNames[a.app] ?: a.app, sub, formats.percent(r.percent(a.used).toFloat(), 1), (a.used / most).toFloat(), MonitorColors.APPS[1]) { openAppInfo(a.app) })
        }
    }

    private fun askUsage() {
        note(text(R.string.bat_usage_text))
        if (HelperClient.connected) {
            add(kit.button(text(R.string.bat_usage_helper)) {
                Thread {
                    HelperClient.allowUsage()
                    main.post { if (isShowing) load() }
                }.start()
            }, 12)
        }
        add(kit.button(text(R.string.bat_usage_settings)) {
            leave(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS, Uri.fromParts("package", activity.packageName, null)), Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }, 10)
        note(text(R.string.bat_usage_restricted), 14)
        add(chips(kit.chip(text(R.string.app_info)) {
            leave(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", activity.packageName, null)))
        }), 8)
    }

    private fun leave(vararg ways: Intent) {
        for (way in ways) {
            try {
                activity.startActivity(way.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                awaited = true
                return
            } catch (e: RuntimeException) {
                continue // this phone doesn't know that page: the next one
            }
        }
    }

    // ---------------------------------------------------------------- day by day

    private fun history(r: BatteryReport) {
        val days = r.days
        if (days.count { it.used > 0 || it.charged > 0 } < 2) return
        section(R.string.bat_history, text(R.string.bat_history_days, number(BatteryReport.DAYS)))
        val values = FloatArray(days.size) { r.percent(days[it].used).toFloat() }
        val full = days.dropLast(1).filter { it.used > 0 }.ifEmpty { days.filter { it.used > 0 } }
        val summary = text(
            R.string.bat_history_average,
            formats.percent(r.percent(full.sumOf { it.used } / full.size.coerceAtLeast(1)).toFloat(), 0),
            formats.duration(full.sumOf { it.screenMs } / full.size.coerceAtLeast(1)),
        )
        val words = note(summary)
        val top = (kotlin.math.ceil(values.max() / 20) * 20).coerceAtLeast(20f)
        add(ColumnsView(activity, kit.font, MonitorColors.APPS[0]).apply {
            set(values, top, formats.percent(top, 0), formats.percent(0f, 0), date(days.first().start), text(R.string.bat_today))
            contentDescription = summary
            onMoment = { i ->
                touching = i != null
                words.text = if (i == null) summary else days[i].let {
                    text(R.string.bat_history_day, date(it.start), formats.percent(values[i], 0), formats.percent(r.percent(it.charged).toFloat(), 0), formats.duration(it.screenMs))
                }
            }
        }, 6)
    }

    // ---------------------------------------------------------------- the record

    private fun recorder(r: BatteryReport) {
        section(R.string.bat_record, if (r.since > 0) text(R.string.bat_record_since, date(r.since)) else "")
        note(text(if (settings.record) R.string.bat_record_on else R.string.bat_record_off))
        add(
            chips(
                kit.chip(text(if (settings.record) R.string.bat_record_stop else R.string.bat_record_start)) { record(!settings.record) },
                kit.chip(text(R.string.bat_record_delete)) { confirmDelete() },
            ), 12,
        )
    }

    private fun record(on: Boolean) {
        settings.record = on
        if (on) BatteryLog.start(activity) else BatteryLog.stop()
        load()
    }

    private fun confirmDelete() {
        popup = AlertDialog.Builder(activity, dialogTheme)
            .setTitle(R.string.bat_record_delete)
            .setMessage(R.string.bat_record_delete_ask)
            .setNegativeButton(R.string.back, null)
            .setPositiveButton(R.string.bat_record_delete) { _, _ ->
                BatteryLog.clear(activity)
                load()
            }
            .show()
    }

    // ---------------------------------------------------------------- words and numbers

    private fun text(id: Int, vararg args: Any): String = activity.getString(id, *args)

    private fun number(v: Int): String = NumberFormat.getIntegerInstance(locale).format(v)

    private fun mah(microamphours: Double): String = number((microamphours / 1000).roundToInt()) + " mAh"

    private fun cycles(v: Double): String = NumberFormat.getInstance(locale).apply {
        minimumFractionDigits = 2
        maximumFractionDigits = 2
    }.format(v)

    /** With the year only if it isn't this one. */
    private fun date(time: Long): String = DateUtils.formatDateTime(activity, time, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)

    /** "21:40" today, "24 Dec, 21:40" otherwise. */
    private fun moment(time: Long): String = DateUtils.formatDateTime(
        activity, time, DateUtils.FORMAT_SHOW_TIME or if (DateUtils.isToday(time)) 0 else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH,
    )

    /**
     * For what isn't in the launcher's list, like the photo picker or the system's own screens. Android hides
     * some of those from other apps; the helper sees them. Failing that, the last word of
     * "com.google.android.photopicker" says more than its first ones.
     */
    private fun nameElsewhere(packageName: String): String = try {
        val pm = activity.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))).toString()
    } catch (e: PackageManager.NameNotFoundException) {
        HelperClient.label(packageName) ?: packageName.substringAfterLast('.').replaceFirstChar { it.titlecase(locale) }
    }

    private companion object {
        const val REFRESH_MS = 2_000L
        const val RELOAD_EVERY = 30 // once a minute
        const val MAX_APPS = 12
    }
}
