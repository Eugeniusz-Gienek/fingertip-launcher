package io.github.eugeniusz_gienek.fingertip

import android.Manifest
import android.app.Activity
import android.app.ActivityOptions
import android.app.AlarmManager
import android.app.AlertDialog
import android.app.Dialog
import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.provider.AlarmClock
import android.provider.MediaStore
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextUtils
import android.text.TextWatcher
import android.text.format.DateFormat
import android.util.LruCache
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.AbsListView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.GridView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextClock
import android.widget.TextView
import android.widget.Toast
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import io.github.eugeniusz_gienek.fingertip.battery.BatteryLog
import io.github.eugeniusz_gienek.fingertip.battery.BatteryScreen
import io.github.eugeniusz_gienek.fingertip.battery.BatterySettings
import io.github.eugeniusz_gienek.fingertip.manage.ManageScreen
import io.github.eugeniusz_gienek.fingertip.monitor.Formats
import io.github.eugeniusz_gienek.fingertip.monitor.HeatLog
import io.github.eugeniusz_gienek.fingertip.monitor.HelperStarter
import io.github.eugeniusz_gienek.fingertip.monitor.HelperReminder
import io.github.eugeniusz_gienek.fingertip.monitor.LiveChannel
import io.github.eugeniusz_gienek.fingertip.monitor.LiveFolded
import io.github.eugeniusz_gienek.fingertip.monitor.LiveNotification
import io.github.eugeniusz_gienek.fingertip.monitor.LiveService
import io.github.eugeniusz_gienek.fingertip.monitor.LiveSettings
import io.github.eugeniusz_gienek.fingertip.monitor.LiveStatus
import io.github.eugeniusz_gienek.fingertip.monitor.MonitorScreen
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.text.Collator
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/** An app prepared for searching: shown name and original name, lower case, no diacritics. */
internal class Indexed(val app: AppEntry, val label: String) {
    val norm = Search.normalize(label)
    val normOriginal = Search.normalize(app.originalLabel)
    val words = Search.words(norm) + Search.words(normOriginal)

    /** Without spaces, dashes, dots...: "T-Mobile" → "tmobile", so "tmo" finds it. */
    val compact = Search.compact(norm)
    val compactOriginal = Search.compact(normOriginal)
    val letter = Search.letterOf(label)

    /**
     * -1 = no match. 0 = the name starts with the query, 1 = a word does, 2 = it's somewhere inside.
     * [tokens]: the query split at spaces; [compactQuery]: the query with separators squeezed out.
     */
    fun rank(tokens: List<String>, compactQuery: String): Int {
        val byTokens = tokens.all { norm.contains(it) || normOriginal.contains(it) }
        val byCompact = compactQuery.isNotEmpty() && (compact.contains(compactQuery) || compactOriginal.contains(compactQuery))
        if (!byTokens && !byCompact) return -1
        val first = tokens.firstOrNull() ?: ""
        return when {
            norm.startsWith(first) || normOriginal.startsWith(first) -> 0
            compactQuery.isNotEmpty() && (compact.startsWith(compactQuery) || compactOriginal.startsWith(compactQuery)) -> 0
            words.any { it.startsWith(first) } -> 1
            else -> 2
        }
    }
}

/**
 * One menu row. [icon] is shown as it is (app shortcuts keep their colours);
 * [glyph] is a one-colour menu symbol tinted to match the text.
 */
internal class MenuItem(val label: String, val icon: Drawable? = null, val glyph: Int = 0, val action: () -> Unit) {
    override fun toString() = label
}

class MainActivity : Activity() {

    private lateinit var store: Store
    private lateinit var repo: AppRepository
    private lateinit var launcherApps: LauncherApps
    private lateinit var icons: IconLoader
    private lateinit var fontLight: Typeface
    private lateinit var fontRegular: Typeface

    private lateinit var home: LinearLayout
    private lateinit var clock: TextClock
    private lateinit var date: TextClock
    internal lateinit var alarm: TextView

    /** Clock and apps: one above the other, or side by side on a wide screen. */
    private lateinit var middle: LinearLayout
    private lateinit var clockPart: LinearLayout
    private lateinit var favArea: FrameLayout
    private lateinit var favList: AppColumns
    private lateinit var emptyHint: TextView
    private lateinit var dockBar: LinearLayout
    private lateinit var drawer: LinearLayout
    private lateinit var search: EditText
    private lateinit var searchLine: View
    private lateinit var listView: ListView
    private lateinit var noMatches: TextView
    private lateinit var strip: LetterStrip
    private lateinit var bubble: TextView
    private val appAdapter = AppAdapter()
    private var letterPositions: List<Int> = emptyList()

    // Colours in use right now (worked out from the settings and, for "automatic", the wallpaper).
    private var textColor = Color.WHITE
    private var iconColor = Color.WHITE
    private var shadowColor = SHADOW_ON_LIGHT_TEXT
    private var darkText = false

    private lateinit var gestures: GestureDetector
    private var swallowUp = false
    private var stripTouch = false
    private var barsBottom = 0

    private var indexed: List<Indexed> = emptyList()
    private var drawerOpen = false
    private var dialog: AlertDialog? = null
    private var pendingWallpaperTarget = WallpaperManager.FLAG_SYSTEM
    private val wallpapers by lazy { WallpaperLibrary(this) }
    private val thumbnails = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val thumbnailsLoading = mutableSetOf<String>()
    private var editor: Dialog? = null
    /** Waiting to come back from the "All files access" screen to copy the wallpapers. */
    private var rescuePending = false
    private var pendingIconKey: String? = null
    private var pendingIconPlace = Place.LIST
    private val io = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lockPlugin by lazy { LockPlugin(this) }
    private var monitor: MonitorScreen? = null
    private var battery: BatteryScreen? = null
    private var manage: ManageScreen? = null
    private val live by lazy { LiveSettings(this) }
    private var liveBack: (() -> Unit)? = null
    private var batteryNoteBack: (() -> Unit)? = null

    /** Which notification waits for Android's permission. */
    private var notePending: LiveChannel? = null

    private val closeDrawerOnBack = OnBackInvokedCallback { closeDrawer(animate = true) }
    private val alarmChanged = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) = updateNextAlarm()
    }
    private val hideBubble = Runnable { bubble.visibility = View.GONE }
    private val showAllLetters = Runnable { spotlight(null) }

    /** On a wide screen the app list has several columns; this is the letter just picked on the strip, whose apps stand out. */
    private var litLetter: String? = null
    private val wallpaperColorsChanged = WallpaperManager.OnColorsChangedListener { _, which ->
        if (which and WallpaperManager.FLAG_SYSTEM != 0 && (store.textColor == Store.AUTO || store.iconColor == Store.AUTO)) {
            refreshAll()
        }
    }

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = Store(this)
        repo = AppRepository(this, store)
        launcherApps = getSystemService(LauncherApps::class.java)!!
        icons = IconLoader(this, store)
        fontLight = loadFont("fonts/Poppins-Light.ttf", Typeface.create("sans-serif-light", Typeface.NORMAL))
        fontRegular = loadFont("fonts/Poppins-Regular.ttf", Typeface.DEFAULT)

        window?.isNavigationBarContrastEnforced = false
        resolveColours()
        setContentView(buildUi())
        applyColours()
        applyLook()
        applyAlignment()

        gestures = GestureDetector(this, FlingListener())
        gestures.setIsLongpressEnabled(false)

        try {
            WallpaperManager.getInstance(this).addOnColorsChangedListener(wallpaperColorsChanged, mainHandler)
        } catch (e: RuntimeException) {
            // no wallpaper service: automatic colours just won't follow changes
        }

        repo.onChanged = { onAppsChanged() }
        repo.start()

        if (store.monitorUsed) HeatLog.start(this)
        if (BatterySettings(this).record) BatteryLog.start(this)
        HelperStarter.followShizuku(applicationContext) { store.helperViaShizuku }

        val alarmEvents = IntentFilter(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED).apply {
            addAction(Intent.ACTION_TIME_CHANGED)
            addAction(Intent.ACTION_TIMEZONE_CHANGED)
            addAction(Intent.ACTION_DATE_CHANGED)
        }
        registerReceiver(alarmChanged, alarmEvents, RECEIVER_NOT_EXPORTED)

        when (intent?.action) {
            ACTION_MONITOR -> mainHandler.post { if (!isDestroyed) showMonitor() }
            ACTION_BATTERY -> mainHandler.post { if (!isDestroyed) showBattery() }
            // Only when it's tapped, not again whenever Android starts the launcher anew.
            Intent.ACTION_VIEW -> if (savedInstanceState == null) mainHandler.post { if (!isDestroyed) opened(intent) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        // Home pressed while we're already in front: back to a clean home screen.
        dialog?.dismiss()
        val toMonitor = intent.action == ACTION_MONITOR
        val toBattery = intent.action == ACTION_BATTERY
        if (!toBattery && battery?.awaited != true) battery?.dismiss()
        if (!toMonitor && monitor?.awaited != true && battery?.awaited != true) monitor?.dismiss()
        if (manage?.awaited != true) manage?.dismiss()
        editor?.apply {
            setOnDismissListener(null)
            dismiss()
        }
        editor = null
        if (drawerOpen) closeDrawer(animate = !toMonitor && !toBattery)
        if (toMonitor) showMonitor()
        if (toBattery) showBattery()
        if (intent.action == Intent.ACTION_VIEW) opened(intent)
    }

    override fun onResume() {
        super.onResume()
        monitor?.arrived()
        battery?.arrived()
        manage?.arrived()
        // Back from the "All files access" screen.
        if (rescuePending) {
            rescuePending = false
            if (hasAllFilesAccess()) continueRescue() else problem(getString(R.string.wp_rescue_still_off), R.string.open_settings, ::continueRescue)
        }
        // Back from Android's notification settings.
        notePending?.let { if (allowed(it)) notePermitted() else notePending = null }
    }

    override fun onStart() {
        super.onStart()
        // "07:00" vs "Thu 07:00" depends on how far away the alarm is, so refresh on every return.
        updateNextAlarm()
        monitor?.setVisible(true)
        battery?.setVisible(true)
        manage?.setVisible(true)
        // After a restart of the phone or an update it needs a new start; if it's running, this does no harm.
        if (live.on && !allowed(LiveChannel.LIVE)) live.on = false
        if (live.batteryOn && !allowed(LiveChannel.BATTERY)) live.batteryOn = false
        if (live.on || live.batteryOn) LiveService.start(this)
        HelperReminder.check(this)
    }

    override fun onStop() {
        super.onStop()
        monitor?.setVisible(false)
        battery?.setVisible(false)
        // Coming back from an app should always land on the home screen, not a half-typed search.
        if (drawerOpen) closeDrawer(animate = false)
    }

    override fun onDestroy() {
        dialog?.dismiss()
        battery?.dismiss()
        monitor?.close()
        manage?.close()
        try {
            unregisterReceiver(alarmChanged)
        } catch (e: IllegalArgumentException) {
            // wasn't registered
        }
        try {
            WallpaperManager.getInstance(this).removeOnColorsChangedListener(wallpaperColorsChanged)
        } catch (e: RuntimeException) {
            // nothing to undo
        }
        repo.stop()
        icons.shutdown()
        io.shutdown()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- UI construction

    private fun buildUi(): View {
        val root = FrameLayout(this)

        home = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setOnLongClickListener { showHomeMenu(); true }
        }

        clock = TextClock(this).apply {
            styleText(this, store.clockSize, fontLight)
            setPadding(dp(24), dp(4), dp(24), 0)
            background = selectable()
            setOnClickListener { runGesture(store.gestureClockTap) }
        }

        date = TextClock(this).apply {
            styleText(this, store.dateSize, fontRegular)
            setPadding(dp(24), dp(2), dp(24), dp(2))
            background = selectable()
            setOnClickListener { runGesture(store.gestureDateTap) }
        }

        alarm = TextView(this).apply {
            styleText(this, store.dateSize * 0.85f, fontRegular)
            setPadding(dp(24), dp(2), dp(24), dp(2))
            gravity = Gravity.CENTER_VERTICAL
            alpha = 0.85f
            background = selectable()
            visibility = View.GONE
            setOnClickListener { perform(LauncherAction.ALARMS) }
        }

        favList = AppColumns(this)
        emptyHint = TextView(this).apply {
            text = getString(R.string.home_empty_hint)
            styleText(this, 16f, fontRegular)
            gravity = Gravity.CENTER
            alpha = 0.7f
            visibility = View.GONE
        }
        favArea = FrameLayout(this).apply {
            addView(favList, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
            addView(emptyHint, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.CENTER))
        }

        dockBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(12), 0, dp(12), 0)
            visibility = View.GONE
        }

        clockPart = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            for (v in listOf(clock, date, alarm)) addView(v, LinearLayout.LayoutParams(WRAP, WRAP))
        }
        middle = LinearLayout(this).apply {
            // The clock and its text sizes have nothing to line up with.
            isBaselineAligned = false
            addView(clockPart)
            addView(favArea)
        }
        home.addView(middle, LinearLayout.LayoutParams(MATCH, 0, 1f))
        home.addView(dockBar, LinearLayout.LayoutParams(MATCH, WRAP))

        drawer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            isClickable = true // touches on empty drawer space must not reach the home screen
        }

        search = EditText(this).apply {
            hint = getString(R.string.search_hint)
            styleText(this, 22f, fontRegular)
            background = null
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
                InputType.TYPE_TEXT_VARIATION_FILTER
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_DONE or
                EditorInfo.IME_FLAG_NO_EXTRACT_UI or
                EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            setPadding(dp(24), dp(16), dp(24), dp(12))
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    applyFilter()
                }
            })
            // Enter never opens anything. Typos are harmless; opening an app is always a tap.
            setOnEditorActionListener { _, _, _ ->
                hideKeyboard()
                true
            }
        }

        searchLine = View(this)

        listView = ListView(this).apply {
            adapter = appAdapter
            divider = null
            dividerHeight = 0
            isVerticalScrollBarEnabled = false
            clipToPadding = false
            setPadding(0, dp(8), 0, dp(24))
            // In columns every name listens for itself.
            setOnItemClickListener { _, view, position, _ -> if (appAdapter.columns == 1) launch(appAdapter.items[position].app, view) }
            setOnItemLongClickListener { _, _, position, _ ->
                if (appAdapter.columns == 1) showAppMenu(appAdapter.items[position].app, Place.LIST)
                true
            }
            setOnScrollListener(object : AbsListView.OnScrollListener {
                override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {
                    // Scrolling means browsing: get the keyboard out of the way.
                    if (scrollState == AbsListView.OnScrollListener.SCROLL_STATE_TOUCH_SCROLL) hideKeyboard()
                }

                override fun onScroll(view: AbsListView?, first: Int, visible: Int, total: Int) {}
            })
        }

        noMatches = TextView(this).apply {
            text = getString(R.string.no_matches)
            styleText(this, 18f, fontRegular)
            alpha = 0.6f
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(0, dp(32), 0, 0)
        }
        listView.emptyView = noMatches

        strip = LetterStrip(this).apply {
            visibility = View.GONE
            onLetter = { index, touching -> onStripLetter(index, touching) }
        }
        bubble = TextView(this).apply {
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 44f)
            typeface = fontRegular
            visibility = View.GONE
        }

        val listArea = FrameLayout(this).apply {
            addView(listView, FrameLayout.LayoutParams(MATCH, MATCH))
            addView(noMatches, FrameLayout.LayoutParams(MATCH, WRAP))
            addView(strip, FrameLayout.LayoutParams(dp(STRIP_WIDTH_DP), MATCH, Gravity.END))
            addView(bubble, FrameLayout.LayoutParams(dp(110), dp(88), Gravity.CENTER))
        }

        drawer.addView(search, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(16) })
        drawer.addView(searchLine, LinearLayout.LayoutParams(MATCH, dp(1)).apply {
            leftMargin = dp(24)
            rightMargin = dp(24)
        })
        drawer.addView(listArea, LinearLayout.LayoutParams(MATCH, 0, 1f))

        root.addView(home, FrameLayout.LayoutParams(MATCH, MATCH))
        root.addView(drawer, FrameLayout.LayoutParams(MATCH, MATCH))

        // Edge-to-edge: keep content clear of the status bar, nav bar and keyboard.
        root.setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars())
            val ime = insets.getInsets(WindowInsets.Type.ime())
            barsBottom = bars.bottom
            home.setPadding(bars.left, bars.top, bars.right, homeBottomPadding())
            drawer.setPadding(bars.left, bars.top, bars.right, max(bars.bottom, ime.bottom))
            WindowInsets.CONSUMED
        }
        return root
    }

    /** Wider than high: a tablet or an unfolded phone on its side, or a window like that. */
    private fun isWide(): Boolean = resources.configuration.run { screenWidthDp > screenHeightDp }

    private fun isTablet(): Boolean = resources.configuration.smallestScreenWidthDp >= TABLET_DP

    /** Puts the clock above the apps or beside them, whatever suits the screen as it's held now. */
    private fun arrange() {
        // Like any home screen, it stays upright on a phone. A tablet has no right way up.
        val turning = if (isTablet()) ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED else ActivityInfo.SCREEN_ORIENTATION_NOSENSOR
        if (requestedOrientation != turning) requestedOrientation = turning
        val beside = isWide() && store.wideLayout == Store.WIDE_BESIDE
        middle.orientation = if (beside) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
        clockPart.layoutParams = if (beside) {
            LinearLayout.LayoutParams(0, MATCH, 1f)
        } else {
            LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(if (isWide()) 16 else 40) }
        }
        favArea.layoutParams = if (beside) LinearLayout.LayoutParams(0, MATCH, 1f) else LinearLayout.LayoutParams(MATCH, 0, 1f)
        favList.atLeast = if (isWide() && store.wideLayout == Store.WIDE_COLUMNS) 2 else 1
        fitList()
        clockPart.gravity = homeGravity() or if (beside) Gravity.CENTER_VERTICAL else Gravity.TOP
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        arrange()
    }

    /** The bottom bar sits low; without it the home list keeps some distance from the edge. */
    private fun homeBottomPadding(): Int = barsBottom + if (dockBar.visibility == View.VISIBLE) dp(8) else dp(48)

    private fun makeFavView(app: AppEntry): TextView = TextView(this).apply {
        text = displayLabel(app)
        styleText(this, store.homeSize, fontRegular)
        gravity = homeGravity() or Gravity.CENTER_VERTICAL
        setPadding(dp(24), dp(7), dp(24), dp(7))
        background = selectable()
        setOnClickListener { launch(app, it) }
        setOnLongClickListener {
            showAppMenu(app, Place.HOME)
            true
        }
        bindTextIcon(this, app, Place.HOME, store.iconsHome, store.homeIconSize)
    }

    private fun makeDockView(app: AppEntry): ImageView = ImageView(this).apply {
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(0, dp(DOCK_PAD_DP), 0, dp(DOCK_PAD_DP))
        background = selectable(borderless = true)
        contentDescription = displayLabel(app)
        setOnClickListener { launch(app, it) }
        setOnLongClickListener {
            showAppMenu(app, Place.DOCK)
            true
        }
        bindImageIcon(this, app)
    }

    private fun makeListText(): TextView = TextView(this).apply {
        styleText(this, store.listSize, fontRegular)
        setPadding(dp(24), dp(10), dp(24), dp(10))
        setSingleLine(true)
        ellipsize = TextUtils.TruncateAt.END
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = AbsListView.LayoutParams(MATCH, WRAP)
    }

    private fun styleText(tv: TextView, sizeSp: Float, font: Typeface) {
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
        tv.typeface = font
        colourText(tv)
    }

    private fun colourText(tv: TextView) {
        tv.setTextColor(textColor)
        tv.setShadowLayer(dp(4).toFloat(), 0f, dp(1).toFloat(), shadowColor)
    }

    private fun selectable(borderless: Boolean = false): Drawable? {
        val tv = TypedValue()
        val attr = if (borderless) android.R.attr.selectableItemBackgroundBorderless else android.R.attr.selectableItemBackground
        if (!theme.resolveAttribute(attr, tv, true) || tv.resourceId == 0) return null
        return getDrawable(tv.resourceId)
    }

    private fun loadFont(path: String, fallback: Typeface): Typeface =
        try {
            Typeface.createFromAsset(assets, path)
        } catch (e: RuntimeException) {
            fallback
        }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density + 0.5f).toInt()

    // ---------------------------------------------------------------- icons

    private fun iconRequest(
        app: AppEntry,
        place: Place,
        sizeDp: Float,
        tint: Int = iconColor,
        shadow: Int = shadowColor,
    ): IconLoader.Request {
        val version = icons.versionFor(app, place)
        return icons.request(app, version, dp(sizeDp), tint, if (Icons.isMono(version)) shadow else 0)
    }

    /** Icon beside an app name (home list or app list), loaded in the background if not cached. */
    private fun bindTextIcon(tv: TextView, app: AppEntry, place: Place, show: Boolean, sizeDp: Float) {
        if (!show) {
            tv.tag = null
            tv.setCompoundDrawables(null, null, null, null)
            return
        }
        val req = iconRequest(app, place, sizeDp)
        tv.tag = req.key
        tv.compoundDrawablePadding = dp(14)
        val cached = icons.cached(req)
        setCompoundIcon(tv, cached, req.sizePx)
        if (cached == null) icons.load(req) { bmp -> if (tv.tag == req.key) setCompoundIcon(tv, bmp, req.sizePx) }
    }

    private fun setCompoundIcon(tv: TextView, bmp: Bitmap?, px: Int) {
        // A transparent stand-in keeps the text from jumping while the icon loads.
        val d: Drawable = if (bmp != null) BitmapDrawable(resources, bmp) else ColorDrawable(Color.TRANSPARENT)
        d.setBounds(0, 0, px, px)
        if (store.iconRight) tv.setCompoundDrawables(null, null, d, null) else tv.setCompoundDrawables(d, null, null, null)
    }

    private fun resizeCompoundIcon(tv: TextView, px: Int) {
        val d = tv.compoundDrawables
        if (d.all { it == null }) return
        d.filterNotNull().forEach { it.setBounds(0, 0, px, px) }
        tv.setCompoundDrawables(d[0], d[1], d[2], d[3])
    }

    private fun bindImageIcon(iv: ImageView, app: AppEntry) {
        val req = iconRequest(app, Place.DOCK, store.dockIconSize)
        iv.tag = req.key
        val cached = icons.cached(req)
        if (cached != null) {
            iv.setImageBitmap(cached)
        } else {
            iv.setImageDrawable(null)
            icons.load(req) { bmp -> if (iv.tag == req.key) iv.setImageBitmap(bmp) }
        }
    }

    // ---------------------------------------------------------------- colours

    private fun resolveColours() {
        val auto = if (store.textColor == Store.AUTO || store.iconColor == Store.AUTO) autoColour() else Color.WHITE
        textColor = if (store.textColor == Store.AUTO) auto else store.textColor
        iconColor = if (store.iconColor == Store.AUTO) textColor else store.iconColor
        darkText = Color.luminance(textColor) < 0.5f
        shadowColor = if (darkText) SHADOW_ON_DARK_TEXT else SHADOW_ON_LIGHT_TEXT
    }

    /** White, or black when Android says the wallpaper is light enough for dark text. */
    private fun autoColour(): Int = if (wallpaperWantsDarkText()) Color.BLACK else Color.WHITE

    private fun wallpaperWantsDarkText(): Boolean =
        try {
            val colors = WallpaperManager.getInstance(this).getWallpaperColors(WallpaperManager.FLAG_SYSTEM)
            colors != null && (colors.colorHints and WallpaperColors.HINT_SUPPORTS_DARK_TEXT) != 0
        } catch (e: RuntimeException) {
            false
        }

    /** Pushes the current colours onto everything that isn't rebuilt by renderHome/renderDock/the adapter. */
    private fun applyColours() {
        for (tv in listOf(clock, date, alarm, emptyHint, noMatches, search)) colourText(tv)
        styleAlarmIcon()
        for (i in 0 until favList.childCount) (favList.getChildAt(i) as? TextView)?.let { colourText(it) }
        search.setHintTextColor(withAlpha(textColor, 0x80))
        searchLine.setBackgroundColor(withAlpha(textColor, 0x33))
        // The app list backdrop goes the opposite way from the text, so the list stays readable.
        drawer.setBackgroundColor(if (darkText) 0xB3FFFFFF.toInt() else 0xB3000000.toInt())
        strip.setStyle(textColor, fontRegular)
        bubble.setTextColor(if (darkText) Color.WHITE else Color.BLACK)
        bubble.background = GradientDrawable().apply {
            setColor(withAlpha(textColor, 0xE6))
            cornerRadius = dp(24).toFloat()
        }
        val light = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS or WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS
        window?.insetsController?.setSystemBarsAppearance(if (darkText) light else 0, light)
    }

    private fun withAlpha(color: Int, alpha: Int): Int = (color and 0x00FFFFFF) or (alpha shl 24)

    /** Everything again: colours, sizes, formats, icons. */
    private fun refreshAll() {
        resolveColours()
        applyColours()
        applyLook()
        applyAlignment()
        renderHome()
        renderDock()
        appAdapter.notifyDataSetChanged()
    }

    // ---------------------------------------------------------------- data → UI

    private fun displayLabel(app: AppEntry): String = store.names[app.key] ?: app.originalLabel

    private fun onAppsChanged() {
        learnLabels()
        rebuildIndex()
        applyFilter()
        renderHome()
        renderDock()
    }

    private fun learnLabels() = store.learnLabels(repo.apps.associate { it.key to it.originalLabel })

    private fun rebuildIndex() {
        val collator = Collator.getInstance(Locale.getDefault()).apply { strength = Collator.PRIMARY }
        indexed = repo.apps.map { Indexed(it, displayLabel(it)) }.sortedWith(compareBy(collator) { it.label })
    }

    private fun applyFilter() {
        val query = Search.normalize(search.text.toString()).trim()
        val shown = if (store.hidden.isEmpty()) indexed else indexed.filter { !store.isHidden(it.app.key) }
        appAdapter.items = if (query.isEmpty()) {
            shown
        } else {
            val tokens = query.split(' ').filter { it.isNotEmpty() }
            val compactQuery = Search.compact(query)
            shown
                .map { it to it.rank(tokens, compactQuery) }
                .filter { it.second >= 0 }
                .sortedBy { it.second } // stable, so alphabetical order is kept within each rank
                .map { it.first }
        }
        spotlight(null)
        listView.setSelection(0)
        updateStrip(alphabetical = query.isEmpty())
    }

    /** Launcher actions dressed up as apps, so home and the bottom bar can hold them. */
    private val actionEntries by lazy { LauncherAction.values().map { it.entry(this) } }

    /** Everything the home screen and bottom bar can show: installed apps and launcher actions. */
    private fun entriesByKey(): Map<String, AppEntry> = (repo.apps + actionEntries).associateBy { it.key }

    private fun renderHome() {
        val byKey = entriesByKey()
        val favs = store.favourites.mapNotNull { byKey[it] }
        favList.removeAllViews()
        for (app in favs) favList.addView(makeFavView(app))
        val dockEmpty = !store.dockOn || store.dock.isEmpty()
        emptyHint.visibility = if (repo.loaded && favs.isEmpty() && dockEmpty) View.VISIBLE else View.GONE
    }

    private fun renderDock() {
        val byKey = entriesByKey()
        val apps = if (store.dockOn) store.dock.mapNotNull { byKey[it] } else emptyList()
        dockBar.removeAllViews()
        val height = dp(store.dockIconSize.coerceIn(Look.ICON_RANGE)) + 2 * dp(DOCK_PAD_DP)
        for (app in apps) dockBar.addView(makeDockView(app), LinearLayout.LayoutParams(0, height, 1f))
        dockBar.visibility = if (apps.isEmpty()) View.GONE else View.VISIBLE
        home.setPadding(home.paddingLeft, home.paddingTop, home.paddingRight, homeBottomPadding())
    }

    private fun visibleKeys(list: List<String>): List<String> {
        val present = entriesByKey().keys
        return list.filter { it in present }
    }

    // ---------------------------------------------------------------- A–Z strip

    /** Shown for an alphabetical list (not while searching) that's long enough to need it. */
    private fun updateStrip(alphabetical: Boolean) {
        val items = appAdapter.items
        val letters = ArrayList<String>()
        val positions = ArrayList<Int>()
        if (alphabetical && store.quickScroll) {
            val seen = HashSet<String>()
            items.forEachIndexed { i, ix ->
                if (seen.add(ix.letter)) {
                    letters += ix.letter
                    positions += i
                }
            }
        }
        val show = letters.size >= 2 && items.size >= MIN_APPS_FOR_STRIP
        letterPositions = positions
        strip.setLetters(if (show) letters else emptyList())
        strip.visibility = if (show) View.VISIBLE else View.GONE
        listView.setPadding(0, listView.paddingTop, if (show) dp(STRIP_WIDTH_DP) else 0, listView.paddingBottom)
    }

    private fun spotlight(letter: String?) {
        bubble.removeCallbacks(showAllLetters)
        if (letter == litLetter) return
        litLetter = letter
        for (i in 0 until listView.childCount) (listView.getChildAt(i) as? ListRow)?.light(letter)
    }

    /** As many columns as there's room for, going by the size of the names. A phone has room for one. */
    private fun listColumns(): Int {
        val config = resources.configuration
        if (config.screenWidthDp < TABLET_DP) return 1
        val room = config.screenWidthDp - STRIP_WIDTH_DP
        val icon = if (store.iconsList) store.listIconSize + 14 else 0f
        return (room / (store.listSize * config.fontScale * LIST_NAME_EMS + icon + 48)).toInt().coerceIn(1, MAX_LIST_COLUMNS)
    }

    /** After turning the screen or changing a size. The list stays at the app it was at. */
    private fun fitList() {
        val columns = listColumns()
        if (columns == appAdapter.columns) return
        val first = listView.firstVisiblePosition * appAdapter.columns
        listView.itemsCanFocus = columns > 1
        appAdapter.columns = columns
        listView.setSelection(first / columns)
    }

    private fun onStripLetter(index: Int, touching: Boolean) {
        if (index !in letterPositions.indices) return
        listView.setSelectionFromTop(letterPositions[index] / appAdapter.columns, 0)
        bubble.removeCallbacks(hideBubble)
        // In columns the row may begin with apps of the letter before, and near the end the list can't scroll any
        // further: this shows where to look. It stays a moment longer than the finger.
        bubble.removeCallbacks(showAllLetters)
        if (appAdapter.columns > 1) {
            spotlight(strip.letters.getOrNull(index))
            if (!touching) bubble.postDelayed(showAllLetters, 900)
        }
        if (touching) {
            bubble.text = strip.letters.getOrNull(index) ?: ""
            bubble.visibility = View.VISIBLE
        } else {
            bubble.postDelayed(hideBubble, 250)
        }
    }

    // ---------------------------------------------------------------- drawer

    internal fun openDrawer() {
        if (drawerOpen) return
        drawerOpen = true
        dialog?.dismiss()
        drawer.animate().cancel()
        home.animate().cancel()
        drawer.visibility = View.VISIBLE
        drawer.alpha = 0f
        drawer.translationY = dp(40).toFloat()
        drawer.animate().alpha(1f).translationY(0f).setDuration(140).start()
        home.animate().alpha(0f).setDuration(100).start()
        onBackInvokedDispatcher.registerOnBackInvokedCallback(
            OnBackInvokedDispatcher.PRIORITY_DEFAULT, closeDrawerOnBack,
        )
        if (store.autoKeyboard) showKeyboard()
    }

    private fun closeDrawer(animate: Boolean) {
        if (!drawerOpen) return
        drawerOpen = false
        onBackInvokedDispatcher.unregisterOnBackInvokedCallback(closeDrawerOnBack)
        hideKeyboard()
        search.setText("")
        search.clearFocus()
        bubble.visibility = View.GONE
        drawer.animate().cancel()
        home.animate().cancel()
        if (animate) {
            drawer.animate().alpha(0f).translationY(dp(40).toFloat()).setDuration(120)
                .withEndAction { if (!drawerOpen) drawer.visibility = View.GONE }
                .start()
            home.animate().alpha(1f).setDuration(120).start()
        } else {
            drawer.visibility = View.GONE
            home.alpha = 1f
        }
    }

    private fun showKeyboard() {
        search.requestFocus()
        search.post {
            getSystemService(InputMethodManager::class.java)?.showSoftInput(search, 0)
        }
    }

    private fun hideKeyboard() {
        getSystemService(InputMethodManager::class.java)?.hideSoftInputFromWindow(search.windowToken, 0)
    }

    // ---------------------------------------------------------------- gestures

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) {
            swallowUp = false
            // A drag along the A–Z strip is never a swipe (a downward one would close the list).
            stripTouch = drawerOpen && strip.visibility == View.VISIBLE && isOver(strip, ev.x, ev.y)
            if (stripTouch) hideKeyboard()
        }
        if (!stripTouch) gestures.onTouchEvent(ev)
        if (swallowUp && ev.actionMasked == MotionEvent.ACTION_UP) {
            // The swipe was ours: make sure the app name under the finger doesn't also get a tap.
            ev.action = MotionEvent.ACTION_CANCEL
            super.dispatchTouchEvent(ev)
            return true
        }
        return super.dispatchTouchEvent(ev)
    }

    private inner class FlingListener : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (drawerOpen || dialog?.isShowing == true || store.gestureDoubleTap == Gesture.NONE) return false
            if (isOverInteractive(e.x, e.y)) return false
            return runGesture(store.gestureDoubleTap, fromDoubleTap = true)
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
            val dy = if (e1 != null) e2.rawY - e1.rawY else velocityY
            val dx = if (e1 != null) e2.rawX - e1.rawX else velocityX
            val vertical = abs(dy) >= dp(48) && abs(dy) >= abs(dx) * 1.5f
            val horizontal = abs(dx) >= dp(64) && abs(dx) >= abs(dy) * 1.5f
            if (drawerOpen) {
                // In the app list a swipe down from the top always closes it.
                if (vertical && dy > 0 && !listView.canScrollVertically(-1)) {
                    closeDrawer(animate = true)
                    swallowUp = true
                    return true
                }
                return false
            }
            val gesture = when {
                vertical && dy < 0 -> store.gestureUp
                vertical -> store.gestureDown
                horizontal && dx > 0 -> store.gestureRight
                horizontal -> store.gestureLeft
                else -> return false
            }
            if (!runGesture(gesture)) return false
            swallowUp = true
            return true
        }
    }

    /** Does what a gesture is set to. False when it's set to nothing. */
    internal fun runGesture(value: String, fromDoubleTap: Boolean = false): Boolean {
        Gesture.actionOf(value)?.let {
            perform(it, fromDoubleTap)
            return true
        }
        val key = Gesture.appKeyOf(value) ?: return false
        val app = repo.apps.firstOrNull { it.key == key }
        if (app != null) launch(app, null) else problem(getString(R.string.gesture_app_gone), R.string.gesture_choose, ::showGestures)
        return true
    }

    internal fun perform(action: LauncherAction, fromDoubleTap: Boolean = false) {
        when (action) {
            LauncherAction.APP_LIST -> openDrawer()
            LauncherAction.NOTIFICATIONS -> expandStatusBar(quickSettings = false)
            LauncherAction.QUICK_SETTINGS -> expandStatusBar(quickSettings = true)
            LauncherAction.LOCK -> pluginAction(action, fromDoubleTap)
            LauncherAction.SETTINGS -> showLauncherSettings()
            LauncherAction.ALARMS -> openAlarms()
            LauncherAction.CALENDAR -> startSafely(Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_CALENDAR))
            LauncherAction.POWER_MENU -> pluginAction(action, fromDoubleTap)
            LauncherAction.MONITOR -> showMonitor()
            LauncherAction.BATTERY -> showBattery()
        }
    }

    /** "What's running": who uses the CPU and the memory, now and during the last five minutes. */
    internal fun showMonitor() {
        val screen = monitor ?: MonitorScreen(
            activity = this,
            store = store,
            font = fontRegular,
            dialogTheme = DIALOG_THEME,
            nameOf = { packageName, uid ->
                val user = UserHandle.getUserHandleForUid(uid)
                repo.apps.firstOrNull { it.component.packageName == packageName && it.user == user }?.let(::displayLabel)
            },
            openAppInfo = ::openAppInfo,
            openLive = { showLive(null) },
            openBattery = ::showBattery,
        ).also { monitor = it }
        screen.show()
    }

    /** The battery: its health, what the last charge did and where it all goes. */
    internal fun showBattery() {
        val screen = battery ?: BatteryScreen(
            activity = this,
            font = fontRegular,
            dialogTheme = DIALOG_THEME,
            nameOf = { packageName ->
                repo.apps.firstOrNull { it.component.packageName == packageName && it.user == Process.myUserHandle() }?.let(::displayLabel)
            },
            openAppInfo = { openAppInfo(it, Process.myUid()) },
            openNote = { showBatteryNote(null) },
            saveRecord = ::pickRecord,
            sleepAlert = { store.sleepAlert && allowed(LiveChannel.SLEEP) },
            switchSleepAlert = { on ->
                if (!on) {
                    store.sleepAlert = false
                    battery?.reload()
                } else if (permitted(LiveChannel.SLEEP)) {
                    store.sleepAlert = true
                    battery?.reload()
                }
            },
            openMonitor = {
                // It may be right underneath already.
                battery?.dismiss()
                showMonitor()
            },
        ).also { battery = it }
        screen.show()
    }

    /** Everything that's installed: what's probably just ballast, what's disabled, and switching either way. */
    internal fun showManage() {
        val screen = manage ?: ManageScreen(
            activity = this,
            store = store,
            font = fontRegular,
            dialogTheme = DIALOG_THEME,
            nameOf = { packageName ->
                repo.apps.firstOrNull { it.component.packageName == packageName && it.user == Process.myUserHandle() }?.let(::displayLabel)
            },
            openAppInfo = ::openAppInfo,
        ).also { manage = it }
        screen.show()
    }

    // ---------------------------------------------------------------- the live notification

    /** Its settings, reached from "What's running" (then there's no menu to go [back] to) or from the launcher's own. */
    internal fun showLive(back: (() -> Unit)?) {
        liveBack = back
        fun toggle(label: Int, on: Boolean, glyph: Int, set: (Boolean) -> Unit) = MenuItem(getString(label, onOff(on)), glyph = glyph) {
            set(!on)
            liveChanged()
        }
        val formats = Formats(this)
        val batteryBack = { showLive(back) }
        showMenu(
            getString(R.string.live_title),
            listOf(
                MenuItem(getString(R.string.live_item, onOff(live.on)), glyph = R.drawable.ms_notifications) {
                    if (switchLive(!live.on)) showLive(back)
                },
                MenuItem(getString(R.string.bat_note_item, onOff(live.batteryOn)), glyph = R.drawable.ms_battery_full) { showBatteryNote(batteryBack) },
                toggle(R.string.live_graph, live.graph, R.drawable.ms_monitoring) { live.graph = it },
                toggle(R.string.live_apps, live.apps, R.drawable.ms_apps) { live.apps = it },
                toggle(R.string.live_memory, live.memory, R.drawable.ms_memory) { live.memory = it },
                toggle(R.string.live_battery, live.battery, R.drawable.ms_device_thermostat) { live.battery = it },
                MenuItem(getString(R.string.live_status, getString(statusName(live.status))), glyph = R.drawable.ms_speed) {
                    live.status = LiveStatus.entries[(live.status.ordinal + 1) % LiveStatus.entries.size]
                    liveChanged()
                },
                MenuItem(getString(R.string.live_refresh, formats.duration(live.seconds * 1000L)), glyph = R.drawable.ms_schedule) {
                    live.seconds = LiveSettings.INTERVALS.let { it[(it.indexOf(live.seconds) + 1) % it.size] }
                    liveChanged()
                },
            ),
            back = back,
        )
    }

    private fun statusName(status: LiveStatus): Int = when (status) {
        LiveStatus.CPU -> R.string.live_status_cpu
        LiveStatus.RAM -> R.string.live_status_ram
        LiveStatus.TEMPERATURE -> R.string.mon_battery_temp
        LiveStatus.LEVEL -> R.string.live_status_level
        LiveStatus.ICON -> R.string.live_status_icon
    }

    private fun liveChanged() {
        LiveService.follow(this)
        showLive(liveBack)
    }

    /** The battery notification's settings, from the battery screen (no way [back] needed) or from the live one's. */
    internal fun showBatteryNote(back: (() -> Unit)?) {
        batteryNoteBack = back
        fun changed() {
            LiveService.follow(this)
            showBatteryNote(back)
        }
        fun <T> next(all: List<T>, now: T): T = all[(all.indexOf(now) + 1) % all.size]
        val items = mutableListOf(
            MenuItem(getString(R.string.bat_note_item, onOff(live.batteryOn)), glyph = R.drawable.ms_battery_full) {
                if (switchBatteryNote(!live.batteryOn)) showBatteryNote(back)
            },
        )
        // Only what makes a difference right now.
        if (live.on) {
            items += MenuItem(getString(R.string.bat_note_inside, onOff(live.batteryInside)), glyph = R.drawable.ms_notifications) {
                live.batteryInside = !live.batteryInside
                changed()
            }
        }
        if (live.on && live.batteryInside) {
            items += MenuItem(getString(R.string.bat_note_folded, getString(foldedName(live.folded))), glyph = R.drawable.ms_monitoring) {
                live.folded = next(LiveFolded.entries, live.folded)
                changed()
            }
        } else {
            items += MenuItem(getString(R.string.live_status, getString(statusName(live.batteryStatus))), glyph = R.drawable.ms_speed) {
                live.batteryStatus = next(LiveSettings.BATTERY_STATUS, live.batteryStatus)
                changed()
            }
        }
        showMenu(getString(R.string.bat_note_title), items, back = back)
    }

    private fun foldedName(folded: LiveFolded): Int = when (folded) {
        LiveFolded.BOTH -> R.string.bat_note_folded_both
        LiveFolded.CPU -> R.string.bat_note_folded_cpu
        LiveFolded.BATTERY -> R.string.bat_note_folded_battery
    }

    /** False if something has to be asked first; it goes on from there. */
    private fun switchBatteryNote(on: Boolean): Boolean {
        if (on && !permitted(LiveChannel.BATTERY)) return false
        val record = BatterySettings(this)
        if (on && !record.record) {
            // Without it there's only the current. Not switched on behind anyone's back, though.
            dialog?.dismiss()
            dialog = AlertDialog.Builder(this, DIALOG_THEME)
                .setTitle(R.string.bat_note_title)
                .setMessage(R.string.bat_note_ask)
                .setPositiveButton(R.string.bat_record_start) { _, _ ->
                    record.record = true
                    BatteryLog.start(this)
                    battery?.reload()
                    if (switchBatteryNote(true)) showBatteryNote(batteryNoteBack)
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            return false
        }
        live.batteryOn = on
        LiveService.follow(this)
        battery?.showBell()
        return true
    }

    /** False if Android has to be asked first; it goes on from there. */
    private fun switchLive(on: Boolean): Boolean {
        if (on && !permitted(LiveChannel.LIVE)) return false
        live.on = on
        LiveService.follow(this)
        monitor?.showBell()
        return true
    }

    private fun allowed(which: LiveChannel) = LiveNotification.allowed(this, which.id)

    /** May it be shown? If not, asks, and [notePermitted] goes on from there. */
    private fun permitted(which: LiveChannel): Boolean {
        if (allowed(which)) return true
        notePending = which
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_PERM_NOTIFY)
        } else {
            notificationsBlocked()
        }
        return false
    }

    private fun notePermitted() {
        val which = notePending
        notePending = null
        when (which) {
            LiveChannel.LIVE -> if (switchLive(true)) showLive(liveBack)
            LiveChannel.BATTERY -> if (switchBatteryNote(true)) showBatteryNote(batteryNoteBack)
            LiveChannel.REMINDER -> {
                store.helperReminder = true
                HelperReminder.check(this)
                showLauncherSettings()
            }
            LiveChannel.SLEEP -> {
                store.sleepAlert = true
                battery?.reload()
            }
            null -> Unit
        }
    }

    private fun notificationsBlocked() {
        val which = notePending
        notePending = null // coming back only counts if you went there
        problem(getString(R.string.live_blocked), R.string.open_settings) {
            notePending = which
            startSafely(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
        }
    }

    private fun openAppInfo(packageName: String, uid: Int) {
        val user = UserHandle.getUserHandleForUid(uid)
        val app = repo.apps.firstOrNull { it.component.packageName == packageName && it.user == user }
        try {
            if (app != null) launcherApps.startAppDetailsActivity(app.component, user, null, null)
            else startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (e: RuntimeException) {
            toast(getString(R.string.cant_open_app_info))
        }
    }

    /** Lock screen and power menu go through the plugin's accessibility service. */
    private fun pluginAction(action: LauncherAction, fromDoubleTap: Boolean) {
        val onResult: (LockPlugin.Result) -> Unit = { result ->
            when (result) {
                LockPlugin.Result.DONE -> Unit
                LockPlugin.Result.NOT_INSTALLED -> showPluginMissing(action, fromDoubleTap)
                LockPlugin.Result.NOT_ENABLED -> showLockSetup()
                LockPlugin.Result.OUTDATED -> showPluginOutdated(action)
                LockPlugin.Result.FAILED -> problem(
                    getString(R.string.plugin_unreachable, LockPlugin.PLUGIN_NAME) + ".\n\n" + getString(R.string.plugin_unreachable_fix),
                    R.string.open_settings,
                ) { startSafely(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
        }
        if (action == LauncherAction.POWER_MENU) lockPlugin.powerMenu(onResult) else lockPlugin.lock(onResult)
    }

    /** [x] and [y] within the window, which needn't start in the corner of the screen. */
    private fun isOver(v: View, x: Float, y: Float): Boolean {
        val r = Rect()
        return v.getGlobalVisibleRect(r) && r.contains(x.toInt(), y.toInt())
    }

    /** Double-tap counts only on empty space, not on an app name, a bottom bar icon, the clock or the date. */
    private fun isOverInteractive(x: Float, y: Float): Boolean {
        val views = (0 until favList.childCount).map { favList.getChildAt(it) } +
            (0 until dockBar.childCount).map { dockBar.getChildAt(it) } + listOf(clock, date, alarm)
        return views.any { isOver(it, x, y) }
    }

    // ---------------------------------------------------------------- actions

    private fun launch(app: AppEntry, source: View?) {
        app.action?.let {
            perform(it)
            return
        }
        try {
            var bounds: Rect? = null
            var options: Bundle? = null
            if (source != null) {
                val loc = IntArray(2)
                source.getLocationOnScreen(loc)
                bounds = Rect(loc[0], loc[1], loc[0] + source.width, loc[1] + source.height)
                options = ActivityOptions.makeClipRevealAnimation(source, 0, 0, source.width, source.height).toBundle()
            }
            launcherApps.startMainActivity(app.component, app.user, bounds, options)
        } catch (e: RuntimeException) {
            toast(getString(R.string.cant_open_app, displayLabel(app)))
            repo.reload()
        }
    }

    private fun openAlarms() = startSafely(Intent(AlarmClock.ACTION_SHOW_ALARMS))

    // ---------------------------------------------------------------- next alarm, alignment

    /** The next alarm under the date: "07:00" when it's within the day, "Thu 07:00" when further off. */
    private fun updateNextAlarm() {
        val next = if (store.nextAlarm) {
            try {
                getSystemService(AlarmManager::class.java)?.nextAlarmClock
            } catch (e: RuntimeException) {
                null
            }
        } else {
            null
        }
        if (next == null) {
            alarm.visibility = View.GONE
            return
        }
        val soon = next.triggerTime - System.currentTimeMillis() < 20 * 60 * 60 * 1000L
        val skeleton = (if (soon) "" else "EEE") + (if (phoneIs24()) "Hm" else "hma")
        alarm.text = DateFormat.format(DateFormat.getBestDateTimePattern(locale(), skeleton), next.triggerTime)
        alarm.visibility = View.VISIBLE
        styleAlarmIcon()
    }

    /** A small alarm clock in front of the time, in the text colour and as tall as the text. */
    private fun styleAlarmIcon() {
        val px = alarm.textSize.roundToInt()
        val icon = getDrawable(R.drawable.ic_action_alarms)?.mutate() ?: return
        icon.setTint(textColor)
        icon.setBounds(0, 0, px, px)
        alarm.compoundDrawablePadding = dp(6)
        alarm.setCompoundDrawablesRelative(icon, null, null, null)
    }

    private fun homeGravity(): Int = when (store.homeAlign) {
        Store.ALIGN_LEFT -> Gravity.START
        Store.ALIGN_RIGHT -> Gravity.END
        else -> Gravity.CENTER_HORIZONTAL
    }

    private fun alignGlyph(): Int = when (store.homeAlign) {
        Store.ALIGN_LEFT -> R.drawable.ms_format_align_left
        Store.ALIGN_RIGHT -> R.drawable.ms_format_align_right
        else -> R.drawable.ms_format_align_center
    }

    private fun alignName(): String = getString(
        when (store.homeAlign) {
            Store.ALIGN_LEFT -> R.string.position_left
            Store.ALIGN_RIGHT -> R.string.position_right
            else -> R.string.align_center
        },
    )

    private fun wideName(): String = getString(
        when (store.wideLayout) {
            Store.WIDE_COLUMNS -> R.string.wide_columns
            Store.WIDE_SAME -> R.string.wide_same
            else -> R.string.wide_beside
        },
    )

    /** Clock, date, next alarm and the home list: centred, or along the left or right edge. */
    private fun applyAlignment() {
        val h = homeGravity()
        arrange()
        favList.alignment = h
        favList.layoutParams = (favList.layoutParams as FrameLayout.LayoutParams).apply { gravity = h or Gravity.CENTER_VERTICAL }
        for (tv in listOf(clock, date, alarm)) tv.gravity = h or Gravity.CENTER_VERTICAL
        for (i in 0 until favList.childCount) (favList.getChildAt(i) as? TextView)?.gravity = h or Gravity.CENTER_VERTICAL
    }

    // ---------------------------------------------------------------- app shortcuts, hidden apps

    /** The app's own shortcuts (Firefox "New private tab"...), shown first in its menu. Needs us to be the home app. */
    private fun shortcutItems(app: AppEntry): List<MenuItem> {
        if (app.action != null) return emptyList()
        val shortcuts = try {
            if (!launcherApps.hasShortcutHostPermission()) return emptyList()
            val query = LauncherApps.ShortcutQuery()
                .setPackage(app.component.packageName)
                .setActivity(app.component)
                // Pinned ones are only those this launcher pinned (none), but asking for them costs nothing.
                .setQueryFlags(
                    LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                        LauncherApps.ShortcutQuery.FLAG_MATCH_MANIFEST or
                        LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED,
                )
            launcherApps.getShortcuts(query, app.user).orEmpty()
        } catch (e: Exception) { // not the default home app, profile locked...
            return emptyList()
        }
        val density = resources.displayMetrics.densityDpi
        return shortcuts
            .filter { it.isEnabled }
            .sortedWith(compareBy<ShortcutInfo>({ if (it.isDeclaredInManifest) 0 else 1 }, { it.rank }))
            .take(MAX_SHORTCUTS)
            .map { shortcut ->
                val icon = try {
                    launcherApps.getShortcutIconDrawable(shortcut, density)
                } catch (e: Exception) {
                    null
                }
                MenuItem((shortcut.shortLabel ?: shortcut.longLabel ?: shortcut.id).toString(), icon) {
                    try {
                        launcherApps.startShortcut(shortcut, null, null)
                    } catch (e: Exception) {
                        toast(getString(R.string.cant_open_shortcut))
                    }
                }
            }
    }

    internal fun showHiddenApps() {
        val byKey = repo.apps.associateBy { it.key }
        val apps = store.hidden.mapNotNull { byKey[it] }.sortedBy { displayLabel(it).lowercase() }
        if (apps.isEmpty()) {
            showLauncherSettings()
            toast(getString(R.string.hidden_none))
            return
        }
        showMenu(
            getString(R.string.hidden_title),
            apps.map { app -> MenuItem(displayLabel(app)) { showHiddenApp(app) } },
            back = ::showLauncherSettings,
        )
    }

    private fun showHiddenApp(app: AppEntry) {
        showMenu(
            displayLabel(app),
            listOf(
                MenuItem(getString(R.string.open_app), glyph = R.drawable.ms_open_in_new) { launch(app, null) },
                MenuItem(getString(R.string.unhide_app), glyph = R.drawable.ms_visibility) {
                    store.setHidden(app.key, false)
                    applyFilter()
                    showHiddenApps()
                },
            ),
            back = ::showHiddenApps,
        )
    }

    /** The plugin isn't installed: say what it is and where to get it. */
    private fun showPluginMissing(action: LauncherAction, fromDoubleTap: Boolean) {
        dialog?.dismiss()
        val name = LockPlugin.PLUGIN_NAME
        val builder = AlertDialog.Builder(this, DIALOG_THEME)
            .setTitle(action.labelRes)
            .setMessage(getString(R.string.lock_plugin_missing, name))
            .setPositiveButton(R.string.get_plugin) { _, _ ->
                startSafely(Intent(Intent.ACTION_VIEW, Uri.parse(LockPlugin.DOWNLOAD_URL)))
            }
            .setNegativeButton(R.string.cancel, null)
        if (fromDoubleTap) {
            builder.setNeutralButton(R.string.turn_off_double_tap) { _, _ ->
                store.gestureDoubleTap = Gesture.NONE
                toast(getString(R.string.double_tap_turned_off))
            }
        }
        dialog = builder.show()
    }

    /** The plugin is there but too old for this (the power menu came in 1.2). */
    private fun showPluginOutdated(action: LauncherAction) {
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this, DIALOG_THEME)
            .setTitle(action.labelRes)
            .setMessage(getString(R.string.plugin_outdated, LockPlugin.PLUGIN_NAME, LockPlugin.POWER_MENU_SINCE_NAME))
            .setPositiveButton(R.string.get_plugin) { _, _ ->
                startSafely(Intent(Intent.ACTION_VIEW, Uri.parse(LockPlugin.DOWNLOAD_URL)))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /** The plugin is installed but its accessibility service isn't switched on yet. */
    private fun showLockSetup() {
        dialog?.dismiss()
        val name = LockPlugin.PLUGIN_NAME
        dialog = AlertDialog.Builder(this, DIALOG_THEME)
            .setTitle(getString(R.string.lock_setup_title, name))
            .setMessage(getString(R.string.lock_setup_message, name))
            .setPositiveButton(R.string.open_settings) { _, _ ->
                startSafely(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            .setNeutralButton(R.string.plugin_info) { _, _ ->
                startSafely(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", LockPlugin.PACKAGE, null)),
                )
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    /**
     * Pulls down the notification shade (or straight to quick settings). There's no public API
     * for this, so it's the same reflection call other launchers use (needs EXPAND_STATUS_BAR).
     */
    private fun expandStatusBar(quickSettings: Boolean) {
        try {
            val service = getSystemService("statusbar")
            Class.forName("android.app.StatusBarManager")
                .getMethod(if (quickSettings) "expandSettingsPanel" else "expandNotificationsPanel")
                .invoke(service)
        } catch (e: Exception) {
            toast(getString(R.string.cant_open_shade))
        }
    }

    private fun startSafely(intent: Intent) {
        try {
            startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: RuntimeException) {
            toast(getString(R.string.nothing_can_open))
        }
    }

    private fun startForResult(intent: Intent, requestCode: Int) {
        try {
            startActivityForResult(intent, requestCode)
        } catch (e: RuntimeException) {
            toast(getString(R.string.nothing_can_open))
        }
    }

    private fun uninstall(app: AppEntry) =
        startSafely(Intent(Intent.ACTION_DELETE, Uri.fromParts("package", app.component.packageName, null)))

    /** Something didn't work: says so, and offers the way out right there. */
    private fun problem(message: String, button: Int, action: () -> Unit) {
        dialog?.dismiss()
        dialog = AlertDialog.Builder(this, DIALOG_THEME)
            .setMessage(message)
            .setPositiveButton(button) { _, _ -> action() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // ---------------------------------------------------------------- menus

    /** A list menu. With [back], a "← Back" item comes first and the back gesture goes there too. */
    private fun showMenu(title: String, items: List<MenuItem>, back: (() -> Unit)? = null, note: String? = null) {
        dialog?.dismiss()
        val iconic = items.any { it.icon != null || it.glyph != 0 }
        val backItem = when {
            back == null -> null
            iconic -> MenuItem(getString(R.string.back), glyph = R.drawable.ms_arrow_back) { back() }
            else -> MenuItem("← " + getString(R.string.back)) { back() }
        }
        val all = if (backItem != null) listOf(backItem) + items else items
        val builder = AlertDialog.Builder(this, DIALOG_THEME).setTitle(title)
        if (iconic) {
            // Same rows as a plain menu, plus icons; items without one get a blank so the text lines up.
            val ctx = builder.context
            val iconPx = dp(24)
            val adapter = object : BaseAdapter() {
                override fun getCount() = all.size
                override fun getItem(position: Int): Any = all[position].label // the row's text, as in a plain menu
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                    val tv = convertView as? TextView
                        ?: layoutInflater.cloneInContext(ctx).inflate(android.R.layout.select_dialog_item, parent, false) as TextView
                    val item = all[position]
                    tv.text = item.label
                    val icon = item.icon
                        ?: item.glyph.takeIf { it != 0 }?.let { res ->
                            getDrawable(res)?.mutate()?.apply { setTint(tv.currentTextColor) }
                        }
                        ?: ColorDrawable(Color.TRANSPARENT)
                    icon.setBounds(0, 0, iconPx, iconPx)
                    tv.compoundDrawablePadding = dp(16)
                    tv.setCompoundDrawablesRelative(icon, null, null, null)
                    return tv
                }
            }
            // The note above the rows is counted as one of them.
            builder.setAdapter(adapter) { _, which -> all.getOrNull(if (note == null) which else which - 1)?.action?.invoke() }
        } else {
            builder.setItems(all.map { it.label as CharSequence }.toTypedArray()) { _, which -> all[which].action() }
        }
        val d = builder.create()
        if (note != null && iconic) {
            // Above the rows and scrolling along with them; a dialog has room for a message or a list, not for both.
            d.listView.addHeaderView(
                TextView(builder.context).apply {
                    setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Small)
                    setPadding(dp(24), dp(4), dp(24), dp(12))
                    text = note
                },
                note, false,
            )
        }
        d.show()
        backGoesTo(d, back)
        dialog = d
    }

    /**
     * The phone's back gesture on a dialog goes one step up instead of closing everything
     * (tapping outside still closes it all).
     */
    private fun backGoesTo(d: AlertDialog, back: (() -> Unit)?) {
        if (back == null) return
        d.onBackInvokedDispatcher.registerOnBackInvokedCallback(OnBackInvokedDispatcher.PRIORITY_DEFAULT) {
            d.dismiss()
            back()
        }
    }

    internal fun showHomeMenu() {
        val items = mutableListOf<MenuItem>()
        // If no gesture, home item or bottom bar icon opens the app list, this one always does.
        if (!appListReachable()) items += MenuItem(getString(R.string.action_app_list), glyph = R.drawable.ms_apps) { openDrawer() }
        items += MenuItem(getString(R.string.wallpaper), glyph = R.drawable.ms_wallpaper) { showWallpaperMenu() }
        items += MenuItem(getString(R.string.launcher_actions), glyph = R.drawable.ms_bolt) { showLauncherActions() }
        items += MenuItem(getString(R.string.mon_title), glyph = R.drawable.ms_monitoring) { showMonitor() }
        items += MenuItem(getString(R.string.bat_title), glyph = R.drawable.ms_battery_full) { showBattery() }
        items += MenuItem(getString(R.string.launcher_settings), glyph = R.drawable.ms_tune) { showLauncherSettings() }
        items += MenuItem(getString(R.string.android_settings), glyph = R.drawable.ms_settings) { startSafely(Intent(Settings.ACTION_SETTINGS)) }
        showMenu(getString(R.string.app_name), items)
    }

    private fun appListReachable(): Boolean {
        val appList = Gesture.of(LauncherAction.APP_LIST)
        val key = LauncherAction.APP_LIST.key
        return listOf(
            store.gestureUp, store.gestureDown, store.gestureLeft, store.gestureRight,
            store.gestureDoubleTap, store.gestureClockTap, store.gestureDateTap,
        )
            .any { it == appList } ||
            key in store.favourites ||
            (store.dockOn && key in store.dock)
    }

    /** The launcher actions, each one addable to home or the bottom bar. */
    internal fun showLauncherActions() {
        showMenu(
            getString(R.string.launcher_actions_title),
            actionEntries.map { entry -> MenuItem(entry.originalLabel, glyph = entry.action?.glyphRes ?: 0) { showActionPlaces(entry) } },
            back = ::showHomeMenu,
        )
    }

    private fun showActionPlaces(entry: AppEntry) {
        val key = entry.key
        val items = mutableListOf<MenuItem>()
        // Same path as a gesture: plugin actions check for the plugin (installed, new enough, switched on).
        entry.action?.let { action -> items += MenuItem(getString(R.string.action_run), glyph = R.drawable.ms_play_arrow) { perform(action) } }
        items += if (store.isFavourite(key)) {
            MenuItem(getString(R.string.remove_from_home), glyph = R.drawable.ms_do_not_disturb_on) {
                store.removeFavourite(key)
                renderHome()
                showActionPlaces(entry)
            }
        } else {
            MenuItem(getString(R.string.add_to_home), glyph = R.drawable.ms_add_circle) {
                store.addFavourite(key)
                renderHome()
                toast(getString(R.string.added_to_home))
            }
        }
        items += if (store.isInDock(key)) {
            MenuItem(getString(R.string.remove_from_dock), glyph = R.drawable.ms_do_not_disturb_on) {
                store.removeFromDock(key)
                renderDock()
                renderHome()
                showActionPlaces(entry)
            }
        } else {
            MenuItem(getString(R.string.add_to_dock), glyph = R.drawable.ms_add_circle) {
                if (store.addToDock(key)) {
                    store.dockOn = true
                    renderDock()
                    renderHome()
                    toast(getString(R.string.added_to_dock))
                } else {
                    toast(getString(R.string.dock_full, Store.MAX_DOCK.toString()))
                }
            }
        }
        showMenu(entry.originalLabel, items, back = ::showLauncherActions)
    }

    internal fun showAppMenu(app: AppEntry, place: Place) {
        val items = mutableListOf<MenuItem>()
        items += shortcutItems(app)
        items += MenuItem(getString(R.string.rename), glyph = R.drawable.ms_edit) { showRename(app, place) }
        items += MenuItem(getString(R.string.menu_icon), glyph = R.drawable.ms_image) { showIconChoice(app, place) }
        if (place == Place.HOME) {
            items += MenuItem(getString(R.string.move_up), glyph = R.drawable.ms_arrow_upward) {
                store.moveFavourite(app.key, -1, visibleKeys(store.favourites))
                renderHome()
            }
            items += MenuItem(getString(R.string.move_down), glyph = R.drawable.ms_arrow_downward) {
                store.moveFavourite(app.key, 1, visibleKeys(store.favourites))
                renderHome()
            }
        }
        if (store.isFavourite(app.key)) {
            items += MenuItem(getString(R.string.remove_from_home), glyph = R.drawable.ms_do_not_disturb_on) {
                store.removeFavourite(app.key)
                renderHome()
            }
        } else {
            items += MenuItem(getString(R.string.add_to_home), glyph = R.drawable.ms_add_circle) {
                store.addFavourite(app.key)
                renderHome()
                toast(getString(R.string.added_to_home))
            }
        }
        if (place == Place.DOCK) {
            items += MenuItem(getString(R.string.move_left), glyph = R.drawable.ms_arrow_back) {
                store.moveInDock(app.key, -1, visibleKeys(store.dock))
                renderDock()
            }
            items += MenuItem(getString(R.string.move_right), glyph = R.drawable.ms_arrow_forward) {
                store.moveInDock(app.key, 1, visibleKeys(store.dock))
                renderDock()
            }
        }
        if (store.isInDock(app.key)) {
            items += MenuItem(getString(R.string.remove_from_dock), glyph = R.drawable.ms_do_not_disturb_on) {
                store.removeFromDock(app.key)
                renderDock()
                renderHome()
            }
        } else {
            items += MenuItem(getString(R.string.add_to_dock), glyph = R.drawable.ms_add_circle) {
                if (store.addToDock(app.key)) {
                    store.dockOn = true // adding an app means you want to see the bar
                    renderDock()
                    renderHome()
                    toast(getString(R.string.added_to_dock))
                } else {
                    toast(getString(R.string.dock_full, Store.MAX_DOCK.toString()))
                }
            }
        }
        if (app.action == null) {
            items += MenuItem(getString(R.string.app_info), glyph = R.drawable.ms_info) {
                try {
                    launcherApps.startAppDetailsActivity(app.component, app.user, null, null)
                } catch (e: RuntimeException) {
                    toast(getString(R.string.cant_open_app_info))
                }
            }
        }
        if (app.action == null) {
            items += if (store.isHidden(app.key)) {
                MenuItem(getString(R.string.unhide_app), glyph = R.drawable.ms_visibility) {
                    store.setHidden(app.key, false)
                    applyFilter()
                }
            } else {
                MenuItem(getString(R.string.hide_app), glyph = R.drawable.ms_visibility_off) {
                    store.setHidden(app.key, true)
                    applyFilter()
                    toast(getString(R.string.app_hidden))
                }
            }
        }
        if (!app.isSystem) items += MenuItem(getString(R.string.uninstall), glyph = R.drawable.ms_delete) { uninstall(app) }
        showMenu(displayLabel(app), items)
    }

    private fun showRename(app: AppEntry, place: Place) {
        dialog?.dismiss()
        val builder = AlertDialog.Builder(this, DIALOG_THEME)
        val input = EditText(builder.context).apply {
            setText(displayLabel(app))
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_DONE
            setSelection(length())
        }
        val box = FrameLayout(builder.context).apply {
            setPadding(dp(24), dp(8), dp(24), 0)
            addView(input)
        }
        val d = builder
            .setTitle(R.string.rename)
            .setMessage(getString(R.string.original_name, app.originalLabel))
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ -> saveName(app, input.text.toString()) }
            .setNeutralButton(R.string.use_original) { _, _ -> saveName(app, null) }
            .setNegativeButton(R.string.back) { _, _ -> showAppMenu(app, place) }
            .create()
        input.setOnEditorActionListener { _, _, _ ->
            saveName(app, input.text.toString())
            d.dismiss()
            true
        }
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog = d
        d.show()
        backGoesTo(d) { showAppMenu(app, place) }
        input.requestFocus()
    }

    private fun saveName(app: AppEntry, name: String?) {
        val clean = name?.trim()
        store.setName(app.key, if (clean.isNullOrEmpty() || clean == app.originalLabel) null else clean)
        onAppsChanged()
    }

    internal fun showWallpaperMenu() {
        val both = WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
        showMenu(
            getString(R.string.wallpaper),
            listOf(
                MenuItem(getString(R.string.wp_library_item, wallpapers.list().size.toString()), glyph = R.drawable.ms_photo_library) {
                    showWallpaperLibrary()
                },
                MenuItem(getString(R.string.wallpaper_home), glyph = R.drawable.ms_home) { pickWallpaper(WallpaperManager.FLAG_SYSTEM) },
                MenuItem(getString(R.string.wallpaper_lock), glyph = R.drawable.ms_lock) { pickWallpaper(WallpaperManager.FLAG_LOCK) },
                MenuItem(getString(R.string.wallpaper_both), glyph = R.drawable.ms_wallpaper) { pickWallpaper(both) },
                MenuItem(getString(R.string.wp_rescue), glyph = R.drawable.ms_history) { rescueWallpapers() },
                MenuItem(getString(R.string.wallpaper_system), glyph = R.drawable.ms_open_in_new) {
                    startSafely(Intent.createChooser(Intent(Intent.ACTION_SET_WALLPAPER), getString(R.string.wallpaper)))
                },
            ),
            back = ::showHomeMenu,
        )
    }

    internal fun showLauncherSettings() {
        val version = try {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0)).versionName
        } catch (e: Exception) {
            null
        } ?: "?"
        showMenu(
            "${getString(R.string.app_name)} $version",
            listOfNotNull(
                MenuItem(getString(R.string.appearance), glyph = R.drawable.ms_palette) { showAppearance() },
                MenuItem(getString(R.string.setting_quick_scroll, onOff(store.quickScroll)), glyph = R.drawable.ms_sort_by_alpha) {
                    store.quickScroll = !store.quickScroll
                    applyFilter()
                    showLauncherSettings()
                },
                MenuItem(getString(R.string.setting_keyboard, onOff(store.autoKeyboard)), glyph = R.drawable.ms_keyboard) {
                    store.autoKeyboard = !store.autoKeyboard
                    showLauncherSettings()
                },
                MenuItem(getString(R.string.gestures), glyph = R.drawable.ms_swipe) { showGestures() },
                MenuItem(getString(R.string.live_item, onOff(live.on)), glyph = R.drawable.ms_notifications) { showLive(::showLauncherSettings) },
                // Only for those who have a helper to forget.
                if (store.helperUsed || store.monitorUsed) reminderItem() else null,
                MenuItem(getString(R.string.manage_title), glyph = R.drawable.ms_apps) { showManage() },
                MenuItem(getString(R.string.setting_hidden, visibleKeys(store.hidden).size.toString()), glyph = R.drawable.ms_visibility_off) { showHiddenApps() },
                MenuItem(getString(R.string.export_setup), glyph = R.drawable.ms_file_export) { pickExport() },
                MenuItem(getString(R.string.import_setup), glyph = R.drawable.ms_file_open) { pickImport() },
                MenuItem(getString(R.string.send_setup), glyph = R.drawable.ms_devices) { sendSetup() },
                missingApps().size.let { n ->
                    if (n == 0) null else MenuItem(getString(R.string.missing_item, n.toString()), glyph = R.drawable.ms_download) { showMissingApps() }
                },
                MenuItem(getString(R.string.language), glyph = R.drawable.ms_translate) {
                    // Android 13+: every app can have its own language (Settings → Apps → Language)
                    startSafely(Intent(Settings.ACTION_APP_LOCALE_SETTINGS, Uri.fromParts("package", packageName, null)))
                },
                MenuItem(getString(R.string.choose_default_home), glyph = R.drawable.ms_home) { startSafely(Intent(Settings.ACTION_HOME_SETTINGS)) },
                MenuItem(getString(R.string.about), glyph = R.drawable.ms_info) { showAbout() },
            ),
            back = ::showHomeMenu,
        )
    }

    /** After a restart of the phone the helper has to be started again, which is easily forgotten. */
    private fun reminderItem(): MenuItem {
        val on = store.helperReminder && allowed(LiveChannel.REMINDER)
        return MenuItem(getString(R.string.remind_item, onOff(on)), glyph = R.drawable.ms_history) {
            if (on) {
                store.helperReminder = false
                HelperReminder.done(this)
                showLauncherSettings()
            } else if (permitted(LiveChannel.REMINDER)) {
                store.helperReminder = true
                HelperReminder.check(this)
                showLauncherSettings()
            }
        }
    }

    /** The five gestures on the home screen and what each one does. */
    private enum class Slot(val nameRes: Int, val glyph: Int) {
        UP(R.string.swipe_up, R.drawable.ms_swipe_up),
        DOWN(R.string.swipe_down, R.drawable.ms_swipe_down),
        RIGHT(R.string.swipe_right, R.drawable.ms_swipe_right),
        LEFT(R.string.swipe_left, R.drawable.ms_swipe_left),
        DOUBLE_TAP(R.string.double_tap, R.drawable.ms_touch_app),
        CLOCK_TAP(R.string.tap_clock, R.drawable.ms_schedule),
        DATE_TAP(R.string.tap_date, R.drawable.ms_today),
    }

    private fun gestureOf(slot: Slot): String = when (slot) {
        Slot.UP -> store.gestureUp
        Slot.DOWN -> store.gestureDown
        Slot.RIGHT -> store.gestureRight
        Slot.LEFT -> store.gestureLeft
        Slot.DOUBLE_TAP -> store.gestureDoubleTap
        Slot.CLOCK_TAP -> store.gestureClockTap
        Slot.DATE_TAP -> store.gestureDateTap
    }

    private fun setGesture(slot: Slot, value: String) {
        val couldOpenList = appListReachable()
        when (slot) {
            Slot.UP -> store.gestureUp = value
            Slot.DOWN -> store.gestureDown = value
            Slot.RIGHT -> store.gestureRight = value
            Slot.LEFT -> store.gestureLeft = value
            Slot.DOUBLE_TAP -> store.gestureDoubleTap = value
            Slot.CLOCK_TAP -> store.gestureClockTap = value
            Slot.DATE_TAP -> store.gestureDateTap = value
        }
        // Just took away the last way to the app list: say where it went.
        if (couldOpenList && !appListReachable()) toast(getString(R.string.app_list_unreachable))
    }

    private fun describeGesture(value: String): String {
        Gesture.actionOf(value)?.let { return getString(it.labelRes) }
        val key = Gesture.appKeyOf(value) ?: return getString(R.string.gesture_none)
        val name = repo.apps.firstOrNull { it.key == key }?.let { displayLabel(it) } ?: key.substringBefore('/')
        return getString(R.string.gesture_app, name)
    }

    internal fun showGestures() {
        showMenu(
            getString(R.string.gestures_title),
            Slot.values().map { slot ->
                val label = getString(R.string.gesture_item, getString(slot.nameRes), describeGesture(gestureOf(slot)))
                MenuItem(label, glyph = slot.glyph) { showGestureChoice(slot) }
            },
            back = ::showLauncherSettings,
        )
    }

    private fun showGestureChoice(slot: Slot) {
        val current = gestureOf(slot)
        val actions = LauncherAction.values().toList()
        val labels = listOf(getString(R.string.gesture_none), getString(R.string.gesture_open_app)) +
            actions.map { getString(it.labelRes) }
        val checked = when {
            current == Gesture.NONE -> 0
            Gesture.appKeyOf(current) != null -> 1
            else -> 2 + actions.indexOf(Gesture.actionOf(current)).coerceAtLeast(0)
        }
        showChoice(getString(slot.nameRes), labels, checked, back = ::showGestures) { which ->
            when (which) {
                0 -> setGesture(slot, Gesture.NONE)
                1 -> {
                    showAppPicker(getString(slot.nameRes), back = { showGestureChoice(slot) }) { app ->
                        setGesture(slot, Gesture.ofApp(app.key))
                        showGestures()
                    }
                    return@showChoice
                }
                else -> setGesture(slot, Gesture.of(actions[which - 2]))
            }
            showGestures()
        }
    }

    /** All apps with a filter field on top, the same search as the app list. */
    private fun showAppPicker(title: String, back: () -> Unit, onPick: (AppEntry) -> Unit) {
        dialog?.dismiss()
        val builder = AlertDialog.Builder(this, DIALOG_THEME)
        val ctx = builder.context
        var shownItems = indexed
        val adapter = ArrayAdapter(ctx, android.R.layout.simple_list_item_1, shownItems.map { it.label }.toMutableList())
        val filter = EditText(ctx).apply {
            hint = getString(R.string.search_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_FILTER
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            setSingleLine(true)
        }
        val list = ListView(ctx).apply { this.adapter = adapter }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(4), dp(16), 0)
            addView(filter, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(list, LinearLayout.LayoutParams(MATCH, dp(360)))
        }
        filter.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val q = Search.normalize(s.toString()).trim()
                shownItems = if (q.isEmpty()) {
                    indexed
                } else {
                    val tokens = q.split(' ').filter { it.isNotEmpty() }
                    val compact = Search.compact(q)
                    indexed.map { it to it.rank(tokens, compact) }.filter { it.second >= 0 }.sortedBy { it.second }.map { it.first }
                }
                adapter.clear()
                adapter.addAll(shownItems.map { it.label })
            }
        })
        val d = builder
            .setTitle(title)
            .setView(box)
            .setNegativeButton(R.string.back) { _, _ -> back() }
            .create()
        list.setOnItemClickListener { _, _, position, _ ->
            val app = shownItems.getOrNull(position) ?: return@setOnItemClickListener
            d.dismiss()
            onPick(app.app)
        }
        dialog = d
        d.show()
        backGoesTo(d, back)
    }

    // ---------------------------------------------------------------- about, licences, this device

    internal fun showAbout() {
        dialog?.dismiss()
        val info = try {
            packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } catch (e: Exception) {
            null
        }
        val message = getString(R.string.about_tagline) + "\n\n" +
            getString(R.string.about_version, info?.versionName ?: "?", (info?.longVersionCode ?: 0).toString()) + "\n" +
            getString(R.string.about_font)
        val d = AlertDialog.Builder(this, DIALOG_THEME)
            .setTitle(R.string.app_name)
            .setMessage(message)
            .setNeutralButton(R.string.about_device) { _, _ -> showDeviceInfo() }
            .setPositiveButton(R.string.about_licences) { _, _ -> showLicences() }
            .setNegativeButton(R.string.back) { _, _ -> showLauncherSettings() }
            .show()
        backGoesTo(d) { showLauncherSettings() }
        dialog = d
    }

    /** The licences that have to travel with the font, the menu icons and the Shizuku library, and where the app list is from. */
    private fun showLicences() {
        dialog?.dismiss()
        val builder = AlertDialog.Builder(this, DIALOG_THEME)
        val ctx = builder.context
        fun asset(name: String): String? = try {
            assets.open("licences/$name").bufferedReader().use { it.readText() }
        } catch (e: Exception) {
            null
        }
        val text = listOf(
            "Poppins\n\n" + (asset("OFL.txt") ?: getString(R.string.about_font)),
            "Material Symbols (menu icons)\nCopyright Google LLC\nhttps://github.com/google/material-design-icons\n\n" +
                (asset("Apache-2.0.txt") ?: "Apache License 2.0"),
            "Shizuku API\nhttps://github.com/RikkaApps/Shizuku-API\n\n" + (asset("MIT-Shizuku-API.txt") ?: "MIT License"),
            "Universal Android Debloater Next Generation (list of apps)\n" +
                "https://github.com/Universal-Debloater-Alliance/universal-android-debloater-next-generation\n\nGNU General Public License, version 3",
        ).joinToString("\n\n──────────\n\n")
        val body = TextView(ctx).apply {
            setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Small)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setPadding(dp(24), dp(8), dp(24), dp(8))
            this.text = text
        }
        val d = builder
            .setTitle(R.string.about_licences)
            .setView(ScrollView(ctx).apply { addView(body) })
            .setNegativeButton(R.string.back) { _, _ -> showAbout() }
            .show()
        backGoesTo(d) { showAbout() }
        dialog = d
    }

    /**
     * CPU-Z style page about the phone. Filled in the background and refreshed every 2 seconds
     * while it's open (battery, CPU speeds, free memory and uptime change).
     */
    internal fun showDeviceInfo() {
        dialog?.dismiss()
        val builder = AlertDialog.Builder(this, DIALOG_THEME)
        val ctx = builder.context
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), dp(8))
        }
        box.addView(TextView(ctx).apply {
            setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Small)
            text = "…"
        })
        val info = DeviceInfo(this)
        var latest: List<DeviceInfo.Section> = emptyList()
        val values = HashMap<String, TextView>()

        fun render(sections: List<DeviceInfo.Section>) {
            latest = sections
            val keys = sections.flatMap { s -> s.rows.map { "${s.title}|${it.label}" } }
            if (keys.toSet() == values.keys) {
                // Same rows as before: just update the numbers, so the page doesn't jump while you read.
                for (s in sections) for (r in s.rows) values["${s.title}|${r.label}"]?.text = r.value
                return
            }
            box.removeAllViews()
            values.clear()
            for (s in sections) {
                box.addView(TextView(ctx).apply {
                    setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Medium)
                    setTypeface(typeface, Typeface.BOLD)
                    text = s.title
                    setPadding(0, dp(14), 0, dp(4))
                })
                for (r in s.rows) {
                    val line = LinearLayout(ctx).apply {
                        orientation = LinearLayout.HORIZONTAL
                        setPadding(0, dp(3), 0, dp(3))
                    }
                    line.addView(TextView(ctx).apply {
                        setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Small)
                        alpha = 0.7f
                        text = r.label
                        setPadding(0, 0, dp(12), 0)
                    }, LinearLayout.LayoutParams(0, WRAP, 0.38f))
                    val value = TextView(ctx).apply {
                        setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Small)
                        text = r.value
                    }
                    line.addView(value, LinearLayout.LayoutParams(0, WRAP, 0.62f))
                    box.addView(line)
                    values["${s.title}|${r.label}"] = value
                }
            }
        }

        val d = builder
            .setTitle(R.string.di_title)
            .setView(ScrollView(ctx).apply { addView(box) })
            .setPositiveButton(R.string.di_copy, null)
            .setNegativeButton(R.string.back) { _, _ -> showAbout() }
            .create()
        lateinit var tick: Runnable
        tick = Runnable {
            if (!d.isShowing) return@Runnable
            io.execute {
                val sections = try {
                    info.collect()
                } catch (e: Exception) {
                    null
                }
                runOnUiThread {
                    if (!d.isShowing) return@runOnUiThread
                    if (sections != null) render(sections)
                    mainHandler.postDelayed(tick, 2000)
                }
            }
        }
        d.setOnDismissListener { mainHandler.removeCallbacks(tick) }
        dialog = d
        d.show()
        backGoesTo(d) { showAbout() }
        // Copy keeps the page open (Android shows its own "copied" note).
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            if (latest.isEmpty()) return@setOnClickListener
            val text = getString(R.string.di_title) + "\n\n" + info.asText(latest)
            getSystemService(ClipboardManager::class.java)?.setPrimaryClip(ClipData.newPlainText(getString(R.string.di_title), text))
        }
        mainHandler.post(tick)
    }

    private fun onOff(on: Boolean): String = getString(if (on) R.string.state_on else R.string.state_off)

    private fun styleName(mono: Boolean): String = getString(if (mono) R.string.icon_mono else R.string.icon_original)

    /** Everything about how the launcher looks, in one place. Toggles reopen the menu so you can keep going. */
    internal fun showAppearance() {
        val dateNow = currentDatePattern()?.let { Look.sample(it) } ?: getString(R.string.date_hidden)
        val position = getString(if (store.iconRight) R.string.position_right else R.string.position_left)
        showMenu(
            getString(R.string.appearance_title),
            listOfNotNull(
                MenuItem(getString(R.string.look_text_size), glyph = R.drawable.ms_format_size) { showTextSize() },
                MenuItem(getString(R.string.look_text_colour, colourName(store.textColor, R.string.colour_auto)), glyph = R.drawable.ms_format_color_text) {
                    showColourChoice(forText = true)
                },
                MenuItem(getString(R.string.look_icon_colour, colourName(store.iconColor, R.string.colour_same_as_text)), glyph = R.drawable.ms_colorize) {
                    showColourChoice(forText = false)
                },
                MenuItem(getString(R.string.look_clock_format, Look.sample(currentClockPattern())), glyph = R.drawable.ms_schedule) { showClockFormat() },
                MenuItem(getString(R.string.look_date_format, dateNow), glyph = R.drawable.ms_today) { showDateFormat() },
                MenuItem(getString(R.string.look_next_alarm, onOff(store.nextAlarm)), glyph = R.drawable.ms_alarm) {
                    store.nextAlarm = !store.nextAlarm
                    updateNextAlarm()
                    showAppearance()
                },
                MenuItem(getString(R.string.look_alignment, alignName()), glyph = alignGlyph()) {
                    val all = Store.ALIGNMENTS
                    store.homeAlign = all[(all.indexOf(store.homeAlign) + 1) % all.size]
                    applyAlignment()
                    showAppearance()
                },
                // A phone's home screen is always upright, so there it would do nothing.
                if (!isTablet() && !isWide()) null else MenuItem(getString(R.string.look_wide, wideName()), glyph = R.drawable.ms_splitscreen_right) {
                    val all = Store.WIDE_LAYOUTS
                    store.wideLayout = all[(all.indexOf(store.wideLayout) + 1) % all.size]
                    arrange()
                    showAppearance()
                },
                MenuItem(getString(R.string.look_icons_home, onOff(store.iconsHome)), glyph = R.drawable.ms_home) {
                    store.iconsHome = !store.iconsHome
                    renderHome()
                    showAppearance()
                },
                MenuItem(getString(R.string.look_icons_list, onOff(store.iconsList)), glyph = R.drawable.ms_list) {
                    store.iconsList = !store.iconsList
                    fitList()
                    appAdapter.notifyDataSetChanged()
                    showAppearance()
                },
                MenuItem(getString(R.string.look_icon_style, styleName(store.iconMono)), glyph = R.drawable.ms_invert_colors) {
                    store.iconMono = !store.iconMono
                    refreshAll()
                    showAppearance()
                },
                MenuItem(getString(R.string.look_icon_position, position), glyph = R.drawable.ms_swap_horiz) {
                    store.iconRight = !store.iconRight
                    refreshAll()
                    showAppearance()
                },
                MenuItem(getString(R.string.look_dock, onOff(store.dockOn)), glyph = R.drawable.ms_dock_to_bottom) {
                    store.dockOn = !store.dockOn
                    renderDock()
                    renderHome()
                    // Switched on but nothing on it yet: say how apps get there.
                    if (store.dockOn && visibleKeys(store.dock).isEmpty()) toast(getString(R.string.dock_hint))
                    showAppearance()
                },
                MenuItem(getString(R.string.look_dock_style, styleName(store.dockMono)), glyph = R.drawable.ms_invert_colors) {
                    store.dockMono = !store.dockMono
                    renderDock()
                    showAppearance()
                },
            ),
            back = ::showLauncherSettings,
        )
    }

    // ---------------------------------------------------------------- per-app icon

    /** Every version of this app's icon side by side; tap one to use it. */
    internal fun showIconChoice(app: AppEntry, place: Place) {
        dialog?.dismiss()
        val builder = AlertDialog.Builder(this, DIALOG_THEME)
        val ctx = builder.context
        val hasCustom = store.hasCustomIcon(app.key)
        val versions = mutableListOf(Icons.FOLLOW, Icons.ORIGINAL, Icons.MONO)
        if (hasCustom) versions += listOf(Icons.CUSTOM, Icons.CUSTOM_MONO)
        val current = store.iconChoice[app.key]?.takeIf { it in versions } ?: Icons.FOLLOW
        val labels = versions.map {
            getString(
                when (it) {
                    Icons.ORIGINAL -> R.string.icon_original
                    Icons.MONO -> R.string.icon_mono
                    Icons.CUSTOM -> R.string.icon_custom
                    Icons.CUSTOM_MONO -> R.string.icon_custom_mono
                    else -> R.string.icon_follow
                },
            )
        }
        // Monochrome previews are drawn in the dialog's text colour, so they show on light and dark dialogs.
        val previewTint = themeColor(ctx, android.R.attr.textColorPrimary)
        val previewPx = dp(40)

        val adapter = object : BaseAdapter() {
            override fun getCount() = versions.size
            override fun getItem(position: Int) = versions[position]
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val tv = convertView as? TextView ?: TextView(ctx).apply {
                    setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Medium)
                    setPadding(dp(24), dp(10), dp(24), dp(10))
                    compoundDrawablePadding = dp(16)
                    gravity = Gravity.CENTER_VERTICAL
                }
                val v = versions[position]
                tv.text = if (v == current) "${labels[position]}  ✓" else labels[position]
                val shown = if (v == Icons.FOLLOW) globalVersion() else v
                val req = icons.request(app, shown, previewPx, previewTint, 0)
                tv.tag = req.key
                fun show(bmp: Bitmap?) {
                    val d: Drawable = if (bmp != null) BitmapDrawable(resources, bmp) else ColorDrawable(Color.TRANSPARENT)
                    d.setBounds(0, 0, previewPx, previewPx)
                    tv.setCompoundDrawables(d, null, null, null)
                }
                val cached = icons.cached(req)
                show(cached)
                if (cached == null) icons.load(req) { if (tv.tag == req.key) show(it) }
                return tv
            }
        }

        builder.setTitle(displayLabel(app))
            .setAdapter(adapter) { _, which ->
                store.setIconChoice(app.key, versions[which])
                refreshAll()
            }
            .setNeutralButton(R.string.choose_image) { _, _ ->
                pendingIconKey = app.key
                pendingIconPlace = place
                startForResult(Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*"), REQ_ICON)
            }
            .setNegativeButton(R.string.back) { _, _ -> showAppMenu(app, place) }
        if (hasCustom) {
            builder.setPositiveButton(R.string.remove_image) { _, _ ->
                store.removeCustomIcon(app.key)
                icons.clear()
                refreshAll()
            }
        }
        val d = builder.show()
        backGoesTo(d) { showAppMenu(app, place) }
        dialog = d
    }

    /** What "like the other apps" means in lists right now. */
    private fun globalVersion(): String = if (store.iconMono) Icons.MONO else Icons.ORIGINAL

    private fun themeColor(ctx: Context, attr: Int): Int {
        val tv = TypedValue()
        if (!ctx.theme.resolveAttribute(attr, tv, true)) return Color.GRAY
        return if (tv.resourceId != 0) ctx.getColorStateList(tv.resourceId).defaultColor else tv.data
    }

    private fun onIconImagePicked(key: String, uri: Uri) {
        io.execute {
            val png = Icons.importImage(contentResolver, uri)
            if (png != null) store.saveCustomIcon(key, png)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                if (png == null) {
                    toast(getString(R.string.image_failed))
                    return@runOnUiThread
                }
                val app = entriesByKey()[key]
                val mono = app != null && Icons.isMono(icons.versionFor(app, Place.LIST))
                store.setIconChoice(key, if (mono) Icons.CUSTOM_MONO else Icons.CUSTOM)
                icons.clear()
                refreshAll()
                // Straight back to the choices, so the monochrome version of the image is one tap away.
                if (app != null) showIconChoice(app, pendingIconPlace)
            }
        }
    }

    // ---------------------------------------------------------------- look: sizes and formats

    private fun phoneIs24(): Boolean = DateFormat.is24HourFormat(this)

    private fun locale(): Locale = resources.configuration.locales[0] ?: Locale.getDefault()

    private fun currentClockPattern(): String = Look.clockPattern(store.clockStyle, store.clockCustom, phoneIs24())

    private fun currentDatePattern(): String? = Look.datePattern(store.dateStyle, store.dateCustom, locale())

    /** Pushes the stored sizes and formats onto the home screen and the app list (cheap: no icon re-rendering). */
    private fun applyLook() {
        clock.setTextSize(TypedValue.COMPLEX_UNIT_SP, store.clockSize.coerceIn(Look.CLOCK_RANGE))
        // Fixed styles give the same pattern twice; "phone setting" lets TextClock follow the 24-hour switch.
        clock.format24Hour = Look.clockPattern(store.clockStyle, store.clockCustom, true)
        clock.format12Hour = Look.clockPattern(store.clockStyle, store.clockCustom, false)

        val datePattern = currentDatePattern()
        if (datePattern == null) {
            date.visibility = View.GONE
        } else {
            date.format24Hour = datePattern
            date.format12Hour = datePattern
            date.setTextSize(TypedValue.COMPLEX_UNIT_SP, store.dateSize.coerceIn(Look.DATE_RANGE))
            date.visibility = View.VISIBLE
        }

        alarm.setTextSize(TypedValue.COMPLEX_UNIT_SP, store.dateSize.coerceIn(Look.DATE_RANGE) * 0.85f)
        styleAlarmIcon()

        val homeSize = store.homeSize.coerceIn(Look.APP_RANGE)
        val homeIconPx = dp(store.homeIconSize.coerceIn(Look.ICON_RANGE))
        for (i in 0 until favList.childCount) {
            (favList.getChildAt(i) as? TextView)?.let {
                it.setTextSize(TypedValue.COMPLEX_UNIT_SP, homeSize)
                resizeCompoundIcon(it, homeIconPx)
            }
        }
        val dockHeight = dp(store.dockIconSize.coerceIn(Look.ICON_RANGE)) + 2 * dp(DOCK_PAD_DP)
        for (i in 0 until dockBar.childCount) {
            val v = dockBar.getChildAt(i)
            v.layoutParams = (v.layoutParams as LinearLayout.LayoutParams).apply { height = dockHeight }
        }
        fitList()
        appAdapter.notifyDataSetChanged()
    }

    /**
     * One slider per size. The panel sits at the bottom and turns see-through while you drag,
     * so you watch the home screen change behind it; the app list gets a sample line instead.
     */
    internal fun showTextSize() {
        dialog?.dismiss()
        val builder = AlertDialog.Builder(this, DIALOG_THEME)
        val ctx = builder.context
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(4))
        }
        val resets = mutableListOf<() -> Unit>()
        var shown: AlertDialog? = null

        val sampleApp = indexed.firstOrNull()
        val listSample = TextView(ctx).apply {
            setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Medium)
            typeface = fontRegular
            text = sampleApp?.label ?: getString(R.string.app_name)
            setSingleLine(true)
            ellipsize = TextUtils.TruncateAt.END
            gravity = Gravity.CENTER_VERTICAL
            compoundDrawablePadding = dp(14)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, store.listSize)
        }
        val sampleTint = themeColor(ctx, android.R.attr.textColorPrimary)

        fun updateSample() {
            listSample.setTextSize(TypedValue.COMPLEX_UNIT_SP, store.listSize)
            if (sampleApp == null || !store.iconsList) return
            // Rendered once at the largest size, then only scaled while dragging.
            val req = iconRequest(sampleApp.app, Place.LIST, Look.ICON_RANGE.endInclusive, sampleTint, 0)
            val cached = icons.cached(req)
            if (cached != null) {
                setCompoundIcon(listSample, cached, dp(store.listIconSize))
            } else {
                icons.load(req) { if (it != null) setCompoundIcon(listSample, it, dp(store.listIconSize)) }
            }
        }

        fun seeThrough(on: Boolean) {
            shown?.window?.let { w -> w.attributes = w.attributes.apply { alpha = if (on) 0.12f else 1f } }
        }

        fun row(label: String, range: ClosedFloatingPointRange<Float>, default: Float, get: () -> Float, set: (Float) -> Unit) {
            val title = TextView(ctx).apply {
                setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Small)
                setPadding(0, dp(10), 0, 0)
            }
            val bar = SeekBar(ctx).apply {
                min = range.start.roundToInt()
                max = range.endInclusive.roundToInt()
                progress = get().roundToInt().coerceIn(min, max)
            }
            title.text = "$label · ${bar.progress}"
            bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar, value: Int, fromUser: Boolean) {
                    title.text = "$label · $value"
                    set(value.toFloat())
                    applyLook()
                    updateSample()
                }

                override fun onStartTrackingTouch(sb: SeekBar) = seeThrough(true)
                override fun onStopTrackingTouch(sb: SeekBar) = seeThrough(false)
            })
            box.addView(title, LinearLayout.LayoutParams(MATCH, WRAP))
            box.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
            resets += { bar.progress = default.roundToInt() }
        }

        row(getString(R.string.size_clock), Look.CLOCK_RANGE, Store.DEFAULT_CLOCK_SIZE, { store.clockSize }) { store.clockSize = it }
        row(getString(R.string.size_date), Look.DATE_RANGE, Store.DEFAULT_DATE_SIZE, { store.dateSize }) { store.dateSize = it }
        row(getString(R.string.size_home), Look.APP_RANGE, Store.DEFAULT_HOME_SIZE, { store.homeSize }) { store.homeSize = it }
        row(getString(R.string.size_home_icons), Look.ICON_RANGE, Store.DEFAULT_HOME_ICON_SIZE, { store.homeIconSize }) {
            store.homeIconSize = it
        }
        row(getString(R.string.size_dock_icons), Look.ICON_RANGE, Store.DEFAULT_DOCK_ICON_SIZE, { store.dockIconSize }) {
            store.dockIconSize = it
        }
        row(getString(R.string.size_list), Look.APP_RANGE, Store.DEFAULT_LIST_SIZE, { store.listSize }) { store.listSize = it }
        row(getString(R.string.size_list_icons), Look.ICON_RANGE, Store.DEFAULT_LIST_ICON_SIZE, { store.listIconSize }) {
            store.listIconSize = it
        }
        box.addView(listSample, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(4) })
        updateSample()

        val d = builder
            .setTitle(R.string.size_title)
            .setView(ScrollView(ctx).apply { addView(box) })
            .setPositiveButton(R.string.done, null)
            .setNeutralButton(R.string.reset, null)
            .setNegativeButton(R.string.back) { _, _ -> mainHandler.post { showAppearance() } }
            .create()
        shown = d
        d.window?.apply {
            setGravity(Gravity.BOTTOM)
            setDimAmount(0.15f)
        }
        // Icons were only stretched while dragging; render them crisp at the final sizes.
        d.setOnDismissListener { refreshAll() }
        dialog = d
        d.show()
        backGoesTo(d) { showAppearance() }
        // Reset moves the sliders back without closing, so you see the defaults before leaving.
        d.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { resets.forEach { it() } }
    }

    // ---------------------------------------------------------------- colours: choice and picker

    private fun colourName(stored: Int, autoLabel: Int): String = when (stored) {
        Store.AUTO -> getString(autoLabel)
        Color.WHITE -> getString(R.string.colour_white)
        Color.BLACK -> getString(R.string.colour_black)
        else -> hex(stored)
    }

    private fun hex(c: Int): String =
        if (Color.alpha(c) == 255) {
            String.format(Locale.ROOT, "#%06X", c and 0xFFFFFF)
        } else {
            String.format(Locale.ROOT, "#%08X", c)
        }

    internal fun showColourChoice(forText: Boolean) {
        val current = if (forText) store.textColor else store.iconColor
        val autoLabel = if (forText) {
            getString(if (wallpaperWantsDarkText()) R.string.colour_auto_black else R.string.colour_auto_white)
        } else {
            getString(R.string.colour_same_as_text)
        }
        val isCustom = current != Store.AUTO && current != Color.WHITE && current != Color.BLACK
        val labels = listOf(
            autoLabel,
            getString(R.string.colour_white),
            getString(R.string.colour_black),
            if (isCustom) getString(R.string.format_custom_current, hex(current)) else getString(R.string.format_custom),
        )
        val checked = when (current) {
            Store.AUTO -> 0
            Color.WHITE -> 1
            Color.BLACK -> 2
            else -> 3
        }
        fun set(c: Int) {
            if (forText) store.textColor = c else store.iconColor = c
        }
        val title = getString(if (forText) R.string.text_colour_title else R.string.icon_colour_title)
        showChoice(title, labels, checked, back = ::showAppearance) { which ->
            when (which) {
                0 -> set(Store.AUTO)
                1 -> set(Color.WHITE)
                2 -> set(Color.BLACK)
                else -> {
                    val start = if (forText) textColor else iconColor
                    showColourPicker(
                        title,
                        start,
                        back = { showColourChoice(forText) },
                        preview = { c ->
                            set(c)
                            resolveColours()
                            applyColours()
                        },
                        done = { saved ->
                            set(saved ?: current)
                            refreshAll()
                        },
                    )
                    return@showChoice
                }
            }
            refreshAll()
        }
    }

    /**
     * Hue / saturation / brightness sliders plus a hex field, all in sync. The panel sits at the
     * bottom and turns see-through while you drag, so you can judge the colour on your wallpaper.
     * [done] gets the colour, or null when cancelled.
     */
    private fun showColourPicker(title: String, start: Int, back: () -> Unit, preview: (Int) -> Unit, done: (Int?) -> Unit) {
        dialog?.dismiss()
        val builder = AlertDialog.Builder(this, DIALOG_THEME)
        val ctx = builder.context
        val hsv = FloatArray(3)
        var color = start or 0xFF000000.toInt()
        Color.colorToHSV(color, hsv)
        var updating = false
        var shown: AlertDialog? = null
        var finished = false

        val swatch = View(ctx)
        val hexField = EditText(ctx).apply {
            setText(hex(color))
            typeface = Typeface.MONOSPACE
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            setSingleLine(true)
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(4))
        }
        box.addView(swatch, LinearLayout.LayoutParams(MATCH, dp(40)))
        box.addView(hexField, LinearLayout.LayoutParams(MATCH, WRAP))

        val bars = mutableListOf<SeekBar>()
        fun seeThrough(on: Boolean) {
            shown?.window?.let { w -> w.attributes = w.attributes.apply { alpha = if (on) 0.12f else 1f } }
        }
        fun show(fromHex: Boolean) {
            swatch.background = GradientDrawable().apply {
                setColor(color)
                cornerRadius = dp(8).toFloat()
                setStroke(dp(1), Color.GRAY)
            }
            updating = true
            if (!fromHex) hexField.setText(hex(color))
            if (bars.size == 3) {
                bars[0].progress = hsv[0].roundToInt()
                bars[1].progress = (hsv[1] * 100).roundToInt()
                bars[2].progress = (hsv[2] * 100).roundToInt()
            }
            updating = false
            preview(color)
        }
        listOf(R.string.hue to 359, R.string.saturation to 100, R.string.brightness to 100).forEachIndexed { i, (label, maxValue) ->
            box.addView(TextView(ctx).apply {
                setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Small)
                text = getString(label)
                setPadding(0, dp(10), 0, 0)
            })
            val bar = SeekBar(ctx).apply {
                max = maxValue
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: SeekBar, value: Int, fromUser: Boolean) {
                        if (updating || !fromUser) return
                        hsv[i] = if (i == 0) value.toFloat() else value / 100f
                        color = Color.HSVToColor(hsv)
                        show(fromHex = false)
                    }

                    override fun onStartTrackingTouch(sb: SeekBar) = seeThrough(true)
                    override fun onStopTrackingTouch(sb: SeekBar) = seeThrough(false)
                })
            }
            bars += bar
            box.addView(bar, LinearLayout.LayoutParams(MATCH, WRAP))
        }
        hexField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (updating) return
                val c = parseHex(s.toString()) ?: return
                color = c
                Color.colorToHSV(c, hsv)
                show(fromHex = true)
            }
        })

        val d = builder
            .setTitle(title)
            .setView(ScrollView(ctx).apply { addView(box) })
            .setPositiveButton(R.string.save) { _, _ ->
                finished = true
                done(color)
            }
            // Back drops the colour (the dismiss listener restores the old one) and returns to the list.
            .setNegativeButton(R.string.back) { _, _ -> mainHandler.post(back) }
            .create()
        shown = d
        d.setOnDismissListener { if (!finished) done(null) }
        d.window?.apply {
            setGravity(Gravity.BOTTOM)
            setDimAmount(0.15f)
        }
        dialog = d
        d.show()
        backGoesTo(d, back)
        show(fromHex = false)
    }

    private fun parseHex(s: String): Int? {
        val t = s.trim().removePrefix("#")
        if (t.length != 6 && t.length != 8) return null
        val v = t.toLongOrNull(16) ?: return null
        return (if (t.length == 6) v or 0xFF000000 else v).toInt()
    }

    // ---------------------------------------------------------------- clock and date formats

    internal fun showClockFormat() {
        val styles = Look.CLOCK_STYLES
        val is24 = phoneIs24()
        val labels = styles.map { style ->
            val sample = Look.sample(Look.clockPattern(style, store.clockCustom, is24))
            when (style) {
                Look.CLOCK_SYSTEM -> getString(R.string.clock_system, sample)
                Look.CLOCK_24 -> getString(R.string.clock_24, sample)
                Look.CLOCK_24S -> getString(R.string.clock_24s, sample)
                Look.CLOCK_12 -> getString(R.string.clock_12, sample)
                Look.CLOCK_12A -> getString(R.string.clock_12a, sample)
                else -> if (store.clockCustom.isBlank()) getString(R.string.format_custom) else getString(R.string.format_custom_current, sample)
            }
        }
        val checked = styles.indexOf(store.clockStyle).coerceAtLeast(0)
        showChoice(getString(R.string.clock_format_title), labels, checked, back = ::showAppearance) { which ->
            if (styles[which] == Look.CUSTOM) {
                showCustomPattern(forClock = true)
            } else {
                store.clockStyle = styles[which]
                applyLook()
            }
        }
    }

    internal fun showDateFormat() {
        val styles = Look.DATE_STYLES
        val locale = locale()
        val labels = styles.map { style ->
            val sample = Look.datePattern(style, store.dateCustom, locale)?.let { Look.sample(it) } ?: ""
            when (style) {
                Look.DATE_SHORT -> getString(R.string.format_default, sample)
                Look.DATE_HIDDEN -> getString(R.string.date_hidden)
                Look.CUSTOM -> if (store.dateCustom.isBlank()) getString(R.string.format_custom) else getString(R.string.format_custom_current, sample)
                else -> sample
            }
        }
        val checked = styles.indexOf(store.dateStyle).coerceAtLeast(0)
        showChoice(getString(R.string.date_format_title), labels, checked, back = ::showAppearance) { which ->
            if (styles[which] == Look.CUSTOM) {
                showCustomPattern(forClock = false)
            } else {
                store.dateStyle = styles[which]
                applyLook()
            }
        }
    }

    private fun showChoice(title: String, labels: List<String>, checked: Int, back: () -> Unit, onPick: (Int) -> Unit) {
        dialog?.dismiss()
        val d = AlertDialog.Builder(this, DIALOG_THEME)
            .setTitle(title)
            .setSingleChoiceItems(labels.map { it as CharSequence }.toTypedArray(), checked) { d, which ->
                d.dismiss()
                onPick(which)
            }
            .setNegativeButton(R.string.back) { _, _ -> back() }
            .show()
        backGoesTo(d, back)
        dialog = d
    }

    /** Pattern editor with a live preview. Starts from whatever is on screen now. */
    private fun showCustomPattern(forClock: Boolean) {
        fun backToFormats() = if (forClock) showClockFormat() else showDateFormat()
        dialog?.dismiss()
        val builder = AlertDialog.Builder(this, DIALOG_THEME)
        val ctx = builder.context
        val saved = if (forClock) store.clockCustom else store.dateCustom
        val start = saved.ifBlank {
            if (forClock) currentClockPattern() else currentDatePattern() ?: Look.datePattern(Look.DATE_SHORT, "", locale())!!
        }

        val preview = TextView(ctx).apply {
            setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Large)
            typeface = if (forClock) fontLight else fontRegular
            setTextSize(TypedValue.COMPLEX_UNIT_SP, if (forClock) 40f else 22f)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(4))
        }
        val input = EditText(ctx).apply {
            setText(start)
            typeface = Typeface.MONOSPACE
            // No suggestions or autocorrect: a keyboard "fixing" d MMM into a word would ruin the pattern.
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            setSingleLine(true)
            setSelection(length())
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(4), dp(24), 0)
            addView(preview, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(input, LinearLayout.LayoutParams(MATCH, WRAP))
        }

        fun save() {
            val pattern = input.text.toString().trim()
            if (pattern.isEmpty()) return
            if (forClock) {
                store.clockCustom = pattern
                store.clockStyle = Look.CUSTOM
            } else {
                store.dateCustom = pattern
                store.dateStyle = Look.CUSTOM
            }
            applyLook()
        }

        val d = builder
            .setTitle(R.string.custom_title)
            .setMessage(R.string.custom_help)
            .setView(box)
            .setPositiveButton(R.string.save) { _, _ -> save() }
            .setNegativeButton(R.string.back) { _, _ -> backToFormats() }
            .create()

        fun refresh() {
            val pattern = input.text.toString().trim()
            preview.text = if (pattern.isEmpty()) " " else Look.sample(pattern)
            d.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = pattern.isNotEmpty()
        }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) = refresh()
        })
        input.setOnEditorActionListener { _, _, _ ->
            if (input.text.isNotBlank()) {
                save()
                d.dismiss()
            }
            true
        }
        d.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog = d
        d.show()
        backGoesTo(d) { backToFormats() }
        refresh()
        input.requestFocus()
    }

    // ---------------------------------------------------------------- results: wallpaper, icon image, export, import

    private fun pickWallpaper(which: Int) {
        pendingWallpaperTarget = which
        startForResult(Intent(MediaStore.ACTION_PICK_IMAGES).setType("image/*"), REQ_WALLPAPER)
    }

    /** Several photos at once, straight into the library. */
    private fun pickForLibrary() {
        val intent = Intent(MediaStore.ACTION_PICK_IMAGES)
            .setType("image/*")
            .putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, MediaStore.getPickImagesMaxLimit().coerceAtMost(50))
        startForResult(intent, REQ_WALLPAPER_ADD)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_WALLPAPER_ADD) {
            if (resultCode == RESULT_OK && data != null) addToLibrary(urisOf(data)) else showWallpaperLibrary()
            return
        }
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) return
        when (requestCode) {
            REQ_WALLPAPER -> setWallpaper(uri, pendingWallpaperTarget)
            REQ_EXPORT -> exportTo(uri)
            REQ_IMPORT -> importFrom(uri)
            REQ_RECORD -> saveRecord(uri)
            REQ_ICON -> pendingIconKey?.let { onIconImagePicked(it, uri) }
        }
    }

    private fun urisOf(data: Intent): List<Uri> {
        val clip = data.clipData
        if (clip != null && clip.itemCount > 0) return (0 until clip.itemCount).mapNotNull { clip.getItemAt(it).uri }
        return listOfNotNull(data.data)
    }

    private fun addToLibrary(uris: List<Uri>) {
        io.execute {
            val added = uris.count { uri ->
                try {
                    contentResolver.openInputStream(uri)?.use { wallpapers.add(it) } != null
                } catch (e: Exception) {
                    false
                }
            }
            runOnUiThread {
                toast(if (added == 0) getString(R.string.wp_not_a_picture) else getString(R.string.wp_added, added.toString()))
                showWallpaperLibrary()
            }
        }
    }

    /** A new photo: a copy goes into the library first, then that copy becomes the wallpaper. */
    private fun setWallpaper(uri: Uri, which: Int) {
        toast(getString(R.string.wallpaper_setting))
        io.execute {
            val file = try {
                contentResolver.openInputStream(uri)?.use { wallpapers.add(it) }
            } catch (e: Exception) {
                null
            }
            val ok = file != null && applyWallpaper(file, which)
            runOnUiThread { toast(getString(if (ok) R.string.wallpaper_set else R.string.wallpaper_failed)) }
        }
    }

    private fun setWallpaperFromLibrary(file: File, which: Int) {
        toast(getString(R.string.wallpaper_setting))
        io.execute {
            val ok = applyWallpaper(file, which)
            runOnUiThread { toast(getString(if (ok) R.string.wallpaper_set else R.string.wallpaper_failed)) }
        }
    }

    /** Runs on [io]. Sets [file] and notes where it went, so the library can mark it. */
    private fun applyWallpaper(file: File, which: Int): Boolean {
        val wm = WallpaperManager.getInstance(this)
        val lockBefore = shownOnLock()
        val lockIdBefore = wallpaperId(WallpaperManager.FLAG_LOCK)
        try {
            FileInputStream(file).use { wm.setStream(it, null, true, which) }
        } catch (e: Exception) {
            return false
        }
        if (which and WallpaperManager.FLAG_SYSTEM != 0) {
            store.wallpaperHome = file.name
            store.wallpaperHomeId = wallpaperId(WallpaperManager.FLAG_SYSTEM) ?: Store.NO_ID
        }
        if (which and WallpaperManager.FLAG_LOCK != 0) {
            store.wallpaperLock = file.name
            store.wallpaperLockId = wallpaperId(WallpaperManager.FLAG_LOCK) ?: Store.NO_ID
        } else if (lockBefore != null) {
            // Home changed while the lock screen was showing the same picture: Android gives the lock
            // screen its own copy of the old one, under a new id. It's still our picture.
            val lockIdNow = wallpaperId(WallpaperManager.FLAG_LOCK)
            if (lockIdNow != null && lockIdNow >= 0 && lockIdNow != lockIdBefore) {
                store.wallpaperLock = lockBefore
                store.wallpaperLockId = lockIdNow
            }
        }
        return true
    }

    /** Android's id for the current home or lock wallpaper; null if it won't say. */
    private fun wallpaperId(which: Int): Int? = try {
        WallpaperManager.getInstance(this).getWallpaperId(which)
    } catch (e: Exception) {
        null
    }

    /** The library file on the home screen now, if it's still the one we set. */
    private fun shownOnHome(): String? {
        val name = store.wallpaperHome.takeIf { it.isNotEmpty() } ?: return null
        val id = wallpaperId(WallpaperManager.FLAG_SYSTEM) ?: return name
        return name.takeIf { id == store.wallpaperHomeId }
    }

    /** The same for the lock screen (which may simply show the home picture). */
    private fun shownOnLock(): String? {
        val id = wallpaperId(WallpaperManager.FLAG_LOCK) ?: return store.wallpaperLock.takeIf { it.isNotEmpty() }
        if (id < 0) return shownOnHome()
        return store.wallpaperLock.takeIf { it.isNotEmpty() && id == store.wallpaperLockId }
    }

    // ---------------------------------------------------------------- wallpaper library

    internal fun showWallpaperLibrary() {
        dialog?.dismiss()
        val files = wallpapers.list()
        val builder = AlertDialog.Builder(this, DIALOG_THEME).setTitle(R.string.wp_library_title)
        val ctx = builder.context
        if (files.isEmpty()) {
            builder.setMessage(R.string.wp_empty)
        } else {
            val (outW, outH) = screenOutputSize()
            val ratio = outH.toFloat() / outW
            val onHome = shownOnHome()
            val onLock = shownOnLock()
            val thumbPx = dp(110)
            val grid = GridView(ctx).apply {
                numColumns = 3
                stretchMode = GridView.STRETCH_COLUMN_WIDTH
                horizontalSpacing = dp(8)
                verticalSpacing = dp(8)
                setPadding(dp(16), dp(8), dp(16), dp(8))
                clipToPadding = false
                adapter = object : BaseAdapter() {
                    override fun getCount() = files.size
                    override fun getItem(position: Int) = files[position]
                    override fun getItemId(position: Int) = position.toLong()
                    override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                        val cell = convertView as? FrameLayout ?: thumbnailCell(ctx, ratio)
                        val image = cell.getChildAt(0) as ImageView
                        val badge = cell.getChildAt(1) as TextView
                        val file = files[position]
                        val marks = listOfNotNull(
                            getString(R.string.wp_on_home).takeIf { file.name == onHome },
                            getString(R.string.wp_on_lock).takeIf { file.name == onLock },
                        )
                        badge.text = marks.joinToString(" · ")
                        badge.visibility = if (marks.isEmpty()) View.GONE else View.VISIBLE
                        cell.contentDescription = marks.joinToString(", ").ifEmpty { file.name }
                        image.tag = file.name
                        val cached = thumbnails.get(file.name)
                        image.setImageBitmap(cached)
                        if (cached == null && thumbnailsLoading.add(file.name)) {
                            io.execute {
                                val bmp = WallpaperLibrary.decode(file, thumbPx * 2)
                                runOnUiThread {
                                    thumbnailsLoading.remove(file.name)
                                    if (bmp != null) {
                                        thumbnails.put(file.name, bmp)
                                        if (image.tag == file.name) image.setImageBitmap(bmp)
                                    }
                                }
                            }
                        }
                        return cell
                    }
                }
                setOnItemClickListener { _, _, position, _ -> showWallpaperItem(files[position]) }
            }
            val height = (resources.displayMetrics.heightPixels * 0.6f).roundToInt()
            builder.setView(FrameLayout(ctx).apply { addView(grid, FrameLayout.LayoutParams(MATCH, height)) })
        }
        builder.setPositiveButton(R.string.wp_add) { _, _ -> pickForLibrary() }
        builder.setNegativeButton(R.string.back) { _, _ -> showWallpaperMenu() }
        if (files.isNotEmpty()) builder.setNeutralButton(R.string.wp_export_all, null)
        val d = builder.show()
        // Saving everything shouldn't close the library.
        d.getButton(AlertDialog.BUTTON_NEUTRAL)?.setOnClickListener { exportWallpapers(files) }
        backGoesTo(d, ::showWallpaperMenu)
        dialog = d
    }

    private fun thumbnailCell(ctx: Context, ratio: Float): FrameLayout {
        val corner = dp(10).toFloat()
        val image = AspectImageView(ctx, ratio).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = GradientDrawable().apply {
                setColor(0x33808080)
                cornerRadius = corner
            }
            clipToOutline = true
        }
        val badge = TextView(ctx).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(Color.WHITE)
            setPadding(dp(8), dp(2), dp(8), dp(2))
            background = GradientDrawable().apply {
                setColor(0xB3000000.toInt())
                cornerRadius = dp(8).toFloat()
            }
        }
        return FrameLayout(ctx).apply {
            addView(image, FrameLayout.LayoutParams(MATCH, WRAP))
            addView(badge, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply {
                bottomMargin = dp(6)
            })
        }
    }

    private fun showWallpaperItem(file: File) {
        val both = WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
        val when_ = DateFormat.getMediumDateFormat(this).format(file.lastModified()) + ", " +
            DateFormat.getTimeFormat(this).format(file.lastModified())
        val title = wallpapers.size(file)?.let { (w, h) -> "$w × $h · $when_" } ?: when_
        showMenu(
            title,
            listOf(
                MenuItem(getString(R.string.wp_set_home), glyph = R.drawable.ms_home) { setWallpaperFromLibrary(file, WallpaperManager.FLAG_SYSTEM) },
                MenuItem(getString(R.string.wp_set_lock), glyph = R.drawable.ms_lock) { setWallpaperFromLibrary(file, WallpaperManager.FLAG_LOCK) },
                MenuItem(getString(R.string.wp_set_both), glyph = R.drawable.ms_wallpaper) { setWallpaperFromLibrary(file, both) },
                MenuItem(getString(R.string.wp_edit), glyph = R.drawable.ms_crop) { openWallpaperEditor(file) },
                MenuItem(getString(R.string.wp_export), glyph = R.drawable.ms_download) { exportWallpapers(listOf(file)) },
                MenuItem(getString(R.string.wp_remove), glyph = R.drawable.ms_delete) { confirmRemoveWallpaper(file) },
            ),
            back = ::showWallpaperLibrary,
        )
    }

    private fun confirmRemoveWallpaper(file: File) {
        dialog?.dismiss()
        val d = AlertDialog.Builder(this, DIALOG_THEME)
            .setTitle(R.string.wp_remove)
            .setMessage(R.string.wp_remove_confirm)
            .setPositiveButton(R.string.wp_remove_button) { _, _ ->
                wallpapers.remove(file)
                thumbnails.remove(file.name)
                showWallpaperLibrary()
            }
            .setNegativeButton(R.string.back) { _, _ -> showWallpaperItem(file) }
            .show()
        backGoesTo(d) { showWallpaperItem(file) }
        dialog = d
    }

    private fun exportWallpapers(files: List<File>) {
        val folder = getString(R.string.app_name)
        io.execute {
            val saved = files.count { wallpapers.export(it, folder) }
            runOnUiThread {
                toast(
                    if (saved == 0) getString(R.string.wp_export_failed)
                    else getString(R.string.wp_exported, saved.toString(), "Pictures/$folder"),
                )
            }
        }
    }

    /**
     * Android 14+ shows an app the real wallpaper only if it has "All files access". So: ask for it
     * once, copy home and lock, and suggest switching it off again.
     */
    internal fun rescueWallpapers() {
        if (hasAllFilesAccess() && hasPhotoAccess()) {
            doRescue()
            return
        }
        dialog?.dismiss()
        val d = AlertDialog.Builder(this, DIALOG_THEME)
            .setTitle(R.string.wp_rescue)
            .setMessage(getString(R.string.wp_rescue_explain, getString(R.string.app_name)))
            .setPositiveButton(R.string.wp_continue) { _, _ -> continueRescue() }
            .setNegativeButton(R.string.back) { _, _ -> showWallpaperMenu() }
            .show()
        backGoesTo(d, ::showWallpaperMenu)
        dialog = d
    }

    /**
     * Android wants two things before it hands over the wallpaper: "All files access" (a switch in
     * Settings) and photo access (its usual permission dialog). One after the other, then copy.
     */
    private fun continueRescue() {
        when {
            !hasAllFilesAccess() -> {
                rescuePending = true
                openAllFilesAccess()
            }
            !hasPhotoAccess() -> requestPermissions(arrayOf(Manifest.permission.READ_MEDIA_IMAGES), REQ_PERM_PHOTOS)
            else -> doRescue()
        }
    }

    private fun hasPhotoAccess(): Boolean =
        checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERM_NOTIFY) {
            if (notePending?.let(::allowed) != false) notePermitted() else notificationsBlocked()
            return
        }
        if (requestCode != REQ_PERM_PHOTOS) return
        if (hasPhotoAccess()) doRescue() else problem(getString(R.string.wp_photos_denied), R.string.open_settings) {
            // Android asks only so many times, its settings always work. Coming back continues from there.
            rescuePending = true
            openAppSettings()
        }
    }

    internal fun hasAllFilesAccess(): Boolean = try {
        Environment.isExternalStorageManager()
    } catch (e: RuntimeException) {
        false
    }

    private fun openAppSettings() =
        startSafely(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))

    private fun openAllFilesAccess() {
        startSafely(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", packageName, null)))
    }

    private fun doRescue() {
        toast(getString(R.string.wp_rescuing))
        io.execute {
            val wm = WallpaperManager.getInstance(this)
            val got = try {
                wallpapers.rescue(wm)
            } catch (e: Throwable) {
                WallpaperLibrary.Rescued(null, null, report = "${e.javaClass.name}: ${e.message}\n" + e.stackTrace.take(8).joinToString("\n"))
            }
            got.home?.let {
                store.wallpaperHome = it.name
                store.wallpaperHomeId = wallpaperId(WallpaperManager.FLAG_SYSTEM) ?: Store.NO_ID
            }
            got.lock?.let {
                store.wallpaperLock = it.name
                store.wallpaperLockId = wallpaperId(WallpaperManager.FLAG_LOCK) ?: Store.NO_ID
            }
            runOnUiThread {
                // Photo access was only for this: give it back. Android does that once the launcher
                // is in the background (and restarts it, which you won't notice).
                try {
                    revokeSelfPermissionOnKill(Manifest.permission.READ_MEDIA_IMAGES)
                } catch (e: Exception) {
                    // the permissions page in App info still works
                }
                showRescueDone(got)
            }
        }
    }

    private fun showRescueDone(got: WallpaperLibrary.Rescued) {
        dialog?.dismiss()
        val count = listOfNotNull(got.home, got.lock).distinct().size
        val message = when {
            count > 0 -> getString(R.string.wp_rescued, count.toString())
            got.live != null -> getString(R.string.wp_rescue_live, got.live)
            else -> getString(R.string.wp_rescue_none)
        }
        val d = AlertDialog.Builder(this, DIALOG_THEME)
            .setTitle(R.string.wp_rescue)
            .setMessage(message + "\n\n" + getString(R.string.wp_revoke_hint))
            .setPositiveButton(R.string.wp_open_settings) { _, _ -> openAllFilesAccess() }
            .setNegativeButton(R.string.wp_not_now) { _, _ -> showWallpaperLibrary() }
            .setNeutralButton(R.string.wp_details) { _, _ -> showRescueDetails(got) }
            .show()
        backGoesTo(d, ::showWallpaperLibrary)
        dialog = d
    }

    /** What Android answered, step by step: for when the rescue didn't go as hoped. */
    private fun showRescueDetails(got: WallpaperLibrary.Rescued) {
        dialog?.dismiss()
        val builder = AlertDialog.Builder(this, DIALOG_THEME)
        val ctx = builder.context
        val body = TextView(ctx).apply {
            setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Small)
            typeface = Typeface.MONOSPACE
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextIsSelectable(true)
            setPadding(dp(24), dp(8), dp(24), dp(8))
            text = got.report
        }
        val d = builder
            .setTitle(R.string.wp_details)
            .setView(ScrollView(ctx).apply { addView(body) })
            .setPositiveButton(R.string.di_copy, null)
            .setNegativeButton(R.string.back) { _, _ -> showRescueDone(got) }
            .show()
        // Copying shouldn't close the page.
        d.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener {
            getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText(getString(R.string.wp_details), got.report))
        }
        backGoesTo(d) { showRescueDone(got) }
        dialog = d
    }

    // ---------------------------------------------------------------- wallpaper editor

    /** The screen's shape and the panel's own resolution, portrait. */
    private fun screenOutputSize(): Pair<Int, Int> {
        val mode = try {
            display?.mode
        } catch (e: RuntimeException) {
            null // not every context will name its display; the window's size has the same shape
        }
        val bounds = windowManager.maximumWindowMetrics.bounds
        val w = mode?.physicalWidth ?: bounds.width()
        val h = mode?.physicalHeight ?: bounds.height()
        return Framing.outputSize(w, h)
    }

    internal fun openWallpaperEditor(file: File) {
        dialog?.dismiss()
        toast(getString(R.string.ed_opening))
        io.execute {
            val picture = WallpaperLibrary.decode(file, maxSide = 4096, maxPixels = 16_000_000L)
            runOnUiThread {
                if (picture == null) {
                    toast(getString(R.string.wp_not_a_picture))
                    showWallpaperItem(file)
                } else if (!isFinishing && !isDestroyed) {
                    showWallpaperEditor(file, picture)
                }
            }
        }
    }

    private fun showWallpaperEditor(file: File, picture: Bitmap) {
        editor?.dismiss()
        val (outW, outH) = screenOutputSize()
        val d = Dialog(this, android.R.style.Theme_DeviceDefault_NoActionBar)
        val ctx = d.context
        val view = WallpaperEditorView(ctx, picture, outW, outH, store.wallpaperBars)
        val hint = TextView(ctx).apply {
            text = getString(R.string.ed_hint)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(0xFFBBBBBB.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(10), dp(16), 0)
        }
        var saving = false
        val tools = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        lateinit var previewTool: TextView
        fun tool(label: Int, glyph: Int, onClick: () -> Unit): TextView = editorButton(ctx, getString(label), glyph) { if (!saving) onClick() }
        tools.addView(tool(R.string.ed_fit, R.drawable.ms_fit_screen) { view.fit() }, LinearLayout.LayoutParams(0, WRAP, 1f))
        tools.addView(tool(R.string.ed_fill, R.drawable.ms_fullscreen) { view.fill() }, LinearLayout.LayoutParams(0, WRAP, 1f))
        tools.addView(tool(R.string.ed_bars, R.drawable.ms_format_color_fill) {
            val before = view.bars
            showColourPicker(
                getString(R.string.ed_bars_title),
                before,
                back = {},
                preview = { c ->
                    view.bars = c
                    view.invalidate()
                },
            ) { c ->
                view.bars = c ?: before
                if (c != null) store.wallpaperBars = c
                view.invalidate()
            }
        }, LinearLayout.LayoutParams(0, WRAP, 1f))
        previewTool = tool(R.string.ed_preview, R.drawable.ms_visibility_off) {
            view.overlay = if (view.overlay == null) homeSnapshot() else null
            setEditorGlyph(previewTool, if (view.overlay == null) R.drawable.ms_visibility_off else R.drawable.ms_visibility)
        }
        tools.addView(previewTool, LinearLayout.LayoutParams(0, WRAP, 1f))

        val actions = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
            setPadding(dp(8), 0, dp(8), dp(8))
        }
        fun save(replace: Boolean) {
            if (saving) return
            saving = true
            toast(getString(R.string.ed_saving))
            val placement = view.placement
            val bars = view.bars
            io.execute {
                val saved = try {
                    val out = Framing.render(picture, placement, outW, outH, bars)
                    wallpapers.addBitmap(out).also { out.recycle() }
                } catch (e: Throwable) {
                    null // includes running out of memory on a huge picture
                }
                if (saved != null && replace && saved != file) {
                    wallpapers.remove(file)
                    thumbnails.remove(file.name)
                    // The picture on screen is still the old one, which is gone from the library now.
                    if (store.wallpaperHome == file.name) store.wallpaperHome = ""
                    if (store.wallpaperLock == file.name) store.wallpaperLock = ""
                }
                runOnUiThread {
                    saving = false
                    if (saved == null) {
                        toast(getString(R.string.ed_save_failed))
                    } else {
                        toast(getString(if (replace) R.string.ed_replaced else R.string.ed_saved))
                        editor = null
                        d.setOnDismissListener(null)
                        d.dismiss()
                        showWallpaperItem(saved)
                    }
                }
            }
        }
        val cancel = textButton(ctx, getString(R.string.cancel)) { d.dismiss() }
        val replace = textButton(ctx, getString(R.string.ed_replace)) {
            if (saving) return@textButton
            AlertDialog.Builder(this, DIALOG_THEME)
                .setMessage(R.string.ed_replace_confirm)
                .setPositiveButton(R.string.ed_replace) { _, _ -> save(replace = true) }
                .setNegativeButton(R.string.back, null)
                .show()
        }
        val saveCopy = textButton(ctx, getString(R.string.ed_save_copy)) { save(replace = false) }
        actions.addView(cancel)
        actions.addView(replace)
        actions.addView(saveCopy)

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(16, 16, 16))
            addView(hint, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(view, LinearLayout.LayoutParams(MATCH, 0, 1f))
            addView(tools, LinearLayout.LayoutParams(MATCH, WRAP))
            addView(actions, LinearLayout.LayoutParams(MATCH, WRAP))
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                insets
            }
        }
        d.setContentView(root)
        d.window?.apply {
            setLayout(MATCH, MATCH)
            setBackgroundDrawable(ColorDrawable(Color.rgb(16, 16, 16)))
        }
        // Cancel or the back gesture: back to the picture's menu.
        d.setOnDismissListener {
            if (editor === d) editor = null
            showWallpaperItem(file)
        }
        editor = d
        d.show()
    }

    private fun editorButton(ctx: Context, label: String, glyph: Int, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setTextColor(Color.WHITE)
            maxLines = 2
            setPadding(dp(4), dp(10), dp(4), dp(10))
            compoundDrawablePadding = dp(4)
            setEditorGlyph(this, glyph)
            background = selectableBackground(ctx, borderless = true)
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun setEditorGlyph(tv: TextView, glyph: Int) {
        val icon = getDrawable(glyph)?.mutate()?.apply { setTint(Color.WHITE) }
        tv.setCompoundDrawablesRelativeWithIntrinsicBounds(null, icon, null, null)
    }

    private fun textButton(ctx: Context, label: String, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            text = label.uppercase(Locale.getDefault())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFF9CC2FF.toInt())
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = selectableBackground(ctx, borderless = false)
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun selectableBackground(ctx: Context, borderless: Boolean): Drawable? {
        val tv = TypedValue()
        val attr = if (borderless) android.R.attr.selectableItemBackgroundBorderless else android.R.attr.selectableItemBackground
        ctx.theme.resolveAttribute(attr, tv, true)
        return if (tv.resourceId != 0) ctx.getDrawable(tv.resourceId) else null
    }

    /** The launcher's own screen (clock, apps, bottom bar) without the wallpaper behind it. */
    private fun homeSnapshot(): Bitmap? = try {
        val content = findViewById<View>(android.R.id.content)
        if (content.width <= 0 || content.height <= 0) {
            null
        } else {
            val k = (1080f / content.width).coerceAtMost(1f)
            Bitmap.createBitmap((content.width * k).roundToInt(), (content.height * k).roundToInt(), Bitmap.Config.ARGB_8888).also {
                val c = android.graphics.Canvas(it)
                c.scale(k, k)
                content.draw(c)
            }
        }
    } catch (e: Exception) {
        null
    }

    private fun pickExport() = startForResult(
        Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/json")
            .putExtra(Intent.EXTRA_TITLE, "fingertip-launcher-setup.json"),
        REQ_EXPORT,
    )

    private fun pickRecord() = startForResult(
        Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("text/csv").putExtra(Intent.EXTRA_TITLE, "fingertip-battery.csv"),
        REQ_RECORD,
    )

    private fun saveRecord(uri: Uri) = BatteryLog.save(this, uri) { ok ->
        if (isDestroyed) return@save
        if (ok) toast(getString(R.string.bat_record_saved)) else problem(getString(R.string.export_failed), R.string.bat_record_save, ::pickRecord)
    }

    private fun pickImport() = startForResult(
        Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*"),
        REQ_IMPORT,
    )

    private fun setupJson(): String {
        learnLabels()
        return store.toJson(repo.apps.map { it.key }, resources.configuration.smallestScreenWidthDp).toString(2)
    }

    /** Through Android's share sheet: Quick Share, Bluetooth, a cloud folder, a messenger... The launcher itself stays offline. */
    internal fun sendSetup() {
        try {
            startActivity(SetupFile.share(this, setupJson(), getString(R.string.send_setup)))
        } catch (e: Exception) {
            problem(getString(R.string.export_failed), R.string.export_setup, ::pickExport)
        }
    }

    private fun exportTo(uri: Uri) {
        val ok = try {
            val out = try {
                contentResolver.openOutputStream(uri, "wt")
            } catch (e: Exception) {
                contentResolver.openOutputStream(uri)
            }
            out!!.use { it.write(setupJson().toByteArray(Charsets.UTF_8)) }
            true
        } catch (e: Exception) {
            false
        }
        if (ok) toast(getString(R.string.export_done)) else problem(getString(R.string.export_failed), R.string.export_setup, ::pickExport)
    }

    /** A setup file was tapped somewhere: in the message that it arrived, in the downloads... */
    private fun opened(intent: Intent) {
        intent.data?.let(::importFrom)
    }

    private fun importFrom(uri: Uri) {
        try {
            val json = JSONObject(contentResolver.openInputStream(uri)!!.use(SetupFile::read))
            store.requireSetup(json)
            showImportChoice(json)
        } catch (e: Exception) {
            importFailed(e)
        }
    }

    private fun importFailed(e: Exception) =
        problem(getString(R.string.import_failed, e.message ?: ""), R.string.import_setup, ::pickImport)

    /** What to take over: the other device may be a tablet, or just used for something else. */
    internal fun showImportChoice(json: JSONObject) {
        dialog?.dismiss()
        val screen = json.optInt("screen")
        // Sizes for a phone look lost on a tablet, so those stay unless you want them.
        val other = screen > 0 && (screen >= TABLET_DP) != isTablet()
        val parts = SetupPart.entries
        val labels = parts.map {
            getString(
                when (it) {
                    SetupPart.APPS -> R.string.part_apps
                    SetupPart.NAMES -> R.string.part_names
                    SetupPart.GESTURES -> R.string.part_gestures
                    SetupPart.LOOK -> R.string.part_look
                    SetupPart.SIZES -> if (other) R.string.part_sizes_other else R.string.part_sizes
                    SetupPart.REST -> R.string.part_rest
                },
            )
        }
        val chosen = BooleanArray(parts.size) { !(other && parts[it] == SetupPart.SIZES) }
        val d = AlertDialog.Builder(this, DIALOG_THEME)
            .setTitle(R.string.import_what)
            .setMultiChoiceItems(labels.toTypedArray<CharSequence>(), chosen) { shown, which, on ->
                chosen[which] = on
                (shown as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = chosen.any { it }
            }
            .setPositiveButton(R.string.import_go) { _, _ -> import(json, parts.filterIndexed { i, _ -> chosen[i] }.toSet()) }
            .setNegativeButton(R.string.cancel, null)
            .show()
        dialog = d
    }

    private fun import(json: JSONObject, parts: Set<SetupPart>) {
        try {
            store.loadJson(json, parts)
        } catch (e: Exception) {
            importFailed(e)
            return
        }
        icons.clear()
        refreshAll()
        updateNextAlarm()
        repo.reload()
        toast(getString(R.string.import_done))
        if (SetupPart.APPS in parts && missingApps().isNotEmpty()) showMissingApps()
    }

    // ---------------------------------------------------------------- apps with a place here that aren't installed

    private fun missingApps(): List<String> {
        if (!repo.loaded) return emptyList()
        val present = entriesByKey().keys
        val packages = repo.apps.mapTo(HashSet()) { it.component.packageName }
        return store.placedKeys().filter { it !in present && Store.packageOf(it) !in packages }.sortedBy { store.labelOf(it).lowercase() }
    }

    /** They keep their places, so installing them is all that's left to do. */
    internal fun showMissingApps() {
        val missing = missingApps()
        if (missing.isEmpty()) {
            showLauncherSettings()
            return
        }
        showMenu(
            getString(R.string.missing_title),
            missing.map { key -> MenuItem(store.labelOf(key), glyph = R.drawable.ms_download) { showMissingApp(key) } },
            back = ::showLauncherSettings,
            note = getString(R.string.missing_text),
        )
    }

    private fun showMissingApp(key: String) {
        val name = Store.packageOf(key) ?: return
        val disabled = try {
            !packageManager.getApplicationInfo(name, PackageManager.ApplicationInfoFlags.of(0)).enabled
        } catch (e: PackageManager.NameNotFoundException) {
            false
        }
        showMenu(
            store.labelOf(key),
            listOf(
                if (disabled) {
                    MenuItem(getString(R.string.missing_disabled), glyph = R.drawable.ms_info) { openAppInfo(name, Process.myUid()) }
                } else {
                    MenuItem(getString(R.string.missing_store), glyph = R.drawable.ms_open_in_new) { openStore(name) }
                },
                MenuItem(getString(R.string.missing_forget), glyph = R.drawable.ms_delete) {
                    store.forget(key)
                    showMissingApps()
                },
            ),
            back = ::showMissingApps,
        )
    }

    /** F-Droid, Google Play and the like all answer to "market:". Without any of them there's still the web. */
    private fun openStore(packageName: String) {
        val store = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$packageName")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        try {
            startActivity(store)
        } catch (e: RuntimeException) {
            startSafely(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$packageName")))
        }
    }

    // ---------------------------------------------------------------- list adapter

    private inner class AppAdapter : BaseAdapter() {
        var items: List<Indexed> = emptyList()
            set(value) {
                field = value
                notifyDataSetChanged()
            }

        /** Names per row, read from left to right like a book. */
        var columns = 1
            set(value) {
                field = value
                notifyDataSetChanged()
            }

        override fun getCount(): Int = (items.size + columns - 1) / columns
        override fun getItem(position: Int): Any = items[position * columns]
        override fun getItemId(position: Int): Long = position.toLong()
        override fun getViewTypeCount() = MAX_LIST_COLUMNS
        override fun getItemViewType(position: Int) = columns - 1

        // In columns the names are what's tapped, not the row.
        override fun areAllItemsEnabled() = columns == 1
        override fun isEnabled(position: Int) = columns == 1

        override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
            if (columns > 1) {
                val row = convertView as? ListRow ?: ListRow(columns)
                row.show(List(columns) { items.getOrNull(position * columns + it) })
                return row
            }
            return (convertView as? TextView ?: makeListText()).also { bind(it, items[position]) }
        }

        fun bind(tv: TextView, item: Indexed) {
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, store.listSize) // no-op unless the size was changed
            colourText(tv)
            tv.text = item.label
            bindTextIcon(tv, item.app, Place.LIST, store.iconsList, store.listIconSize)
        }
    }

    /** Several names side by side. */
    private inner class ListRow(columns: Int) : LinearLayout(this@MainActivity) {
        private var shown: List<Indexed?> = emptyList()

        init {
            layoutParams = AbsListView.LayoutParams(MATCH, WRAP)
            repeat(columns) { i ->
                addView(
                    makeListText().apply {
                        background = selectable()
                        setOnClickListener { view -> shown.getOrNull(i)?.let { launch(it.app, view) } }
                        setOnLongClickListener {
                            shown.getOrNull(i)?.let { showAppMenu(it.app, Place.LIST) }
                            true
                        }
                    },
                    LayoutParams(0, WRAP, 1f),
                )
            }
        }

        fun show(items: List<Indexed?>) {
            shown = items
            items.forEachIndexed { i, item ->
                val tv = getChildAt(i) as TextView
                tv.visibility = if (item == null) View.INVISIBLE else View.VISIBLE
                if (item != null) appAdapter.bind(tv, item)
            }
            light(litLetter)
        }

        fun light(letter: String?) = shown.forEachIndexed { i, item ->
            getChildAt(i).alpha = if (letter == null || item?.letter == letter) 1f else 0.3f
        }
    }

    companion object {
        /** From the live notification: straight to "What's running". */
        const val ACTION_MONITOR = "io.github.eugeniusz_gienek.fingertip.MONITOR"

        /** From the battery notification: straight to the battery screen. */
        const val ACTION_BATTERY = "io.github.eugeniusz_gienek.fingertip.BATTERY"

        const val REQ_WALLPAPER = 1
        const val REQ_EXPORT = 2
        const val REQ_IMPORT = 3
        const val REQ_ICON = 4
        const val REQ_WALLPAPER_ADD = 5
        const val REQ_PERM_PHOTOS = 6
        const val REQ_PERM_NOTIFY = 7
        const val REQ_RECORD = 8

        /** From here on (the shorter side) Android calls it a tablet, or a phone unfolded. */
        const val TABLET_DP = 600
        const val STRIP_WIDTH_DP = 28
        const val DOCK_PAD_DP = 10
        const val MIN_APPS_FOR_STRIP = 15
        const val MAX_LIST_COLUMNS = 3

        /** Room for a name in the app list, in heights of its text. Longer ones end in "…". */
        const val LIST_NAME_EMS = 9
        const val MAX_SHORTCUTS = 5
        val SHADOW_ON_LIGHT_TEXT = 0x88000000.toInt()
        const val SHADOW_ON_DARK_TEXT = 0x66FFFFFF
        val DIALOG_THEME = android.R.style.Theme_DeviceDefault_Dialog_Alert
        val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
