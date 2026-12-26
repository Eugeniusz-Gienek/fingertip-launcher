package io.github.eugeniusz_gienek.fingertip.monitor

import android.app.ActivityManager
import android.app.usage.UsageStats
import android.app.usage.UsageStatsManager
import android.content.AttributionSource
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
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

    /** Every app there is for this user: also the disabled ones, and those that came with the phone but were removed. */
    @Suppress("UNCHECKED_CAST")
    fun installedApps(user: Int): List<ApplicationInfo> = attempt("installed apps") {
        items(
            pm.javaClass.getMethod("getInstalledApplications", Long::class.java, Int::class.java)
                .invoke(pm, PackageManager.MATCH_UNINSTALLED_PACKAGES.toLong(), user),
        ) as List<ApplicationInfo>
    } ?: emptyList()

    /** Not by you, not by adb: until it's needed, or because this phone doesn't have what it's for. */
    fun switchedOffByAndroid(info: ApplicationInfo): Boolean = !info.enabled && attempt("enabled setting") {
        val setting = ApplicationInfo::class.java.getField("enabledSetting").getInt(info)
        setting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED || setting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
    } == true

    /** Only looks or settings for another app, even if it doesn't admit it. */
    fun isOverlay(info: ApplicationInfo): Boolean =
        attempt("overlay") { ApplicationInfo::class.java.getMethod("isResourceOverlay").invoke(info) as Boolean } == true

    /** Package → when it was last on the screen, for whatever was within the last year. */
    @Suppress("UNCHECKED_CAST")
    fun lastOpened(user: Int): Map<String, Long> = attempt("last use") {
        val usage = stub("android.app.usage.IUsageStatsManager", "usagestats")
        val now = System.currentTimeMillis()
        val stats = items(
            usage.javaClass.getMethod("queryUsageStats", Int::class.java, Long::class.java, Long::class.java, String::class.java, Int::class.java)
                .invoke(usage, UsageStatsManager.INTERVAL_YEARLY, now - YEAR_MS, now, "com.android.shell", user),
        ) as List<UsageStats>
        val out = HashMap<String, Long>()
        for (s in stats) if (s.lastTimeUsed > now - YEAR_MS) out.merge(s.packageName, s.lastTimeUsed, ::maxOf)
        out
    } ?: emptyMap()

    /** Android sends long lists in slices. */
    private fun items(slice: Any?): Any = slice!!.javaClass.getMethod("getList").invoke(slice)!!

    /**
     * What "adb shell pm disable-user" and "pm enable" do, for a whole app. Nothing is deleted. One that was
     * removed for this user is brought back instead. Returns "" if it worked, otherwise what Android said.
     */
    fun setEnabled(packageName: String, user: Int, on: Boolean): String {
        val there = app(packageName, user)?.let { it.flags and ApplicationInfo.FLAG_INSTALLED != 0 } == true
        val said = when {
            !on -> command("package", "disable-user", "--user", "$user", packageName)
            there -> command("package", "enable", "--user", "$user", packageName)
            else -> command("package", "install-existing", "--user", "$user", packageName) +
                // It may have been disabled before it was removed.
                if (app(packageName, user)?.enabled == false) "\n" + command("package", "enable", "--user", "$user", packageName) else ""
        }
        return if (app(packageName, user)?.enabled == on) "" else complaint(said)
    }

    /** What a command of Android's own shell says. */
    private fun command(vararg words: String): String = attempt(words.joinToString(" ")) {
        ProcessBuilder("cmd", *words).redirectErrorStream(true).start().run {
            inputStream.bufferedReader().use { it.readText() }.trim().also { waitFor() }
        }
    } ?: ""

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

    /** Wake locks held right now. */
    fun wakeLocks(): List<WakeLocks.Held> = report("power") { WakeLocks.now(it.lineSequence()) } ?: emptyList()

    /** And since the last charge. */
    fun wakeStats(): WakeLocks.Stats =
        report("batterystats", "--charged") { WakeLocks.sinceCharge(it.lineSequence()) } ?: WakeLocks.Stats(0, 0, emptyList(), emptyList())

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
        private const val YEAR_MS = 365 * 86_400_000L

        /** The one line of a stack trace that says why. */
        fun complaint(said: String): String {
            val lines = said.lines().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("at ") }
            val reason = lines.firstOrNull { "Exception: " in it }?.substringAfter("Exception: ") ?: lines.lastOrNull()
            return reason?.takeIf { it.isNotBlank() } ?: "?"
        }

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
