package dev.openvm.app.bridge

import android.webkit.JavascriptInterface

/**
 * JavaScript bridge injected into the engine WebView as `window.OpenVMAndroid`.
 * Every engine -> UI JSON line arrives here (posted from the page's bootstrap
 * script); it is routed into EngineController, which emits it on the `events`
 * SharedFlow and maps it onto the VM state machine. The page can also query the
 * wisp relay port through [getWispPort].
 */
class JsBridge(private val controller: BridgeSink) {

    /** Interface the engine bootstrap uses to push engine -> UI JSON lines. */
    @JavascriptInterface
    fun postFromWeb(json: String) {
        controller.onWebEvent(json)
    }

    /** Port of the local wisp relay (WispServer), or -1 when it is not running. */
    @JavascriptInterface
    fun getWispPort(): Int = controller.wispPort()

    /** Implemented by EngineController; kept as an interface to avoid a dependency cycle. */
    interface BridgeSink {
        fun onWebEvent(json: String)

        fun wispPort(): Int
    }
}
