package com.hdanh.gti.capture

/**
 * Process-wide hand-off from the capture service back to the UI that owns the WebView.
 * Both live in the same process, so a singleton is enough and avoids a binder surface.
 */
object CaptureBus {
    @Volatile
    var onFrame: ((ByteArray, Int, Int) -> Unit)? = null

    @Volatile
    var onError: ((String) -> Unit)? = null
}
