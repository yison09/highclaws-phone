package com.highclaws.phone

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.accessibility.AccessibilityEvent

/**
 * Accessibility backend entry point. The service itself only keeps a singleton
 * reference to itself; all commands are translated in [AccessibilityExecutor].
 */
class PhoneAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        try {
            NodeController.updateAccessibilityReady(true)
        } catch (_: Throwable) {
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Event stream is not needed; commands are executed on demand.
    }

    override fun onInterrupt() {
    }

    override fun onUnbind(intent: Intent?): Boolean {
        clearInstance()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        clearInstance()
        super.onDestroy()
    }

    private fun clearInstance() {
        if (instance === this) {
            instance = null
            try {
                NodeController.updateAccessibilityReady(false)
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        @Volatile
        var instance: PhoneAccessibilityService? = null
    }
}
