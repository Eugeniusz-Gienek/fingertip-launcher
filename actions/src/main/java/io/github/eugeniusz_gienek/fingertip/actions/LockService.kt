package io.github.eugeniusz_gienek.fingertip.actions

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

/**
 * Android only lets a launcher lock the screen (keeping fingerprint/face unlock working) or open
 * the power menu through an accessibility service. This one subscribes to no events and can't
 * read the screen (see res/xml/lock_service.xml): all it ever does is press one of those two buttons.
 */
class LockService : AccessibilityService() {

    override fun onServiceConnected() {
        instance = this
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}

    override fun onInterrupt() {}

    override fun onUnbind(intent: Intent?): Boolean {
        instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    companion object {
        @Volatile
        private var instance: LockService? = null

        /** Locks the screen; false if the service isn't switched on in Android settings. */
        fun lock(): Boolean = instance?.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) ?: false

        /** Opens the power menu (power off, restart...); false if the service isn't switched on. */
        fun powerMenu(): Boolean = instance?.performGlobalAction(GLOBAL_ACTION_POWER_DIALOG) ?: false
    }
}
