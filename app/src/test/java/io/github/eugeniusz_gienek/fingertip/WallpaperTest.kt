package io.github.eugeniusz_gienek.fingertip

import android.app.WallpaperManager
import android.graphics.Bitmap
import android.graphics.Color
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/** The wallpaper library (storing, formats, rescuing) and the crop and scale maths. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class WallpaperTest {

    private val app = RuntimeEnvironment.getApplication()

    private fun solid(color: Int, w: Int, h: Int): Bitmap =
        Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun png(color: Int, w: Int = 40, h: Int = 80): ByteArray =
        ByteArrayOutputStream().also { solid(color, w, h).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()

    @Test
    fun aPictureIsStoredOnceAndNewestComesFirst() {
        val lib = WallpaperLibrary(app)
        val red = lib.add(ByteArrayInputStream(png(Color.RED)))!!
        assertEquals("png", red.extension)
        Thread.sleep(1100) // file times can be whole seconds
        val blue = lib.add(ByteArrayInputStream(png(Color.BLUE)))!!
        assertEquals(listOf(blue, red), lib.list())
        // The same picture again: still one copy, now on top.
        Thread.sleep(1100) // file times can be whole seconds
        val again = lib.add(ByteArrayInputStream(png(Color.RED)))
        assertEquals(red, again)
        assertEquals(listOf(red, blue), lib.list())
        assertEquals(40 to 80, lib.size(red))
        assertTrue(lib.remove(red))
        assertEquals(listOf(blue), lib.list())
    }

    @Test
    fun somethingThatIsNotAPictureIsRefused() {
        val lib = WallpaperLibrary(app)
        assertNull(lib.add(ByteArrayInputStream("hello, not a picture".toByteArray())))
        assertNull(lib.add(ByteArrayInputStream(ByteArray(0))))
        assertTrue(lib.list().isEmpty())
    }

    @Test
    fun anEditedPictureIsAJpeg() {
        val lib = WallpaperLibrary(app)
        val f = lib.addBitmap(solid(Color.GREEN, 30, 60))!!
        assertEquals("jpg", f.extension)
        val back = WallpaperLibrary.decode(f, 1000)!!
        assertEquals(30, back.width)
        assertEquals(60, back.height)
    }

    @Test
    fun formatsAreToldApartByTheirFirstBytes() {
        fun b(vararg x: Int) = ByteArray(x.size) { x[it].toByte() }
        fun s(t: String) = t.toByteArray(Charsets.US_ASCII)
        assertEquals("jpg", ImageFormats.extensionOf(b(0xFF, 0xD8, 0xFF, 0xE0)))
        assertEquals("png", ImageFormats.extensionOf(b(0x89, 0x50, 0x4E, 0x47, 0x0D)))
        assertEquals("webp", ImageFormats.extensionOf(s("RIFF") + b(0, 0, 0, 0) + s("WEBPVP8 ")))
        assertEquals("heic", ImageFormats.extensionOf(b(0, 0, 0, 24) + s("ftypheic")))
        assertEquals("avif", ImageFormats.extensionOf(b(0, 0, 0, 24) + s("ftypavif")))
        assertEquals("gif", ImageFormats.extensionOf(s("GIF89a")))
        assertNull(ImageFormats.extensionOf(s("PK")))
        assertNull(ImageFormats.extensionOf(ByteArray(0)))
        assertEquals("image/jpeg", ImageFormats.mimeOf("jpg"))
        assertEquals("image/heic", ImageFormats.mimeOf("HEIC"))
    }

    @Test
    fun bigPicturesAreDecodedSmaller() {
        assertEquals(1, WallpaperLibrary.sampleFor(1000, 500, 1000, Long.MAX_VALUE))
        assertEquals(2, WallpaperLibrary.sampleFor(1001, 500, 1000, Long.MAX_VALUE))
        assertEquals(2, WallpaperLibrary.sampleFor(8000, 6000, 4096, 16_000_000L)) // 48 MP photo → 12 MP
        assertEquals(4, WallpaperLibrary.sampleFor(8000, 6000, 4096, 10_000_000L))
        assertEquals(2, WallpaperLibrary.sampleFor(4000, 4000, 4096, 15_000_000L))
        val lib = WallpaperLibrary(app)
        val f = lib.add(ByteArrayInputStream(png(Color.RED, 1000, 500)))!!
        val small = WallpaperLibrary.decode(f, 300)!!
        assertTrue(small.width <= 300)
    }

    @Test
    fun rescueCopiesHomeAndLock() {
        val wm = WallpaperManager.getInstance(app)
        wm.setBitmap(solid(Color.RED, 20, 40), null, true, WallpaperManager.FLAG_SYSTEM)
        val lib = WallpaperLibrary(app)
        val onlyHome = lib.rescue(wm)
        assertNotNull(onlyHome.home)
        assertTrue(onlyHome.report, onlyHome.report.contains("home file:"))
        assertTrue(onlyHome.report, onlyHome.report.contains("saved"))

        wm.setBitmap(solid(Color.BLUE, 20, 40), null, true, WallpaperManager.FLAG_LOCK)
        val both = lib.rescue(wm)
        assertEquals(onlyHome.home, both.home) // same picture, stored once
        assertNotNull(both.lock)
        assertNotEquals(both.home, both.lock)
        assertEquals(Color.RED, WallpaperLibrary.decode(both.home!!, 100)!!.getPixel(10, 20))
        assertEquals(Color.BLUE, WallpaperLibrary.decode(both.lock!!, 100)!!.getPixel(10, 20))
    }

    @Test
    fun aFailedRescueSaysWhatHappened() {
        val got = WallpaperLibrary(app).rescue(WallpaperManager.getInstance(app)) // nothing set in the simulator
        assertTrue(got.report, got.report.contains("home file: none"))
        assertTrue(got.report, got.report.contains("live wallpaper: none"))
    }

    @Test
    fun anUnknownHeaderStillCountsIfAndroidCanReadIt() {
        assertEquals("png", ImageFormats.extensionOfMime("image/png"))
        assertEquals("heic", ImageFormats.extensionOfMime("image/heif"))
        assertNull(ImageFormats.extensionOfMime("application/zip"))
        assertNull(ImageFormats.extensionOfMime(null))
    }

    @Test
    fun exportingDoesNotCrash() {
        val lib = WallpaperLibrary(app)
        val f = lib.add(ByteArrayInputStream(png(Color.RED)))!!
        lib.export(f, "Fingertip Launcher") // the simulator has no real Pictures folder; it must just not blow up
    }

    // ------------------------------------------------------------ crop and scale maths

    @Test
    fun fitShowsEverythingAndFillCoversTheScreen() {
        // A landscape photo on a tall phone.
        val fit = Framing.fit(4000, 3000, 1644, 3840)
        assertEquals(1644f / 4000, fit.scale, 1e-6f)
        val fill = Framing.fill(4000, 3000, 1644, 3840)
        assertEquals(3840f / 3000, fill.scale, 1e-6f)
        assertEquals(822f, fill.cx, 1e-3f)
        assertEquals(1920f, fill.cy, 1e-3f)
        assertTrue(Framing.isFill(fill, 4000, 3000, 1644, 3840))
        assertTrue(!Framing.isFill(fit, 4000, 3000, 1644, 3840))
    }

    @Test
    fun zoomKeepsThePointBetweenTheFingers() {
        val start = Placement(1f, 500f, 1000f)
        val zoomed = Framing.zoom(start, 2f, 300f, 400f, 1000, 2000, 1000, 2000)
        assertEquals(2f, zoomed.scale, 1e-6f)
        // The picture point that was under (300, 400) is still there.
        val before = floatArrayOf((300f - start.cx) / start.scale, (400f - start.cy) / start.scale)
        val after = floatArrayOf((300f - zoomed.cx) / zoomed.scale, (400f - zoomed.cy) / zoomed.scale)
        assertArrayEquals(before, after, 1e-3f)
    }

    @Test
    fun thePictureCannotBeLost() {
        val p = Framing.clamp(Placement(1000f, -5000f, 99999f), 100, 100, 400, 800)
        assertEquals(0f, p.cx, 0f)
        assertEquals(800f, p.cy, 0f)
        assertEquals(Framing.fill(100, 100, 400, 800).scale * 10f, p.scale, 1e-4f)
        val tiny = Framing.clamp(Placement(0.0001f, 200f, 400f), 100, 100, 400, 800)
        assertEquals(Framing.fit(100, 100, 400, 800).scale / 5f, tiny.scale, 1e-6f)
    }

    @Test
    fun barsFillWhereThePictureDoesNotReach() {
        val src = solid(Color.RED, 100, 50)
        val out = Framing.render(src, Framing.fit(100, 50, 50, 100), 50, 100, Color.BLUE)
        assertEquals(50, out.width)
        assertEquals(100, out.height)
        assertEquals(Color.BLUE, out.getPixel(25, 5)) // bar above
        assertEquals(Color.RED, out.getPixel(25, 50)) // picture in the middle
        assertEquals(Color.BLUE, out.getPixel(25, 95)) // bar below
    }

    @Test
    fun outputKeepsTheScreenShape() {
        assertEquals(1644 to 3840, Framing.outputSize(1644, 3840))
        assertEquals(1644 to 3840, Framing.outputSize(3840, 1644)) // asked in landscape: still portrait
        assertEquals(1728 to 4096, Framing.outputSize(2160, 5120))
        val (w, h) = Framing.outputSize(2160, 5120)
        assertTrue(abs(w.toFloat() / h - 2160f / 5120) < 0.001f)
    }
}
