package io.github.eugeniusz_gienek.fingertip.manage

import io.github.eugeniusz_gienek.fingertip.R
import io.github.eugeniusz_gienek.fingertip.monitor.InstalledApp

/** What disabling an app would mean, as far as anyone knows. */
internal enum class Advice(val words: Int) {
    SAFE(R.string.manage_safe),
    FEATURES(R.string.manage_features),
    EXPERT(R.string.manage_expert),
    NEEDED(R.string.manage_needed),
    UNKNOWN(R.string.manage_unknown),
    YOURS(R.string.manage_yours),
}

/** Why an app can't be disabled (or, the last one, enabled) here. Each reason comes with a way on, see [ManageScreen]. */
internal enum class Lock(val words: Int) {
    SELF(R.string.manage_lock_self),
    CORE(R.string.manage_lock_core),
    HOME(R.string.manage_lock_home),
    SHIZUKU(R.string.manage_lock_shizuku),
    KEYBOARD(R.string.manage_lock_use),
    ACCESSIBILITY(R.string.manage_lock_use),
    DEFAULT_APP(R.string.manage_lock_use),
    ANDROID(R.string.manage_lock_android),
}

/** One line of the list from Universal Android Debloater (tools/make-app-list.py). */
internal class Known(val advice: Advice, val about: String) {
    companion object {
        /** Only the [wanted] ones of several thousand. */
        fun read(lines: Sequence<String>, wanted: Set<String>): Map<String, Known> {
            val out = HashMap<String, Known>()
            for (line in lines) {
                val name = line.substringBefore('\t')
                if (name !in wanted) continue
                val parts = line.split('\t')
                val advice = when (parts.getOrNull(1)) {
                    "R" -> Advice.SAFE
                    "A" -> Advice.FEATURES
                    "E" -> Advice.EXPERT
                    "U" -> Advice.NEEDED
                    else -> continue
                }
                out[name] = Known(advice, parts.getOrElse(2) { "" })
            }
            return out
        }
    }
}

/** What this phone's owner does with it: not to be disabled ([locked]), or at least not to be suggested ([liked]). */
internal class InUse(val locked: Map<String, Lock>, val liked: Set<String>)

/** An app with all there is to say about it. */
internal class Item(val app: InstalledApp, val name: String, val advice: Advice, val about: String, val lock: Lock?, val suggested: Boolean) {
    val packageName get() = app.packageName

    /** Runs, or could at any time. */
    val on get() = app.installed && app.enabled

    /** Switching something on is always fine, unless Android has a say in it. */
    val changeable get() = lock == null || (!on && lock != Lock.ANDROID)
}

internal object Rules {
    /** Without these a phone is a brick, whatever a list says. The helper refuses them too. */
    val CORE = setOf(
        "android",
        "com.android.shell",
        "com.android.systemui",
        "com.android.settings",
        "com.android.phone",
        "com.android.server.telecom",
        "com.android.providers.settings",
        "com.android.packageinstaller",
        "com.google.android.packageinstaller",
        "com.android.permissioncontroller",
        "com.google.android.permissioncontroller",
        "com.android.providers.media",
        "com.android.providers.media.module",
        "com.google.android.providers.media.module",
        "com.android.networkstack",
        "com.google.android.networkstack",
        "com.android.bluetooth",
        "com.android.keychain",
        "com.android.inputdevices",
    )

    /** Not opened for this long: probably not missed either. */
    const val FORGOTTEN_MS = 30 * 86_400_000L

    fun judge(app: InstalledApp, name: String, known: Known?, use: InUse, now: Long): Item {
        val advice = when {
            !app.system -> Advice.YOURS
            known != null -> known.advice
            else -> Advice.UNKNOWN
        }
        val lock = if (app.fixed) Lock.ANDROID else use.locked[app.packageName] ?: Lock.CORE.takeIf { app.packageName in CORE || advice == Advice.NEEDED }
        return Item(
            app, name, advice, known?.about.orEmpty(), lock,
            // Came with the phone, isn't missed by anyone who tried, and by you for a month.
            suggested = advice == Advice.SAFE && lock == null && app.code && app.installed && app.enabled &&
                app.packageName !in use.liked && now - app.opened > FORGOTTEN_MS,
        )
    }
}
