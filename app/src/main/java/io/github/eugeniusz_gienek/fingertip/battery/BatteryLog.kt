package io.github.eugeniusz_gienek.fingertip.battery

import android.annotation.SuppressLint
import android.app.AppOpsManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.net.Uri
import android.os.BatteryManager
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.IOException
import java.time.Instant
import java.time.ZoneId
import kotlin.math.abs

/** The battery screen's few settings, in the launcher's preferences. */
internal class BatterySettings(context: Context) {
    private val prefs = context.getSharedPreferences("fingertip", Context.MODE_PRIVATE)

    /** Write the battery down? Off until you say so. */
    var record: Boolean
        get() = prefs.getBoolean("battery_record", false)
        set(v) = prefs.edit().putBoolean("battery_record", v).apply()

    /** What the battery held when new, in mAh, if you know better than the phone. 0: go by the phone. */
    var design: Int
        get() = prefs.getInt("battery_design", 0)
        set(v) = prefs.edit().putInt("battery_design", v).apply()
}

/** Samples of the last weeks, and every charge ever seen (those are few and small). */
private class BatteryDb(context: Context) : SQLiteOpenHelper(context, "battery.db", null, 3) {
    init {
        setWriteAheadLoggingEnabled(true)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            "CREATE TABLE samples (time INTEGER NOT NULL, elapsed INTEGER NOT NULL, awake INTEGER NOT NULL, boot INTEGER NOT NULL, " +
                "charge INTEGER NOT NULL, level INTEGER NOT NULL, tenths INTEGER NOT NULL, millivolts INTEGER NOT NULL, " +
                "microamps INTEGER NOT NULL, plugged INTEGER NOT NULL, screen INTEGER NOT NULL, mean INTEGER NOT NULL DEFAULT 0, " +
                "source INTEGER NOT NULL DEFAULT 0)",
        )
        db.execSQL("CREATE INDEX samples_time ON samples (time)")
        db.execSQL(
            "CREATE TABLE charges (start INTEGER PRIMARY KEY, stop INTEGER NOT NULL, ms INTEGER NOT NULL, from_level INTEGER NOT NULL, " +
                "to_level INTEGER NOT NULL, gained INTEGER NOT NULL, capacity INTEGER NOT NULL, max_tenths INTEGER NOT NULL, peak_watts REAL NOT NULL, " +
                "source INTEGER NOT NULL DEFAULT 0)",
        )
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) db.execSQL("ALTER TABLE samples ADD COLUMN mean INTEGER NOT NULL DEFAULT 0")
        if (oldVersion < 3) {
            db.execSQL("ALTER TABLE samples ADD COLUMN source INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE charges ADD COLUMN source INTEGER NOT NULL DEFAULT 0")
        }
    }

    /** An older launcher on top of a newer one: columns it doesn't know don't bother it. */
    override fun onDowngrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    fun add(list: List<Sample>) = writableDatabase.run {
        beginTransaction()
        try {
            for (s in list) {
                insert("samples", null, ContentValues().apply {
                    put("time", s.time)
                    put("elapsed", s.elapsed)
                    put("awake", s.awake)
                    put("boot", s.boot)
                    put("charge", s.charge)
                    put("level", s.level)
                    put("tenths", s.tenths)
                    put("millivolts", s.millivolts)
                    put("microamps", s.microamps)
                    put("plugged", if (s.plugged) 1 else 0)
                    put("screen", if (s.screenOn) 1 else 0)
                    put("mean", s.mean)
                    put("source", s.source)
                })
            }
            setTransactionSuccessful()
        } finally {
            endTransaction()
        }
    }

    /** In the order they were written, whatever the clock did. */
    fun samples(since: Long): List<Sample> = readableDatabase.rawQuery(
        "SELECT time, elapsed, awake, boot, charge, level, tenths, millivolts, microamps, plugged, screen, mean, source FROM samples WHERE time >= ? ORDER BY rowid",
        arrayOf(since.toString()),
    ).use { c ->
        List(c.count) {
            c.moveToNext()
            Sample(
                c.getLong(0), c.getLong(1), c.getLong(2), c.getInt(3), c.getInt(4), c.getInt(5), c.getInt(6), c.getInt(7), c.getInt(8),
                c.getInt(9) != 0, c.getInt(10) != 0, c.getInt(11), c.getInt(12),
            )
        }
    }

    fun keep(charges: List<Charge>) = writableDatabase.run {
        for (x in charges) {
            insertWithOnConflict("charges", null, ContentValues().apply {
                put("start", x.from)
                put("stop", x.to)
                put("ms", x.ms)
                put("from_level", x.fromLevel)
                put("to_level", x.toLevel)
                put("gained", x.gained)
                put("capacity", x.capacity)
                put("max_tenths", x.maxTenths)
                put("peak_watts", x.peakWatts)
                put("source", x.source)
            }, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    fun charges(): List<Charge> = readableDatabase.rawQuery(
        "SELECT start, stop, ms, from_level, to_level, gained, capacity, max_tenths, peak_watts, source FROM charges ORDER BY start", null,
    ).use { c ->
        List(c.count) {
            c.moveToNext()
            Charge(
                c.getLong(0), c.getLong(1), c.getLong(2), c.getInt(3), c.getInt(4), c.getInt(5), c.getInt(6), c.getInt(7), c.getDouble(8),
                source = c.getInt(9),
            )
        }
    }

    fun forgetSamplesBefore(time: Long) {
        writableDatabase.delete("samples", "time < ?", arrayOf(time.toString()))
    }

    fun clear() {
        writableDatabase.delete("samples", null, null)
        writableDatabase.delete("charges", null, null)
    }
}

/**
 * Writes the battery down while the launcher's process is around: whenever Android announces a change,
 * when the screen goes on or off, and once a minute while it's on. While it's on, or on the cable, it also
 * looks at the current every few seconds, because that jumps around. It never wakes the phone. Should
 * Android end the process, the battery's own counter goes on and the gap is worked out from it.
 *
 * Everything happens on one thread of its own.
 */
@SuppressLint("StaticFieldLeak") // the application's context
internal object BatteryLog {
    private const val TAG = "FingertipBattery"
    private const val EVERY_MS = 60_000L
    private const val CURRENT_MS = 5_000L
    private const val WEEK_MS = 7 * 86_400_000L
    const val KEEP_MS = 40 * 86_400_000L

    private val thread by lazy { HandlerThread("battery").apply { start() } }
    private val handler by lazy { Handler(thread.looper) }

    /** For tests, which make time pass on it. */
    internal val looper: Looper get() = thread.looper

    private var context: Context? = null
    private var db: BatteryDb? = null
    private var last: Sample? = null
    private val waiting = mutableListOf<Sample>()

    /** The readings of the current since the last sample. */
    private var currents = 0L
    private var readings = 0

    /** The last week, while somebody wants to know the [session]. */
    private var recent: ArrayDeque<Sample>? = null
    private var watched = false
    private var measured = 0

    /** How it's going since the cable went in or came out; null if nobody asked for it, or nothing is recorded. */
    @Volatile var session: Session? = null
        private set

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_BATTERY_CHANGED -> look(intent)
                Intent.ACTION_SCREEN_ON -> tick.run()
                else -> {
                    handler.removeCallbacks(tick)
                    look(null)
                }
            }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            look(null)
            if (last?.screenOn == true) handler.postDelayed(this, EVERY_MS)
        }
    }

    private val current = object : Runnable {
        override fun run() {
            val app = context ?: return
            val now = app.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: 0
            // On the cable nothing at all is an answer too: the battery is full and rests.
            if ((now != 0 || last?.plugged == true) && now != Int.MIN_VALUE) {
                currents += now
                readings++
            }
            handler.postDelayed(this, CURRENT_MS)
        }
    }

    fun start(from: Context) {
        val app = from.applicationContext
        handler.post {
            if (context != null) return@post
            context = app
            val events = IntentFilter(Intent.ACTION_BATTERY_CHANGED).apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            app.registerReceiver(receiver, events, null, handler)
            recall(app)
            tick.run()
        }
    }

    /** Keeps [session] up to date from now on, as long as recording is on. */
    fun watch(on: Boolean, ready: () -> Unit = {}) {
        handler.post {
            if (watched == on) return@post
            watched = on
            recall(context ?: return@post)
            ready()
        }
    }

    private fun recall(app: Context) {
        recent = null
        session = null
        if (!watched) return
        save(app)
        guard {
            measured = BatteryMath.capacityNow(open(app).charges())
            recent = ArrayDeque(open(app).samples(System.currentTimeMillis() - WEEK_MS))
        }
        conclude(app)
    }

    private fun conclude(app: Context) {
        val r = recent ?: return
        session = guard { Session.of(r, measured, Battery.design(app)) }
    }

    fun stop() {
        handler.post {
            val app = context ?: return@post
            app.unregisterReceiver(receiver)
            handler.removeCallbacks(tick)
            handler.removeCallbacks(current)
            save(app)
            context = null
            last = null
            recent = null
            session = null
        }
    }

    /** Forgets everything recorded so far. */
    fun clear(from: Context) {
        handler.post {
            waiting.clear()
            last = null
            guard { open(from.applicationContext).clear() }
            recall(context ?: return@post)
        }
    }

    /** Hands over what's on record (newest samples included), on the recorder's thread. */
    fun read(from: Context, use: (samples: List<Sample>, charges: List<Charge>) -> Unit) {
        val app = from.applicationContext
        handler.post {
            if (context != null) look(null)
            save(app)
            val samples = guard { open(app).samples(System.currentTimeMillis() - KEEP_MS) }.orEmpty()
            use(samples, guard { open(app).charges() }.orEmpty())
        }
    }

    private val sources = mapOf(Source.CHARGER to "charger", Source.USB to "usb", Source.WIRELESS to "wireless", Source.DOCK to "dock")

    /** The samples as a table for a spreadsheet or a script, one line each, just as they were written down. */
    fun save(from: Context, to: Uri, done: (Boolean) -> Unit) = read(from) { samples, _ ->
        val zone = ZoneId.systemDefault()
        val ok = try {
            (from.contentResolver.openOutputStream(to, "wt") ?: throw IOException("no stream")).bufferedWriter().use { out ->
                out.write("time,unix_ms,uptime_ms,awake_ms,boot,charge_uah,level_percent,temperature_c,millivolts,current_ua,average_current_ua,plugged,screen_on,power_source\n")
                for (s in samples) {
                    out.write(
                        listOf(
                            Instant.ofEpochMilli(s.time).atZone(zone).toLocalDateTime().withNano(0), s.time, s.elapsed, s.awake, s.boot, s.charge, s.level,
                            s.tenths / 10.0, s.millivolts, s.microamps, s.mean, if (s.plugged) 1 else 0, if (s.screenOn) 1 else 0,
                            sources[s.source] ?: if (s.plugged) "unknown" else "",
                        ).joinToString(",", postfix = "\n"),
                    )
                }
            }
            true
        } catch (e: Exception) {
            Log.w(TAG, "couldn't save the record", e)
            false
        }
        Handler(Looper.getMainLooper()).post { done(ok) }
    }

    /** For tests: a record made up beforehand. */
    internal fun write(from: Context, samples: List<Sample>) {
        handler.post {
            guard {
                open(from.applicationContext).add(samples)
                open(from.applicationContext).keep(BatteryMath.charges(samples))
            }
            recall(context ?: return@post)
        }
    }

    /** For tests, which share one process but not their files. */
    internal fun reset() {
        handler.post {
            context = null
            last = null
            waiting.clear()
            recent = null
            watched = false
            session = null
            db?.close()
            db = null
        }
    }

    private fun look(changed: Intent?) {
        val app = context ?: return
        val battery = changed ?: app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return
        val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
        val manager = app.getSystemService(BatteryManager::class.java)
        fun property(id: Int) = manager?.getIntProperty(id)?.takeIf { it != Int.MIN_VALUE } ?: 0
        val source = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val now = Sample(
            time = System.currentTimeMillis(),
            elapsed = SystemClock.elapsedRealtime(),
            awake = SystemClock.uptimeMillis(),
            boot = Settings.Global.getInt(app.contentResolver, Settings.Global.BOOT_COUNT, 0),
            charge = property(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER),
            level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, 0) * 100 / scale,
            tenths = battery.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0),
            millivolts = battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0),
            microamps = property(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
            plugged = source != 0,
            screenOn = app.getSystemService(PowerManager::class.java)?.isInteractive != false,
            mean = if (readings > 0) abs(currents / readings).toInt() else 0,
            source = source,
        )
        val before = last
        val turned = before == null || before.source != now.source || before.screenOn != now.screenOn
        // Voltage and temperature change all the time; that alone isn't worth a line.
        if (!turned && before!!.level == now.level && now.elapsed - before.elapsed < EVERY_MS - 5_000) return
        last = now
        waiting += now
        currents = 0
        readings = 0
        if (turned) {
            handler.removeCallbacks(current)
            // Not right away: waking up takes a lot for a moment, and that would count for five seconds.
            if (now.screenOn || now.plugged) handler.postDelayed(current, CURRENT_MS / 2)
        }
        if (turned || waiting.size >= 10) save(app)
        if (before != null && before.plugged && !now.plugged) settle(app)
        if (before != null && !before.screenOn && now.screenOn && !now.plugged) {
            guard { SleepWatch.check(app) { open(app).samples(now.time - 2 * 86_400_000L) } }
        }
        recent?.let {
            it += now
            while (it.first().time < now.time - WEEK_MS) it.removeFirst()
            conclude(app)
        }
    }

    private fun save(app: Context) {
        if (waiting.isEmpty()) return
        guard {
            open(app).add(waiting)
            waiting.clear()
        }
        // A full disk, say: rather lose some than pile them up.
        if (waiting.size > 1000) waiting.subList(0, 500).clear()
    }

    /** Unplugged: note the charge for good, and let go of old samples. */
    private fun settle(app: Context) {
        guard {
            val db = open(app)
            val now = System.currentTimeMillis()
            val recent = db.samples(now - 3 * 86_400_000L)
            val real = BatteryMath.real(BatteryMath.normalize(recent, Battery.design(app) * 1000))
            db.keep(BatteryMath.news(db.charges(), BatteryMath.charges(real.samples, real)))
            db.forgetSamplesBefore(now - KEEP_MS)
            if (watched) measured = BatteryMath.capacityNow(db.charges())
        }
    }

    private fun open(app: Context): BatteryDb = db ?: BatteryDb(app).also { db = it }

    private fun <T> guard(what: () -> T): T? = try {
        what()
    } catch (e: RuntimeException) {
        Log.w(TAG, "the battery record", e)
        null
    }
}

/** What else there is to know about the battery. */
internal object Battery {
    /** mAh when new: your own number, or what the phone's maker put into it. 0 if nobody knows. */
    fun design(context: Context): Int {
        BatterySettings(context).design.takeIf { it > 0 }?.let { return it }
        return maker ?: askMaker(context).also { maker = it }
    }

    /** It never changes, and asking means reading a file. */
    @Volatile private var maker: Int? = null

    private fun askMaker(context: Context): Int =
        try {
            val profile = Class.forName("com.android.internal.os.PowerProfile")
            val capacity = profile.getMethod("getBatteryCapacity").invoke(profile.getConstructor(Context::class.java).newInstance(context)) as Double
            capacity.toInt().takeIf { it in 500..50_000 } ?: 0
        } catch (e: ReflectiveOperationException) {
            0
        } catch (e: RuntimeException) {
            0
        }

    /** May the launcher see which app was on the screen when? */
    fun usageAllowed(context: Context): Boolean =
        context.getSystemService(AppOpsManager::class.java)
            ?.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName) == AppOpsManager.MODE_ALLOWED

    /** Which app was on the screen, and whether it was lit, as Android remembers it. */
    fun usage(context: Context, from: Long, to: Long): List<UsageMark> {
        if (!usageAllowed(context)) return emptyList()
        val manager = context.getSystemService(UsageStatsManager::class.java) ?: return emptyList()
        // A bit earlier, to know what was on the screen at the beginning.
        val events = manager.queryEvents(from - 3_600_000, to) ?: return emptyList()
        val out = mutableListOf<UsageMark>()
        val e = UsageEvents.Event()
        var screen = true
        var app: String? = null
        while (events.hasNextEvent()) {
            events.getNextEvent(e)
            when (e.eventType) {
                UsageEvents.Event.ACTIVITY_RESUMED -> app = e.packageName
                UsageEvents.Event.ACTIVITY_PAUSED -> if (app == e.packageName) app = null else continue
                UsageEvents.Event.SCREEN_INTERACTIVE -> screen = true
                UsageEvents.Event.SCREEN_NON_INTERACTIVE -> screen = false
                UsageEvents.Event.DEVICE_SHUTDOWN -> {
                    screen = false
                    app = null
                }
                else -> continue
            }
            out += UsageMark(e.timeStamp, screen, app)
        }
        return out
    }
}
