package io.github.eugeniusz_gienek.fingertip.monitor

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Icon
import android.icu.util.MeasureUnit
import android.os.PowerManager
import android.os.UserHandle
import android.view.View
import android.widget.RemoteViews
import io.github.eugeniusz_gienek.fingertip.MainActivity
import io.github.eugeniusz_gienek.fingertip.R
import io.github.eugeniusz_gienek.fingertip.Store
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Draws "What's running" as a notification. Texts are ordinary text views, so they follow the phone's
 * font size and its light or dark look; graph and meters are small pictures that are painted over
 * again and again instead of making new ones every few seconds.
 *
 * Not thread-safe: one thread builds.
 */
internal class LiveNotification(private val context: Context) {
    private val settings = LiveSettings(context)
    private val formats = Formats(context)
    private val colors = ColorSlots(Protocol.LIVE_APPS)
    private val density = context.resources.displayMetrics.density
    private val launcherApps = context.getSystemService(LauncherApps::class.java)
    private val names = HashMap<Int, String>()
    private var namesFrom = 0L

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val digits = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        xfermode = PorterDuffXfermode(PorterDuff.Mode.CLEAR)
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-condensed", Typeface.BOLD)
    }

    private val bounds = Rect()

    /** The two looks. Apps have the same colours in both; they're always written next to their names too. */
    private class Look(val ink: Int, val track: Int, val line: Int, val system: Int, val others: Int)

    private val dark = Look(MonitorColors.INK, 0x33FFFFFF, 0x33FFFFFF, MonitorColors.SYSTEM, Color.rgb(84, 96, 98))
    private val light = Look(Color.rgb(32, 40, 41), 0x22000000, 0x22000000, Color.rgb(121, 135, 137), Color.rgb(184, 194, 195))

    private class Picture(density: Float, widthDp: Int, heightDp: Int) {
        val bitmap: Bitmap = Bitmap.createBitmap((widthDp * density).roundToInt(), (heightDp * density).roundToInt(), Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        fun clear() = bitmap.eraseColor(Color.TRANSPARENT)
    }

    private val smallGraph by lazy { Picture(density, 84, 34) }
    private val bigGraph by lazy { Picture(density, 280, 76) }
    private val ramMeter by lazy { Picture(density, 160, 12) }
    private val swapMeter by lazy { Picture(density, 160, 12) }
    private val number by lazy { Picture(density, 24, 24) }

    // ---------------------------------------------------------------- building

    /** [s]: from the helper, null without it. [own]: what the launcher can read by itself. */
    fun build(s: Snapshot?, own: ProcFs.MemInfo?, heat: HeatLog.Now): Notification {
        val look = if (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES) dark else light
        val total = s?.memoryTotal ?: own?.total ?: 0
        val used = total - (s?.memoryAvailable ?: own?.available ?: 0)
        val swapTotal = s?.swapTotal ?: own?.swapTotal ?: 0
        val swapUsed = swapTotal - (s?.swapFree ?: own?.swapFree ?: 0)

        val named = s?.series.orEmpty().filter { it.app != Recorder.SYSTEM }
        val slots = colors.update(named.map { it.app })
        fun colorOf(app: Int) = slots[app]?.let { MonitorColors.APPS[it] } ?: look.system

        val cpu = s?.let { context.getString(R.string.mon_cpu) + " " + formats.percent(it.cpuNow, 0) }
        val swap = if (swapTotal > 0) context.getString(R.string.mon_swap) + " " + formats.size(swapUsed) else null
        val temperature = heat.celsius?.let(formats::celsius)
        val power = heat.watts?.let { (if (heat.charging) "+" else "") + formats.measure(it, MeasureUnit.WATT, 1) }
        val battery = if (settings.battery) listOfNotNull(temperature, power) else emptyList()
        val slowed = when {
            !settings.battery -> null
            heat.throttling >= PowerManager.THERMAL_STATUS_SEVERE -> context.getString(R.string.mon_heat_severe)
            heat.throttling >= PowerManager.THERMAL_STATUS_LIGHT -> context.getString(R.string.mon_heat_light)
            else -> null
        }
        val hint = if (s == null) context.getString(R.string.live_need_helper) else null
        val top = if (settings.apps) s?.apps.orEmpty() else emptyList()

        // ---- collapsed: the headline, one line with the rest, a tiny graph
        val small = RemoteViews(context.packageName, R.layout.live_small)
        val first = top.firstOrNull()?.let { name(it) + " " + formats.percent(it.cpuNow, 0) }
        // One line and not much room: how much there is altogether is in the big version.
        val brief = context.getString(R.string.mon_ram) + " " + formats.size(used)
        val rest = listOfNotNull(if (settings.memory) brief else null) + battery + listOfNotNull(if (settings.memory) swap else null)
        if (cpu != null) {
            small.setTextViewText(R.id.live_title, listOfNotNull(cpu, first).joinToString(DOT))
            small.setTextViewText(R.id.live_line, rest.joinToString(DOT))
            small.setViewVisibility(R.id.live_line, if (rest.isEmpty()) View.GONE else View.VISIBLE)
        } else {
            small.setTextViewText(R.id.live_title, rest.ifEmpty { listOf(brief) }.joinToString(DOT))
            small.setTextViewText(R.id.live_line, hint)
        }
        val graph = s != null && settings.graph
        small.setViewVisibility(R.id.live_graph, if (graph) View.VISIBLE else View.GONE)

        // ---- expanded: everything that's switched on
        val big = RemoteViews(context.packageName, R.layout.live_big)
        big.setTextViewText(R.id.live_title, (listOfNotNull(cpu) + battery).ifEmpty { listOf(context.getString(R.string.mon_title)) }.joinToString(DOT))
        val line = hint ?: slowed
        big.setTextViewText(R.id.live_line, line ?: "")
        big.setViewVisibility(R.id.live_line, if (line == null) View.GONE else View.VISIBLE)
        big.setViewVisibility(R.id.live_ram, if (settings.memory) View.VISIBLE else View.GONE)
        big.setViewVisibility(R.id.live_swap, if (settings.memory && swapTotal > 0) View.VISIBLE else View.GONE)
        if (settings.memory) {
            big.setTextViewText(R.id.live_ram_value, formats.size(used) + " / " + formats.size(total))
            big.setImageViewBitmap(R.id.live_ram_meter, meter(ramMeter, if (total > 0) used.toFloat() / total else 0f, look))
            if (swapTotal > 0) {
                big.setTextViewText(R.id.live_swap_value, formats.size(swapUsed) + " / " + formats.size(swapTotal))
                big.setImageViewBitmap(R.id.live_swap_meter, meter(swapMeter, swapUsed.toFloat() / swapTotal, look))
            }
        }
        big.setViewVisibility(R.id.live_graph_part, if (graph) View.VISIBLE else View.GONE)
        if (graph) {
            val system = s!!.series.firstOrNull { it.app == Recorder.SYSTEM }?.cpu ?: FloatArray(s.sliceEnds.size)
            val shown = named.filter { it.app in slots }.sortedBy { slots.getValue(it.app) }
            val others = FloatArray(s.total.size) { i -> max(0f, s.total[i] - system[i] - shown.sumOf { it.cpu[i].toDouble() }.toFloat()) }
            val layers = listOf(Layer(look.system, system), Layer(look.others, others)) + shown.map { Layer(colorOf(it.app), it.cpu) }
            val scale = StackView.scaleFor(s.total.maxOrNull() ?: 0f)
            small.setImageViewBitmap(R.id.live_graph, stack(smallGraph, s, layers, scale, null))
            big.setImageViewBitmap(R.id.live_graph, stack(bigGraph, s, layers, scale, look))
            big.setTextViewText(R.id.live_scale, formats.percent(scale, 0))
            big.setTextViewText(R.id.live_zero, formats.percent(0f, 0))
        }
        APP_ROWS.forEachIndexed { i, row ->
            val a = top.getOrNull(i)
            big.setViewVisibility(row.row, if (a == null) View.GONE else View.VISIBLE)
            if (a == null) return@forEachIndexed
            big.setInt(row.color, "setColorFilter", colorOf(a.app))
            big.setTextViewText(row.name, name(a))
            big.setTextViewText(row.value, formats.percent(a.cpuNow, 0))
        }

        val open = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java).setAction(MainActivity.ACTION_MONITOR),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val off = PendingIntent.getService(
            context, 0, Intent(context, LiveService::class.java).setAction(LiveService.ACTION_OFF),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(context, CHANNEL)
            .setSmallIcon(status(s, if (total > 0) used * 100f / total else null, heat))
            .setStyle(Notification.DecoratedCustomViewStyle())
            .setCustomContentView(small)
            .setCustomBigContentView(big)
            .setContentIntent(open)
            // Android 13 doesn't let you swipe it away, and later ones not always.
            .addAction(Notification.Action.Builder(null, context.getString(R.string.live_off), off).build())
            .setDeleteIntent(off)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setLocalOnly(true)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_SECRET) // which apps you use is nobody's business on the lock screen
            .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
    }

    /** The app's name as the launcher shows it. Asked again now and then: it may have been renamed. */
    private fun name(a: AppUsage): String {
        if (a.app == Recorder.SYSTEM) return context.getString(R.string.mon_system)
        val time = System.nanoTime()
        if (time - namesFrom > NAMES_KEPT_NS) {
            names.clear()
            namesFrom = time
        }
        return names.getOrPut(a.app) {
            val own = a.packageName?.let { p ->
                try {
                    launcherApps?.getActivityList(p, UserHandle.getUserHandleForUid(a.app))?.firstOrNull()
                } catch (e: RuntimeException) {
                    null // a profile that's locked or gone
                }
            }
            val label = own?.let { Store(context).names[it.componentName.flattenToShortString()] ?: it.label?.toString()?.trim() }
            val user = a.app / Recorder.PER_USER
            (label?.ifEmpty { null } ?: a.ownLabel) + if (user == 0) "" else " ($user)"
        }
    }

    // ---------------------------------------------------------------- painting

    private fun stack(p: Picture, s: Snapshot, layers: List<Layer>, scale: Float, grid: Look?): Bitmap {
        p.clear()
        val plot = RectF(0f, 0f, p.bitmap.width.toFloat(), p.bitmap.height.toFloat())
        if (grid != null) {
            paint.color = grid.line
            for (y in listOf(0f, plot.height() / 2, plot.height() - density)) p.canvas.drawRect(0f, y, plot.right, y + density, paint)
        }
        drawStack(p.canvas, plot, scale, s.sliceStarts, s.sliceEnds, layers, density * if (grid != null) 1f else 0.5f, paint)
        return p.bitmap
    }

    private fun meter(p: Picture, fraction: Float, look: Look): Bitmap {
        p.clear()
        val step = 6 * density
        val count = floor(p.bitmap.width / step).toInt()
        for (i in 0 until count) {
            paint.color = if (i < fraction * count) look.ink else look.track
            p.canvas.drawRect(i * step, 0f, i * step + 3 * density, p.bitmap.height.toFloat(), paint)
        }
        return p.bitmap
    }

    /**
     * The status bar only takes the shape of an icon, not its colours. So the digits are cut out of a
     * badge: bare ones next to the clock look like its seconds.
     */
    private fun status(s: Snapshot?, ram: Float?, heat: HeatLog.Now): Icon {
        val text = when (settings.status) {
            LiveStatus.CPU -> s?.cpuNow?.roundToInt()?.toString()
            LiveStatus.RAM -> ram?.roundToInt()?.toString()
            LiveStatus.TEMPERATURE -> heat.celsius?.roundToInt()?.let { "$it°" }
            LiveStatus.ICON -> null
        } ?: return Icon.createWithResource(context, R.drawable.ms_monitoring)
        number.clear()
        val side = number.bitmap.width.toFloat()
        paint.color = Color.WHITE
        number.canvas.drawRoundRect(0f, side * 0.04f, side, side * 0.96f, side * 0.2f, side * 0.2f, paint)
        val room = side * 0.86f
        digits.textScaleX = 1f
        digits.textSize = side * 0.98f // digits are about 0.7 of that
        val width = digits.measureText(text)
        if (width > room) digits.textScaleX = room / width
        // Squeezing has its limits; past them the digits get smaller.
        if (digits.textScaleX < 0.75f) {
            digits.textSize *= digits.textScaleX / 0.75f
            digits.textScaleX = 0.75f
        }
        digits.getTextBounds(text, 0, text.length, bounds)
        number.canvas.drawText(text, side / 2, side / 2 - bounds.exactCenterY(), digits)
        return Icon.createWithBitmap(number.bitmap)
    }

    private class AppRow(val row: Int, val color: Int, val name: Int, val value: Int)

    companion object {
        const val CHANNEL = "live"
        private const val DOT = " · "
        private const val NAMES_KEPT_NS = 60_000_000_000L
        private val APP_ROWS = listOf(
            AppRow(R.id.live_app1, R.id.live_app1_color, R.id.live_app1_name, R.id.live_app1_value),
            AppRow(R.id.live_app2, R.id.live_app2_color, R.id.live_app2_name, R.id.live_app2_value),
            AppRow(R.id.live_app3, R.id.live_app3_color, R.id.live_app3_name, R.id.live_app3_value),
        )

        /** Quiet, but visible in the status bar. */
        fun createChannel(context: Context) {
            val channel = NotificationChannel(CHANNEL, context.getString(R.string.live_title), NotificationManager.IMPORTANCE_LOW).apply {
                description = context.getString(R.string.live_explain)
                setShowBadge(false)
            }
            context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
        }

        /** Would Android show it? */
        fun allowed(context: Context): Boolean {
            val nm = context.getSystemService(NotificationManager::class.java) ?: return false
            return nm.areNotificationsEnabled() && nm.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
        }
    }
}
