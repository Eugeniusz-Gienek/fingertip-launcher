package io.github.eugeniusz_gienek.fingertip

import android.app.Activity
import android.app.AlarmManager
import android.app.AppOpsManager
import android.app.WallpaperManager
import android.content.ClipData
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.provider.Settings
import android.view.ViewGroup
import android.widget.GridView
import android.widget.TextView
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assume.assumeTrue
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.os.Looper
import android.os.Process
import android.view.View
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog

/** Starts the launcher in a simulated Android and opens every menu and dialog, so crashes show up in CI. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SmokeTest {

    private val fakeApp = AppEntry(
        key = "com.example/.Main",
        component = ComponentName("com.example", "com.example.Main"),
        user = Process.myUserHandle(),
        originalLabel = "Example",
        isSystem = false,
    )

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun start(): MainActivity {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idle()
        return activity
    }

    private fun latest(): AlertDialog = ShadowAlertDialog.getLatestAlertDialog()

    /** Background work (wallpapers, pictures) runs on another thread: keep the main thread going until [done]. */
    private fun waitFor(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (true) {
            idle()
            if (done()) return
            check(System.currentTimeMillis() < end) { "timed out waiting for $what" }
            Thread.sleep(25)
        }
    }

    private fun <T : View> views(root: View, cls: Class<T>): List<T> {
        val out = mutableListOf<T>()
        fun walk(v: View) {
            if (cls.isInstance(v)) out += cls.cast(v)!!
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return out
    }

    private fun solid(color: Int, w: Int = 60, h: Int = 120): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun picture(color: Int, w: Int = 60, h: Int = 120): ByteArray =
        ByteArrayOutputStream().also { solid(color, w, h).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    private fun labels(): List<String> = shadowOf(latest()).items.map { it.toString() }

    private fun clickLabel(activity: MainActivity, res: Int) {
        shadowOf(latest()).clickOnItem(labels().indexOf(activity.getString(res)))
        idle()
    }

    @Test
    fun startsWithDefaults() {
        start()
    }

    @Test
    fun startsWithEverythingSwitchedOn() {
        RuntimeEnvironment.getApplication().getSharedPreferences("fingertip", Context.MODE_PRIVATE).edit()
            .putBoolean("icons_home", true)
            .putBoolean("icons_list", true)
            .putBoolean("icon_mono", true)
            .putBoolean("icon_right", true)
            .putBoolean("dock_mono", true)
            .putInt("text_color", Color.BLACK)
            .putInt("icon_color", 0xFF3366CC.toInt())
            .putString("clock_style", Look.CLOCK_24S)
            .putString("date_style", Look.DATE_HIDDEN)
            .putString("favourites", "[\"com.example/.Main\", \"fingertip:lock\", \"fingertip:applist\"]")
            .putString("dock", "[\"com.example/.Main\", \"fingertip:settings\", \"fingertip:quicksettings\"]")
            .putString("gesture_up", "none")
            .putString("gesture_left", "app:com.example/.Main")
            .commit()
        val activity = start()
        activity.openDrawer()
        idle()
    }

    @Test
    fun menusOpen() {
        val activity = start()
        activity.showLauncherSettings()
        activity.showAppearance()
        activity.showClockFormat()
        activity.showDateFormat()
        for (place in Place.values()) activity.showAppMenu(fakeApp, place)
        activity.showIconChoice(fakeApp, Place.HOME)
        activity.showHomeMenu()
        activity.showLauncherActions()
        activity.showGestures()
        activity.showAbout()
        activity.showDeviceInfo()
        val lock = LauncherAction.LOCK.entry(activity)
        activity.showAppMenu(lock, Place.DOCK)
        activity.showIconChoice(lock, Place.DOCK)
        idle()
    }

    @Test
    fun appearanceTogglesWork() {
        val activity = start()
        // Each toggle reopens the menu, so click through all of them one after another
        // (0 is Back, then Sizes, two colours, two formats; the rest are toggles).
        for (item in 6..13) {
            activity.showAppearance()
            shadowOf(latest()).clickOnItem(item)
            idle()
        }
    }

    @Test
    fun sizePanelOpensAndResets() {
        val activity = start()
        activity.showTextSize()
        idle()
        latest().getButton(AlertDialog.BUTTON_NEUTRAL).performClick()
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
    }

    @Test
    fun colourPickerOpensAndSaves() {
        val activity = start()
        for (forText in listOf(true, false)) {
            activity.showColourChoice(forText)
            shadowOf(latest()).clickOnItem(3) // Custom…
            idle()
            latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            idle()
        }
        activity.showColourChoice(true)
        shadowOf(latest()).clickOnItem(0) // back to automatic
        idle()
    }

    @Test
    fun iconChoiceCanBePicked() {
        val activity = start()
        activity.showIconChoice(fakeApp, Place.HOME)
        shadowOf(latest()).clickOnItem(2) // monochrome
        idle()
    }

    @Test
    fun gesturesCanBeChanged() {
        val activity = start()
        activity.showGestures()
        shadowOf(latest()).clickOnItem(1) // Swipe up (0 is Back)
        idle()
        shadowOf(latest()).clickOnItem(0) // Nothing
        idle()
        assertEquals(Gesture.NONE, Store(activity).gestureUp)

        // Nothing opens the app list now, so the long-press menu offers it.
        activity.showHomeMenu()
        assertEquals(activity.getString(R.string.action_app_list), shadowOf(latest()).items[0].toString())

        // Swipe right → left: a launcher action, then the app picker and back out of it.
        activity.showGestures()
        shadowOf(latest()).clickOnItem(4)
        idle()
        shadowOf(latest()).clickOnItem(2 + LauncherAction.QUICK_SETTINGS.ordinal)
        idle()
        assertEquals(Gesture.of(LauncherAction.QUICK_SETTINGS), Store(activity).gestureLeft)
        activity.showGestures()
        shadowOf(latest()).clickOnItem(4)
        idle()
        shadowOf(latest()).clickOnItem(1) // Open an app…
        idle()
        latest().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
    }

    @Test
    fun everyActionRunsWithoutThePlugin() {
        val activity = start()
        // No lock plugin in the simulated phone: locking must explain, not crash.
        activity.perform(LauncherAction.LOCK)
        idle()
        assertEquals(activity.getString(R.string.action_lock), shadowOf(latest()).title.toString())
        // From a gesture or a home item there's no "turn off double-tap" button...
        assertEquals(View.GONE, latest().getButton(AlertDialog.BUTTON_NEUTRAL).visibility)
        // ...but from a double-tap there is.
        activity.perform(LauncherAction.LOCK, fromDoubleTap = true)
        idle()
        assertEquals(View.VISIBLE, latest().getButton(AlertDialog.BUTTON_NEUTRAL).visibility)

        for (action in LauncherAction.values()) {
            activity.perform(action)
            idle()
        }
    }

    @Test
    fun appShortcutsComeFirst() {
        val activity = start()
        val component = ComponentName(activity.packageName, "${activity.packageName}.Fake")
        val app = AppEntry("${activity.packageName}/.Fake", component, Process.myUserHandle(), "Fake", false)
        val shortcut = ShortcutInfo.Builder(activity, "private")
            .setShortLabel("New private tab")
            .setActivity(component)
            .setIntent(Intent(Intent.ACTION_VIEW))
            .setIcon(Icon.createWithBitmap(Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)))
            .build()
        shadowOf(activity.getSystemService(LauncherApps::class.java)).apply {
            setHasShortcutHostPermission(true)
            addDynamicShortcut(shortcut)
        }
        activity.showAppMenu(app, Place.LIST)
        val first = latest().listView.adapter.getItem(0)
        assertEquals("New private tab", (first as? MenuItem)?.label ?: first.toString())
        // The simulator can't start shortcuts: the launcher must say so, not crash.
        shadowOf(latest()).clickOnItem(0)
        idle()
    }

    @Test
    fun appsCanBeHidden() {
        val activity = start()
        activity.showAppMenu(fakeApp, Place.LIST)
        val labels = shadowOf(latest()).items.map { it.toString() }
        shadowOf(latest()).clickOnItem(labels.indexOf(activity.getString(R.string.hide_app)))
        idle()
        assertTrue(Store(activity).isHidden(fakeApp.key))
        activity.showHiddenApps()
        idle()
    }

    @Test
    fun nextAlarmIsShown() {
        val app = RuntimeEnvironment.getApplication()
        val pending = PendingIntent.getBroadcast(app, 0, Intent("test"), PendingIntent.FLAG_IMMUTABLE)
        app.getSystemService(AlarmManager::class.java)
            .setAlarmClock(AlarmManager.AlarmClockInfo(System.currentTimeMillis() + 3 * 3600_000L, null), pending)
        val activity = start()
        assertEquals(View.VISIBLE, activity.alarm.visibility)
        assertTrue(activity.alarm.text.isNotEmpty())
    }

    @Test
    fun anOldPluginAsksForAnUpdate() {
        val activity = start()
        val old = PackageInfo().apply {
            packageName = LockPlugin.PACKAGE
            longVersionCode = 0 // older than any plugin with the power menu
            applicationInfo = ApplicationInfo().apply { packageName = LockPlugin.PACKAGE }
        }
        shadowOf(activity.packageManager).installPackage(old)
        activity.perform(LauncherAction.POWER_MENU)
        idle()
        assertEquals(activity.getString(R.string.action_power_menu), shadowOf(latest()).title.toString())
        assertTrue(shadowOf(latest()).message.toString().contains(LockPlugin.POWER_MENU_SINCE_NAME))
    }

    @Test
    fun aboutLeadsToTheDevicePage() {
        val activity = start()
        activity.showLauncherSettings()
        val labels = shadowOf(latest()).items.map { it.toString() }
        shadowOf(latest()).clickOnItem(labels.indexOf(activity.getString(R.string.about)))
        idle()
        assertTrue(shadowOf(latest()).message.toString().contains(activity.getString(R.string.about_tagline)))
        latest().getButton(AlertDialog.BUTTON_NEUTRAL).performClick() // This device
        idle()
        assertEquals(activity.getString(R.string.di_title), shadowOf(latest()).title.toString())
        latest().getButton(AlertDialog.BUTTON_NEGATIVE).performClick() // back to About
        idle()
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick() // Licences
        idle()
        assertEquals(activity.getString(R.string.about_licences), shadowOf(latest()).title.toString())
    }

    @Test
    fun launcherActionsCanBePlaced() {
        val activity = start()
        activity.showLauncherActions()
        shadowOf(latest()).clickOnItem(1 + LauncherAction.LOCK.ordinal) // 0 is Back
        idle()
        shadowOf(latest()).clickOnItem(2) // Add to home (0 is Back, 1 is Run now)
        idle()
        assertEquals(listOf(LauncherAction.LOCK.key), Store(activity).favourites)

        // Run now: no plugin in the simulator, so it explains instead of locking.
        activity.showLauncherActions()
        shadowOf(latest()).clickOnItem(1 + LauncherAction.LOCK.ordinal)
        idle()
        shadowOf(latest()).clickOnItem(1)
        idle()
        assertEquals(activity.getString(R.string.action_lock), shadowOf(latest()).title.toString())
    }

    @Test
    fun backGoesOneStepUp() {
        val activity = start()
        activity.showAppearance()
        shadowOf(latest()).clickOnItem(0) // ← Back
        idle()
        // Now in Launcher settings: its first real item is Appearance…
        assertEquals(activity.getString(R.string.appearance), shadowOf(latest()).items[1].toString())
        shadowOf(latest()).clickOnItem(0)
        idle()
        // And now the home menu, which has no Back.
        assertEquals(activity.getString(R.string.wallpaper), shadowOf(latest()).items[0].toString())

        activity.showClockFormat()
        latest().getButton(AlertDialog.BUTTON_NEGATIVE).performClick()
        idle()
        // Menus with icons show the arrow as an icon, so the text is just "Back".
        assertEquals(activity.getString(R.string.back), shadowOf(latest()).items[0].toString())
    }

    @Test
    fun everyMenuRowHasAnIcon() {
        val activity = start()
        val menus = listOf<() -> Unit>(
            { activity.showHomeMenu() },
            { activity.showWallpaperMenu() },
            { activity.showLauncherActions() },
            { activity.showLauncherSettings() },
            { activity.showAppearance() },
            { activity.showGestures() },
            { activity.showAppMenu(fakeApp, Place.HOME) },
        )
        for (open in menus) {
            open()
            idle()
            val d = latest()
            val adapter = shadowOf(d).adapter
            for (i in 0 until adapter.count) {
                val row = adapter.getView(i, null, d.listView) as TextView
                val icon = row.compoundDrawablesRelative[0]
                assertTrue("${shadowOf(d).title}: ${adapter.getItem(i)}", icon != null && icon !is ColorDrawable)
            }
        }
    }

    @Test
    fun wallpaperLibrarySetsMarksAndRemoves() {
        val activity = start()
        activity.showWallpaperLibrary()
        idle()
        assertEquals(activity.getString(R.string.wp_empty), shadowOf(latest()).message.toString())

        val file = WallpaperLibrary(activity).add(ByteArrayInputStream(picture(Color.RED)))!!
        activity.showWallpaperMenu()
        idle()
        assertEquals(activity.getString(R.string.wp_library_item, "1"), labels()[1]) // 0 is Back
        shadowOf(latest()).clickOnItem(1)
        idle()
        val grid = views(latest().window!!.decorView, GridView::class.java).single()
        grid.performItemClick(null, 0, 0)
        idle()
        assertTrue(shadowOf(latest()).title.toString().startsWith("60 × 120"))
        clickLabel(activity, R.string.wp_set_both)
        waitFor("wallpaper set") { ShadowToast.getTextOfLatestToast() == activity.getString(R.string.wallpaper_set) }
        assertNotNull(shadowOf(WallpaperManager.getInstance(activity)).getBitmap(WallpaperManager.FLAG_LOCK))
        assertEquals(file.name, Store(activity).wallpaperHome)
        assertEquals(file.name, Store(activity).wallpaperLock)

        // The library marks the picture as the one on both screens.
        activity.showWallpaperLibrary()
        idle()
        val grid2 = views(latest().window!!.decorView, GridView::class.java).single()
        val cell = grid2.adapter.getView(0, null, grid2) as ViewGroup
        assertEquals(
            activity.getString(R.string.wp_on_home) + " · " + activity.getString(R.string.wp_on_lock),
            (cell.getChildAt(1) as TextView).text.toString(),
        )

        // Remove: asks first, then it's gone.
        grid2.performItemClick(null, 0, 0)
        idle()
        clickLabel(activity, R.string.wp_remove)
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(WallpaperLibrary(activity).list().isEmpty())
        assertEquals(activity.getString(R.string.wp_library_title), shadowOf(latest()).title.toString())
    }

    @Test
    fun severalPhotosCanBeAddedAtOnce() {
        val activity = start()
        activity.showWallpaperLibrary()
        idle()
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick() // Add photos
        idle()
        val request = shadowOf(activity).nextStartedActivityForResult.intent
        val dir = activity.cacheDir
        val a = File(dir, "a.png").apply { writeBytes(picture(Color.RED)) }
        val b = File(dir, "b.png").apply { writeBytes(picture(Color.BLUE)) }
        val result = Intent().apply {
            clipData = ClipData.newRawUri("", Uri.fromFile(a)).apply { addItem(ClipData.Item(Uri.fromFile(b))) }
        }
        shadowOf(activity).receiveResult(request, Activity.RESULT_OK, result)
        waitFor("photos added") { ShadowToast.getTextOfLatestToast() == activity.getString(R.string.wp_added, "2") }
        assertEquals(2, WallpaperLibrary(activity).list().size)
    }

    @Test
    fun editorSavesANewCopyAndKeepsTheOriginal() {
        val activity = start()
        val lib = WallpaperLibrary(activity)
        val file = lib.add(ByteArrayInputStream(picture(Color.RED, 200, 100)))!!
        activity.openWallpaperEditor(file)
        waitFor("editor") { ShadowDialog.getLatestDialog()?.let { it !is AlertDialog && it.isShowing } == true }
        val editor = ShadowDialog.getLatestDialog()
        val root = editor.window!!.decorView
        val view = views(root, WallpaperEditorView::class.java).single()
        view.fit()
        view.fill()
        idle()
        val texts = views(root, TextView::class.java)
        fun button(res: Int) = texts.first { it.text.toString().equals(activity.getString(res), ignoreCase = true) }

        button(R.string.ed_preview).performClick() // home screen on top
        button(R.string.ed_preview).performClick() // and off again
        button(R.string.ed_bars).performClick()
        idle()
        assertEquals(activity.getString(R.string.ed_bars_title), shadowOf(latest()).title.toString())
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(editor.isShowing) // the picker closes, the editor stays

        button(R.string.ed_save_copy).performClick()
        waitFor("saved copy") { lib.list().size == 2 && !editor.isShowing }
        val copy = lib.list().first()
        assertEquals("jpg", copy.extension)
        assertNotEquals(file, copy)
        assertTrue(file.exists())
        assertTrue(shadowOf(latest()).title.toString().contains("×")) // the new picture's menu
    }

    @Test
    fun rescueWithoutAccessExplainsAndWaits() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        idle()
        val appOps = activity.getSystemService(AppOpsManager::class.java)
        shadowOf(appOps).setMode(
            "android:manage_external_storage",
            activity.applicationInfo.uid,
            activity.packageName,
            AppOpsManager.MODE_IGNORED,
        )
        assertTrue(!activity.hasAllFilesAccess())
        activity.rescueWallpapers()
        idle()
        assertEquals(activity.getString(R.string.wp_rescue), shadowOf(latest()).title.toString())
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, shadowOf(activity).nextStartedActivity.action)
        controller.pause().resume()
        idle()
        assertEquals(activity.getString(R.string.wp_rescue_still_off), shadowOf(latest()).message.toString())
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick() // straight back to that switch
        idle()
        assertEquals(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, shadowOf(activity).nextStartedActivity.action)
    }

    @Test
    fun rescueWithAccessCopiesHomeAndLock() {
        val activity = start()
        shadowOf(activity.getSystemService(AppOpsManager::class.java)).setMode(
            "android:manage_external_storage",
            activity.applicationInfo.uid,
            activity.packageName,
            AppOpsManager.MODE_ALLOWED,
        )
        assumeTrue(activity.hasAllFilesAccess())
        shadowOf(activity.application).grantPermissions(android.Manifest.permission.READ_MEDIA_IMAGES)
        val wm = WallpaperManager.getInstance(activity)
        wm.setBitmap(solid(Color.RED), null, true, WallpaperManager.FLAG_SYSTEM)
        wm.setBitmap(solid(Color.BLUE), null, true, WallpaperManager.FLAG_LOCK)
        activity.rescueWallpapers()
        val done = activity.getString(R.string.wp_rescued, "2")
        waitFor("rescue") {
            ShadowAlertDialog.getLatestAlertDialog()?.let { shadowOf(it).message?.toString()?.startsWith(done) } == true
        }
        assertEquals(2, WallpaperLibrary(activity).list().size)
        latest().getButton(AlertDialog.BUTTON_NEUTRAL).performClick() // Details
        idle()
        assertEquals(activity.getString(R.string.wp_details), shadowOf(latest()).title.toString())
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick() // Copy: stays open
        idle()
        assertTrue(latest().isShowing)
        latest().getButton(AlertDialog.BUTTON_NEGATIVE).performClick() // back to the result
        idle()
        assertTrue(shadowOf(latest()).message.toString().startsWith(done))
        latest().getButton(AlertDialog.BUTTON_NEGATIVE).performClick() // Not now: on to the library
        idle()
        assertEquals(activity.getString(R.string.wp_library_title), shadowOf(latest()).title.toString())
    }

    // ---------------------------------------------------------------- tablets, and the setup from another device

    /** In the window, and in full: what's cut off counts as well. */
    private fun placeOf(v: View): Rect {
        val at = IntArray(2)
        v.getLocationInWindow(at)
        return Rect(at[0], at[1], at[0] + v.width, at[1] + v.height)
    }

    /** Every launcher action on the home screen, and where the clock and their names ended up. */
    private fun homeWithNames(wide: String? = null, size: Float? = null): Pair<Rect, List<Rect>> {
        val store = Store(RuntimeEnvironment.getApplication())
        for (a in LauncherAction.entries) store.addFavourite(a.key)
        wide?.let { store.wideLayout = it }
        size?.let { store.homeSize = it }
        val activity = start()
        activity.window.decorView.let {
            val m = activity.resources.displayMetrics
            it.measure(View.MeasureSpec.makeMeasureSpec(m.widthPixels, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(m.heightPixels, View.MeasureSpec.EXACTLY))
            it.layout(0, 0, m.widthPixels, m.heightPixels)
        }
        val clock = views(activity.window.decorView, android.widget.TextClock::class.java).first()
        val list = views(activity.window.decorView, AppColumns::class.java).single()
        assertEquals(LauncherAction.entries.size, list.childCount)
        return placeOf(clock) to (0 until list.childCount).map { placeOf(list.getChildAt(it)) }
    }

    /** Names in one column are centred to the pixel, give or take one. */
    private fun columns(names: List<Rect>) = names.map { it.centerX() }.sorted().zipWithNext().count { (a, b) -> b - a > 5 } + 1

    @Test
    @Config(qualifiers = "w411dp-h914dp-port")
    fun onAPhoneTheClockIsOnTop() {
        val (clock, names) = homeWithNames()
        assertTrue("$clock $names", names.all { it.top >= clock.bottom })
        assertEquals(1, columns(names))
        assertEquals(names.sortedBy { it.top }, names)
    }

    @Test
    @Config(qualifiers = "w411dp-h540dp-port")
    fun namesThatDontFitGetASecondColumn() {
        val (_, names) = homeWithNames(size = 20f)
        assertEquals(2, columns(names))
        val screen = RuntimeEnvironment.getApplication().resources.displayMetrics
        assertTrue("$names", names.all { it.left >= 0 && it.right <= screen.widthPixels && it.bottom <= screen.heightPixels })
        // Read downwards, then on to the next column.
        assertTrue("$names", names[1].top >= names[0].bottom && names.last().left >= names[0].right)
    }

    @Test
    @Config(qualifiers = "sw800dp-w1280dp-h800dp-land")
    fun onATabletOnItsSideTheClockIsBesideTheApps() {
        val (clock, names) = homeWithNames()
        assertTrue("$clock $names", names.all { it.left >= clock.right })
        assertEquals(1, columns(names))
    }

    @Test
    @Config(qualifiers = "sw800dp-w1280dp-h800dp-land")
    fun orInTwoColumns() {
        val (clock, names) = homeWithNames(Store.WIDE_COLUMNS)
        assertTrue("$clock $names", names.all { it.top >= clock.bottom })
        assertEquals(2, columns(names))
    }

    @Test
    @Config(qualifiers = "sw800dp-w1280dp-h800dp-land")
    fun orAsWhenItsUpright() {
        val (clock, names) = homeWithNames(Store.WIDE_SAME)
        assertTrue("$clock $names", names.all { it.top >= clock.bottom })
        assertEquals(1, columns(names))
    }

    @Test
    @Config(qualifiers = "sw800dp-w1280dp-h800dp-land")
    fun theLayoutCanBeChosenOnATablet() {
        val activity = start()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED, activity.requestedOrientation)
        activity.showAppearance()
        for (next in listOf(R.string.wide_beside, R.string.wide_columns, R.string.wide_same, R.string.wide_beside)) {
            val label = activity.getString(R.string.look_wide, activity.getString(next))
            shadowOf(latest()).clickOnItem(labels().indexOf(label).also { assertTrue("$label in ${labels()}", it >= 0) })
            idle()
        }
    }

    @Test
    @Config(qualifiers = "w411dp-h914dp-port")
    fun aPhoneStaysUprightAndHasNoSuchChoice() {
        val activity = start()
        assertEquals(ActivityInfo.SCREEN_ORIENTATION_NOSENSOR, activity.requestedOrientation)
        activity.showAppearance()
        assertTrue(labels().none { it.startsWith(activity.getString(R.string.look_wide, "")) })
    }

    /** The app list with 26 × 2 made-up apps: "A one", "A two", "B one"... */
    private fun openList(activity: MainActivity): android.widget.ListView {
        val repo = MainActivity::class.java.getDeclaredField("repo").apply { isAccessible = true }.get(activity) as AppRepository
        val apps = ('A'..'Z').flatMap { c -> listOf("one", "two").map { c to it } }.map { (c, n) ->
            AppEntry("$c.$n/.Main", ComponentName("$c.$n", "$c.$n.Main"), Process.myUserHandle(), "$c $n", false)
        }
        AppRepository::class.java.getDeclaredField("apps").apply { isAccessible = true }.set(repo, apps)
        repo.onChanged!!.invoke()
        activity.openDrawer()
        idle()
        layOut(activity)
        return views(activity.window.decorView, android.widget.ListView::class.java).single()
    }

    private fun layOut(activity: MainActivity) = activity.window.decorView.let {
        val m = activity.resources.displayMetrics
        it.measure(View.MeasureSpec.makeMeasureSpec(m.widthPixels, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(m.heightPixels, View.MeasureSpec.EXACTLY))
        it.layout(0, 0, m.widthPixels, m.heightPixels)
    }

    /** The first row in full. A few pixels of the one before show above it. */
    private fun topRow(list: android.widget.ListView) = (0 until list.childCount).map { list.getChildAt(it) }.first { it.top >= list.paddingTop }

    private fun namesIn(row: View) = views(row, TextView::class.java).filter { it.visibility == View.VISIBLE }

    @Test
    @Config(qualifiers = "sw800dp-w1280dp-h800dp-land")
    fun onATabletTheAppListHasColumnsAndTheLettersStillWork() {
        val activity = start()
        val list = openList(activity)
        assertEquals("52 apps, 3 per row", 18, list.count)
        assertEquals(listOf("A one", "A two", "B one"), namesIn(list.getChildAt(0)).map { it.text.toString() })
        assertEquals("the last row isn't full", 1, namesIn(list.adapter.getView(17, null, list)).size)

        // To H: its row begins with the last of G, so the others step back.
        val strip = views(activity.window.decorView, LetterStrip::class.java).single()
        assertEquals(26, strip.letters.size)
        strip.onLetter!!.invoke(strip.letters.indexOf("H"), true)
        layOut(activity)
        val row = namesIn(topRow(list))
        assertEquals("the row with the first H is on top", listOf("G one", "G two", "H one"), row.map { it.text.toString() })
        for (tv in (0 until list.childCount).flatMap { namesIn(list.getChildAt(it)) }) {
            assertEquals(tv.text.toString(), if (tv.text.startsWith("H")) 1f else 0.3f, tv.alpha)
        }
        assertTrue(row.any { it.alpha == 1f })

        strip.onLetter!!.invoke(strip.letters.indexOf("H"), false)
        shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
        assertTrue((0 until list.childCount).flatMap { namesIn(list.getChildAt(it)) }.all { it.alpha == 1f })

        // Every name is a button of its own.
        val h = (0 until list.childCount).flatMap { namesIn(list.getChildAt(it)) }.first { it.text.toString() == "H two" }
        h.performLongClick()
        idle()
        assertEquals("H two", shadowOf(latest()).title.toString())
    }

    @Test
    @Config(qualifiers = "sw800dp-w800dp-h1280dp-port")
    fun uprightThereAreTwoColumns() {
        val activity = start()
        assertEquals(26, openList(activity).count)
        Store(activity).listSize = 48f // read at the next start
        assertEquals("big names need the room", 52, openList(start()).count)
    }

    @Test
    @Config(qualifiers = "w411dp-h914dp-port")
    fun onAPhoneTheAppListStaysAsItWas() {
        val activity = start()
        val list = openList(activity)
        assertEquals(52, list.count)
        assertTrue(list.getChildAt(0) is TextView)
        val strip = views(activity.window.decorView, LetterStrip::class.java).single()
        strip.onLetter!!.invoke(7, true)
        layOut(activity)
        assertEquals("H one", (topRow(list) as TextView).text.toString())
        assertTrue((0 until list.childCount).all { list.getChildAt(it).alpha == 1f })
    }

    private fun setupFile(activity: MainActivity, json: String): Uri {
        val uri = Uri.parse("content://downloads/setup.json")
        shadowOf(activity.contentResolver).registerInputStreamSupplier(uri) { ByteArrayInputStream(json.toByteArray()) }
        return uri
    }

    @Test
    @Config(qualifiers = "sw800dp-w1280dp-h800dp-land")
    fun aTappedSetupFileAsksWhatToTakeOver() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        idle()
        val file = """{"format":"fingertip-launcher","version":1,"screen":411,"favourites":["org.mozilla.firefox/.App"],"names":{},
            "labels":{"org.mozilla.firefox/.App":"Firefox"},"look":{"homeSize":40,"homeAlign":"left"}}"""
        controller.newIntent(Intent(Intent.ACTION_VIEW, setupFile(activity, file)))
        idle()
        val before = Store(activity)
        assertEquals("nothing happens without a yes", emptyList<String>(), before.favourites)
        val list = latest().listView
        assertEquals(SetupPart.entries.size, list.count)
        assertEquals(activity.getString(R.string.part_sizes_other), list.getItemAtPosition(SetupPart.SIZES.ordinal))
        // From a phone to a tablet: everything but the sizes.
        for (part in SetupPart.entries) assertEquals(part.name, part != SetupPart.SIZES, list.isItemChecked(part.ordinal))
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val after = Store(activity)
        assertEquals(listOf("org.mozilla.firefox/.App"), after.favourites)
        assertEquals(Store.DEFAULT_HOME_SIZE, after.homeSize)
        assertEquals(Store.ALIGN_LEFT, after.homeAlign)

        // Firefox isn't here, so that's said, with the way to get it.
        val rows = latest().listView.let { l -> (0 until l.count).map { l.getItemAtPosition(it) } }
        val row = rows.indexOf("Firefox")
        assertTrue("$rows", row > 0)
        shadowOf(latest()).clickOnItem(row)
        idle()
        clickLabel(activity, R.string.missing_store)
        idle()
        assertEquals("market://details?id=org.mozilla.firefox", shadowOf(activity).nextStartedActivity.dataString)
        activity.showMissingApps()
        shadowOf(latest()).clickOnItem(row)
        clickLabel(activity, R.string.missing_forget)
        idle()
        assertEquals(emptyList<String>(), Store(activity).favourites)
    }

    @Test
    fun anythingElseIsNoSetupFile() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        idle()
        for (text in listOf("""{"some":"other json"}""", "not even that")) {
            controller.newIntent(Intent(Intent.ACTION_VIEW, setupFile(controller.get(), text)))
            idle()
            assertEquals(controller.get().getString(R.string.import_setup), latest().getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        }
    }

    @Test
    fun theSetupCanBeSentToAnotherDevice() {
        val activity = start()
        Store(activity).addFavourite("p/.A")
        activity.sendSetup()
        val chooser = shadowOf(activity).nextStartedActivity
        assertEquals(Intent.ACTION_CHOOSER, chooser.action)
        val send = chooser.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)!!
        val uri = send.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)!!
        assertEquals("application/json", send.type)
        assertTrue(send.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)

        val provider = Robolectric.buildContentProvider(SetupFile.Provider::class.java).create(uri.authority).get()
        provider.query(uri, null, null, null, null)!!.use {
            it.moveToFirst()
            assertEquals(SetupFile.NAME, it.getString(0))
            assertTrue(it.getLong(1) > 100)
        }
        val text = android.os.ParcelFileDescriptor.AutoCloseInputStream(provider.openFile(uri, "r")).use(SetupFile::read)
        Store(activity).requireSetup(org.json.JSONObject(text))
        for (bad in listOf("rw" to uri, "r" to Uri.parse("content://${uri.authority}/../databases/battery.db"))) {
            try {
                provider.openFile(bad.second, bad.first)
                org.junit.Assert.fail("$bad")
            } catch (e: java.io.FileNotFoundException) {
                // as it should be
            }
        }
    }

    @Test
    fun problemsComeWithAWayOut() {
        val activity = start()
        // The app behind a gesture was uninstalled: choose another one, right there.
        activity.runGesture("app:com.gone/.Main")
        idle()
        assertEquals(activity.getString(R.string.gesture_app_gone), shadowOf(latest()).message.toString())
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(activity.getString(R.string.gestures_title), shadowOf(latest()).title.toString())
    }

    @Test
    fun rescueAsksForPhotoAccessToo() {
        val activity = start()
        shadowOf(activity.getSystemService(AppOpsManager::class.java)).setMode(
            "android:manage_external_storage",
            activity.applicationInfo.uid,
            activity.packageName,
            AppOpsManager.MODE_ALLOWED,
        )
        assumeTrue(activity.hasAllFilesAccess())
        activity.rescueWallpapers()
        idle()
        // Explains first, then Android's own photo dialog.
        assertEquals(activity.getString(R.string.wp_rescue), shadowOf(latest()).title.toString())
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        val request = shadowOf(activity).lastRequestedPermission
        assertTrue(request.requestedPermissions.contains(android.Manifest.permission.READ_MEDIA_IMAGES))

        // Said no: nothing copied, and it says why.
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_DENIED))
        idle()
        assertEquals(activity.getString(R.string.wp_photos_denied), shadowOf(latest()).message.toString())
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, shadowOf(activity).nextStartedActivity.action)

        // Said yes: the copy runs and the result shows up.
        shadowOf(activity.application).grantPermissions(android.Manifest.permission.READ_MEDIA_IMAGES)
        activity.onRequestPermissionsResult(request.requestCode, request.requestedPermissions, intArrayOf(PackageManager.PERMISSION_GRANTED))
        waitFor("rescue result") {
            ShadowAlertDialog.getLatestAlertDialog()?.let { d ->
                shadowOf(d).title?.toString() == activity.getString(R.string.wp_rescue) && d.getButton(AlertDialog.BUTTON_NEUTRAL) != null &&
                    d.getButton(AlertDialog.BUTTON_NEUTRAL).text.toString() == activity.getString(R.string.wp_details)
            } == true
        }
    }
}
