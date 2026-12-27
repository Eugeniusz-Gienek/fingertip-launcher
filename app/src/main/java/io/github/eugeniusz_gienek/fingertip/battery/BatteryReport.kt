package io.github.eugeniusz_gienek.fingertip.battery

import java.time.Instant
import java.time.ZoneId

/** Everything the battery screen shows, worked out in one go from what's on record. */
internal class BatteryReport(
    /** Does the phone say how much charge is in the battery? Without that there's no health, no mAh. */
    val tells: Boolean,
    /** µAh when new, and now. 0 if not known (yet). */
    val design: Int,
    val capacity: Int,
    /** All charges on record, oldest first; the last one may still be going on. */
    val charges: List<Charge>,
    val charging: Boolean,
    /** Since the last charge; while charging, the time before it. */
    val drain: Drain?,
    /** False if the record began somewhere along the way. */
    val wholeDrain: Boolean,
    /** What 100% is in µAh: measured, or as when new. */
    val full: Int,
    /** % per hour during the last week, 0 if there's too little to tell. */
    val onRate: Double,
    val offRate: Double,
    val days: List<Day>,
    /** When the record begins, 0 if it's empty. */
    val since: Long,
    /** The steps the counter moves in, µAh. */
    val step: Int,
    /** Cable against wireless; null if it was never charged wirelessly. */
    val ways: Ways?,
    val atFull: AtFull,
    /** What the phone itself takes for a full battery, µAh; 0 if it doesn't say. */
    val believed: Int,
) {
    /** For the [drain]. */
    val clear: Clear? = drain?.let { Clear(it.on, it.off, step, full, plugged = false) }

    fun percent(used: Double): Double = if (full > 0) used * 100 / full else 0.0

    val measured: List<Charge> get() = charges.filter { it.capacity > 0 }
    val lastCharge: Charge? get() = charges.lastOrNull()

    companion object {
        private const val WEEK_MS = 7 * 86_400_000L
        private const val ENOUGH_MS = 30 * 60_000L
        const val DAYS = 30

        /** If neither the phone nor its maker says anything, the numbers only have to add up to 100%. */
        const val SOME_BATTERY = 4_000_000

        /**
         * [raw]: samples as recorded. [kept]: charges noted earlier. [designMah]: 0 if unknown.
         * [marks]: what was on the screen between two moments.
         */
        fun make(raw: List<Sample>, kept: List<Charge>, designMah: Int, zone: ZoneId, marks: (Long, Long) -> List<UsageMark>): BatteryReport {
            val tells = BatteryMath.tells(raw)
            val normal = BatteryMath.normalize(raw, if (designMah > 0) designMah * 1000 else SOME_BATTERY)
            val real = BatteryMath.real(normal)
            val samples = real.samples
            // The same charge may be in both; the fresh one also knows its graph.
            val fresh = BatteryMath.news(kept, BatteryMath.charges(samples, real))
            val charges = (kept.associateBy { it.from } + fresh.associateBy { it.from }).values.sortedBy { it.from }
                .let { all -> if (tells) all else all.map { it.withoutCapacity() } }
            val capacity = BatteryMath.capacityNow(charges)
            // Some phones carry a number that can't be true (1000 mAh, say). Then better none.
            val design = (designMah * 1000).takeIf { it > 0 && capacity < it * 1.25 } ?: 0
            val full = BatteryMath.full(samples, capacity, design).takeIf { it > 0 } ?: SOME_BATTERY

            val stretch = BatteryMath.sinceCharge(samples)
            val drain = stretch?.let { r ->
                val part = samples.subList(r.first, r.last + 1)
                BatteryMath.drain(part, marks(part.first().time, part.last().time), real.amps)
            }
            val week = samples.lastOrNull()?.let { last -> samples.dropWhile { it.time < last.time - WEEK_MS } }.orEmpty()
            val usual = BatteryMath.drain(week, emptyList(), real.amps)
            fun rate(p: Part) = if (p.ms < ENOUGH_MS || full <= 0) 0.0 else p.rate * 100 / full

            return BatteryReport(
                tells = tells,
                design = design,
                full = full,
                capacity = capacity,
                charges = charges,
                charging = samples.lastOrNull()?.plugged == true,
                drain = drain,
                wholeDrain = stretch != null && stretch.first > 0,
                onRate = rate(usual.on),
                offRate = rate(usual.off),
                days = BatteryMath.days(
                    samples, DAYS,
                    dayOf = { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().atStartOfDay(zone).toInstant().toEpochMilli() },
                    before = { Instant.ofEpochMilli(it).atZone(zone).toLocalDate().minusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() },
                ),
                since = listOfNotNull(charges.firstOrNull()?.from, samples.firstOrNull()?.time).minOrNull() ?: 0,
                step = BatteryMath.step(samples, full),
                ways = BatteryMath.ways(samples, charges),
                atFull = BatteryMath.atFull(samples, full),
                believed = BatteryMath.believed(normal, designMah * 1000),
            )
        }

        private fun Charge.withoutCapacity() = Charge(from, to, ms, fromLevel, toLevel, gained, 0, maxTenths, peakWatts, power, source)
    }
}
