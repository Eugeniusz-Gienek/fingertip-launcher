package io.github.eugeniusz_gienek.fingertip.monitor

import android.app.ActivityManager
import android.content.AttributionSource
import android.content.pm.ApplicationInfo
import android.content.res.AssetManager
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Binder
import android.os.Bundle
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.Process
import android.util.DisplayMetrics
import android.util.Log
import java.io.BufferedReader

/**
 * What the helper asks Android itself. It isn't an app (no Context), so it talks to the system
 * services directly, by reflection. These calls are the same from Android 13 to 16; each one fails
 * on its own, so a missing one costs a detail and not the whole meter.
 */
internal class SystemCalls {
    private fun service(name: String): IBinder? =
        Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java).invoke(null, name) as IBinder?

    private fun stub(type: String, name: String): Any =
        Class.forName("$type\$Stub").getMethod("asInterface", IBinder::class.java).invoke(null, service(name))!!

    private val am by lazy { stub("android.app.IActivityManager", "activity") }
    private val pm by lazy { stub("android.content.pm.IPackageManager", "package") }
    private val power by lazy { stub("android.os.IPowerManager", "power") }
    private val processState by lazy {
        attempt("processState") { ActivityManager.RunningAppProcessInfo::class.java.getField("processState") }
    }

    private fun <T> attempt(what: String, block: () -> T): T? = try {
        block()
    } catch (e: Throwable) {
        val cause = (e as? java.lang.reflect.InvocationTargetException)?.targetException ?: e
        if (complained.add(what)) Log.w(TAG, "$what: $cause")
        null
    }

    private val complained = HashSet<String>()

    @Suppress("UNCHECKED_CAST")
    fun runningApps(): List<ActivityManager.RunningAppProcessInfo> =
        attempt("running apps") { am.javaClass.getMethod("getRunningAppProcesses").invoke(am) as List<ActivityManager.RunningAppProcessInfo>? }
            ?: emptyList()

    @Suppress("UNCHECKED_CAST")
    fun services(): List<ActivityManager.RunningServiceInfo> =
        attempt("services") {
            am.javaClass.getMethod("getServices", Int::class.java, Int::class.java)
                .invoke(am, 1000, 0) as List<ActivityManager.RunningServiceInfo>?
        } ?: emptyList()

    /** ActivityManager.PROCESS_STATE_…, or -1. */
    fun state(info: ActivityManager.RunningAppProcessInfo): Int = attempt("state") { processState?.getInt(info) } ?: -1

    fun packages(uid: Int): List<String> =
        attempt("packages") { (pm.javaClass.getMethod("getPackagesForUid", Int::class.java).invoke(pm, uid) as Array<*>?)?.map { it as String } }
            ?: emptyList()

    fun app(packageName: String, user: Int): ApplicationInfo? = attempt("app info") {
        pm.javaClass.getMethod("getApplicationInfo", String::class.java, Long::class.java, Int::class.java)
            .invoke(pm, packageName, 0L, user) as ApplicationInfo?
    }

    fun forceStop(packageName: String, user: Int): Boolean = attempt("force stop $packageName") {
        am.javaClass.getMethod("forceStopPackage", String::class.java, Int::class.java).invoke(am, packageName, user)
        true
    } ?: false

    fun screenOn(): Boolean = attempt("screen") { power.javaClass.getMethod("isInteractive").invoke(power) as Boolean } ?: true


    /** The app's name in the phone's language, read from its APK. */
    fun label(info: ApplicationInfo): String? {
        info.nonLocalizedLabel?.toString()?.takeIf { it.isNotBlank() }?.let { return it }
        if (info.labelRes == 0) return null
        return attempt("label") {
            // Opened for this one line of text and closed again: kept open, they'd add up to a lot of memory.
            (AssetManager::class.java.getDeclaredConstructor().newInstance() as AssetManager).use { assets ->
                val add = AssetManager::class.java.getMethod("addAssetPath", String::class.java)
                add.invoke(assets, info.sourceDir)
                info.splitSourceDirs?.forEach { add.invoke(assets, it) }
                val config = attempt("configuration") { am.javaClass.getMethod("getConfiguration").invoke(am) as Configuration }
                @Suppress("DEPRECATION")
                val res = Resources(assets, DisplayMetrics().apply { setToDefaults() }, config ?: Configuration())
                res.getText(info.labelRes).toString().trim().takeIf { it.isNotEmpty() }
            }
        }
    }

    /** Lines of a service's own report, what "dumpsys" would print. */
    private fun <T> report(service: String, vararg args: String, read: (BufferedReader) -> T): T? = attempt("report of $service") {
        val binder = service(service) ?: return@attempt null
        val (input, output) = ParcelFileDescriptor.createPipe()
        output.use { binder.dumpAsync(it.fileDescriptor, args) }
        ParcelFileDescriptor.AutoCloseInputStream(input).bufferedReader().use(read)
    }

    /** Battery temperature in °C, NaN if unknown. */
    fun batteryTemperature(): Float =
        report("battery") { r ->
            r.lineSequence().firstOrNull { it.trim().startsWith("temperature:") }?.substringAfter(':')?.trim()?.toIntOrNull()
        }?.let { it / 10f } ?: Float.NaN

    /** In %, as BatteryManager.BATTERY_PROPERTY_STATE_OF_HEALTH; apps can't ask for it. 0 if the phone doesn't say. */
    fun batteryHealth(): Int = attempt("battery health") {
        val property = Class.forName("android.os.BatteryProperty")
        val value = property.getConstructor().newInstance()
        val registrar = stub("android.os.IBatteryPropertiesRegistrar", "batteryproperties")
        val status = registrar.javaClass.getMethod("getProperty", Int::class.java, property).invoke(registrar, STATE_OF_HEALTH, value) as Int
        if (status == 0) (property.getMethod("getLong").invoke(value) as Long).coerceIn(0, 1000).toInt() else 0
    } ?: 0

    /** What "adb shell appops set" does. */
    fun allowUsage(packageName: String, user: Int): Boolean = attempt("usage access") {
        ProcessBuilder("cmd", "appops", "set", "--user", user.toString(), packageName, "GET_USAGE_STATS", "allow")
            .redirectErrorStream(true).start().run {
                val said = inputStream.bufferedReader().use { it.readText() }.trim()
                val code = waitFor()
                if (code != 0 || said.isNotEmpty()) Log.i(TAG, "usage access: $code $said")
                code == 0
            }
    } ?: false

    /** "package/class" → foreground service types, for services shown as a notification. */
    fun foregroundTypes(): Map<String, Int> = report("activity", "services") { parseForegroundTypes(it.lineSequence()) } ?: emptyMap()

    /** Calls the launcher's provider, the way "adb shell content call" does. */
    fun callProvider(authority: String, user: Int, method: String, extras: Bundle?): Bundle? {
        val token = Binder()
        val holder = am.javaClass
            .getMethod("getContentProviderExternal", String::class.java, Int::class.java, IBinder::class.java, String::class.java)
            .invoke(am, authority, user, token, TAG) ?: return null
        try {
            val provider = holder.javaClass.getField("provider").get(holder) ?: return null
            val source = AttributionSource.Builder(Process.myUid())
                .setPackageName(if (Process.myUid() == SHELL) "com.android.shell" else null).build()
            return Class.forName("android.content.IContentProvider")
                .getMethod(
                    "call", AttributionSource::class.java, String::class.java, String::class.java, String::class.java, Bundle::class.java,
                )
                .invoke(provider, source, authority, method, null, extras) as Bundle?
        } finally {
            attempt("release provider") {
                am.javaClass.getMethod("removeContentProviderExternalAsUser", String::class.java, IBinder::class.java, Int::class.java)
                    .invoke(am, authority, token, user)
            }
        }
    }

    companion object {
        const val TAG = "FingertipHelper"
        const val SHELL = 2000
        private const val STATE_OF_HEALTH = 10

        /**
         * From the report on services:
         *   * ServiceRecord{abc123 u0 com.example/.PlayerService c:com.example}
         *     isForeground=true foregroundId=1 types=0x00000002 foregroundNoti=...
         */
        fun parseForegroundTypes(lines: Sequence<String>): Map<String, Int> {
            val out = HashMap<String, Int>()
            var current: String? = null
            for (line in lines) {
                val t = line.trim()
                if (t.startsWith("* ServiceRecord{")) {
                    val component = t.substringAfter('{').substringBefore('}').split(' ').firstOrNull { '/' in it }
                    current = component?.let {
                        val pkg = it.substringBefore('/')
                        val cls = it.substringAfter('/')
                        pkg + "/" + if (cls.startsWith(".")) pkg + cls else cls
                    }
                } else if (current != null && t.startsWith("isForeground=true")) {
                    val hex = t.substringAfter("types=0x", "").takeWhile { it.isLetterOrDigit() }
                    hex.toLongOrNull(16)?.let { out[current!!] = it.toInt() }
                }
            }
            return out
        }
    }
}
