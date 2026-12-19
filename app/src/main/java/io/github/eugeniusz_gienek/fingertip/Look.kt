package io.github.eugeniusz_gienek.fingertip

import android.text.format.DateFormat
import java.util.Calendar
import java.util.Locale

/** Clock and date format presets, and the ranges of the text size sliders (in sp). */
object Look {
    const val CUSTOM = "custom"

    const val CLOCK_SYSTEM = "system"
    const val CLOCK_24 = "24"
    const val CLOCK_24S = "24s"
    const val CLOCK_12 = "12"
    const val CLOCK_12A = "12a"
    val CLOCK_STYLES = listOf(CLOCK_SYSTEM, CLOCK_24, CLOCK_24S, CLOCK_12, CLOCK_12A, CUSTOM)

    const val DATE_SHORT = "short"
    const val DATE_LONG = "long"
    const val DATE_YEAR = "year"
    const val DATE_NUMERIC = "numeric"
    const val DATE_ISO = "iso"
    const val DATE_HIDDEN = "hidden"
    val DATE_STYLES = listOf(DATE_SHORT, DATE_LONG, DATE_YEAR, DATE_NUMERIC, DATE_ISO, DATE_HIDDEN, CUSTOM)

    val CLOCK_RANGE = 32f..120f
    val DATE_RANGE = 10f..40f
    val APP_RANGE = 14f..48f
    val ICON_RANGE = 16f..72f

    /**
     * The clock pattern to show. "Phone setting" follows Android's 24-hour switch, the others
     * are fixed. TextClock ticks every second on its own when the pattern contains seconds.
     */
    fun clockPattern(style: String, custom: String, phoneIs24: Boolean): String = when (style) {
        CLOCK_24 -> "HH:mm"
        CLOCK_24S -> "HH:mm:ss"
        CLOCK_12 -> "h:mm"
        CLOCK_12A -> "h:mm a"
        CUSTOM -> custom.ifBlank { null } ?: clockPattern(CLOCK_SYSTEM, "", phoneIs24)
        else -> if (phoneIs24) "HH:mm" else "h:mm"
    }

    /** The date pattern to show, or null when the date is hidden. Presets follow the language's own word order. */
    fun datePattern(style: String, custom: String, locale: Locale): String? = when (style) {
        DATE_HIDDEN -> null
        DATE_LONG -> best(locale, "EEEEdMMMM")
        DATE_YEAR -> best(locale, "EEEEdMMMMyyyy")
        DATE_NUMERIC -> best(locale, "ddMMyyyy")
        DATE_ISO -> "yyyy-MM-dd"
        CUSTOM -> custom.ifBlank { null } ?: best(locale, "EEEdMMM")
        else -> best(locale, "EEEdMMM")
    }

    /** Today/now in [pattern], exactly as TextClock will show it. */
    fun sample(pattern: String): String =
        try {
            DateFormat.format(pattern, Calendar.getInstance()).toString()
        } catch (e: RuntimeException) {
            ""
        }

    private fun best(locale: Locale, skeleton: String): String = DateFormat.getBestDateTimePattern(locale, skeleton)
}
