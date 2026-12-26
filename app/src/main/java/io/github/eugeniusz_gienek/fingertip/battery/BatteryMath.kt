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
internal class Sample(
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
) {
    val points: Int get() = toLevel - fromLevel
}

/** Screen on or screen off: how long, how much. */
internal class Part(var ms: Long = 0, var used: Double = 0.0, var asleep: Long = 0) {
    /** µAh per hour. */
    val rate: Double get() = if (ms <= 0) 0.0 else used / (ms / 3_600_000.0)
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

    /**
     * Phones don't agree on units: µAh and µA are what Android asks for, some report mAh or mA. Phones that
     * don't tell at all get by on the level in %, which is coarser but works. [design]: µAh when new.
     */
    fun normalize(samples: List<Sample>, design: Int): List<Sample> {
        val top = samples.maxOfOrNull { it.charge } ?: return samples
        val factor = if (top in 1..99_999) 1000 else 1
        val tells = samples.mapTo(HashSet()) { it.charge }.size > 1 && top > 0
        val currentFactor = if (HeatLog.inMilliamps(samples.maxOf { abs(it.microamps) })) 1000 else 1
        if (tells && factor == 1 && currentFactor == 1) return samples
        return samples.map {
            Sample(
                it.time, it.elapsed, it.awake, it.boot, if (tells) it.charge * factor else (design / 100.0 * it.level).toInt(),
                it.level, it.tenths, it.millivolts, it.microamps * currentFactor, it.plugged, it.screenOn,
            )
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
    fun charges(samples: List<Sample>): List<Charge> = plugged(samples).mapNotNull { r ->
        val run = samples.subList(r.first, r.last + 1)
        val first = run.first()
        val fullest = run.maxBy { it.charge }
        val gained = fullest.charge - first.charge
        val top = run.maxOf { it.level }
        if (top - first.level < 2 && gained <= 0 || run.size < 2) return@mapNotNull null
        // Many a phone stays on the cable for hours after it's full: that's not charging any more.
        val done = run.indexOfFirst { it.charge >= fullest.charge - fullest.charge / 500 }
        val on = run.subList(0, done + 1).filter { it.plugged }
        Charge(
            from = first.time,
            to = run[done].time,
            ms = first.until(run[done]),
            fromLevel = first.level,
            toLevel = top,
            gained = max(0, gained),
            capacity = capacity(run),
            maxTenths = run.maxOf { it.tenths },
            peakWatts = on.maxOfOrNull { it.watts } ?: 0.0,
            power = on.map { first.until(it) to it.watts },
        )
    }.filter { it.points >= 2 }

    /**
     * The [fresh] charges that are news. Samples are only looked at from some day on, and if that falls into
     * the middle of a charge, the rest of it looks like another one.
     */
    fun news(kept: List<Charge>, fresh: List<Charge>): List<Charge> = fresh.filter { f -> kept.none { it.from < f.from && f.from < it.to } }

    /**
     * How much a full battery holds, judging by one charge. The level only comes in whole percent, but
     * the moments when it goes up are exact: so it's measured from one such moment to another.
     */
    internal fun capacity(run: List<Sample>): Int {
        var from: Sample? = null
        var to: Sample? = null
        for (i in 1 until run.size) {
            // Exactly one step up, or it's not clear when it happened.
            if (run[i].level != run[i - 1].level + 1) continue
            if (from == null) from = run[i]
            to = run[i]
        }
        if (from == null || to == null) return 0
        val points = to.level - from.level
        if (points < MEASURE_POINTS || to.charge <= from.charge) return 0
        return ((to.charge - from.charge) * 100.0 / points).toInt()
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

    /**
     * Where the battery went. Between two samples it's shared out by time: over the apps that were on
     * the screen meanwhile ([marks], oldest first), and if the launcher wasn't there to see the screen
     * go off, over screen on and off too, with a lit screen counting much more.
     */
    fun drain(samples: List<Sample>, marks: List<UsageMark>): Drain {
        val on = Part()
        val off = Part()
        val appMs = HashMap<String, Long>()
        val appUsed = HashMap<String, Double>()
        var m = 0
        for (i in 1 until samples.size) {
            val a = samples[i - 1]
            val b = samples[i]
            if (a.plugged) continue
            val ms = a.until(b)
            if (ms <= 0) continue
            val used = max(0, a.charge - b.charge).toDouble()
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
        val apps = appUsed.map { (app, used) -> AppPart(app, appMs[app] ?: 0, used) }.sortedByDescending { it.used }
        return Drain(samples.firstOrNull()?.time ?: 0, samples.lastOrNull()?.time ?: 0, on, off, apps)
    }

    /** What went out with the screen on and with it off; less than nothing if it came in. */
    fun flow(samples: List<Sample>): Pair<Part, Part> {
        val on = Part()
        val off = Part()
        for (i in 1 until samples.size) {
            val a = samples[i - 1]
            val b = samples[i]
            val part = if (a.screenOn) on else off
            val ms = a.until(b)
            part.ms += ms
            part.used += a.charge - b.charge
            if (!a.screenOn && a.boot == b.boot) part.asleep += (ms - (b.awake - a.awake)).coerceIn(0, ms)
        }
        return on to off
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
