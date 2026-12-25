package io.github.eugeniusz_gienek.fingertip.monitor

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import kotlin.math.abs

/**
 * What the launcher can tell about heat without the helper: battery temperature over the last five
 * minutes, power, and whether Android is slowing the phone down. It doesn't measure on a timer;
 * Android announces battery changes anyway, this just writes them down.
 */
internal object HeatLog {
    private class Entry(val time: Long, val celsius: Float)

    private val entries = ArrayDeque<Entry>()
    private var listening = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            intent?.let(::note)
        }
    }

    fun start(context: Context) {
        if (listening) return
        listening = true
        val app = context.applicationContext
        app.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let(::note)
    }

    private fun note(intent: Intent) {
        val tenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        if (tenths == Int.MIN_VALUE) return
        add(SystemClock.elapsedRealtime(), tenths / 10f)
    }

    @Synchronized
    internal fun add(time: Long, celsius: Float) {
        entries += Entry(time, celsius)
        // The last one before the window stays: it still held when the window began.
        while (entries.size > 1 && entries[1].time <= time - Recorder.KEEP_MS) entries.removeFirst()
    }

    /** Milliseconds ago and °C, oldest first, as a line that ends now. */
    @Synchronized
    fun line(now: Long = SystemClock.elapsedRealtime()): Pair<LongArray, FloatArray> {
        if (entries.isEmpty()) return LongArray(0) to FloatArray(0)
        val points = entries.map { (now - it.time).coerceIn(0, Recorder.KEEP_MS) to it.celsius } + (0L to entries.last().celsius)
        return LongArray(points.size) { points[it].first } to FloatArray(points.size) { points[it].second }
    }

    class Now(val celsius: Float?, val watts: Double?, val charging: Boolean, val throttling: Int)

    fun now(context: Context): Now {
        val b = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (e: RuntimeException) {
            null
        }
        val tenths = b?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val volts = (b?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0) / 1000.0
        val status = b?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val current = context.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0
        return Now(
            celsius = if (tenths == Int.MIN_VALUE) null else tenths / 10f,
            watts = watts(current, volts),
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING,
            throttling = context.getSystemService(PowerManager::class.java)?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE,
        )
    }

    /**
     * Android says microamperes, but some phones report milliamperes; a running phone never draws
     * less than 10 mA, so a smaller number must be the latter. Phones don't agree on the sign either.
     */
    internal fun watts(current: Int, volts: Double): Double? {
        if (current == 0 || current == Int.MIN_VALUE || volts <= 0) return null
        val amps = abs(current.toDouble()) / if (abs(current.toDouble()) < 10_000) 1_000 else 1_000_000
        return amps * volts
    }
}
