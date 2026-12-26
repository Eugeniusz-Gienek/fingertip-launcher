package io.github.eugeniusz_gienek.fingertip.monitor

import android.os.Parcel

/** What the launcher and the helper say to each other (over a plain Binder). */
internal object Protocol {
    /** Raise this when anything below changes: a helper of another version gets replaced. */
    const val VERSION = 6
    const val DESCRIPTOR = "io.github.eugeniusz_gienek.fingertip.monitor.Helper"

    const val SNAPSHOT = 1
    const val SERVICES = 2
    const val PROCESSES = 3
    const val STOP = 4
    const val QUIT = 5

    /** A small [Snapshot] for the live notification: only the busiest apps, no memory per app. */
    const val LIVE = 6

    /** Android's own idea of the battery's health in %, 0 if it has none. */
    const val BATTERY_HEALTH = 7

    /** Lets the launcher see which app was on the screen when ("usage access"). */
    const val ALLOW_USAGE = 8

    /** An app's name, for those that Android hides from the launcher. */
    const val LABEL = 9

    /** For "Manage apps": everything that's installed, the names of some of them, and switching one on or off. */
    const val APPS = 10
    const val LABELS = 11
    const val SET_ENABLED = 12

    /** Who kept the phone awake, as a [Wakefulness]. */
    const val AWAKE = 13

    /** Provider calls from the helper to the launcher. */
    const val AUTHORITY_SUFFIX = ".monitor"
    const val CALL_ATTACH = "attach"
    const val CALL_STATUS = "status"
    const val KEY_BINDER = "binder"
    const val KEY_VERSION = "version"
    const val KEY_PID = "pid"

    const val STOPPED = 0
    const val CAME_BACK = 1
    const val REFUSED = 2

    /** How many apps get their own line of history (the graph shows the biggest few of them). */
    const val MAX_SERIES = 8
    const val LIVE_APPS = 3
}

/** What an app is doing, worked out from its most important process. */
internal enum class AppState { CLOSED, ON_SCREEN, ACTIVE_SERVICE, BACKGROUND, RESTING, ALWAYS_ON, SYSTEM }

/**
 * One app (or "the system"). CPU in % of the whole phone, memory in kilobytes. [packageName] is
 * null for the system. [ownLabel]: the app's name as the helper sees it; the launcher prefers its own.
 */
internal class AppUsage(
    val app: Int,
    val packageName: String?,
    val ownLabel: String,
    val cpuNow: Float,
    val cpuRecent: Float,
    val memory: Long,
    val swap: Long,
    val state: AppState,
    val processes: Int,
    val canStop: Boolean,
)

/** One app's CPU % for every slice of [Snapshot.sliceEnds]. */
internal class Series(val app: Int, val cpu: FloatArray)

internal class Snapshot(
    val cores: Int,
    val cpuNow: Float,
    val memoryTotal: Long,
    val memoryAvailable: Long,
    val swapTotal: Long,
    val swapFree: Long,
    val apps: List<AppUsage>,
    /** Milliseconds before "now" at which each slice began and ended, oldest first. */
    val sliceStarts: LongArray,
    val sliceEnds: LongArray,
    val total: FloatArray,
    val series: List<Series>,
    /** Battery °C at the end of each slice, NaN if unknown. */
    val temperature: FloatArray,
) {
    fun write(p: Parcel) {
        p.writeInt(cores)
        p.writeFloat(cpuNow)
        p.writeLong(memoryTotal)
        p.writeLong(memoryAvailable)
        p.writeLong(swapTotal)
        p.writeLong(swapFree)
        p.writeInt(apps.size)
        for (a in apps) {
            p.writeInt(a.app)
            p.writeString(a.packageName)
            p.writeString(a.ownLabel)
            p.writeFloat(a.cpuNow)
            p.writeFloat(a.cpuRecent)
            p.writeLong(a.memory)
            p.writeLong(a.swap)
            p.writeInt(a.state.ordinal)
            p.writeInt(a.processes)
            p.writeInt(if (a.canStop) 1 else 0)
        }
        p.writeLongArray(sliceStarts)
        p.writeLongArray(sliceEnds)
        p.writeFloatArray(total)
        p.writeInt(series.size)
        for (s in series) {
            p.writeInt(s.app)
            p.writeFloatArray(s.cpu)
        }
        p.writeFloatArray(temperature)
    }

    companion object {
        fun read(p: Parcel) = Snapshot(
            cores = p.readInt(),
            cpuNow = p.readFloat(),
            memoryTotal = p.readLong(),
            memoryAvailable = p.readLong(),
            swapTotal = p.readLong(),
            swapFree = p.readLong(),
            apps = List(p.readInt()) {
                AppUsage(
                    app = p.readInt(),
                    packageName = p.readString(),
                    ownLabel = p.readString() ?: "",
                    cpuNow = p.readFloat(),
                    cpuRecent = p.readFloat(),
                    memory = p.readLong(),
                    swap = p.readLong(),
                    state = AppState.entries.getOrElse(p.readInt()) { AppState.BACKGROUND },
                    processes = p.readInt(),
                    canStop = p.readInt() != 0,
                )
            },
            sliceStarts = p.createLongArray() ?: LongArray(0),
            sliceEnds = p.createLongArray() ?: LongArray(0),
            total = p.createFloatArray() ?: FloatArray(0),
            series = List(p.readInt()) { Series(p.readInt(), p.createFloatArray() ?: FloatArray(0)) },
            temperature = p.createFloatArray() ?: FloatArray(0),
        )
    }
}

/** A running service. [types]: ServiceInfo.FOREGROUND_SERVICE_TYPE_… bits, 0 if unknown. [forMs]: how long it's been up. */
internal class ServiceUsage(
    val app: Int,
    val packageName: String,
    val ownLabel: String,
    val name: String,
    val foreground: Boolean,
    val types: Int,
    val forMs: Long,
) {
    fun write(p: Parcel) {
        p.writeInt(app)
        p.writeString(packageName)
        p.writeString(ownLabel)
        p.writeString(name)
        p.writeInt(if (foreground) 1 else 0)
        p.writeInt(types)
        p.writeLong(forMs)
    }

    companion object {
        fun read(p: Parcel) = ServiceUsage(
            app = p.readInt(),
            packageName = p.readString() ?: "",
            ownLabel = p.readString() ?: "",
            name = p.readString() ?: "",
            foreground = p.readInt() != 0,
            types = p.readInt(),
            forMs = p.readLong(),
        )
    }
}

/**
 * One installed app, for "Manage apps". [installed]: false if it came with the phone, but was removed for
 * this user. [fixed]: switched off by Android itself, and only Android may switch it on. [code]: false for those
 * that only bring looks or settings for others. [opened]: when it was last on the screen, 0 if not in the last
 * year or unknown. [apk] and [icon] are for its picture.
 */
internal class InstalledApp(
    val packageName: String,
    val uid: Int,
    val system: Boolean,
    val installed: Boolean,
    val enabled: Boolean,
    val fixed: Boolean,
    val code: Boolean,
    val opened: Long,
    val apk: String,
    val icon: Int,
) {
    fun write(p: Parcel) {
        p.writeString(packageName)
        p.writeInt(uid)
        p.writeInt((if (system) 1 else 0) or (if (installed) 2 else 0) or (if (enabled) 4 else 0) or (if (code) 8 else 0) or (if (fixed) 16 else 0))
        p.writeLong(opened)
        p.writeString(apk)
        p.writeInt(icon)
    }

    companion object {
        fun read(p: Parcel): InstalledApp {
            val packageName = p.readString() ?: ""
            val uid = p.readInt()
            val bits = p.readInt()
            return InstalledApp(
                packageName, uid, system = bits and 1 != 0, installed = bits and 2 != 0, enabled = bits and 4 != 0, fixed = bits and 16 != 0,
                code = bits and 8 != 0, opened = p.readLong(), apk = p.readString() ?: "", icon = p.readInt(),
            )
        }
    }
}

/** One process of an app, for the details page. */
internal class ProcessUsage(val pid: Int, val name: String, val cpuNow: Float, val cpuRecent: Float, val memory: Long, val swap: Long) {
    fun write(p: Parcel) {
        p.writeInt(pid)
        p.writeString(name)
        p.writeFloat(cpuNow)
        p.writeFloat(cpuRecent)
        p.writeLong(memory)
        p.writeLong(swap)
    }

    companion object {
        fun read(p: Parcel) = ProcessUsage(p.readInt(), p.readString() ?: "", p.readFloat(), p.readFloat(), p.readLong(), p.readLong())
    }
}
