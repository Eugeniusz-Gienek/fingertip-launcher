package io.github.eugeniusz_gienek.fingertip.battery

import kotlin.math.roundToInt

/** How it has gone since the cable went in or came out, for the battery notification. */
internal class Session(
    val plugged: Boolean,
    /** Wall clock, ms. */
    val since: Long,
    /** What was used, µAh; less than nothing while it's charging. */
    val on: Part,
    val off: Part,
    /** What 100% is, µAh; 0 if unknown. */
    val full: Int,
    /** Does the phone say how much charge there is? If not, there are only percents. */
    val tells: Boolean,
    /** µAh per hour off the cable during the last week; 0 if there's too little to tell. */
    val usual: Double,
    /** The steps the counter moves in, µAh. */
    val step: Int = 0,
) {
    val all: Part get() = Part(on.ms + off.ms, on.used + off.used)

    val clear = Clear(on, off, step, full, plugged)

    fun percent(used: Double): Double = if (full > 0) used * 100 / full else 0.0

    /**
     * ms until empty at [level]%, 0 if unknown. The first hour leans on the last week, because ten minutes
     * of reading or of gaming say little about the rest of the day; later this stretch counts more and more.
     */
    fun lasts(level: Int): Long {
        if (plugged || full <= 0) return 0
        val all = all
        val hours = all.ms / 3_600_000.0
        val rate = when {
            usual > 0 -> (usual + all.used) / (1 + hours)
            all.ms >= ENOUGH_MS -> all.rate
            else -> 0.0
        }
        if (rate <= 0) return 0
        return (level / 100.0 * full / rate * 6).roundToInt().coerceAtLeast(1) * 600_000L
    }

    companion object {
        private const val ENOUGH_MS = 10 * 60_000L
        private const val WEEK_ENOUGH_MS = 30 * 60_000L

        /** [raw]: the last week or so. [measured]: the capacity from past charges, µAh. [designMah]: 0 if unknown. */
        fun of(raw: List<Sample>, measured: Int, designMah: Int): Session? {
            val last = raw.lastOrNull() ?: return null
            val tells = BatteryMath.tells(raw) || last.charge > 0
            val real = BatteryMath.real(BatteryMath.normalize(raw, if (designMah > 0) designMah * 1000 else BatteryReport.SOME_BATTERY))
            val samples = real.samples
            var start = samples.lastIndex
            while (start > 0 && samples[start - 1].plugged == last.plugged) start--
            val (on, off) = BatteryMath.flow(samples.subList(start, samples.size), real.amps)
            val week = BatteryMath.drain(samples, emptyList(), real.amps).let { Part(it.on.ms + it.off.ms, it.on.used + it.off.used) }
            val full = BatteryMath.full(samples, measured, designMah * 1000)
            return Session(
                plugged = last.plugged,
                since = samples[start].time,
                on = on,
                off = off,
                full = full,
                tells = tells,
                usual = if (week.ms >= WEEK_ENOUGH_MS) week.rate else 0.0,
                step = BatteryMath.step(samples, full),
            )
        }
    }
}
