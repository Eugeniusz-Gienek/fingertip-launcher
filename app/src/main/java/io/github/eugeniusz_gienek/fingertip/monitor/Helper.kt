package io.github.eugeniusz_gienek.fingertip.monitor

import android.os.Bundle
import android.os.IBinder
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/**
 * The helper behind "What's running". Android doesn't let an app see what other apps use, but
 * "adb shell" may; so this part of the launcher's own APK runs as a separate little process with
 * adb's rights. It is started by hand (one adb command) or through Shizuku, and lives until the
 * phone restarts.
 *
 *   main(no arguments): starts the helper in the background, waits until the launcher has it, says so.
 *   main("run"): is the helper.
 *
 * It opens no network connection and no files of other apps, and listens to nobody but the launcher
 * (see [HelperServer]). When the launcher is updated it restarts itself from the new version; when
 * the launcher is uninstalled it ends.
 */
object Helper {
    const val PROCESS_NAME = "fingertip_helper"
    private const val TAG = SystemCalls.TAG
    private const val ROOT = 0
    private const val PACKAGE = "io.github.eugeniusz_gienek.fingertip"
    private const val AUTHORITY = PACKAGE + Protocol.AUTHORITY_SUFFIX

    /** Android user 0, the phone's owner. */
    private const val USER = 0

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.firstOrNull() == "run") {
            try {
                run()
            } catch (e: Throwable) {
                Log.e(TAG, "gave up", e)
            }
            exitProcess(1)
        }
        exitProcess(if (startAndWait()) 0 else 1)
    }

    // ---------------------------------------------------------------- starting

    /** From an adb shell: prints how it went. */
    private fun startAndWait(): Boolean {
        val uid = Process.myUid()
        if (uid != SystemCalls.SHELL && uid != ROOT) {
            println("This has to be started through adb shell (or Shizuku), an app isn't allowed to.")
            return false
        }
        val apk = System.getenv("CLASSPATH").orEmpty()
        val old = running()
        spawn(apk)
        val sys = SystemCalls()
        val end = SystemClock.elapsedRealtime() + 15_000
        var pid = 0
        while (SystemClock.elapsedRealtime() < end) {
            SystemClock.sleep(250)
            pid = running().firstOrNull { it !in old } ?: continue
            val status = try {
                sys.callProvider(AUTHORITY, USER, Protocol.CALL_STATUS, null)
            } catch (e: Exception) {
                null
            }
            if (status?.getInt(Protocol.KEY_PID) == pid) {
                println("The Fingertip helper is running (pid $pid). You can unplug the phone now.")
                println("It stays until the phone restarts or USB debugging is switched off.")
                return true
            }
        }
        println(
            if (pid == 0) "The helper didn't start. \"adb logcat -s $TAG\" may say why."
            else "The helper is running (pid $pid), but the launcher hasn't answered it yet. Open Fingertip Launcher once.",
        )
        return pid != 0
    }

    /** Starts the helper as a process of its own that outlives whoever started it. */
    fun spawn(apk: String) {
        val command = "setsid /system/bin/app_process -Xmx64m /system/bin --nice-name=$PROCESS_NAME ${Helper::class.java.name} run " +
            "</dev/null >/dev/null 2>&1 &"
        ProcessBuilder("/system/bin/sh", "-c", command)
            .apply { environment()["CLASSPATH"] = apk }
            .start()
            .waitFor(5, TimeUnit.SECONDS)
    }

    private fun running(): List<Int> = ProcFs().run { pids().filter { name(it) == PROCESS_NAME } }

    // ---------------------------------------------------------------- being the helper

    private val lock = Object()

    /**
     * The launcher's end of the line while we're attached. It has to be kept here: Android forgets to
     * tell about the death of a Binder that was garbage collected on our side.
     */
    @Volatile private var launcherToken: IBinder? = null
    private val attached: Boolean get() = launcherToken != null
    @Volatile private var quit = false

    private fun run() {
        val apk = System.getenv("CLASSPATH").orEmpty()
        val sys = SystemCalls()
        val launcher = sys.app(PACKAGE, USER)
        if (launcher == null) {
            Log.e(TAG, "$PACKAGE isn't installed")
            return
        }
        // Only one at a time: a newly started helper takes over.
        for (pid in running()) if (pid != Process.myPid()) signal(pid)

        val server = HelperServer(sys, ProcFs(), launcher.uid, PACKAGE) {
            quit = true
            wake()
        }
        var missing = 0
        var alone = 0
        var checked = 0L
        Log.i(TAG, "started, pid ${Process.myPid()}, uid ${Process.myUid()}")
        while (!quit) {
            try {
                server.sample()
            } catch (e: Exception) {
                Log.w(TAG, "sample failed", e)
            }
            val time = SystemClock.elapsedRealtime()
            if (!attached || time - checked > 60_000) {
                checked = time
                if (launcherToken?.pingBinder() == false) launcherToken = null
                val info = sys.app(PACKAGE, USER)
                if (info == null) {
                    // While an update is being installed the launcher can be missing for a moment.
                    if (++missing >= 10) {
                        Log.i(TAG, "the launcher is gone, so am I")
                        return
                    }
                } else {
                    missing = 0
                    if (apk.isNotEmpty() && info.sourceDir != apk) {
                        Log.i(TAG, "the launcher was updated, restarting from the new version")
                        spawn(info.sourceDir)
                        return
                    }
                    // Never start the launcher ourselves; wait until it's running anyway.
                    if (!attached && server.launcherIsRunning()) attach(sys, server)
                }
            }
            alone = if (attached) 0 else alone + 1
            val pause = when {
                !attached && alone < 20 -> 1_000L
                !attached || sys.screenOn() -> Recorder.SLICE_MS
                else -> SCREEN_OFF_PAUSE_MS
            }
            // Counts only while the phone is awake, so this never keeps it from sleeping.
            synchronized(lock) { if (!quit) lock.wait(pause) }
        }
        Log.i(TAG, "asked to stop")
    }

    /** Hands our Binder to the launcher, and notices when the launcher's process ends. */
    private fun attach(sys: SystemCalls, server: HelperServer) {
        try {
            val extras = Bundle().apply {
                putBinder(Protocol.KEY_BINDER, server)
                putInt(Protocol.KEY_VERSION, Protocol.VERSION)
                putInt(Protocol.KEY_PID, Process.myPid())
            }
            val token = sys.callProvider(AUTHORITY, USER, Protocol.CALL_ATTACH, extras)?.getBinder(Protocol.KEY_BINDER) ?: return
            launcherToken = token
            token.linkToDeath(object : IBinder.DeathRecipient {
                override fun binderDied() {
                    if (launcherToken === token) launcherToken = null
                    wake()
                }
            }, 0)
            Log.i(TAG, "the launcher has me")
        } catch (e: Exception) {
            launcherToken = null
            Log.w(TAG, "couldn't reach the launcher: ${(e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e}")
        }
    }

    private fun wake() = synchronized(lock) { lock.notifyAll() }

    private fun signal(pid: Int) = try {
        Os.kill(pid, OsConstants.SIGKILL)
    } catch (e: ErrnoException) {
        Log.w(TAG, "couldn't end the old helper $pid: $e")
    }

    /** With the screen off, a look every 15 seconds (while awake) is plenty to catch a pocket heater. */
    private const val SCREEN_OFF_PAUSE_MS = 15_000L
}
