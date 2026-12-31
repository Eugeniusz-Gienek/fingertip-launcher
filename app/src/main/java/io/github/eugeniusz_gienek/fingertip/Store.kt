package io.github.eugeniusz_gienek.fingertip

import android.content.ComponentName
import android.content.Context
import android.content.SharedPreferences
import android.util.Base64
import io.github.eugeniusz_gienek.fingertip.monitor.LiveSettings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlin.properties.ReadWriteProperty
import kotlin.reflect.KProperty

/**
 * Everything you configure, kept in the launcher's private storage.
 *
 * Apps are identified by their component key ("package/.Activity"). That key does not change
 * when an app updates, which is why custom names (and icons) survive updates.
 */
class Store(context: Context) {

    private val prefs: SharedPreferences = context.getSharedPreferences("fingertip", Context.MODE_PRIVATE)
    private val iconDir = File(context.filesDir, "icons")
    private val live = LiveSettings(context)

    /** Home screen apps, in display order. */
    val favourites: MutableList<String> = readList(KEY_FAVOURITES)

    /** Bottom bar apps, left to right. */
    val dock: MutableList<String> = readList(KEY_DOCK)

    /** Apps left out of the app list (and its search); they can still sit on home or the bottom bar. */
    val hidden: MutableList<String> = readList(KEY_HIDDEN)

    /** Custom names. */
    val names: MutableMap<String, String> = readMap(KEY_NAMES)

    /** Per-app icon version (one of [Icons.CHOICES]); apps not in here follow the global style. */
    val iconChoice: MutableMap<String, String> = readMap(KEY_ICON_CHOICE)

    /** What the apps on home and in the bottom bar are called, for the day one of them isn't installed (yet). */
    private val labels: MutableMap<String, String> = readMap(KEY_LABELS)

    var autoKeyboard by boolPref(KEY_AUTO_KEYBOARD, true)
    var quickScroll by boolPref(KEY_QUICK_SCROLL, true)

    /** "What's running" has been opened once: from then on the battery's temperature is written down. */
    var monitorUsed by boolPref(KEY_MONITOR_USED, false)

    /** Its helper was started through Shizuku, so start it that way again after the phone restarts. */
    var helperViaShizuku by boolPref(KEY_HELPER_SHIZUKU, false)

    /** The helper has been here, and nobody stopped it on purpose. */
    var helperUsed by boolPref(KEY_HELPER_USED, false)

    /** Say so when it's missing after a restart of the phone. */
    var helperReminder by boolPref(KEY_HELPER_REMINDER, true)

    /** Say so when the phone hardly sleeps; when that was last said, and about which app ("" if nobody knew). */
    var sleepAlert by boolPref(KEY_SLEEP_ALERT, true)
    var sleepToldAt: Long
        get() = prefs.getLong(KEY_SLEEP_TOLD_AT, 0)
        set(v) = prefs.edit().putLong(KEY_SLEEP_TOLD_AT, v).apply()
    var sleepTold: String
        get() = prefs.getString(KEY_SLEEP_TOLD, null) ?: ""
        set(v) = prefs.edit().putString(KEY_SLEEP_TOLD, v).apply()

    /** The start of the phone (they're counted) in which that has been said. */
    var helperMissedIn: Int
        get() = prefs.getInt(KEY_HELPER_MISSED, -1)
        set(v) = prefs.edit().putInt(KEY_HELPER_MISSED, v).apply()

    // ---- gestures (see [Gesture] for the values); defaults are how the launcher always behaved

    var gestureUp by stringPref(KEY_GESTURE_UP, Gesture.of(LauncherAction.APP_LIST))
    var gestureDown by stringPref(KEY_GESTURE_DOWN, Gesture.of(LauncherAction.NOTIFICATIONS))
    var gestureRight by stringPref(KEY_GESTURE_RIGHT, Gesture.NONE)
    var gestureLeft by stringPref(KEY_GESTURE_LEFT, Gesture.NONE)
    var gestureClockTap by stringPref(KEY_GESTURE_CLOCK, Gesture.of(LauncherAction.ALARMS))
    var gestureDateTap by stringPref(KEY_GESTURE_DATE, Gesture.of(LauncherAction.CALENDAR))

    // Before gestures were configurable there was a "double-tap to lock" switch: respect it.
    var gestureDoubleTap by stringPref(
        KEY_GESTURE_DOUBLE_TAP,
        if (prefs.getBoolean(KEY_DOUBLE_TAP_LOCK, true)) Gesture.of(LauncherAction.LOCK) else Gesture.NONE,
    )

    // ---- look: sizes (text in sp, icons in dp), formats, colours, icons

    var clockSize by floatPref(KEY_CLOCK_SIZE, DEFAULT_CLOCK_SIZE)
    var dateSize by floatPref(KEY_DATE_SIZE, DEFAULT_DATE_SIZE)
    var homeSize by floatPref(KEY_HOME_SIZE, DEFAULT_HOME_SIZE)
    var listSize by floatPref(KEY_LIST_SIZE, DEFAULT_LIST_SIZE)
    var homeIconSize by floatPref(KEY_HOME_ICON_SIZE, DEFAULT_HOME_ICON_SIZE)
    var listIconSize by floatPref(KEY_LIST_ICON_SIZE, DEFAULT_LIST_ICON_SIZE)
    var dockIconSize by floatPref(KEY_DOCK_ICON_SIZE, DEFAULT_DOCK_ICON_SIZE)

    /** One of [Look.CLOCK_STYLES]. */
    var clockStyle by stringPref(KEY_CLOCK_STYLE, Look.CLOCK_SYSTEM)

    /** Pattern used when [clockStyle] is custom. Empty until the user writes one. */
    var clockCustom by stringPref(KEY_CLOCK_CUSTOM, "")

    /** One of [Look.DATE_STYLES]. */
    var dateStyle by stringPref(KEY_DATE_STYLE, Look.DATE_SHORT)
    var dateCustom by stringPref(KEY_DATE_CUSTOM, "")

    /** Text colour; [AUTO] = white or black, whichever stands out from the wallpaper. */
    var textColor by intPref(KEY_TEXT_COLOR, AUTO)

    /** Colour of monochrome icons; [AUTO] = same as the text. */
    var iconColor by intPref(KEY_ICON_COLOR, AUTO)

    var iconsHome by boolPref(KEY_ICONS_HOME, false)
    var iconsList by boolPref(KEY_ICONS_LIST, false)
    var iconMono by boolPref(KEY_ICON_MONO, false)
    var iconRight by boolPref(KEY_ICON_RIGHT, false)
    var dockMono by boolPref(KEY_DOCK_MONO, false)

    /** The bottom bar can be switched off without forgetting which apps are on it. */
    var dockOn by boolPref(KEY_DOCK_ON, true)

    /** Next alarm under the clock and date. */
    var nextAlarm by boolPref(KEY_NEXT_ALARM, true)

    /** Clock, date and home list: one of [ALIGN_CENTER], [ALIGN_LEFT], [ALIGN_RIGHT]. */
    var homeAlign by stringPref(KEY_HOME_ALIGN, ALIGN_CENTER)

    /** The home screen when it's wider than high: one of [WIDE_LAYOUTS]. */
    var wideLayout by stringPref(KEY_WIDE_LAYOUT, WIDE_BESIDE)

    /**
     * Which library picture is on the home / lock screen, with the wallpaper id Android gave it.
     * The id tells us later whether it's still the one shown (someone else may have changed it since).
     */
    var wallpaperHome by stringPref(KEY_WP_HOME, "")
    var wallpaperHomeId by intPref(KEY_WP_HOME_ID, NO_ID)
    var wallpaperLock by stringPref(KEY_WP_LOCK, "")
    var wallpaperLockId by intPref(KEY_WP_LOCK_ID, NO_ID)

    /** The colour of the bars when a picture is zoomed out in the wallpaper editor. */
    var wallpaperBars by intPref(KEY_WP_BARS, 0xFF000000.toInt())

    fun resetSizes() {
        clockSize = DEFAULT_CLOCK_SIZE
        dateSize = DEFAULT_DATE_SIZE
        homeSize = DEFAULT_HOME_SIZE
        listSize = DEFAULT_LIST_SIZE
        homeIconSize = DEFAULT_HOME_ICON_SIZE
        listIconSize = DEFAULT_LIST_ICON_SIZE
        dockIconSize = DEFAULT_DOCK_ICON_SIZE
    }

    // ---- home list

    fun isFavourite(key: String): Boolean = key in favourites

    fun addFavourite(key: String) {
        if (key !in favourites) {
            favourites.add(key)
            saveList(KEY_FAVOURITES, favourites)
        }
    }

    fun removeFavourite(key: String) {
        if (favourites.remove(key)) saveList(KEY_FAVOURITES, favourites)
    }

    /** Swaps [key] with its neighbour in [visible] (favourites whose app is currently installed). */
    fun moveFavourite(key: String, delta: Int, visible: List<String>) = move(favourites, KEY_FAVOURITES, key, delta, visible)

    // ---- bottom bar

    fun isInDock(key: String): Boolean = key in dock

    /** False when the bar is full. */
    fun addToDock(key: String): Boolean {
        if (key in dock) return true
        if (dock.size >= MAX_DOCK) return false
        dock.add(key)
        saveList(KEY_DOCK, dock)
        return true
    }

    fun removeFromDock(key: String) {
        if (dock.remove(key)) saveList(KEY_DOCK, dock)
    }

    fun moveInDock(key: String, delta: Int, visible: List<String>) = move(dock, KEY_DOCK, key, delta, visible)

    private fun move(list: MutableList<String>, prefKey: String, key: String, delta: Int, visible: List<String>) {
        val i = visible.indexOf(key)
        val j = i + delta
        if (i < 0 || j < 0 || j >= visible.size) return
        val a = list.indexOf(key)
        val b = list.indexOf(visible[j])
        if (a < 0 || b < 0) return
        list[a] = visible[j]
        list[b] = key
        saveList(prefKey, list)
    }

    // ---- hidden apps

    fun isHidden(key: String): Boolean = key in hidden

    fun setHidden(key: String, hide: Boolean) {
        if (hide && key !in hidden) hidden.add(key) else if (!hide) hidden.remove(key)
        saveList(KEY_HIDDEN, hidden)
    }

    // ---- names and icons

    fun setName(key: String, name: String?) {
        if (name.isNullOrBlank()) names.remove(key) else names[key] = name.trim()
        saveMap(KEY_NAMES, names)
    }

    fun setIconChoice(key: String, choice: String) {
        if (choice == Icons.FOLLOW) iconChoice.remove(key) else iconChoice[key] = choice
        saveMap(KEY_ICON_CHOICE, iconChoice)
    }

    /** Where your own image for an app lives (it may not exist). */
    fun customIconFile(key: String): File = File(iconDir, sha1(key) + ".png")

    fun hasCustomIcon(key: String): Boolean = customIconFile(key).isFile

    fun saveCustomIcon(key: String, png: ByteArray) {
        iconDir.mkdirs()
        val target = customIconFile(key)
        val tmp = File(iconDir, target.name + ".tmp")
        tmp.writeBytes(png)
        if (!tmp.renameTo(target)) {
            target.writeBytes(png)
            tmp.delete()
        }
    }

    fun removeCustomIcon(key: String) {
        customIconFile(key).delete()
        val choice = iconChoice[key]
        if (choice == Icons.CUSTOM || choice == Icons.CUSTOM_MONO) setIconChoice(key, Icons.FOLLOW)
    }

    // ---- apps that have a place here but aren't installed

    /** Remembers the names of the apps in use while they're here to ask. */
    fun learnLabels(installed: Map<String, String>) {
        val before = labels.toMap()
        val used = placedKeys()
        for (key in used) installed[key]?.let { labels[key] = it }
        labels.keys.retainAll(used)
        if (labels != before) saveMap(KEY_LABELS, labels)
    }

    fun labelOf(key: String): String = names[key] ?: labels[key] ?: packageOf(key) ?: key

    /** Every app with a place on home, in the bottom bar or on a gesture. */
    fun placedKeys(): Set<String> = (favourites + dock + gestureAppKeys()).toSet()

    /** Takes an app off home, the bottom bar and the gestures. */
    fun forget(key: String) {
        removeFavourite(key)
        removeFromDock(key)
        if (Gesture.appKeyOf(gestureUp) == key) gestureUp = Gesture.NONE
        if (Gesture.appKeyOf(gestureDown) == key) gestureDown = Gesture.NONE
        if (Gesture.appKeyOf(gestureLeft) == key) gestureLeft = Gesture.NONE
        if (Gesture.appKeyOf(gestureRight) == key) gestureRight = Gesture.NONE
        if (Gesture.appKeyOf(gestureDoubleTap) == key) gestureDoubleTap = Gesture.NONE
        if (Gesture.appKeyOf(gestureClockTap) == key) gestureClockTap = Gesture.NONE
        if (Gesture.appKeyOf(gestureDateTap) == key) gestureDateTap = Gesture.NONE
    }

    /** Every key we keep something for, so an app whose main activity was renamed can be found again. */
    fun storedKeys(): Set<String> = (names.keys + favourites + dock + hidden + iconChoice.keys + gestureAppKeys()).toSet()

    private fun gestureAppKeys() =
        listOf(gestureUp, gestureDown, gestureLeft, gestureRight, gestureDoubleTap, gestureClockTap, gestureDateTap)
            .mapNotNull { Gesture.appKeyOf(it) }

    /** Moves stored data to a new key, for the rare update that renames an app's main activity. */
    fun rekey(old: String, new: String) {
        names.remove(old)?.let { if (new !in names) names[new] = it }
        iconChoice.remove(old)?.let { if (new !in iconChoice) iconChoice[new] = it }
        labels.remove(old)
        for (list in listOf(favourites, dock, hidden)) {
            val i = list.indexOf(old)
            if (i >= 0) {
                if (new in list) list.removeAt(i) else list[i] = new
            }
        }
        if (Gesture.appKeyOf(gestureUp) == old) gestureUp = Gesture.ofApp(new)
        if (Gesture.appKeyOf(gestureDown) == old) gestureDown = Gesture.ofApp(new)
        if (Gesture.appKeyOf(gestureLeft) == old) gestureLeft = Gesture.ofApp(new)
        if (Gesture.appKeyOf(gestureRight) == old) gestureRight = Gesture.ofApp(new)
        if (Gesture.appKeyOf(gestureDoubleTap) == old) gestureDoubleTap = Gesture.ofApp(new)
        if (Gesture.appKeyOf(gestureClockTap) == old) gestureClockTap = Gesture.ofApp(new)
        if (Gesture.appKeyOf(gestureDateTap) == old) gestureDateTap = Gesture.ofApp(new)
        val oldIcon = customIconFile(old)
        if (oldIcon.isFile && !hasCustomIcon(new)) oldIcon.renameTo(customIconFile(new))
        saveMap(KEY_NAMES, names)
        saveMap(KEY_ICON_CHOICE, iconChoice)
        saveList(KEY_FAVOURITES, favourites)
        saveList(KEY_DOCK, dock)
        saveList(KEY_HIDDEN, hidden)
    }

    // ---- export / import

    /**
     * [installed]: keys of the installed apps, so their custom images are included too.
     * [screen]: how wide the screen is (its shorter side, in dp). Sizes that fit a phone may not fit a tablet.
     */
    fun toJson(installed: Collection<String> = emptyList(), screen: Int = 0): JSONObject {
        val images = JSONObject()
        for (key in storedKeys() + installed) {
            val f = customIconFile(key)
            if (f.isFile) images.put(key, Base64.encodeToString(f.readBytes(), Base64.NO_WRAP))
        }
        return JSONObject()
            .put("format", FORMAT)
            .put("version", 1)
            .put("favourites", JSONArray(favourites))
            .put("dock", JSONArray(dock))
            .put("hidden", JSONArray(hidden))
            .put("names", JSONObject(names.toMap()))
            .put("iconChoice", JSONObject(iconChoice.toMap()))
            .put("customIcons", images)
            .put("labels", JSONObject(labels.toMap()))
            .put("screen", screen)
            .put("autoKeyboard", autoKeyboard)
            .put(
                "gestures",
                JSONObject()
                    .put("up", gestureUp)
                    .put("down", gestureDown)
                    .put("left", gestureLeft)
                    .put("right", gestureRight)
                    .put("doubleTap", gestureDoubleTap)
                    .put("clockTap", gestureClockTap)
                    .put("dateTap", gestureDateTap),
            )
            .put("quickScroll", quickScroll)
            .put("live", live.toJson())
            .put("helperReminder", helperReminder)
            .put("sleepAlert", sleepAlert)
            .put(
                "look",
                JSONObject()
                    .put("clockSize", clockSize.toDouble())
                    .put("dateSize", dateSize.toDouble())
                    .put("homeSize", homeSize.toDouble())
                    .put("listSize", listSize.toDouble())
                    .put("homeIconSize", homeIconSize.toDouble())
                    .put("listIconSize", listIconSize.toDouble())
                    .put("dockIconSize", dockIconSize.toDouble())
                    .put("clockStyle", clockStyle)
                    .put("clockCustom", clockCustom)
                    .put("dateStyle", dateStyle)
                    .put("dateCustom", dateCustom)
                    .put("textColor", colorToJson(textColor))
                    .put("iconColor", colorToJson(iconColor))
                    .put("iconsHome", iconsHome)
                    .put("iconsList", iconsList)
                    .put("iconMono", iconMono)
                    .put("iconRight", iconRight)
                    .put("dockMono", dockMono)
                    .put("dockOn", dockOn)
                    .put("nextAlarm", nextAlarm)
                    .put("homeAlign", homeAlign)
                    .put("wideLayout", wideLayout),
            )
    }

    /** Throws if that's something else than a setup file. */
    fun requireSetup(source: JSONObject) {
        val format = source.optString("format")
        require(format == FORMAT || format == LEGACY_FORMAT) { "not a Fingertip Launcher setup file" }
    }

    /** Takes over [parts] of that setup; everything else stays as it is here. */
    fun loadJson(source: JSONObject, parts: Set<SetupPart> = SetupPart.entries.toSet()) {
        requireSetup(source)
        // Files from the launcher's private days (Sky Launcher) name its own actions "sky:<id>".
        val json = if (source.optString("format") == LEGACY_FORMAT) {
            JSONObject(source.toString().replace("\"" + LEGACY_KEY_PREFIX, "\"" + LauncherAction.KEY_PREFIX))
        } else {
            source
        }
        json.optJSONObject("labels")?.let { obj -> for (k in obj.keys()) labels[k] = obj.getString(k) }
        // Older setup files have no bottom bar, icons or colours: keep whatever is set now.
        if (SetupPart.APPS in parts) {
            fillList(json.optJSONArray("favourites"), favourites)
            json.optJSONArray("dock")?.let { fillList(it, dock) }
        }
        if (SetupPart.NAMES in parts) loadNames(json)
        if (SetupPart.GESTURES in parts) loadGestures(json)
        if (SetupPart.REST in parts) {
            autoKeyboard = json.optBoolean("autoKeyboard", true)
            quickScroll = json.optBoolean("quickScroll", quickScroll)
            json.optJSONObject("live")?.let(live::fromJson)
            helperReminder = json.optBoolean("helperReminder", helperReminder)
            sleepAlert = json.optBoolean("sleepAlert", sleepAlert)
        }
        json.optJSONObject("look")?.let { look ->
            if (SetupPart.SIZES in parts) loadSizes(look)
            if (SetupPart.LOOK in parts) loadLook(look)
        }
        saveList(KEY_FAVOURITES, favourites)
        saveList(KEY_DOCK, dock)
        saveList(KEY_HIDDEN, hidden)
        saveMap(KEY_NAMES, names)
        saveMap(KEY_ICON_CHOICE, iconChoice)
        saveMap(KEY_LABELS, labels)
    }

    private fun fillList(arr: JSONArray?, into: MutableList<String>) {
        into.clear()
        if (arr != null) for (i in 0 until arr.length()) into.add(arr.getString(i))
    }

    private fun fillMap(obj: JSONObject?, into: MutableMap<String, String>) {
        into.clear()
        if (obj != null) for (k in obj.keys()) into[k] = obj.getString(k)
    }

    private fun loadNames(json: JSONObject) {
        fillMap(json.optJSONObject("names"), names)
        json.optJSONArray("hidden")?.let { fillList(it, hidden) }
        json.optJSONObject("iconChoice")?.let { obj ->
            fillMap(obj, iconChoice)
            iconChoice.values.retainAll { it in Icons.CHOICES }
        }
        json.optJSONObject("customIcons")?.let { obj ->
            for (k in obj.keys()) {
                try {
                    saveCustomIcon(k, Base64.decode(obj.getString(k), Base64.DEFAULT))
                } catch (e: IllegalArgumentException) {
                    // a broken image: skip it, the rest of the setup still loads
                }
            }
        }
    }

    private fun loadGestures(json: JSONObject) {
        val gestures = json.optJSONObject("gestures")
        if (gestures != null) {
            fun gesture(name: String, now: String) = gestures.optString(name, now).takeIf { Gesture.isValid(it) } ?: now
            gestureUp = gesture("up", gestureUp)
            gestureDown = gesture("down", gestureDown)
            gestureLeft = gesture("left", gestureLeft)
            gestureRight = gesture("right", gestureRight)
            gestureDoubleTap = gesture("doubleTap", gestureDoubleTap)
            gestureClockTap = gesture("clockTap", gestureClockTap)
            gestureDateTap = gesture("dateTap", gestureDateTap)
        } else if (json.has("doubleTapLock")) {
            // a setup file from before gestures were configurable
            gestureDoubleTap = if (json.optBoolean("doubleTapLock")) Gesture.of(LauncherAction.LOCK) else Gesture.NONE
        }
    }

    private fun loadSizes(look: JSONObject) {
        fun size(name: String, now: Float, range: ClosedFloatingPointRange<Float>) =
            look.optDouble(name, now.toDouble()).toFloat().coerceIn(range)
        clockSize = size("clockSize", clockSize, Look.CLOCK_RANGE)
        dateSize = size("dateSize", dateSize, Look.DATE_RANGE)
        homeSize = size("homeSize", homeSize, Look.APP_RANGE)
        listSize = size("listSize", listSize, Look.APP_RANGE)
        homeIconSize = size("homeIconSize", homeIconSize, Look.ICON_RANGE)
        listIconSize = size("listIconSize", listIconSize, Look.ICON_RANGE)
        dockIconSize = size("dockIconSize", dockIconSize, Look.ICON_RANGE)
        look.optString("wideLayout").takeIf { it in WIDE_LAYOUTS }?.let { wideLayout = it }
    }

    private fun loadLook(look: JSONObject) {
        look.optString("clockStyle").takeIf { it in Look.CLOCK_STYLES }?.let { clockStyle = it }
        clockCustom = look.optString("clockCustom", clockCustom)
        look.optString("dateStyle").takeIf { it in Look.DATE_STYLES }?.let { dateStyle = it }
        dateCustom = look.optString("dateCustom", dateCustom)
        if (look.has("textColor")) textColor = colorFromJson(look.optString("textColor"))
        if (look.has("iconColor")) iconColor = colorFromJson(look.optString("iconColor"))
        iconsHome = look.optBoolean("iconsHome", iconsHome)
        iconsList = look.optBoolean("iconsList", iconsList)
        iconMono = look.optBoolean("iconMono", iconMono)
        iconRight = look.optBoolean("iconRight", iconRight)
        dockMono = look.optBoolean("dockMono", dockMono)
        dockOn = look.optBoolean("dockOn", dockOn)
        nextAlarm = look.optBoolean("nextAlarm", nextAlarm)
        look.optString("homeAlign").takeIf { it in ALIGNMENTS }?.let { homeAlign = it }
    }

    private fun colorToJson(c: Int): String = if (c == AUTO) "auto" else String.format(java.util.Locale.ROOT, "#%08X", c)

    private fun colorFromJson(s: String): Int =
        if (!s.startsWith("#")) AUTO else try {
            (s.substring(1).toLong(16) or (if (s.length <= 7) 0xFF000000 else 0L)).toInt()
        } catch (e: NumberFormatException) {
            AUTO
        }

    // ---- persistence helpers

    private fun saveList(key: String, list: List<String>) {
        prefs.edit().putString(key, JSONArray(list).toString()).apply()
    }

    private fun saveMap(key: String, map: Map<String, String>) {
        prefs.edit().putString(key, JSONObject(map.toMap()).toString()).apply()
    }

    private fun readList(key: String): MutableList<String> {
        val out = mutableListOf<String>()
        val raw = prefs.getString(key, null) ?: return out
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) out.add(arr.getString(i))
        } catch (e: Exception) {
            // corrupt value: start empty rather than crash the home screen
        }
        return out
    }

    private fun readMap(key: String): MutableMap<String, String> {
        val out = mutableMapOf<String, String>()
        val raw = prefs.getString(key, null) ?: return out
        try {
            val obj = JSONObject(raw)
            for (k in obj.keys()) out[k] = obj.getString(k)
        } catch (e: Exception) {
            // corrupt value: start empty rather than crash the home screen
        }
        return out
    }

    private fun boolPref(key: String, default: Boolean) = Pref(prefs.getBoolean(key, default)) { prefs.edit().putBoolean(key, it).apply() }
    private fun floatPref(key: String, default: Float) = Pref(prefs.getFloat(key, default)) { prefs.edit().putFloat(key, it).apply() }
    private fun intPref(key: String, default: Int) = Pref(prefs.getInt(key, default)) { prefs.edit().putInt(key, it).apply() }
    private fun stringPref(key: String, default: String) =
        Pref(prefs.getString(key, null) ?: default) { prefs.edit().putString(key, it).apply() }

    /** A setting kept in memory and written through to SharedPreferences on every change. */
    private class Pref<T>(private var value: T, private val save: (T) -> Unit) : ReadWriteProperty<Any?, T> {
        override fun getValue(thisRef: Any?, property: KProperty<*>): T = value
        override fun setValue(thisRef: Any?, property: KProperty<*>, value: T) {
            this.value = value
            save(value)
        }
    }

    companion object {
        /** "Automatic" for [textColor] and [iconColor] (fully transparent is never a real choice). */
        const val AUTO = 0
        const val MAX_DOCK = 8

        /** No wallpaper id recorded (Android's own ids start at 1; -1 means "lock follows home"). */
        const val NO_ID = Int.MIN_VALUE

        const val ALIGN_CENTER = "center"
        const val ALIGN_LEFT = "left"
        const val ALIGN_RIGHT = "right"
        val ALIGNMENTS = listOf(ALIGN_CENTER, ALIGN_LEFT, ALIGN_RIGHT)

        const val WIDE_BESIDE = "beside"
        const val WIDE_COLUMNS = "columns"
        const val WIDE_SAME = "same"
        val WIDE_LAYOUTS = listOf(WIDE_BESIDE, WIDE_COLUMNS, WIDE_SAME)

        const val DEFAULT_CLOCK_SIZE = 64f
        const val DEFAULT_DATE_SIZE = 18f
        const val DEFAULT_HOME_SIZE = 26f
        const val DEFAULT_LIST_SIZE = 26f
        const val DEFAULT_HOME_ICON_SIZE = 28f
        const val DEFAULT_LIST_ICON_SIZE = 28f
        const val DEFAULT_DOCK_ICON_SIZE = 40f

        private const val FORMAT = "fingertip-launcher"
        private const val LEGACY_FORMAT = "sky-launcher"
        private const val LEGACY_KEY_PREFIX = "sky:"
        private const val KEY_FAVOURITES = "favourites"
        private const val KEY_DOCK = "dock"
        private const val KEY_NAMES = "names"
        private const val KEY_ICON_CHOICE = "icon_choice"
        private const val KEY_AUTO_KEYBOARD = "auto_keyboard"
        private const val KEY_DOUBLE_TAP_LOCK = "double_tap_lock"
        private const val KEY_QUICK_SCROLL = "quick_scroll"
        private const val KEY_GESTURE_UP = "gesture_up"
        private const val KEY_GESTURE_DOWN = "gesture_down"
        private const val KEY_GESTURE_LEFT = "gesture_left"
        private const val KEY_GESTURE_RIGHT = "gesture_right"
        private const val KEY_GESTURE_DOUBLE_TAP = "gesture_double_tap"
        private const val KEY_GESTURE_CLOCK = "gesture_clock_tap"
        private const val KEY_GESTURE_DATE = "gesture_date_tap"
        private const val KEY_HIDDEN = "hidden"
        private const val KEY_NEXT_ALARM = "next_alarm"
        private const val KEY_HOME_ALIGN = "home_align"
        private const val KEY_WIDE_LAYOUT = "wide_layout"
        private const val KEY_LABELS = "labels"
        private const val KEY_MONITOR_USED = "monitor_used"
        private const val KEY_HELPER_SHIZUKU = "helper_via_shizuku"
        private const val KEY_HELPER_USED = "helper_used"
        private const val KEY_HELPER_REMINDER = "helper_reminder"
        private const val KEY_HELPER_MISSED = "helper_missed_in"
        private const val KEY_SLEEP_ALERT = "sleep_alert"
        private const val KEY_SLEEP_TOLD_AT = "sleep_told_at"
        private const val KEY_SLEEP_TOLD = "sleep_told"
        private const val KEY_WP_HOME = "wallpaper_home"
        private const val KEY_WP_HOME_ID = "wallpaper_home_id"
        private const val KEY_WP_LOCK = "wallpaper_lock"
        private const val KEY_WP_LOCK_ID = "wallpaper_lock_id"
        private const val KEY_WP_BARS = "wallpaper_bars"
        private const val KEY_CLOCK_SIZE = "clock_size"
        private const val KEY_DATE_SIZE = "date_size"
        private const val KEY_HOME_SIZE = "home_size"
        private const val KEY_LIST_SIZE = "list_size"
        private const val KEY_HOME_ICON_SIZE = "home_icon_size"
        private const val KEY_LIST_ICON_SIZE = "list_icon_size"
        private const val KEY_DOCK_ICON_SIZE = "dock_icon_size"
        private const val KEY_CLOCK_STYLE = "clock_style"
        private const val KEY_CLOCK_CUSTOM = "clock_custom"
        private const val KEY_DATE_STYLE = "date_style"
        private const val KEY_DATE_CUSTOM = "date_custom"
        private const val KEY_TEXT_COLOR = "text_color"
        private const val KEY_ICON_COLOR = "icon_color"
        private const val KEY_ICONS_HOME = "icons_home"
        private const val KEY_ICONS_LIST = "icons_list"
        private const val KEY_ICON_MONO = "icon_mono"
        private const val KEY_ICON_RIGHT = "icon_right"
        private const val KEY_DOCK_MONO = "dock_mono"
        private const val KEY_DOCK_ON = "dock_on"

        private fun sha1(s: String): String =
            MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

        /** The package part of a key, for [AppRepository]'s migration. */
        fun packageOf(key: String): String? = ComponentName.unflattenFromString(key)?.packageName
    }
}
