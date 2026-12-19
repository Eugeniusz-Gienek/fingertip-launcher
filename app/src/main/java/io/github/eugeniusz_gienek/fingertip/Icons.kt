package io.github.eugeniusz_gienek.fingertip

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import java.io.ByteArrayOutputStream
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Where an icon is shown; the bottom bar has its own colour/monochrome switch. */
enum class Place { HOME, LIST, DOCK }

object Icons {
    /** Per-app choices. FOLLOW = like the other apps (the global switch for that place). */
    const val FOLLOW = "follow"
    const val ORIGINAL = "original"
    const val MONO = "mono"
    const val CUSTOM = "custom"
    const val CUSTOM_MONO = "custom_mono"
    val CHOICES = listOf(FOLLOW, ORIGINAL, MONO, CUSTOM, CUSTOM_MONO)

    fun isMono(version: String) = version == MONO || version == CUSTOM_MONO

    /** Your own image, scaled down to at most 256 px and stored as PNG. Null if it can't be read. */
    fun importImage(resolver: ContentResolver, uri: Uri): ByteArray? =
        try {
            val bmp = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val w = info.size.width
                val h = info.size.height
                val scale = min(1f, 256f / max(w, h))
                decoder.setTargetSize(max(1, (w * scale).roundToInt()), max(1, (h * scale).roundToInt()))
            }
            ByteArrayOutputStream().use { out ->
                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
        } catch (e: Exception) {
            null
        }
}

/**
 * Renders icons on a background thread and keeps recent ones in memory.
 * Rendering is per size and colour, so a cached bitmap can be shown as is.
 */
class IconLoader(private val context: Context, private val store: Store) {

    class Request(val app: AppEntry, val version: String, val sizePx: Int, val color: Int, val shadow: Int, stamp: Long) {
        val key = buildString {
            append(app.key).append('|').append(version).append('|').append(sizePx)
            if (Icons.isMono(version)) append('|').append(color).append('|').append(shadow)
            if (stamp != 0L) append('|').append(stamp)
        }
    }

    private val worker: ExecutorService = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val waiting = HashMap<String, MutableList<(Bitmap?) -> Unit>>()
    private var generation = 0
    private val cache = object : LruCache<String, Bitmap>((Runtime.getRuntime().maxMemory() / 8).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }

    /** Which version to show for [app] at [place]: its own choice, else the global switch. */
    fun versionFor(app: AppEntry, place: Place): String {
        val global = if (if (place == Place.DOCK) store.dockMono else store.iconMono) Icons.MONO else Icons.ORIGINAL
        return when (val choice = store.iconChoice[app.key]) {
            Icons.ORIGINAL, Icons.MONO -> choice
            Icons.CUSTOM -> if (store.hasCustomIcon(app.key)) choice else global
            Icons.CUSTOM_MONO -> if (store.hasCustomIcon(app.key)) choice else Icons.MONO
            else -> global
        }
    }

    fun request(app: AppEntry, version: String, sizePx: Int, color: Int, shadow: Int): Request {
        // An app update moves its APK to a new folder, so the path tells us the icon may have changed.
        val stamp = if (version == Icons.CUSTOM || version == Icons.CUSTOM_MONO) {
            store.customIconFile(app.key).lastModified()
        } else {
            (app.info?.applicationInfo?.sourceDir?.hashCode() ?: 0).toLong()
        }
        return Request(app, version, sizePx, color, shadow, stamp)
    }

    fun cached(req: Request): Bitmap? = cache.get(req.key)

    /** Calls [done] on the main thread; null when there's nothing to show (e.g. no usable image). */
    fun load(req: Request, done: (Bitmap?) -> Unit) {
        cache.get(req.key)?.let {
            done(it)
            return
        }
        waiting[req.key]?.let {
            it += done
            return
        }
        waiting[req.key] = mutableListOf(done)
        val gen = generation
        try {
            worker.execute {
                val bmp = try {
                    render(req)
                } catch (e: Throwable) { // a broken icon (or out of memory) must not take the launcher down
                    null
                }
                main.post {
                    if (gen == generation && bmp != null) cache.put(req.key, bmp)
                    waiting.remove(req.key)?.forEach { it(bmp) }
                }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            waiting.remove(req.key)
        }
    }

    /** Forget everything rendered so far (apps changed, a custom image changed...). */
    fun clear() {
        generation++
        cache.evictAll()
    }

    fun shutdown() {
        worker.shutdownNow()
    }

    private fun render(req: Request): Bitmap? {
        val d = when (req.version) {
            Icons.CUSTOM, Icons.CUSTOM_MONO -> customDrawable(req.app) ?: appDrawable(req.app)
            else -> appDrawable(req.app)
        } ?: return null
        return if (Icons.isMono(req.version)) {
            IconArt.mono(d, req.sizePx, req.color, req.shadow) ?: IconArt.original(d, req.sizePx)
        } else {
            IconArt.original(d, req.sizePx)
        }
    }

    private fun appDrawable(app: AppEntry): Drawable? {
        app.action?.let { return it.icon(context) }
        val density = context.resources.displayMetrics.densityDpi
        return try {
            app.info?.getIcon(density) ?: context.packageManager.getActivityIcon(app.component)
        } catch (e: Exception) {
            context.packageManager.defaultActivityIcon
        }
    }

    private fun customDrawable(app: AppEntry): Drawable? {
        val f = store.customIconFile(app.key)
        if (!f.isFile) return null
        val bmp = BitmapFactory.decodeFile(f.path) ?: return null
        return BitmapDrawable(context.resources, bmp)
    }
}

/**
 * The drawing part, kept free of launcher state so it can be tested on its own.
 *
 * Monochrome: apps made for Android 13 themed icons ship a one-colour glyph, which is used as is.
 * For the rest a glyph is worked out from the normal icon:
 *  - adaptive icons: whatever in the foreground differs from the background layer underneath;
 *  - other images: the shape itself, or, if most of the shape is one flat "plate" colour
 *    (a coloured circle with a logo on it), whatever differs from that plate.
 * The glyph is trimmed and scaled to fill the icon square, so all icons look the same size,
 * then painted in the icon colour with a soft shadow like the text has.
 */
object IconArt {

    fun original(d: Drawable, size: Int): Bitmap {
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        if (d is AdaptiveIconDrawable) {
            d.setBounds(0, 0, size, size)
        } else {
            d.bounds = fit(d, size)
        }
        d.draw(c)
        return out
    }

    /** Null if no glyph could be found (the caller then shows the original). */
    fun mono(d: Drawable, size: Int, color: Int, shadow: Int): Bitmap? {
        val w = (size * 2).coerceIn(96, 384)
        val alpha: FloatArray = if (d is AdaptiveIconDrawable) {
            val themed = d.monochrome
            if (themed != null) {
                val px = pixels(layer(themed, w), w)
                FloatArray(px.size) { Color.alpha(px[it]) / 255f }
            } else {
                val bg = d.background?.let { layer(it, w) }
                val all = Bitmap.createBitmap(w, w, Bitmap.Config.ARGB_8888)
                val c = Canvas(all)
                d.background?.let { drawLayer(c, it, w) }
                d.foreground?.let { drawLayer(c, it, w) }
                glyph(pixels(all, w), bg?.let { pixels(it, w) })
            }
        } else {
            val bmp = Bitmap.createBitmap(w, w, Bitmap.Config.ARGB_8888)
            d.bounds = fit(d, w)
            d.draw(Canvas(bmp))
            glyph(pixels(bmp, w), null)
        }
        return paint(alpha, w, size, color, shadow)
    }

    /** Per-pixel glyph strength 0..1. [bg]: the background layer under each pixel, if known. */
    fun glyph(colors: IntArray, bg: IntArray?): FloatArray {
        val n = colors.size
        val a = FloatArray(n)
        for (i in 0 until n) {
            val c = colors[i]
            val alpha = Color.alpha(c) / 255f
            a[i] = if (bg != null && Color.alpha(bg[i]) > 127) alpha * ramp(dist(c, bg[i])) else alpha
        }
        val coverage = a.average()
        if (coverage > 0.45) {
            // Mostly solid: look for a flat plate colour and keep what's drawn on it.
            plate(colors, a)?.let { plate ->
                val b = FloatArray(n) { a[it] * ramp(dist(colors[it], plate)) }
                if (b.average() > 0.01) return b
            }
            if (coverage > 0.9) return byLuminance(colors, a)
        }
        return a
    }

    /** The colour most of the shape is painted in, if there is a clear one. */
    fun plate(colors: IntArray, weight: FloatArray): Int? {
        val counts = IntArray(512)
        var total = 0
        for (i in colors.indices) {
            if (weight[i] < 0.5f) continue
            val c = colors[i]
            counts[(Color.red(c) shr 5 shl 6) or (Color.green(c) shr 5 shl 3) or (Color.blue(c) shr 5)]++
            total++
        }
        if (total == 0) return null
        val bucket = counts.indices.maxBy { counts[it] }
        var r = 0L
        var g = 0L
        var b = 0L
        var k = 0
        for (i in colors.indices) {
            if (weight[i] < 0.5f) continue
            val c = colors[i]
            if ((Color.red(c) shr 5 shl 6) or (Color.green(c) shr 5 shl 3) or (Color.blue(c) shr 5) == bucket) {
                r += Color.red(c)
                g += Color.green(c)
                b += Color.blue(c)
                k++
            }
        }
        val mean = Color.rgb((r / k).toInt(), (g / k).toInt(), (b / k).toInt())
        // Bucket edges split similar colours, so count everything close to the mean.
        var close = 0
        for (i in colors.indices) if (weight[i] >= 0.5f && dist(colors[i], mean) < 0.12f) close++
        return if (close >= total * 0.35f) mean else null
    }

    /** Photos and other busy images: the parts that are darker (or lighter) than most of the picture. */
    private fun byLuminance(colors: IntArray, a: FloatArray): FloatArray {
        val lum = FloatArray(colors.size) { lum(colors[it]) }
        var sum = 0.0
        var w = 0.0
        for (i in lum.indices) {
            sum += lum[i] * a[i]
            w += a[i]
        }
        val darkOnLight = w > 0 && sum / w > 0.5
        val b = FloatArray(colors.size) { a[it] * if (darkOnLight) 1f - lum[it] else lum[it] }
        val peak = b.maxOrNull() ?: 0f
        if (peak > 0f) for (i in b.indices) b[i] = (b[i] / peak).coerceIn(0f, 1f)
        return b
    }

    /** Trims the glyph, scales it into the icon square and paints it. */
    private fun paint(alpha: FloatArray, w: Int, size: Int, color: Int, shadow: Int): Bitmap? {
        var minX = w
        var minY = w
        var maxX = -1
        var maxY = -1
        for (y in 0 until w) for (x in 0 until w) {
            if (alpha[y * w + x] > 0.12f) {
                if (x < minX) minX = x
                if (x > maxX) maxX = x
                if (y < minY) minY = y
                if (y > maxY) maxY = y
            }
        }
        if (maxX < 0) return null
        val bw = maxX - minX + 1
        val bh = maxY - minY + 1
        val rgb = color and 0x00FFFFFF
        val colorAlpha = Color.alpha(color) / 255f
        val px = IntArray(bw * bh)
        for (y in 0 until bh) for (x in 0 until bw) {
            val a = (alpha[(y + minY) * w + x + minX] * colorAlpha * 255f).roundToInt().coerceIn(0, 255)
            px[y * bw + x] = (a shl 24) or rgb
        }
        val glyph = Bitmap.createBitmap(px, bw, bh, Bitmap.Config.ARGB_8888)

        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val pad = size * 0.08f
        val scale = min((size - 2 * pad) / bw, (size - 2 * pad) / bh)
        val dw = bw * scale
        val dh = bh * scale
        val dst = RectF((size - dw) / 2f, (size - dh) / 2f, (size + dw) / 2f, (size + dh) / 2f)
        if (Color.alpha(shadow) != 0) {
            try {
                val radius = max(1f, size / 24f)
                val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                    this.color = shadow
                    maskFilter = BlurMaskFilter(radius, BlurMaskFilter.Blur.NORMAL)
                }
                val dy = size / 48f
                val shadowDst = RectF(dst.left, dst.top + dy, dst.right, dst.bottom + dy)
                canvas.drawBitmap(glyph.extractAlpha(), null, shadowDst, shadowPaint)
            } catch (e: RuntimeException) {
                // no shadow then
            }
        }
        canvas.drawBitmap(glyph, null, dst, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        return out
    }

    /** Adaptive icon layers are 108 units with the visible 72 in the middle: draw so [w] covers the visible part. */
    private fun drawLayer(c: Canvas, layer: Drawable, w: Int) {
        layer.setBounds(-w / 4, -w / 4, w + w / 4, w + w / 4)
        layer.draw(c)
    }

    private fun layer(layer: Drawable, w: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, w, Bitmap.Config.ARGB_8888)
        drawLayer(Canvas(bmp), layer, w)
        return bmp
    }

    private fun pixels(bmp: Bitmap, w: Int): IntArray {
        val px = IntArray(w * w)
        bmp.getPixels(px, 0, w, 0, 0, w, w)
        return px
    }

    /** Keeps the drawable's aspect ratio inside a square. */
    private fun fit(d: Drawable, size: Int): android.graphics.Rect {
        val iw = d.intrinsicWidth
        val ih = d.intrinsicHeight
        if (iw <= 0 || ih <= 0) return android.graphics.Rect(0, 0, size, size)
        val s = min(size.toFloat() / iw, size.toFloat() / ih)
        val w = (iw * s).roundToInt()
        val h = (ih * s).roundToInt()
        val l = (size - w) / 2
        val t = (size - h) / 2
        return android.graphics.Rect(l, t, l + w, t + h)
    }

    /** 0..1, how different two colours look (alpha ignored). */
    fun dist(a: Int, b: Int): Float {
        val dr = (Color.red(a) - Color.red(b)) / 255f
        val dg = (Color.green(a) - Color.green(b)) / 255f
        val db = (Color.blue(a) - Color.blue(b)) / 255f
        return sqrt((dr * dr + dg * dg + db * db) / 3f)
    }

    private fun lum(c: Int): Float = (0.2126f * Color.red(c) + 0.7152f * Color.green(c) + 0.0722f * Color.blue(c)) / 255f

    /** Smooth step from "same colour" (0) to "clearly different" (1). */
    private fun ramp(d: Float): Float {
        val t = ((d - 0.08f) / (0.26f - 0.08f)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }
}
