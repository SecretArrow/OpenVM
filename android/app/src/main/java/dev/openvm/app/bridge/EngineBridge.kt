package dev.openvm.app.bridge

import dev.openvm.app.config.OpenVmConfig
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Contract between the Compose UI and the VM engine host. The concrete implementation
 * is [dev.openvm.app.engine.EngineController] (engine scope, constructor assumed
 * `EngineController(context: Context, scope: CoroutineScope)`); the UI layer depends
 * only on this interface.
 *
 * Threading: implementations must be safe to call from the Android main thread; flows
 * are collected from the composition coroutine on the main dispatcher.
 */
interface EngineBridge {

    /** Current VM state; emits on every boot progress / status change. */
    val state: StateFlow<VmState>

    /**
     * Raw engine->UI bridge messages as SPEC JSON strings, e.g.
     * `{"t":"out","data":"<base64 utf8>"}` or `{"t":"status","state":"booting",...}`.
     * The terminal screen forwards them verbatim into the web UI via
     * `window.__openvmDispatch(<json string>)`.
     */
    val events: SharedFlow<String>

    /** Boots the VM with the given configuration (default snapshot on first app open). */
    fun start(config: OpenVmConfig)

    /** Sends terminal input bytes (text) typed by the user. */
    fun sendInput(text: String)

    /** Runs an executable inside the guest VM. */
    fun exec(file: String, args: List<String>)

    /** Resizes the pseudo terminal to the given column/row counts. */
    fun resize(cols: Int, rows: Int)

    /** Applies a new settings snapshot (from the settings screen or the web UI panel). */
    fun applyConfig(config: OpenVmConfig)

    /** Stops the VM. */
    fun stop()
}
