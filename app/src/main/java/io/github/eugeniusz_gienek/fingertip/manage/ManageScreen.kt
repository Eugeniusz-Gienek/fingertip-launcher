package io.github.eugeniusz_gienek.fingertip.manage

import android.app.Activity
import android.app.AlertDialog
import android.app.Dialog
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.content.res.ColorStateList
import android.icu.text.NumberFormat
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateUtils
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import android.widget.BaseAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import io.github.eugeniusz_gienek.fingertip.R
import io.github.eugeniusz_gienek.fingertip.Search
import io.github.eugeniusz_gienek.fingertip.Store
import io.github.eugeniusz_gienek.fingertip.monitor.HelperClient
import io.github.eugeniusz_gienek.fingertip.monitor.HelperSetup
import io.github.eugeniusz_gienek.fingertip.monitor.InstalledApp
import io.github.eugeniusz_gienek.fingertip.monitor.Kit
import io.github.eugeniusz_gienek.fingertip.monitor.MonitorColors
import java.text.Collator
import java.util.Locale
import java.util.concurrent.Executors

/**
 * "Manage apps": everything that's on the phone, what's probably just ballast, and what's disabled. Select as
 * many as you like and disable or enable them in one go, the way "pm disable-user" does over adb: nothing is
 * deleted. That takes the helper; without it the page says how to get there.
 */
internal class ManageScreen(
    private val activity: Activity,
    private val store: Store,
    font: Typeface,
    private val dialogTheme: Int,
    /** An app's name as the launcher shows it. */
    private val nameOf: (packageName: String) -> String?,
    private val openAppInfo: (packageName: String, uid: Int) -> Unit,
) {
    internal enum class Tab(val title: Int) { BALLAST(R.string.manage_tab_ballast), ALL(R.string.manage_tab_all), OFF(R.string.manage_tab_off) }

    /** What the list is made of: apps, and a line in between. */
    private sealed interface Row
    private class Header(val text: String) : Row
    private class AppRow(val item: Item) : Row

    private val kit = Kit(activity, font)
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val setup = HelperSetup(activity, store, kit, dialogTheme, R.string.manage_need_title, R.string.manage_need) { isShowing }
    private val locale: Locale get() = activity.resources.configuration.locales[0] ?: Locale.getDefault()
    private val names = HashMap<String, String>()
    private val pictures = LruCache<String, Drawable>(120)
    private val icons = Executors.newSingleThreadExecutor()

    private var screen: Dialog? = null
    private var popup: AlertDialog? = null
    private var items: List<Item> = emptyList()
    private var rows: List<Row> = emptyList()
    private var tab = Tab.BALLAST
    private var query = ""
    private val selected = LinkedHashSet<String>()

    /** Counts up with every loading, so an older one that's still on its way is ignored. */
    private var loading = 0
    private var busy = false

    /** What was done last, to take it back: the packages, and whether they were switched on. */
    private var last: Pair<List<String>, Boolean>? = null

    private lateinit var tabs: LinearLayout
    private lateinit var search: EditText
    private lateinit var note: TextView
    private lateinit var tools: LinearLayout
    private lateinit var tickAll: TextView
    private lateinit var bar: LinearLayout
    private lateinit var barText: TextView
    private lateinit var barButtons: LinearLayout

    val awaited: Boolean get() = setup.awaited || away
    private var away = false

    val isShowing: Boolean get() = screen?.isShowing == true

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
            setup.dismiss()
            HelperClient.onChange = null
            screen = null
            loading++
            items = emptyList()
            rows = emptyList()
            selected.clear()
            pictures.evictAll()
            last = null
            query = ""
            tab = Tab.BALLAST
        }
        HelperClient.onChange = {
            if (HelperClient.connected) setup.dismiss()
            load()
        }
        screen = d
        d.show()
        load()
    }

    fun dismiss() {
        popup?.dismiss()
        screen?.dismiss()
    }

    fun close() {
        dismiss()
        worker.shutdown()
        icons.shutdown()
    }

    /** Back from wherever: maybe something was switched on or off there. */
    fun setVisible(on: Boolean) {
        if (!on || !isShowing) return
        setup.update()
        if (!busy) load()
    }

    /** You're back, whichever way. */
    fun arrived() {
        away = false
        setup.arrived()
    }

    // ---------------------------------------------------------------- the frame

    private fun build(d: Dialog): View {
        val ctx = d.context
        // Stays where it is while the list scrolls.
        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(20), kit.dp(12), kit.dp(20), kit.dp(8))
        }
        top.addView(LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = kit.dp(40)
            addView(kit.label(24f, MonitorColors.INK, text(R.string.manage_title)))
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = kit.dp(8) })

        tools = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        tabs = LinearLayout(ctx)
        for (t in Tab.entries) {
            tabs.addView(kit.label(13f, MonitorColors.INK).apply {
                gravity = Gravity.CENTER
                maxLines = 3
                minHeight = kit.dp(52)
                setPadding(kit.dp(6), kit.dp(4), kit.dp(6), kit.dp(4))
                tag = t
                setOnClickListener {
                    if (tab == t) return@setOnClickListener
                    tab = t
                    selected.clear()
                    last = null
                    fill()
                }
            }, LinearLayout.LayoutParams(0, MATCH_PARENT, if (t == Tab.BALLAST) 1.25f else 1f).apply { if (t != Tab.entries.first()) marginStart = kit.dp(6) })
        }
        tools.addView(tabs)
        search = EditText(ctx).apply {
            typeface = kit.font
            textSize = 16f
            hint = text(R.string.search_hint)
            setTextColor(MonitorColors.INK)
            setHintTextColor(MonitorColors.DIM)
            background = kit.pill(MonitorColors.PILL)
            minHeight = kit.dp(44)
            setPadding(kit.dp(18), kit.dp(8), kit.dp(18), kit.dp(8))
            isSingleLine = true
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) = Unit
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) = Unit
                override fun afterTextChanged(s: Editable?) {
                    query = s?.toString().orEmpty()
                    fill()
                }
            })
        }
        tools.addView(search, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = kit.dp(8) })
        top.addView(tools)

        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(kit.dp(20), 0, kit.dp(20), kit.dp(4))
        }
        (setup.view.parent as? ViewGroup)?.removeView(setup.view)
        head.addView(setup.view)
        note = kit.label(13f, MonitorColors.DIM).apply { setPadding(0, kit.dp(6), 0, kit.dp(4)) }
        head.addView(note)
        tickAll = kit.chip(text(R.string.manage_select_all)) {
            val shown = shownItems().filter { it.changeable }.map { it.packageName }
            if (selected.containsAll(shown)) selected.removeAll(shown.toSet()) else selected += shown
            last = null
            showSelection()
        }
        head.addView(tickAll, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply {
            topMargin = kit.dp(8)
            bottomMargin = kit.dp(4)
        })

        val list = ListView(ctx).apply {
            divider = null
            isVerticalScrollBarEnabled = false
            selector = RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), null, ColorDrawable(Color.WHITE))
            addHeaderView(head, null, false)
            adapter = rowAdapter
            setOnItemClickListener { _, _, position, _ -> (rows.getOrNull(position - headerViewsCount) as? AppRow)?.let { tapped(it.item) } }
            setOnItemLongClickListener { _, _, position, _ ->
                (rows.getOrNull(position - headerViewsCount) as? AppRow)?.let { details(it.item) } != null
            }
        }
        barText = kit.label(14f, MonitorColors.INK)
        barButtons = LinearLayout(ctx).apply { gravity = Gravity.CENTER_VERTICAL }
        bar = LinearLayout(ctx).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(20), kit.dp(10), kit.dp(20), kit.dp(10))
            setBackgroundColor(MonitorColors.PILL)
            addView(barText, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = kit.dp(12) })
            addView(barButtons)
            visibility = View.GONE
        }
        fill()
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(MonitorColors.BACKGROUND)
            addView(top, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            addView(bar, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
    }

    // ---------------------------------------------------------------- loading

    private fun load() {
        if (!isShowing) return
        val round = ++loading
        if (!HelperClient.connected) {
            items = emptyList()
            selected.clear()
            last = null
            fill()
            return
        }
        if (items.isEmpty()) fill()
        val favourites = (store.favourites + store.dock).mapNotNull(Store::packageOf)
        worker.execute {
            val apps = HelperClient.apps()
            if (apps == null) {
                // It has just gone: onChange tells, and the page explains.
                main.post { if (round == loading) fill() }
                return@execute
            }
            val missing = synchronized(names) { apps.map { it.packageName }.filter { it !in names } }
            for ((i, part) in missing.chunked(CHUNK).withIndex()) {
                if (round != loading) return@execute
                main.post { if (round == loading && items.isEmpty()) progress(R.string.manage_reading, i * CHUNK, missing.size) }
                val found = HelperClient.labels(part) ?: break
                synchronized(names) { part.zip(found) { name, label -> names[name] = label } }
            }
            val known = activity.assets.open("apps.tsv").bufferedReader().useLines { lines -> Known.read(lines, apps.mapTo(HashSet()) { it.packageName }) }
            val jobs = Jobs.of(activity, favourites)
            val now = System.currentTimeMillis()
            main.post {
                if (round != loading || !isShowing) return@post
                val order = Collator.getInstance(locale)
                // Should Android not say what was opened when, then anything with an icon may well be in use.
                val use = if (apps.any { it.opened > 0 }) jobs
                else InUse(jobs.locked, jobs.liked + apps.map { it.packageName }.filter { nameOf(it) != null })
                items = apps.map { app ->
                    val name = nameOf(app.packageName) ?: synchronized(names) { names[app.packageName] }?.takeIf { it.isNotBlank() } ?: app.packageName
                    Rules.judge(app, name, known[app.packageName], use, now)
                }.sortedWith { a, b -> order.compare(a.name, b.name) }
                selected.retainAll(items.mapTo(HashSet()) { it.packageName })
                fill()
            }
        }
    }

    private fun progress(words: Int, done: Int, all: Int) {
        note.text = text(words, number(done), number(all))
    }

    // ---------------------------------------------------------------- filling in

    private fun itemsOf(t: Tab): List<Item> = when (t) {
        Tab.BALLAST -> items.filter { it.suggested }
        Tab.ALL -> items
        Tab.OFF -> items.filter { !it.on }
    }

    private fun shownItems(): List<Item> = rows.mapNotNull { (it as? AppRow)?.item }

    private fun fill() {
        if (!::note.isInitialized) return
        val connected = HelperClient.connected
        setup.view.visibility = if (connected) View.GONE else View.VISIBLE
        tools.visibility = if (connected) View.VISIBLE else View.GONE
        note.visibility = tools.visibility
        for (i in 0 until tabs.childCount) {
            val tv = tabs.getChildAt(i) as TextView
            val t = tv.tag as Tab
            val on = t == tab
            tv.text = text(t.title) + if (items.isEmpty()) "" else "\n" + number(itemsOf(t).size)
            tv.background = kit.pill(if (on) MonitorColors.PILL_ON else MonitorColors.PILL)
            tv.setTextColor(if (on) MonitorColors.BACKGROUND else MonitorColors.INK)
            tv.isSelected = on
        }
        val wanted = Search.normalize(query.trim())
        val found = itemsOf(tab).filter { it.matches(wanted) }
        // Those without a program only bring looks and settings for others. There are a lot of them, so they come last.
        val (apps, parts) = found.partition { it.app.code }
        rows = apps.map(::AppRow) + if (parts.isEmpty()) emptyList() else listOf(Header(text(R.string.manage_parts))) + parts.map(::AppRow)
        note.text = when {
            items.isEmpty() -> text(R.string.manage_loading)
            found.isEmpty() && wanted.isNotEmpty() -> {
                val elsewhere = if (tab == Tab.ALL) 0 else items.count { it.matches(wanted) }
                text(R.string.no_matches) + if (elsewhere > 0) ". " + text(R.string.manage_in_all, number(elsewhere)) else ""
            }
            tab == Tab.BALLAST -> text(if (found.isEmpty()) R.string.manage_ballast_none else R.string.manage_ballast_note)
            tab == Tab.OFF -> text(if (found.isEmpty()) R.string.manage_off_none else R.string.manage_off_note)
            else -> text(R.string.manage_all_note)
        }
        tickAll.visibility = if (tab != Tab.ALL && found.count { it.changeable } > 1) View.VISIBLE else View.GONE
        showSelection()
    }

    private fun Item.matches(wanted: String) = wanted.isEmpty() || wanted in Search.normalize(name) || wanted in packageName.lowercase(Locale.ROOT)

    private fun tapped(item: Item) {
        if (busy) return
        // Locked ones say why, and what to do about it.
        if (!item.changeable) return details(item)
        if (!selected.remove(item.packageName)) selected += item.packageName
        last = null
        showSelection()
    }

    private fun showSelection() {
        rowAdapter.notifyDataSetChanged()
        if (busy) return
        val shown = shownItems().filter { it.changeable }
        tickAll.text = text(if (shown.isNotEmpty() && shown.all { it.packageName in selected }) R.string.manage_select_none else R.string.manage_select_all)
        val chosen = items.filter { it.packageName in selected }
        val (on, off) = chosen.partition { it.on }
        barButtons.removeAllViews()
        when {
            chosen.isNotEmpty() -> {
                barText.text = text(R.string.manage_selected, number(chosen.size))
                if (off.isNotEmpty()) barButton(text(R.string.manage_enable) + if (on.isEmpty()) "" else "  " + number(off.size)) { change(off.map { it.packageName }, on = true) }
                if (on.isNotEmpty()) barButton(text(R.string.manage_disable) + if (off.isEmpty()) "" else "  " + number(on.size)) { ask(on) }
            }
            last != null -> {
                val (packages, switchedOn) = last!!
                barText.text = text(if (switchedOn) R.string.manage_enabled else R.string.manage_disabled, number(packages.size))
                barButton(text(R.string.manage_undo)) { change(packages, on = !switchedOn) }
            }
        }
        bar.visibility = if (barButtons.childCount > 0) View.VISIBLE else View.GONE
    }

    private fun barButton(label: String, onClick: () -> Unit) = barButtons.addView(
        kit.button(label, onClick).apply {
            minHeight = kit.dp(44)
            setPadding(kit.dp(18), kit.dp(6), kit.dp(18), kit.dp(6))
        },
        LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { if (barButtons.childCount > 0) marginStart = kit.dp(8) },
    )

    // ---------------------------------------------------------------- one app

    private fun state(item: Item): String? = when {
        !item.app.installed -> text(R.string.manage_state_removed)
        !item.app.enabled -> text(R.string.manage_state_off)
        else -> null
    }

    private fun opened(item: Item): String? = item.app.opened.takeIf { it > 0 }?.let {
        text(R.string.manage_opened, DateUtils.getRelativeTimeSpanString(it, System.currentTimeMillis(), DateUtils.DAY_IN_MILLIS))
    }

    private fun details(item: Item) {
        val lines = listOfNotNull(
            item.packageName,
            listOfNotNull(state(item), item.advice.takeIf { item.lock != Lock.ANDROID }?.let { text(it.words) }).joinToString(" · "),
            opened(item),
            item.about.takeIf { it.isNotEmpty() }?.let { "“$it”\n— Universal Android Debloater" },
            item.lock?.takeIf { !item.changeable }?.let { text(it.words) },
        )
        val builder = AlertDialog.Builder(activity, dialogTheme).setTitle(item.name).setMessage(lines.joinToString("\n\n"))
            .setNegativeButton(R.string.back, null)
        if (item.app.installed) builder.setNeutralButton(R.string.app_info) { _, _ -> info(item.app) }
        val settings = item.lock?.let(Jobs::settingsFor)
        when {
            !item.on && item.changeable -> builder.setPositiveButton(R.string.manage_enable) { _, _ -> change(listOf(item.packageName), on = true) }
            item.lock == null -> builder.setPositiveButton(R.string.manage_disable) { _, _ -> ask(listOf(item)) }
            item.on && settings != null -> builder.setPositiveButton(R.string.open_settings) { _, _ -> leave(settings) }
        }
        popup?.dismiss()
        popup = builder.show()
    }

    private fun info(app: InstalledApp) {
        away = true
        openAppInfo(app.packageName, app.uid)
    }

    private fun leave(intent: Intent) {
        try {
            activity.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            away = true
        } catch (e: RuntimeException) {
            Toast.makeText(activity, R.string.nothing_can_open, Toast.LENGTH_SHORT).show()
        }
    }

    // ---------------------------------------------------------------- switching on and off

    private fun ask(chosen: List<Item>) {
        if (busy) return
        val careful = chosen.filter { it.advice == Advice.FEATURES || it.advice == Advice.EXPERT || it.advice == Advice.UNKNOWN }
        val fine = chosen - careful.toSet()
        val parts = mutableListOf<String>()
        if (chosen.size > 1 && fine.isNotEmpty()) parts += bullets(fine.map { it.name })
        for ((advice, list) in careful.groupBy { it.advice }.toSortedMap()) {
            parts += text(advice.words) + ":\n" + bullets(list.map { it.name })
        }
        parts += text(R.string.manage_ask_text)
        popup?.dismiss()
        popup = AlertDialog.Builder(activity, dialogTheme)
            .setTitle(if (chosen.size == 1) text(R.string.manage_ask_one, chosen[0].name) else text(R.string.manage_ask_many))
            .setMessage(parts.joinToString("\n\n"))
            .setNegativeButton(R.string.back, null)
            .setPositiveButton(R.string.manage_disable) { _, _ -> change(chosen.map { it.packageName }, on = false) }
            .show()
    }

    private fun bullets(names: List<String>): String =
        names.take(MOST_NAMES).joinToString("\n") { "• $it" } + if (names.size > MOST_NAMES) "\n• … +" + number(names.size - MOST_NAMES) else ""

    /** One by one, so there's something to see, and one that can't be changed doesn't keep the others. */
    private fun change(packages: List<String>, on: Boolean) {
        if (busy) return
        busy = true
        selected.clear()
        barButtons.removeAllViews()
        bar.visibility = View.VISIBLE
        val words = if (on) R.string.manage_enabling else R.string.manage_disabling
        barText.text = text(words, number(0), number(packages.size))
        rowAdapter.notifyDataSetChanged()
        worker.execute {
            val done = mutableListOf<String>()
            val refused = mutableListOf<Pair<String, String>>()
            for ((i, name) in packages.withIndex()) {
                when (val said = HelperClient.setEnabled(name, on) ?: break) {
                    "" -> done += name
                    else -> refused += name to said
                }
                main.post { if (isShowing) barText.text = text(words, number(i + 1), number(packages.size)) }
            }
            main.post {
                busy = false
                last = if (done.isEmpty()) null else done to on
                if (!isShowing) return@post
                if (refused.isNotEmpty()) refused(refused)
                showSelection()
                load()
            }
        }
    }

    private fun refused(list: List<Pair<String, String>>) {
        val found = list.map { (name, said) -> items.firstOrNull { it.packageName == name } to said }
        val first = found.firstNotNullOfOrNull { it.first?.app }
        popup?.dismiss()
        popup = AlertDialog.Builder(activity, dialogTheme)
            .setTitle(R.string.manage_refused)
            .setMessage(found.zip(list) { (item, said), (name, _) -> "• ${item?.name ?: name}: $said" }.joinToString("\n") + "\n\n" + text(R.string.manage_refused_fix))
            .setNegativeButton(R.string.back, null)
            .apply { if (first != null) setPositiveButton(R.string.app_info) { _, _ -> info(first) } }
            .show()
    }

    // ---------------------------------------------------------------- the list

    private val rowAdapter = object : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int): Any = rows[position].let { if (it is AppRow) it.item.name else (it as Header).text }
        override fun getItemId(position: Int) = position.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(position: Int) = if (rows[position] is Header) 1 else 0
        override fun areAllItemsEnabled() = false
        override fun isEnabled(position: Int) = rows[position] is AppRow

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View = when (val row = rows[position]) {
            is Header -> (convertView as? TextView ?: kit.label(13f, MonitorColors.DIM).apply { setPadding(kit.dp(20), kit.dp(18), kit.dp(20), kit.dp(6)) })
                .apply { text = row.text }
            is AppRow -> (convertView as? ItemView ?: ItemView()).apply { set(row.item) }
        }
    }

    private inner class ItemView : LinearLayout(activity) {
        private val tick = CheckBox(activity).apply {
            // The whole row is the button.
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            buttonTintList = ColorStateList(arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(MonitorColors.ACCENT, MonitorColors.DIM))
        }
        private val lock = ImageView(activity).apply {
            setImageResource(R.drawable.ms_lock)
            setColorFilter(MonitorColors.DIM)
            scaleType = ImageView.ScaleType.CENTER
            contentDescription = null
        }
        private val picture = ImageView(activity)
        private val title = kit.label(16f, MonitorColors.INK).apply {
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        private val sub = kit.label(12.5f, MonitorColors.DIM).apply { compoundDrawablePadding = kit.dp(6) }
        private val about = kit.label(12.5f, MonitorColors.DIM).apply {
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        private val dot = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setSize(kit.dp(8), kit.dp(8))
        }
        private val more = ImageView(activity).apply {
            setImageResource(R.drawable.ms_info)
            setColorFilter(MonitorColors.DIM)
            scaleType = ImageView.ScaleType.CENTER
            isFocusable = false
        }
        private var shown: String? = null

        init {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(kit.dp(12), kit.dp(7), kit.dp(8), kit.dp(7))
            addView(FrameLayout(activity).apply {
                addView(tick, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.CENTER))
                addView(lock, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }, LayoutParams(kit.dp(40), kit.dp(40)))
            addView(picture, LayoutParams(kit.dp(36), kit.dp(36)).apply {
                marginStart = kit.dp(4)
                marginEnd = kit.dp(14)
            })
            addView(LinearLayout(activity).apply {
                orientation = VERTICAL
                addView(title)
                addView(sub, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = kit.dp(2) })
                addView(about, LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = kit.dp(2) })
            }, LayoutParams(0, WRAP_CONTENT, 1f))
            addView(more, LayoutParams(kit.dp(44), kit.dp(44)))
        }

        fun set(item: Item) {
            val locked = !item.changeable
            tick.visibility = if (locked) View.INVISIBLE else View.VISIBLE
            tick.isChecked = item.packageName in selected
            tick.isEnabled = !busy
            lock.visibility = if (locked) View.VISIBLE else View.GONE
            title.text = item.name
            // The end of a package's name says more than its middle.
            title.ellipsize = if (item.name == item.packageName) TextUtils.TruncateAt.MIDDLE else TextUtils.TruncateAt.END
            title.setTextColor(if (item.on) MonitorColors.INK else MonitorColors.DIM)
            // How safe it is to switch off is beside the point if Android has done so.
            val advice = item.advice.takeIf { item.lock != Lock.ANDROID }
            dot.setColor(COLOURS.getValue(advice ?: Advice.UNKNOWN))
            sub.setCompoundDrawablesRelativeWithIntrinsicBounds(dot, null, null, null)
            sub.text = listOfNotNull(state(item), advice?.let { text(it.words) }, opened(item).takeIf { tab == Tab.BALLAST }).joinToString(" · ")
            about.text = item.about
            about.visibility = if (item.about.isEmpty()) View.GONE else View.VISIBLE
            picture.alpha = if (item.on) 1f else 0.45f
            more.contentDescription = item.name
            more.setOnClickListener { details(item) }
            isSelected = item.packageName in selected
            show(item.app)
        }

        /** Its icon, straight from its own file: Android wouldn't tell the launcher about most of them. */
        private fun show(app: InstalledApp) {
            if (shown == app.packageName) return
            shown = app.packageName
            pictures.get(app.packageName)?.let { return picture.setImageDrawable(it) }
            picture.setImageDrawable(null)
            icons.execute {
                val icon = iconOf(app)
                main.post {
                    pictures.put(app.packageName, icon)
                    if (shown == app.packageName) picture.setImageDrawable(icon)
                }
            }
        }

        override fun onInitializeAccessibilityNodeInfo(info: AccessibilityNodeInfo) {
            super.onInitializeAccessibilityNodeInfo(info)
            info.isCheckable = tick.visibility == View.VISIBLE
            info.isChecked = tick.isChecked
        }
    }

    private fun iconOf(app: InstalledApp): Drawable {
        val pm = activity.packageManager
        if (app.icon == 0 || app.apk.isEmpty()) return pm.defaultActivityIcon
        return try {
            ApplicationInfo().apply {
                packageName = app.packageName
                uid = app.uid
                sourceDir = app.apk
                publicSourceDir = app.apk
                icon = app.icon
            }.loadIcon(pm)
        } catch (e: RuntimeException) {
            pm.defaultActivityIcon
        }
    }

    private fun text(id: Int, vararg args: Any): String = if (args.isEmpty()) activity.getString(id) else activity.getString(id, *args)
    private fun number(n: Int): String = NumberFormat.getInstance(locale).format(n)

    private companion object {
        /** Names are read in portions, so there's something to see meanwhile. */
        const val CHUNK = 30
        const val MOST_NAMES = 12

        /** Fine, careful, really careful, hands off; and grey for no idea. Always next to the words. */
        val COLOURS = mapOf(
            Advice.SAFE to Color.rgb(0, 168, 136),
            Advice.FEATURES to Color.rgb(210, 142, 5),
            Advice.EXPERT to Color.rgb(231, 102, 36),
            Advice.NEEDED to Color.rgb(226, 85, 92),
            Advice.UNKNOWN to MonitorColors.SYSTEM,
            Advice.YOURS to Color.rgb(51, 140, 237),
        )
    }
}
