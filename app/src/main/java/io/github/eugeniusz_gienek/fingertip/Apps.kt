package io.github.eugeniusz_gienek.fingertip

import android.content.ComponentName
import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherActivityInfo
import android.content.pm.LauncherApps
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.Executors

class AppEntry(
    val key: String,
    val component: ComponentName,
    val user: UserHandle,
    val originalLabel: String,
    val isSystem: Boolean,
    /** What Android gave us for this app; used to load its icon. */
    val info: LauncherActivityInfo? = null,
    /** Set for launcher actions ("All apps", "Lock screen"...), which aren't real apps. */
    val action: LauncherAction? = null,
)

/** Keeps the list of launchable apps in memory and refreshes it when apps change. */
class AppRepository(private val context: Context, private val store: Store) {

    private val launcherApps = context.getSystemService(LauncherApps::class.java)!!
    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()

    var apps: List<AppEntry> = emptyList()
        private set
    var loaded = false
        private set
    var onChanged: (() -> Unit)? = null

    private val callback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(packageName: String?, user: UserHandle?) = reload()
        override fun onPackageAdded(packageName: String?, user: UserHandle?) = reload()
        override fun onPackageChanged(packageName: String?, user: UserHandle?) = reload()
        override fun onPackagesAvailable(packageNames: Array<out String>?, user: UserHandle?, replacing: Boolean) = reload()
        override fun onPackagesUnavailable(packageNames: Array<out String>?, user: UserHandle?, replacing: Boolean) = reload()
    }

    fun start() {
        launcherApps.registerCallback(callback, mainHandler)
        reload()
    }

    fun stop() {
        onChanged = null
        launcherApps.unregisterCallback(callback)
        executor.shutdown()
    }

    fun reload() {
        if (executor.isShutdown) return
        executor.execute {
            val user = Process.myUserHandle()
            val own = context.packageName
            val entries = launcherApps.getActivityList(null, user).orEmpty()
                .filter { it.componentName.packageName != own }
                .map { info ->
                    val cn = info.componentName
                    val flags = info.applicationInfo.flags
                    val label = info.label?.toString()?.trim()
                    AppEntry(
                        key = cn.flattenToShortString(),
                        component = cn,
                        user = user,
                        originalLabel = if (label.isNullOrEmpty()) cn.packageName else label,
                        isSystem = (flags and ApplicationInfo.FLAG_SYSTEM) != 0 &&
                            (flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) == 0,
                        info = info,
                    )
                }
            mainHandler.post {
                migrateKeys(entries)
                apps = entries
                loaded = true
                onChanged?.invoke()
            }
        }
    }

    /**
     * If an update renamed an app's main activity, move its custom name, icon and places over,
     * as long as the package still has exactly one launchable activity (so there's no guessing).
     * Data for uninstalled apps is kept; it comes back if the app is reinstalled.
     */
    private fun migrateKeys(entries: List<AppEntry>) {
        val present = entries.mapTo(HashSet()) { it.key }
        val byPackage = entries.groupBy { it.component.packageName }
        for (old in store.storedKeys()) {
            if (old in present) continue
            val pkg = Store.packageOf(old) ?: continue
            val candidates = byPackage[pkg] ?: continue
            if (candidates.size == 1) store.rekey(old, candidates[0].key)
        }
    }
}

object Search {
    private val marks = Regex("\\p{Mn}+")
    private val separators = Regex("[^\\p{L}\\p{N}]+")

    /** Lowercase, no diacritics, so "zolw" finds "Żółw". */
    fun normalize(s: String): String {
        val lower = s.lowercase(Locale.ROOT).replace('ł', 'l')
        return Normalizer.normalize(lower, Normalizer.Form.NFD).replace(marks, "")
    }

    fun words(normalized: String): List<String> =
        normalized.split(separators).filter { it.isNotEmpty() }

    /** Letters and digits only: "t-mobile" → "tmobile". */
    fun compact(normalized: String): String = normalized.replace(separators, "")

    /** Index letter for the A–Z strip: first letter, upper case, no diacritics; "#" for digits and symbols. */
    fun letterOf(label: String): String {
        val n = normalize(label).replace('ß', 's').trim()
        for (c in n) {
            if (c in 'a'..'z') return c.uppercaseChar().toString()
            if (Character.isLetter(c)) return c.toString().uppercase(Locale.ROOT)
            if (Character.isLetterOrDigit(c)) return "#"
        }
        return "#"
    }
}
