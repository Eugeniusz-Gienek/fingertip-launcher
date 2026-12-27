package io.github.eugeniusz_gienek.fingertip.battery

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.icu.text.NumberFormat
import android.os.BatteryManager
import io.github.eugeniusz_gienek.fingertip.MainActivity
import io.github.eugeniusz_gienek.fingertip.R
import io.github.eugeniusz_gienek.fingertip.monitor.Badge
import io.github.eugeniusz_gienek.fingertip.monitor.Formats
import io.github.eugeniusz_gienek.fingertip.monitor.HeatLog
import io.github.eugeniusz_gienek.fingertip.monitor.LiveService
import io.github.eugeniusz_gienek.fingertip.monitor.LiveSettings
import io.github.eugeniusz_gienek.fingertip.monitor.LiveStatus
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * The battery in a few lines: [now] on top, [average] below, and in the big version the [rest] too. If it's too
 * early for some of them, [why] says what that's about.
 */
internal class BatteryLines(
    val now: String, val average: String, val rest: List<String>, /** Wall clock, ms; 0 if unknown. */ val since: Long, val why: String? = null,
) {
    /** Everything but the first line. */
    val below: String get() = (listOf(average) + rest).filter { it.isNotEmpty() }.joinToString("\n")
}

/**
 * The battery as a notification: what it gives or takes right now, the averages since the cable was last
 * in or out, and how long it will last.
 *
 * Not thread-safe: one thread builds.
 */
internal class BatteryNotification(private val context: Context) {
    private val settings = LiveSettings(context)
    private val formats = Formats(context)
    private val badge by lazy { Badge(context.resources.displayMetrics.density) }
    private val locale: Locale get() = context.resources.configuration.locales[0] ?: Locale.getDefault()

    /** [s]: null as long as there's no record to go by. [recording]: is one being kept? */
    fun lines(s: Session?, recording: Boolean, heat: HeatLog.Now): BatteryLines {
        val current = heat.amps?.let { sign(heat) + milliamps(it * 1_000_000) }
            ?: heat.level.takeIf { it >= 0 }?.let { formats.percent(it.toFloat(), 0) } ?: ""
        val left = if (heat.charging) 0 else s?.lasts(heat.level) ?: 0
        val full = if (heat.charging) context.getSystemService(BatteryManager::class.java)?.computeChargeTimeRemaining() ?: -1 else -1
        val now = when {
            left > 0 -> context.getString(R.string.bat_note_now_left, current, hours(left))
            full > 0 -> context.getString(R.string.bat_note_now_full, current, hours(full))
            else -> context.getString(R.string.bat_note_now, current)
        }
        val all = s?.all
        val average = when {
            !recording -> context.getString(R.string.bat_note_need_record)
            all == null || !s.clear.all -> context.getString(R.string.bat_note_average, early)
            else -> context.getString(R.string.bat_note_average, flow(s, all)) + if (s.tells) " (" + sign(all.used) + milliamps(all.used) + "h)" else ""
        }
        // A line that's missing makes you wonder, so one without a number says that it's too early.
        val on = if (s?.clear?.on == true) flow(s, s.on) else null
        val off = if (s?.clear?.off == true) flow(s, s.off) else null
        val averages = if (recording) listOf(context.getString(R.string.bat_note_on, on ?: early), context.getString(R.string.bat_note_off, off ?: early)) else emptyList()
        val rest = listOfNotNull(source(context, heat)) + averages
        val why = if (recording && (on == null || off == null || s?.clear?.all != true)) context.getString(R.string.bat_early_why) else null
        return BatteryLines(now, average, rest, s?.since ?: 0, why)
    }

    private fun sign(heat: HeatLog.Now) = when {
        heat.charging -> "+"
        // Plugged in and not charging, it can go either way, and phones don't agree on how to say which.
        heat.source != 0 -> ""
        else -> MINUS
    }

    private val early get() = context.getString(R.string.bat_early)

    /** "−81 mA · −1.7%/h" */
    private fun flow(s: Session, p: Part): String = listOfNotNull(
        if (s.tells) sign(p.rate) + milliamps(p.rate) else null,
        sign(p.rate) + context.getString(R.string.bat_per_hour, formats.percent(abs(s.percent(p.rate)).toFloat(), 1)),
    ).joinToString(DOT)

    /** Used is less in the battery. */
    private fun sign(used: Double) = if (used > 0) MINUS else if (used < 0) "+" else ""

    private fun milliamps(micro: Double): String = NumberFormat.getIntegerInstance(locale).format((abs(micro) / 1000).roundToInt()) + " mA"

    /** "40 min", "4 hr, 20 min", "56 hr": no days, they'd take more room than they're worth here. */
    private fun hours(ms: Long): String = when {
        ms >= 86_400_000 -> formats.hours((ms / 3_600_000.0).roundToInt())
        else -> formats.duration(ms / 60_000 * 60_000)
    }

    fun build(lines: BatteryLines, heat: HeatLog.Now): Notification {
        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_BATTERY),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val off = PendingIntent.getService(
            context, 0, Intent(context, LiveService::class.java).setAction(LiveService.ACTION_BATTERY_OFF),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(status(heat))
            .setContentTitle(lines.now)
            .setContentText(lines.average)
            .setStyle(Notification.BigTextStyle().bigText(listOfNotNull(lines.below, lines.why).joinToString("\n")))
            // How long that has been going on counts up in the header, without anyone having to redraw it.
            .setWhen(lines.since)
            .setShowWhen(lines.since > 0)
            .setUsesChronometer(lines.since > 0)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, context.getString(R.string.live_off), off).build())
            .setDeleteIntent(off)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setLocalOnly(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setGroup(CHANNEL) // or Android puts it into one bundle with the live one, folded up
            .setVisibility(Notification.VISIBILITY_PUBLIC) // nothing secret about a battery
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    private fun status(heat: HeatLog.Now) = when (settings.batteryStatus) {
        LiveStatus.TEMPERATURE -> heat.celsius?.let { badge.icon("${it.roundToInt()}°") }
        LiveStatus.ICON -> null
        else -> heat.level.takeIf { it >= 0 }?.let { badge.icon(it.toString(), battery = true) }
    } ?: android.graphics.drawable.Icon.createWithResource(context, R.drawable.ms_battery_full)

    companion object {
        /** "Wireless charger", or that it's there but gives nothing: full, say, or told to stop at 80%. */
        fun source(context: Context, heat: HeatLog.Now): String? {
            val name = context.getString(Source.name(heat.source) ?: return null)
            return if (heat.charging) name else context.getString(R.string.source_idle, name)
        }

        const val CHANNEL = "battery"
        private const val DOT = " · "
        private const val MINUS = "−"

        /** Quiet, but visible in the status bar. */
        fun createChannel(context: Context) {
            val channel = NotificationChannel(CHANNEL, context.getString(R.string.bat_note_title), NotificationManager.IMPORTANCE_LOW).apply {
                description = context.getString(R.string.bat_note_explain)
                setShowBadge(false)
            }
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }
    }
}
