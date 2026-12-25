package io.github.eugeniusz_gienek.fingertip.monitor

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.text.LineBreaker
import android.icu.text.MeasureFormat
import android.icu.text.NumberFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.text.TextUtils
import android.text.format.Formatter
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.content.res.ColorStateList
import io.github.eugeniusz_gienek.fingertip.R
import io.github.eugeniusz_gienek.fingertip.Store
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max

/**
 * "What's running": htop for the launcher. Meters and graphs on top, then who uses the CPU, the RAM
 * and which services are up. Without the [Helper] it shows what an app may know by itself (RAM,
 * swap, battery) and how to start the helper.
 */
internal class MonitorScreen(
    private val activity: Activity,
    private val store: Store,
    private val font: Typeface,
    private val dialogTheme: Int,
    /** The app's name as the launcher shows it (your own name for it, if you gave it one). */
    private val nameOf: (packageName: String, uid: Int) -> String?,
    private val openAppInfo: (packageName: String, uid: Int) -> Unit,
) {
    private enum class Tab(val title: Int) {
        RECENT(R.string.mon_tab_recent), NOW(R.string.mon_tab_now), MEMORY(R.string.mon_tab_ram), SERVICES(R.string.mon_tab_services)
    }

    private class Row(
        val title: String,
        val sub: String = "",
        val value: String = "",
        val fraction: Float = -1f,
        val color: Int = 0,
        val header: Boolean = false,
        val onClick: (() -> Unit)? = null,
    )

    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val proc = ProcFs()
    private val colors = ColorSlots()
    private val locale: Locale get() = activity.resources.configuration.locales[0] ?: Locale.getDefault()

    private var screen: Dialog? = null
    private var popup: AlertDialog? = null
    private var guide: Guide? = null

    /** Sent you somewhere (a store, the settings) and expects you back. */
    var awaited = false
        private set
    private var tab = Tab.RECENT
    private var visible = false
    private var touching = false
    private var latest: Snapshot? = null
    private var services: List<ServiceUsage> = emptyList()
    private var slots: Map<Int, Int> = emptyMap()
    private var moment: Int? = null
    private var rows: List<Row> = emptyList()

    private lateinit var cpu: MeterView
    private lateinit var ram: MeterView
    private lateinit var swap: MeterView
    private lateinit var battery: TextView
    private lateinit var graphPart: LinearLayout
    private lateinit var caption: TextView
    private lateinit var graph: StackView
    private lateinit var legend: LegendView
    private lateinit var temperature: LineView
    private lateinit var tabs: LinearLayout
    private lateinit var helperPill: TextView
    private lateinit var needHelper: LinearLayout
    private lateinit var needText: TextView

    val isShowing: Boolean get() = screen?.isShowing == true

    private val tick = object : Runnable {
        override fun run() {
            if (!visible || !isShowing) return
            worker.execute {
                val snapshot = HelperClient.snapshot()
                val running = if (snapshot != null && tab == Tab.SERVICES) HelperClient.services() else null
                val memory = if (snapshot == null) proc.memInfo() else null
                val heat = HeatLog.now(activity)
                main.post {
                    if (!isShowing) return@post
                    if (!touching || latest == null) {
                        latest = snapshot
                        running?.let { services = it }
                        render(memory, heat)
                    }
                    main.removeCallbacks(this)
                    main.postDelayed(this, REFRESH_MS)
                }
            }
        }
    }

    // ---------------------------------------------------------------- showing and hiding

    fun show() {
        if (isShowing) return
        store.monitorUsed = true
        HeatLog.start(activity)
        val d = Dialog(activity, android.R.style.Theme_DeviceDefault_NoActionBar)
        d.setContentView(build(d))
        d.window?.apply {
            setLayout(MATCH, MATCH)
            setBackgroundDrawable(ColorDrawable(MonitorColors.BACKGROUND))
        }
        d.setOnDismissListener {
            popup?.dismiss()
            visible = false
            main.removeCallbacks(tick)
            HelperClient.onChange = null
            screen = null
            latest = null
        }
        HelperClient.onChange = { refresh() }
        screen = d
        visible = true
        d.show()
        refresh()
    }

    fun dismiss() {
        popup?.dismiss()
        screen?.dismiss()
    }

    /** The launcher went to the background or came back: no measuring for nobody. */
    fun setVisible(on: Boolean) {
        visible = on
        if (on) guide?.update()
        if (on) refresh() else main.removeCallbacks(tick)
    }

    /** You're back, whichever way. */
    fun arrived() {
        awaited = false
    }

    fun close() {
        dismiss()
        worker.shutdown()
    }

    private fun refresh() {
        main.removeCallbacks(tick)
        if (isShowing || screen != null) main.post(tick)
    }

    // ---------------------------------------------------------------- building

    private fun build(d: Dialog): View {
        val ctx = d.context
        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(4))
        }
        // The helper sits up here, not in the list: that one grows, shrinks and changes order all the time.
        helperPill = label(13f, MonitorColors.INK).apply {
            text = activity.getString(R.string.mon_helper)
            contentDescription = activity.getString(R.string.mon_helper_running)
            gravity = Gravity.CENTER
            minHeight = dp(40)
            setPadding(dp(14), dp(4), dp(14), dp(4))
            background = pill(MonitorColors.PILL)
            compoundDrawablePadding = dp(8)
            setCompoundDrawablesRelativeWithIntrinsicBounds(GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(MonitorColors.ACCENT)
                setSize(dp(8), dp(8))
            }, null, null, null)
            setOnClickListener { showHelper() }
            visibility = View.GONE
        }
        top.addView(LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(40)
            addView(label(24f, MonitorColors.INK).apply { text = activity.getString(R.string.mon_title) }, LinearLayout.LayoutParams(0, WRAP, 1f))
            addView(helperPill, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(12) })
        }, LinearLayout.LayoutParams(MATCH, WRAP).apply { bottomMargin = dp(8) })
        cpu = MeterView(ctx, font, activity.getString(R.string.mon_cpu))
        ram = MeterView(ctx, font, activity.getString(R.string.mon_ram))
        swap = MeterView(ctx, font, activity.getString(R.string.mon_swap))
        for (m in listOf(cpu, ram, swap)) top.addView(m, LinearLayout.LayoutParams(MATCH, WRAP))
        battery = label(14f, MonitorColors.DIM).apply { setPadding(0, dp(8), 0, 0) }
        top.addView(battery)

        graphPart = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        graphPart.addView(label(16f, MonitorColors.INK).apply {
            text = activity.getString(R.string.mon_graph)
            setPadding(0, dp(18), 0, 0)
        })
        // Two lines reserved, so touching the graph doesn't make the page jump.
        caption = label(13f, MonitorColors.DIM).apply {
            setLines(2)
            ellipsize = TextUtils.TruncateAt.END
            setPadding(0, dp(2), 0, dp(4))
        }
        graphPart.addView(caption)
        graph = StackView(ctx, font, listOf(ago(Recorder.KEEP_MS), activity.getString(R.string.mon_now))).apply {
            onMoment = {
                moment = it
                showCaption()
            }
        }
        graphPart.addView(graph, LinearLayout.LayoutParams(MATCH, WRAP))
        legend = LegendView(ctx, font)
        graphPart.addView(legend, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(8) })
        top.addView(graphPart)

        top.addView(label(16f, MonitorColors.INK).apply {
            text = activity.getString(R.string.mon_battery_temp)
            setPadding(0, dp(18), 0, dp(4))
        })
        temperature = LineView(ctx, font)
        top.addView(temperature, LinearLayout.LayoutParams(MATCH, WRAP))

        tabs = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(16), 0, dp(4))
        }
        for (t in Tab.entries) {
            tabs.addView(label(13f, MonitorColors.INK).apply {
                text = activity.getString(t.title)
                gravity = Gravity.CENTER
                maxLines = 2
                minHeight = dp(40)
                setPadding(dp(4), dp(4), dp(4), dp(4))
                tag = t
                setOnClickListener {
                    tab = t
                    if (t == Tab.SERVICES) services = emptyList()
                    showTabs()
                    fillRows()
                    refresh()
                }
            }, LinearLayout.LayoutParams(0, MATCH, 1f).apply { if (t != Tab.entries.first()) marginStart = dp(6) })
        }
        top.addView(tabs)

        needHelper = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(18), 0, dp(12))
        }
        needHelper.addView(label(18f, MonitorColors.INK).apply { text = activity.getString(R.string.mon_need_title) })
        needText = label(14f, MonitorColors.DIM).apply {
            text = activity.getString(R.string.mon_need_text)
            setPadding(0, dp(6), 0, dp(12))
        }
        needHelper.addView(needText)
        needHelper.addView(button(activity.getString(R.string.mon_via_computer)) { showComputerWay() }, buttonParams())
        needHelper.addView(button(activity.getString(R.string.mon_via_shizuku)) { startThroughShizuku() }, buttonParams())
        top.addView(needHelper)

        val list = ListView(ctx).apply {
            divider = null
            isVerticalScrollBarEnabled = false
            // One that knows when it's pressed: a plain colour would stay on the last tapped row.
            selector = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, ColorDrawable(Color.WHITE))
            addHeaderView(top, null, false)
            adapter = rowAdapter
            setOnItemClickListener { _, _, position, _ -> rows.getOrNull(position - headerViewsCount)?.onClick?.invoke() }
            // Rows must not change places under a finger that is about to tap one.
            setOnTouchListener { _, e ->
                touching = e.actionMasked != MotionEvent.ACTION_UP && e.actionMasked != MotionEvent.ACTION_CANCEL
                false
            }
        }
        showTabs()
        showParts(connected = false)
        needHelper.visibility = View.GONE // until we know
        return FrameLayout(ctx).apply {
            setBackgroundColor(MonitorColors.BACKGROUND)
            addView(list, FrameLayout.LayoutParams(MATCH, MATCH))
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
    }

    private fun showTabs() {
        for (i in 0 until tabs.childCount) {
            val tv = tabs.getChildAt(i) as TextView
            val on = tv.tag == tab
            tv.background = pill(if (on) MonitorColors.PILL_ON else MonitorColors.PILL)
            tv.setTextColor(if (on) MonitorColors.BACKGROUND else MonitorColors.INK)
            tv.isSelected = on
        }
    }

    private fun showParts(connected: Boolean) {
        graphPart.visibility = if (connected) View.VISIBLE else View.GONE
        tabs.visibility = graphPart.visibility
        needHelper.visibility = if (connected) View.GONE else View.VISIBLE
        helperPill.visibility = if (connected) View.VISIBLE else View.GONE
    }

    // ---------------------------------------------------------------- filling in

    private fun render(own: ProcFs.MemInfo?, heat: HeatLog.Now) {
        val s = latest
        showParts(connected = s != null)
        guide?.update()
        val total = s?.memoryTotal ?: own?.total ?: 0
        val available = s?.memoryAvailable ?: own?.available ?: 0
        val swapTotal = s?.swapTotal ?: own?.swapTotal ?: 0
        val swapUsed = swapTotal - (s?.swapFree ?: own?.swapFree ?: 0)
        cpu.set(s?.let { it.cpuNow / 100 }, s?.let { percent(it.cpuNow, 0) } ?: "–")
        ram.set(share(total - available, total), size(total - available) + " / " + size(total))
        swap.set(share(swapUsed, swapTotal), if (swapTotal > 0) size(swapUsed) + " / " + size(swapTotal) else activity.getString(R.string.mon_no_swap))
        val meters = listOf(cpu, ram, swap)
        val nameWidth = meters.maxOf { it.naturalNameWidth() }
        val valueWidth = meters.maxOf { it.naturalValueWidth() }
        for (m in meters) {
            m.nameWidth = nameWidth
            m.valueWidth = valueWidth
        }

        battery.text = listOfNotNull(
            heat.celsius?.let { activity.getString(R.string.mon_battery, measure(it, MeasureUnit.CELSIUS, 1, MeasureFormat.FormatWidth.NARROW)) },
            heat.watts?.let {
                val w = measure(it, MeasureUnit.WATT, 1)
                activity.getString(if (heat.charging) R.string.mon_power_charging else R.string.mon_power_using, w)
            },
            when {
                heat.throttling >= PowerManager.THERMAL_STATUS_SEVERE -> activity.getString(R.string.mon_heat_severe)
                heat.throttling >= PowerManager.THERMAL_STATUS_LIGHT -> activity.getString(R.string.mon_heat_light)
                else -> null
            },
        ).joinToString(" · ")

        val ownLine = HeatLog.line()
        if (s != null && s.temperature.any { !it.isNaN() }) temperature.set(s.sliceEnds, s.temperature)
        else temperature.set(ownLine.first, ownLine.second)

        if (s != null) showGraph(s)
        fillRows()
    }

    private fun showGraph(s: Snapshot) {
        val apps = s.series.filter { it.app != Recorder.SYSTEM }
        slots = colors.update(apps.map { it.app })
        val system = s.series.firstOrNull { it.app == Recorder.SYSTEM }?.cpu ?: FloatArray(s.sliceEnds.size)
        val named = apps.filter { it.app in slots }.sortedBy { slots.getValue(it.app) }
        val others = FloatArray(s.total.size) { i -> max(0f, s.total[i] - system[i] - named.sumOf { it.cpu[i].toDouble() }.toFloat()) }
        val layers = listOf(Layer(MonitorColors.SYSTEM, system), Layer(MonitorColors.OTHERS, others)) +
            named.map { Layer(MonitorColors.APPS[slots.getValue(it.app)], it.cpu) }
        graph.set(s.sliceStarts, s.sliceEnds, layers, s.total)
        val usage = s.apps.associateBy { it.app }
        legend.set(
            named.map { MonitorColors.APPS[slots.getValue(it.app)] to (usage[it.app]?.let(::name) ?: "") } +
                listOf(MonitorColors.SYSTEM to activity.getString(R.string.mon_system), MonitorColors.OTHERS to activity.getString(R.string.mon_others)),
        )
        showCaption()
    }

    private fun showCaption() {
        val s = latest ?: return
        val i = moment
        caption.text = when {
            i != null && i < s.sliceEnds.size -> {
                val usage = s.apps.associateBy { it.app }
                val who = s.series.map { it.app to it.cpu[i] }.filter { it.second >= 0.5f }.sortedByDescending { it.second }.take(3)
                    .joinToString(", ") { (app, v) -> (usage[app]?.let(::name) ?: "?") + " " + percent(v, 0) }
                listOf(ago((s.sliceStarts[i] + s.sliceEnds[i]) / 2), percent(s.total[i], 0), who).filter { it.isNotEmpty() }.joinToString(" · ")
            }
            (s.sliceStarts.firstOrNull() ?: 0) < 60_000 -> activity.getString(R.string.mon_collecting)
            else -> activity.getString(R.string.mon_graph_hint)
        }
    }

    private fun fillRows() {
        val s = latest
        rows = if (s == null) emptyList() else when (tab) {
            Tab.RECENT -> cpuRows(s) { it.cpuRecent }
            Tab.NOW -> cpuRows(s) { it.cpuNow }
            Tab.MEMORY -> memoryRows(s)
            Tab.SERVICES -> serviceRows()
        }
        rowAdapter.notifyDataSetChanged()
    }

    private fun cpuRows(s: Snapshot, value: (AppUsage) -> Float): List<Row> {
        val shown = s.apps.filter { value(it) >= 0.05f }.sortedByDescending(value).take(MAX_ROWS)
        val top = shown.firstOrNull()?.let(value) ?: 1f
        return shown.map { a -> Row(name(a), describe(a), percent(value(a), 1), value(a) / top, colorOf(a.app)) { showApp(a.app) } }
    }

    private fun memoryRows(s: Snapshot): List<Row> {
        val shown = s.apps.filter { it.memory + it.swap > 1024 }.sortedByDescending { it.memory + it.swap }.take(MAX_ROWS)
        val top = shown.firstOrNull()?.let { it.memory + it.swap }?.toFloat() ?: 1f
        return listOf(Row(activity.getString(R.string.mon_ram_note), header = true)) + shown.map { a ->
            val inSwap = if (a.swap > 1024) activity.getString(R.string.mon_in_swap, size(a.swap)) else null
            Row(name(a), listOfNotNull(inSwap, describe(a)).joinToString(" · "), size(a.memory), (a.memory + a.swap) / top, colorOf(a.app)) { showApp(a.app) }
        }
    }

    private fun serviceRows(): List<Row> {
        if (services.isEmpty()) return listOf(Row(activity.getString(R.string.mon_services_none), header = true))
        val out = mutableListOf<Row>()
        for ((title, part) in listOf(
            R.string.mon_services_active to services.filter { it.foreground },
            R.string.mon_services_background to services.filter { !it.foreground },
        )) {
            if (part.isEmpty()) continue
            out += Row(activity.getString(title), header = true)
            val byApp = part.groupBy { it.app to it.packageName }.values.sortedBy { displayName(it.first()).lowercase(locale) }
            for (list in byApp) {
                val first = list.first()
                val sub = list.joinToString("\n") { sv ->
                    listOf(sv.name, types(sv.types), duration(sv.forMs)).filter { it.isNotEmpty() }.joinToString(" · ")
                }
                out += Row(displayName(first), sub) { showApp(first.app) }
            }
        }
        return out
    }

    private fun colorOf(app: Int): Int = when {
        app == Recorder.SYSTEM -> MonitorColors.SYSTEM
        app in slots -> MonitorColors.APPS[slots.getValue(app)]
        else -> MonitorColors.OTHERS
    }

    private fun name(a: AppUsage): String =
        if (a.packageName == null && a.app == Recorder.SYSTEM) activity.getString(R.string.mon_system)
        else withProfile(a.packageName?.let { nameOf(it, a.app) } ?: a.ownLabel, a.app)

    private fun displayName(s: ServiceUsage): String = withProfile(nameOf(s.packageName, s.app) ?: s.ownLabel, s.app)

    /** The same app in a work profile (or another user) is a different one; say which. */
    private fun withProfile(name: String, uid: Int): String {
        val user = uid / Recorder.PER_USER
        return if (user == 0) name else "$name ($user)"
    }

    private fun describe(a: AppUsage): String = activity.getString(
        when {
            a.packageName == activity.packageName -> R.string.mon_state_self
            else -> when (a.state) {
                AppState.CLOSED -> R.string.mon_state_closed
                AppState.ON_SCREEN -> R.string.mon_state_screen
                AppState.ACTIVE_SERVICE -> R.string.mon_state_service
                AppState.BACKGROUND -> R.string.mon_state_background
                AppState.RESTING -> R.string.mon_state_resting
                AppState.ALWAYS_ON -> R.string.mon_state_always
                AppState.SYSTEM -> R.string.mon_state_system
            }
        },
    )

    private fun types(bits: Int): String = TYPES.filter { bits and it.first != 0 }.joinToString(", ") { activity.getString(it.second) }

    // ---------------------------------------------------------------- one app

    private fun showApp(app: Int) {
        val usage = latest?.apps?.firstOrNull { it.app == app } ?: return
        val title = name(usage)
        val builder = AlertDialog.Builder(activity, dialogTheme).setTitle(title)
        val ctx = builder.context
        val body = TextView(ctx).apply {
            setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Small)
            setPadding(dp(24), dp(8), dp(24), dp(8))
            setLineSpacing(0f, 1.15f)
        }
        fun fill(processes: List<ProcessUsage>) {
            val a = latest?.apps?.firstOrNull { it.app == app } ?: usage
            val lines = mutableListOf(
                describe(a),
                activity.getString(R.string.mon_tab_now) + ": " + percent(a.cpuNow, 1),
                activity.getString(R.string.mon_graph) + ": " + percent(a.cpuRecent, 1),
                activity.getString(R.string.mon_ram) + ": " + size(a.memory) + if (a.swap > 0) " + " + activity.getString(R.string.mon_in_swap, size(a.swap)) else "",
            )
            if (processes.isNotEmpty()) {
                lines += ""
                lines += activity.getString(R.string.mon_processes)
                for (p in processes) lines += "• " + shorten(p.name, a.packageName) + "  " + percent(p.cpuRecent, 1) + ", " + size(p.memory)
            }
            body.text = lines.joinToString("\n")
        }
        fill(emptyList())
        builder.setView(ScrollView(ctx).apply { addView(body) })
        builder.setNegativeButton(R.string.back, null)
        if (usage.packageName != null) builder.setNeutralButton(R.string.app_info) { _, _ -> openAppInfo(usage.packageName, app) }
        if (usage.canStop) builder.setPositiveButton(R.string.mon_stop) { _, _ -> confirmStop(app, title) }
        popup?.dismiss()
        val d = builder.show()
        popup = d
        worker.execute {
            val processes = HelperClient.processes(app) ?: emptyList()
            main.post { if (d.isShowing) fill(processes) }
        }
    }

    /** "com.example.app:sync" is just ":sync" on com.example.app's own page. */
    private fun shorten(process: String, packageName: String?): String =
        if (packageName != null && process.startsWith("$packageName:")) process.removePrefix(packageName) else process.substringAfterLast('/')

    private fun confirmStop(app: Int, name: String) {
        popup = AlertDialog.Builder(activity, dialogTheme)
            .setTitle(activity.getString(R.string.mon_stop_ask, name))
            .setMessage(R.string.mon_stop_explain)
            .setNegativeButton(R.string.back) { _, _ -> showApp(app) }
            .setPositiveButton(R.string.mon_stop_button) { _, _ ->
                toast(activity.getString(R.string.mon_stopping, name))
                // On its own: this can take a few seconds, and the screen goes on meanwhile.
                Thread {
                    val result = HelperClient.stop(app)
                    main.post {
                        if (result == Protocol.STOPPED) toast(activity.getString(R.string.mon_stopped, name))
                        else notStopped(app, name, if (result == Protocol.CAME_BACK) R.string.mon_came_back else R.string.mon_refused)
                        refresh()
                    }
                }.start()
            }
            .show()
    }

    private fun notStopped(app: Int, name: String, what: Int) {
        val packageName = latest?.apps?.firstOrNull { it.app == app }?.packageName
        if (!isShowing || packageName == null) return toast(activity.getString(what, name))
        problem(
            activity.getString(what, name) + ".\n\n" + activity.getString(R.string.mon_stop_fix),
            R.string.app_info to { openAppInfo(packageName, app) },
        )
    }

    // ---------------------------------------------------------------- the helper

    /** Straight on if Shizuku is running; otherwise step by step until it is. */
    private fun startThroughShizuku() {
        when (HelperStarter.shizuku(activity)) {
            HelperStarter.ShizukuState.NOT_INSTALLED, HelperStarter.ShizukuState.NOT_RUNNING -> showShizukuGuide()
            else -> {
                needText.text = activity.getString(R.string.mon_starting)
                HelperStarter.startThroughShizuku(activity) { ok ->
                    if (!isShowing) return@startThroughShizuku
                    if (ok) {
                        store.helperViaShizuku = true
                        // It's on its way; if it doesn't arrive, go back to explaining.
                        main.postDelayed({
                            if (isShowing && !HelperClient.connected) {
                                needText.text = activity.getString(R.string.mon_need_text)
                                startFailed()
                            }
                        }, 15_000)
                    } else {
                        needText.text = activity.getString(R.string.mon_need_text)
                        if (HelperStarter.shizuku(activity) == HelperStarter.ShizukuState.READY) startFailed() else {
                            problem(
                                activity.getString(R.string.mon_shizuku_denied),
                                R.string.mon_try_again to ::startThroughShizuku,
                                R.string.mon_open_shizuku to ::openShizuku,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun startFailed() = problem(
        activity.getString(R.string.mon_start_failed),
        R.string.mon_try_again to ::startThroughShizuku,
        R.string.mon_via_computer to ::showComputerWay,
    )

    private fun openShizuku() {
        // An app that is switched off can't be opened, but its settings can, and there it's switched on again.
        leave(
            activity.packageManager.getLaunchIntentForPackage(HelperStarter.SHIZUKU_PACKAGE)
                ?: Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", HelperStarter.SHIZUKU_PACKAGE, null)),
        )
    }

    private fun showShizukuGuide() {
        val developer = { Guide.developerOptionsOn(activity) }
        showGuide(
            AlertDialog.Builder(activity, dialogTheme).setTitle(R.string.mon_via_shizuku).setNegativeButton(R.string.back, null),
            state = { HelperStarter.shizuku(activity) to developer() },
        ) {
            val shizuku = HelperStarter.shizuku(activity)
            val installed = shizuku != HelperStarter.ShizukuState.NOT_INSTALLED
            val running = installed && shizuku != HelperStarter.ShizukuState.NOT_RUNNING
            paragraph(activity.getString(R.string.mon_sz_intro))
            step(1, R.string.mon_sz_install, done = installed, current = !installed) {
                buttons(*Guide.shizukuSources(activity).map { (name, intent) -> name to { go(intent) } }.toTypedArray())
            }
            step(2, R.string.mon_sz_start, done = running, current = installed && !running) {
                if (developer()) {
                    paragraph(activity.getString(R.string.mon_sz_start_how))
                    buttons(activity.getString(R.string.mon_open_shizuku) to ::openShizuku)
                } else {
                    developerOptions()
                }
            }
            step(3, R.string.mon_sz_allow, done = false, current = running) {
                paragraph(activity.getString(R.string.mon_sz_allow_how))
                buttons(activity.getString(R.string.mon_sz_allow_button) to {
                    popup?.dismiss()
                    startThroughShizuku()
                })
            }
        }
    }

    /** Hidden until you tap a number seven times, which is hard to guess. */
    private fun Guide.developerOptions() {
        paragraph(activity.getString(R.string.mon_dev_off))
        buttons(activity.getString(R.string.mon_about_phone) to { go(Intent(Settings.ACTION_DEVICE_INFO_SETTINGS)) })
    }

    private fun showComputerWay() {
        val builder = AlertDialog.Builder(activity, dialogTheme)
            .setTitle(R.string.mon_via_computer)
            .setNegativeButton(R.string.back, null)
            .setNeutralButton(R.string.mon_share) { _, _ ->
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, HelperStarter.command)
                activity.startActivity(Intent.createChooser(send, null))
            }
            .setPositiveButton(R.string.di_copy, null)
        val d = showGuide(builder, state = { Guide.developerOptionsOn(activity) to Guide.usbDebuggingOn(activity) }) {
            when {
                !Guide.developerOptionsOn(activity) -> developerOptions()
                !Guide.usbDebuggingOn(activity) -> {
                    paragraph(activity.getString(R.string.mon_usb_off))
                    buttons(activity.getString(R.string.mon_dev_open) to { go(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)) })
                }
            }
            paragraph(activity.getString(R.string.mon_computer_text))
            code(HelperStarter.command)
            paragraph(activity.getString(R.string.mon_computer_after))
            paragraph(activity.getString(R.string.mon_computer_tip))
            paragraph(activity.getString(R.string.mon_get_adb, "developer.android.com/tools/releases/platform-tools"))
        }
        // Copying shouldn't close the page.
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            activity.getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText(activity.getString(R.string.mon_title), HelperStarter.command))
        }
    }

    private fun showGuide(builder: AlertDialog.Builder, state: () -> Any, fill: Guide.() -> Unit): AlertDialog {
        popup?.dismiss()
        val g = Guide(activity, builder, ::leave, state, fill)
        guide = g
        popup = g.dialog
        return g.dialog
    }

    /** Off to the store, the settings or Shizuku. The screen stays as it is, even if you come back with the Home button. */
    private fun leave(intent: Intent) {
        try {
            activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            awaited = true
        } catch (e: RuntimeException) {
            toast(activity.getString(R.string.nothing_can_open))
        }
    }

    private fun showHelper() {
        popup?.dismiss()
        popup = AlertDialog.Builder(activity, dialogTheme)
            .setTitle(R.string.mon_helper_running)
            .setMessage(R.string.mon_helper_explain)
            .setNegativeButton(R.string.back, null)
            .setPositiveButton(R.string.mon_helper_stop) { _, _ ->
                store.helperViaShizuku = false
                worker.execute { HelperClient.quit() }
            }
            .show()
    }

    /** Something didn't work: says so, and offers what to do about it. */
    private fun problem(text: String, first: Pair<Int, () -> Unit>, second: Pair<Int, () -> Unit>? = null) {
        popup?.dismiss()
        val builder = AlertDialog.Builder(activity, dialogTheme).setMessage(text).setNegativeButton(R.string.back, null)
            .setPositiveButton(first.first) { _, _ -> first.second() }
        second?.let { (label, action) -> builder.setNeutralButton(label) { _, _ -> action() } }
        popup = builder.show()
    }

    // ---------------------------------------------------------------- bits and pieces

    private val rowAdapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int): Any = rows[position].title
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (rows[position].header) 1 else 0
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = rows[position].onClick != null

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = rows[position]
            if (row.header) {
                return (convertView as? TextView ?: label(13f, MonitorColors.DIM).apply { setPadding(dp(20), dp(12), dp(20), dp(4)) })
                    .apply { text = row.title }
            }
            val view = convertView as? RowView ?: RowView()
            view.title.text = row.title
            view.sub.text = row.sub
            view.sub.visibility = if (row.sub.isEmpty()) View.GONE else View.VISIBLE
            view.value.text = row.value
            view.right.visibility = if (row.fraction < 0) View.GONE else View.VISIBLE
            if (row.fraction >= 0) view.bar.set(row.fraction, row.color)
            return view
        }
    }

    private inner class RowView : LinearLayout(activity) {
        val title = label(17f, MonitorColors.INK).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        val sub = label(12.5f, MonitorColors.DIM).apply { breakStrategy = LineBreaker.BREAK_STRATEGY_SIMPLE } // fill each line
        val value = label(17f, MonitorColors.INK).apply { gravity = Gravity.END }
        val bar = BarView(activity)
        val right = LinearLayout(activity).apply {
            orientation = VERTICAL
            addView(value, LayoutParams(MATCH, WRAP))
            addView(bar, LayoutParams(MATCH, dp(6)).apply { topMargin = dp(6) })
        }

        init {
            orientation = HORIZONTAL
            setPadding(dp(20), dp(9), dp(20), dp(9))
            val left = LinearLayout(activity).apply {
                orientation = VERTICAL
                addView(title)
                addView(sub)
            }
            addView(left, LayoutParams(0, WRAP, 1f).apply { marginEnd = dp(16) })
            addView(right, LayoutParams(dp(128), WRAP))
        }
    }

    private fun label(sizeSp: Float, color: Int) = TextView(activity).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        setTextColor(color)
        typeface = font
        includeFontPadding = false
        setLineSpacing(0f, 1.12f)
    }

    private fun button(text: String, onClick: () -> Unit) = label(15f, MonitorColors.BACKGROUND).apply {
        this.text = text
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(16), dp(10), dp(16), dp(10))
        background = pill(MonitorColors.PILL_ON)
        setOnClickListener { onClick() }
    }

    private fun buttonParams() = LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(10) }

    private fun pill(color: Int) = RippleDrawable(
        ColorStateList.valueOf(0x44808080),
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(24).toFloat()
        },
        null,
    )

    private fun dp(v: Int): Int = (v * activity.resources.displayMetrics.density + 0.5f).toInt()

    private fun toast(s: String) = Toast.makeText(activity, s, Toast.LENGTH_SHORT).show()

    private fun share(part: Long, whole: Long): Float = if (whole > 0) part.toFloat() / whole else 0f

    private fun size(kilobytes: Long): String = Formatter.formatShortFileSize(activity, kilobytes * 1024)

    private fun percent(v: Float, decimals: Int): String = NumberFormat.getPercentInstance(locale).apply {
        minimumFractionDigits = decimals
        maximumFractionDigits = decimals
    }.format(v / 100.0)

    private fun measure(v: Number, unit: MeasureUnit, decimals: Int, width: MeasureFormat.FormatWidth = MeasureFormat.FormatWidth.SHORT): String {
        val number = NumberFormat.getInstance(locale).apply {
            minimumFractionDigits = decimals
            maximumFractionDigits = decimals
        }
        return MeasureFormat.getInstance(locale, width, number).format(Measure(v, unit))
    }

    private fun duration(ms: Long): String {
        val seconds = ms / 1000
        val parts = when {
            seconds < 60 -> listOf(Measure(seconds, MeasureUnit.SECOND))
            seconds < 600 && seconds % 60 != 0L -> listOf(Measure(seconds / 60, MeasureUnit.MINUTE), Measure(seconds % 60, MeasureUnit.SECOND))
            seconds < 3600 -> listOf(Measure(seconds / 60, MeasureUnit.MINUTE))
            seconds < 86_400 -> listOf(Measure(seconds / 3600, MeasureUnit.HOUR), Measure(seconds % 3600 / 60, MeasureUnit.MINUTE))
            else -> listOf(Measure(seconds / 86_400, MeasureUnit.DAY), Measure(seconds % 86_400 / 3600, MeasureUnit.HOUR))
        }
        return MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT).formatMeasures(*parts.toTypedArray())
    }

    private fun ago(ms: Long): String = activity.getString(R.string.mon_ago, duration(ms))

    private companion object {
        const val REFRESH_MS = 2_000L
        const val MAX_ROWS = 60
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

        /** The kinds of foreground service that tell you something. */
        val TYPES = listOf(
            ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION to R.string.mon_type_location,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK to R.string.mon_type_media,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_PHONE_CALL to R.string.mon_type_call,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE to R.string.mon_type_microphone,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA to R.string.mon_type_camera,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION to R.string.mon_type_screen,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC to R.string.mon_type_sync,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE to R.string.mon_type_device,
        )
    }
}
