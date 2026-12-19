package io.github.eugeniusz_gienek.fingertip

import android.content.ComponentName
import android.os.Process
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SearchTest {

    private fun app(label: String, renamed: String = label) =
        Indexed(AppEntry("p/.A", ComponentName("p", "p.A"), Process.myUserHandle(), label, false), renamed)

    /** Ranks the way the app list does: the query is normalised, split at spaces and squeezed. */
    private fun rank(ix: Indexed, typed: String): Int {
        val q = Search.normalize(typed).trim()
        return ix.rank(q.split(' ').filter { it.isNotEmpty() }, Search.compact(q))
    }

    @Test
    fun separatorsDontGetInTheWay() {
        assertEquals(0, rank(app("T-Mobile"), "tmo"))
        assertEquals(0, rank(app("T-Mobile"), "t-mo"))
        assertEquals(0, rank(app("T-Mobile"), "t mo"))
        assertEquals(0, rank(app("Wi-Fi Analyzer"), "wifi"))
        assertEquals(0, rank(app("G Maps"), "gmaps"))
        assertEquals(2, rank(app("My T-Mobile"), "tmob"))
    }

    @Test
    fun theOldMatchesStillWork() {
        assertEquals(0, rank(app("Żółw"), "zolw"))
        assertEquals(1, rank(app("Google Maps"), "maps"))
        assertEquals(2, rank(app("Thunderbird"), "bird"))
        assertEquals(0, rank(app("Telefon", renamed = "Tool: Telefon Phone"), "tele")) // original name counts too
        assertEquals(-1, rank(app("Firefox"), "tmo"))
    }
}
