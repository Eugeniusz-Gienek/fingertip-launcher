package io.github.eugeniusz_gienek.fingertip

import android.app.AlertDialog
import android.app.Dialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Binder
import android.os.Looper
import android.os.Parcel
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ListView
import android.widget.TextView
import io.github.eugeniusz_gienek.fingertip.manage.Advice
import io.github.eugeniusz_gienek.fingertip.manage.InUse
import io.github.eugeniusz_gienek.fingertip.manage.Jobs
import io.github.eugeniusz_gienek.fingertip.manage.Known
import io.github.eugeniusz_gienek.fingertip.manage.Lock
import io.github.eugeniusz_gienek.fingertip.manage.Rules
import io.github.eugeniusz_gienek.fingertip.monitor.HelperClient
import io.github.eugeniusz_gienek.fingertip.monitor.InstalledApp
import io.github.eugeniusz_gienek.fingertip.monitor.Protocol
import io.github.eugeniusz_gienek.fingertip.monitor.SystemCalls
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
import java.time.Duration

/** "Manage apps": what's suggested, what's locked, and switching off and on again. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ManageTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val now = System.currentTimeMillis()

    @Before
    @After
    fun fresh() {
        HelperClient.onChange = null
        HelperClient.forget()
        app.getSharedPreferences("fingertip", Context.MODE_PRIVATE).edit().clear().commit()
    }

    private fun installed(
        name: String, system: Boolean = true, installed: Boolean = true, enabled: Boolean = true, code: Boolean = true, openedDaysAgo: Int = -1,
        fixed: Boolean = false,
    ) = InstalledApp(name, 10100, system, installed, enabled, fixed, code, if (openedDaysAgo < 0) 0 else now - openedDaysAgo * 86_400_000L, "", 0)

    // ------------------------------------------------------------ the rules

    private fun assets(vararg wanted: String) =
        app.assets.open("apps.tsv").bufferedReader().useLines { Known.read(it, wanted.toSet()) }

    @Test
    fun theListIsThere() {
        val known = assets("com.facebook.appmanager", "com.android.systemui", "com.google.android.gms", "com.android.chrome", "no.such.app")
        assertEquals(Advice.SAFE, known["com.facebook.appmanager"]?.advice)
        assertTrue(known["com.facebook.appmanager"]!!.about.contains("Facebook"))
        assertEquals(Advice.NEEDED, known["com.android.systemui"]?.advice)
        assertEquals(Advice.EXPERT, known["com.google.android.gms"]?.advice)
        assertEquals(Advice.FEATURES, known["com.android.chrome"]?.advice)
        assertFalse("no.such.app" in known)
        app.assets.open("apps.tsv").bufferedReader().useLines { lines ->
            var n = 0
            for (line in lines) {
                val parts = line.split('\t')
                assertTrue(line, parts.size in 2..3 && parts[1] in listOf("R", "A", "E", "U"))
                assertFalse(line, "http" in line)
                n++
            }
            assertTrue("only $n", n > 5000)
        }
    }

    @Test
    fun suggestsOnlyWhatNobodyMisses() {
        val safe = Known(Advice.SAFE, "Some partner's app")
        val nothing = InUse(emptyMap(), emptySet())
        fun suggested(a: InstalledApp, known: Known? = safe, use: InUse = nothing) = Rules.judge(a, "x", known, use, now).suggested
        assertTrue(suggested(installed("com.a")))
        assertTrue(suggested(installed("com.a", openedDaysAgo = 45)))
        assertFalse("opened last week", suggested(installed("com.a", openedDaysAgo = 7)))
        assertFalse("already off", suggested(installed("com.a", enabled = false)))
        assertFalse("already gone", suggested(installed("com.a", installed = false)))
        assertFalse("nothing in it that could run", suggested(installed("com.a", code = false)))
        assertFalse("installed by the owner", suggested(installed("com.a", system = false)))
        assertFalse("on the home screen", suggested(installed("com.a"), use = InUse(emptyMap(), setOf("com.a"))))
        assertFalse("the keyboard", suggested(installed("com.a"), use = InUse(mapOf("com.a" to Lock.KEYBOARD), emptySet())))
        for (a in listOf(Advice.FEATURES, Advice.EXPERT, Advice.NEEDED)) assertFalse(suggested(installed("com.a"), Known(a, "")))
        assertFalse("nobody knows", suggested(installed("com.a"), known = null))
    }

    @Test
    fun whatThePhoneNeedsIsLocked() {
        val nothing = InUse(emptyMap(), emptySet())
        assertEquals(Lock.CORE, Rules.judge(installed("com.android.systemui"), "x", null, nothing, now).lock)
        assertEquals(Lock.CORE, Rules.judge(installed("com.any"), "x", Known(Advice.NEEDED, ""), nothing, now).lock)
        assertNull(Rules.judge(installed("com.any"), "x", Known(Advice.EXPERT, ""), nothing, now).lock)
        // Something you installed yourself is never "needed by the phone", whatever its name.
        assertNull(Rules.judge(installed("com.any", system = false), "x", Known(Advice.NEEDED, ""), nothing, now).lock)
        // What's off can be switched on, except if it was Android that switched it off.
        val off = Rules.judge(installed("com.android.systemui", enabled = false), "x", null, nothing, now)
        assertTrue(off.changeable)
        val kept = Rules.judge(installed("com.any", enabled = false, fixed = true), "x", null, nothing, now)
        assertEquals(Lock.ANDROID, kept.lock)
        assertFalse(kept.changeable)
    }

    @Test
    fun whoHasAJob() {
        val pm = shadowOf(app.packageManager)
        val home = IntentFilter(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addCategory(Intent.CATEGORY_DEFAULT)
        }
        fun homeScreen(name: String) = ComponentName(name, "$name.Home").let {
            pm.addActivityIfNotPresent(it)
            pm.addIntentFilterForActivity(it, home)
        }
        homeScreen("com.maker.home")
        homeScreen("com.android.settings") // Android's stand-in doesn't count
        Settings.Secure.putString(app.contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD, "com.my.keyboard/.Service")
        Settings.Secure.putString(app.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "com.reader/com.reader.Service:com.other/.Two")
        Settings.Secure.putString(app.contentResolver, "enabled_notification_listeners", "com.listens/.It")
        val use = Jobs.of(app, listOf("com.on.home"))
        assertEquals(Lock.SELF, use.locked[app.packageName])
        assertEquals(Lock.HOME, use.locked["com.maker.home"])
        assertEquals(Lock.KEYBOARD, use.locked["com.my.keyboard"])
        assertEquals(Lock.ACCESSIBILITY, use.locked["com.reader"])
        assertEquals(Lock.ACCESSIBILITY, use.locked["com.other"])
        assertFalse("com.android.settings" in use.locked)
        assertTrue(use.liked.containsAll(listOf("com.on.home", "com.listens")))
        for (l in listOf(Lock.KEYBOARD, Lock.ACCESSIBILITY, Lock.DEFAULT_APP)) assertNotNull(Jobs.settingsFor(l))
        // With a third home screen around there's still a way back.
        homeScreen("com.third.home")
        assertFalse("com.third.home" in Jobs.of(app, emptyList()).locked)
    }

    @Test
    fun androidsReasonIsFound() {
        val said = """
            Exception occurred while executing 'disable-user':
            java.lang.SecurityException: Cannot disable a protected package: com.x
            	at com.android.server.pm.PackageManagerService.setEnabledSettings(PackageManagerService.java:3713)
        """.trimIndent()
        assertEquals("Cannot disable a protected package: com.x", SystemCalls.complaint(said))
        assertEquals("Failure: no such thing", SystemCalls.complaint("\nFailure: no such thing\n"))
        assertEquals("?", SystemCalls.complaint(""))
    }

    // ------------------------------------------------------------ the page

    private inner class PretendHelper : Binder() {
        val apps = linkedMapOf(
            "com.facebook.appmanager" to installed("com.facebook.appmanager"),
            "com.netflix.partner.activation" to installed("com.netflix.partner.activation"),
            "com.android.chrome" to installed("com.android.chrome", openedDaysAgo = 1),
            "com.android.systemui" to installed("com.android.systemui"),
            "com.mine" to installed("com.mine", system = false, openedDaysAgo = 2),
            "com.gone" to installed("com.gone", installed = false),
            "com.stubborn" to installed("com.stubborn"),
            "com.some.overlay" to installed("com.some.overlay", code = false),
        )
        val names = mapOf(
            "com.facebook.appmanager" to "Meta App Manager", "com.netflix.partner.activation" to "Netflix Activation", "com.android.chrome" to "Chrome",
            "com.android.systemui" to "System UI", "com.mine" to "My notes", "com.gone" to "Lost and found", "com.stubborn" to "Stubborn",
        )
        val calls = mutableListOf<Pair<String, Boolean>>()

        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            data.enforceInterface(Protocol.DESCRIPTOR)
            reply!!.writeNoException()
            when (code) {
                Protocol.APPS -> {
                    reply.writeInt(apps.size)
                    apps.values.forEach { it.write(reply) }
                }
                Protocol.LABELS -> reply.writeStringList(data.createStringArrayList()!!.map { names[it] ?: "" })
                Protocol.SET_ENABLED -> {
                    val name = data.readString()!!
                    val on = data.readInt() != 0
                    calls += name to on
                    if (name == "com.stubborn") reply.writeString("Cannot disable a protected package: $name")
                    else {
                        apps[name] = installed(name, system = apps.getValue(name).system, enabled = on)
                        reply.writeString("")
                    }
                }
            }
            return true
        }
    }

    private fun waitFor(what: String, done: () -> Boolean) {
        val end = System.currentTimeMillis() + 20_000
        while (true) {
            shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(100))
            if (done()) return
            check(System.currentTimeMillis() < end) { "timed out waiting for $what" }
            Thread.sleep(25)
        }
    }

    private lateinit var activity: MainActivity
    private lateinit var page: Dialog

    private fun open() {
        activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        activity.showLauncherSettings()
        val menu = ShadowAlertDialog.getLatestAlertDialog()
        val title = activity.getString(R.string.manage_title)
        shadowOf(menu).clickOnItem((0 until menu.listView.adapter.count).first { menu.listView.adapter.getItem(it).toString() == title })
        shadowOf(Looper.getMainLooper()).idle()
        page = ShadowDialog.getLatestDialog()
    }

    private fun views(v: View = page.window!!.decorView): List<View> =
        if (v.visibility != View.VISIBLE) emptyList() else listOf(v) + ((v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { views(g.getChildAt(it)) } } ?: emptyList())

    private fun texts() = views().filterIsInstance<TextView>().map { it.text.toString() }
    private fun list() = views().filterIsInstance<ListView>().first()
    private fun rows() = list().adapter.let { a -> (1 until a.count).map { a.getItem(it).toString() } }
    private fun press(id: Int) = views().filterIsInstance<TextView>().first { it.text.toString().substringBefore('\n').substringBefore("  ") == activity.getString(id) && it.hasOnClickListeners() }.performClick()
    private fun tap(name: String) = list().let { it.onItemClickListener!!.onItemClick(it, null, 1 + rows().indexOf(name), 0) }

    private fun loaded(helper: PretendHelper) {
        HelperClient.attached(helper, 5)
        open()
        waitFor("the list") { rows().isNotEmpty() }
    }

    @Test
    fun withoutTheHelperItSaysHowToGetIt() {
        open()
        val shown = texts()
        for (id in listOf(R.string.manage_need_title, R.string.manage_need, R.string.mon_via_computer, R.string.mon_via_shizuku)) assertTrue(activity.getString(id) in shown)
        assertTrue(rows().isEmpty())
        press(R.string.mon_via_computer)
        assertTrue(ShadowAlertDialog.getLatestAlertDialog().isShowing)
        // It arrives while you're looking: the list is there without another tap.
        HelperClient.attached(PretendHelper(), 5)
        waitFor("the list") { rows().isNotEmpty() }
        assertFalse(activity.getString(R.string.manage_need_title) in texts())
    }

    @Test
    fun disablesSeveralAndTakesItBack() {
        val helper = PretendHelper()
        loaded(helper)
        assertEquals(listOf("Meta App Manager", "Netflix Activation"), rows())
        press(R.string.manage_select_all)
        assertTrue(activity.getString(R.string.manage_selected, "2") in texts())
        press(R.string.manage_disable)
        val ask = ShadowAlertDialog.getLatestAlertDialog()
        assertEquals(activity.getString(R.string.manage_ask_many), shadowOf(ask).title)
        assertTrue(shadowOf(ask).message.contains("Netflix Activation"))
        assertTrue("nothing before you said yes", helper.calls.isEmpty())
        ask.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitFor("both off") { rows().isEmpty() }
        assertEquals(listOf("com.facebook.appmanager" to false, "com.netflix.partner.activation" to false), helper.calls)
        assertTrue(activity.getString(R.string.manage_ballast_none) in texts())
        assertTrue(activity.getString(R.string.manage_disabled, "2") in texts())
        press(R.string.manage_undo)
        waitFor("both on again") { rows().size == 2 }
        assertTrue(helper.apps.getValue("com.netflix.partner.activation").enabled)
    }

    @Test
    fun allOfThemWithWhatIsKnown() {
        val helper = PretendHelper()
        loaded(helper)
        press(R.string.manage_tab_all)
        assertEquals(
            listOf("Chrome", "Lost and found", "Meta App Manager", "My notes", "Netflix Activation", "Stubborn", "System UI", activity.getString(R.string.manage_parts), "com.some.overlay"),
            rows(),
        )
        // The locked one explains itself and can't be selected.
        tap("System UI")
        val why = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(shadowOf(why).message.contains(activity.getString(R.string.manage_lock_core)))
        assertEquals(View.GONE, why.getButton(AlertDialog.BUTTON_POSITIVE).visibility)
        why.dismiss()
        // One off, one on, in a single selection.
        tap("Chrome")
        tap("Lost and found")
        assertTrue(activity.getString(R.string.manage_selected, "2") in texts())
        press(R.string.manage_disable)
        val ask = ShadowAlertDialog.getLatestAlertDialog()
        assertEquals(activity.getString(R.string.manage_ask_one, "Chrome"), shadowOf(ask).title)
        assertTrue("says that it's not that harmless", shadowOf(ask).message.contains(activity.getString(R.string.manage_features)))
        ask.dismiss()
        press(R.string.manage_enable)
        waitFor("it's back") { "com.gone" to true in helper.calls && helper.apps.getValue("com.gone").installed }
        // Looking for something: by name or by package.
        waitFor("done") { activity.getString(R.string.manage_enabled, "1") in texts() }
        val search = views().filterIsInstance<EditText>().first()
        search.setText("CHROM")
        assertEquals(listOf("Chrome"), rows())
        search.setText("com.mine")
        assertEquals(listOf("My notes"), rows())
        press(R.string.manage_tab_off)
        assertTrue(texts().any { it.contains(activity.getString(R.string.manage_in_all, "1")) })
    }

    @Test
    fun whatAndroidRefusesComesWithAWayOn() {
        val helper = PretendHelper()
        loaded(helper)
        press(R.string.manage_tab_all)
        tap("Stubborn")
        tap("My notes")
        press(R.string.manage_disable)
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        waitFor("the answer") { shadowOf(ShadowAlertDialog.getLatestAlertDialog()).title == activity.getString(R.string.manage_refused) }
        val d = ShadowAlertDialog.getLatestAlertDialog()
        assertTrue(shadowOf(d).message.contains("Stubborn: Cannot disable a protected package"))
        assertEquals(activity.getString(R.string.app_info), d.getButton(AlertDialog.BUTTON_POSITIVE).text.toString())
        assertFalse("the other one went through", helper.apps.getValue("com.mine").enabled)
    }
}
