package io.github.eugeniusz_gienek.fingertip

import android.content.Context
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StoreTest {

    private val ctx: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun exportImportKeepsEverything() {
        val a = Store(ctx)
        a.addFavourite("p/.A")
        a.addToDock("p/.A")
        a.addToDock("q/.B")
        a.setName("p/.A", "Alpha")
        a.setIconChoice("p/.A", Icons.CUSTOM_MONO)
        a.saveCustomIcon("p/.A", byteArrayOf(1, 2, 3))
        a.textColor = 0xFF336699.toInt()
        a.iconsList = true
        a.dockMono = true
        a.quickScroll = false
        a.listIconSize = 33f
        val json = JSONObject(a.toJson().toString())

        ctx.getSharedPreferences("fingertip", Context.MODE_PRIVATE).edit().clear().commit()
        a.customIconFile("p/.A").delete()

        val b = Store(ctx)
        b.loadJson(json)
        assertEquals(listOf("p/.A"), b.favourites)
        assertEquals(listOf("p/.A", "q/.B"), b.dock)
        assertEquals("Alpha", b.names["p/.A"])
        assertEquals(Icons.CUSTOM_MONO, b.iconChoice["p/.A"])
        assertTrue(b.hasCustomIcon("p/.A"))
        assertEquals(0xFF336699.toInt(), b.textColor)
        assertTrue(b.iconsList)
        assertTrue(b.dockMono)
        assertFalse(b.quickScroll)
        assertEquals(33f, b.listIconSize)

        // ...and it was written through, so the next start reads the same.
        val c = Store(ctx)
        assertEquals(listOf("p/.A", "q/.B"), c.dock)
        assertEquals(0xFF336699.toInt(), c.textColor)
    }

    @Test
    fun olderSetupFilesKeepCurrentLook() {
        val a = Store(ctx)
        a.iconsHome = true
        a.addToDock("p/.A")
        a.loadJson(JSONObject("""{"format":"fingertip-launcher","version":1,"favourites":["x/.X"],"names":{}}"""))
        assertTrue(a.iconsHome)
        assertEquals(listOf("p/.A"), a.dock)
        assertEquals(listOf("x/.X"), a.favourites)
    }

    @Test
    fun dockHasALimitAndMoves() {
        val a = Store(ctx)
        for (i in 0 until Store.MAX_DOCK) assertTrue(a.addToDock("p$i/.A"))
        assertFalse(a.addToDock("extra/.A"))
        a.moveInDock("p1/.A", -1, a.dock.toList())
        assertEquals("p1/.A", a.dock[0])
    }

    @Test
    fun rekeyMovesIconAndPlaces() {
        val a = Store(ctx)
        a.addToDock("p/.Old")
        a.setIconChoice("p/.Old", Icons.MONO)
        a.saveCustomIcon("p/.Old", byteArrayOf(9))
        a.rekey("p/.Old", "p/.New")
        assertEquals(listOf("p/.New"), a.dock)
        assertEquals(Icons.MONO, a.iconChoice["p/.New"])
        assertTrue(a.hasCustomIcon("p/.New"))
    }

    @Test
    fun gestureDefaultsAndRoundTrip() {
        val a = Store(ctx)
        assertEquals(Gesture.of(LauncherAction.APP_LIST), a.gestureUp)
        assertEquals(Gesture.of(LauncherAction.NOTIFICATIONS), a.gestureDown)
        assertEquals(Gesture.of(LauncherAction.LOCK), a.gestureDoubleTap)
        assertEquals(Gesture.NONE, a.gestureLeft)
        assertEquals(Gesture.NONE, a.gestureRight)

        a.gestureLeft = Gesture.ofApp("p/.A")
        a.gestureUp = Gesture.of(LauncherAction.QUICK_SETTINGS)
        a.addToDock(LauncherAction.SETTINGS.key)
        val json = JSONObject(a.toJson().toString())
        ctx.getSharedPreferences("fingertip", Context.MODE_PRIVATE).edit().clear().commit()

        val b = Store(ctx)
        b.loadJson(json)
        assertEquals(Gesture.ofApp("p/.A"), b.gestureLeft)
        assertEquals(Gesture.of(LauncherAction.QUICK_SETTINGS), b.gestureUp)
        assertEquals(listOf(LauncherAction.SETTINGS.key), b.dock)
    }

    @Test
    fun theOldDoubleTapSwitchIsRespected() {
        ctx.getSharedPreferences("fingertip", Context.MODE_PRIVATE).edit().putBoolean("double_tap_lock", false).commit()
        assertEquals(Gesture.NONE, Store(ctx).gestureDoubleTap)

        val a = Store(ctx)
        a.loadJson(JSONObject("""{"format":"sky-launcher","favourites":[],"names":{},"doubleTapLock":true}"""))
        assertEquals(Gesture.of(LauncherAction.LOCK), a.gestureDoubleTap)
    }

    @Test
    fun setupFilesFromSkyLauncherDaysStillImport() {
        val a = Store(ctx)
        a.loadJson(
            JSONObject(
                """{"format":"sky-launcher","favourites":["x/.X","sky:lock"],"dock":["sky:settings"],
                "names":{"sky:alarms":"Wake"}}""",
            ),
        )
        assertEquals(listOf("x/.X", LauncherAction.LOCK.key), a.favourites)
        assertEquals(listOf(LauncherAction.SETTINGS.key), a.dock)
        assertEquals("Wake", a.names[LauncherAction.ALARMS.key])
    }

    @Test
    fun rekeyFollowsGestures() {
        val a = Store(ctx)
        a.gestureRight = Gesture.ofApp("p/.Old")
        assertTrue("p/.Old" in a.storedKeys())
        a.rekey("p/.Old", "p/.New")
        assertEquals(Gesture.ofApp("p/.New"), a.gestureRight)
    }

    @Test
    fun newSettingsRoundTrip() {
        val a = Store(ctx)
        assertEquals(Gesture.of(LauncherAction.ALARMS), a.gestureClockTap)
        assertEquals(Gesture.of(LauncherAction.CALENDAR), a.gestureDateTap)
        assertTrue(a.nextAlarm)
        assertEquals(Store.ALIGN_CENTER, a.homeAlign)
        a.setHidden("p/.A", true)
        a.gestureDateTap = Gesture.NONE
        a.nextAlarm = false
        a.homeAlign = Store.ALIGN_LEFT
        val json = JSONObject(a.toJson().toString())
        ctx.getSharedPreferences("fingertip", Context.MODE_PRIVATE).edit().clear().commit()

        val b = Store(ctx)
        b.loadJson(json)
        assertTrue(b.isHidden("p/.A"))
        assertEquals(Gesture.NONE, b.gestureDateTap)
        assertFalse(b.nextAlarm)
        assertEquals(Store.ALIGN_LEFT, b.homeAlign)

        b.rekey("p/.A", "p/.B")
        assertTrue(b.isHidden("p/.B"))
    }

    @Test
    fun gestureValues() {
        assertEquals(LauncherAction.LOCK, Gesture.actionOf("action:lock"))
        assertEquals("p/.A", Gesture.appKeyOf("app:p/.A"))
        assertFalse(Gesture.isValid("app:"))
        assertFalse(Gesture.isValid("action:nope"))
        assertTrue(Gesture.isValid(Gesture.NONE))
        assertEquals(LauncherAction.SETTINGS, LauncherAction.fromKey("fingertip:settings"))
    }

    @Test
    fun indexLetters() {
        assertEquals("Z", Search.letterOf("Żółw"))
        assertEquals("L", Search.letterOf("Łódź"))
        assertEquals("#", Search.letterOf("1Password"))
        assertEquals("S", Search.letterOf("  signal"))
        assertEquals("С", Search.letterOf("Сигнал"))
        assertEquals("#", Search.letterOf(""))
    }
}
