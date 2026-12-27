package io.github.eugeniusz_gienek.fingertip.battery

import android.os.BatteryManager
import io.github.eugeniusz_gienek.fingertip.R

/** Where the power comes from, in Android's own numbers. 0: nowhere, or nobody asked at the time. */
internal object Source {
    const val CHARGER = BatteryManager.BATTERY_PLUGGED_AC
    const val USB = BatteryManager.BATTERY_PLUGGED_USB
    const val WIRELESS = BatteryManager.BATTERY_PLUGGED_WIRELESS
    const val DOCK = BatteryManager.BATTERY_PLUGGED_DOCK

    /** What it's called; null if there's nothing to say. */
    fun name(source: Int): Int? = when (source) {
        CHARGER -> R.string.source_charger
        USB -> R.string.source_usb
        WIRELESS -> R.string.source_wireless
        DOCK -> R.string.source_dock
        else -> null
    }

    /** Through contacts of some kind: a dock has them too. */
    fun wired(source: Int): Boolean = source == CHARGER || source == USB || source == DOCK
}
