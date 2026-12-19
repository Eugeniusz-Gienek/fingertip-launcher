package io.github.eugeniusz_gienek.fingertip

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger

/**
 * Talks to the optional "Fingertip Actions" plugin app, which holds the accessibility service
 * needed to lock the screen. Keeping that in a separate app means the launcher itself needs no
 * special permissions (and its updates don't trip Play Protect).
 */
class LockPlugin(private val context: Context) {

    enum class Result { DONE, NOT_INSTALLED, NOT_ENABLED, FAILED, OUTDATED }

    /** The plugin's version code, or null when it isn't installed. */
    private fun installedVersion(): Long? = try {
        context.packageManager.getPackageInfo(PACKAGE, PackageManager.PackageInfoFlags.of(0)).longVersionCode
    } catch (e: PackageManager.NameNotFoundException) {
        null
    }

    /** Asks the plugin to lock the screen; [onResult] runs on the main thread. */
    fun lock(onResult: (Result) -> Unit) = request(MSG_LOCK, 1, onResult)

    /** Asks the plugin to open the power menu (needs plugin 1.2); [onResult] runs on the main thread. */
    fun powerMenu(onResult: (Result) -> Unit) = request(MSG_POWER_MENU, POWER_MENU_SINCE, onResult)

    private fun request(what: Int, sinceVersion: Long, onResult: (Result) -> Unit) {
        val version = installedVersion()
        if (version == null) {
            onResult(Result.NOT_INSTALLED)
            return
        }
        // An older plugin would just ignore the request, and we'd wait for nothing.
        if (version < sinceVersion) {
            onResult(Result.OUTDATED)
            return
        }
        val main = Handler(Looper.getMainLooper())
        var done = false
        lateinit var connection: ServiceConnection

        fun finish(result: Result) {
            if (done) return
            done = true
            try {
                context.unbindService(connection)
            } catch (e: IllegalArgumentException) {
                // wasn't bound
            }
            onResult(result)
        }

        val replies = Messenger(Handler(Looper.getMainLooper()) { msg ->
            finish(if (msg.what == MSG_DONE) Result.DONE else Result.NOT_ENABLED)
            true
        })
        connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val binder = service ?: return finish(Result.FAILED)
                try {
                    Messenger(binder).send(Message.obtain(null, what).apply { replyTo = replies })
                } catch (e: Exception) {
                    finish(Result.FAILED)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {}
        }

        val intent = Intent().setComponent(ComponentName(PACKAGE, "$PACKAGE.LockRequestService"))
        val bound = try {
            context.bindService(intent, connection, Context.BIND_AUTO_CREATE)
        } catch (e: SecurityException) {
            false
        }
        if (!bound) {
            finish(Result.FAILED)
            return
        }
        main.postDelayed({ finish(Result.FAILED) }, 2000)
    }

    companion object {
        const val PACKAGE = "io.github.eugeniusz_gienek.fingertip.actions"
        const val PLUGIN_NAME = "Fingertip Actions"
        const val DOWNLOAD_URL = "https://github.com/Eugeniusz-Gienek/fingertip-launcher/releases/latest"

        /** Plugin version name that first had the power menu (version code [POWER_MENU_SINCE]). */
        const val POWER_MENU_SINCE_NAME = "1.0.0"
        private const val POWER_MENU_SINCE = 1L

        // protocol shared with lock/…/LockRequestService.kt
        private const val MSG_LOCK = 1
        private const val MSG_DONE = 2
        private const val MSG_POWER_MENU = 4
    }
}
