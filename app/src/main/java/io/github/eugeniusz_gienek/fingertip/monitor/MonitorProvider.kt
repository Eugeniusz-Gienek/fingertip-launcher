package io.github.eugeniusz_gienek.fingertip.monitor

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.Process

/**
 * The door the helper knocks on: it has no other way to hand its Binder to the launcher. Only
 * "shell" (adb) and root get in; apps can't hold the permission in the manifest, and the uid is
 * checked here as well. There's no data behind it.
 */
class MonitorProvider : ContentProvider() {

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        val uid = Binder.getCallingUid()
        if (uid != SystemCalls.SHELL && uid != Process.ROOT_UID) throw SecurityException("not for uid $uid")
        return when (method) {
            Protocol.CALL_ATTACH -> {
                val binder = extras?.getBinder(Protocol.KEY_BINDER) ?: return null
                if (extras.getInt(Protocol.KEY_VERSION) != Protocol.VERSION) return null
                HelperClient.attached(binder, extras.getInt(Protocol.KEY_PID))
                context?.let(HelperReminder::arrived)
                Bundle().apply { putBinder(Protocol.KEY_BINDER, HelperClient.token) }
            }
            Protocol.CALL_STATUS -> Bundle().apply { putInt(Protocol.KEY_PID, HelperClient.pid) }
            else -> null
        }
    }

    override fun onCreate() = true
    override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor? = null
    override fun getType(uri: Uri): String? = null
    override fun insert(uri: Uri, values: ContentValues?): Uri? = null
    override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0
}
