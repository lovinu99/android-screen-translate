package com.hdanh.gti.capture

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Debug-only trigger so a capture can be requested from adb, including while another app is in
 * front or while the screen is locked:
 *
 *   adb shell am broadcast -a com.hdanh.gti.CAPTURE -n com.hdanh.gti/.capture.ScreenshotTriggerReceiver \
 *       --es mode single|burst
 *
 * It only logs results; it never sends screen content anywhere. It must not ship in a release
 * build (the receiver is exported for adb's shell user).
 */
class ScreenshotTriggerReceiver : BroadcastReceiver() {

    companion object {
        private const val TAG = "GTI"
        const val ACTION = "com.hdanh.gti.CAPTURE"
        const val EXTRA_MODE = "mode"
        const val MODE_SINGLE = "single"
        const val MODE_BURST = "burst"
        const val BURST_COUNT = 5
    }

    override fun onReceive(context: Context, intent: Intent) {
        val mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_SINGLE
        Log.i(TAG, "trigger: mode=$mode connected=${AccessibilityScreenshot.isConnected()}")
        when (mode) {
            MODE_BURST -> repeat(BURST_COUNT) { index -> request("burst#$index", context) }
            else -> request("single", context)
        }
    }

    private fun request(label: String, context: Context) {
        val started = System.currentTimeMillis()
        AccessibilityScreenshot.request { result ->
            val elapsed = System.currentTimeMillis() - started
            result.fold(
                onSuccess = { shot ->
                    val file = java.io.File(
                        context.cacheDir,
                        "a11y-${label.replace('#', '-')}.png"
                    )
                    file.writeBytes(shot.bytes)
                    Log.i(
                        TAG,
                        "a11y: $label OK ${shot.width}x${shot.height} ${shot.bytes.size}B " +
                            "capture=${shot.latencyMs}ms total=${elapsed}ms ts=${shot.timestamp} " +
                            "file=${file.name}"
                    )
                },
                onFailure = { error ->
                    val code = (error as? AccessibilityScreenshot.ScreenshotException)?.code
                    Log.i(
                        TAG,
                        "a11y: $label FAILED ${error::class.simpleName} code=$code " +
                            "msg=${error.message} total=${elapsed}ms"
                    )
                }
            )
        }
    }
}
