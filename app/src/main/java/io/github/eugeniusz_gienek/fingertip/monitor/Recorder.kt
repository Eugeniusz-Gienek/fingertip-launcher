package io.github.eugeniusz_gienek.fingertip.monitor

/**
 * Remembers who used the CPU during the last five minutes.
 *
 * Every [sample] looks at how much CPU time each process has used since the last look and adds it
 * to its app. Slices of five seconds are kept for five minutes. Whatever the processes don't
 * account for (kernel threads, processes that came and went between two looks) goes to [SYSTEM].
 *
 * Percentages are of the whole phone: 100% means every core was busy all the time. (htop's 100% is
 * one core; with a stacked graph the whole phone makes more sense.)
 *
 * [clock]: milliseconds that keep counting while the phone sleeps. [owner]: which app (uid) a
 * process belongs to. Not thread-safe; the caller locks.
 */
internal class Recorder(
    private val proc: ProcFs,
    private val cores: Int,
    private val clock: () -> Long,
    private val temperature: () -> Float = { Float.NaN },
    private val hz: Int = 100,
    private val owner: (pid: Int, uid: Int, name: String) -> Int = { _, uid, _ -> uid },
) {
    /** A process we have seen. [slices]: ticks per kept slice, a ring the size of the history. */
    inner class Known(val pid: Int, val start: Long, var last: Long) {
        var uid = -1
        var name = ""
        var app = SYSTEM
        var looks = 0
        var seen = 0
        /** Ticks in the last interval between two samples, and in the slice being filled. */
        var now = 0L
        var open = 0L
        val slices = IntArray(SLICES)
        fun recent(): Long = open + slices.sumOf { it.toLong() }
    }

    class Slice(val from: Long, val to: Long, val busy: Long, val apps: Map<Int, Long>, val temperature: Float, val slot: Int)

    private val known = HashMap<Int, Known>()
    private val kernelPids = HashSet<Int>()
    private val slices = ArrayDeque<Slice>()
    private var ring = 0

    private var generation = 0
    private var lastCpu: ProcFs.Cpu? = null
    var lastTime = 0L
        private set
    private var openFrom = 0L
    private var openBusy = 0L
    private val openApps = HashMap<Int, Long>()

    /** The interval between the last two samples. */
    private var nowMs = 0L
    private var nowBusy = 0L
    private val nowApps = HashMap<Int, Long>()

    fun sample() {
        val cpu = proc.cpu() ?: return
        val time = clock()
        val first = lastCpu == null
        generation++
        nowApps.clear()
        // Kernel threads never turn into something else, so they're only looked at now and then.
        val recheckKernel = generation % 60 == 0
        if (recheckKernel) kernelPids.clear()
        var accounted = 0L
        for (pid in proc.pids()) {
            if (pid in kernelPids) continue
            val s = proc.stat(pid) ?: continue
            if (s.kernel) {
                kernelPids += pid
                continue
            }
            var k = known[pid]
            if (k == null || k.start != s.start) {
                // Started since the last look, so all of its time belongs to this interval; except the
                // very first look, when everything has a past we know nothing about.
                k = Known(pid, s.start, if (first) s.ticks else 0)
                known[pid] = k
            }
            // A new Android process is a copy of "zygote" for a moment and gets its name and owner later.
            if (k.looks < 3 || k.name.startsWith("zygote") || k.name.startsWith("<pre-init") || k.name.startsWith("usap")) {
                k.looks++
                val uid = proc.uid(pid)
                if (uid != null) {
                    k.uid = uid
                    k.name = proc.name(pid)
                    k.app = appOf(owner(pid, uid, k.name))
                }
            }
            k.seen = generation
            k.now = (s.ticks - k.last).coerceAtLeast(0)
            k.last = s.ticks
            k.open += k.now
            if (k.now > 0) {
                accounted += k.now
                nowApps.merge(k.app, k.now, Long::plus)
            }
        }
        known.values.removeAll { it.seen != generation }

        val before = lastCpu
        lastCpu = cpu
        val since = time - lastTime
        lastTime = time
        if (before == null) {
            openFrom = time
            nowMs = 0
            return
        }
        nowMs = since
        nowBusy = maxOf(cpu.busy - before.busy, accounted)
        val rest = nowBusy - accounted
        if (rest > 0) nowApps.merge(SYSTEM, rest, Long::plus)
        openBusy += nowBusy
        for ((app, t) in nowApps) openApps.merge(app, t, Long::plus)
        if (time - openFrom >= SLICE_MS - 300) closeSlice(time)
    }

    private fun closeSlice(time: Long) {
        slices += Slice(openFrom, time, openBusy, HashMap(openApps), temperature(), ring)
        openApps.clear()
        openBusy = 0
        openFrom = time
        for (k in known.values) {
            k.slices[ring] = k.open.toInt()
            k.open = 0
        }
        while (slices.size > SLICES || slices.first().to <= time - KEEP_MS) {
            val old = slices.removeFirst().slot
            if (old != ring) for (k in known.values) k.slices[old] = 0
        }
        ring = (ring + 1) % SLICES
    }

    /** Apps keep their uid; everything below that is the system. */
    private fun appOf(uid: Int): Int = if (uid % PER_USER >= FIRST_APP) uid else SYSTEM

    val processes: Collection<Known> get() = known.values
    val history: List<Slice> get() = slices

    fun busyNow(): Float = percent(nowBusy, nowMs)
    fun appsNow(): Map<Int, Float> = nowApps.mapValues { percent(it.value, nowMs) }
    fun now(k: Known): Float = percent(k.now, nowMs)

    /** How much of the last five minutes we have actually watched. */
    private fun watched(): Long = lastTime - (slices.firstOrNull()?.from ?: openFrom)

    /** Average over the last five minutes. */
    fun appsRecent(): Map<Int, Float> {
        val sum = HashMap<Int, Long>(openApps)
        for (s in slices) for ((app, t) in s.apps) sum.merge(app, t, Long::plus)
        val ms = watched()
        return sum.mapValues { percent(it.value, ms) }
    }

    fun recent(k: Known): Float = percent(k.recent(), watched())

    /**
     * The last five to ten seconds: steadier than [appsNow], which can be a single second, and still
     * quick enough to see something happen. Busy % of the phone, and % per app.
     */
    fun lately(): Pair<Float, Map<Int, Float>> {
        val last = slices.lastOrNull() ?: return percent(openBusy, lastTime - openFrom) to openApps.mapValues { percent(it.value, lastTime - openFrom) }
        val sum = HashMap<Int, Long>(openApps)
        for ((app, t) in last.apps) sum.merge(app, t, Long::plus)
        val ms = lastTime - last.from
        return percent(last.busy + openBusy, ms) to sum.mapValues { percent(it.value, ms) }
    }

    fun percent(ticks: Long, ms: Long): Float =
        if (ms <= 0) 0f else (ticks * 100_000.0 / hz / (ms * cores)).toFloat().coerceIn(0f, 100f)

    companion object {
        const val SYSTEM = 0
        const val SLICE_MS = 5_000L
        const val KEEP_MS = 300_000L
        const val SLICES = (KEEP_MS / SLICE_MS).toInt()
        const val PER_USER = 100_000
        const val FIRST_APP = 10_000
    }
}
