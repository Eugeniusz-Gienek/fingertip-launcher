package io.github.eugeniusz_gienek.fingertip

import android.Manifest
import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.RemoteViews
import android.widget.TextView
import io.github.eugeniusz_gienek.fingertip.battery.BatteryLog
import io.github.eugeniusz_gienek.fingertip.battery.BatteryNotification
import io.github.eugeniusz_gienek.fingertip.battery.BatterySettings
import io.github.eugeniusz_gienek.fingertip.battery.Part
import io.github.eugeniusz_gienek.fingertip.battery.Session
import io.github.eugeniusz_gienek.fingertip.battery.Source
import io.github.eugeniusz_gienek.fingertip.monitor.AppState
import io.github.eugeniusz_gienek.fingertip.monitor.AppUsage
import io.github.eugeniusz_gienek.fingertip.monitor.HeatLog
import io.github.eugeniusz_gienek.fingertip.monitor.HelperClient
import io.github.eugeniusz_gienek.fingertip.monitor.LiveFolded
import io.github.eugeniusz_gienek.fingertip.monitor.LiveNotification
import io.github.eugeniusz_gienek.fingertip.monitor.LiveService
import io.github.eugeniusz_gienek.fingertip.monitor.LiveSettings
import io.github.eugeniusz_gienek.fingertip.monitor.LiveStatus
import io.github.eugeniusz_gienek.fingertip.monitor.ProcFs
import io.github.eugeniusz_gienek.fingertip.monitor.Recorder
import io.github.eugeniusz_gienek.fingertip.monitor.Series
import io.github.eugeniusz_gienek.fingertip.monitor.Snapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowDialog
import java.time.Duration

/** The live notification: what's in it, switching it on and off, and Android's permission for it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class LiveTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val manager get() = app.getSystemService(NotificationManager::class.java)

    @Before
    fun fresh() {
        HelperClient.onChange = null
        HelperClient.forget()
        app.getSharedPreferences("fingertip", Context.MODE_PRIVATE).edit().clear().commit()
        LiveNotification.createChannel(app)
        BatteryNotification.createChannel(app)
        BatteryLog.reset()
    }

    private fun usage(app: Int, pkg: String?, label: String, cpu: Float) = AppUsage(app, pkg, label, cpu, cpu, 0, 0, AppState.BACKGROUND, 0, false)

    private val snapshot = Snapshot(
        cores = 8, cpuNow = 54.2f, memoryTotal = 11_000_000, memoryAvailable = 3_000_000, swapTotal = 4_000_000, swapFree = 2_500_000,
        apps = listOf(usage(10101, "com.game", "The game", 40f), usage(Recorder.SYSTEM, null, "", 8f), usage(1010102, "com.work", "Work", 3f)),
        sliceStarts = longArrayOf(60_000, 5_000), sliceEnds = longArrayOf(5_000, 0), total = floatArrayOf(20f, 54f),
        series = listOf(Series(Recorder.SYSTEM, floatArrayOf(5f, 8f)), Series(10101, floatArrayOf(10f, 40f)), Series(1010102, floatArrayOf(1f, 3f))),
        temperature = FloatArray(2),
    )
    private val heat = HeatLog.Now(celsius = 38.6f, watts = 6.24, charging = false, throttling = 0)
    private val memory = ProcFs.MemInfo(11_000_000, 3_000_000, 4_000_000, 2_500_000)

    /** Everything readable in one of the notification's two views. */
    private fun texts(views: RemoteViews): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            if (v is TextView) out += v.text.toString()
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(views.apply(app, FrameLayout(app)))
        return out
    }

    @Suppress("DEPRECATION")
    private fun small(n: Notification) = texts(n.contentView)

    @Suppress("DEPRECATION")
    private fun big(n: Notification) = texts(n.bigContentView)

    @Test
    fun showsWhatIsSwitchedOn() {
        val live = LiveNotification(app)
        val n = live.build(snapshot, null, heat)
        assertEquals("CPU 54% · The game 40%", small(n)[0])
        assertTrue(small(n)[1], small(n)[1].startsWith("RAM ") && "Swap" !in small(n)[1] && "38.6" in small(n)[1] && "6.2" in small(n)[1])
        val all = big(n)
        assertTrue(all.toString(), all[0].startsWith("CPU 54% · 38.6"))
        for (s in listOf("RAM", "Swap", "60%", "0%", "The game", "40%", app.getString(R.string.mon_system), "8%", "Work (10)", "3%")) assertTrue("$s in $all", s in all)

        LiveSettings(app).apply {
            memory = false
            apps = false
            graph = false
            battery = false
        }
        val bare = live.build(snapshot, null, heat)
        assertEquals(listOf("CPU 54%"), small(bare))
        assertEquals(listOf("CPU 54%"), big(bare))
    }

    @Test
    fun withoutTheHelperItSaysWhatToDo() {
        val n = LiveNotification(app).build(null, memory, heat)
        assertTrue(small(n)[0].startsWith("RAM "))
        assertEquals(app.getString(R.string.live_need_helper), small(n)[1])
        assertTrue(app.getString(R.string.live_need_helper) in big(n))
        assertTrue("RAM" in big(n))
        // Tapping it opens "What's running", where the helper is started.
        val target = shadowOf(n.contentIntent).savedIntent
        assertEquals(MainActivity.ACTION_MONITOR, target.action)
        assertTrue(shadowOf(n.contentIntent).isActivity)
    }

    @Test
    fun hasAButtonToSwitchItOff() {
        val n = LiveNotification(app).build(snapshot, null, heat)
        val button = n.actions.single()
        assertEquals(app.getString(R.string.live_off), button.title.toString())
        for (off in listOf(button.actionIntent, n.deleteIntent)) {
            assertTrue(shadowOf(off).isService)
            assertEquals(LiveService.ACTION_OFF, shadowOf(off).savedIntent.action)
        }
    }

    @Test
    fun chargingHasAPlus() {
        val n = LiveNotification(app).build(snapshot, null, HeatLog.Now(celsius = 30f, watts = 18.0, charging = true, throttling = 0))
        assertTrue(big(n)[0], big(n)[0].contains("+18"))
    }

    @Test
    fun saysSoWhenHeatSlowsThePhone() {
        val hot = HeatLog.Now(celsius = 44f, watts = 7.0, charging = false, throttling = 3)
        assertTrue(app.getString(R.string.mon_heat_severe) in big(LiveNotification(app).build(snapshot, null, hot)))
    }

    @Test
    fun everyStatusBarChoiceGivesAnIcon() {
        val live = LiveNotification(app)
        for (status in LiveStatus.entries) for (s in listOf(snapshot, null)) {
            LiveSettings(app).status = status
            assertNotNull(live.build(s, memory, discharging).smallIcon)
            assertNotNull(live.build(s, memory, HeatLog.Now(null, null, false, 0)).smallIcon)
        }
    }

    @Test
    fun settingsTravelWithTheSetupFile() {
        val live = LiveSettings(app)
        live.on = true
        live.apps = false
        live.status = LiveStatus.TEMPERATURE
        live.seconds = 10
        live.batteryOn = true
        live.batteryInside = true
        live.folded = LiveFolded.BATTERY
        live.batteryStatus = LiveStatus.ICON
        val json = Store(app).toJson()
        app.getSharedPreferences("fingertip", Context.MODE_PRIVATE).edit().clear().commit()
        Store(app).loadJson(json)
        assertFalse(live.on) // that one takes your permission, so it stays with the phone
        assertFalse(live.apps)
        assertTrue(live.graph)
        assertEquals(LiveStatus.TEMPERATURE, live.status)
        assertEquals(10, live.seconds)
        assertFalse(live.batteryOn)
        assertTrue(live.batteryInside)
        assertEquals(LiveFolded.BATTERY, live.folded)
        assertEquals(LiveStatus.ICON, live.batteryStatus)
    }

    // ---------------------------------------------------------------- the battery

    private val discharging = HeatLog.Now(celsius = 30f, watts = 1.25, charging = false, throttling = 0, amps = 0.297, level = 96)
    private val hour = 3_600_000L

    /** As on the phone this was made for: 100% are 4200 mAh, 2 h 20 min since the cable came out. */
    private val session = Session(
        plugged = false, since = 1_700_000_000_000L, on = Part(hour / 4, 71_000.0), off = Part(2 * hour + hour / 12, 127_000.0),
        full = 4_200_000, tells = true, usual = 0.0,
    )

    @Test
    fun theBatteryInAFewLines() {
        val b = BatteryNotification(app)
        val lines = b.lines(session, true, discharging)
        assertEquals("Now: −297 mA (48 hr left)", lines.now)
        assertEquals("Average: −85 mA · −2.0%/h (−198 mAh)", lines.average)
        assertEquals(listOf("Screen on: −284 mA · −6.8%/h", "Screen off: −61 mA · −1.5%/h"), lines.rest)
        val n = b.build(lines, discharging)
        assertEquals(lines.now, n.extras.getCharSequence(Notification.EXTRA_TITLE).toString())
        assertEquals(lines.average, n.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
        assertEquals(3, n.extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().lines().size)
        assertEquals(session.since, n.`when`)
        assertTrue(n.extras.getBoolean(Notification.EXTRA_SHOW_CHRONOMETER))
        assertEquals(MainActivity.ACTION_BATTERY, shadowOf(n.contentIntent).savedIntent.action)
        assertEquals(LiveService.ACTION_BATTERY_OFF, shadowOf(n.actions.single().actionIntent).savedIntent.action)
        assertEquals(LiveService.ACTION_BATTERY_OFF, shadowOf(n.deleteIntent).savedIntent.action)
    }

    @Test
    fun chargingTurnsTheSignsAround() {
        val charging = Session(true, 1, Part(), Part(hour / 2, -380_000.0), 4_200_000, true, 80_000.0)
        val lines = BatteryNotification(app).lines(charging, true, HeatLog.Now(35f, 5.0, true, 0, amps = 1.162, level = 93))
        assertTrue(lines.now, lines.now.startsWith("Now: +1,162 mA"))
        assertEquals("Average: +760 mA · +18.1%/h (+380 mAh)", lines.average)
        // The screen hasn't been on at all: that's said, not left out.
        assertEquals(listOf("Screen on: too early to tell", "Screen off: +760 mA · +18.1%/h"), lines.rest)
        assertEquals(app.getString(R.string.bat_early_why), lines.why)
    }

    @Test
    fun saysWhereThePowerComesFrom() {
        val b = BatteryNotification(app)
        fun lines(charging: Boolean, source: Int) = b.lines(null, true, HeatLog.Now(35f, 5.0, charging, 0, amps = 1.162, level = 80, source = source))
        assertEquals("Wireless charger", lines(true, Source.WIRELESS).rest.first())
        assertEquals("Wired charger", lines(true, Source.CHARGER).rest.first())
        // Full, or told to stop at 80%: neither in nor out for sure, so there's no sign.
        val idle = lines(false, Source.WIRELESS)
        assertEquals("Wireless charger, not charging", idle.rest.first())
        assertEquals("Now: 1,162 mA", idle.now)
        assertEquals("Now: −1,162 mA", lines(false, 0).now)
        assertEquals("Screen on: too early to tell", lines(false, 0).rest.first())
        // Something Android may come up with one day.
        assertEquals("Screen on: too early to tell", lines(true, 64).rest.first())
    }

    @Test
    fun withoutARecordItSaysWhatToDo() {
        val b = BatteryNotification(app)
        val none = b.lines(null, false, discharging)
        assertEquals("Now: −297 mA", none.now)
        assertEquals(app.getString(R.string.bat_note_need_record), none.average)
        assertTrue(none.rest.isEmpty())
        // Recording, but the cable has only just come out.
        val fresh = b.lines(Session(false, 1, Part(20_000, 900.0), Part(), 4_200_000, true, 0.0), true, discharging)
        assertEquals("Average: too early to tell", fresh.average)
        assertEquals(listOf("Screen on: too early to tell", "Screen off: too early to tell"), fresh.rest)
        val words = b.build(fresh, discharging).extras.getCharSequence(Notification.EXTRA_BIG_TEXT).toString().lines()
        assertEquals(4, words.size)
        assertEquals(app.getString(R.string.bat_early_why), words.last())
        // The record is on, but nothing has come from it yet.
        assertEquals("Average: too early to tell", b.lines(null, true, discharging).average)
        // No mA from this phone, and no counter either: percents still work.
        val coarse = b.lines(Session(false, 1, Part(hour, 400_000.0), Part(), 4_000_000, false, 0.0), true, HeatLog.Now(null, null, false, 0, null, 50))
        assertTrue(coarse.now, coarse.now.startsWith("Now: 50% ("))
        assertEquals("Average: −10.0%/h", coarse.average)
    }

    @Test
    fun nothingCountedYetIsNotZero() {
        // From a real phone, 2:50 after unplugging. The current is known by then, the counter has hardly moved.
        val s = Session(false, 1, Part(98_000, 7_900.0, measured = true), Part(72_000, 0.0), 4_550_000, true, 240_000.0, step = 1_000)
        val lines = BatteryNotification(app).lines(s, true, discharging)
        assertEquals("Average: too early to tell", lines.average)
        assertEquals(listOf("Screen on: −290 mA · −6.4%/h", "Screen off: too early to tell"), lines.rest)
        assertEquals(app.getString(R.string.bat_early_why), lines.why)
        val all = big(LiveNotification(app).build(snapshot, null, heat, lines))
        assertTrue(all.toString(), all.any { lines.below in it && it.endsWith(lines.why!!) })
        // Everything known: nothing to explain.
        assertEquals(null, BatteryNotification(app).lines(session, true, discharging).why)
    }

    @Test
    fun theLiveOneCanTakeTheBatteryIn() {
        val live = LiveNotification(app)
        val settings = LiveSettings(app)
        val lines = BatteryNotification(app).lines(session, true, discharging)
        val both = live.build(snapshot, null, heat, lines)
        assertEquals(listOf("CPU 54% · The game 40%", lines.now), small(both))
        val all = big(both)
        assertTrue(all.toString(), lines.now + "\n" + lines.below in all)
        assertTrue(all.toString(), all.any { it.startsWith("RAM ") && "Swap" in it }) // one line instead of two meters
        assertTrue(all.toString(), "The game" in all)
        settings.folded = LiveFolded.BATTERY
        assertEquals(listOf(lines.now, lines.average), small(live.build(snapshot, null, heat, lines)))
        settings.folded = LiveFolded.CPU
        assertEquals(small(live.build(snapshot, null, heat)), small(live.build(snapshot, null, heat, lines)))
        // Without the graph there's room for more apps.
        settings.graph = false
        assertTrue("Work (10)" in big(live.build(snapshot, null, heat, lines)))
    }

    // ---------------------------------------------------------------- the service

    private fun posted(id: Int) = shadowOf(manager).getNotification(id)

    @Test
    fun anUpdateBringsBackWhatWasOn() {
        val updated = LiveService.AfterUpdate()
        val intent = Intent(Intent.ACTION_MY_PACKAGE_REPLACED)
        updated.onReceive(app, intent)
        assertEquals("nothing was on", null, shadowOf(app).nextStartedService)
        LiveSettings(app).batteryOn = true
        updated.onReceive(app, Intent("something.else"))
        assertEquals(null, shadowOf(app).nextStartedService)
        updated.onReceive(app, intent)
        assertEquals(LiveService::class.java.name, shadowOf(app).nextStartedService.component?.className)
        val asked = app.packageManager.queryBroadcastReceivers(intent.setPackage(app.packageName), 0)
        assertTrue("Android knows about it", asked.any { it.activityInfo.name == LiveService.AfterUpdate::class.java.name })
    }

    @Test
    fun eitherOneRunsWithoutTheOther() {
        val live = LiveSettings(app)
        live.batteryOn = true
        val controller = Robolectric.buildService(LiveService::class.java).create().startCommand(0, 1)
        val service = shadowOf(controller.get())
        assertEquals(2, service.lastForegroundNotificationId)
        waitFor("the battery") { posted(2) != null }
        assertEquals(null, posted(1))

        fun again(action: String? = null, id: Int) {
            controller.withIntent(Intent(app, LiveService::class.java).setAction(action)).startCommand(0, id)
            idle()
        }
        live.on = true
        again(id = 2)
        assertEquals(1, service.lastForegroundNotificationId)
        waitFor("both") { posted(1) != null && posted(2) != null }

        live.batteryInside = true
        again(id = 3)
        waitFor("one for both") { posted(1) != null && posted(2) == null }
        live.batteryInside = false
        again(id = 4)
        waitFor("both again") { posted(1) != null && posted(2) != null }

        again(LiveService.ACTION_BATTERY_OFF, 5)
        assertFalse(live.batteryOn)
        assertFalse(service.isStoppedBySelf)
        waitFor("the battery to go") { posted(2) == null }

        // Both in one: the button switches off what you see, which is both.
        live.batteryOn = true
        live.batteryInside = true
        again(LiveService.ACTION_OFF, 6)
        assertFalse(live.on || live.batteryOn)
        assertTrue(service.isStoppedBySelf)
        controller.destroy()
        waitFor("nothing left") { shadowOf(manager).allNotifications.isEmpty() }
    }

    @Test
    fun switchingOffTheLiveOneLeavesTheBattery() {
        val live = LiveSettings(app)
        live.on = true
        live.batteryOn = true
        val controller = Robolectric.buildService(LiveService::class.java).create().startCommand(0, 1)
        waitFor("both") { posted(1) != null && posted(2) != null }
        controller.withIntent(Intent(app, LiveService::class.java).setAction(LiveService.ACTION_OFF)).startCommand(0, 2)
        assertEquals(2, shadowOf(controller.get()).lastForegroundNotificationId)
        waitFor("the live one to go") { posted(1) == null && posted(2) != null }
        assertTrue(live.batteryOn)
        controller.destroy()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun waitFor(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (!done()) {
            check(System.currentTimeMillis() < end) { "timed out waiting for $what" }
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            Thread.sleep(10)
        }
    }

    @Test
    fun runsOnlyWhileTheScreenIsOn() {
        LiveSettings(app).on = true
        val controller = Robolectric.buildService(LiveService::class.java).create().startCommand(0, 1)
        val service = shadowOf(controller.get())
        assertNotNull(service.lastForegroundNotification)
        fun posted() = shadowOf(manager).allNotifications.size
        waitFor("the first update") { posted() == 1 }
        manager.cancelAll()

        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_OFF))
        idle()
        Thread.sleep(200)
        manager.cancelAll()
        repeat(20) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(5))
            Thread.sleep(5)
        }
        assertEquals(0, posted())
        app.sendBroadcast(Intent(Intent.ACTION_SCREEN_ON))
        waitFor("the next update") { posted() == 1 }

        // Its button, or swiping it away.
        controller.withIntent(Intent(app, LiveService::class.java).setAction(LiveService.ACTION_OFF)).startCommand(0, 2)
        idle()
        assertFalse(LiveSettings(app).on)
        assertTrue(service.isStoppedBySelf)
        controller.destroy()
        waitFor("it to go") { posted() == 0 }
    }

    // ---------------------------------------------------------------- switching it on

    private fun latest(): AlertDialog = ShadowAlertDialog.getLatestAlertDialog()

    private fun choose(d: AlertDialog, text: String) {
        val a = d.listView.adapter
        val i = (0 until a.count).first { a.getItem(it).toString() == text }
        shadowOf(d).clickOnItem(i)
        idle()
    }

    private fun item(on: Boolean) = app.getString(R.string.live_item, app.getString(if (on) R.string.state_on else R.string.state_off))

    @Test
    fun asksAndroidFirstAndHelpsWhenBlocked() {
        shadowOf(manager).setNotificationsEnabled(false)
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        idle()
        activity.showLive(null)
        idle()
        choose(latest(), item(on = false))
        assertFalse(LiveSettings(app).on)
        assertEquals(listOf(Manifest.permission.POST_NOTIFICATIONS), shadowOf(activity).lastRequestedPermission.requestedPermissions.toList())

        activity.onRequestPermissionsResult(shadowOf(activity).lastRequestedPermission.requestCode, arrayOf(Manifest.permission.POST_NOTIFICATIONS), intArrayOf(-1))
        idle()
        assertEquals(app.getString(R.string.live_blocked), shadowOf(latest()).message.toString())
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(Settings.ACTION_APP_NOTIFICATION_SETTINGS, shadowOf(activity).nextStartedActivity.action)

        // Allowed there; back in the launcher it's on, without another tap.
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        shadowOf(manager).setNotificationsEnabled(true)
        controller.pause().resume()
        idle()
        assertTrue(LiveSettings(app).on)
        assertEquals(LiveService::class.java.name, shadowOf(activity).nextStartedService.component?.className)
        choose(latest(), item(on = true))
        assertFalse(LiveSettings(app).on)
        assertEquals(LiveService::class.java.name, shadowOf(activity).nextStoppedService.component?.className)
    }

    private fun batteryItem(on: Boolean) = app.getString(R.string.bat_note_item, app.getString(if (on) R.string.state_on else R.string.state_off))

    private fun items() = latest().listView.adapter.let { a -> (0 until a.count).map { a.getItem(it).toString() } }

    @Test
    fun theBatteryAsksForItsRecordFirst() {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idle()
        val live = LiveSettings(app)
        activity.showLive(null)
        idle()
        choose(latest(), batteryItem(on = false)) // opens its page
        assertEquals(app.getString(R.string.bat_note_title), shadowOf(latest()).title.toString())
        choose(latest(), batteryItem(on = false))
        assertFalse(live.batteryOn)
        assertEquals(app.getString(R.string.bat_note_ask), shadowOf(latest()).message.toString())
        latest().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertTrue(live.batteryOn && BatterySettings(app).record)
        assertTrue(batteryItem(on = true) in items())
        // The other notification is off, so there's nothing to be part of.
        assertFalse(items().any { it == app.getString(R.string.bat_note_inside, app.getString(R.string.state_off)) })
        choose(latest(), app.getString(R.string.live_status, app.getString(R.string.live_status_level)))
        assertEquals(LiveStatus.TEMPERATURE, live.batteryStatus)

        live.on = true
        activity.showBatteryNote(null)
        idle()
        choose(latest(), app.getString(R.string.bat_note_inside, app.getString(R.string.state_off)))
        assertTrue(live.together)
        choose(latest(), app.getString(R.string.bat_note_folded, app.getString(R.string.bat_note_folded_both)))
        assertEquals(LiveFolded.CPU, live.folded)
        choose(latest(), batteryItem(on = true))
        assertFalse(live.batteryOn)
        assertTrue(BatterySettings(app).record) // that's a matter of its own
    }

    @Test
    fun tappingTheBatteryOpensItsScreen() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        idle()
        controller.newIntent(Intent(MainActivity.ACTION_BATTERY))
        idle()
        val screen = ShadowDialog.getLatestDialog()
        assertTrue(screen.isShowing)
        controller.newIntent(Intent(MainActivity.ACTION_BATTERY))
        idle()
        assertTrue(screen.isShowing)
        controller.newIntent(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
        idle()
        assertFalse(screen.isShowing)
    }

    @Test
    fun itsPartsAreSwitchesInTheMenu() {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idle()
        activity.showLauncherSettings()
        idle()
        choose(latest(), item(on = false)) // opens its page
        assertEquals(app.getString(R.string.live_title), shadowOf(latest()).title.toString())
        val live = LiveSettings(app)
        choose(latest(), app.getString(R.string.live_graph, app.getString(R.string.state_on)))
        assertFalse(live.graph)
        choose(latest(), app.getString(R.string.live_status, app.getString(R.string.live_status_cpu)))
        assertEquals(LiveStatus.RAM, live.status)
        val now = (0 until latest().listView.adapter.count).map { latest().listView.adapter.getItem(it).toString() }.last()
        choose(latest(), now)
        assertEquals(10, live.seconds)
        assertEquals(null, shadowOf(activity).nextStartedService) // still off: nothing runs
    }

    @Test
    fun tappingItOpensTheScreen() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        idle()
        controller.newIntent(Intent(MainActivity.ACTION_MONITOR))
        idle()
        val screen = ShadowDialog.getLatestDialog()
        assertTrue(screen.isShowing)
        // Once more while it's open: it stays.
        controller.newIntent(Intent(MainActivity.ACTION_MONITOR))
        idle()
        assertTrue(screen.isShowing)
        // The Home button still closes it.
        controller.newIntent(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
        idle()
        assertFalse(screen.isShowing)
    }
}
