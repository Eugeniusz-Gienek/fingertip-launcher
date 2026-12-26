package io.github.eugeniusz_gienek.fingertip.monitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.widget.Toast
import io.github.eugeniusz_gienek.fingertip.MainActivity
import io.github.eugeniusz_gienek.fingertip.R
import io.github.eugeniusz_gienek.fingertip.Store

/**
 * A restart of the phone ends the helper, and who remembers to start it again? So if it was in use and
 * hasn't come back a while after the start, there's one notification about it, once per start.
 */
internal object HelperReminder {
    const val CHANNEL = "helper"
    private const val ID = 3

    /** Shizuku can start by itself, but only once the phone is on a Wi-Fi network it trusts. That may take a while. */
    internal const val PATIENCE_MS = 3 * 60_000L

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var waiting: Runnable? = null

    /** Whenever the launcher shows up, which after a restart is right away. */
    fun check(from: Context) {
        val context = from.applicationContext
        if (waiting != null || !due(context)) return
        val again = Runnable {
            waiting = null
            if (due(context)) remind(context)
        }
        waiting = again
        // However late the launcher is, the helper gets a moment to knock.
        main.postDelayed(again, (PATIENCE_MS - SystemClock.elapsedRealtime()).coerceAtLeast(15_000))
    }

    private fun due(context: Context): Boolean {
        val store = Store(context)
        return store.helperUsed && store.helperReminder && !HelperClient.connected && store.helperMissedIn != start(context)
    }

    /** Which start of the phone this is. */
    private fun start(context: Context): Int = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0)

    private fun remind(context: Context) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        createChannel(context)
        if (!LiveNotification.allowed(context, CHANNEL)) return
        Store(context).helperMissedIn = start(context)
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_MONITOR),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getBroadcast(
            context, 0, Intent(context, NoMoreReminders::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            ID,
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ms_monitoring)
                .setContentTitle(context.getString(R.string.remind_title))
                .setContentText(context.getString(R.string.remind_text))
                .setStyle(Notification.BigTextStyle().bigText(context.getString(R.string.remind_text)))
                .setContentIntent(open)
                .addAction(Notification.Action.Builder(null, context.getString(R.string.remind_start), open).build())
                .addAction(Notification.Action.Builder(null, context.getString(R.string.remind_stop), stop).build())
                // It stays until the helper is there (or you swipe it away): a tap alone doesn't start anything.
                .setShowWhen(false)
                .setLocalOnly(true)
                .setGroup(CHANNEL)
                .setCategory(Notification.CATEGORY_REMINDER)
                .build(),
        )
    }

    /** It's here: nothing to remind anyone of, and from now on it counts as something that's used. */
    fun arrived(context: Context) {
        Store(context).apply { if (!helperUsed) helperUsed = true }
        done(context)
    }

    /** Stopped on purpose: no word about it until the phone starts again and it was in use by then. */
    fun stopped(context: Context) {
        Store(context).helperUsed = false
        done(context)
    }

    fun done(context: Context) {
        waiting?.let(main::removeCallbacks)
        waiting = null
        context.getSystemService(NotificationManager::class.java)?.cancel(ID)
    }

    private fun createChannel(context: Context) {
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.remind_channel), NotificationManager.IMPORTANCE_LOW).apply {
            description = context.getString(R.string.remind_explain)
        }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    /** "Stop reminding me", right in the notification. */
    class NoMoreReminders : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            Store(context).helperReminder = false
            done(context)
            Toast.makeText(context, R.string.remind_stopped, Toast.LENGTH_LONG).show()
        }
    }
}
