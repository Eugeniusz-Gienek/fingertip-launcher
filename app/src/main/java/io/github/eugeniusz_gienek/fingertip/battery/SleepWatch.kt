package io.github.eugeniusz_gienek.fingertip.battery

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.Toast
import io.github.eugeniusz_gienek.fingertip.MainActivity
import io.github.eugeniusz_gienek.fingertip.R
import io.github.eugeniusz_gienek.fingertip.Store
import io.github.eugeniusz_gienek.fingertip.monitor.Formats
import io.github.eugeniusz_gienek.fingertip.monitor.HelperClient
import io.github.eugeniusz_gienek.fingertip.monitor.LiveNotification
import io.github.eugeniusz_gienek.fingertip.monitor.Wakefulness
import io.github.eugeniusz_gienek.fingertip.monitor.Waker

/** Why somebody keeps the phone awake, judging by what the wake lock is called: in short, and what to do about it. */
internal enum class Cause(val short: Int, val advice: Int) {
    HOME_ASSISTANT(R.string.wake_ha, R.string.wake_ha_do),
    ENDLESS(R.string.wake_endless, R.string.wake_endless_do),
    SOUND(R.string.wake_sound, R.string.wake_sound_do),
    LOCATION(R.string.wake_location, R.string.wake_location_do),
    WORK(R.string.wake_work, R.string.wake_work_do),
    OTHER(R.string.wake_other, R.string.wake_other_do);

    companion object {
        private val sound = Regex("^Audio|MediaPlayer|ExoPlayer|MediaSession", RegexOption.IGNORE_CASE)
        private val location = Regex("location|gnss|gps|^nlp", RegexOption.IGNORE_CASE)
        private val work = Regex("^\\*(job|sync|alarm|walarm|expedited)|^WorkManager")

        fun of(waker: Waker): Cause = when {
            // WorkManager's lock for work that runs in the foreground, for as long as it runs.
            "ProcessorForegroundLck" in waker.name ->
                if (waker.packageName.orEmpty().startsWith("io.homeassistant.companion.android")) HOME_ASSISTANT else ENDLESS
            sound.containsMatchIn(waker.name) -> SOUND
            location.containsMatchIn(waker.name) -> LOCATION
            work.containsMatchIn(waker.name) -> WORK
            else -> OTHER
        }
    }
}

/**
 * Notices when the phone hardly sleeps although the screen is off, which empties the battery without anybody
 * using it. Goes by the battery record, so it works only while that's on; who it was is up to the helper.
 */
internal object SleepWatch {
    const val CHANNEL = "sleep"
    private const val ID = 4

    /** Below that there's something to look into; below the other one it's worth a word. */
    const val GOOD = 0.7f
    private const val BAD = 0.2f

    /** Screen off and unplugged for at least this long, or it's too early to tell. */
    const val ENOUGH_MS = 60 * 60_000L
    private const val NIGHT_MS = 4 * 60 * 60_000L
    private const val DAY_MS = 24 * 60 * 60_000L

    private var looked = 0L

    /** Off the cable, during the last day at most: the time with the screen off and how much of it was sleep. */
    fun lately(samples: List<Sample>): Part {
        val last = samples.lastOrNull() ?: return Part()
        if (last.plugged) return Part()
        var start = samples.lastIndex
        while (start > 0 && !samples[start - 1].plugged && last.time - samples[start - 1].time < DAY_MS) start--
        return BatteryMath.flow(samples.subList(start, samples.size)).second
    }

    fun bad(off: Part) = off.ms >= NIGHT_MS && off.asleep < off.ms * BAD

    /** Who to blame, if there's somebody who did it for most of [off]. */
    fun culprit(found: Wakefulness?, off: Long): Waker? =
        found?.apps?.firstOrNull { it.packageName != null && it.longest >= minOf(off, maxOf(found.screenOff, ENOUGH_MS)) / 2 }

    /** The screen has just gone on. On the recorder's thread, so it may take a moment. */
    fun check(context: Context, samples: () -> List<Sample>) {
        val now = System.currentTimeMillis()
        if (now - looked in 0 until ENOUGH_MS / 2) return
        looked = now
        val store = Store(context)
        if (!store.sleepAlert || !LiveNotification.allowed(context, CHANNEL)) return
        val ago = now - store.sleepToldAt
        if (ago in 0 until DAY_MS * 5 / 6) return
        val off = lately(samples())
        if (!bad(off)) return
        val who = culprit(HelperClient.wakefulness(), off.ms)
        // Music or a podcast in the pocket is what the phone is for.
        if (who != null && Cause.of(who) == Cause.SOUND) return
        // The same story again is worth telling once a week.
        val name = who?.packageName ?: ""
        if (ago in 0 until 7 * DAY_MS && name == store.sleepTold) return
        store.sleepToldAt = now
        store.sleepTold = name
        tell(context, off, who)
    }

    private fun tell(context: Context, off: Part, who: Waker?) {
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.sleep_channel), NotificationManager.IMPORTANCE_LOW).apply {
                description = context.getString(R.string.sleep_channel_text)
                setShowBadge(false)
            },
        )
        val formats = Formats(context)
        val time = formats.duration(off.ms / 60_000 * 60_000)
        val slept = formats.percent(off.asleep * 100f / off.ms, 0)
        val words = context.getString(R.string.sleep_note_text, time, slept) + " " +
            if (who != null) context.getString(R.string.sleep_note_who, who.ownLabel) else context.getString(R.string.sleep_note_unknown)
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_BATTERY),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getBroadcast(
            context, 0, Intent(context, NoMore::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        manager.notify(
            ID,
            Notification.Builder(context, CHANNEL)
                .setSmallIcon(R.drawable.ms_battery_full)
                .setContentTitle(context.getString(R.string.sleep_note_title))
                .setContentText(words)
                .setStyle(Notification.BigTextStyle().bigText(words))
                .setContentIntent(open)
                .setAutoCancel(true)
                .addAction(Notification.Action.Builder(null, context.getString(R.string.sleep_note_look), open).build())
                .addAction(Notification.Action.Builder(null, context.getString(R.string.sleep_note_stop), stop).build())
                .setShowWhen(false)
                .setLocalOnly(true)
                .setGroup(CHANNEL)
                .setCategory(Notification.CATEGORY_STATUS)
                .build(),
        )
    }

    /** You've seen it: the battery screen says the same and more. */
    fun done(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(ID)
    }

    /** For tests, which share one process. */
    internal fun forget() {
        looked = 0
    }

    /** "Stop telling me", right in the notification. */
    class NoMore : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            Store(context).sleepAlert = false
            done(context)
            Toast.makeText(context, R.string.sleep_stopped, Toast.LENGTH_LONG).show()
        }
    }
}
