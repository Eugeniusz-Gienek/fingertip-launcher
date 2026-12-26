package io.github.eugeniusz_gienek.fingertip.monitor

import android.os.Parcel

/**
 * An app that kept the phone awake. [name] is what it called its longest wake lock. [total]: ms since the last
 * charge; [now]: for how long it has been doing so without a break, 0 if it isn't at the moment.
 */
internal class Waker(val app: Int, val packageName: String?, val ownLabel: String, val name: String, val total: Long, val now: Long) {
    val longest: Long get() = maxOf(total, now)

    fun write(p: Parcel) {
        p.writeInt(app)
        p.writeString(packageName)
        p.writeString(ownLabel)
        p.writeString(name)
        p.writeLong(total)
        p.writeLong(now)
    }

    companion object {
        fun read(p: Parcel) = Waker(p.readInt(), p.readString(), p.readString() ?: "", p.readString() ?: "", p.readLong(), p.readLong())
    }
}

/** What Android knows about sleep since the last charge, in ms: with the screen off, and awake all the same. */
internal class Wakefulness(
    val screenOff: Long,
    val awake: Long,
    /** Longest first. */
    val apps: List<Waker>,
    /** How long the chips for these had the phone busy. */
    val bluetooth: Long,
    val wifi: Long,
) {
    fun write(p: Parcel) {
        p.writeLong(screenOff)
        p.writeLong(awake)
        p.writeInt(apps.size)
        apps.forEach { it.write(p) }
        p.writeLong(bluetooth)
        p.writeLong(wifi)
    }

    companion object {
        fun read(p: Parcel) = Wakefulness(p.readLong(), p.readLong(), List(p.readInt()) { Waker.read(p) }, p.readLong(), p.readLong())
    }
}

/**
 * Reads Android's own reports on wake locks: with one of those an app (or a chip) keeps the phone from
 * sleeping while the screen is off.
 */
internal object WakeLocks {
    class Held(val uid: Int, val name: String, val ms: Long)

    class Stats(val screenOff: Long, val awake: Long, val apps: List<Held>, val chips: List<Held>)

    private val lock = Regex("""^\s*PARTIAL_WAKE_LOCK\s+'(.*)'(.*?) ACQ=-?(\S+).*?\(uid=(\d+)(?: pid=\d+)?(?: ws=WorkSource\{(?: chains=WorkChain\{\()?(\d+))?""")

    /**
     * The locks held right now, from the report of "power":
     *   PARTIAL_WAKE_LOCK    'WorkManager: ProcessorForegroundLck' ACQ=-12h21m47s839ms LONG (uid=10428 pid=20125)
     *   PARTIAL_WAKE_LOCK    'AudioMix' ACQ=-1m52s109ms LONG (uid=1041 ws=WorkSource{ chains=WorkChain{(10160), (1041)}})
     * "ws" is whom a part of Android holds it for; in a chain it's the first one. One that's DISABLED belongs
     * to an app Android has put to rest, and doesn't count.
     */
    fun now(lines: Sequence<String>): List<Held> = lines.mapNotNull { line ->
        val m = lock.find(line) ?: return@mapNotNull null
        val (name, flags, age, owner, worksFor) = m.destructured
        if ("DISABLED" in flags || "FROZEN" in flags) null else Held(worksFor.ifEmpty { owner }.toInt(), name, millis(age))
    }.toList()

    private const val TIME = """((?:\d+(?:ms|[dhms]) ?)+)"""
    private val dark = Regex("""^\s*Time on battery screen off: $TIME.*?realtime, $TIME""")
    private val app = Regex("""^\s*Wake lock (?:u(\d+)a)?(\d+) (.+): $TIME\(\d+ times\)(.*)$""")
    private val chip = Regex("""^\s*Kernel Wake lock (.+): $TIME\(\d+ times\)""")
    private val actual = Regex("""actual=(\d+)""")

    /**
     * Since the last charge, from the report of "batterystats --charged":
     *   Time on battery screen off: 8h 32m 0s 0ms (77.4%) realtime, 8h 30m 1s 0ms (77.1%) uptime
     *   Kernel Wake lock hal_bluetooth_lock: 1h 1m 0s 5ms (99123 times) realtime
     *   Wake lock u0a234 some:name: 40m 0s 12ms (31 times) max=600012 actual=2500000 realtime
     * Locks held at the same time share the first number between them; "actual" is each one's own.
     */
    fun sinceCharge(lines: Sequence<String>): Stats {
        var screenOff = 0L
        var awake = 0L
        val apps = mutableListOf<Held>()
        val chips = mutableListOf<Held>()
        for (line in lines) {
            dark.find(line)?.let {
                screenOff = millis(it.groupValues[1])
                awake = millis(it.groupValues[2])
            } ?: chip.find(line)?.let {
                chips += Held(0, it.groupValues[1], millis(it.groupValues[2]))
            } ?: app.find(line)?.let {
                val (user, number, name, time, rest) = it.destructured
                val uid = if (user.isEmpty()) number.toInt() else user.toInt() * Recorder.PER_USER + Recorder.FIRST_APP + number.toInt()
                apps += Held(uid, name, maxOf(millis(time), actual.find(rest)?.groupValues?.get(1)?.toLong() ?: 0))
            }
        }
        return Stats(screenOff, awake, apps, chips)
    }

    private val part = Regex("""(\d+)(ms|[dhms])(?![a-z])""")

    /** "12h21m47s839ms", with or without spaces. */
    fun millis(time: String): Long = part.findAll(time).sumOf {
        it.groupValues[1].toLong() * when (it.groupValues[2]) {
            "d" -> 86_400_000L
            "h" -> 3_600_000L
            "m" -> 60_000L
            "s" -> 1_000L
            else -> 1L
        }
    }

    private val bluetooth = Regex("bluetooth|bluesleep|^bt_|_bt_", RegexOption.IGNORE_CASE)
    private val wifi = Regex("wlan|wifi|qcom_rx_wakelock|bcmdhd|^ipa_ws", RegexOption.IGNORE_CASE)

    /** One entry per app (locks overlap, so they aren't added up), and the two chips. */
    fun sum(stats: Stats, now: List<Held>, who: (Held) -> Waker): Wakefulness {
        val byApp = LinkedHashMap<Int, Waker>()
        fun note(h: Held, total: Long, current: Long) {
            val w = who(h)
            val before = byApp[w.app]
            byApp[w.app] = Waker(
                w.app, w.packageName, w.ownLabel, if (before == null || maxOf(total, current) > before.longest) h.name else before.name,
                maxOf(total, before?.total ?: 0), maxOf(current, before?.now ?: 0),
            )
        }
        for (h in stats.apps) note(h, h.ms, 0)
        for (h in now) note(h, 0, h.ms)
        fun longest(what: Regex) = stats.chips.filter { what.containsMatchIn(it.name) }.maxOfOrNull { it.ms } ?: 0
        return Wakefulness(
            stats.screenOff, stats.awake, byApp.values.filter { it.longest >= 1000 }.sortedByDescending { it.longest }.take(MOST), longest(bluetooth), longest(wifi),
        )
    }

    private const val MOST = 12
}
