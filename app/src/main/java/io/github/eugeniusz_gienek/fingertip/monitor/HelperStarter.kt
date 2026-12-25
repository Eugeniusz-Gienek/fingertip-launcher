package io.github.eugeniusz_gienek.fingertip.monitor

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel
import rikka.shizuku.Shizuku
import kotlin.system.exitProcess

/**
 * Two ways to start the [Helper]: one adb command from a computer, or Shizuku on the phone itself.
 * Either way it's the same helper afterwards.
 */
internal object HelperStarter {

    /** To be typed or pasted on a computer with the phone connected. */
    val command: String =
        "adb shell 'CLASSPATH=\$(pm path io.github.eugeniusz_gienek.fingertip | cut -d: -f2) app_process / ${Helper::class.java.name}'"

    enum class ShizukuState { NOT_INSTALLED, NOT_RUNNING, NOT_ALLOWED, READY }

    const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
    private const val PERMISSION_REQUEST = 71
    private const val TAG = "fingertip-starter"

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var following = false

    fun shizuku(context: Context): ShizukuState = when {
        !running() -> if (installed(context)) ShizukuState.NOT_RUNNING else ShizukuState.NOT_INSTALLED
        allowed() -> ShizukuState.READY
        else -> ShizukuState.NOT_ALLOWED
    }

    private fun installed(context: Context): Boolean = try {
        context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun running(): Boolean = try {
        Shizuku.pingBinder() && !Shizuku.isPreV11()
    } catch (e: RuntimeException) {
        false
    }

    private fun allowed(): Boolean = try {
        Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (e: RuntimeException) {
        false
    }

    /** Asks for Shizuku's permission if needed, then starts the helper. [done] on the main thread: did it get that far? */
    fun startThroughShizuku(context: Context, done: (Boolean) -> Unit) {
        when (shizuku(context)) {
            ShizukuState.READY -> launch(context, done)
            ShizukuState.NOT_ALLOWED -> {
                val listener = object : Shizuku.OnRequestPermissionResultListener {
                    override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                        if (requestCode != PERMISSION_REQUEST) return
                        Shizuku.removeRequestPermissionResultListener(this)
                        main.post { if (grantResult == PackageManager.PERMISSION_GRANTED) launch(context, done) else done(false) }
                    }
                }
                try {
                    if (Shizuku.shouldShowRequestPermissionRationale()) {
                        done(false) // "Deny and don't ask again"; Shizuku's own app list can undo that
                        return
                    }
                    Shizuku.addRequestPermissionResultListener(listener)
                    Shizuku.requestPermission(PERMISSION_REQUEST)
                } catch (e: RuntimeException) {
                    Shizuku.removeRequestPermissionResultListener(listener)
                    done(false)
                }
            }
            else -> done(false)
        }
    }

    private fun launch(context: Context, done: (Boolean) -> Unit) {
        val apk = context.applicationInfo.sourceDir
        val args = Shizuku.UserServiceArgs(ComponentName(context.packageName, ShizukuStarter::class.java.name))
            .daemon(false).tag(TAG).processNameSuffix("starter").version(Protocol.VERSION)
        var finished = false
        fun finish(ok: Boolean) {
            if (finished) return
            finished = true
            done(ok)
        }
        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                Thread {
                    val ok = service != null && ShizukuStarter.ask(service, apk)
                    main.post {
                        try {
                            Shizuku.unbindUserService(args, this, true)
                        } catch (e: RuntimeException) {
                            // Shizuku itself has just ended; the helper doesn't need it any more
                        }
                        finish(ok)
                    }
                }.start()
            }

            override fun onServiceDisconnected(name: ComponentName?) = Unit
        }
        try {
            Shizuku.bindUserService(args, connection)
            main.postDelayed({ finish(false) }, 20_000)
        } catch (e: RuntimeException) {
            finish(false)
        }
    }

    /**
     * Once the helper has been started through Shizuku, later starts (after a restart of the phone)
     * happen by themselves as soon as Shizuku is up. [wanted] says whether that's still welcome.
     */
    fun followShizuku(context: Context, wanted: () -> Boolean) {
        if (following) return
        following = true
        try {
            Shizuku.addBinderReceivedListenerSticky {
                // A helper that is already running needs a moment to find a restarted launcher.
                main.postDelayed({
                    if (wanted() && !HelperClient.connected && running() && allowed()) launch(context) { }
                }, 10_000)
            }
        } catch (e: RuntimeException) {
            // no Shizuku, no matter
        }
    }
}

/** Shizuku runs this in a process with its own rights (adb's, or root's); it starts the helper and ends. */
class ShizukuStarter : Binder() {

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = when (code) {
        START -> {
            data.enforceInterface(DESCRIPTOR)
            Helper.spawn(data.readString().orEmpty())
            reply?.writeNoException()
            true
        }
        DESTROY -> exitProcess(0)
        else -> super.onTransact(code, data, reply, flags)
    }

    internal companion object {
        private const val DESCRIPTOR = "io.github.eugeniusz_gienek.fingertip.monitor.Starter"
        private const val START = 1

        /** The code Shizuku uses to tell a user service to end. */
        private const val DESTROY = 16777115

        fun ask(service: IBinder, apk: String): Boolean {
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            return try {
                data.writeInterfaceToken(DESCRIPTOR)
                data.writeString(apk)
                service.transact(START, data, reply, 0) && run { reply.readException(); true }
            } catch (e: Exception) {
                false
            } finally {
                data.recycle()
                reply.recycle()
            }
        }
    }
}
