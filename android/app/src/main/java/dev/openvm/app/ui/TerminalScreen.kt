package dev.openvm.app.ui

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.viewinterop.AndroidView
import dev.openvm.app.engine.EngineController

/**
 * The terminal screen: renders the shared web UI (webui/index.html inside the
 * engine WebView hosted by [EngineController]).
 *
 * The SAME WebView instance that runs the engine (created lazily by
 * [EngineController.acquireWebView], possibly earlier by the foreground
 * service) is attached here, so switching tabs never destroys the VM or the
 * terminal buffer. Edge-to-edge padding for the status bar and the
 * keyboard/navigation bar is applied by the parent containers (AppRoot), so
 * the WebView itself fills this box edge-to-edge.
 */
@Composable
fun TerminalScreen(controller: EngineController, modifier: Modifier = Modifier) {
    AndroidView(
        factory = { controller.acquireWebView() },
        modifier = modifier.fillMaxSize(),
    )
}
