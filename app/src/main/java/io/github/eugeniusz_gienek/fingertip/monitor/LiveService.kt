package io.github.eugeniusz_gienek.fingertip.monitor

import android.app.Notification
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.util.Log
import android.widget.Toast
import io.github.eugeniusz_gienek.fingertip.R
import io.github.eugeniusz_gienek.fingertip.battery.BatteryLog
import io.github.eugeniusz_gienek.fingertip.battery.BatteryNotification
import io.github.eugeniusz_gienek.fingertip.battery.BatterySettings
import java.util.concurrent.Executors

/**
 * Keeps the live notification and the battery's up to date, every few seconds while the screen is on and not at all while
 * it's off. A foreground service, because the launcher is among the first to go when a big app needs
 * the memory, and that's exactly when you want to see what's going on.
 */
class LiveService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val proc = ProcFs()
    private lateinit var settings: LiveSettings
    private lateinit var notification: LiveNotification
    private lateinit var battery: BatteryNotification

    /** Which of the two this service stands behind; 0 before the first. Android wants one, the other just comes along. */
    private var foreground = 0
    @Volatile private var watching = false

    private val screen = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_SCREEN_OFF) pause() else watch()
        }
    }

    private val tick = Runnable {
        if (!watching) return@Runnable
        worker.execute {
            try {
                draw()
            } catch (e: RuntimeException) {
                Log.w(TAG, "couldn't draw the live notification", e)
            }
            main.post { if (watching) again(settings.seconds * 1000L) }
        }
    }

    private fun draw() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val heat = HeatLog.now(this)
        val lines = if (settings.batteryOn) battery.lines(BatteryLog.session, BatterySettings(this).record, heat) else null
        val together = settings.together
        if (settings.on) {
            val s = HelperClient.live()
            val n = notification.build(s, if (s == null) proc.memInfo() else null, heat, lines.takeIf { together })
            if (watching) nm.notify(ID, n)
        }
        if (lines != null && !together) {
            val n = battery.build(lines, heat)
            if (watching) nm.notify(ID_BATTERY, n)
        }
    }

    private fun again(delay: Long) {
        main.removeCallbacks(tick)
        main.postDelayed(tick, delay)
    }

    override fun onCreate() {
        super.onCreate()
        settings = LiveSettings(this)
        LiveNotification.createChannel(this)
        BatteryNotification.createChannel(this)
        notification = LiveNotification(this)
        battery = BatteryNotification(this)
        HeatLog.start(this)
        registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }, RECEIVER_NOT_EXPORTED)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_OFF -> {
                // Both in one, both gone.
                if (settings.together) settings.batteryOn = false
                settings.on = false
                Toast.makeText(this, R.string.live_switched_off, Toast.LENGTH_LONG).show()
            }
            ACTION_BATTERY_OFF -> {
                settings.batteryOn = false
                Toast.makeText(this, R.string.bat_note_switched_off, Toast.LENGTH_LONG).show()
            }
        }
        // Switched off and never shown: Android still insists on seeing something for a moment.
        val wanted = if (settings.on || !settings.batteryOn && foreground != ID_BATTERY) ID else ID_BATTERY
        if (foreground != wanted) {
            try {
                // Android wants to see a notification right away; the real numbers follow in a moment.
                startForeground(wanted, first(wanted))
                foreground = wanted
            } catch (e: RuntimeException) {
                // Not allowed from the background, say. The launcher tries again when it's back on screen.
                Log.w(TAG, "couldn't start the live notification", e)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        if (!settings.on && !settings.batteryOn) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (settings.batteryOn && BatterySettings(this).record) BatteryLog.start(this)
        BatteryLog.watch(settings.batteryOn) { main.post { if (watching) again(0) } }
        // After whatever is still being drawn, or that would bring it back.
        val nm = getSystemService(NotificationManager::class.java)
        if (!settings.on) worker.execute { nm?.cancel(ID) }
        if (!settings.batteryOn || settings.together) worker.execute { nm?.cancel(ID_BATTERY) }
        if (getSystemService(PowerManager::class.java)?.isInteractive != false) watch() else pause()
        return START_STICKY
    }

    /** With painters of its own: the usual ones may be busy on the other thread. */
    private fun first(id: Int): Notification {
        val heat = HeatLog.now(this)
        if (id == ID) return LiveNotification(this).build(null, proc.memInfo(), heat)
        return BatteryNotification(this).run { build(lines(BatteryLog.session, BatterySettings(this@LiveService).record, heat), heat) }
    }

    private fun watch() {
        watching = true
        again(0)
    }

    private fun pause() {
        watching = false
        main.removeCallbacks(tick)
    }

    override fun onDestroy() {
        pause()
        unregisterReceiver(screen)
        stopForeground(STOP_FOREGROUND_REMOVE)
        // Last in the queue, so nothing that's still being drawn can bring it back.
        val nm = getSystemService(NotificationManager::class.java)
        worker.execute {
            nm?.cancel(ID)
            nm?.cancel(ID_BATTERY)
        }
        worker.shutdown()
        BatteryLog.watch(false)
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FingertipLive"
        private const val ID = 1
        private const val ID_BATTERY = 2
        const val ACTION_OFF = "off"
        const val ACTION_BATTERY_OFF = "battery_off"

        /** Starts it, or makes a running one take over changed settings at once. */
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, LiveService::class.java))
            } catch (e: RuntimeException) {
                Log.w(TAG, "couldn't start the live notification", e)
            }
        }

        /** After switching one of the two on or off: starts, changes or stops the service, whatever it takes. */
        fun follow(context: Context) {
            val settings = LiveSettings(context)
            if (settings.on || settings.batteryOn) start(context) else context.stopService(Intent(context, LiveService::class.java))
        }
    }

    /**
     * An update ends the launcher, and Android only starts it again when someone goes back to the home screen. That can
     * take a while, so this brings back the notifications and the battery record right away.
     */
    class AfterUpdate : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent?) {
            if (intent?.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
            val app = context.applicationContext
            if (BatterySettings(app).record) BatteryLog.start(app)
            val settings = LiveSettings(app)
            if (settings.on || settings.batteryOn) start(app)
        }
    }
}
