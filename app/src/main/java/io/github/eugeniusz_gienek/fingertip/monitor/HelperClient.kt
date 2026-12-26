package io.github.eugeniusz_gienek.fingertip.monitor

import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel

/** The launcher's end of the line to the helper. Calls block: not for the main thread. */
internal object HelperClient {

    /** What the helper watches to notice that the launcher's process has ended. */
    val token = Binder()

    @Volatile private var helper: IBinder? = null
    @Volatile var pid = 0
        private set

    /** Called on the main thread when the helper arrives or goes. */
    var onChange: (() -> Unit)? = null

    private val main by lazy { Handler(Looper.getMainLooper()) }

    val connected: Boolean get() = helper?.isBinderAlive == true

    fun attached(binder: IBinder, helperPid: Int) {
        try {
            binder.linkToDeath({ if (helper === binder) detached() }, 0)
        } catch (e: Exception) {
            return // already gone again
        }
        helper = binder
        pid = helperPid
        main.post { onChange?.invoke() }
    }

    /** For tests, which share one process. */
    internal fun forget() {
        helper = null
        pid = 0
    }

    private fun detached() {
        helper = null
        pid = 0
        main.post { onChange?.invoke() }
    }

    fun snapshot(): Snapshot? = ask(Protocol.SNAPSHOT, {}) { Snapshot.read(it) }

    /** The small version for the live notification. */
    fun live(): Snapshot? = ask(Protocol.LIVE, {}) { Snapshot.read(it) }

    fun services(): List<ServiceUsage>? = ask(Protocol.SERVICES, {}) { p -> List(p.readInt()) { ServiceUsage.read(p) } }

    fun processes(app: Int): List<ProcessUsage>? = ask(Protocol.PROCESSES, { it.writeInt(app) }) { p -> List(p.readInt()) { ProcessUsage.read(p) } }

    /** Protocol.STOPPED, CAME_BACK or REFUSED; null if the helper is gone. */
    fun stop(app: Int): Int? = ask(Protocol.STOP, { it.writeInt(app) }) { it.readInt() }

    /** Android's own idea of the battery's health in %; null if there's none, or no helper. */
    fun batteryHealth(): Int? = ask(Protocol.BATTERY_HEALTH, {}) { it.readInt() }?.takeIf { it in 1..100 }

    fun allowUsage(): Boolean = ask(Protocol.ALLOW_USAGE, {}) { it.readInt() != 0 } ?: false

    /** The name of an app that the launcher itself can't look up. */
    fun label(packageName: String): String? =
        ask(Protocol.LABEL, { it.writeString(packageName) }) { it.readString() }?.takeIf { it.isNotBlank() && it != packageName }

    /** Who kept the phone awake; null without a helper. Takes a second or two. */
    fun wakefulness(): Wakefulness? = ask(Protocol.AWAKE, {}) { Wakefulness.read(it) }

    /** Everything that's installed; null without a helper. */
    fun apps(): List<InstalledApp>? = ask(Protocol.APPS, {}) { p -> List(p.readInt()) { InstalledApp.read(p) } }

    /** The names of these apps, "" for those that don't have one. */
    fun labels(packages: List<String>): List<String>? = ask(Protocol.LABELS, { it.writeStringList(packages) }) { it.createStringArrayList() }

    /** Switches a whole app on or off. "" if it worked, what Android said if it didn't; null if the helper is gone. */
    fun setEnabled(packageName: String, on: Boolean): String? = ask(Protocol.SET_ENABLED, {
        it.writeString(packageName)
        it.writeInt(if (on) 1 else 0)
    }) { it.readString() }

    fun quit() {
        ask(Protocol.QUIT, {}) { }
    }

    private fun <T> ask(code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): T? {
        val binder = helper ?: return null
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(Protocol.DESCRIPTOR)
            write(data)
            if (!binder.transact(code, data, reply, 0)) return null
            reply.readException()
            read(reply)
        } catch (e: Exception) {
            null // the helper has just ended, or didn't understand
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
