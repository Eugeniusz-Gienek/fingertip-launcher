package io.github.eugeniusz_gienek.fingertip.monitor

import android.content.Context
import org.json.JSONObject

/** What goes into the status bar while the live notification is on. */
internal enum class LiveStatus(val id: String) { CPU("cpu"), RAM("ram"), TEMPERATURE("temperature"), ICON("icon") }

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

    /** For "Export setup". Whether it's on stays with the phone: that also takes Android's permission. */
    fun toJson(): JSONObject = JSONObject()
        .put("graph", graph).put("apps", apps).put("memory", memory).put("battery", battery)
        .put("status", status.id).put("seconds", seconds)

    fun fromJson(json: JSONObject) {
        graph = json.optBoolean("graph", graph)
        apps = json.optBoolean("apps", apps)
        memory = json.optBoolean("memory", memory)
        battery = json.optBoolean("battery", battery)
        LiveStatus.entries.firstOrNull { it.id == json.optString("status") }?.let { status = it }
        json.optInt("seconds", seconds).takeIf { it in INTERVALS }?.let { seconds = it }
    }

    companion object {
        val INTERVALS = listOf(2, 5, 10, 30)
    }
}
