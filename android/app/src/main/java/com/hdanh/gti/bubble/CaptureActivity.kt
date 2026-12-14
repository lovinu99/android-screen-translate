package com.hdanh.gti.bubble

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import com.hdanh.gti.capture.CaptureService

/**
 * Invisible consent host for bubble-initiated captures.
 *
 * A transparent activity is the smallest thing that may ask for MediaProjection consent. It is
 * launched in its own task from the bubble, so the app the user was looking at stays visible
 * underneath and is what the frame actually contains. It starts the capture service and finishes
 * immediately, long before the 700 ms settle delay expires.
 */
class CaptureActivity : Activity() {

    private companion object {
        const val TAG = "GTI"
        const val REQ_CONSENT = 2001
    }

    private val projectionManager by lazy {
        getSystemService(MediaProjectionManager::class.java)
    }

    private var started = false
    private var asked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!Settings.canDrawOverlays(this)) {
            Log.i(TAG, "bubble: overlay permission missing, cannot capture")
            finish()
            return
        }
        requestConsent()
    }

    private fun requestConsent() {
        if (asked) return
        asked = true
        val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            projectionManager.createScreenCaptureIntent(
                MediaProjectionConfig.createConfigForDefaultDisplay()
            )
        } else {
            projectionManager.createScreenCaptureIntent()
        }
        startActivityForResult(intent, REQ_CONSENT)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_CONSENT) return
        if (resultCode == RESULT_OK && data != null) {
            try {
                CaptureService.start(this, resultCode, data)
                started = true
                Log.i(TAG, "bubble: consent granted, capture service started")
            } catch (t: Throwable) {
                Log.i(TAG, "bubble: cannot start capture service: $t")
            }
        } else {
            Log.i(TAG, "bubble: consent denied (resultCode=$resultCode)")
        }
        finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        // No frame is coming (denied, failed, or permission missing): bring the bubble back
        // without a loading state.
        if (!started) {
            BubbleBus.restore?.invoke(false)
        }
    }
}
