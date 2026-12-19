package io.github.eugeniusz_gienek.fingertip

import android.app.WallpaperManager
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The wallpaper library: every picture set through the launcher (or added, or rescued) is kept
 * here as a copy, so the original never has to be found again.
 *
 * Files live in the app's private storage and are named after their content (SHA-1), so the same
 * picture added twice is stored once — adding it again just moves it to the top.
 */
internal class WallpaperLibrary(private val context: Context) {

    val dir: File = File(context.filesDir, "wallpapers")

    /** Newest first. */
    fun list(): List<File> =
        (dir.listFiles() ?: emptyArray())
            .filter { it.isFile && !it.name.startsWith(".") }
            .sortedWith(compareByDescending<File> { it.lastModified() }.thenBy { it.name })

    fun find(name: String): File? = name.takeIf { it.isNotEmpty() }?.let { File(dir, it) }?.takeIf { it.isFile }

    /** Copies [input] into the library. Returns null if it isn't a picture format we know. */
    fun add(input: InputStream): File? = addDetailed(input).file

    /** What [addDetailed] did: the file (or null), how many bytes came in, and their first bytes. */
    class Added(val file: File?, val bytes: Long, val head: ByteArray)

    fun addDetailed(input: InputStream): Added {
        dir.mkdirs()
        val tmp = File(dir, ".incoming-${System.nanoTime()}")
        val sha1 = MessageDigest.getInstance("SHA-1")
        try {
            DigestOutputStream(FileOutputStream(tmp), sha1).use { out -> input.copyTo(out) }
            val bytes = tmp.length()
            val buf = ByteArray(32)
            val read = tmp.inputStream().use { it.read(buf) }
            val head = buf.copyOf(read.coerceAtLeast(0))
            // First bytes first; then ask Android's decoder, which knows a few more formats.
            val ext = ImageFormats.extensionOf(head) ?: ImageFormats.extensionOfMime(mimeOf(tmp))
            if (ext == null) {
                tmp.delete()
                return Added(null, bytes, head)
            }
            val name = sha1.digest().joinToString("") { "%02x".format(it) } + "." + ext
            val target = File(dir, name)
            if (target.exists()) {
                tmp.delete()
            } else if (!tmp.renameTo(target)) {
                tmp.delete()
                return Added(null, bytes, head)
            }
            target.setLastModified(System.currentTimeMillis())
            return Added(target, bytes, head)
        } catch (e: IOException) {
            tmp.delete()
            return Added(null, 0, ByteArray(0))
        }
    }

    private fun mimeOf(file: File): String? = try {
        BitmapFactory.Options().apply { inJustDecodeBounds = true }
            .also { BitmapFactory.decodeFile(file.path, it) }
            .outMimeType
    } catch (e: Exception) {
        null
    }

    /** An edited picture: stored as a high-quality JPEG (wallpapers have no transparency); [lossless] keeps every pixel. */
    fun addBitmap(bitmap: Bitmap, lossless: Boolean = false): File? {
        val soft = if (bitmap.config == Bitmap.Config.HARDWARE) bitmap.copy(Bitmap.Config.ARGB_8888, false) else bitmap
        val bytes = ByteArrayOutputStream().also {
            if (lossless) soft.compress(Bitmap.CompressFormat.PNG, 100, it) else soft.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it)
        }
        return add(ByteArrayInputStream(bytes.toByteArray()))
    }

    fun remove(file: File): Boolean = file.delete()

    /**
     * Saves a copy to Pictures/[folder] through MediaStore. An app may always add its own
     * pictures there, so this needs no storage permission.
     */
    fun export(file: File, folder: String): Boolean {
        val resolver = context.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, exportName(file))
            put(MediaStore.Images.Media.MIME_TYPE, ImageFormats.mimeOf(file.extension))
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/" + folder)
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = try {
            resolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
        } catch (e: RuntimeException) {
            null
        } ?: return false
        return try {
            resolver.openOutputStream(uri)!!.use { out -> file.inputStream().use { it.copyTo(out) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            true
        } catch (e: Exception) {
            try {
                resolver.delete(uri, null, null)
            } catch (ignored: RuntimeException) {
            }
            false
        }
    }

    private fun exportName(file: File): String {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(file.lastModified()))
        return "wallpaper-$stamp-${file.nameWithoutExtension.take(6)}.${file.extension}"
    }

    /** Width and height as stored (cheap: reads the header only). */
    fun size(file: File): Pair<Int, Int>? {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, o)
        return if (o.outWidth > 0 && o.outHeight > 0) o.outWidth to o.outHeight else null
    }

    /**
     * What the phone shows now, copied in full quality. Android 14+ only hands the wallpaper files
     * to an app with "All files access", so the caller checks that first.
     *
     * Every step is written down in [Rescued.report], so when Android says no we can see how.
     */
    fun rescue(wm: WallpaperManager): Rescued {
        val log = StringBuilder()
        log.appendLine("${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT})")
        log.appendLine("All files access: " + (try { Environment.isExternalStorageManager() } catch (e: Exception) { false }))
        log.appendLine(
            "Photos access: " +
                (context.checkSelfPermission(android.Manifest.permission.READ_MEDIA_IMAGES) == android.content.pm.PackageManager.PERMISSION_GRANTED),
        )
        val live = try {
            wm.wallpaperInfo
        } catch (e: Exception) {
            log.appendLine("live wallpaper: ${e.javaClass.simpleName}: ${e.message}")
            null
        }
        val liveLabel = live?.let {
            try {
                it.loadLabel(context.packageManager)?.toString()
            } catch (e: Exception) {
                null
            } ?: it.packageName
        }
        log.appendLine("live wallpaper: " + (live?.let { "${it.component.flattenToShortString()} ($liveLabel)" } ?: "none"))
        idOf(wm, WallpaperManager.FLAG_SYSTEM, "home", log)
        val lockId = idOf(wm, WallpaperManager.FLAG_LOCK, "lock", log)

        var home = copyFile(wm, WallpaperManager.FLAG_SYSTEM, "home", log)
        val lockSeparate = lockId == null || lockId >= 0
        var lock = if (lockSeparate) copyFile(wm, WallpaperManager.FLAG_LOCK, "lock", log) else null
        if (lockId != null && lockId < 0) log.appendLine("lock: shows the home picture")
        // No file? Then the picture itself (maybe scaled by Android). Not for live wallpapers:
        // their "picture" is just Android's default image.
        if (live == null) {
            if (home == null) home = copyPicture(wm, WallpaperManager.FLAG_SYSTEM, "home", log)
            // Only when Android says the lock screen has its own picture; otherwise it hands out its default.
            if (lock == null && lockId != null && lockId >= 0) lock = copyPicture(wm, WallpaperManager.FLAG_LOCK, "lock", log)
        }
        return Rescued(home, lock, liveLabel, log.toString().trim())
    }

    private fun idOf(wm: WallpaperManager, which: Int, name: String, log: StringBuilder): Int? = try {
        wm.getWallpaperId(which).also { log.appendLine("$name id: $it") }
    } catch (e: Exception) {
        log.appendLine("$name id: ${e.javaClass.simpleName}: ${e.message}")
        null
    }

    private fun copyFile(wm: WallpaperManager, which: Int, name: String, log: StringBuilder): File? {
        val pfd = try {
            wm.getWallpaperFile(which)
        } catch (e: Exception) {
            log.appendLine("$name file: ${e.javaClass.simpleName}: ${e.message}")
            return null
        }
        if (pfd == null) {
            log.appendLine("$name file: none")
            return null
        }
        val added = try {
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { addDetailed(it) }
        } catch (e: Exception) {
            log.appendLine("$name file: reading failed, ${e.javaClass.simpleName}: ${e.message}")
            return null
        }
        val hex = added.head.take(12).joinToString(" ") { "%02X".format(it) }
        log.appendLine(
            "$name file: ${added.bytes} bytes, " +
                (added.file?.let { "${it.extension}, saved" } ?: "not recognised as a picture [$hex]"),
        )
        return added.file
    }

    private fun copyPicture(wm: WallpaperManager, which: Int, name: String, log: StringBuilder): File? {
        val d = try {
            when {
                Build.VERSION.SDK_INT >= 34 -> wm.getDrawable(which)
                which == WallpaperManager.FLAG_SYSTEM -> wm.drawable
                else -> null
            }
        } catch (e: Exception) {
            log.appendLine("$name picture: ${e.javaClass.simpleName}: ${e.message}")
            return null
        }
        val bmp = (d as? BitmapDrawable)?.bitmap
        if (bmp == null) {
            log.appendLine("$name picture: " + (d?.javaClass?.simpleName ?: "none"))
            return null
        }
        val f = try {
            addBitmap(bmp, lossless = true)
        } catch (e: Throwable) {
            log.appendLine("$name picture: ${bmp.width}×${bmp.height}, saving failed: ${e.javaClass.simpleName}")
            return null
        }
        log.appendLine("$name picture: ${bmp.width}×${bmp.height}" + if (f != null) ", saved" else ", not saved")
        return f
    }

    /**
     * [home] and [lock] are null where nothing could be copied (lock is null when it just shows
     * home's picture). [live] names the live wallpaper app, if one is on. [report] is for "Details".
     */
    class Rescued(val home: File?, val lock: File?, val live: String? = null, val report: String = "")

    companion object {
        const val JPEG_QUALITY = 95

        /**
         * Decodes upright (the camera's rotation flag applied), at most [maxSide] px on the long
         * side and [maxPixels] in all, in normal memory so it can be drawn into another bitmap.
         */
        fun decode(file: File, maxSide: Int, maxPixels: Long = Long.MAX_VALUE): Bitmap? = try {
            ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                val sample = sampleFor(info.size.width, info.size.height, maxSide, maxPixels)
                if (sample > 1) decoder.setTargetSampleSize(sample)
            }
        } catch (e: Exception) {
            decodePlain(file, maxSide, maxPixels)
        } catch (e: OutOfMemoryError) {
            null
        }

        /** The older decoder, for anything ImageDecoder turns down (it ignores the rotation flag). */
        private fun decodePlain(file: File, maxSide: Int, maxPixels: Long): Bitmap? = try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                null
            } else {
                BitmapFactory.decodeFile(
                    file.path,
                    BitmapFactory.Options().apply { inSampleSize = sampleFor(bounds.outWidth, bounds.outHeight, maxSide, maxPixels) },
                )
            }
        } catch (e: Exception) {
            null
        } catch (e: OutOfMemoryError) {
            null
        }

        /** The smallest power of two that brings a [w]×[h] picture within both limits. */
        fun sampleFor(w: Int, h: Int, maxSide: Int, maxPixels: Long): Int {
            var sample = 1
            while (maxOf(w, h) / sample > maxSide || (w.toLong() / sample) * (h.toLong() / sample) > maxPixels) sample *= 2
            return sample
        }
    }
}

/** Telling picture formats apart by their first bytes, so a copied file gets the right name. */
internal object ImageFormats {

    fun extensionOf(head: ByteArray): String? {
        fun at(i: Int, vararg bytes: Int) = head.size >= i + bytes.size && bytes.indices.all { (head[i + it].toInt() and 0xFF) == bytes[it] }
        fun ascii(i: Int, s: String) = at(i, *s.map { it.code }.toIntArray())
        return when {
            at(0, 0xFF, 0xD8, 0xFF) -> "jpg"
            at(0, 0x89, 0x50, 0x4E, 0x47) -> "png"
            ascii(0, "RIFF") && ascii(8, "WEBP") -> "webp"
            ascii(0, "GIF8") -> "gif"
            ascii(0, "BM") -> "bmp"
            ascii(4, "ftyp") && (ascii(8, "avif") || ascii(8, "avis")) -> "avif"
            ascii(4, "ftyp") && listOf("heic", "heix", "heim", "heis", "hevc", "mif1", "msf1").any { ascii(8, it) } -> "heic"
            else -> null
        }
    }

    fun extensionOfMime(mime: String?): String? = when (mime?.lowercase(Locale.ROOT)) {
        "image/jpeg", "image/jpg" -> "jpg"
        "image/png" -> "png"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "image/bmp", "image/x-ms-bmp" -> "bmp"
        "image/heif", "image/heic" -> "heic"
        "image/avif" -> "avif"
        else -> null
    }

    fun mimeOf(ext: String): String = when (ext.lowercase(Locale.ROOT)) {
        "jpg", "jpeg" -> "image/jpeg"
        "png" -> "image/png"
        "webp" -> "image/webp"
        "gif" -> "image/gif"
        "bmp" -> "image/bmp"
        "avif" -> "image/avif"
        "heic" -> "image/heic"
        else -> "image/*"
    }
}
