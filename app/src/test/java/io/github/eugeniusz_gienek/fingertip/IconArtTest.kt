package io.github.eugeniusz_gienek.fingertip

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.AdaptiveIconDrawable
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.ShapeDrawable
import android.graphics.drawable.shapes.OvalShape
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The monochrome icon maker, checked on small hand-made icons. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class IconArtTest {

    private val size = 96

    // The glyph is scaled into the square minus 8 % padding on each side.
    private val nearCorner = 11

    private fun dot(color: Int) = InsetDrawable(ShapeDrawable(OvalShape()).apply { paint.color = color }, 0.35f)

    private fun alpha(bmp: Bitmap, x: Int, y: Int) = Color.alpha(bmp.getPixel(x, y))

    @Test
    fun themedLayerIsUsedAndTinted() {
        val icon = AdaptiveIconDrawable(ColorDrawable(Color.BLUE), ColorDrawable(Color.RED), dot(Color.BLACK))
        val out = IconArt.mono(icon, size, Color.WHITE, 0)
        assertNotNull(out)
        val centre = out!!.getPixel(size / 2, size / 2)
        assertEquals(255, Color.alpha(centre))
        assertEquals(0xFFFFFF, centre and 0xFFFFFF)
        // The dot was scaled up to fill the icon, but it's still round: the corners stay empty.
        assertEquals(0, alpha(out, 1, 1))
        assertTrue(alpha(out, nearCorner, nearCorner) < 60)
    }

    @Test
    fun adaptiveIconWithoutThemedLayerKeepsWhatDiffersFromBackground() {
        val icon = AdaptiveIconDrawable(ColorDrawable(Color.WHITE), dot(Color.rgb(200, 30, 30)))
        val out = IconArt.mono(icon, size, Color.WHITE, 0)!!
        assertEquals(255, alpha(out, size / 2, size / 2))
        assertTrue(alpha(out, nearCorner, nearCorner) < 60)
    }

    @Test
    fun plateIsDroppedAndTheLogoOnItKept() {
        // A legacy icon: green circle ("plate") with a white square logo on it, transparent around.
        val src = Bitmap.createBitmap(200, 200, Bitmap.Config.ARGB_8888)
        val c = Canvas(src)
        c.drawCircle(100f, 100f, 90f, Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(30, 160, 60) })
        c.drawRect(60f, 60f, 140f, 140f, Paint().apply { color = Color.WHITE })
        val icon = BitmapDrawable(RuntimeEnvironment.getApplication().resources, src)
        val out = IconArt.mono(icon, size, Color.WHITE, 0)!!
        // If the circle were kept, the corner of the glyph box would be empty; the square fills it.
        assertTrue(alpha(out, nearCorner, nearCorner) > 200)
        assertEquals(255, alpha(out, size / 2, size / 2))
    }

    @Test
    fun originalKeepsColoursAndSize() {
        val out = IconArt.original(AdaptiveIconDrawable(ColorDrawable(Color.BLUE), dot(Color.RED)), size)
        assertEquals(size, out.width)
        assertEquals(size, out.height)
        assertEquals(Color.RED, out.getPixel(size / 2, size / 2))
    }

    @Test
    fun launcherActionIconsRender() {
        val ctx = RuntimeEnvironment.getApplication()
        for (action in LauncherAction.values()) {
            val mono = IconArt.mono(action.icon(ctx), size, Color.WHITE, 0)
            assertNotNull(action.name, mono)
            // The glyph is drawn in the icon colour on nothing: the corners stay empty.
            assertEquals(action.name, 0, alpha(mono!!, 1, 1))
            assertEquals(size, IconArt.original(action.icon(ctx), size).width)
        }
    }

    @Test
    fun shadowDoesNotBreakRendering() {
        val icon = AdaptiveIconDrawable(ColorDrawable(Color.BLUE), ColorDrawable(Color.RED), dot(Color.BLACK))
        assertNotNull(IconArt.mono(icon, size, Color.WHITE, 0x88000000.toInt()))
    }
}
