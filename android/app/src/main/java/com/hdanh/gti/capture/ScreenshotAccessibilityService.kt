package com.hdanh.gti.capture

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.util.Log
import android.view.accessibility.AccessibilityEvent

/**
 * Screenshot-only accessibility service.
 *
 * It never reads the UI hierarchy or text: `canRetrieveWindowContent` is false in its config,
 * [onAccessibilityEvent] is intentionally empty, and the only capability exposed is the
 * screenshot API from API 30. The user must enable it explicitly in Android Settings.
 */
class ScreenshotAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "GTI"

        @Volatile
        var instance: ScreenshotAccessibilityService? = null
            private set
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val canTakeScreenshot = serviceInfo.capabilities and
            AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT != 0
        Log.i(TAG, "a11y: connected canTakeScreenshot=$canTakeScreenshot")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Deliberately empty: no scraping, no text reading.
    }

    override fun onInterrupt() {}

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        Log.i(TAG, "a11y: unbound")
        if (instance === this) instance = null
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        Log.i(TAG, "a11y: destroyed")
        if (instance === this) instance = null
        super.onDestroy()
    }
}
