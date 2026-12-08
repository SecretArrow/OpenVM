package dev.openvm.app.engine

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import dev.openvm.app.bridge.EngineBridge
import dev.openvm.app.bridge.JsBridge
import dev.openvm.app.bridge.VmState
import dev.openvm.app.bridge.VmStatus
import dev.openvm.app.config.OpenVmConfig
import dev.openvm.app.wisp.WispServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The concrete [EngineBridge]: hosts the VM engine inside a WebView, relays the
 * bridge protocol between the page and Android, and owns the on-device Wisp
 * relay ([WispServer]) that gives the guest real TCP/UDP networking.
 *
 * Layout of the hosted page (assets/webapp/, served by [WebAppHost] on the
 * https://appassets.androidplatform.net origin):
 *
 * ```
 * webui (xterm) ⇄ __openvmSend/__openvmDispatch ⇄ OpenVMHost (JsBridge) ⇄ this
 *                                                     ⇅ (bootstrap tag _e=1)
 *             engine (openvm-engine.web.mjs) → wispBackend() → WispServer → TCP/UDP
 * ```
 *
 * Message routing ([onWebEvent]):
 *  - messages tagged `_e:1` come FROM the engine (bootstrap send callback):
 *    forwarded verbatim to the webui via `window.__openvmDispatch(...)`,
 *    emitted on [events] for the service/notifications, and mapped onto
 *    [state];
 *  - untagged messages are UI→engine traffic (input/resize/exec/stop/config):
 *    handed to the page engine via `window.__openvmEngine.handleUiMessage(...)`.
 *
 * Threading: WebView creation, settings and evaluateJavascript happen on the
 * Android main thread ([mainScope]); [events] emission and [state] updates are
 * thread-safe. The WebView uses the application context (the controller is a
 * process-wide singleton via dev.openvm.app.service.EngineLocator and must not
 * leak an Activity).
 */
class EngineController(
    context: Context,
    @Suppress("UNUSED_PARAMETER") scope: CoroutineScope,
) : EngineBridge, JsBridge.BridgeSink {

    companion object {
        /** Asset-served web app entry (WebAppHost serves android assets under /assets/). */
        const val PAGE_URL = "https://appassets.androidplatform.net/assets/webapp/index.html"

        /** JavascriptInterface name the webui host adapter expects (webui/host.js). */
        const val JS_INTERFACE = "OpenVMHost"

        /** Marker added by the bootstrap to every engine→UI message. */
        private const val ENGINE_TAG = "_e"

        /**
         * Bootstrap injected on page load: reads engine-config.json (kernel/distro
         * URLs written by .github/scripts/prepare-android-assets.mjs), merges the
         * user config passed by Android, creates the web engine on the wisp relay
         * and boots the OpenVM distro. Idempotent (guards on __openvmEngine).
         */
        private const val BOOTSTRAP_TEMPLATE =
            "(function(){if(window.__openvmEngine)return;" +
                "var USER=%USER%;" +
                "(async function(){" +
                "try{" +
                "var cfg=await(await fetch('./engine-config.json')).json();" +
                "var mod=await import('./engine/openvm-engine.web.mjs');" +
                "var wp=(window.OpenVMHost&&window.OpenVMHost.getWispPort)?window.OpenVMHost.getWispPort():-1;" +
                "window.__openvmEngine=mod.createOpenVM({" +
                "config:Object.assign({'vm.kernelUrl':cfg.kernelUrl||'', 'vm.distroUrl':cfg.distroUrl||''," +
                "'net.mode':'wisp','net.wispUrl':'ws://127.0.0.1:'+wp+'/'},USER)," +
                "dispatch:function(s){var o=JSON.parse(s);o." + ENGINE_TAG + "=1;" +
                "window.OpenVMHost.postFromWeb(JSON.stringify(o));}" +
                "});" +
                "await window.__openvmEngine.boot({name:'openvm'});" +
                "}catch(err){" +
                "try{window.__openvmDispatch(JSON.stringify({t:'status',state:'error',progress:0," +
                "message:'Bootstrap gagal: '+(err&&err.message?err.message:String(err))}))}catch(e){}" +
                "}})();})();"
    }

    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private val mainScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val webHost = WebAppHost(appContext)

    private val wisp = WispServer()
    private val wispStarted = AtomicBoolean(false)

    private var webView: WebView? = null
    private var pageLoaded = false

    /** Config applied to the NEXT bootstrap injection (page load / reload). */
    private var pendingConfig: OpenVmConfig = OpenVmConfig.DEFAULT

    private val _state = MutableStateFlow(VmState(VmStatus.STOPPED, 0, ""))
    override val state: StateFlow<VmState> = _state

    private val _events = MutableSharedFlow<String>(
        extraBufferCapacity = 512,
        onBufferOverflow = kotlinx.coroutines.channels.BufferOverflow.DROP_OLDEST,
    )
    override val events: SharedFlow<String> = _events

    // ---------------------------------------------------------------------
    // EngineBridge
    // ---------------------------------------------------------------------

    override fun start(config: OpenVmConfig) {
        pendingConfig = config
        _state.value = VmState(VmStatus.BOOTING, 0, "Memulai VM")
        mainScope.launch {
            ensureWebView()
            ensureWispServer()
            if (pageLoaded) {
                // Restart path: a page reload discards the old engine (and its
                // kernel instance) and boots fresh via the bootstrap injection.
                pageLoaded = false
                webView?.reload()
            }
        }
    }

    override fun sendInput(text: String) =
        dispatchUi(JSONObject().put("t", "input").put("data", text))

    override fun exec(file: String, args: List<String>) =
        dispatchUi(
            JSONObject().put("t", "exec").put("file", file).put("args", JSONArray(args)),
        )

    override fun resize(cols: Int, rows: Int) =
        dispatchUi(JSONObject().put("t", "resize").put("cols", cols).put("rows", rows))

    override fun applyConfig(config: OpenVmConfig) {
        pendingConfig = config
        mainScope.launch {
            // Flat dotted keys; core.mjs normalizes and echoes the nested shape.
            evalJs("window.__openvmEngine && window.__openvmEngine.dispatchUiMessage(" +
                configJsonObject(config).toString() + ")")
        }
    }

    override fun stop() {
        mainScope.launch {
            evalJs("window.__openvmEngine && window.__openvmEngine.dispatchUiMessage({t:'stop'})")
        }
    }

    // ---------------------------------------------------------------------
    // JsBridge.BridgeSink (engine ⇄ Android ⇄ webui routing)
    // ---------------------------------------------------------------------

    override fun onWebEvent(json: String) {
        val obj = runCatching { JSONObject(json) }.getOrNull() ?: return
        if (obj.optInt(ENGINE_TAG, 0) == 1) {
            obj.remove(ENGINE_TAG)
            val clean = obj.toString()
            _events.tryEmit(clean)
            applyStateMessage(obj)
            mainHandler.post {
                evalJs("window.__openvmDispatch(${jsLiteral(clean)})")
            }
        } else {
            // UI→engine: hand the raw JSON to the page engine (never throws on
            // malformed input; handleUiMessage logs it).
            mainHandler.post {
                evalJs("window.__openvmEngine && window.__openvmEngine.handleUiMessage(" +
                    jsLiteral(json) + ")")
            }
        }
    }

    override fun wispPort(): Int = wisp.port

    // ---------------------------------------------------------------------
    // WebView hosting
    // ---------------------------------------------------------------------

    /**
     * Returns the hosted WebView, creating it on the main thread when needed.
     * Called by [dev.openvm.app.ui.TerminalScreen] to attach the SAME instance
     * the engine runs in, and internally by [start].
     */
    fun acquireWebView(): WebView {
        webView?.let { return it }
        val created = createWebView()
        webView = created
        return created
    }

    /** Stops the VM and tears the WebView + wisp relay down. Process-exit cleanup. */
    fun release() {
        mainHandler.post {
            webView?.let { wv ->
                wv.loadUrl("about:blank")
                wv.onPause()
                wv.destroy()
            }
            webView = null
            pageLoaded = false
        }
        if (wispStarted.compareAndSet(true, false)) {
            wisp.stop()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        val wv = WebView(appContext)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            // The page origin is https://; the wisp relay is ws://127.0.0.1.
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            allowFileAccess = false
            allowContentAccess = false
            databaseEnabled = false
        }
        wv.addJavascriptInterface(JsBridge(this), JS_INTERFACE)
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest,
            ): WebResourceResponse? = webHost.handle(request)

            override fun onPageFinished(view: WebView, url: String) {
                pageLoaded = true
                injectBootstrap()
            }
        }
        wv.loadUrl(PAGE_URL)
        return wv
    }

    private fun ensureWebView() {
        acquireWebView()
    }

    private fun ensureWispServer() {
        if (wispStarted.compareAndSet(false, true)) {
            wisp.start()
        }
    }

    private fun injectBootstrap() {
        val wv = webView ?: return
        wv.clearCache(false)
        val script = BOOTSTRAP_TEMPLATE.replace("%USER%", configJsonObject(pendingConfig).toString())
        evalJs(script)
    }

    private fun dispatchUi(message: JSONObject) {
        mainScope.launch {
            evalJs("window.__openvmEngine && window.__openvmEngine.dispatchUiMessage(" +
                message.toString() + ")")
        }
    }

    private fun evalJs(script: String) {
        webView?.evaluateJavascript(script, null)
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    /** Android config → flat dotted engine config (core.mjs normalizes it). */
    private fun configJsonObject(config: OpenVmConfig): JSONObject = JSONObject()
        .put("vm.ramMiB", config.ramMiB)
        .put("vm.cpus", config.cpus)
        .put("agentbrowser.endpoint", config.agentBrowserEndpoint)
        .put("ui.fontSize", config.fontSize)
        .put("behavior.autoStartOnBoot", config.autoStartOnBoot)
        .put("behavior.keepScreenOn", config.keepScreenOn)

    /** Maps engine status/ready messages onto the VmState flow. */
    private fun applyStateMessage(obj: JSONObject) {
        when (obj.optString("t")) {
            "status" -> {
                val state = when (obj.optString("state")) {
                    "booting" -> VmStatus.BOOTING
                    "running" -> VmStatus.RUNNING
                    "stopped" -> VmStatus.STOPPED
                    else -> VmStatus.ERROR
                }
                _state.value = VmState(
                    status = state,
                    progress = obj.optInt("progress", 0).coerceIn(0, 100),
                    message = obj.optString("message", ""),
                )
            }
            "ready" -> {
                if (_state.value.status != VmStatus.RUNNING) {
                    _state.value = VmState(VmStatus.RUNNING, 100, "VM running")
                }
            }
        }
    }

    /** JSON string as a JavaScript string literal (for evaluateJavascript). */
    private fun jsLiteral(text: String): String = JSONObject.quote(text)
}
