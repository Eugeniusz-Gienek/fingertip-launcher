package io.github.eugeniusz_gienek.fingertip.monitor

import android.app.ActivityManager
import android.content.pm.ApplicationInfo
import android.os.Binder
import android.os.Parcel
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import io.github.eugeniusz_gienek.fingertip.manage.Rules

/**
 * The helper's working part: keeps the record going and answers the launcher, and only the
 * launcher ([launcherUid]). It can read what's running, what's installed, how the battery is and who keeps
 * the phone awake, force-stop an app, disable or enable one, and give the launcher usage access when you ask
 * for it there; nothing else.
 */
internal class HelperServer(
    private val sys: SystemCalls,
    private val proc: ProcFs,
    private val launcherUid: Int,
    private val launcherPackage: String,
    private val onQuit: () -> Unit,
) : Binder() {

    private val cores = Os.sysconf(OsConstants._SC_NPROCESSORS_CONF).toInt().coerceAtLeast(1)
    private val recorder = Recorder(
        proc = proc,
        cores = cores,
        clock = SystemClock::elapsedRealtime,
        temperature = sys::batteryTemperature,
        hz = Os.sysconf(OsConstants._SC_CLK_TCK).toInt().takeIf { it > 0 } ?: 100,
        owner = ::ownerOf,
    )

    init {
        attachInterface(null, Protocol.DESCRIPTOR)
    }

    @Synchronized
    fun sample() = recorder.sample()

    @Synchronized
    fun launcherIsRunning(): Boolean = recorder.processes.any { it.uid == launcherUid }

    // ---------------------------------------------------------------- answering

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code !in Protocol.SNAPSHOT..Protocol.AWAKE) return super.onTransact(code, data, reply, flags)
        if (getCallingUid() != launcherUid) throw SecurityException("only for $launcherPackage")
        data.enforceInterface(Protocol.DESCRIPTOR)
        val out = reply ?: return true
        when (code) {
            Protocol.SNAPSHOT -> snapshot().let {
                out.writeNoException()
                it.write(out)
            }
            Protocol.LIVE -> live().let {
                out.writeNoException()
                it.write(out)
            }
            Protocol.SERVICES -> services().let { list ->
                out.writeNoException()
                out.writeInt(list.size)
                list.forEach { it.write(out) }
            }
            Protocol.PROCESSES -> processes(data.readInt()).let { list ->
                out.writeNoException()
                out.writeInt(list.size)
                list.forEach { it.write(out) }
            }
            Protocol.STOP -> stop(data.readInt()).let {
                out.writeNoException()
                out.writeInt(it)
            }
            Protocol.BATTERY_HEALTH -> sys.batteryHealth().let {
                out.writeNoException()
                out.writeInt(it)
            }
            Protocol.ALLOW_USAGE -> sys.allowUsage(launcherPackage, launcherUid / Recorder.PER_USER).let {
                out.writeNoException()
                out.writeInt(if (it) 1 else 0)
            }
            Protocol.LABEL -> label(data.readString() ?: "").let {
                out.writeNoException()
                out.writeString(it)
            }
            Protocol.APPS -> installed().let { list ->
                out.writeNoException()
                out.writeInt(list.size)
                list.forEach { it.write(out) }
            }
            Protocol.LABELS -> labels(data.createStringArrayList().orEmpty()).let {
                out.writeNoException()
                out.writeStringList(it)
            }
            Protocol.SET_ENABLED -> setEnabled(data.readString() ?: "", data.readInt() != 0).let {
                out.writeNoException()
                out.writeString(it)
            }
            Protocol.AWAKE -> wakefulness().let {
                out.writeNoException()
                it.write(out)
            }
            Protocol.QUIT -> {
                out.writeNoException()
                onQuit()
            }
        }
        return true
    }

    @Synchronized
    private fun snapshot(): Snapshot {
        if (SystemClock.elapsedRealtime() - recorder.lastTime > 900) recorder.sample()
        val now = recorder.appsNow()
        val recent = recorder.appsRecent()
        val mem = proc.memInfo()

        val memory = HashMap<Int, LongArray>() // app → own, swap, processes
        val names = HashMap<Int, MutableList<Recorder.Known>>()
        for (k in recorder.processes) {
            val m = proc.memory(k.pid)
            val sum = memory.getOrPut(k.app) { LongArray(3) }
            if (m != null) {
                sum[0] += m.own
                sum[1] += m.swap
            }
            sum[2]++
            names.getOrPut(k.app) { mutableListOf() } += k
        }
        val states = states()
        val apps = (memory.keys + recent.keys).map { app ->
            val identity = identity(app, names[app])
            val m = memory[app]
            AppUsage(
                app = app,
                packageName = identity.packageName,
                ownLabel = identity.label,
                cpuNow = now[app] ?: 0f,
                cpuRecent = recent[app] ?: 0f,
                memory = m?.get(0) ?: 0,
                swap = m?.get(1) ?: 0,
                state = when {
                    app == Recorder.SYSTEM -> AppState.SYSTEM
                    m == null || m[2] == 0L -> AppState.CLOSED
                    // Android calls it cached, but nobody rests at 1% of the whole phone.
                    states[app] == AppState.RESTING && (now[app] ?: 0f) >= 1f -> AppState.BACKGROUND
                    else -> states[app] ?: AppState.BACKGROUND
                },
                processes = m?.get(2)?.toInt() ?: 0,
                canStop = identity.canStop && m != null,
            )
        }

        val biggest = recent.entries.filter { it.key != Recorder.SYSTEM && it.value > 0f }
            .sortedByDescending { it.value }.take(Protocol.MAX_SERIES).map { it.key }
        return pack(recorder.busyNow(), mem, apps, biggest)
    }

    /**
     * Asked for every few seconds, for as long as the live notification is on, so it had better be
     * cheap: nothing but what the record knows anyway, plus one small file for the RAM.
     */
    @Synchronized
    private fun live(): Snapshot {
        if (SystemClock.elapsedRealtime() - recorder.lastTime > 900) recorder.sample()
        val (busy, apps) = recorder.lately()
        val top = apps.entries.filter { it.value >= 0.1f }.sortedByDescending { it.value }.take(Protocol.LIVE_APPS)
        val usage = top.map { (app, cpu) ->
            val identity = identity(app, recorder.processes.filter { it.app == app }.takeIf { app != Recorder.SYSTEM })
            AppUsage(app, identity.packageName, identity.label, cpu, cpu, 0, 0, AppState.BACKGROUND, 0, false)
        }
        return pack(busy, proc.memInfo(), usage, top.map { it.key }.filter { it != Recorder.SYSTEM })
    }

    /** [named]: the apps that get a line of history of their own, next to the system. */
    private fun pack(busy: Float, mem: ProcFs.MemInfo?, apps: List<AppUsage>, named: List<Int>): Snapshot {
        val slices = recorder.history
        val end = recorder.lastTime
        return Snapshot(
            cores = cores,
            cpuNow = busy,
            memoryTotal = mem?.total ?: 0,
            memoryAvailable = mem?.available ?: 0,
            swapTotal = mem?.swapTotal ?: 0,
            swapFree = mem?.swapFree ?: 0,
            apps = apps,
            sliceStarts = LongArray(slices.size) { end - slices[it].from },
            sliceEnds = LongArray(slices.size) { end - slices[it].to },
            total = FloatArray(slices.size) { i -> slices[i].let { recorder.percent(it.busy, it.to - it.from) } },
            // The system always gets a line of its own, then the biggest apps.
            series = (listOf(Recorder.SYSTEM) + named).map { app ->
                Series(app, FloatArray(slices.size) { i -> slices[i].let { recorder.percent(it.apps[app] ?: 0L, it.to - it.from) } })
            },
            temperature = FloatArray(slices.size) { slices[it].temperature },
        )
    }

    @Synchronized
    private fun label(packageName: String): String = identityOf(packageName, launcherUid / Recorder.PER_USER).label

    // ---------------------------------------------------------------- who kept the phone awake

    /** Both reports take Android a moment, so this is only asked for when somebody wants to know. */
    private fun wakefulness(): Wakefulness {
        val stats = sys.wakeStats()
        val now = sys.wakeLocks()
        return synchronized(this) {
            WakeLocks.sum(stats, now) { held ->
                val app = if (held.uid % Recorder.PER_USER >= Recorder.FIRST_APP) held.uid else Recorder.SYSTEM
                val identity = identity(app, null)
                Waker(app, identity.packageName, identity.label, held.name, 0, 0)
            }
        }
    }

    // ---------------------------------------------------------------- what's installed

    private val user get() = launcherUid / Recorder.PER_USER
    @Volatile private var installed = emptyMap<String, ApplicationInfo>()

    private fun installed(): List<InstalledApp> {
        val opened = sys.lastOpened(user)
        val apps = sys.installedApps(user).filter {
            // Not for this user and not part of the phone either: somebody else's, say from a work profile.
            it.flags and (ApplicationInfo.FLAG_INSTALLED or ApplicationInfo.FLAG_SYSTEM) != 0
        }
        installed = apps.associateBy { it.packageName }
        return apps.map {
            InstalledApp(
                packageName = it.packageName,
                uid = it.uid,
                system = it.flags and ApplicationInfo.FLAG_SYSTEM != 0,
                installed = it.flags and ApplicationInfo.FLAG_INSTALLED != 0,
                enabled = it.enabled,
                fixed = sys.switchedOffByAndroid(it),
                code = it.flags and ApplicationInfo.FLAG_HAS_CODE != 0 && !sys.isOverlay(it),
                opened = opened[it.packageName] ?: 0,
                apk = it.sourceDir ?: "",
                icon = it.icon,
            )
        }
    }

    /** In small portions: each name has to be read from the app's own file. "" for apps without one. */
    private fun labels(packages: List<String>): List<String> = packages.map { name -> installed[name]?.let(sys::label) ?: "" }

    /** "" if it worked, otherwise what Android had against it. */
    private fun setEnabled(packageName: String, on: Boolean): String = when {
        !on && (packageName == launcherPackage || packageName in Rules.CORE) -> "not this one"
        else -> sys.setEnabled(packageName, user, on)
    }

    @Synchronized
    private fun processes(app: Int): List<ProcessUsage> = recorder.processes.filter { it.app == app }.map {
        val m = proc.memory(it.pid)
        ProcessUsage(it.pid, it.name, recorder.now(it), recorder.recent(it), m?.own ?: 0, m?.swap ?: 0)
    }.sortedByDescending { it.cpuRecent }.take(60)

    @Synchronized
    private fun services(): List<ServiceUsage> {
        val running = sys.services().filter { it.pid > 0 }
        val types = if (running.any { it.foreground }) sys.foregroundTypes() else emptyMap()
        val time = SystemClock.elapsedRealtime()
        return running
            // Services the system or another app merely holds on to would drown the interesting ones.
            .filter { it.foreground || (it.started && it.uid % Recorder.PER_USER >= Recorder.FIRST_APP) }
            .map {
                val app = if (it.uid % Recorder.PER_USER >= Recorder.FIRST_APP) it.uid else Recorder.SYSTEM
                ServiceUsage(
                    app = app,
                    packageName = it.service.packageName,
                    ownLabel = identityOf(it.service.packageName, it.uid / Recorder.PER_USER).label,
                    name = it.service.className.substringAfterLast('.').substringAfterLast('$'),
                    foreground = it.foreground,
                    types = types[it.service.packageName + "/" + it.service.className] ?: 0,
                    forMs = (time - it.activeSince).coerceAtLeast(0),
                )
            }
    }

    /**
     * Force-stops an app, like the button in Android's own App info. Then looks whether it stayed
     * down: some apps get started again right away.
     */
    private fun stop(app: Int): Int {
        val before = HashSet<Pair<Int, Long>>()
        val packages = synchronized(this) {
            recorder.sample()
            recorder.processes.filter { it.app == app }.mapTo(before) { it.pid to it.start }
            if (!identity(app, recorder.processes.filter { it.app == app }).canStop) return Protocol.REFUSED
            val all = sys.packages(app)
            // Several apps can share one uid: only the ones that are running.
            val running = sys.runningApps().filter { it.uid == app }.flatMap { it.pkgList.toList() }
            all.filter { it in running }.ifEmpty { all }
        }
        if (packages.isEmpty()) return Protocol.REFUSED
        val done = packages.count { sys.forceStop(it, app / Recorder.PER_USER) }
        if (done == 0) return Protocol.REFUSED
        // Big apps take a moment to go, piece by piece. Gone means gone for a whole second; and only a
        // process that wasn't there before says that the app has started again.
        var quiet = 0
        var left: List<Recorder.Known> = emptyList()
        for (look in 1..STOP_LOOKS) {
            SystemClock.sleep(STOP_PAUSE_MS)
            left = synchronized(this) {
                recorder.sample()
                recorder.processes.filter { it.app == app }
            }
            quiet = if (left.isEmpty()) quiet + 1 else 0
            if (quiet == 2) return Protocol.STOPPED
        }
        if (left.isEmpty()) return Protocol.STOPPED
        Log.i(SystemCalls.TAG, "stopped ${packages.joinToString()}, but there is " + left.joinToString { "${it.name} (${it.pid})" })
        return if (left.any { (it.pid to it.start) !in before }) Protocol.CAME_BACK else Protocol.REFUSED
    }

    // ---------------------------------------------------------------- who is who

    private class Identity(val packageName: String?, val label: String, val canStop: Boolean)

    private val identities = HashMap<String, Identity>()

    private fun identity(app: Int, running: List<Recorder.Known>?): Identity {
        if (app == Recorder.SYSTEM) return Identity(null, "", false)
        val user = app / Recorder.PER_USER
        val packages = packagesOf(app)
        if (packages.isEmpty()) return Identity(null, running?.firstOrNull()?.name ?: "uid $app", false)
        // Apps sharing a uid: go by the busiest process's name ("com.example.app:sync" → com.example.app).
        val process = running?.maxByOrNull { it.recent() }?.name.orEmpty()
        val name = packages.singleOrNull()
            ?: packages.filter { process == it || process.startsWith("$it:") || process.startsWith("$it.") }.maxByOrNull { it.length }
            ?: packages.minByOrNull { it.length }!!
        return identityOf(name, user)
    }

    private fun identityOf(packageName: String, user: Int): Identity = identities.getOrPut("$user/$packageName") {
        val info = sys.app(packageName, user)
        val persistent = info != null && info.flags and ApplicationInfo.FLAG_PERSISTENT != 0
        Identity(
            packageName = packageName,
            label = info?.let { sys.label(it) } ?: packageName,
            canStop = info != null && !persistent && packageName != launcherPackage && info.uid % Recorder.PER_USER >= Recorder.FIRST_APP,
        )
    }

    private val packagesByUid = HashMap<Int, List<String>>()

    private fun packagesOf(uid: Int): List<String> {
        packagesByUid[uid]?.let { return it }
        // Apps come and go; start afresh once in a while instead of tracking that.
        if (packagesByUid.size > 600) {
            packagesByUid.clear()
            identities.clear()
        }
        return sys.packages(uid).also { if (it.isNotEmpty()) packagesByUid[uid] = it }
    }

    /**
     * The app a process works for. Mostly its uid, but web pages and the like run isolated under
     * throwaway uids; Android knows whose they are. The helper's own time counts as the launcher's.
     */
    private fun ownerOf(pid: Int, uid: Int, name: String): Int {
        if (name == Helper.PROCESS_NAME) return launcherUid
        val id = uid % Recorder.PER_USER
        if (id in SANDBOX_FIRST..SANDBOX_LAST) return uid - SANDBOX_FIRST + Recorder.FIRST_APP
        if (id < ISOLATED_FIRST) return uid
        val app = sys.runningApps().firstOrNull { it.pid == pid }?.pkgList?.firstOrNull() ?: return Recorder.SYSTEM
        return sys.app(app, uid / Recorder.PER_USER)?.uid ?: Recorder.SYSTEM
    }

    private fun states(): Map<Int, AppState> {
        val out = HashMap<Int, AppState>()
        for (info in sys.runningApps()) {
            val id = info.uid % Recorder.PER_USER
            if (id !in Recorder.FIRST_APP until ISOLATED_FIRST) continue
            val state = stateOf(sys.state(info), info.importance)
            val before = out[info.uid]
            if (before == null || RANK.indexOf(state) < RANK.indexOf(before)) out[info.uid] = state
        }
        return out
    }

    companion object {
        private const val STOP_LOOKS = 10
        private const val STOP_PAUSE_MS = 600L

        /** Android's uid ranges for sandboxed ad code and isolated processes. */
        private const val SANDBOX_FIRST = 20_000
        private const val SANDBOX_LAST = 29_999
        private const val ISOLATED_FIRST = 90_000

        private val RANK = listOf(AppState.ON_SCREEN, AppState.ACTIVE_SERVICE, AppState.ALWAYS_ON, AppState.BACKGROUND, AppState.RESTING)

        /** [process]: ActivityManager.PROCESS_STATE_…, -1 if Android wouldn't say; then [importance] has to do. */
        fun stateOf(process: Int, importance: Int): AppState = when (process) {
            0, 1 -> AppState.ALWAYS_ON
            2 -> AppState.ON_SCREEN
            4 -> AppState.ACTIVE_SERVICE
            3, in 5..13 -> AppState.BACKGROUND
            in 14..19 -> AppState.RESTING
            else -> when {
                importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND -> AppState.ON_SCREEN
                importance == ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND_SERVICE -> AppState.ACTIVE_SERVICE
                importance >= ActivityManager.RunningAppProcessInfo.IMPORTANCE_CACHED -> AppState.RESTING
                else -> AppState.BACKGROUND
            }
        }
    }
}
