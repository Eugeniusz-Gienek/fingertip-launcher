package io.github.eugeniusz_gienek.fingertip

import android.app.AlertDialog
import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.BatteryManager
import android.os.Binder
import android.os.Looper
import android.os.Parcel
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import io.github.eugeniusz_gienek.fingertip.battery.BatteryLog
import io.github.eugeniusz_gienek.fingertip.battery.BatterySettings
import io.github.eugeniusz_gienek.fingertip.battery.Cause
import io.github.eugeniusz_gienek.fingertip.battery.Sample
import io.github.eugeniusz_gienek.fingertip.battery.SleepWatch
import io.github.eugeniusz_gienek.fingertip.monitor.HelperClient
import io.github.eugeniusz_gienek.fingertip.monitor.Protocol
import io.github.eugeniusz_gienek.fingertip.monitor.Recorder
import io.github.eugeniusz_gienek.fingertip.monitor.WakeLocks
import io.github.eugeniusz_gienek.fingertip.monitor.Wakefulness
import io.github.eugeniusz_gienek.fingertip.monitor.Waker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowDialog

private const val MIN = 60_000L
private const val HOUR = 60 * MIN
private const val DAY = 24 * HOUR
private const val HA = "io.homeassistant.companion.android"

/** Off the cable, [ms] with the screen off and asleep for that share of it, then the screen goes on at [end]. */
private fun night(end: Long, ms: Long, asleep: Double): List<Sample> {
    fun at(time: Long, elapsed: Long, awake: Long, level: Int, screen: Boolean) =
        Sample(time, elapsed, awake, 1, level * 46_000, level, 280, 4000, -60_000, plugged = false, screenOn = screen)
    val out = mutableListOf(at(end - ms - HOUR, DAY, DAY / 2, 90, screen = true))
    val steps = 12
    for (i in 0..steps) {
        val gone = ms * i / steps
        out += at(end - ms + gone, DAY + HOUR + gone, DAY / 2 + HOUR + (gone * (1 - asleep)).toLong(), 80 - i, screen = i == steps)
    }
    return out
}

class WakeLockTest {
    @Test
    fun readsWhatIsHeldRightNow() {
        // From a phone that hadn't slept since the day before.
        val held = WakeLocks.now(
            """
            Wake Locks: size=7
              PARTIAL_WAKE_LOCK                 'WorkManager: ProcessorForegroundLck' ACQ=-12h21m47s839ms LONG (uid=10428 pid=20125)
              PARTIAL_WAKE_LOCK                 'TimerTag' ACQ=-9s295ms (uid=10244 pid=4691)
              PARTIAL_WAKE_LOCK                 '*job*/@androidx.work@example.app/.Job' ACQ=-3m2s LONG (uid=1000 pid=1500 ws=WorkSource{10512 example.app})
              PARTIAL_WAKE_LOCK                 'AudioMix' ACQ=-1m52s109ms LONG (uid=1041 ws=WorkSource{ chains=WorkChain{(10160), (1041)}})
              PARTIAL_WAKE_LOCK                 'nobody' ACQ=-1s0ms (uid=10301 pid=77 ws=WorkSource{})
              PARTIAL_WAKE_LOCK                 'resting' DISABLED ACQ=-1h0m0s0ms (uid=10300 pid=1)
              DOZE_WAKE_LOCK                    'dream:doze' ACQ=-40s1ms (uid=1000 pid=1500)

            Suspend Blockers: size=5
              PowerManagerService.WakeLocks: ref count=1 [unknown: (12-25 20:04:51.519)]
            """.trimIndent().lineSequence(),
        )
        assertEquals(listOf(10428, 10244, 10512, 10160, 10301), held.map { it.uid })
        assertEquals("WorkManager: ProcessorForegroundLck", held[0].name)
        assertEquals(12 * HOUR + 21 * MIN + 47_839, held[0].ms)
        assertEquals(3 * MIN + 2_000, held[2].ms)
    }

    private val report = """
        Statistics since last charge:
          Time on battery: 11h 2m 3s 4ms (99,8%) realtime, 10h 58m 0s 1ms (99,4%) uptime
          Time on battery screen off: 8h 32m 0s 0ms (77,4%) realtime, 8h 30m 1s 0ms (77,1%) uptime
          Time on battery screen doze: 0ms (0,0%)

          All kernel wake locks:
          Kernel Wake lock PowerManagerService.WakeLocks: 8h 2m 3s 4ms (1234 times) realtime
          Kernel Wake lock hal_bluetooth_lock: 6h 1m 0s 5ms (99123 times) max=60123 realtime
          Kernel Wake lock qcom_rx_wakelock: 2s 5ms (46 times) realtime

          All partial wake locks:
          Wake lock u0a428 WorkManager: ProcessorForegroundLck: 4h 10m 0s 12ms (0 times) max=30600012 actual=30600012 (running for 30600012ms) realtime
          Wake lock 1000 *alarm*: 12m 3s 0ms (901 times) max=3000 realtime
          Wake lock u10a77 fiid-lock: Connection: 3m 0s 1ms (4 times) max=100 realtime

          u0a428:
            Wake lock WorkManager: ProcessorForegroundLck: 4h 10m 0s 12ms partial (0 times) realtime
    """.trimIndent()

    @Test
    fun readsWhatHappenedSinceTheLastCharge() {
        val s = WakeLocks.sinceCharge(report.lineSequence())
        assertEquals(8 * HOUR + 32 * MIN, s.screenOff)
        assertEquals(8 * HOUR + 30 * MIN + 1000, s.awake)
        assertEquals(listOf(10428, 1000, 10 * 100_000 + 10_077), s.apps.map { it.uid })
        assertEquals("its own time, not its share", 30_600_012L, s.apps[0].ms)
        assertEquals("fiid-lock: Connection", s.apps[2].name)
        assertEquals(3, s.chips.size)
        // Nothing at all: no harm done.
        assertEquals(0L, WakeLocks.sinceCharge("nothing\nto see".lineSequence()).screenOff)
    }

    @Test
    fun oneEntryPerApp() {
        val stats = WakeLocks.sinceCharge(report.lineSequence())
        val now = listOf(WakeLocks.Held(10428, "WorkManager: ProcessorForegroundLck", 12 * HOUR), WakeLocks.Held(10428, "short", 500))
        val w = WakeLocks.sum(stats, now) { h ->
            val app = if (h.uid % 100_000 >= 10_000) h.uid else Recorder.SYSTEM
            Waker(app, if (app == Recorder.SYSTEM) null else "app${h.uid}", "", h.name, 0, 0)
        }
        assertEquals(listOf("app10428", null, "app1010077"), w.apps.map { it.packageName })
        assertEquals(12 * HOUR, w.apps[0].now)
        assertEquals(30_600_012L, w.apps[0].total)
        assertEquals("WorkManager: ProcessorForegroundLck", w.apps[0].name)
        assertEquals(6 * HOUR + MIN + 5, w.bluetooth)
        assertEquals(2_005L, w.wifi)
    }

    @Test
    fun knowsWhyByTheName() {
        fun cause(name: String, app: String = "com.x") = Cause.of(Waker(10001, app, "X", name, 0, 0))
        assertEquals(Cause.HOME_ASSISTANT, cause("WorkManager: ProcessorForegroundLck", HA))
        assertEquals(Cause.HOME_ASSISTANT, cause("WorkManager: ProcessorForegroundLck", "$HA.minimal"))
        assertEquals(Cause.ENDLESS, cause("WorkManager: ProcessorForegroundLck"))
        assertEquals(Cause.SOUND, cause("AudioMix"))
        assertEquals(Cause.SOUND, cause("ExoPlayer:WakeLockManager"))
        assertEquals(Cause.WORK, cause("*job*/com.x/.Job"))
        assertEquals(Cause.WORK, cause("*alarm*"))
        assertEquals(Cause.LOCATION, cause("NlpWakeLock"))
        assertEquals(Cause.OTHER, cause("ntfy:SubscriberService"))
    }

    @Test
    fun tellsAGoodNightFromABadOne() {
        val end = 1_700_000_000_000L
        assertFalse(SleepWatch.bad(SleepWatch.lately(night(end, 8 * HOUR, 0.9))))
        assertTrue(SleepWatch.bad(SleepWatch.lately(night(end, 8 * HOUR, 0.0))))
        assertTrue(SleepWatch.bad(SleepWatch.lately(night(end, 5 * HOUR, 0.1))))
        assertFalse("too short to say anything", SleepWatch.bad(SleepWatch.lately(night(end, 2 * HOUR, 0.0))))
        val off = SleepWatch.lately(night(end, 8 * HOUR, 0.25))
        assertEquals(8 * HOUR, off.ms)
        assertEquals(2 * HOUR, off.asleep)
        // On the cable it doesn't matter.
        val plugged = night(end, 8 * HOUR, 0.0).map { Sample(it.time, it.elapsed, it.awake, 1, it.charge, it.level, 280, 4000, 0, true, it.screenOn) }
        assertEquals(0L, SleepWatch.lately(plugged).ms)
        assertEquals(0L, SleepWatch.lately(emptyList()).ms)
    }

    @Test
    fun blamesOnlyWhoDidMostOfIt() {
        fun found(vararg w: Waker, off: Long = 8 * HOUR) = Wakefulness(off, off, w.toList(), 0, 0)
        fun app(total: Long, now: Long = 0) = Waker(10001, "com.x", "X", "x", total, now)
        assertEquals("com.x", SleepWatch.culprit(found(app(7 * HOUR)), 8 * HOUR)?.packageName)
        assertNull(SleepWatch.culprit(found(app(HOUR)), 8 * HOUR))
        assertNull(SleepWatch.culprit(found(Waker(Recorder.SYSTEM, null, "", "*alarm*", 8 * HOUR, 0)), 8 * HOUR))
        // Android has just started its record afresh, but the lock is older than that.
        assertEquals("com.x", SleepWatch.culprit(found(app(20_000, now = 12 * HOUR), off = 40_000), 8 * HOUR)?.packageName)
        assertNull("no helper", SleepWatch.culprit(null, 8 * HOUR))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SleepWatchTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val notifications get() = shadowOf(app.getSystemService(NotificationManager::class.java))
    private val told: Notification? get() = notifications.getNotification(4)
    private val store get() = Store(app)

    private class PretendHelper(private val found: Wakefulness) : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            data.enforceInterface(Protocol.DESCRIPTOR)
            reply!!.writeNoException()
            when (code) {
                Protocol.AWAKE -> found.write(reply)
                Protocol.BATTERY_HEALTH -> reply.writeInt(0)
                Protocol.LABEL -> reply.writeString("")
            }
            return true
        }
    }

    private fun helper(vararg apps: Waker, bluetooth: Long = 0) = HelperClient.attached(PretendHelper(Wakefulness(8 * HOUR, 8 * HOUR, apps.toList(), bluetooth, 0)), 5)
    private fun homeAssistant(now: Long = 12 * HOUR) = Waker(10428, HA, "Home Assistant", "WorkManager: ProcessorForegroundLck", 7 * HOUR, now)

    @Before
    @After
    fun fresh() {
        HelperClient.onChange = null
        HelperClient.forget()
        app.getSharedPreferences("fingertip", Context.MODE_PRIVATE).edit().clear().commit()
        BatteryLog.reset()
        SleepWatch.forget()
        SleepWatch.done(app)
        notifications.setNotificationsEnabled(true)
    }

    private fun check(asleep: Double, ms: Long = 8 * HOUR) {
        SleepWatch.forget()
        SleepWatch.check(app) { night(System.currentTimeMillis(), ms, asleep) }
    }

    @Test
    fun saysSoAfterABadNightAndWhoItWas() {
        check(0.9)
        assertNull(told)
        helper(homeAssistant())
        check(0.02)
        val n = told!!
        val words = n.extras.getCharSequence(Notification.EXTRA_TEXT).toString()
        assertTrue(words, "2%" in words && "Home Assistant" in words && "8 hr" in words)
        assertEquals(MainActivity.ACTION_BATTERY, shadowOf(n.contentIntent).savedIntent.action)
        // Not twice a day, and the same story only once a week.
        SleepWatch.done(app)
        check(0.02)
        assertNull(told)
        store.sleepToldAt = System.currentTimeMillis() - 2 * DAY
        check(0.02)
        assertNull(told)
        store.sleepToldAt = System.currentTimeMillis() - 8 * DAY
        check(0.02)
        assertNotNull(told)
        // Somebody else: that's news.
        SleepWatch.done(app)
        store.sleepToldAt = System.currentTimeMillis() - 2 * DAY
        helper(Waker(10009, "com.other", "Other", "x", 7 * HOUR, 0))
        check(0.02)
        assertTrue(told!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString().contains("Other"))
    }

    @Test
    fun withoutTheHelperItLeadsToTheBatteryScreen() {
        check(0.0)
        assertTrue(app.getString(R.string.sleep_note_unknown) in told!!.extras.getCharSequence(Notification.EXTRA_TEXT).toString())
    }

    @Test
    fun musicInThePocketIsFine() {
        helper(Waker(10009, "com.player", "Player", "AudioMix", 7 * HOUR, 0))
        check(0.0)
        assertNull(told)
    }

    @Test
    fun canBeSwitchedOffRightThere() {
        check(0.0)
        val stop = shadowOf(told!!.actions[1].actionIntent)
        assertTrue(stop.isBroadcast)
        assertEquals(1, app.packageManager.queryBroadcastReceivers(Intent(app, SleepWatch.NoMore::class.java), 0).size)
        SleepWatch.NoMore().onReceive(app, stop.savedIntent)
        assertNull(told)
        assertFalse(store.sleepAlert)
        store.sleepToldAt = 0
        check(0.0)
        assertNull(told)
    }

    // ------------------------------------------------------------ on the battery screen

    private fun settle() = repeat(6) {
        shadowOf(Looper.getMainLooper()).idle()
        shadowOf(BatteryLog.looper).idle()
        Thread.sleep(30)
    }

    /** The battery screen, also when a dialog has been on top of it. */
    private lateinit var page: View

    private fun open(samples: List<Sample>): MainActivity {
        @Suppress("DEPRECATION")
        app.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_LEVEL, 68).putExtra(BatteryManager.EXTRA_SCALE, 100).putExtra(BatteryManager.EXTRA_PLUGGED, 0),
        )
        BatteryLog.write(app, samples)
        BatterySettings(app).record = true
        val a = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        a.showBattery()
        settle()
        page = ShadowDialog.getLatestDialog().window!!.decorView
        return a
    }

    private fun texts(): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            if (v is TextView) out += v.text.toString()
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(page)
        return out
    }

    private fun view(text: String): TextView {
        fun find(v: View): TextView? = (v as? TextView)?.takeIf { it.text.toString() == text }
            ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        return find(page)!!
    }

    private fun tapRow(name: String) {
        var v: View = view(name)
        while (!v.hasOnClickListeners()) v = v.parent as View
        v.performClick()
    }

    @Test
    fun theScreenNamesThemAndWhatToDo() {
        helper(homeAssistant(), Waker(Recorder.SYSTEM, null, "", "*alarm*", 20 * MIN, 0), bluetooth = 5 * HOUR)
        open(night(System.currentTimeMillis(), 8 * HOUR, 0.02))
        val all = texts()
        assertTrue(all.toString(), app.getString(R.string.sleep_poor, "2%") in all)
        assertTrue(all.toString(), "Home Assistant" in all && app.getString(R.string.wake_bluetooth) in all)
        assertTrue(all.toString(), all.any { app.getString(R.string.wake_ha) in it && app.getString(R.string.sleep_still) in it })
        assertFalse("twenty minutes of eight hours are normal", app.getString(R.string.mon_system) in all)
        tapRow("Home Assistant")
        val d = ShadowAlertDialog.getLatestAlertDialog()
        val words = shadowOf(d).message.toString()
        assertTrue(words, app.getString(R.string.wake_ha_do) in words && "12 hr" in words)
        assertEquals(app.getString(R.string.app_info), d.getButton(AlertDialog.BUTTON_NEUTRAL).text.toString())
        d.dismiss()
        tapRow(app.getString(R.string.wake_bluetooth))
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Settings.ACTION_BLUETOOTH_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun ifNobodyStandsOutItSaysThat() {
        // Half the night awake, and nobody for longer than a few minutes.
        helper(Waker(10244, "org.example.mail", "Mail", "*job*", 9 * MIN, 0), Waker(Recorder.SYSTEM, null, "", "*alarm*", 20 * MIN, 0), Waker(10300, "org.example.idle", "Idle", "x", 20_000, 0))
        open(night(System.currentTimeMillis(), 8 * HOUR, 0.5))
        val all = texts()
        assertTrue(all.toString(), app.getString(R.string.sleep_many) in all && app.getString(R.string.sleep_who) !in all)
        assertTrue(all.toString(), "Mail" in all && app.getString(R.string.mon_system) in all && "Idle" !in all)
        tapRow("Mail")
        assertTrue(shadowOf(ShadowAlertDialog.getLatestAlertDialog()).message.toString().contains("9 min"))
    }

    @Test
    fun ifNobodyIsNamedItSaysThatToo() {
        helper()
        open(night(System.currentTimeMillis(), 8 * HOUR, 0.5))
        assertTrue(texts().toString(), app.getString(R.string.sleep_nobody) in texts())
    }

    @Test
    fun withoutTheHelperItSaysWhoCouldTell() {
        open(night(System.currentTimeMillis(), 8 * HOUR, 0.02))
        assertTrue(texts().toString(), app.getString(R.string.sleep_need) in texts())
    }

    @Test
    fun aGoodNightNeedsNoAdviceAndTheWordCanBeSwitchedOff() {
        open(night(System.currentTimeMillis(), 8 * HOUR, 0.9))
        val all = texts()
        assertTrue(all.toString(), app.getString(R.string.sleep_good, "90%") in all)
        assertFalse(app.getString(R.string.sleep_need) in all)
        view(app.getString(R.string.sleep_alert, app.getString(R.string.state_on))).performClick()
        settle()
        assertFalse(store.sleepAlert)
        view(app.getString(R.string.sleep_alert, app.getString(R.string.state_off))).performClick()
        settle()
        assertTrue(store.sleepAlert)
    }
}
