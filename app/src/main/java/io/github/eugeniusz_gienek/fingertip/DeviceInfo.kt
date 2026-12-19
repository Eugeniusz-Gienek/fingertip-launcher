package io.github.eugeniusz_gienek.fingertip

import android.app.ActivityManager
import android.app.usage.StorageStatsManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.icu.text.MeasureFormat
import android.icu.text.NumberFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.Settings
import android.text.format.Formatter
import android.util.DisplayMetrics
import android.view.Display
import java.io.File
import java.text.DateFormat
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * "About this device", CPU-Z style: everything here comes from public APIs, readable files and
 * the phone's own system properties, so no permission is needed. Call [collect] off the main
 * thread (the first call runs getprop and a tiny OpenGL query).
 */
class DeviceInfo(private val context: Context) {

    class Row(val label: String, val value: String)
    class Section(val title: String, val rows: List<Row>)

    private val locale: Locale get() = context.resources.configuration.locales[0] ?: Locale.getDefault()
    private val cores = Runtime.getRuntime().availableProcessors()
    private val props: Map<String, String> by lazy { readProps() }
    private val gpu: String? by lazy { queryGpu() }
    private val maxKhz: List<Long?> by lazy { (0 until cores).map { readKhz("cpu$it/cpufreq/cpuinfo_max_freq") } }

    fun collect(): List<Section> =
        listOf(device(), system(), processor(), memory(), display(), battery()).filter { it.rows.isNotEmpty() }

    /** Plain text of everything, for the clipboard. */
    fun asText(sections: List<Section>): String =
        sections.joinToString("\n\n") { s -> s.title + "\n" + s.rows.joinToString("\n") { "${it.label}: ${it.value}" } }

    // ---------------------------------------------------------------- sections

    private fun device(): Section {
        val brand = Build.MANUFACTURER.replaceFirstChar { it.titlecase(locale) }
        val name = friendlyName(props, brand, Build.MODEL)
        val deviceName = try {
            Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)
        } catch (e: RuntimeException) {
            null
        }
        val hardware = if (Build.BOARD.equals(Build.HARDWARE, ignoreCase = true)) Build.BOARD else "${Build.BOARD} (${Build.HARDWARE})"
        return section(
            R.string.di_sec_device,
            R.string.di_name to name,
            R.string.di_model to Build.MODEL,
            // Only when it says something the name doesn't (you can rename the phone in Settings).
            R.string.di_device_name to deviceName?.takeIf { !name.contains(it, ignoreCase = true) },
            R.string.di_codename to Build.DEVICE,
            R.string.di_hardware to hardware,
        )
    }

    private fun system(): Section {
        val patch = try {
            DateFormat.getDateInstance(DateFormat.MEDIUM, locale)
                .format(SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).parse(Build.VERSION.SECURITY_PATCH)!!)
        } catch (e: Exception) {
            Build.VERSION.SECURITY_PATCH
        }
        return section(
            R.string.di_sec_system,
            R.string.di_android to "${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            R.string.di_patch to patch,
            R.string.di_build to Build.DISPLAY,
            R.string.di_kernel to System.getProperty("os.version"),
            R.string.di_uptime to duration(SystemClock.elapsedRealtime()),
        )
    }

    private fun processor(): Section {
        // Cores grouped by top speed, fastest first: "8 (1 × 3.19 GHz + 4 × 2.80 GHz + 3 × 2.02 GHz)".
        val clusters = maxKhz.filterNotNull().groupingBy { it }.eachCount().entries
            .sortedByDescending { it.key }
            .joinToString(" + ") { "${it.value} × ${measure(it.key / 1e6, MeasureUnit.GIGAHERTZ, 2)}" }
        val now = (0 until cores).map { readKhz("cpu$it/cpufreq/scaling_cur_freq") }
        val number = NumberFormat.getInstance(locale).apply {
            minimumFractionDigits = 2
            maximumFractionDigits = 2
        }
        val speed = if (now.all { it == null }) null else now.joinToString(" · ") { it?.let { k -> number.format(k / 1e6) } ?: "–" } + " GHz"
        val coreText = if (clusters.isEmpty()) "$cores" else "$cores ($clusters)"
        return section(
            R.string.di_sec_cpu,
            R.string.di_chip to chipName(Build.SOC_MANUFACTURER, Build.SOC_MODEL),
            R.string.di_cores to coreText,
            R.string.di_speed to speed,
            R.string.di_arch to Build.SUPPORTED_ABIS.joinToString(", "),
            R.string.di_gpu to gpu,
        )
    }

    private fun memory(): Section {
        val mem = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java)?.getMemoryInfo(mem)
        val ram = if (mem.totalMem > 0) context.getString(R.string.di_free_of, size(mem.availMem), size(mem.totalMem)) else null
        val storage = try {
            // The "marketing" total (e.g. 256 GB), like the system's own storage screen shows.
            val stats = context.getSystemService(StorageStatsManager::class.java)!!
            context.getString(
                R.string.di_free_of,
                size(stats.getFreeBytes(StorageManager.UUID_DEFAULT)),
                size(stats.getTotalBytes(StorageManager.UUID_DEFAULT)),
            )
        } catch (e: Exception) {
            try {
                val fs = StatFs(Environment.getDataDirectory().path)
                context.getString(R.string.di_free_of, size(fs.availableBytes), size(fs.totalBytes))
            } catch (e: Exception) {
                null
            }
        }
        return section(R.string.di_sec_memory, R.string.di_ram to ram, R.string.di_storage to storage)
    }

    private fun display(): Section {
        val d = try {
            context.getSystemService(DisplayManager::class.java)?.getDisplay(Display.DEFAULT_DISPLAY)
        } catch (e: RuntimeException) {
            null
        } ?: return section(R.string.di_sec_display)
        val mode = d.mode
        val rates = d.supportedModes
            .filter { it.physicalWidth == mode.physicalWidth && it.physicalHeight == mode.physicalHeight }
            .map { it.refreshRate.roundToInt() }.distinct().sorted()
        val refresh = measure(d.refreshRate.roundToInt(), MeasureUnit.HERTZ, 0) +
            if (rates.size > 1) " (" + rates.joinToString(" · ") + ")" else ""
        val metrics = DisplayMetrics()
        @Suppress("DEPRECATION")
        d.getRealMetrics(metrics)
        val inches = if (metrics.xdpi > 0 && metrics.ydpi > 0) {
            sqrt((metrics.widthPixels / metrics.xdpi).pow(2) + (metrics.heightPixels / metrics.ydpi).pow(2)).toDouble()
        } else {
            0.0
        }
        val size = if (inches > 1) {
            "≈ " + measure(inches, MeasureUnit.INCH, 1) + " · " + measure(inches * 2.54, MeasureUnit.CENTIMETER, 1)
        } else {
            null
        }
        return section(
            R.string.di_sec_display,
            R.string.di_resolution to "${mode.physicalWidth} × ${mode.physicalHeight}",
            R.string.di_refresh to refresh,
            R.string.di_density to "${context.resources.displayMetrics.densityDpi} dpi",
            R.string.di_size to size,
        )
    }

    private fun battery(): Section {
        val b = try {
            context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        } catch (e: RuntimeException) {
            null
        } ?: return section(R.string.di_sec_battery)
        val level = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = b.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val charge = if (level >= 0 && scale > 0) NumberFormat.getPercentInstance(locale).format(level.toDouble() / scale) else null
        val status = when (b.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
            BatteryManager.BATTERY_STATUS_CHARGING -> R.string.di_st_charging
            BatteryManager.BATTERY_STATUS_DISCHARGING -> R.string.di_st_discharging
            BatteryManager.BATTERY_STATUS_FULL -> R.string.di_st_full
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> R.string.di_st_not_charging
            else -> null
        }
        val health = when (b.getIntExtra(BatteryManager.EXTRA_HEALTH, -1)) {
            BatteryManager.BATTERY_HEALTH_GOOD -> R.string.di_h_good
            BatteryManager.BATTERY_HEALTH_OVERHEAT -> R.string.di_h_overheat
            BatteryManager.BATTERY_HEALTH_DEAD -> R.string.di_h_dead
            BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> R.string.di_h_over_voltage
            BatteryManager.BATTERY_HEALTH_COLD -> R.string.di_h_cold
            else -> null
        }
        val temperature = b.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
            .takeIf { it != Int.MIN_VALUE }?.let { measure(it / 10.0, MeasureUnit.CELSIUS, 1) }
        val voltage = b.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)
            .takeIf { it > 0 }?.let { measure(it / 1000.0, MeasureUnit.VOLT, 2) }
        val cycles = b.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1).takeIf { it >= 0 }?.toString()
        return section(
            R.string.di_sec_battery,
            R.string.di_level to charge,
            R.string.di_status to status?.let { context.getString(it) },
            R.string.di_health to health?.let { context.getString(it) },
            R.string.di_temperature to temperature,
            R.string.di_voltage to voltage,
            R.string.di_technology to b.getStringExtra(BatteryManager.EXTRA_TECHNOLOGY),
            R.string.di_cycles to cycles,
        )
    }

    // ---------------------------------------------------------------- helpers

    private fun section(titleRes: Int, vararg rows: Pair<Int, String?>) = Section(
        context.getString(titleRes),
        rows.mapNotNull { (label, value) ->
            value?.trim()?.takeIf { it.isNotEmpty() && it != Build.UNKNOWN }?.let { Row(context.getString(label), it) }
        },
    )

    private fun size(bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

    private fun measure(value: Number, unit: MeasureUnit, decimals: Int): String {
        val number = NumberFormat.getInstance(locale).apply {
            minimumFractionDigits = decimals
            maximumFractionDigits = decimals
        }
        return MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT, number).format(Measure(value, unit))
    }

    /** "3 days, 4 hr, 12 min" in the phone's language. */
    private fun duration(ms: Long): String {
        val minutes = ms / 60_000
        val days = minutes / 1440
        val hours = (minutes % 1440) / 60
        val parts = buildList {
            if (days > 0) add(Measure(days, MeasureUnit.DAY))
            if (days > 0 || hours > 0) add(Measure(hours, MeasureUnit.HOUR))
            add(Measure(minutes % 60, MeasureUnit.MINUTE))
        }
        return MeasureFormat.getInstance(locale, MeasureFormat.FormatWidth.SHORT).formatMeasures(*parts.toTypedArray())
    }

    private fun readKhz(path: String): Long? =
        try {
            File("/sys/devices/system/cpu/$path").readText().trim().toLongOrNull()?.takeIf { it > 0 }
        } catch (e: Exception) {
            null // some phones don't let apps read these
        }

    /** All system properties the phone lets apps read (`getprop` prints "[key]: [value]" lines). */
    private fun readProps(): Map<String, String> =
        try {
            val process = ProcessBuilder("/system/bin/getprop").redirectErrorStream(true).start()
            val text = process.inputStream.bufferedReader().use { it.readText() }
            process.waitFor(2, TimeUnit.SECONDS)
            process.destroy()
            val line = Regex("""^\[(.+?)]: \[(.*)]$""")
            text.lineSequence().mapNotNull { l -> line.find(l)?.let { it.groupValues[1] to it.groupValues[2] } }.toMap()
        } catch (e: Exception) {
            emptyMap()
        }

    /**
     * GPU name, via a throwaway 1×1 OpenGL ES context. The shared EGL display is deliberately not
     * terminated afterwards: the launcher's own drawing uses it too.
     */
    private fun queryGpu(): String? {
        try {
            val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            if (display == null || display == EGL14.EGL_NO_DISPLAY) return null
            val version = IntArray(2)
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return null
            val attribs = intArrayOf(
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
                EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT,
                EGL14.EGL_NONE,
            )
            val configs = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            if (!EGL14.eglChooseConfig(display, attribs, 0, configs, 0, 1, count, 0) || count[0] == 0) return null
            val config = configs[0] ?: return null
            val ctx = EGL14.eglCreateContext(
                display, config, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
            )
            val surface = EGL14.eglCreatePbufferSurface(display, config, intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            try {
                if (!EGL14.eglMakeCurrent(display, surface, surface, ctx)) return null
                val renderer = GLES20.glGetString(GLES20.GL_RENDERER)
                val vendor = GLES20.glGetString(GLES20.GL_VENDOR)
                return when {
                    renderer.isNullOrBlank() -> null
                    vendor.isNullOrBlank() || renderer.contains(vendor, ignoreCase = true) -> renderer
                    else -> "$vendor $renderer"
                }
            } finally {
                EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                EGL14.eglDestroySurface(display, surface)
                EGL14.eglDestroyContext(display, ctx)
            }
        } catch (t: Throwable) { // no GPU access (e.g. in the test simulator)
            return null
        }
    }

    companion object {
        /** Codes phones report as their chip model, with the names people know them by. */
        private val CHIPS = mapOf(
            "SM8150" to "Snapdragon 855", "SM8250" to "Snapdragon 865", "SM8350" to "Snapdragon 888",
            "SM8450" to "Snapdragon 8 Gen 1", "SM8475" to "Snapdragon 8+ Gen 1", "SM8550" to "Snapdragon 8 Gen 2",
            "SM8650" to "Snapdragon 8 Gen 3", "SM8635" to "Snapdragon 8s Gen 3", "SM8750" to "Snapdragon 8 Elite",
            "SM7325" to "Snapdragon 778G", "SM7450" to "Snapdragon 7 Gen 1", "SM7475" to "Snapdragon 7+ Gen 2",
            "SM7550" to "Snapdragon 7 Gen 3", "SM7125" to "Snapdragon 720G", "SM6375" to "Snapdragon 695",
            "SM6225" to "Snapdragon 680", "SM6115" to "Snapdragon 662", "SM4350" to "Snapdragon 480",
            "MT6893" to "Dimensity 1200", "MT6983" to "Dimensity 9000", "MT6985" to "Dimensity 9200",
            "MT6989" to "Dimensity 9300", "MT6991" to "Dimensity 9400",
        )

        /** System properties where makers keep the name the phone is sold under. */
        private val MARKETING_NAME_PROPS = listOf(
            "ro.product.marketname", "ro.product.vendor.marketname", "ro.product.odm.marketname",
            "ro.product.system.marketname", "ro.config.marketing_name", "ro.semc.product.name",
            "ro.vendor.oplus.market.name", "ro.oppo.market.name", "ro.vivo.market.name",
        )

        /** "Sony Xperia 1 V" when the phone says what it's sold as; otherwise brand + model. */
        fun friendlyName(props: Map<String, String>, brand: String, model: String): String {
            val marketing = MARKETING_NAME_PROPS.firstNotNullOfOrNull { key ->
                props[key]?.trim()?.takeIf { it.isNotEmpty() && !it.equals(model, ignoreCase = true) }
            }
            val name = marketing ?: model
            return if (name.startsWith(brand, ignoreCase = true)) name else "$brand $name"
        }

        /** "Qualcomm Snapdragon 8 Gen 2 (SM8550)". */
        fun chipName(maker: String, model: String): String? {
            if (model.isBlank() || model == Build.UNKNOWN) return null
            val brand = when (maker.uppercase(Locale.ROOT)) {
                "QTI", "QUALCOMM" -> "Qualcomm"
                "MEDIATEK", "MTK" -> "MediaTek"
                "GOOGLE" -> "Google"
                "SAMSUNG" -> "Samsung"
                "", Build.UNKNOWN.uppercase(Locale.ROOT) -> ""
                else -> maker
            }
            val known = CHIPS[model.uppercase(Locale.ROOT)]
            return (if (known != null) "$brand $known ($model)" else "$brand $model").trim()
        }
    }
}
