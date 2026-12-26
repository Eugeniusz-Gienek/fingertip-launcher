package io.github.eugeniusz_gienek.fingertip.manage

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import io.github.eugeniusz_gienek.fingertip.monitor.HelperStarter

/** Looks up which apps have a job on this phone, from what any app may ask. */
internal object Jobs {
    /** [favourites]: the packages on the home screen and in the bottom bar. */
    fun of(context: Context, favourites: Collection<String>): InUse {
        val pm = context.packageManager
        val locked = LinkedHashMap<String, Lock>()
        fun lock(packageName: String?, why: Lock) {
            if (!packageName.isNullOrEmpty()) locked.putIfAbsent(packageName, why)
        }
        fun secure(key: String): String? = Settings.Secure.getString(context.contentResolver, key)
        fun quietly(block: () -> Unit) = try {
            block()
        } catch (e: RuntimeException) {
            // Not on this phone (a tablet without a phone app, say).
        }

        lock(context.packageName, Lock.SELF)
        lock(HelperStarter.SHIZUKU_PACKAGE, Lock.SHIZUKU)
        // Another home screen is the way back if this one should ever fail, unless there's a third.
        val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val homes = pm.queryIntentActivities(home, 0).map { it.activityInfo }
            // Android's own stand-in for "no home screen at all" isn't one to live with.
            .filter { it.packageName != context.packageName && it.packageName != SETTINGS }.map { it.packageName }.distinct()
        lock(pm.resolveActivity(home, PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName?.takeIf { it in homes }, Lock.HOME)
        lock(homes.singleOrNull(), Lock.HOME)
        lock(packageOf(secure(Settings.Secure.DEFAULT_INPUT_METHOD)), Lock.KEYBOARD)
        secure(Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES)?.split(':')?.forEach { lock(packageOf(it), Lock.ACCESSIBILITY) }
        quietly { lock(context.getSystemService(TelecomManager::class.java)?.defaultDialerPackage, Lock.DEFAULT_APP) }
        quietly { lock(Telephony.Sms.getDefaultSmsPackage(context), Lock.DEFAULT_APP) }

        val liked = HashSet(favourites)
        fun like(packageName: String?) {
            if (!packageName.isNullOrEmpty()) liked += packageName
        }
        like(packageOf(secure("assistant")))
        like(packageOf(secure("autofill_service")))
        secure("enabled_notification_listeners")?.split(':')?.forEach { like(packageOf(it)) }
        quietly { like(WallpaperManager.getInstance(context).wallpaperInfo?.packageName) }
        quietly { like(pm.resolveActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")), PackageManager.MATCH_DEFAULT_ONLY)?.activityInfo?.packageName) }
        return InUse(locked, liked)
    }

    /** Where another one can be chosen. */
    fun settingsFor(lock: Lock): Intent? = when (lock) {
        Lock.KEYBOARD -> Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)
        Lock.ACCESSIBILITY -> Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
        Lock.DEFAULT_APP -> Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS)
        Lock.SELF, Lock.CORE, Lock.HOME, Lock.SHIZUKU, Lock.ANDROID -> null
    }

    private fun packageOf(component: String?): String? =
        component?.takeIf { it.isNotEmpty() }?.let { ComponentName.unflattenFromString(it)?.packageName ?: it.substringBefore('/') }

    private const val SETTINGS = "com.android.settings"
}
