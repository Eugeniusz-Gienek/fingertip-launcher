package io.github.eugeniusz_gienek.fingertip.monitor

import android.content.Context
import android.icu.text.MeasureFormat
import android.icu.text.NumberFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.text.format.Formatter
import io.github.eugeniusz_gienek.fingertip.R
import java.util.Locale

/** Numbers the way the phone's language writes them. */
internal class Formats(private val context: Context) {
    private val locale: Locale get() = context.resources.configuration.locales[0] ?: Locale.getDefault()

    fun size(kilobytes: Long): String = Formatter.formatShortFileSize(context, kilobytes * 1024)

    fun percent(v: Float, decimals: Int): String = NumberFormat.getPercentInstance(locale).apply {
        minimumFractionDigits = decimals
        maximumFractionDigits = decimals
    }.format(v / 100.0)

    fun celsius(v: Float): String = measure(v, MeasureUnit.CELSIUS, 1, MeasureFormat.FormatWidth.NARROW)

    fun measure(v: Number, unit: MeasureUnit, decimals: Int, width: MeasureFormat.FormatWidth = MeasureFormat.FormatWidth.SHORT): String {
        val number = NumberFormat.getInstance(locale).apply {
            minimumFractionDigits = decimals
            maximumFractionDigits = decimals
        }
        return MeasureFormat.getInstance(locale, width, number).format(Measure(v, unit))
    }

    fun duration(ms: Long): String {
        val seconds = ms / 1000
        val parts = when {
            seconds < 60 -> listOf(Measure(seconds, MeasureUnit.SECOND))
            seconds < 600 && seconds % 60 != 0L -> listOf(Measure(seconds / 60, MeasureUnit.MINUTE), Measure(seconds % 60, MeasureUnit.SECOND))
            seconds < 3600 -> listOf(Measure(seconds / 60, MeasureUnit.MINUTE))
            seconds < 86_400 -> listOf(Measure(seconds / 3600, MeasureUnit.HOUR), Measure(seconds % 3600 / 60, MeasureUnit.MINUTE))
            else -> listOf(Measure(seconds / 86_400, MeasureUnit.DAY), Measure(seconds % 86_400 / 3600, MeasureUnit.HOUR))
        }
        // "3 hr" rather than "3 hr, 0 min"
        val told = parts.filterIndexed { i, m -> i == 0 || m.number.toLong() != 0L }
        return MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT).formatMeasures(*told.toTypedArray())
    }

    fun hours(count: Int): String = MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT).format(Measure(count, MeasureUnit.HOUR))

    fun ago(ms: Long): String = context.getString(R.string.mon_ago, duration(ms))
}
