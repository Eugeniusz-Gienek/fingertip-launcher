package io.github.eugeniusz_gienek.fingertip.monitor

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
import java.util.concurrent.Executors

/**
 * Keeps the live notification up to date, every few seconds while the screen is on and not at all while
 * it's off. A foreground service, because the launcher is among the first to go when a big app needs
 * the memory, and that's exactly when you want to see what's going on.
 */
class LiveService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val proc = ProcFs()
    private lateinit var settings: LiveSettings
    private lateinit var notification: LiveNotification
    private var showing = false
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
                val s = HelperClient.live()
                val n = notification.build(s, if (s == null) proc.memInfo() else null, HeatLog.now(this))
                if (watching) getSystemService(NotificationManager::class.java)?.notify(ID, n)
            } catch (e: RuntimeException) {
                Log.w(TAG, "couldn't draw the live notification", e)
            }
            main.post { if (watching) again(settings.seconds * 1000L) }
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
        notification = LiveNotification(this)
        HeatLog.start(this)
        registerReceiver(screen, IntentFilter(Intent.ACTION_SCREEN_ON).apply { addAction(Intent.ACTION_SCREEN_OFF) }, RECEIVER_NOT_EXPORTED)
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_SWIPED) {
            settings.on = false
            Toast.makeText(this, R.string.live_swiped, Toast.LENGTH_LONG).show()
        }
        if (!showing) {
            try {
                // Android wants to see a notification right away; the real numbers follow in a moment.
                startForeground(ID, notification.build(null, proc.memInfo(), HeatLog.now(this)))
                showing = true
            } catch (e: RuntimeException) {
                // Not allowed from the background, say. The launcher tries again when it's back on screen.
                Log.w(TAG, "couldn't start the live notification", e)
                stopSelf()
                return START_NOT_STICKY
            }
        }
        if (!settings.on) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (getSystemService(PowerManager::class.java)?.isInteractive != false) watch() else pause()
        return START_STICKY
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
        worker.execute { nm?.cancel(ID) }
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "FingertipLive"
        private const val ID = 1
        const val ACTION_SWIPED = "swiped"

        /** Starts it, or makes a running one take over changed settings at once. */
        fun start(context: Context) {
            try {
                context.startForegroundService(Intent(context, LiveService::class.java))
            } catch (e: RuntimeException) {
                Log.w(TAG, "couldn't start the live notification", e)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, LiveService::class.java))
        }
    }
}
