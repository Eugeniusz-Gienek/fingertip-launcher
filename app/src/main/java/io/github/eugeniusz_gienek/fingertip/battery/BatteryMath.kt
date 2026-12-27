package io.github.eugeniusz_gienek.fingertip.battery

import io.github.eugeniusz_gienek.fingertip.monitor.HeatLog
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * One look at the battery. It holds until the next one: [screenOn] and [plugged] say how things were
 * from here on.
 */
internal data class Sample(
    /** Wall clock, ms. */
    val time: Long,
    /** Since the phone started, ms: with sleep, and without. [boot] tells which start that was. */
    val elapsed: Long,
    val awake: Long,
    val boot: Int,
    /** What's in the battery, µAh. 0 if the phone doesn't say. */
    val charge: Int,
    /** In %. */
    val level: Int,
    /** °C × 10. */
    val tenths: Int,
    val millivolts: Int,
    /** As Android reports it; the sign is up to the phone. */
    val microamps: Int,
    val plugged: Boolean,
    val screenOn: Boolean,
    /** The average current since the sample before, measured while the screen was on, without a sign. 0 if it wasn't. */
    val mean: Int = 0,
    /** Where the power comes from, see [Source]. */
    val source: Int = 0,
) {
    /** ms from this sample to a later one. The clock may have been set in between, the phone's uptime can't be. */
    fun until(later: Sample): Long = max(0, if (boot == later.boot) later.elapsed - elapsed else later.time - time)

    val watts: Double get() = abs(microamps.toDouble()) / 1_000_000 * millivolts / 1000
}

/** What was on the screen at some point, from Android's usage records. */
internal class UsageMark(val time: Long, val screenOn: Boolean, val app: String?)

/** From plugging in to unplugging. */
internal class Charge(
    val from: Long,
    val to: Long,
    val ms: Long,
    val fromLevel: Int,
    val toLevel: Int,
    /** µAh that went in. */
    val gained: Int,
    /** What a full battery would hold judging by this charge, µAh; 0 if it was too short to tell. */
    val capacity: Int,
    val maxTenths: Int,
    val peakWatts: Double,
    /** (ms since plugging in, watts), for the graph. */
    val power: List<Pair<Long, Double>> = emptyList(),
    /** Where most of it came from, see [Source]; 0 for charges from before the launcher asked. */
    val source: Int = 0,
) {
    val points: Int get() = toLevel - fromLevel
}

/** One way to charge: how often it was used, how fast it is, how warm it makes the battery (°C × 10). */
internal class Way(val charges: Int, val perHour: Double, val tenths: Double)

/** Cable against wireless, on the levels [from]..[to] that were charged both ways; 0..0 if there are too few of them. */
internal class Ways(val cable: Way, val wireless: Way, val from: Int, val to: Int) {
    val comparable: Boolean get() = to > 0
}

/**
 * On the cable at 100%: for how long, and how much of that no current went in or out. [rests]: does the battery
 * get a rest then? Null if it's too early to tell.
 */
internal class AtFull(val ms: Long, val rest: Long, val rests: Boolean?)

/** Screen on or screen off: how long, how much. [measured]: by the current, not by the charge counter. */
internal class Part(var ms: Long = 0, var used: Double = 0.0, var asleep: Long = 0, var measured: Boolean = false) {
    /** µAh per hour. */
    val rate: Double get() = if (ms <= 0) 0.0 else used / (ms / 3_600_000.0)
}

/**
 * Is there enough to go by for a rate with the screen [on], [off], and for both together?
 *
 * The charge counter moves in steps of [step] and may come a minute late, and the current isn't exact either. What
 * was used with the screen off is what's left of a sum, so it gets all of that. It has to be little next to
 * the number, or little per hour. And off the cable something is always used: if nothing was counted, it's
 * just too early.
 */
internal class Clear(on: Part, off: Part, step: Int, private val full: Int, private val plugged: Boolean) {
    private val doubt = step + if (on.measured) on.rate / 60 + abs(on.used) * OFF_BY else 0.0

    val on: Boolean = clear(on.ms, on.used, if (on.measured) 0.0 else doubt)
    val off: Boolean = clear(off.ms, off.used, doubt)
    val all: Boolean = this.on && off.ms * 10 < on.ms || clear(on.ms + off.ms, on.used + off.used, doubt)

    private fun clear(ms: Long, used: Double, doubt: Double): Boolean {
        if (ms < ENOUGH_MS || !plugged && used <= 0) return false
        return abs(used) >= TIMES * doubt || doubt / (ms / 3_600_000.0) <= full * PER_HOUR
    }

    private companion object {
        const val ENOUGH_MS = 60_000L
        const val TIMES = 4
        const val PER_HOUR = 0.003

        /** How exact a phone's current is, give or take. */
        const val OFF_BY = 0.05
    }
}

internal class AppPart(val app: String, val ms: Long, val used: Double)

/** Where the battery went between [from] and [to]. */
internal class Drain(val from: Long, val to: Long, val on: Part, val off: Part, val apps: List<AppPart>)

internal class Day(val start: Long, var used: Double = 0.0, var charged: Double = 0.0, var screenMs: Long = 0)

/**
 * Turns samples into answers. No Android in here, so all of it can be tested with made-up batteries.
 */
internal object BatteryMath {
    /** A cable that's out for less than this just wobbled. */
    private const val WOBBLE_MS = 3 * 60_000L

    /** Below this many percent a charge says little about the whole battery. */
    const val MEASURE_POINTS = 25

    /** Does this phone say how much charge there is? One that's never above zero counts from who knows where. */
    fun tells(samples: List<Sample>): Boolean = samples.any { it.charge > 0 } && samples.any { it.charge != samples[0].charge }

    /**
     * Phones don't agree on units: µAh and µA are what Android asks for, some report mAh or mA. Phones that
     * don't tell at all get by on the level in %, which is coarser but works. [design]: µAh when new.
     */
    fun normalize(samples: List<Sample>, design: Int): List<Sample> {
        val top = samples.maxOfOrNull { it.charge } ?: return samples
        val factor = if (top in 1..99_999) 1000 else 1
        val tells = tells(samples)
        val currentFactor = if (HeatLog.inMilliamps(samples.maxOf { abs(it.microamps) })) 1000 else 1
        if (tells && factor == 1 && currentFactor == 1) return mended(samples)
        val same = samples.map {
            it.copy(
                charge = if (tells) it.charge * factor else (design / 100.0 * it.level).toInt(),
                microamps = it.microamps * currentFactor, mean = it.mean * currentFactor,
            )
        }
        return if (tells) mended(same) else same
    }

    /** So many percent out of the blue, and it's the counter that has jumped, not the battery. */
    private const val JUMP = 6

    /** Some counters start from anywhere after a restart. The level goes on as before, so the counter is made to as well. */
    private fun mended(samples: List<Sample>): List<Sample> {
        // What one percent is on this counter: from one moment when the level changes to the next in the same direction.
        val steps = ArrayList<Double>()
        var before = 0
        for (i in 1 until samples.size) {
            val points = samples[i].level - samples[i - 1].level
            if (points == 0) continue
            val way = if (points > 0) 1 else -1
            if (abs(points) > 1) {
                before = 0
                continue
            }
            if (before * way > 0) steps += (samples[i].charge - samples[abs(before)].charge).toDouble() * way
            before = i * way
        }
        if (steps.size < 5) return samples
        steps.sort()
        val percent = steps[steps.size / 2]
        if (percent <= 0) return samples
        var shift = 0.0
        return samples.mapIndexed { i, s ->
            if (i > 0) {
                val expected = (s.level - samples[i - 1].level) * percent
                val moved = s.charge - samples[i - 1].charge
                if (abs(moved - expected) > JUMP * percent + abs(expected) / 2) shift += expected - moved
            }
            if (shift == 0.0) s else s.copy(charge = (s.charge + shift).toInt())
        }
    }

    /**
     * What 100% is, µAh. [measured] is best. Without it the phone's own counter against its level tells
     * what the phone itself goes by, and that's still closer than what the battery held when new.
     */
    fun full(samples: List<Sample>, measured: Int, design: Int): Int {
        if (measured > 0) return measured
        val learned = samples.filter { it.level >= 50 && it.charge > 0 }.map { it.charge * 100L / it.level }.sorted().let { it.getOrNull(it.size / 2) ?: 0L }
        val believable = design <= 0 || learned in (design * 0.5).toLong()..(design * 1.15).toLong()
        return if (learned > 0 && believable) learned.toInt() else max(0, design)
    }

    /** The smallest step this phone's counter was seen to take, µAh. One percent if it hasn't moved at all. */
    fun step(samples: List<Sample>, full: Int): Int {
        var smallest = Int.MAX_VALUE
        for (i in 1 until samples.size) {
            val moved = abs(samples[i].charge - samples[i - 1].charge)
            if (moved in 1 until smallest) smallest = moved
        }
        return if (smallest < Int.MAX_VALUE) smallest else full / 100
    }

    // ---------------------------------------------------------------- charging

    /** Stretches on the cable, as index ranges; the last index is the first sample after unplugging (or the newest). */
    private fun plugged(samples: List<Sample>): List<IntRange> {
        val out = mutableListOf<IntRange>()
        var start = -1
        for (i in samples.indices) {
            if (samples[i].plugged) {
                // Fuller than when we last looked: it was plugged in while nobody was watching.
                if (start < 0) start = if (i > 0 && samples[i].charge > samples[i - 1].charge) i - 1 else i
            } else if (start >= 0) {
                out += start..i
                start = -1
            }
        }
        if (start >= 0) out += start..samples.lastIndex
        // Put back together what a wobbling cable took apart.
        val joined = mutableListOf<IntRange>()
        for (r in out) {
            val last = joined.lastOrNull()
            if (last != null && samples[last.last].until(samples[r.first]) < WOBBLE_MS) joined[joined.lastIndex] = last.first..r.last else joined += r
        }
        return joined
    }

    /** All charges worth mentioning, oldest first. */
    fun charges(samples: List<Sample>, real: Real? = null): List<Charge> = plugged(samples).mapNotNull { r ->
        val run = samples.subList(r.first, r.last + 1)
        val first = run.first()
        val fullest = run.maxBy { it.charge }
        val gained = fullest.charge - first.charge
        val top = run.maxOf { it.level }
        if (top - first.level < 2 && gained <= 0 || run.size < 2) return@mapNotNull null
        // Many a phone stays on the cable for hours after it's full: that's not charging any more.
        val done = run.indexOfFirst { it.charge >= fullest.charge - abs(fullest.charge) / 500 } // some counters go below zero
        val on = run.subList(0, done + 1).filter { it.plugged }
        val poured = if (real?.byCurrent == true) poured(run, 0..done, real.outward)?.toInt() else null
        Charge(
            from = first.time,
            to = run[done].time,
            ms = first.until(run[done]),
            fromLevel = first.level,
            toLevel = top,
            gained = poured ?: max(0, gained),
            capacity = capacity(run, real?.takeIf { it.byCurrent }),
            maxTenths = run.maxOf { it.tenths },
            peakWatts = on.maxOfOrNull { it.watts } ?: 0.0,
            power = on.map { first.until(it) to it.watts },
            source = source(on),
        )
    }.filter { it.points >= 2 }

    /** Where the power came from for most of the time. */
    private fun source(on: List<Sample>): Int {
        val ms = HashMap<Int, Long>()
        for (i in on.indices) if (on[i].source != 0) ms.merge(on[i].source, if (i + 1 < on.size) on[i].until(on[i + 1]) else 1L, Long::plus)
        return ms.maxByOrNull { it.value }?.key ?: 0
    }

    /** With fewer percents in common, it would be chance. */
    private const val COMMON = 5

    /**
     * Which is faster, which is warmer? The fuller the battery, the slower any charger, so whole charges can't
     * be compared. The time for each single percent can, if it was charged both ways. Null if wireless never was.
     */
    fun ways(samples: List<Sample>, charges: List<Charge>): Ways? {
        val wirelessly = charges.count { it.source == Source.WIRELESS }
        if (wirelessly == 0) return null
        class Percent(var times: Int = 0, var ms: Long = 0, var tenths: Double = 0.0)
        val cable = HashMap<Int, Percent>()
        val wireless = HashMap<Int, Percent>()
        var up: Sample? = null // when the level last went up
        for (i in 1 until samples.size) {
            val a = samples[i - 1]
            val b = samples[i]
            if (!a.plugged || !b.plugged || a.source == 0 || a.source != b.source || b.level !in a.level..a.level + 1) {
                up = null
            } else if (b.level == a.level + 1) {
                val began = up
                if (began != null && began.level == a.level) {
                    val p = (if (b.source == Source.WIRELESS) wireless else cable).getOrPut(a.level, ::Percent)
                    p.times++
                    p.ms += began.until(b)
                    p.tenths += (began.tenths + b.tenths) / 2.0
                }
                up = b
            }
        }
        val common = cable.keys.filter { it in wireless }
        val enough = common.size >= COMMON
        fun way(count: Int, percents: Map<Int, Percent>): Way {
            if (!enough) return Way(count, 0.0, 0.0)
            val hours = common.sumOf { percents.getValue(it).run { ms.toDouble() / times } } / 3_600_000
            return Way(count, if (hours > 0) common.size / hours else 0.0, common.sumOf { percents.getValue(it).run { tenths / times } } / common.size)
        }
        return Ways(
            way(charges.count { Source.wired(it.source) }, cable), way(wirelessly, wireless),
            from = if (enough) common.min() else 0, to = if (enough) common.max() + 1 else 0,
        )
    }

    /**
     * The [fresh] charges that are news. Samples are only looked at from some day on, and if that falls into
     * the middle of a charge, the rest of it looks like another one.
     */
    fun news(kept: List<Charge>, fresh: List<Charge>): List<Charge> = fresh.filter { f -> kept.none { it.from < f.from && f.from < it.to } }

    /**
     * How much a full battery holds, judging by one charge. The level only comes in whole percent, but
     * the moments when it goes up are exact: so it's measured from one such moment to another.
     */
    internal fun capacity(run: List<Sample>, real: Real? = null): Int {
        val span = steps(run) ?: return 0
        val from = run[span.first]
        val to = run[span.last]
        val points = to.level - from.level
        if (points < MEASURE_POINTS) return 0
        val gained = real?.let { poured(run, span, it.outward) } ?: (to.charge - from.charge).toDouble()
        return if (gained > 0) (gained * 100 / points).toInt() else 0
    }

    /** From the first to the last moment when the level went up by exactly one; null if there weren't two. */
    private fun steps(run: List<Sample>): IntRange? {
        var from = -1
        var to = -1
        for (i in 1 until run.size) {
            // Exactly one step up, or it's not clear when it happened.
            if (run[i].level != run[i - 1].level + 1) continue
            if (from < 0) from = i
            to = i
        }
        return if (to > from) from..to else null
    }

    // ---------------------------------------------------------------- counter and current

    /**
     * [samples] with a charge that fits the current. [amps]: what to multiply the current with to fit the charge.
     * [byCurrent]: is the current what everything goes by? [outward]: its sign while the battery is being used.
     */
    internal class Real(val samples: List<Sample>, val amps: Double, val byCurrent: Boolean, val outward: Int)

    /** While charging, the current changes slowly. */
    private const val DENSE_MS = 5 * 60_000L

    /** One look at the phone this long, and all of them together, tell how counter and current compare. */
    private const val LOOK_MS = 3 * 60_000L
    private const val LOOKS_MS = 15 * 60_000L

    /** Close to 100% the level runs ahead of what's really going in or out, so that's no place to compare. */
    private const val LOOKS_BELOW = 95

    /** Further apart than that, it's the current that's wrong: some phones with two cells only report one, say. */
    private val BELIEVABLE = 0.7..1.45

    /**
     * On many a phone the "charge counter" doesn't count: it's the level in % times what the phone believes is a
     * full battery. That belief can be years old, and then every mAh is too big. The current is measured, so
     * the counter is held against it: during charges of 25% and more, and until there is one, during longer
     * looks at the phone.
     */
    fun real(samples: List<Sample>): Real {
        val outward = outward(samples)
        val asIs = Real(samples, 1.0, false, outward)
        if (!tells(samples)) return asIs
        val k = byCharges(samples, outward) ?: byLooks(samples) ?: return asIs
        if (k !in BELIEVABLE) return Real(samples, k, false, outward)
        return Real(
            samples.map { it.copy(charge = (it.charge / k).toInt()) }, 1.0, true, outward,
        )
    }

    /** The sign of the current while the battery is being used. 0 if it's the same on the cable: then it says nothing. */
    private fun outward(samples: List<Sample>): Int {
        fun sign(plugged: Boolean): Int {
            val flowing = samples.filter { it.plugged == plugged && it.microamps != 0 }
            return if (flowing.isEmpty()) 0 else if (flowing.count { it.microamps < 0 } * 2 >= flowing.size) -1 else 1
        }
        return sign(plugged = false).takeIf { it != sign(plugged = true) } ?: 0
    }

    private fun byCharges(samples: List<Sample>, outward: Int): Double? {
        var counted = 0.0
        var measured = 0.0
        for (r in plugged(samples).takeLast(20)) {
            val run = samples.subList(r.first, r.last + 1)
            val span = steps(run) ?: continue
            if (run[span.last].level - run[span.first].level < MEASURE_POINTS) continue
            measured += poured(run, span, outward) ?: continue
            counted += run[span.last].charge - run[span.first].charge
        }
        return if (measured > 0 && counted > 0) counted / measured else null
    }

    /**
     * The counter may move only every few minutes. When it does, it's right, so a look counts from the first
     * time it moved to the last.
     */
    private fun byLooks(samples: List<Sample>): Double? {
        var counted = 0.0
        var measured = 0.0
        var ms = 0L
        var began = -1 // when the counter first moved during this look
        var look = 0L // since then
        var flowed = 0.0
        var good = Triple(0L, 0, 0.0) // the same up to the last time it moved: ms, µAh counted, µAh by the current
        for (i in 1..samples.size) {
            val a = samples[i - 1]
            val b = samples.getOrNull(i)
            val time = if (b == null) 0 else a.until(b)
            val amps = if (b == null || !a.screenOn || a.plugged || b.plugged || time !in 1..GAP_MS || a.level >= LOOKS_BELOW) 0 else lit(b)
            if (amps > 0) {
                if (began >= 0) {
                    look += time
                    flowed += amps * (time / 3_600_000.0)
                }
                if (b!!.charge != a.charge) {
                    if (began < 0) began = i else good = Triple(look, samples[began].charge - b.charge, flowed)
                }
                continue
            }
            if (good.first >= LOOK_MS) {
                ms += good.first
                counted += good.second
                measured += good.third
            }
            began = -1
            look = 0
            flowed = 0.0
            good = Triple(0L, 0, 0.0)
        }
        return if (ms >= LOOKS_MS && measured > 0 && counted > 0) counted / measured else null
    }

    /** The current up to [b] with the screen on and no cable. 0 if it isn't known. */
    private fun lit(b: Sample): Int =
        // Older records only have the current at that moment, and just after the screen went off that's no help.
        if (b.mean > 0) b.mean else if (b.screenOn && !b.plugged) abs(b.microamps) else 0

    /** What went into the battery during [span], µAh by the current. Null if nobody looked often enough. */
    private fun poured(run: List<Sample>, span: IntRange, outward: Int): Double? {
        var sum = 0.0
        for (i in span.first until span.last) {
            val a = run[i]
            val b = run[i + 1]
            val ms = a.until(b)
            if (ms > DENSE_MS) return null
            val amps = if (b.mean > 0) b.mean.toDouble() else (abs(a.microamps.toDouble()) + abs(b.microamps)) / 2
            // Even on the cable it can go out: a weak charger and a game, say. (Once it's unplugged, it always does.)
            val flowing = if (b.plugged) b.microamps else a.microamps
            sum += (if (flowing * outward > 0) -amps else amps) * ms / 3_600_000
        }
        return if (sum > 0) sum else null
    }

    /** The capacity now: the last ten charges that could tell, the longer ones counting more. 0 if there are none yet. */
    fun capacityNow(charges: List<Charge>): Int {
        val good = charges.filter { it.capacity > 0 }.takeLast(10)
        val weight = good.sumOf { it.points }
        return if (weight == 0) 0 else (good.sumOf { it.capacity.toDouble() * it.points } / weight).toInt()
    }

    /**
     * What a charge costs, in full cycles. The rule of thumb behind it: from 3.92 V up, every 0.1 V less
     * at the top doubles the life of a lithium battery (Choi & Lim 2002, Asakura et al. 2003). So the
     * last percents are the expensive ones. Real batteries differ; it's good for comparing charges.
     */
    fun wear(fromLevel: Int, toLevel: Int): Double = max(0.0, wearTo(toLevel) - wearTo(fromLevel))

    private fun wearTo(level: Int): Double {
        val v = volts(level)
        if (v >= KNEE) return 2.0.pow((v - TOP) / 0.1)
        return 2.0.pow((KNEE - TOP) / 0.1) * level / KNEE_LEVEL
    }

    /** Resting voltage of an ordinary lithium cell, every 10%. */
    private val CURVE = doubleArrayOf(3.50, 3.68, 3.74, 3.77, 3.79, 3.82, 3.87, 3.92, 4.00, 4.09, 4.20)
    private const val KNEE = 3.92
    private const val KNEE_LEVEL = 70
    private const val TOP = 4.20

    private fun volts(level: Int): Double {
        val x = level.coerceIn(0, 100) / 10.0
        val i = min(x.toInt(), 9)
        return CURVE[i] + (CURVE[i + 1] - CURVE[i]) * (x - i)
    }

    // ---------------------------------------------------------------- discharging

    /** Index of the first sample off the cable since the last charge; if it's on the cable now, of the stretch before. -1 if none. */
    fun sinceCharge(samples: List<Sample>): IntRange? {
        var end = samples.lastIndex
        while (end >= 0 && samples[end].plugged) end--
        if (end < 0) return null
        var start = end
        while (start > 0 && !samples[start - 1].plugged) start--
        // The first sample back on the cable still tells what was used until then.
        return start..min(end + 1, samples.lastIndex)
    }

    /** Longer than this between two samples, and nobody was there to measure the current. */
    private const val GAP_MS = 90_000L

    /** Below that the counter is too coarse to doubt the current, µAh. */
    private const val BELIEVE_FROM = 50_000

    private class Spent(/** µAh from each sample to the next one. */ val by: DoubleArray, /** Is it known by the current, screen on? */ val measured: BooleanArray)

    /**
     * What was used from each sample to the next, off the cable; what came in, on it.
     *
     * The charge counter is good at sums, but it moves in steps and comes late: after a short look at the phone
     * it often only moves when the screen is off again. So with the screen on it's the current that counts,
     * read every few seconds, and the time with the screen off gets what's left of the sum.
     */
    private fun spent(samples: List<Sample>, amps: Double): Spent {
        val n = max(0, samples.size - 1)
        val by = DoubleArray(n) { (samples[it].charge - samples[it + 1].charge).toDouble() }
        val measured = BooleanArray(n)
        var from = 0
        while (from < n) {
            if (samples[from].plugged) {
                from++
                continue
            }
            var to = from // one stretch without the cable: from sample [from] to sample [to]
            while (to < n && !samples[to].plugged) to++
            share(samples, from until to, by, measured, amps)
            from = to
        }
        return Spent(by, measured)
    }

    private fun share(samples: List<Sample>, stretch: IntRange, by: DoubleArray, measured: BooleanArray, amps: Double) {
        val total = stretch.sumOf { by[it] }
        val current = HashMap<Int, Double>()
        var ms = 0L
        var lit = 0.0
        val short = stretch.filter { samples[it].screenOn && samples[it].until(samples[it + 1]) <= GAP_MS }
        for (i in short) {
            val b = samples[i + 1]
            val flowing = lit(b)
            if (flowing == 0) continue
            val time = samples[i].until(b)
            current[i] = flowing * amps * (time / 3_600_000.0)
            ms += time
            lit += current.getValue(i)
        }
        if (ms == 0L) return
        // Too short a look for a reading: like the others.
        for (i in short) if (i !in current) current[i] = lit / ms * samples[i].until(samples[i + 1])
        val on = current.values.sum()
        // Not every phone's current can be believed.
        if (total >= BELIEVE_FROM && on > total * 1.5) return
        val rest = stretch.filter { it !in current }
        val left = max(0.0, total - on)
        val counted = rest.sumOf { max(0.0, by[it]) }
        val time = rest.sumOf { samples[it].until(samples[it + 1]) }
        for (i in rest) by[i] = if (counted > 0) left * max(0.0, by[i]) / counted else if (time > 0) left * samples[i].until(samples[i + 1]) / time else 0.0
        for ((i, used) in current) {
            by[i] = used
            measured[i] = true
        }
    }

    /**
     * Where the battery went. Between two samples it's shared out by time: over the apps that were on
     * the screen meanwhile ([marks], oldest first), and if the launcher wasn't there to see the screen
     * go off, over screen on and off too, with a lit screen counting much more.
     */
    fun drain(samples: List<Sample>, marks: List<UsageMark>, amps: Double = 1.0): Drain {
        val on = Part()
        val off = Part()
        val appMs = HashMap<String, Long>()
        val appUsed = HashMap<String, Double>()
        val spent = spent(samples, amps)
        var measured = 0L
        var m = 0
        for (i in 1 until samples.size) {
            val a = samples[i - 1]
            val b = samples[i]
            if (a.plugged) continue
            val ms = a.until(b)
            if (ms <= 0) continue
            val used = max(0.0, spent.by[i - 1])
            if (spent.measured[i - 1]) measured += ms
            // Pieces of this interval: until when, screen, app.
            while (m < marks.size && marks[m].time <= a.time) m++
            var screen = a.screenOn
            var app = marks.getOrNull(m - 1)?.app
            val pieces = mutableListOf<Triple<Long, Boolean, String?>>()
            var at = a.time
            var k = m
            while (k < marks.size && marks[k].time < b.time) {
                pieces += Triple(marks[k].time - at, screen, app)
                at = marks[k].time
                screen = marks[k].screenOn
                app = marks[k].app
                k++
            }
            pieces += Triple(max(0, b.time - at), screen, app)
            val weight = pieces.sumOf { it.first * weightOf(it.second) }
            val whole = pieces.sumOf { it.first }
            if (whole <= 0) continue
            val sleep = if (a.boot == b.boot) max(0, ms - (b.awake - a.awake)) else 0
            val dark = pieces.filter { !it.second }.sumOf { it.first }
            for ((t, lit, who) in pieces) {
                if (t <= 0) continue
                val share = used * t * weightOf(lit) / weight
                val time = ms * t / whole
                if (lit) {
                    on.ms += time
                    on.used += share
                    if (who != null) {
                        appMs.merge(who, time, Long::plus)
                        appUsed.merge(who, share, Double::plus)
                    }
                } else {
                    off.ms += time
                    off.used += share
                    // The phone only sleeps with the screen off.
                    off.asleep += min(time, sleep * t / dark)
                }
            }
        }
        on.measured = measured > on.ms / 2
        val apps = appUsed.map { (app, used) -> AppPart(app, appMs[app] ?: 0, used) }.sortedByDescending { it.used }
        return Drain(samples.firstOrNull()?.time ?: 0, samples.lastOrNull()?.time ?: 0, on, off, apps)
    }

    /** What went out with the screen on and with it off; less than nothing if it came in. */
    fun flow(samples: List<Sample>, amps: Double = 1.0): Pair<Part, Part> {
        val on = Part()
        val off = Part()
        val spent = spent(samples, amps)
        var measured = 0L
        for (i in 1 until samples.size) {
            val a = samples[i - 1]
            val b = samples[i]
            val part = if (a.screenOn) on else off
            val ms = a.until(b)
            part.ms += ms
            part.used += spent.by[i - 1]
            if (spent.measured[i - 1]) measured += ms
            if (!a.screenOn && a.boot == b.boot) part.asleep += (ms - (b.awake - a.awake)).coerceIn(0, ms)
        }
        on.measured = measured > on.ms / 2
        return on to off
    }

    // ---------------------------------------------------------------- full, and still on the cable

    /** What the phone does with a full battery on the cable, during the last [WEEK_MS]. [full]: µAh. */
    fun atFull(samples: List<Sample>, full: Int): AtFull {
        val since = (samples.lastOrNull()?.time ?: 0) - WEEK_MS
        var ms = 0L
        var rest = 0L
        var stay = 0L
        var longest = 0L
        for (i in 1 until samples.size) {
            val a = samples[i - 1]
            val b = samples[i]
            if (a.time < since || !a.plugged || !b.plugged || a.level < 100 || b.level < 100) {
                stay = 0
                continue
            }
            val time = a.until(b)
            ms += time
            stay += time
            longest = max(longest, stay)
            // Half a percent an hour: that's nobody using it, and nobody filling it.
            if (max(b.mean, abs(b.microamps)) < full / 200) rest += time
        }
        val rests = when {
            samples.none { it.microamps != 0 } -> null
            rest >= RESTS_MS -> true
            longest >= STAYS_MS -> false
            else -> null
        }
        return AtFull(ms, rest, rests)
    }

    private const val WEEK_MS = 7 * 86_400_000L
    private const val RESTS_MS = 10 * 60_000L
    private const val STAYS_MS = 90 * 60_000L

    /** What the phone itself takes for a full battery, µAh; 0 if it doesn't say or can't be right. */
    fun believed(samples: List<Sample>, design: Int): Int {
        if (!tells(samples)) return 0
        val top = samples.filter { it.level >= 100 }.maxOfOrNull { it.charge } ?: return 0
        return if (top > 0 && (design <= 0 || top in design / 2..design * 6 / 5)) top else 0
    }

    private fun weightOf(screenOn: Boolean) = if (screenOn) 15.0 else 1.0

    /** Used, charged and screen time per day, oldest first, days without anything included. [dayOf]: start of the day a moment belongs to. */
    fun days(samples: List<Sample>, count: Int, dayOf: (Long) -> Long, before: (Long) -> Long): List<Day> {
        val last = samples.lastOrNull() ?: return emptyList()
        val days = ArrayDeque<Day>()
        var d = dayOf(last.time)
        repeat(count) {
            days.addFirst(Day(d))
            d = before(d)
        }
        val byStart = days.associateBy { it.start }
        for (i in 1 until samples.size) {
            val a = samples[i - 1]
            val b = samples[i]
            val day = byStart[dayOf(b.time)] ?: continue
            if (a.plugged) day.charged += max(0, b.charge - a.charge) else day.used += max(0, a.charge - b.charge)
            if (a.screenOn) day.screenMs += a.until(b)
        }
        return days.toList()
    }
}
