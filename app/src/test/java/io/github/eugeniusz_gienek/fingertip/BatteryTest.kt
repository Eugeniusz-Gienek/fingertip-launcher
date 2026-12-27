package io.github.eugeniusz_gienek.fingertip

import android.app.AlertDialog
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import android.database.sqlite.SQLiteDatabase
import android.graphics.Typeface
import android.net.Uri
import android.os.BatteryManager
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import io.github.eugeniusz_gienek.fingertip.battery.Battery
import io.github.eugeniusz_gienek.fingertip.battery.BatteryLog
import io.github.eugeniusz_gienek.fingertip.battery.BatteryMath
import io.github.eugeniusz_gienek.fingertip.battery.BatteryReport
import io.github.eugeniusz_gienek.fingertip.battery.BatterySettings
import io.github.eugeniusz_gienek.fingertip.battery.Charge
import io.github.eugeniusz_gienek.fingertip.battery.AtFull
import io.github.eugeniusz_gienek.fingertip.battery.Clear
import io.github.eugeniusz_gienek.fingertip.battery.ColumnsView
import io.github.eugeniusz_gienek.fingertip.battery.HealthView
import io.github.eugeniusz_gienek.fingertip.battery.Part
import io.github.eugeniusz_gienek.fingertip.battery.Sample
import io.github.eugeniusz_gienek.fingertip.battery.Session
import io.github.eugeniusz_gienek.fingertip.battery.Source
import io.github.eugeniusz_gienek.fingertip.battery.UsageMark
import io.github.eugeniusz_gienek.fingertip.monitor.ChipsView
import io.github.eugeniusz_gienek.fingertip.monitor.HelperClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowAlertDialog
import org.robolectric.shadows.ShadowDialog
import java.io.ByteArrayOutputStream
import java.time.Duration
import java.time.ZoneId
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

private const val MIN = 60_000L
private const val HOUR = 60 * MIN
private const val DAY = 24 * HOUR

/** A made-up battery: use it, charge it, let time pass, and get the samples the launcher would have written. */
private class Pretend(var time: Long, val capacity: Int, var charge: Double, val boot: Int = 1) {
    val samples = mutableListOf<Sample>()
    private var elapsed = 1_000_000L
    private var awake = 500_000L
    private var mean = 0

    /** [rate]: µAh per hour, going out if negative. Asleep for [asleep] of the time. */
    fun go(ms: Long, rate: Double, screen: Boolean, plugged: Boolean = false, asleep: Double = 0.0, watts: Double = 10.0, tenths: Int = 300, source: Int = 0) {
        var left = ms
        while (left > 0) {
            sample(screen, plugged, if (plugged) watts else abs(rate) / 1_000_000 * 4, tenths, source)
            mean = if (screen || plugged) abs(rate).toInt() else 0
            val step = minOf(MIN, left)
            time += step
            elapsed += step
            awake += (step * (1 - asleep)).toLong()
            charge = (charge + rate * step / HOUR).coerceIn(0.0, capacity.toDouble())
            left -= step
        }
    }

    fun sample(screen: Boolean, plugged: Boolean, watts: Double = 1.0, tenths: Int = 300, source: Int = 0) {
        samples += Sample(
            time, elapsed, awake, boot, charge.toInt(), (charge * 100 / capacity + 1e-9).toInt(), tenths, 4000, (watts / 4 * 1_000_000).toInt(), plugged, screen, mean, source,
        )
    }
}

class BatteryMathTest {
    private val start = 1_700_000_000_000L

    private fun near(expected: Double, actual: Double, off: Double) = assertTrue("$actual, expected $expected", abs(actual - expected) <= off)

    @Test
    fun measuresTheCapacityFromOneCharge() {
        // Worn: holds 4500 of its 5000 mAh.
        val b = Pretend(start, 4_500_000, 1_350_000.0)
        b.go(20 * MIN, -300_000.0, screen = true)
        b.go(2 * HOUR, 1_500_000.0, screen = false, plugged = true)
        b.sample(screen = true, plugged = false)
        val c = BatteryMath.charges(b.samples).single()
        near(4_500_000.0, c.capacity.toDouble(), 45_000.0)
        assertEquals(27, c.fromLevel)
        assertEquals(94, c.toLevel)
        near(3_000_000.0, c.gained.toDouble(), 30_000.0)
        near(10.0, c.peakWatts, 0.01)
        assertEquals(2 * HOUR, c.ms)
        assertTrue(c.power.size > 100)
    }

    @Test
    fun stayingOnTheCableAfterwardsIsNotCharging() {
        val b = Pretend(start, 5_000_000, 1_000_000.0)
        b.go(1 * HOUR, 3_000_000.0, screen = false, plugged = true)
        b.go(7 * HOUR, 0.0, screen = false, plugged = true, watts = 0.0)
        b.sample(screen = true, plugged = false)
        val c = BatteryMath.charges(b.samples).single()
        assertEquals(20 to 80, c.fromLevel to c.toLevel)
        near(1.0 * HOUR, c.ms.toDouble(), 1.0 * MIN)
        assertTrue(c.power.last().first <= HOUR)
    }

    @Test
    fun halfOfAKnownChargeIsNotAnotherOne() {
        val b = weeks()
        val all = BatteryMath.charges(b.samples)
        val middle = b.samples.indexOfFirst { it.time > (all[5].from + all[5].to) / 2 }
        val part = BatteryMath.charges(b.samples.drop(middle))
        assertEquals(16, part.size)
        assertEquals(all.drop(6).map { it.from }, BatteryMath.news(all.take(6), part).map { it.from })
    }

    @Test
    fun aCapacityThatCannotBeTrueIsNotBelieved() {
        fun design(mah: Int) = BatteryReport.make(weeks().samples, emptyList(), mah, ZoneId.of("UTC")) { _, _ -> emptyList() }.design
        assertEquals(0, design(1000))
        assertEquals(4_500_000, design(4500)) // a new battery may well hold a bit more than it says
    }

    @Test
    fun aShortChargeTellsNothingAboutHealth() {
        val b = Pretend(start, 5_000_000, 2_500_000.0)
        b.go(30 * MIN, 1_500_000.0, screen = false, plugged = true)
        b.sample(screen = true, plugged = false)
        val c = BatteryMath.charges(b.samples).single()
        assertEquals(0, c.capacity)
        assertEquals(15, c.points)
    }

    @Test
    fun longChargesCountMore() {
        fun charge(points: Int, capacity: Int) = Charge(0, 1, 1, 0, points, 0, capacity, 0, 0.0)
        assertEquals(0, BatteryMath.capacityNow(emptyList()))
        assertEquals(4_200_000, BatteryMath.capacityNow(listOf(charge(30, 4_800_000), charge(90, 4_000_000), charge(10, 0))))
    }

    @Test
    fun aWobblingCableIsOneCharge() {
        val b = Pretend(start, 5_000_000, 1_000_000.0)
        b.go(20 * MIN, 1_500_000.0, screen = false, plugged = true)
        b.go(1 * MIN, -100_000.0, screen = false)
        b.go(40 * MIN, 1_500_000.0, screen = false, plugged = true)
        b.go(5 * HOUR, -100_000.0, screen = false)
        b.go(30 * MIN, 1_500_000.0, screen = false, plugged = true)
        assertEquals(listOf(20 to 49, 39 to 54), BatteryMath.charges(b.samples).map { it.fromLevel to it.toLevel })
    }

    @Test
    fun wearIsMostlyTheLastPercents() {
        near(1.0, BatteryMath.wear(0, 100), 0.0001)
        near(0.5, BatteryMath.wear(0, 90), 0.05) // 0.1 V less: half
        assertTrue(BatteryMath.wear(20, 80) < 0.3)
        assertTrue(BatteryMath.wear(80, 100) > BatteryMath.wear(20, 80))
        assertEquals(0.0, BatteryMath.wear(80, 80), 0.0)
        assertEquals(0.0, BatteryMath.wear(90, 80), 0.0)
        var last = -1.0
        for (l in 0..100) BatteryMath.wear(0, l).let { assertTrue("at $l", it > last || l == 0); last = it }
    }

    @Test
    fun screenOnAndOffAreToldApart() {
        val b = Pretend(start, 5_000_000, 5_000_000.0)
        b.go(1 * HOUR, 1_000_000.0, screen = false, plugged = true)
        b.go(2 * HOUR, -500_000.0, screen = true)
        b.go(6 * HOUR, -25_000.0, screen = false, asleep = 0.9)
        b.sample(screen = true, plugged = false)
        val r = BatteryMath.sinceCharge(b.samples)!!
        val d = BatteryMath.drain(b.samples.subList(r.first, r.last + 1), emptyList())
        assertEquals(2 * HOUR, d.on.ms)
        assertEquals(6 * HOUR, d.off.ms)
        near(500_000.0, d.on.rate, 1_000.0)
        near(25_000.0, d.off.rate, 200.0)
        near(0.9, d.off.asleep.toDouble() / d.off.ms, 0.01)
        assertTrue(d.apps.isEmpty())
    }

    @Test
    fun whatAnAppUsedIsWhatWasLostWhileItWasOnTheScreen() {
        val b = Pretend(start, 5_000_000, 5_000_000.0)
        b.go(30 * MIN, -300_000.0, screen = true)
        b.go(30 * MIN, -1_200_000.0, screen = true)
        b.go(30 * MIN, -20_000.0, screen = false)
        b.sample(screen = true, plugged = false)
        val marks = listOf(
            UsageMark(start - HOUR, true, "reader"),
            UsageMark(start + 30 * MIN, true, "game"),
            UsageMark(start + 60 * MIN, false, "game"),
        )
        val d = BatteryMath.drain(b.samples, marks)
        assertEquals(listOf("game", "reader"), d.apps.map { it.app })
        near(600_000.0, d.apps[0].used, 2_000.0)
        near(150_000.0, d.apps[1].used, 2_000.0)
        assertEquals(30 * MIN, d.apps[0].ms)
    }

    @Test
    fun aGapInTheRecordIsFilledFromAndroidsMemory() {
        // The launcher wasn't around for two hours: one with the screen on, one with it off.
        val b = Pretend(start, 5_000_000, 5_000_000.0)
        b.sample(screen = true, plugged = false)
        b.time += 2 * HOUR
        b.charge -= 640_000
        val samples = b.samples + Sample(b.time, 1_000_000 + 2 * HOUR, 500_000 + HOUR, 1, b.charge.toInt(), 87, 300, 4000, 1, false, true)
        val d = BatteryMath.drain(samples, listOf(UsageMark(start, true, "video"), UsageMark(start + HOUR, false, null)))
        assertEquals(HOUR, d.on.ms)
        assertEquals(HOUR, d.off.ms)
        near(600_000.0, d.on.used, 1.0)
        near(40_000.0, d.off.used, 1.0)
        assertEquals(HOUR, d.off.asleep)
        assertEquals("video", d.apps.single().app)
    }

    @Test
    fun aClockThatWasSetDoesNotConfuseIt() {
        val b = Pretend(start, 5_000_000, 5_000_000.0)
        b.go(HOUR, -500_000.0, screen = true)
        b.time -= 3 * DAY
        b.go(HOUR, -500_000.0, screen = true)
        b.sample(screen = true, plugged = false)
        val d = BatteryMath.drain(b.samples, emptyList())
        near(2.0 * HOUR, d.on.ms.toDouble(), 2.0 * MIN)
    }

    @Test
    fun unitsAreSortedOut() {
        val milli = listOf(3000, 3100).map { Sample(it.toLong(), 0, 0, 1, it, 60, 0, 0, 0, false, true) }
        assertEquals(listOf(3_000_000, 3_100_000), BatteryMath.normalize(milli, 5_000_000).map { it.charge })
        // A phone that always says the same doesn't know: the level has to do.
        val stuck = listOf(60, 62).map { Sample(it.toLong(), 0, 0, 1, 1234, it, 0, 0, 0, false, true) }
        assertEquals(listOf(3_000_000, 3_100_000), BatteryMath.normalize(stuck, 5_000_000).map { it.charge })
        fun power(vararg currents: Int) = BatteryMath.normalize(currents.map { Sample(0, 0, 0, 1, 0, 0, 0, 4000, it, false, true) }, 5_000_000).map { it.watts }
        assertEquals(listOf(4.0, 0.02), power(-1_000_000, 5_000)) // microamperes: 5 mA is next to nothing
        assertEquals(listOf(4.0, 20.0), power(-1_000, 5_000)) // milliamperes: 5 A is a fast charge
    }

    /** Three weeks: every day down from 90 to about 30 and back up. */
    private fun weeks(capacity: Int = 4_600_000) = Pretend(start, capacity, capacity * 0.9).apply {
        repeat(21) {
            go(4 * HOUR, -capacity * 0.13, screen = true, watts = 2.5)
            go(12 * HOUR, -capacity * 0.007, screen = false, asleep = 0.85, watts = 0.1)
            val missing = capacity * 0.9 - charge
            go(2 * HOUR, missing / 2, screen = false, plugged = true, watts = 18.0, tenths = 370)
            go(6 * HOUR, 0.0, screen = false, plugged = true, watts = 0.0)
        }
        go(3 * HOUR, -capacity * 0.13, screen = true)
        sample(screen = true, plugged = false)
    }

    @Test
    fun theReportAddsUp() {
        val r = BatteryReport.make(weeks().samples, emptyList(), 5000, ZoneId.of("Europe/Warsaw")) { _, _ -> emptyList() }
        assertTrue(r.tells)
        near(4_600_000.0, r.capacity.toDouble(), 46_000.0)
        assertEquals(r.capacity, r.full)
        assertEquals(21, r.charges.size)
        assertEquals(21, r.measured.size)
        assertFalse(r.charging)
        near(13.0, r.onRate, 0.3)
        near(0.7, r.offRate, 0.1)
        assertEquals(BatteryReport.DAYS, r.days.size)
        assertTrue(r.days.first().used == 0.0)
        near(60.0, r.percent(r.days[r.days.size - 5].used), 3.0)
        near(3.0 * HOUR, r.drain!!.on.ms.toDouble(), 1.0 * MIN)
        assertEquals(start, r.since)
        // The same charges kept from earlier don't count twice.
        val again = BatteryReport.make(weeks().samples, r.charges, 5000, ZoneId.of("Europe/Warsaw")) { _, _ -> emptyList() }
        assertEquals(21, again.charges.size)
    }

    @Test
    fun withoutACounterThereIsNoHealth() {
        val samples = weeks().samples.map { Sample(it.time, it.elapsed, it.awake, it.boot, 0, it.level, it.tenths, it.millivolts, 0, it.plugged, it.screenOn) }
        val r = BatteryReport.make(samples, emptyList(), 0, ZoneId.of("UTC")) { _, _ -> emptyList() }
        assertFalse(r.tells)
        assertEquals(0, r.capacity)
        assertEquals(0, r.design)
        assertEquals(21, r.charges.size)
        assertTrue(r.measured.isEmpty())
        near(13.0, r.onRate, 0.5)
    }

    @Test
    fun untilItIsMeasuredThePhonesOwnCounterDecides() {
        // Holds 4200 of 5000 mAh, and 12 minutes in it went from 96% to 94%. That's 10% an hour, not 8.4.
        val b = Pretend(start, 4_200_000, 4_032_000.0)
        b.go(12 * MIN, -420_000.0, screen = true)
        b.sample(screen = true, plugged = false)
        val r = BatteryReport.make(b.samples, emptyList(), 5000, ZoneId.of("UTC")) { _, _ -> emptyList() }
        assertEquals(0, r.capacity)
        assertEquals(5_000_000, r.design)
        near(4_200_000.0, r.full.toDouble(), 45_000.0)
        near(10.0, r.percent(r.drain!!.on.rate), 0.15)
        assertFalse(r.wholeDrain) // the record began on the way
        // A counter that says something else entirely isn't believed.
        assertEquals(5_000_000, BatteryMath.full(b.samples.map { Sample(it.time, 0, 0, 1, it.charge / 5, it.level, 0, 0, 0, false, true) }, 0, 5_000_000))
        assertEquals(4_300_000, BatteryMath.full(b.samples, 4_300_000, 5_000_000))
    }

    @Test
    fun theSessionCountsFromTheLastTimeTheCableMoved() {
        val b = Pretend(start, 4_000_000, 2_000_000.0)
        b.go(1 * HOUR, 1_000_000.0, screen = false, plugged = true)
        val charging = Session.of(b.samples, 0, 4000)!!
        assertTrue(charging.plugged)
        near(-25.0, charging.percent(charging.all.rate), 0.6)
        assertEquals(0L, charging.lasts(75))

        val out = b.time
        b.go(1 * HOUR, -400_000.0, screen = true)
        b.go(3 * HOUR, -40_000.0, screen = false, asleep = 0.5)
        b.sample(screen = true, plugged = false)
        val s = Session.of(b.samples, 0, 4000)!!
        assertEquals(out, s.since)
        assertFalse(s.plugged)
        assertTrue(s.tells)
        assertEquals(1 * HOUR to 3 * HOUR, s.on.ms to s.off.ms)
        near(400_000.0, s.on.rate, 4_000.0)
        near(1.0, s.percent(s.off.rate), 0.05)
        near(0.5, s.off.asleep.toDouble() / s.off.ms, 0.01)
        near(130_000.0, s.all.rate, 1_000.0)
        // The week is the same four hours, so it's simply what's left at this rate.
        near(2_480_000 / 130_000.0 * HOUR, s.lasts(62).toDouble(), 12.0 * MIN)
        assertEquals(0L, s.lasts(62) % (10 * MIN))
    }

    @Test
    fun theFirstMinutesDoNotDecideHowLongItLasts() {
        // A week at 2% an hour, then five minutes of a game at 40%.
        val b = Pretend(start, 5_000_000, 5_000_000.0)
        b.go(20 * HOUR, -100_000.0, screen = false)
        b.go(2 * HOUR, 1_000_000.0, screen = false, plugged = true)
        b.go(5 * MIN, -2_000_000.0, screen = true)
        b.sample(screen = true, plugged = false)
        val s = Session.of(b.samples, 5_000_000, 5000)!!
        assertTrue("${s.lasts(90) / HOUR}", s.lasts(90) / HOUR in 14..30)
        // Nothing to go by at all: no promise.
        val fresh = Pretend(start, 5_000_000, 4_000_000.0).apply { go(5 * MIN, -500_000.0, screen = true) }
        assertEquals(0L, Session.of(fresh.samples, 0, 5000)!!.lasts(80))
    }

    @Test
    fun aRateNeedsEnoughToGoBy() {
        fun clear(ms: Long, used: Double, step: Int = 1_000, plugged: Boolean = false) = Clear(Part(), Part(ms, used), step, 4_500_000, plugged).off
        assertFalse("too short", clear(30_000, 9_000.0))
        assertTrue(clear(2 * MIN, 8_000.0))
        assertFalse("one step more or less would change everything", clear(2 * MIN, 2_000.0))
        assertTrue("half an hour of deep sleep", clear(30 * MIN, 2_000.0))
        assertFalse("off the cable something is always used", clear(3 * HOUR, 0.0))
        assertFalse(clear(3 * HOUR, -1_000.0))
        assertTrue("full and on the cable, it's really nothing", clear(10 * MIN, 0.0, plugged = true))
        // A phone that only knows percents.
        assertFalse(clear(20 * MIN, 45_000.0, step = 45_000))
        assertTrue(clear(20 * MIN, 180_000.0, step = 45_000))
        assertTrue(clear(4 * HOUR, 45_000.0, step = 45_000))

        // The current is known right away; what's left for the rest only when a late counter doesn't matter any more.
        fun after(on: Long, off: Long) = Clear(Part(on, 300_000.0 * on / HOUR, measured = true), Part(off, 40_000.0 * off / HOUR), 1_000, 4_500_000, false)
            .let { listOf(it.on, it.off, it.all) }
        assertEquals(listOf(true, false, true), after(on = 2 * MIN, off = 0))
        assertEquals(listOf(true, false, false), after(on = 100_000, off = 70_000))
        assertEquals(listOf(true, true, true), after(on = 5 * MIN, off = 40 * MIN))
        // Hours of screen: a few percent of that are more than the rest of the day.
        assertEquals(listOf(true, false, true), after(on = 5 * HOUR, off = 40 * MIN))

        fun samples(vararg charge: Int) = charge.mapIndexed { i, c -> Sample(start + i * MIN, i * MIN, i * MIN, 1, c, 90, 0, 0, 0, false, true) }
        assertEquals(1_000, BatteryMath.step(samples(4_000_000, 3_996_000, 3_996_000, 3_995_000, 3_990_000), 4_500_000))
        assertEquals("never moved", 45_000, BatteryMath.step(samples(4_000_000, 4_000_000), 4_500_000))
    }

    /**
     * A day of short looks at the phone: half a minute at 300 mA, then four minutes at 40 mA with the screen off. The
     * counter only knows whole mAh and tells what was a minute ago. [current]: does the phone say how much flows?
     */
    private fun shortLooks(current: Boolean, looks: Int = 60, wrong: Double = 1.0): List<Sample> {
        val out = mutableListOf<Sample>()
        val really = ArrayDeque<Double>() // the last minute, second by second
        var charge = 4_400_000.0
        var second = 0L
        fun sample(screen: Boolean, mean: Double, now: Double) {
            val known = (really.firstOrNull() ?: charge).toInt() / 1_000 * 1_000
            out += Sample(
                start + second * 1000, second * 1000, second * 1000, 1, known, known / 45_000, 300, 4300,
                if (current) (now * wrong).toInt() else 0, false, screen, if (current) (mean * wrong).toInt() else 0,
            )
        }
        fun pass(seconds: Int, microamps: Double) = repeat(seconds) {
            really += charge
            if (really.size > 60) really.removeFirst()
            charge -= microamps / 3600
            second++
        }
        repeat(looks) { n ->
            val lit = 300_000.0 + if (n % 2 == 0) 40_000 else -40_000
            sample(true, 0.0, 1_400_000.0) // waking up takes a lot for a moment
            pass(30, lit)
            sample(false, lit, 90_000.0)
            pass(240, 40_000.0)
        }
        sample(true, 0.0, 1_400_000.0)
        return out
    }

    @Test
    fun shortLooksAreNotBookedAsScreenOff() {
        // What a late counter alone makes of it: next to nothing with the screen on.
        val (wrongOn, wrongOff) = BatteryMath.flow(shortLooks(current = false))
        assertFalse(wrongOn.measured)
        assertTrue("${wrongOn.rate}", wrongOn.rate < 100_000)
        assertTrue("${wrongOff.rate}", wrongOff.rate > 60_000)

        val samples = shortLooks(current = true)
        val (on, off) = BatteryMath.flow(samples)
        assertTrue(on.measured)
        near(300_000.0, on.rate, 3_000.0)
        near(40_000.0, off.rate, 2_000.0)
        // Together it's still what the counter says.
        near((samples.first().charge - samples.last().charge).toDouble(), on.used + off.used, 1.0)
        // The battery screen goes by the same.
        val drain = BatteryMath.drain(samples, emptyList())
        near(on.rate, drain.on.rate, 1.0)
        near(off.rate, drain.off.rate, 1.0)
        // And so does the notification.
        val s = Session.of(samples, 0, 4500)!!
        assertTrue(s.clear.on && s.clear.off && s.clear.all)

        // Three minutes in: the current is known, the rest isn't yet.
        val early = Session.of(shortLooks(current = true, looks = 1).let { it.dropLast(1) + Sample(start + 130_000, 130_000, 130_000, 1, 4_399_000, 97, 300, 4300, 9, false, true) }, 0, 4500)!!
        assertEquals(listOf(false, false, false), listOf(early.clear.on, early.clear.off, early.clear.all))
    }

    @Test
    fun aCurrentThatCannotBeTrueIsNotBelieved() {
        val (on, _) = BatteryMath.flow(shortLooks(current = true, looks = 200, wrong = 10.0))
        assertFalse(on.measured)
        // Older records don't have the average: then the once-a-minute reading does.
        val old = (0..60).map { Sample(start + it * MIN, it * MIN, it * MIN, 1, 4_400_000 - it * 5_000, 97, 300, 4300, -310_000, false, it < 60) }
        val (then, _) = BatteryMath.flow(old)
        assertTrue(then.measured)
        near(310_000.0, then.rate, 1_000.0)
    }

    /**
     * What a phone writes down that doesn't count: the level in steps of 0.01%, times what it [believes] a full
     * battery is. And only every third minute.
     */
    private fun List<Sample>.believing(believes: Int, capacity: Int): List<Sample> {
        var said = 0
        return mapIndexed { i, s ->
            if (i % 3 == 0 || s.plugged) said = (s.charge * 10_000L / capacity * believes / 10_000).toInt()
            Sample(s.time, s.elapsed, s.awake, s.boot, said, s.level, s.tenths, s.millivolts, s.microamps, s.plugged, s.screenOn, s.mean, s.source)
        }
    }

    @Test
    fun aCounterThatOnlyBelievesIsHeldAgainstTheCurrent() {
        // Worn down to 4000 mAh, but it still counts with 4800.
        val b = Pretend(start, 4_000_000, 3_680_000.0)
        repeat(6) {
            b.go(10 * MIN, -350_000.0, screen = true)
            b.go(HOUR, -60_000.0, screen = false, asleep = 0.6)
        }
        b.sample(screen = true, plugged = false)
        val s = Session.of(b.samples.believing(4_800_000, 4_000_000), 0, 5000)!!
        near(4_000_000.0, s.full.toDouble(), 120_000.0)
        near(350_000.0, s.on.rate, 1_000.0)
        near(60_000.0, s.off.rate, 4_000.0)
        near(710_000.0, s.all.used, 25_000.0)
        assertTrue(s.clear.on && s.clear.off && s.clear.all)
        // Too few looks to compare: then the phone is all there is to go by.
        val short = Pretend(start, 4_000_000, 3_780_000.0)
        short.go(10 * MIN, -350_000.0, screen = true)
        short.sample(screen = true, plugged = false)
        assertFalse(BatteryMath.real(short.samples.believing(4_800_000, 4_000_000)).byCurrent)
    }

    @Test
    fun healthIsMeasuredNotBelieved() {
        val b = Pretend(start, 4_000_000, 1_200_000.0) // 30%
        b.go(20 * MIN, -300_000.0, screen = true)
        b.go(2 * HOUR, 1_100_000.0, screen = false, plugged = true)
        b.go(20 * MIN, 300_000.0, screen = true, plugged = true)
        b.go(HOUR, -300_000.0, screen = true)
        val raw = b.samples.believing(4_800_000, 4_000_000)
        val r = BatteryReport.make(raw, emptyList(), 5000, ZoneId.of("UTC")) { _, _ -> emptyList() }
        near(4_000_000.0, r.capacity.toDouble(), 50_000.0)
        assertEquals(r.capacity, r.full)
        near(2_300_000.0, r.charges.single().gained.toDouble(), 30_000.0)
        near(300_000.0, r.drain!!.on.rate, 1_000.0)
        assertEquals("never at 100%, so nobody knows what the phone thinks", 0, r.believed)
        // Some phones give the current without a sign. Then it's no help to tell in from out, but it still counts.
        val signed = raw.map { Sample(it.time, it.elapsed, it.awake, it.boot, it.charge, it.level, 300, 4000, if (it.plugged) it.mean else -it.mean, it.plugged, it.screenOn, it.mean) }
        near(r.capacity.toDouble(), BatteryReport.make(signed, emptyList(), 5000, ZoneId.of("UTC")) { _, _ -> emptyList() }.capacity.toDouble(), 1.0)
        // Without the current the phone's word has to do.
        val blind = raw.map { Sample(it.time, it.elapsed, it.awake, it.boot, it.charge, it.level, 300, 4000, 0, it.plugged, it.screenOn) }
        near(4_800_000.0, BatteryReport.make(blind, emptyList(), 5000, ZoneId.of("UTC")) { _, _ -> emptyList() }.capacity.toDouble(), 50_000.0)
    }

    @Test
    fun aCounterThatStartsAnewIsNotADrain() {
        val b = Pretend(start, 4_500_000, 4_050_000.0)
        b.go(HOUR, -400_000.0, screen = true)
        b.go(5 * HOUR, -50_000.0, screen = false)
        b.go(HOUR, -400_000.0, screen = true)
        b.go(5 * HOUR, -50_000.0, screen = false)
        b.sample(screen = true, plugged = false)
        // The phone was restarted after four hours, and its counter begins somewhere else.
        val raw = b.samples.map { if (it.time < start + 4 * HOUR) it else it.copy(charge = it.charge - 2_600_000) }
        val s = Session.of(raw, 4_500_000, 5000)!!
        near(400_000.0, s.on.rate, 1_000.0)
        near(50_000.0, s.off.rate, 2_000.0)
        assertEquals(1_300_000.0, s.all.used, 10_000.0)
        // A phone that was off for the night has really lost some.
        val gap = b.samples.filter { it.time < start + 2 * HOUR || it.time > start + 6 * HOUR + 30 * MIN }
        assertEquals(1_300_000.0, Session.of(gap, 4_500_000, 5000)!!.all.used, 10_000.0)
    }

    @Test
    fun halfACurrentIsNoReasonToHalveTheBattery() {
        // Two cells, and the phone tells the current of one.
        val b = Pretend(start, 4_500_000, 1_350_000.0)
        b.go(20 * MIN, -300_000.0, screen = true)
        b.go(2 * HOUR, 1_300_000.0, screen = false, plugged = true)
        repeat(4) {
            b.go(10 * MIN, -400_000.0, screen = true)
            b.go(HOUR, -40_000.0, screen = false)
        }
        b.sample(screen = true, plugged = false)
        val half = b.samples.map { Sample(it.time, it.elapsed, it.awake, it.boot, it.charge, it.level, 300, 4000, it.microamps / 2, it.plugged, it.screenOn, it.mean / 2) }
        val r = BatteryReport.make(half, emptyList(), 5000, ZoneId.of("UTC")) { _, _ -> emptyList() }
        near(4_500_000.0, r.capacity.toDouble(), 50_000.0)
        near(400_000.0, r.drain!!.on.rate, 10_000.0)
        near(40_000.0, r.drain!!.off.rate, 4_000.0)
    }

    @Test
    fun knowsWhetherAFullBatteryRests() {
        fun night(tail: Long, then: Double, ms: Long): AtFull {
            val b = Pretend(start, 4_500_000, 4_050_000.0)
            b.go(30 * MIN, 900_000.0, screen = false, plugged = true)
            // 100% is shown, and it's still being topped up.
            b.go(tail, 200_000.0, screen = false, plugged = true)
            b.go(ms, then, screen = false, plugged = true, watts = abs(then) / 250_000)
            b.go(10 * MIN, -300_000.0, screen = true)
            return BatteryMath.atFull(b.samples, 4_500_000)
        }
        val good = night(tail = 20 * MIN, then = 0.0, ms = 2 * HOUR)
        assertEquals(true, good.rests)
        near(120.0 * MIN, good.rest.toDouble(), 2.0 * MIN)
        near(140.0 * MIN, good.ms.toDouble(), 3.0 * MIN)
        assertEquals(false, night(tail = 20 * MIN, then = 60_000.0, ms = 2 * HOUR).rests)
        assertEquals("too short to tell", null, night(tail = 10 * MIN, then = 60_000.0, ms = 20 * MIN).rests)
        // Never full on the cable.
        val b = Pretend(start, 4_500_000, 2_250_000.0)
        b.go(HOUR, 900_000.0, screen = false, plugged = true)
        assertEquals(0L, BatteryMath.atFull(b.samples, 4_500_000).ms)
    }

    /** Charges at a steady [rate], warm by [tenths], then the phone is used until it's down to [then] µAh. */
    private fun Pretend.charge(to: Double, rate: Double, tenths: Int, source: Int, then: Double) {
        go(((to - charge) / rate * HOUR).toLong(), rate, screen = false, plugged = true, tenths = tenths, source = source)
        go(((charge - then) / 500_000 * HOUR).toLong(), -500_000.0, screen = true)
    }

    @Test
    fun cableAndWirelessAreComparedWhereBothWereUsed() {
        val b = Pretend(start, 4_500_000, 900_000.0) // 20%
        // By cable: 50% an hour up to 60%, and above that half of it, as phones do.
        repeat(2) {
            b.go(48 * MIN, 2_250_000.0, screen = false, plugged = true, tenths = 330, source = Source.CHARGER)
            b.charge(4_050_000.0, 1_125_000.0, 340, Source.CHARGER, then = if (it == 0) 900_000.0 else 2_250_000.0)
        }
        // Wirelessly only from 50% to 80%: 30% an hour, and warmer.
        b.charge(3_600_000.0, 1_350_000.0, 370, Source.WIRELESS, then = 3_000_000.0)
        val charges = BatteryMath.charges(b.samples)
        assertEquals(listOf(Source.CHARGER, Source.CHARGER, Source.WIRELESS), charges.map { it.source })
        val w = BatteryMath.ways(b.samples, charges)!!
        assertTrue(w.comparable)
        assertEquals(2 to 1, w.cable.charges to w.wireless.charges)
        assertTrue("${w.from}..${w.to}", w.from in 50..52 && w.to in 78..80)
        near(30.0, w.wireless.perHour, 1.0)
        near(370.0, w.wireless.tenths, 1.0)
        // Ten of those percents at 50, twenty at 25: 30 of them in an hour. All of its charging was faster.
        near(30.0, w.cable.perHour, 1.5)
        near(337.0, w.cable.tenths, 2.0)
    }

    @Test
    fun nothingIsComparedByChance() {
        val b = Pretend(start, 4_500_000, 900_000.0)
        b.charge(2_250_000.0, 2_250_000.0, 330, Source.CHARGER, then = 2_200_000.0)
        assertEquals("never charged wirelessly", null, BatteryMath.ways(b.samples, BatteryMath.charges(b.samples)))
        b.charge(3_600_000.0, 1_350_000.0, 370, Source.WIRELESS, then = 3_500_000.0)
        val w = BatteryMath.ways(b.samples, BatteryMath.charges(b.samples))!!
        assertFalse(w.comparable)
        assertEquals(1 to 1, w.cable.charges to w.wireless.charges)
        // From before the launcher asked where the power comes from.
        val old = Pretend(start, 4_500_000, 900_000.0)
        old.charge(4_050_000.0, 2_250_000.0, 330, 0, then = 900_000.0)
        val charges = BatteryMath.charges(old.samples)
        assertEquals(0, charges.single().source)
        assertEquals(null, BatteryMath.ways(old.samples, charges))
    }

    @Test
    fun aCounterBelowZeroIsFine() {
        // Some phones count from wherever they were when they started.
        val b = weeks()
        val real = BatteryMath.charges(b.samples)
        val low = b.samples.map { Sample(it.time, it.elapsed, it.awake, it.boot, it.charge - 4_400_000, it.level, it.tenths, it.millivolts, it.microamps, it.plugged, it.screenOn) }
        val same = BatteryMath.charges(low)
        assertEquals(real.map { it.from to it.gained }, same.map { it.from to it.gained })
        val r = BatteryReport.make(b.samples.map { Sample(it.time, it.elapsed, it.awake, it.boot, it.charge - 9_000_000, it.level, 300, 4000, 1, it.plugged, it.screenOn) }, emptyList(), 5000, ZoneId.of("UTC")) { _, _ -> emptyList() }
        assertTrue(r.charges.isNotEmpty())
        assertFalse("nothing made up about its health", r.tells)
        assertEquals(0, r.capacity)
    }

    @Test
    fun nothingRecordedNothingClaimed() {
        val r = BatteryReport.make(emptyList(), emptyList(), 5000, ZoneId.of("UTC")) { _, _ -> emptyList() }
        assertEquals(0L, r.since)
        assertNull(r.drain)
        assertTrue(r.charges.isEmpty() && r.days.isEmpty())
        assertEquals(5_000_000, r.full)
    }
}

/** Recording, and the screen itself. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class BatteryScreenTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val settings get() = BatterySettings(app)

    @Before
    fun fresh() {
        HelperClient.onChange = null
        HelperClient.forget()
        app.getSharedPreferences("fingertip", Context.MODE_PRIVATE).edit().clear().commit()
        BatteryLog.reset()
        shadowOf(app.getSystemService(AppOpsManager::class.java))
            .setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.packageName, AppOpsManager.MODE_DEFAULT)
        BatteryLog.watch(false)
        plug(level = 80, plugged = false)
    }

    @After
    fun stop() = BatteryLog.reset()

    private fun plug(level: Int, plugged: Boolean, charge: Int = level * 46_000, source: Int = Source.CHARGER) {
        shadowOf(app.getSystemService(BatteryManager::class.java)).apply {
            setIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER, charge)
            setIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW, -400_000)
        }
        @Suppress("DEPRECATION")
        app.sendStickyBroadcast(
            Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_LEVEL, level).putExtra(BatteryManager.EXTRA_SCALE, 100)
                .putExtra(BatteryManager.EXTRA_TEMPERATURE, 312).putExtra(BatteryManager.EXTRA_VOLTAGE, 4000)
                .putExtra(BatteryManager.EXTRA_PLUGGED, if (plugged) source else 0)
                .putExtra(BatteryManager.EXTRA_CYCLE_COUNT, 412),
        )
        settle()
    }

    /** Lets the recorder's thread and the main thread finish what they have. */
    private fun settle() {
        repeat(3) {
            shadowOf(Looper.getMainLooper()).idle()
            shadowOf(BatteryLog.looper).idle()
        }
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun record(): Pair<List<Sample>, List<Charge>> {
        var out: Pair<List<Sample>, List<Charge>>? = null
        val done = CountDownLatch(1)
        BatteryLog.read(app) { samples, charges ->
            out = samples to charges
            done.countDown()
        }
        settle()
        assertTrue(done.await(5, TimeUnit.SECONDS))
        return out!!
    }

    private fun home(): MainActivity = Robolectric.buildActivity(MainActivity::class.java).setup().get()

    private fun texts(): List<String> {
        val out = mutableListOf<String>()
        fun walk(v: View) {
            if (v.visibility != View.VISIBLE) return
            if (v is TextView) out += v.text.toString()
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(ShadowDialog.getLatestDialog().window!!.decorView)
        return out
    }

    private fun <T : View> views(type: Class<T>): List<T> {
        val out = mutableListOf<T>()
        fun walk(v: View) {
            if (type.isInstance(v)) out += type.cast(v)!!
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(ShadowDialog.getLatestDialog().window!!.decorView)
        return out
    }

    private fun tap(id: Int) {
        views(TextView::class.java).first { it.text.toString() == app.getString(id) }.performClick()
        settle()
    }

    private fun shown(id: Int, vararg args: Any) = assertTrue("${app.getString(id, *args)} in ${texts()}", texts().any { app.getString(id, *args) in it })

    private fun current(microamps: Int) =
        shadowOf(app.getSystemService(BatteryManager::class.java)).setIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW, microamps)

    private fun screen(on: Boolean) {
        shadowOf(app.getSystemService(PowerManager::class.java)).turnScreenOn(on)
        app.sendBroadcast(Intent(if (on) Intent.ACTION_SCREEN_ON else Intent.ACTION_SCREEN_OFF))
        settle()
    }

    @Test
    fun theCurrentIsReadWhileTheScreenIsOn() {
        settings.record = true
        BatteryLog.start(app)
        settle()
        for (now in listOf(-200_000, -400_000, -300_000, -300_000)) {
            current(now)
            shadowOf(BatteryLog.looper).idleFor(Duration.ofSeconds(5))
        }
        current(-30_000)
        screen(on = false)
        val dark = record().first.last { !it.screenOn }
        assertEquals("the average, not the moment", 300_000, dark.mean)
        // Nobody reads anything while the screen is off, and the next look starts afresh.
        shadowOf(BatteryLog.looper).idleFor(Duration.ofSeconds(60))
        screen(on = true)
        assertEquals(0, record().first.last { it.screenOn }.mean)
        BatteryLog.stop()
        settle()
    }

    @Test
    fun aRecordFromBeforeGoesOn() = goesOn(version = 1) // as 1.2.0 wrote it

    @Test
    fun aRecordFromADevelopmentBuildGoesOn() = goesOn(version = 2)

    private fun goesOn(version: Int) {
        app.getDatabasePath("battery.db").apply { parentFile!!.mkdirs() }.let { SQLiteDatabase.openOrCreateDatabase(it, null) }.use { db ->
            db.execSQL(
                "CREATE TABLE samples (time INTEGER NOT NULL, elapsed INTEGER NOT NULL, awake INTEGER NOT NULL, boot INTEGER NOT NULL, " +
                    "charge INTEGER NOT NULL, level INTEGER NOT NULL, tenths INTEGER NOT NULL, millivolts INTEGER NOT NULL, " +
                    "microamps INTEGER NOT NULL, plugged INTEGER NOT NULL, screen INTEGER NOT NULL)",
            )
            db.execSQL(
                "CREATE TABLE charges (start INTEGER PRIMARY KEY, stop INTEGER NOT NULL, ms INTEGER NOT NULL, from_level INTEGER NOT NULL, " +
                    "to_level INTEGER NOT NULL, gained INTEGER NOT NULL, capacity INTEGER NOT NULL, max_tenths INTEGER NOT NULL, peak_watts REAL NOT NULL)",
            )
            db.execSQL("INSERT INTO samples VALUES (${System.currentTimeMillis() - 60_000}, 1, 1, 1, 3700000, 81, 300, 4000, -5, 0, 1)")
            db.execSQL("INSERT INTO charges VALUES (${System.currentTimeMillis() - 3 * DAY}, ${System.currentTimeMillis() - 3 * DAY + HOUR}, $HOUR, 20, 80, 2700000, 4500000, 360, 21.5)")
            if (version == 2) db.execSQL("ALTER TABLE samples ADD COLUMN mean INTEGER NOT NULL DEFAULT 0")
            db.version = version
        }
        settings.record = true
        BatteryLog.start(app)
        settle()
        val levels = record().first.map { it.level }
        assertEquals(listOf(81, 80), levels.distinct())
        assertEquals(0, record().first.first().mean)
        assertEquals(80 to 0, record().second.single().let { it.toLevel to it.source })
    }

    @Test
    fun writesDownWhereThePowerComesFrom() {
        settings.record = true
        plug(50, plugged = false)
        BatteryLog.start(app)
        settle()
        for (level in 50..54) plug(level, plugged = true, source = Source.WIRELESS)
        // From the pad straight onto the cable: that's news, even at the same level.
        plug(54, plugged = true, source = Source.USB)
        plug(54, plugged = false)
        settle()
        val (samples, charges) = record()
        assertEquals(listOf(0, Source.WIRELESS, Source.USB, 0), samples.map { it.source }.fold(emptyList<Int>()) { out, s -> if (out.lastOrNull() == s) out else out + s })
        assertEquals("most of it", Source.WIRELESS, charges.single().source)
        BatteryLog.stop()
        settle()
    }

    @Test
    fun showsWhichIsFasterAndWarmer() {
        val end = System.currentTimeMillis()
        val b = Pretend(end - DAY, 4_600_000, 1_380_000.0) // 30%
        b.go(HOUR, 2_300_000.0, screen = false, plugged = true, tenths = 330, source = Source.CHARGER)
        b.go(5 * HOUR, -460_000.0, screen = true)
        b.go(HOUR, 1_150_000.0, screen = false, plugged = true, tenths = 370, source = Source.WIRELESS)
        b.go(HOUR, -460_000.0, screen = true)
        b.sample(screen = true, plugged = false)
        BatteryLog.write(app, b.samples)
        settings.record = true
        val a = home()
        a.showBattery()
        settle()
        val all = texts()
        shown(R.string.ways_title)
        // Read once a minute, so give or take one.
        assertTrue(all.toString(), all.any { it in listOf("49%/h", "50%/h", "51%/h") } && all.any { it in listOf("24%/h", "25%/h", "26%/h") })
        assertTrue(all.toString(), all.any { it.startsWith("charges: 1 · 33.0") } && all.any { it.startsWith("charges: 1 · 37.0") })
        assertTrue("and the last charge says what it was", all.any { it.endsWith(app.getString(R.string.source_wireless)) })
    }

    @Test
    fun theRecordCanBeSavedAsATable() {
        tenDays()
        settle()
        val uri = Uri.parse("content://somewhere/fingertip-battery.csv")
        val out = ByteArrayOutputStream()
        shadowOf(app.contentResolver).registerOutputStream(uri, out)
        var done: Boolean? = null
        BatteryLog.save(app, uri) { done = it }
        settle()
        assertEquals(true, done)
        val lines = out.toString().trim().lines()
        assertEquals(record().first.size + 1, lines.size)
        assertEquals(14, lines[0].split(",").size)
        val first = lines[1].split(",")
        val s = record().first.first()
        assertEquals(14, first.size)
        assertEquals(s.time.toString() to s.charge.toString(), first[1] to first[5])
    }

    @Test
    fun aChartOnlyKeepsAFingerThatMovesSideways() {
        var kept = false
        val page = object : FrameLayout(app) {
            override fun requestDisallowInterceptTouchEvent(disallow: Boolean) {
                if (disallow) kept = true
            }
        }
        val chart = ColumnsView(app, Typeface.DEFAULT, 0).apply { set(floatArrayOf(1f, 2f, 3f), 4f, "4", "0", "a", "b") }
        page.addView(chart)
        page.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY))
        page.layout(0, 0, 600, 400)
        fun touch(action: Int, x: Float, y: Float) = MotionEvent.obtain(0, 0, action, x, y, 0).let { chart.onTouchEvent(it) }
        touch(MotionEvent.ACTION_DOWN, 300f, 200f)
        touch(MotionEvent.ACTION_MOVE, 310f, 80f)
        assertFalse("up is for the page", kept)
        touch(MotionEvent.ACTION_CANCEL, 310f, 80f)
        touch(MotionEvent.ACTION_DOWN, 300f, 200f)
        touch(MotionEvent.ACTION_MOVE, 420f, 210f)
        assertTrue(kept)
    }

    @Test
    fun buttonsGoOnToTheNextLine() {
        val row = ChipsView(app, 10)
        repeat(3) { row.addView(TextView(app).apply { width = 200; height = 40 }) }
        fun lines(width: Int): List<Pair<Int, Int>> {
            row.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
            row.layout(0, 0, row.measuredWidth, row.measuredHeight)
            return (0..2).map { row.getChildAt(it).left to row.getChildAt(it).top }
        }
        assertEquals(listOf(0 to 0, 210 to 0, 420 to 0), lines(620))
        assertEquals(40, row.measuredHeight)
        assertEquals(listOf(0 to 0, 210 to 0, 0 to 50), lines(619))
        assertEquals(90, row.measuredHeight)
    }

    @Test
    fun atFullItSaysWhatThePhoneDoesAndWhatHelps() {
        val end = System.currentTimeMillis()
        val b = Pretend(end - 6 * HOUR, 4_600_000, 4_140_000.0)
        b.go(HOUR, 460_000.0, screen = false, plugged = true)
        b.go(2 * HOUR, 0.0, screen = false, plugged = true, watts = 0.0)
        b.go(3 * HOUR, -300_000.0, screen = true)
        b.sample(screen = true, plugged = false)
        BatteryLog.write(app, b.samples)
        settings.record = true
        settings.design = 5000
        val a = home()
        a.showBattery()
        settle()
        val all = texts()
        assertTrue(all.toString(), app.getString(R.string.full_rests, "1 hr, 59 min", "100%") in all)
        assertTrue(all.toString(), app.getString(R.string.full_harm, "80%", "90%") in all)
        assertTrue("what the phone itself believes", all.any { it.endsWith("full: 4,600 mAh") })
        tap(R.string.bat_settings)
        assertEquals(Intent.ACTION_POWER_USAGE_SUMMARY, shadowOf(a).nextStartedActivity.action)
    }

    @Test
    fun onTheCableNothingIsAnAnswerToo() {
        settings.record = true
        plug(100, plugged = true)
        BatteryLog.start(app)
        settle()
        current(0)
        shadowOf(BatteryLog.looper).idleFor(Duration.ofSeconds(30))
        current(-30_000)
        shadowOf(BatteryLog.looper).idleFor(Duration.ofSeconds(6))
        plug(100, plugged = false)
        settle()
        val unplugged = record().first.last()
        assertTrue("${unplugged.mean}", unplugged.mean in 1..10_000)
        BatteryLog.stop()
        settle()
    }

    @Test
    fun aBrokenRecordDoesNotTakeTheLauncherDown() {
        settings.record = true
        val a = home()
        a.showBattery()
        settle()
        val screen = MainActivity::class.java.getDeclaredField("battery").apply { isAccessible = true }.get(a)
        screen.javaClass.getDeclaredMethod("broken").apply { isAccessible = true }.invoke(screen)
        // It says so, and there's a way out.
        shown(R.string.bat_record_broken)
        tap(R.string.bat_record_save)
        assertEquals(Intent.ACTION_CREATE_DOCUMENT, shadowOf(a).nextStartedActivityForResult.intent.action)
        tap(R.string.bat_record_delete)
        assertEquals(app.getString(R.string.bat_record_delete_ask), shadowOf(ShadowAlertDialog.getLatestAlertDialog()).message.toString())
    }

    @Test
    fun nothingIsWrittenUntilYouSaySo() {
        val a = home()
        plug(79, plugged = false)
        assertTrue(record().first.isEmpty())
        a.showBattery()
        settle()
        shown(R.string.bat_record_title)
        assertTrue(texts().toString(), "79%" in texts())
        shown(R.string.bat_android_cycles, "412")
        tap(R.string.bat_record_start)
        assertTrue(settings.record)
        assertEquals(79, record().first.single().level)
        shown(R.string.bat_health_wait, "25%")
        shown(R.string.bat_charge_none)
        shown(R.string.bat_record_on)
        tap(R.string.bat_record_stop)
        assertFalse(settings.record)
        plug(78, plugged = false)
        assertEquals(1, record().first.size)
        shown(R.string.bat_record_off)
    }

    @Test
    fun writesDownWhatMatters() {
        BatteryLog.start(app)
        settle()
        assertEquals(1, record().first.size)
        plug(80, plugged = false) // nothing new
        assertEquals(1, record().first.size)
        plug(79, plugged = false)
        plug(79, plugged = true)
        plug(80, plugged = true)
        assertEquals(listOf(80, 79, 79, 80), record().first.map { it.level })
        assertEquals(listOf(false, false, true, true), record().first.map { it.plugged })
        shadowOf(BatteryLog.looper).idleFor(Duration.ofMinutes(5))
        assertTrue(record().first.size.toString(), record().first.size >= 8)
        // Unplugged: the charge is noted for good.
        for (l in 81..90) plug(l, plugged = true)
        plug(90, plugged = false)
        val c = record().second.single()
        assertEquals(79 to 90, c.fromLevel to c.toLevel)
        BatteryLog.clear(app)
        assertTrue(record().let { it.first.size == 1 && it.second.isEmpty() }) // only how it is now
    }

    @Test
    fun knowsHowItIsGoingWhileSomebodyAsks() {
        BatteryLog.start(app)
        settle()
        assertNull(BatteryLog.session)
        var ready = 0
        BatteryLog.watch(true) { ready++ }
        settle()
        assertEquals(1, ready)
        assertFalse(BatteryLog.session!!.plugged)
        shadowOf(BatteryLog.looper).idleFor(Duration.ofMinutes(3))
        plug(79, plugged = false)
        assertTrue(BatteryLog.session!!.on.ms >= 2 * MIN)
        assertTrue(BatteryLog.session!!.all.used > 0)
        plug(79, plugged = true)
        assertTrue(BatteryLog.session!!.plugged)
        BatteryLog.stop()
        settle()
        assertNull(BatteryLog.session)
    }

    /** Fills the record with ten days of an ordinary phone, up to now. */
    private fun tenDays(): Long {
        val days = 10
        val end = System.currentTimeMillis()
        val b = Pretend(end - days * DAY - 2 * HOUR, 4_600_000, 4_140_000.0)
        repeat(days) {
            b.go(4 * HOUR, -600_000.0, screen = true, watts = 2.5)
            b.go(17 * HOUR, -30_000.0, screen = false, asleep = 0.85)
            b.go(3 * HOUR, (4_140_000 - b.charge) / 3, screen = false, plugged = true, watts = 18.0, tenths = 365)
        }
        b.go(2 * HOUR, -600_000.0, screen = true)
        b.sample(screen = true, plugged = false)
        BatteryLog.write(app, b.samples)
        settings.record = true
        settings.design = 5000
        return end
    }

    @Test
    fun showsHealthChargeDrainAndHistory() {
        tenDays()
        val a = home()
        a.showBattery()
        settle()
        val all = texts()
        assertTrue(all.toString(), "92%" in all)
        shown(R.string.bat_design, "5,000 mAh")
        shown(R.string.bat_measured, "10")
        shown(R.string.bat_charge_last)
        assertTrue(all.toString(), all.any { "→ 90%" in it && "mAh" in it && "18" in it })
        assertTrue(all.toString(), all.any { it.startsWith("Wear") && "Up to 100%" in it })
        shown(R.string.bat_screen_on)
        shown(R.string.bat_since)
        shown(R.string.bat_history)
        // Without usage access: how to get it, both ways out.
        shown(R.string.bat_usage_text)
        shown(R.string.bat_usage_settings)
        assertFalse(app.getString(R.string.bat_usage_helper) in all)
        assertEquals(2, views(ColumnsView::class.java).size)
        assertEquals(1, views(HealthView::class.java).size)
        tap(R.string.bat_usage_settings)
        assertEquals(Settings.ACTION_USAGE_ACCESS_SETTINGS, shadowOf(app).nextStartedActivity.action)
    }

    @Test
    fun namesTheAppsOnceItMay() {
        val end = tenDays()
        shadowOf(app.getSystemService(AppOpsManager::class.java))
            .setMode(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), app.packageName, AppOpsManager.MODE_ALLOWED)
        val usage = shadowOf(app.getSystemService(UsageStatsManager::class.java))
        usage.addEvent("com.game", end - 2 * HOUR, UsageEvents.Event.ACTIVITY_RESUMED)
        usage.addEvent("com.game", end - HOUR, UsageEvents.Event.ACTIVITY_PAUSED)
        usage.addEvent("com.reader", end - HOUR, UsageEvents.Event.ACTIVITY_RESUMED)
        assertTrue(Battery.usageAllowed(app))
        val a = home()
        a.showBattery()
        settle()
        // Neither is an app the launcher can see: then at least the last word of it.
        assertTrue(texts().toString(), "Game" in texts() && "Reader" in texts())
        shown(R.string.bat_apps_note)
    }

    @Test
    fun yourOwnNumberForTheCapacityCounts() {
        tenDays()
        val a = home()
        a.showBattery()
        settle()
        views(TextView::class.java).first { it.text.toString() == app.getString(R.string.bat_design, "5,000 mAh") }.performClick()
        val d = ShadowAlertDialog.getLatestAlertDialog()
        assertNotNull(d)
        fun field(v: View): android.widget.EditText? = v as? android.widget.EditText ?: (v as? ViewGroup)?.let { g -> (0 until g.childCount).firstNotNullOfOrNull { field(g.getChildAt(it)) } }
        field(d.window!!.decorView)!!.setText("4600")
        d.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        settle()
        assertEquals(4600, settings.design)
    }

    @Test
    fun deletingAsksFirst() {
        tenDays()
        val a = home()
        a.showBattery()
        settle()
        tap(R.string.bat_record_delete)
        assertTrue(record().first.isNotEmpty())
        ShadowAlertDialog.getLatestAlertDialog().getButton(AlertDialog.BUTTON_POSITIVE).performClick()
        settle()
        assertTrue(record().second.isEmpty())
        assertTrue(record().first.size <= 1) // the one just now
    }

    @Test
    fun theHealthLineIsSmoothAndItsScaleRound() {
        val s = HealthView.smooth(floatArrayOf(90f, 92f, 88f, 91f, 89f))
        assertEquals(5, s.size)
        assertTrue(s.all { it in 89f..91f })
        assertEquals(80f, HealthView.scaleBottom(88f))
        assertEquals(80f, HealthView.scaleBottom(90f))
        assertEquals(100f, HealthView.scaleTop(92f))
        assertEquals(110f, HealthView.scaleTop(103f))
    }

    @Test
    fun goesBackAndForthWithWhatsRunning() {
        val a = home()
        a.showMonitor()
        settle()
        a.showBattery()
        settle()
        tap(R.string.mon_title)
        a.perform(LauncherAction.BATTERY)
        settle()
        shown(R.string.bat_title)
    }
}
