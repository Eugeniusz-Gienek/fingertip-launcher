package io.github.eugeniusz_gienek.fingertip

import android.app.AlertDialog
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.Looper
import android.provider.Settings
import io.github.eugeniusz_gienek.fingertip.monitor.HelperClient
import io.github.eugeniusz_gienek.fingertip.monitor.HelperReminder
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
import java.time.Duration

/** One word about the helper after a restart of the phone, and only to those who used it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class HelperReminderTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val notifications get() = shadowOf(app.getSystemService(NotificationManager::class.java))
    private val reminder get() = notifications.getNotification(3)

    @Before
    fun fresh() {
        HelperClient.onChange = null
        HelperClient.forget()
        app.getSharedPreferences("fingertip", Context.MODE_PRIVATE).edit().clear().commit()
        HelperReminder.done(app)
        restart(1)
    }

    private fun restart(count: Int) {
        HelperClient.forget()
        Settings.Global.putInt(app.contentResolver, Settings.Global.BOOT_COUNT, count)
    }

    private fun minutes(minutes: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMinutes(minutes))

    /** The launcher shows up, and some minutes go by. */
    private fun minutesLater() {
        HelperReminder.check(app)
        minutes(4)
    }

    @Test
    fun neverUsedNeverMissed() {
        minutesLater()
        assertNull(reminder)
    }

    @Test
    fun onceAfterEachRestart() {
        HelperReminder.arrived(app)
        restart(2)
        HelperReminder.check(app)
        assertNull(reminder) // it may still come by itself
        minutes(4)
        val n = reminder
        assertNotNull(n)
        assertEquals(MainActivity.ACTION_MONITOR, shadowOf(n.contentIntent).savedIntent.action)
        assertEquals(listOf(R.string.remind_start, R.string.remind_stop).map(app::getString), n.actions.map { it.title.toString() })
        // Swiped away: that was it, until the next time.
        app.getSystemService(NotificationManager::class.java).cancelAll()
        minutesLater()
        assertNull(reminder)
        restart(3)
        minutesLater()
        assertNotNull(reminder)
        // The helper is back: gone, and nothing more to say.
        HelperClient.attached(Binder(), 5)
        HelperReminder.arrived(app)
        assertNull(reminder)
        minutesLater()
        assertNull(reminder)
    }

    @Test
    fun notIfItComesBackByItself() {
        HelperReminder.arrived(app)
        restart(2)
        HelperReminder.check(app)
        minutes(1)
        HelperClient.attached(Binder(), 5)
        HelperReminder.arrived(app)
        minutes(10)
        assertNull(reminder)
    }

    @Test
    fun notIfYouStoppedItYourself() {
        HelperReminder.arrived(app)
        HelperReminder.stopped(app)
        restart(2)
        minutesLater()
        assertNull(reminder)
    }

    @Test
    fun canBeSwitchedOffInTheNotificationAndOnInTheSettings() {
        HelperReminder.arrived(app)
        restart(2)
        minutesLater()
        val stop = shadowOf(reminder.actions[1].actionIntent)
        assertTrue(stop.isBroadcast)
        HelperReminder.NoMoreReminders().onReceive(app, stop.savedIntent)
        assertNull(reminder)
        assertFalse(Store(app).helperReminder)
        restart(3)
        minutesLater()
        assertNull(reminder)

        shadowOf(app.getSystemService(NotificationManager::class.java)).setNotificationsEnabled(true)
        val activity = Robolectric.buildActivity(MainActivity::class.java).setup().get()
        shadowOf(Looper.getMainLooper()).idle()
        activity.showLauncherSettings()
        val d: AlertDialog = ShadowAlertDialog.getLatestAlertDialog()
        val off = app.getString(R.string.remind_item, app.getString(R.string.state_off))
        val i = (0 until d.listView.adapter.count).first { d.listView.adapter.getItem(it).toString() == off }
        shadowOf(d).clickOnItem(i)
        assertTrue(Store(app).helperReminder)
        minutes(4)
        assertNotNull(reminder)
    }

    @Test
    fun theReceiverIsThere() {
        val found = app.packageManager.queryBroadcastReceivers(Intent(app, HelperReminder.NoMoreReminders::class.java), 0)
        assertEquals(1, found.size)
    }
}
