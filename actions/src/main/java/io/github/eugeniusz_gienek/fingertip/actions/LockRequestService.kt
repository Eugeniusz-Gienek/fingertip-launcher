package io.github.eugeniusz_gienek.fingertip.actions

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.RemoteException

/**
 * The launcher binds here and sends MSG_LOCK or MSG_POWER_MENU; the reply says whether it was
 * done or the accessibility service still needs switching on. Requests from any app other than the
 * launcher (checked by package name, so it also works when the two are signed differently,
 * e.g. built by F-Droid) are ignored.
 *
 * Protocol (duplicated in the launcher's LockPlugin.kt): 1 = lock, 4 = power menu (since 1.2);
 * replies 2 = done, 3 = not enabled.
 */
class LockRequestService : Service() {

    private val messenger by lazy {
        Messenger(Handler(Looper.getMainLooper()) { msg ->
            handle(msg)
            true
        })
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    private fun handle(msg: Message) {
        if (!isAllowed(msg.sendingUid)) return
        val done = when (msg.what) {
            MSG_LOCK -> LockService.lock()
            MSG_POWER_MENU -> LockService.powerMenu()
            else -> return
        }
        val reply = if (done) MSG_DONE else MSG_NOT_ENABLED
        try {
            msg.replyTo?.send(Message.obtain(null, reply))
        } catch (e: RemoteException) {
            // the launcher went away; nothing to tell
        }
    }

    private fun isAllowed(uid: Int): Boolean =
        packageManager.getPackagesForUid(uid)?.any { it in ALLOWED_CALLERS } == true

    private companion object {
        const val MSG_LOCK = 1
        const val MSG_DONE = 2
        const val MSG_NOT_ENABLED = 3
        const val MSG_POWER_MENU = 4
        val ALLOWED_CALLERS = setOf("io.github.eugeniusz_gienek.fingertip")
    }
}
