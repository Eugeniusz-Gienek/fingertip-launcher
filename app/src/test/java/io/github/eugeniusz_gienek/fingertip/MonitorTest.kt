package io.github.eugeniusz_gienek.fingertip

import android.app.AlertDialog
import android.app.Dialog
import android.content.ComponentName
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Looper
import android.os.Parcel
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.ListView
import android.widget.TextView
import io.github.eugeniusz_gienek.fingertip.monitor.AppState
import io.github.eugeniusz_gienek.fingertip.monitor.AppUsage
import io.github.eugeniusz_gienek.fingertip.monitor.ColorSlots
import io.github.eugeniusz_gienek.fingertip.monitor.Guide
import io.github.eugeniusz_gienek.fingertip.monitor.HeatLog
import io.github.eugeniusz_gienek.fingertip.monitor.HelperClient
import io.github.eugeniusz_gienek.fingertip.monitor.HelperServer
import io.github.eugeniusz_gienek.fingertip.monitor.HelperStarter
import io.github.eugeniusz_gienek.fingertip.monitor.MonitorProvider
import io.github.eugeniusz_gienek.fingertip.monitor.ProcFs
import io.github.eugeniusz_gienek.fingertip.monitor.ProcessUsage
import io.github.eugeniusz_gienek.fingertip.monitor.Protocol
import io.github.eugeniusz_gienek.fingertip.monitor.Recorder
import io.github.eugeniusz_gienek.fingertip.monitor.Series
import io.github.eugeniusz_gienek.fingertip.monitor.ServiceUsage
import io.github.eugeniusz_gienek.fingertip.monitor.Snapshot
import io.github.eugeniusz_gienek.fingertip.monitor.StackView
import io.github.eugeniusz_gienek.fingertip.monitor.SystemCalls
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowBinder
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowToast
import java.io.File
import java.time.Duration

/**
 * "What's running" without a phone: reading /proc, the five-minute record, who may talk to whom, and
 * the screen with a pretend helper. The real helper on a real Android is tools/device-test.py's job.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MonitorTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Before
    fun noHelper() {
        HelperClient.onChange = null
        HelperClient.forget()
    }

    // ------------------------------------------------------------ /proc

    /** A pretend /proc whose numbers the test can move. */
    private inner class FakeProc {
        val root: File = folder.newFolder()
        var busy = 1000L
        var idle = 9000L

        init {
            cpu()
        }

        fun cpu(moreBusy: Long = 0, moreIdle: Long = 0) {
            busy += moreBusy
            idle += moreIdle
            File(root, "stat").writeText("cpu  $busy 0 0 $idle 0 0 0 0 0 0\ncpu0 1 2 3\nintr 5\n")
        }

        fun process(pid: Int, uid: Int, name: String, ticks: Long, start: Long = 100, kernel: Boolean = false) {
            val d = File(root, "$pid").apply { mkdirs() }
            val flags = if (kernel) 0x00208040 else 0x00400140
            // utime and stime are fields 14 and 15, starttime is 22
            File(d, "stat").writeText("$pid (${name.takeLast(15)}) S 1 1 0 0 -1 $flags 10 0 0 0 ${ticks - ticks / 3} ${ticks / 3} 7 7 20 0 9 0 $start 1 2 3\n")
            File(d, "cmdline").writeText(if (kernel) "" else "$name\u0000--flag\u0000")
            File(d, "comm").writeText(name.takeLast(15) + "\n")
            File(d, "status").writeText("Name:\tx\nUid:\t$uid\t$uid\t$uid\t$uid\nVmRSS:\t  9000 kB\nRssAnon:\t    4000 kB\nVmSwap:\t     250 kB\n")
        }

        fun end(pid: Int) = File(root, "$pid").deleteRecursively()
    }

    @Test
    fun readsProcessesWithAwkwardNames() {
        val fake = FakeProc()
        fake.process(42, 10123, "com.example (x) y) z", ticks = 300, start = 777)
        fake.process(43, 0, "kworker/0:1", ticks = 5, kernel = true)
        val proc = ProcFs(fake.root)
        assertEquals(setOf(42, 43), proc.pids().toSet())
        val s = proc.stat(42)!!
        assertEquals(300, s.ticks)
        assertEquals(777, s.start)
        assertTrue(!s.kernel)
        assertTrue(proc.stat(43)!!.kernel)
        assertEquals(10123, proc.uid(42))
        assertEquals("com.example (x) y) z", proc.name(42))
        assertEquals("[kworker/0:1]", proc.name(43))
        assertEquals(4000, proc.memory(42)!!.own)
        assertEquals(250, proc.memory(42)!!.swap)
        assertEquals(1000, proc.cpu()!!.busy)
        assertNull(proc.stat(4711))
        assertNull(proc.memory(4711))
    }

    @Test
    fun readsMemoryTotals() {
        val fake = FakeProc()
        File(fake.root, "meminfo").writeText("MemTotal:       11000000 kB\nMemFree:  1 kB\nMemAvailable:    3000000 kB\nSwapCached: 5 kB\nSwapTotal: 4000000 kB\nSwapFree: 2500000 kB\n")
        val m = ProcFs(fake.root).memInfo()!!
        assertEquals(11_000_000, m.total)
        assertEquals(3_000_000, m.available)
        assertEquals(4_000_000, m.swapTotal)
        assertEquals(2_500_000, m.swapFree)
        // A phone without swap says so by leaving it out.
        File(fake.root, "meminfo").writeText("MemTotal: 100 kB\nMemAvailable: 50 kB\n")
        assertEquals(0, ProcFs(fake.root).memInfo()!!.swapTotal)
    }

    // ------------------------------------------------------------ the record

    @Test
    fun blamesTheRightApps() {
        val fake = FakeProc()
        var time = 1_000_000L
        val r = Recorder(ProcFs(fake.root), cores = 4, clock = { time })
        fake.process(10, 10001, "com.a", 5000)
        fake.process(11, 10002, "com.b", 5000)
        fake.process(12, 1000, "system_server", 5000)
        r.sample()
        assertEquals(0f, r.busyNow(), 0f) // the past before the first look doesn't count
        // One second on four cores is 400 ticks: a uses 100, b 40, the system 20, and 40 more went to
        // the kernel or to something that has ended already.
        time += 1000
        fake.process(10, 10001, "com.a", 5100)
        fake.process(11, 10002, "com.b", 5040)
        fake.process(12, 1000, "system_server", 5020)
        fake.cpu(moreBusy = 200, moreIdle = 200)
        r.sample()
        assertEquals(50f, r.busyNow(), 0.01f)
        assertEquals(25f, r.appsNow()[10001]!!, 0.01f)
        assertEquals(10f, r.appsNow()[10002]!!, 0.01f)
        assertEquals(15f, r.appsNow()[Recorder.SYSTEM]!!, 0.01f)
        assertEquals(r.busyNow(), r.appsNow().values.sum(), 0.01f)
    }

    @Test
    fun remembersFiveMinutesAndNoMore() {
        val fake = FakeProc()
        var time = 0L
        var ticks = 0L
        val r = Recorder(ProcFs(fake.root), cores = 1, clock = { time }, temperature = { 30f })
        fake.process(10, 10001, "com.a", 0)
        r.sample()
        fun fiveSeconds(use: Long) {
            time += 5000
            ticks += use
            fake.process(10, 10001, "com.a", ticks)
            fake.cpu(moreBusy = use, moreIdle = 500 - use)
            r.sample()
        }
        repeat(60) { fiveSeconds(500) } // five minutes flat out
        assertEquals(60, r.history.size)
        assertEquals(100f, r.appsRecent()[10001]!!, 0.01f)
        assertEquals(100f, r.recent(r.processes.single()), 0.01f)
        repeat(30) { fiveSeconds(0) }
        assertEquals(50f, r.appsRecent()[10001]!!, 0.5f)
        repeat(30) { fiveSeconds(0) }
        assertEquals(60, r.history.size)
        assertEquals(0f, r.appsRecent()[10001] ?: 0f, 0.01f)
        assertEquals(0f, r.recent(r.processes.single()), 0.01f)
        assertEquals(30f, r.history.last().temperature, 0f)
    }

    @Test
    fun aClosedAppStaysInTheRecord() {
        val fake = FakeProc()
        var time = 0L
        val r = Recorder(ProcFs(fake.root), cores = 1, clock = { time })
        r.sample()
        time += 5000
        fake.process(20, 10009, "com.hot", 400)
        fake.cpu(400, 100)
        r.sample() // started and got busy since the last look: all of it counts
        assertEquals(80f, r.appsNow()[10009]!!, 0.01f)
        fake.end(20)
        time += 5000
        fake.cpu(0, 500)
        r.sample()
        assertTrue(r.processes.isEmpty())
        assertEquals(40f, r.appsRecent()[10009]!!, 0.01f)
        // A new process that happens to get the old number is somebody else.
        fake.process(20, 10010, "com.new", 10, start = 999)
        time += 5000
        fake.cpu(10, 490)
        r.sample()
        assertEquals(2f, r.appsNow()[10010]!!, 0.01f)
    }

    @Test
    fun latelyIsTheLastFewSeconds() {
        val fake = FakeProc()
        var time = 0L
        val r = Recorder(ProcFs(fake.root), cores = 1, clock = { time })
        fake.process(10, 10001, "com.a", 0)
        r.sample()
        time += 2000 // nothing on record yet: what there is so far
        fake.process(10, 10001, "com.a", 100)
        fake.cpu(100, 100)
        r.sample()
        assertEquals(50f, r.lately().second[10001]!!, 0.01f)
        repeat(4) { // busy for a while...
            time += 5000
            fake.process(10, 10001, "com.a", 600L + it * 500)
            fake.cpu(500, 0)
            r.sample()
        }
        time += 1000 // ...and quiet for a second: not gone yet, but on its way
        fake.cpu(0, 100)
        r.sample()
        assertEquals(500f / 6, r.lately().first, 0.01f)
        repeat(2) {
            time += 5000
            fake.cpu(0, 500)
            r.sample()
        }
        assertEquals(0f, r.lately().first, 0.01f)
        assertEquals(0f, r.lately().second[10001] ?: 0f, 0.01f)
    }

    @Test
    fun sleepingPhonesDontLookBusy() {
        val fake = FakeProc()
        var time = 0L
        val r = Recorder(ProcFs(fake.root), cores = 1, clock = { time })
        fake.process(10, 10001, "com.a", 0)
        r.sample()
        time += 100_000 // asleep for most of it: only 5 s of ticks went by
        fake.process(10, 10001, "com.a", 500)
        fake.cpu(500, 0)
        r.sample()
        assertEquals(5f, r.busyNow(), 0.01f)
        assertEquals(1, r.history.size)
        // Asleep for longer than we remember: nothing old is left over.
        time += 1_000_000
        fake.cpu(0, 10)
        r.sample()
        assertEquals(1, r.history.size)
        assertEquals(0f, r.appsRecent()[10001] ?: 0f, 0.001f)
    }

    @Test
    fun aFreshCopyOfZygoteGetsItsNameLater() {
        val fake = FakeProc()
        var time = 0L
        val r = Recorder(ProcFs(fake.root), cores = 1, clock = { time })
        r.sample()
        fake.process(30, 0, "zygote64", 1)
        repeat(5) {
            time += 1000
            fake.cpu(1, 99)
            r.sample()
        }
        fake.process(30, 10055, "com.late", 51)
        time += 1000
        fake.cpu(50, 50)
        r.sample()
        assertEquals(50f, r.appsNow()[10055]!!, 0.01f)
    }

    // ------------------------------------------------------------ small rules

    @Test
    fun appsKeepTheirColour() {
        val c = ColorSlots(2)
        assertEquals(mapOf(1 to 0, 2 to 1), c.update(listOf(1, 2, 3)))
        assertEquals(mapOf(1 to 0, 2 to 1), c.update(listOf(2, 1, 3))) // changed places, not colours
        assertEquals(mapOf(3 to 0, 2 to 1), c.update(listOf(3, 2, 1))) // 1 dropped out, 3 takes its colour
        assertEquals(emptyMap<Int, Int>(), c.update(emptyList()))
    }

    @Test
    fun scaleIsARoundNumberAboveTheTop() {
        assertEquals(20f, StackView.scaleFor(0f), 0f)
        assertEquals(40f, StackView.scaleFor(20.1f), 0f)
        assertEquals(100f, StackView.scaleFor(81f), 0f)
        assertEquals(100f, StackView.scaleFor(100f), 0f)
    }

    @Test
    fun wattsFromBothKindsOfPhones() {
        assertEquals(2.0, HeatLog.watts(-500_000, 4.0)!!, 0.001) // microamperes, as documented
        assertEquals(2.0, HeatLog.watts(500, 4.0)!!, 0.001) // milliamperes, as some do it
        assertNull(HeatLog.watts(0, 4.0))
        assertNull(HeatLog.watts(Int.MIN_VALUE, 4.0))
    }

    @Test
    fun readsForegroundServiceTypes() {
        val report = """
            ACTIVITY MANAGER SERVICES (dumpsys activity services)
              User 0 active services:
              * ServiceRecord{9d1a2b u0 com.example/.PlayerService c:com.example}
                intent={cmp=com.example/.PlayerService}
                isForeground=true foregroundId=7 types=0x00000002 foregroundNoti=Notification(channel=x)
              * ServiceRecord{77 u0 com.other/org.lib.Sync}
                isForeground=false foregroundId=0
              * ServiceRecord{78 u0 com.maps/com.maps.nav.NavService}
                isForeground=true foregroundId=1 types=0x0000000A foregroundNoti=null
        """.trimIndent()
        assertEquals(
            mapOf("com.example/com.example.PlayerService" to 2, "com.maps/com.maps.nav.NavService" to 10),
            SystemCalls.parseForegroundTypes(report.lineSequence()),
        )
    }

    @Test
    fun processStatesMakeSense() {
        assertEquals(AppState.ALWAYS_ON, HelperServer.stateOf(0, 100))
        assertEquals(AppState.ON_SCREEN, HelperServer.stateOf(2, 100))
        assertEquals(AppState.ACTIVE_SERVICE, HelperServer.stateOf(4, 125))
        assertEquals(AppState.BACKGROUND, HelperServer.stateOf(10, 300))
        assertEquals(AppState.RESTING, HelperServer.stateOf(16, 400))
        // Android wouldn't say: the public number has to do.
        assertEquals(AppState.ACTIVE_SERVICE, HelperServer.stateOf(-1, 125))
        assertEquals(AppState.RESTING, HelperServer.stateOf(-1, 400))
    }

    // ------------------------------------------------------------ launcher and helper

    private fun usage(app: Int, pkg: String?, label: String, cpu: Float, state: AppState, stop: Boolean) =
        AppUsage(app, pkg, label, cpu, cpu / 2, 150_000, 20_000, state, 2, stop)

    private fun sampleSnapshot() = Snapshot(
        cores = 8, cpuNow = 41f, memoryTotal = 11_000_000, memoryAvailable = 3_000_000, swapTotal = 4_000_000, swapFree = 2_500_000,
        apps = listOf(
            usage(Recorder.SYSTEM, null, "", 5f, AppState.SYSTEM, false),
            usage(10101, "com.hot", "Hot app", 30f, AppState.ACTIVE_SERVICE, true),
            usage(1010102, "com.work", "Work app", 2f, AppState.RESTING, true),
        ),
        sliceStarts = longArrayOf(90_000, 60_000, 5_000), sliceEnds = longArrayOf(60_000, 5_000, 0),
        total = floatArrayOf(20f, 41f, 90f),
        series = listOf(Series(Recorder.SYSTEM, floatArrayOf(5f, 5f, 5f)), Series(10101, floatArrayOf(10f, 30f, 80f))),
        temperature = floatArrayOf(31f, Float.NaN, 33.5f),
    )

    /** Speaks the helper's language with made-up numbers. */
    private inner class PretendHelper(private val stopResult: Int = Protocol.STOPPED) : Binder() {
        var stopped = 0
        var quit = false

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            data.enforceInterface(Protocol.DESCRIPTOR)
            reply!!.writeNoException()
            when (code) {
                Protocol.SNAPSHOT, Protocol.LIVE -> sampleSnapshot().write(reply)
                Protocol.SERVICES -> {
                    reply.writeInt(2)
                    ServiceUsage(10101, "com.hot", "Hot app", "PlayerService", true, 0x2 or 0x8, 65_000).write(reply)
                    ServiceUsage(10103, "com.quiet", "Quiet app", "SyncService", false, 0, 7_200_000).write(reply)
                }
                Protocol.PROCESSES -> {
                    reply.writeInt(1)
                    ProcessUsage(123, "com.hot:player", 29f, 14f, 90_000, 0).write(reply)
                }
                Protocol.STOP -> {
                    stopped = data.readInt()
                    reply.writeInt(stopResult)
                }
                Protocol.QUIT -> quit = true
            }
            return true
        }
    }

    @Test
    fun snapshotsSurviveTheTrip() {
        val p = Parcel.obtain()
        sampleSnapshot().write(p)
        p.setDataPosition(0)
        val s = Snapshot.read(p)
        assertEquals(0, p.dataAvail())
        assertEquals(3, s.apps.size)
        assertEquals("com.hot", s.apps[1].packageName)
        assertEquals(AppState.ACTIVE_SERVICE, s.apps[1].state)
        assertTrue(s.apps[1].canStop)
        assertNull(s.apps[0].packageName)
        assertArrayEquals(floatArrayOf(10f, 30f, 80f), s.series[1].cpu, 0f)
        assertTrue(s.temperature[1].isNaN())
        p.recycle()
    }

    @Test
    fun onlyAdbAndTheSystemGetIn() {
        val app = RuntimeEnvironment.getApplication()
        val uri = Uri.parse("content://${app.packageName}.monitor")
        val provider = Robolectric.buildContentProvider(MonitorProvider::class.java).create(uri.authority).get()
        val extras = Bundle().apply {
            putBinder(Protocol.KEY_BINDER, Binder())
            putInt(Protocol.KEY_VERSION, Protocol.VERSION)
            putInt(Protocol.KEY_PID, 99)
        }
        ShadowBinder.setCallingUid(10200)
        assertThrows(SecurityException::class.java) { provider.call(Protocol.CALL_ATTACH, null, extras) }
        assertThrows(SecurityException::class.java) { provider.call(Protocol.CALL_STATUS, null, null) }
        assertEquals(0, HelperClient.pid)
        ShadowBinder.setCallingUid(2000)
        assertNotNull(provider.call(Protocol.CALL_ATTACH, null, extras)?.getBinder(Protocol.KEY_BINDER))
        assertEquals(99, provider.call(Protocol.CALL_STATUS, null, null)?.getInt(Protocol.KEY_PID))
        // A helper from another version of the launcher isn't taken.
        assertNull(provider.call(Protocol.CALL_ATTACH, null, extras.apply { putInt(Protocol.KEY_VERSION, 999) }))
        ShadowBinder.reset()
    }

    // ------------------------------------------------------------ the screen

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun waitFor(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100)) // the screen looks again every two seconds
            if (done()) return
            check(System.currentTimeMillis() < end) { "timed out waiting for $what" }
            Thread.sleep(25)
        }
    }

    private fun open(): Pair<MainActivity, Dialog> {
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        idle()
        activity.perform(LauncherAction.MONITOR)
        idle()
        return activity to ShadowDialog.getLatestDialog()
    }

    private fun texts(d: Dialog): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            if (v is TextView) out += v.text.toString()
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(d.window!!.decorView)
        return out
    }

    private fun list(d: Dialog): ListView {
        fun find(v: View): ListView? = v as? ListView ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        return find(d.window!!.decorView)!!
    }

    /** The rows' titles, also of those that don't fit on the simulated screen. */
    private fun rows(d: Dialog): List<String> = list(d).adapter.let { a -> (1 until a.count).map { a.getItem(it).toString() } }

    private fun tapRow(d: Dialog, title: String) {
        val l = list(d)
        val position = 1 + rows(d).indexOf(title)
        l.onItemClickListener!!.onItemClick(l, null, position, 0)
        idle()
    }

    private fun tapText(d: Dialog, text: String) {
        fun find(v: View): TextView? =
            (v as? TextView)?.takeIf { it.text.toString() == text } ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { find(g.getChildAt(it)) } }
        find(d.window!!.decorView)!!.performClick()
        idle()
    }

    @Test
    fun withoutTheHelperItExplains() {
        val (activity, d) = open()
        waitFor("the explanation") { texts(d).contains(activity.getString(R.string.mon_need_title)) }
        assertTrue(rows(d).isEmpty())
        assertTrue(activity.getString(R.string.mon_helper) !in texts(d)) // nothing there to stop yet
        tapText(d, activity.getString(R.string.mon_via_computer))
        assertEquals(activity.getString(R.string.mon_via_computer), shadowOf(ShadowAlertDialog.getLatestAlertDialog()).title.toString())
        d.dismiss()
        idle()
    }

    private fun popup(): AlertDialog = ShadowAlertDialog.getLatestAlertDialog()

    private fun setting(key: String, on: Boolean) =
        Settings.Global.putInt(RuntimeEnvironment.getApplication().contentResolver, key, if (on) 1 else 0)

    private fun install(packageName: String, vararg opens: IntentFilter) {
        val pm = shadowOf(RuntimeEnvironment.getApplication().packageManager)
        val main = ComponentName(packageName, "$packageName.Main")
        pm.addActivityIfNotPresent(main)
        for (filter in opens) pm.addIntentFilterForActivity(main, filter)
    }

    private fun opens(scheme: String) = IntentFilter(Intent.ACTION_VIEW).apply {
        addCategory(Intent.CATEGORY_DEFAULT)
        addDataScheme(scheme)
    }

    @Test
    fun shizukuGuideLeadsAllTheWay() {
        setting(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, false)
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        val activity = controller.get()
        idle()
        activity.perform(LauncherAction.MONITOR)
        idle()
        val d = ShadowDialog.getLatestDialog()
        waitFor("the explanation") { texts(d).contains(activity.getString(R.string.mon_need_title)) }

        // Not installed: where to get it. No app store on this one, so only the place that's always there.
        tapText(d, activity.getString(R.string.mon_via_shizuku))
        assertTrue("1.  " + activity.getString(R.string.mon_sz_install) in texts(popup()))
        assertTrue("GitHub" in texts(popup()))
        assertTrue("Google Play" !in texts(popup()))
        tapText(popup(), "GitHub")
        assertEquals("https://github.com/RikkaApps/Shizuku/releases/latest", shadowOf(activity).nextStartedActivity.dataString)

        // Installed meanwhile; back with the Home button. The guide is still there, one step further.
        controller.pause().stop()
        install("moe.shizuku.privileged.api", IntentFilter(Intent.ACTION_MAIN).apply { addCategory(Intent.CATEGORY_LAUNCHER) })
        controller.restart().start().newIntent(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)).resume()
        idle()
        assertTrue(popup().isShowing)
        assertTrue("✓  " + activity.getString(R.string.mon_sz_install) in texts(popup()))
        assertTrue("GitHub" !in texts(popup()))
        // Developer options are hidden: says how to get at them.
        assertTrue(activity.getString(R.string.mon_dev_off) in texts(popup()))
        tapText(popup(), activity.getString(R.string.mon_about_phone))
        assertEquals(Settings.ACTION_DEVICE_INFO_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        setting(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, true)
        waitFor("the next hint") { activity.getString(R.string.mon_sz_start_how) in texts(popup()) }
        tapText(popup(), activity.getString(R.string.mon_open_shizuku))
        assertEquals("moe.shizuku.privileged.api", shadowOf(activity).nextStartedActivity.component?.packageName)

        // Home pressed while it's in front closes everything, as always.
        controller.pause().resume().newIntent(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME))
        idle()
        assertTrue(!popup().isShowing && !d.isShowing)
    }

    @Test
    fun offersTheStoresThisPhoneHas() {
        install("com.android.vending", opens("market"))
        install("dev.imranr.obtainium", opens("obtainium"))
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        val sources = Guide.shizukuSources(activity)
        assertEquals(listOf("Google Play", "GitHub", "Obtainium"), sources.map { it.first })
        assertEquals("com.android.vending", sources[0].second.`package`)
        assertEquals("market://details?id=moe.shizuku.privileged.api", sources[0].second.dataString)
        assertEquals("obtainium://add/https://github.com/RikkaApps/Shizuku", sources[2].second.dataString)
    }

    @Test
    fun computerPageHelpsWithUsbDebugging() {
        setting(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, false)
        setting(Settings.Global.ADB_ENABLED, false)
        val (activity, d) = open()
        waitFor("the explanation") { texts(d).contains(activity.getString(R.string.mon_need_title)) }
        tapText(d, activity.getString(R.string.mon_via_computer))
        assertTrue(activity.getString(R.string.mon_dev_off) in texts(popup()))
        setting(Settings.Global.DEVELOPMENT_SETTINGS_ENABLED, true)
        waitFor("the next hint") { activity.getString(R.string.mon_usb_off) in texts(popup()) }
        tapText(popup(), activity.getString(R.string.mon_dev_open))
        assertEquals(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS, shadowOf(activity).nextStartedActivity.action)
        setting(Settings.Global.ADB_ENABLED, true)
        waitFor("just the command") { texts(popup()).none { it == activity.getString(R.string.mon_usb_off) } }
        assertTrue(HelperStarter.command in texts(popup()))
        d.dismiss()
        idle()
    }

    @Test
    fun withTheHelperItListsAndStops() {
        val helper = PretendHelper()
        val (activity, d) = open()
        HelperClient.attached(helper, 123) // arrives while the screen is open
        waitFor("the list") { rows(d).contains("Hot app") }
        assertEquals(listOf("Hot app", activity.getString(R.string.mon_system), "Work app (10)"), rows(d))
        d.window!!.decorView.let { v ->
            v.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(2400, View.MeasureSpec.EXACTLY))
            v.layout(0, 0, 1080, 2400)
            v.draw(android.graphics.Canvas(android.graphics.Bitmap.createBitmap(1080, 2400, android.graphics.Bitmap.Config.ARGB_8888)))
        }

        for (tab in listOf(R.string.mon_tab_now, R.string.mon_tab_ram, R.string.mon_tab_services)) tapText(d, activity.getString(tab))
        waitFor("services") { rows(d).contains("Quiet app") }
        tapText(d, activity.getString(R.string.mon_tab_recent))
        waitFor("the list again") { rows(d).firstOrNull() == "Hot app" }

        tapRow(d, activity.getString(R.string.mon_system))
        assertEquals(View.GONE, ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).visibility) // the system can't be stopped
        tapRow(d, "Hot app")
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        idle()
        assertEquals(activity.getString(R.string.mon_stop_ask, "Hot app"), shadowOf(ShadowAlertDialog.getLatestAlertDialog()).title.toString())
        assertEquals(0, helper.stopped) // asks first
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitFor("the stop") { ShadowToast.getTextOfLatestToast() == activity.getString(R.string.mon_stopped, "Hot app") }
        assertEquals(10101, helper.stopped)

        tapText(d, activity.getString(R.string.mon_helper))
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitFor("the goodbye") { helper.quit }
        d.dismiss()
        idle()
    }

    @Test
    fun anAppThatComesBackIsReported() {
        val (activity, d) = open()
        HelperClient.attached(PretendHelper(stopResult = Protocol.CAME_BACK), 5)
        waitFor("the list") { rows(d).contains("Hot app") }
        tapRow(d, "Hot app")
        repeat(2) {
            ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            idle()
        }
        waitFor("the note") { shadowOf(popup()).message?.toString().orEmpty().startsWith(activity.getString(R.string.mon_came_back, "Hot app")) }
        assertEquals(activity.getString(R.string.app_info), popup().getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        d.dismiss()
        idle()
    }
}
