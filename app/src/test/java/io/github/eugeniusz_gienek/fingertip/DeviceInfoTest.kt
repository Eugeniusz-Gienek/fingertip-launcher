package io.github.eugeniusz_gienek.fingertip

import android.os.Build
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DeviceInfoTest {

    @Test
    fun collectsWithoutCrashing() {
        val ctx = RuntimeEnvironment.getApplication()
        val info = DeviceInfo(ctx)
        val sections = info.collect()
        val device = sections.first { it.title == ctx.getString(R.string.di_sec_device) }
        assertEquals(Build.MODEL, device.rows.first { it.label == ctx.getString(R.string.di_model) }.value)
        assertTrue(info.asText(sections).contains(Build.MODEL))
        // A second round (as the page refreshes) reuses what's known.
        info.collect()
    }

    @Test
    fun friendlyNames() {
        assertEquals("Sony Xperia 1 V", DeviceInfo.friendlyName(mapOf("ro.semc.product.name" to "Xperia 1 V"), "Sony", "XQ-DG54"))
        assertEquals("Xiaomi 14", DeviceInfo.friendlyName(mapOf("ro.product.marketname" to "Xiaomi 14"), "Xiaomi", "23127PN0CG"))
        assertEquals("Google Pixel 8", DeviceInfo.friendlyName(emptyMap(), "Google", "Pixel 8"))
        assertEquals("Sony XQ-DG54", DeviceInfo.friendlyName(mapOf("ro.product.marketname" to "XQ-DG54"), "Sony", "XQ-DG54"))
    }

    @Test
    fun chipNames() {
        assertEquals("Qualcomm Snapdragon 8 Gen 2 (SM8550)", DeviceInfo.chipName("QTI", "SM8550"))
        assertEquals("MediaTek MT6999", DeviceInfo.chipName("Mediatek", "MT6999"))
        assertNull(DeviceInfo.chipName("unknown", "unknown"))
    }
}
