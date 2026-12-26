package io.github.eugeniusz_gienek.fingertip.monitor

import android.content.Context
import io.github.eugeniusz_gienek.fingertip.battery.BatteryNotification
import io.github.eugeniusz_gienek.fingertip.battery.SleepWatch
import org.json.JSONObject

/** The launcher's notifications, by the channel that Android knows them by. */
internal enum class LiveChannel(val id: String) {
    LIVE(LiveNotification.CHANNEL), BATTERY(BatteryNotification.CHANNEL), REMINDER(HelperReminder.CHANNEL),
    SLEEP(SleepWatch.CHANNEL)
}

/** What goes into the status bar while the live notification is on. */
internal enum class LiveStatus(val id: String) { CPU("cpu"), RAM("ram"), TEMPERATURE("temperature"), LEVEL("level"), ICON("icon") }

/** What the live notification shows while it's folded and the battery is part of it. */
internal enum class LiveFolded(val id: String) { BOTH("both"), CPU("cpu"), BATTERY("battery") }

/**
 * The live notification's settings. Read from the preferences every time (they're in memory anyway),
 * because the launcher and the service both change them.
 */
internal class LiveSettings(context: Context) {
    private val prefs = context.getSharedPreferences("fingertip", Context.MODE_PRIVATE)

    var on: Boolean
        get() = prefs.getBoolean("live_on", false)
        set(v) = prefs.edit().putBoolean("live_on", v).apply()

    var graph: Boolean
        get() = prefs.getBoolean("live_graph", true)
        set(v) = prefs.edit().putBoolean("live_graph", v).apply()

    var apps: Boolean
        get() = prefs.getBoolean("live_apps", true)
        set(v) = prefs.edit().putBoolean("live_apps", v).apply()

    var memory: Boolean
        get() = prefs.getBoolean("live_memory", true)
        set(v) = prefs.edit().putBoolean("live_memory", v).apply()

    var battery: Boolean
        get() = prefs.getBoolean("live_battery", true)
        set(v) = prefs.edit().putBoolean("live_battery", v).apply()

    var status: LiveStatus
        get() = prefs.getString("live_status", null).let { id -> LiveStatus.entries.firstOrNull { it.id == id } } ?: LiveStatus.CPU
        set(v) = prefs.edit().putString("live_status", v.id).apply()

    var seconds: Int
        get() = prefs.getInt("live_seconds", 5).takeIf { it in INTERVALS } ?: 5
        set(v) = prefs.edit().putInt("live_seconds", v).apply()

    // ---- the battery notification

    var batteryOn: Boolean
        get() = prefs.getBoolean("live_battery_on", false)
        set(v) = prefs.edit().putBoolean("live_battery_on", v).apply()

    /** Inside the live one instead of on its own? Only counts while that one is on. */
    var batteryInside: Boolean
        get() = prefs.getBoolean("live_battery_inside", false)
        set(v) = prefs.edit().putBoolean("live_battery_inside", v).apply()

    val together: Boolean get() = on && batteryOn && batteryInside

    var folded: LiveFolded
        get() = prefs.getString("live_folded", null).let { id -> LiveFolded.entries.firstOrNull { it.id == id } } ?: LiveFolded.BOTH
        set(v) = prefs.edit().putString("live_folded", v.id).apply()

    /** The battery notification's own number in the status bar, one of [BATTERY_STATUS]. */
    var batteryStatus: LiveStatus
        get() = prefs.getString("live_battery_status", null).let { id -> BATTERY_STATUS.firstOrNull { it.id == id } } ?: LiveStatus.LEVEL
        set(v) = prefs.edit().putString("live_battery_status", v.id).apply()

    /** For "Export setup". Whether it's on stays with the phone: that also takes Android's permission. */
    fun toJson(): JSONObject = JSONObject()
        .put("graph", graph).put("apps", apps).put("memory", memory).put("battery", battery)
        .put("status", status.id).put("seconds", seconds)
        .put("batteryInside", batteryInside).put("folded", folded.id).put("batteryStatus", batteryStatus.id)

    fun fromJson(json: JSONObject) {
        graph = json.optBoolean("graph", graph)
        apps = json.optBoolean("apps", apps)
        memory = json.optBoolean("memory", memory)
        battery = json.optBoolean("battery", battery)
        LiveStatus.entries.firstOrNull { it.id == json.optString("status") }?.let { status = it }
        batteryInside = json.optBoolean("batteryInside", batteryInside)
        LiveFolded.entries.firstOrNull { it.id == json.optString("folded") }?.let { folded = it }
        BATTERY_STATUS.firstOrNull { it.id == json.optString("batteryStatus") }?.let { batteryStatus = it }
        json.optInt("seconds", seconds).takeIf { it in INTERVALS }?.let { seconds = it }
    }

    companion object {
        val INTERVALS = listOf(2, 5, 10, 30)
        val BATTERY_STATUS = listOf(LiveStatus.LEVEL, LiveStatus.TEMPERATURE, LiveStatus.ICON)
    }
}
