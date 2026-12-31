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
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.text.format.DateUtils
import android.util.Log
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
import io.github.eugeniusz_gienek.fingertip.monitor.ChipsView
import io.github.eugeniusz_gienek.fingertip.monitor.Formats
import io.github.eugeniusz_gienek.fingertip.monitor.HeatLog
import io.github.eugeniusz_gienek.fingertip.monitor.HelperClient
import io.github.eugeniusz_gienek.fingertip.monitor.Kit
import io.github.eugeniusz_gienek.fingertip.monitor.LiveSettings
import io.github.eugeniusz_gienek.fingertip.monitor.MonitorColors
import io.github.eugeniusz_gienek.fingertip.monitor.Wakefulness
import io.github.eugeniusz_gienek.fingertip.monitor.Waker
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
    /** Will there be a word if the phone hardly sleeps? And switching that. */
    private val sleepAlert: () -> Boolean,
    private val switchSleepAlert: (Boolean) -> Unit,
    /** Asks where to put the record as a file, and does it. */
    private val saveRecord: () -> Unit,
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

    /** Who kept the phone awake. Asking takes Android a moment, so it's only done once in a while. */
    private var wakefulness: Wakefulness? = null
    private var askedAt = 0L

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
        d.setContentView(kit.page(build(d)))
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
            wakefulness = null
            askedAt = 0
        }
        screen = d
        visible = true
        ticks = 0
        SleepWatch.done(activity)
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
            heat.amps?.let { (if (heat.charging) "+" else if (heat.source != 0) "" else "−") + number((it * 1000).roundToInt()) + " mA" },
            heat.celsius?.let(formats::celsius),
            BatteryNotification.source(activity, heat),
        ).joinToString(" · ")

        val r = report
        val on = lasts(percent, r?.onRate ?: 0.0)
        val off = lasts(percent, r?.offRate ?: 0.0)
        remaining.text = when {
            heat.charging -> ""
            // Nothing recorded at all: the screen offers to start that anyway.
            on == 0L -> if (r != null && r.since > 0) text(R.string.bat_left_early) else ""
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
            val r = try {
                BatteryReport.make(samples, charges, design, ZoneId.systemDefault()) { from, to -> Battery.usage(activity, from, to) }
            } catch (e: RuntimeException) {
                // Whatever is wrong with the record: this is somebody's home screen, and it has to stay up.
                Log.e("FingertipBattery", "couldn't make sense of the battery record", e)
                main.post { if (isShowing && !touching) broken() }
                return@read
            }
            val health = HelperClient.batteryHealth()
            askWhoIsAwake()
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

    /** On a thread of its own: the rest of the page needn't wait for it. */
    private fun askWhoIsAwake() {
        val now = SystemClock.elapsedRealtime()
        if (!HelperClient.connected || askedAt > 0 && now - askedAt < ASK_EVERY_MS) return
        askedAt = now
        Thread {
            val found = HelperClient.wakefulness()
            main.post {
                if (!isShowing || touching || found == null) return@post
                wakefulness = found
                fill()
            }
        }.start()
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
        ways(r)
        atFull(r)
        drain(r)
        sleep(r)
        history(r)
        recorder(r)
    }

    private fun broken() {
        report = null
        body.removeAllViews()
        section(R.string.bat_record)
        note(text(R.string.bat_record_broken))
        add(chips(kit.chip(text(R.string.bat_record_save)) { saveRecord() }, kit.chip(text(R.string.bat_record_delete)) { confirmDelete() }), 12)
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

    private fun chips(vararg chips: View) = ChipsView(activity, kit.dp(8)).apply { chips.forEach(::addView) }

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
            report?.believed?.takeIf { it > 0 }?.let { text(R.string.bat_android_full, mah(it.toDouble())) },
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
            Source.name(c.source)?.let { text(it) },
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

    /** Which is faster, which is warmer. Only for those who have both. */
    private fun ways(r: BatteryReport) {
        val w = r.ways ?: return
        section(R.string.ways_title, "")
        val fastest = maxOf(w.cable.perHour, w.wireless.perHour, 0.001)
        for ((title, way) in listOf(R.string.ways_cable to w.cable, R.string.ways_wireless to w.wireless)) {
            val sub = listOfNotNull(
                text(R.string.ways_charges, number(way.charges)),
                if (w.comparable) text(R.string.ways_warm, formats.celsius((way.tenths / 10).toFloat())) else null,
            ).joinToString(" · ")
            val speed = if (w.comparable) text(R.string.bat_per_hour, formats.percent(way.perHour.toFloat(), 0)) else "–"
            add(kit.row(text(title), sub, speed, if (w.comparable) (way.perHour / fastest).toFloat() else 0f, MonitorColors.APPS[2]))
        }
        fun percent(level: Int) = formats.percent(level.toFloat(), 0)
        note(if (w.comparable) text(R.string.ways_note, percent(w.from), percent(w.to)) else text(R.string.ways_early, percent(40), percent(60)))
    }

    /** Does it rest, or does it keep working? And why neither is what it likes. */
    private fun atFull(r: BatteryReport) {
        val f = r.atFull
        section(R.string.full_title, if (f.ms >= 60_000) text(R.string.full_week, formats.duration(f.ms / 60_000 * 60_000)) else "")
        if (f.ms < 60_000) {
            note(text(R.string.full_none))
            return
        }
        fun percent(level: Int) = formats.percent(level.toFloat(), 0)
        note(
            when (f.rests) {
                true -> text(R.string.full_rests, formats.duration(f.rest / 60_000 * 60_000), percent(100))
                false -> text(R.string.full_works)
                null -> text(R.string.full_unknown)
            },
        )
        note(text(R.string.full_harm, percent(80), percent(90)), 8)
        add(chips(kit.chip(text(R.string.bat_settings)) { leave(Intent(Intent.ACTION_POWER_USAGE_SUMMARY), Intent(Settings.ACTION_SETTINGS)) }), 10)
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
        val clear = listOfNotNull(d.on.takeIf { r.clear?.on == true }, d.off.takeIf { r.clear?.off == true })
        val fastest = maxOf(clear.maxOfOrNull { it.rate } ?: 0.0, 1.0)
        fun part(title: Int, p: Part, more: String? = null) {
            val known = p in clear
            val sub = listOfNotNull(
                if (p.ms >= 1000) formats.duration(p.ms) else null,
                if (known) formats.percent(r.percent(p.used).toFloat(), 0) else text(R.string.bat_early),
                more,
            )
            val rate = if (known) text(R.string.bat_per_hour, formats.percent(r.percent(p.rate).toFloat(), 1)) else "–"
            add(kit.row(text(title), sub.joinToString(" · "), rate, if (known) (p.rate / fastest).toFloat() else 0f, blue))
        }
        part(R.string.bat_screen_on, d.on)
        part(R.string.bat_screen_off, d.off, if (d.off.ms >= 60_000) text(R.string.bat_asleep, formats.percent(d.off.asleep * 100f / d.off.ms, 0)) else null)
        if (clear.size < 2) note(text(R.string.bat_early_why))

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

    // ---------------------------------------------------------------- deep sleep

    private fun sleep(r: BatteryReport) {
        val off = r.drain?.off ?: Part()
        val share = if (off.ms > 0) off.asleep.toFloat() / off.ms else 0f
        val enough = off.ms >= SleepWatch.ENOUGH_MS
        section(R.string.sleep_title, if (enough) formats.percent(share * 100, 0) else "")
        note(
            when {
                !enough -> text(R.string.sleep_early)
                share >= SleepWatch.GOOD -> text(R.string.sleep_good, formats.percent(share * 100, 0))
                else -> text(R.string.sleep_poor, formats.percent(share * 100, 0))
            },
        )
        val found = wakefulness
        if (!HelperClient.connected) {
            // Only worth a detour if there's something to find out.
            if (enough && share < SleepWatch.GOOD) {
                note(text(R.string.sleep_need), 10)
                add(chips(kit.chip(text(R.string.mon_title), openMonitor)), 8)
            }
        } else if (found != null) {
            wakers(found, enough && share < SleepWatch.GOOD)
        } else if (enough && share < SleepWatch.GOOD) {
            note(text(R.string.sleep_asking), 10)
        }
        val on = sleepAlert()
        add(chips(kit.chip(text(R.string.sleep_alert, text(if (on) R.string.state_on else R.string.state_off))) { switchSleepAlert(!on) }), 14)
    }

    /** [poor]: did it sleep badly? Then there's an answer in any case, even if it's that nobody stands out. */
    private fun wakers(found: Wakefulness, poor: Boolean) {
        // A minute here and there is how phones work.
        val least = maxOf(60_000L, found.screenOff / 10)
        val clear = found.apps.filter { it.longest >= least }.take(MOST_WAKERS)
        val chips = listOf(
            Triple(R.string.wake_bluetooth, found.bluetooth, R.string.wake_bluetooth_do),
            Triple(R.string.wake_wifi, found.wifi, R.string.wake_wifi_do),
        ).filter { it.second >= maxOf(10 * 60_000L, found.screenOff * 2 / 5) }
        val apps = if (clear.isEmpty() && chips.isEmpty() && poor) found.apps.filter { it.longest >= 60_000 }.take(MOST_WAKERS) else clear
        if (apps.isEmpty() && chips.isEmpty()) {
            if (poor) note(text(R.string.sleep_nobody), 10)
            return
        }
        note(text(if (clear.isEmpty() && chips.isEmpty()) R.string.sleep_many else R.string.sleep_who), 12)
        val most = maxOf(apps.maxOfOrNull { it.longest } ?: 0, chips.maxOfOrNull { it.second } ?: 0).toFloat()
        for (w in apps) {
            val cause = Cause.of(w)
            val sub = listOfNotNull(text(cause.short), if (w.now >= least) text(R.string.sleep_still) else null).joinToString(" · ")
            add(kit.row(nameOf(w), sub, formats.duration(w.longest), w.longest / most, MonitorColors.APPS[1]) { about(w, cause) })
        }
        for ((name, ms, advice) in chips) {
            add(kit.row(text(name), "", formats.duration(ms), ms / most, MonitorColors.APPS[1]) {
                val page = if (name == R.string.wake_bluetooth) Settings.ACTION_BLUETOOTH_SETTINGS else Settings.ACTION_WIFI_SETTINGS
                popup?.dismiss()
                popup = AlertDialog.Builder(activity, dialogTheme).setTitle(name).setMessage(text(advice))
                    .setNegativeButton(R.string.back, null)
                    .setPositiveButton(R.string.open_settings) { _, _ -> leave(Intent(page), Intent(Settings.ACTION_SETTINGS)) }
                    .show()
            })
        }
    }

    private fun nameOf(w: Waker): String {
        val name = w.packageName ?: return text(R.string.mon_system)
        return nameOf(name) ?: w.ownLabel.ifBlank { name }
    }

    /** How long, why, and what to do about it. */
    private fun about(w: Waker, cause: Cause) {
        val held = text(if (w.now >= w.total / 2) R.string.sleep_held_now else R.string.sleep_held, formats.duration(w.longest))
        val app = w.packageName
        // The settings of the app itself come first; stopping it from outside is the last resort.
        val parts = listOfNotNull(held, text(cause.advice), if (app != null && cause != Cause.HOME_ASSISTANT) text(R.string.sleep_restrict) else null, "Wake lock: ${w.name}")
        popup?.dismiss()
        popup = AlertDialog.Builder(activity, dialogTheme).setTitle(nameOf(w)).setMessage(parts.joinToString("\n\n"))
            .setNegativeButton(R.string.back, null)
            .apply {
                if (app == null) return@apply
                setNeutralButton(R.string.app_info) { _, _ -> openAppInfo(app) }
                activity.packageManager.getLaunchIntentForPackage(app)?.let { open -> setPositiveButton(R.string.sleep_open) { _, _ -> leave(open) } }
            }
            .show()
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
                kit.chip(text(R.string.bat_record_save)) { saveRecord() },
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
        const val MOST_WAKERS = 5
        const val ASK_EVERY_MS = 5 * 60_000L
    }
}
