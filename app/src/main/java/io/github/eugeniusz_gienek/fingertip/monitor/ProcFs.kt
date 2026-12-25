package io.github.eugeniusz_gienek.fingertip.monitor

import java.io.File
import java.io.FileInputStream
import java.io.IOException

/**
 * The few things we read from /proc, with as little work and garbage as possible: the meter
 * shouldn't be what heats the phone. Not thread-safe (one shared buffer), used from one lock.
 *
 * An ordinary app only sees itself here; the helper runs as "shell", which sees everyone.
 */
internal class ProcFs(private val root: File = File("/proc")) {

    /** [ticks]: CPU time used so far, user + system. [start]: when it started, tells a reused pid apart. */
    class Stat(val ticks: Long, val start: Long, val kernel: Boolean)

    /** [busy] and [idle] of all cores together, in ticks. */
    class Cpu(val busy: Long, val idle: Long)

    /** Kilobytes. [own]: memory only this process has (not shared libraries and files). */
    class Memory(val own: Long, val swap: Long)

    class MemInfo(val total: Long, val available: Long, val swapTotal: Long, val swapFree: Long)

    private val buf = ByteArray(4096)

    fun pids(): List<Int> = root.list()?.mapNotNull { if (it[0] in '0'..'9') it.toIntOrNull() else null } ?: emptyList()

    fun cpu(): Cpu? {
        val n = read(File(root, "stat"))
        if (n <= 0) return null
        // cpu  user nice system idle iowait irq softirq steal guest guest_nice (guest is in user already)
        val v = String(buf, 0, n, Charsets.US_ASCII).substringBefore('\n').split(' ').filter { it.isNotEmpty() }.drop(1).mapNotNull { it.toLongOrNull() }
        if (v.size < 7) return null
        return Cpu(busy = v[0] + v[1] + v[2] + v[5] + v[6] + (v.getOrNull(7) ?: 0), idle = v[3] + v[4])
    }

    fun stat(pid: Int): Stat? {
        val n = read(File(root, "$pid/stat"))
        if (n <= 0) return null
        // The name in brackets can hold spaces and brackets itself, so count from the last ")".
        var i = n - 1
        while (i >= 0 && buf[i] != ')'.code.toByte()) i--
        if (i < 0) return null
        i += 2
        var field = 3
        var flags = 0L
        var ticks = 0L
        while (i < n) {
            var value = 0L
            while (i < n && buf[i] != ' '.code.toByte() && buf[i] != '\n'.code.toByte()) {
                val d = buf[i] - '0'.code.toByte()
                if (d in 0..9) value = value * 10 + d
                i++
            }
            i++
            when (field) {
                9 -> flags = value
                14, 15 -> ticks += value
                22 -> return Stat(ticks, value, flags and PF_KTHREAD != 0L)
            }
            field++
        }
        return null
    }

    fun uid(pid: Int): Int? = statusLong(pid, "Uid:")?.toInt()

    /** The command line's first word (an Android app's process name), or the short name in [brackets]. */
    fun name(pid: Int): String {
        val n = read(File(root, "$pid/cmdline"))
        if (n > 0) {
            var end = 0
            while (end < n && buf[end] != 0.toByte()) end++
            val s = String(buf, 0, end).trim()
            if (s.isNotEmpty()) return s
        }
        val c = read(File(root, "$pid/comm"))
        return if (c > 0) "[" + String(buf, 0, c).trim() + "]" else ""
    }

    fun memory(pid: Int): Memory? {
        val n = read(File(root, "$pid/status"))
        if (n <= 0) return null
        val own = number(n, "RssAnon:") ?: return null
        return Memory(own, number(n, "VmSwap:") ?: 0)
    }

    fun memInfo(): MemInfo? {
        val n = read(File(root, "meminfo"))
        if (n <= 0) return null
        return MemInfo(
            total = number(n, "MemTotal:") ?: return null,
            available = number(n, "MemAvailable:") ?: return null,
            swapTotal = number(n, "SwapTotal:") ?: 0,
            swapFree = number(n, "SwapFree:") ?: 0,
        )
    }

    private fun statusLong(pid: Int, key: String): Long? {
        val n = read(File(root, "$pid/status"))
        return if (n > 0) number(n, key) else null
    }

    /** The first number after [key] at the start of a line in the buffer. */
    private fun number(n: Int, key: String): Long? {
        var i = 0
        while (i < n) {
            if (i + key.length <= n && key.indices.all { buf[i + it] == key[it].code.toByte() }) {
                i += key.length
                while (i < n && (buf[i] == ' '.code.toByte() || buf[i] == '\t'.code.toByte())) i++
                var value = 0L
                var digits = 0
                while (i < n && buf[i] in '0'.code.toByte()..'9'.code.toByte()) {
                    value = value * 10 + (buf[i] - '0'.code.toByte())
                    digits++
                    i++
                }
                return if (digits > 0) value else null
            }
            while (i < n && buf[i] != '\n'.code.toByte()) i++
            i++
        }
        return null
    }

    /** Fills [buf] with the start of the file; -1 if it's gone (processes come and go). */
    private fun read(file: File): Int = try {
        FileInputStream(file).use { input ->
            var n = 0
            while (n < buf.size) {
                val r = input.read(buf, n, buf.size - n)
                if (r <= 0) break
                n += r
            }
            n
        }
    } catch (e: IOException) {
        -1
    }

    private companion object {
        const val PF_KTHREAD = 0x00200000L
    }
}
