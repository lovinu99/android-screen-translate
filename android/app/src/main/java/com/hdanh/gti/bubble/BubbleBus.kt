package com.hdanh.gti.bubble

/**
 * Process-wide hook so the capture pipeline can bring the bubble back.
 *
 * `restore(keepBusy)`:
 *  - `keepBusy = true`  - a frame was taken and translation is about to start; the bubble
 *    reappears showing its loading state.
 *  - `keepBusy = false` - nothing will be translated (consent denied, capture failed); the bubble
 *    reappears idle.
 */
object BubbleBus {
    @Volatile
    var restore: ((Boolean) -> Unit)? = null
}
