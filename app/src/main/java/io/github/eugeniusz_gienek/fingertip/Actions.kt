package io.github.eugeniusz_gienek.fingertip

import android.content.ComponentName
import android.content.Context
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.InsetDrawable
import android.os.Process

/**
 * Things the launcher itself can do. They can sit on the home screen or the bottom bar like
 * apps (keys "fingertip:<id>"), and gestures can run them.
 */
enum class LauncherAction(val id: String, val labelRes: Int, val glyphRes: Int) {
    APP_LIST("applist", R.string.action_app_list, R.drawable.ic_action_apps),
    NOTIFICATIONS("notifications", R.string.action_notifications, R.drawable.ic_action_notifications),
    QUICK_SETTINGS("quicksettings", R.string.action_quick_settings, R.drawable.ic_action_quick_settings),
    LOCK("lock", R.string.action_lock, R.drawable.ic_action_lock),
    SETTINGS("settings", R.string.launcher_settings, R.drawable.ic_action_settings),
    ALARMS("alarms", R.string.action_alarms, R.drawable.ic_action_alarms),
    CALENDAR("calendar", R.string.action_calendar, R.drawable.ic_action_calendar),
    POWER_MENU("powermenu", R.string.action_power_menu, R.drawable.ic_action_power),
    MONITOR("monitor", R.string.mon_title, R.drawable.ms_monitoring),
    BATTERY("battery", R.string.bat_title, R.drawable.ms_battery_full),
    ;

    val key: String get() = KEY_PREFIX + id

    /** Looks like an app to the home screen, bottom bar and menus. */
    fun entry(context: Context) = AppEntry(
        key = key,
        component = ComponentName(context.packageName, "fingertip.action.$id"),
        user = Process.myUserHandle(),
        originalLabel = context.getString(labelRes),
        isSystem = true,
        action = this,
    )

    /** The glyph on the launcher's own icon background; the glyph alone is the monochrome version. */
    fun icon(context: Context): Drawable {
        fun glyph() = InsetDrawable(context.getDrawable(glyphRes)!!.mutate(), 0.29f)
        return AdaptiveIconDrawable(context.getDrawable(R.drawable.ic_launcher_background), glyph(), glyph())
    }

    companion object {
        const val KEY_PREFIX = "fingertip:"

        fun fromKey(key: String): LauncherAction? = values().firstOrNull { it.key == key }
    }
}

/** What a gesture does, stored as "none", "action:<id>" or "app:<app key>". */
object Gesture {
    const val NONE = "none"
    private const val ACTION = "action:"
    private const val APP = "app:"

    fun of(action: LauncherAction) = ACTION + action.id
    fun ofApp(key: String) = APP + key

    fun actionOf(value: String): LauncherAction? =
        if (value.startsWith(ACTION)) LauncherAction.values().firstOrNull { it.id == value.removePrefix(ACTION) } else null

    fun appKeyOf(value: String): String? = if (value.startsWith(APP)) value.removePrefix(APP).ifEmpty { null } else null

    fun isValid(value: String) = value == NONE || actionOf(value) != null || appKeyOf(value) != null
}
