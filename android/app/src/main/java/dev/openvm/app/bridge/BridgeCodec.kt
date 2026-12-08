package dev.openvm.app.bridge

import dev.openvm.app.config.MiniJson
import dev.openvm.app.config.OpenVmConfig

/**
 * JSON bridge messages exchanged between the web UI and the VM engine, shared by both
 * platforms (SPEC.md section 2). The Android side mirrors the encoder in
 * `engine/src/core.mjs` field-for-field:
 *
 * UI->engine:  `{"t":"input","data":"<text>"}` | `{"t":"resize","cols":80,"rows":24}` |
 *              `{"t":"exec","file":"…","args":[…]}` | `{"t":"stop"}` | `{"t":"ping"}`
 * engine->UI:  `{"t":"out","data":"<base64 utf8>"}` | `{"t":"exit","code":n}` |
 *              `{"t":"status","state":"booting|running|stopped|error","progress":0-100,"message":"…"}` |
 *              `{"t":"log","line":"…"}` | `{"t":"pong"}` | `{"t":"ready"}` (sent once after boot)
 *
 * `{"t":"config","config":<OpenVmConfig JSON or null>}` carries the settings snapshot in
 * both directions.
 *
 * [BridgeMessage.Out.dataBase64] is transport form only: terminal bytes are base64-encoded
 * UTF-8 before they cross the bridge (the codec passes the string through unchanged; the
 * base64 encode/decode happens at the sender/receiver, as in the engine).
 */
sealed class BridgeMessage {
    /** Terminal input typed by the user, sent verbatim. */
    data class Input(val data: String) : BridgeMessage()

    /** Terminal resize request. */
    data class Resize(val cols: Int, val rows: Int) : BridgeMessage()

    /** Run an executable inside the guest VM. */
    data class Exec(val file: String, val args: List<String>) : BridgeMessage()

    /** Stop the VM. */
    data object Stop : BridgeMessage()

    /** Liveness probe; answered with [Pong]. */
    object Ping : BridgeMessage()

    /** Terminal output, base64-encoded UTF-8. */
    data class Out(val dataBase64: String) : BridgeMessage()

    /** VM process ended. `code` is null when the engine lost the exit status. */
    data class Exit(val code: Int?) : BridgeMessage()

    /** Boot/run status. `state` is one of booting|running|stopped|error, progress 0-100. */
    data class Status(val state: String, val progress: Int, val message: String) : BridgeMessage()

    /** Human-readable engine log line. */
    data class Log(val line: String) : BridgeMessage()

    /** Answer to [Ping]. */
    object Pong : BridgeMessage()

    /** Sent once after a successful boot. */
    object Ready : BridgeMessage()

    /** Settings snapshot; `config` is null when none is available. */
    data class Config(val config: OpenVmConfig?) : BridgeMessage()
}

/**
 * Pure JSON codec for [BridgeMessage] (no Android dependencies, plain-JVM testable).
 * The actual WebView glue lives in `JsBridge`; this object owns the wire format only.
 */
object BridgeCodec {

    /**
     * Encodes a message to compact JSON with the exact field names and ordering pinned
     * in SPEC.md. Every string field is JSON-escaped; `Exit(null)` emits `"code":null`
     * and [BridgeMessage.Config] with null emits `"config":null`.
     */
    fun encode(msg: BridgeMessage): String = when (msg) {
        is BridgeMessage.Input -> "{\"t\":\"input\",\"data\":\"${MiniJson.jsonEscape(msg.data)}\"}"
        is BridgeMessage.Resize -> "{\"t\":\"resize\",\"cols\":${msg.cols},\"rows\":${msg.rows}}"
        is BridgeMessage.Exec ->
            "{\"t\":\"exec\",\"file\":\"${MiniJson.jsonEscape(msg.file)}\",\"args\":[" +
                msg.args.joinToString(",") { "\"${MiniJson.jsonEscape(it)}\"" } + "]}"
        BridgeMessage.Stop -> "{\"t\":\"stop\"}"
        BridgeMessage.Ping -> "{\"t\":\"ping\"}"
        is BridgeMessage.Out -> "{\"t\":\"out\",\"data\":\"${MiniJson.jsonEscape(msg.dataBase64)}\"}"
        is BridgeMessage.Exit -> "{\"t\":\"exit\",\"code\":${msg.code?.toString() ?: "null"}}"
        is BridgeMessage.Status ->
            "{\"t\":\"status\",\"state\":\"${MiniJson.jsonEscape(msg.state)}\"," +
                "\"progress\":${msg.progress},\"message\":\"${MiniJson.jsonEscape(msg.message)}\"}"
        is BridgeMessage.Log -> "{\"t\":\"log\",\"line\":\"${MiniJson.jsonEscape(msg.line)}\"}"
        BridgeMessage.Pong -> "{\"t\":\"pong\"}"
        BridgeMessage.Ready -> "{\"t\":\"ready\"}"
        is BridgeMessage.Config -> "{\"t\":\"config\",\"config\":${msg.config?.toJson() ?: "null"}}"
    }

    /**
     * Decodes one JSON line. Returns null for malformed JSON, a non-object document,
     * a missing or unknown `t` field, or a known `t` whose required fields are missing
     * or have unusable types. Tolerant cases: `exit` without `code` decodes to [Exit]
     * with null; `exec` without `args` decodes with an empty argument list; `config`
     * with a null or absent `config` decodes to [Config] with null.
     */
    fun decode(line: String): BridgeMessage? {
        val map = MiniJson.parse(line) as? Map<*, *> ?: return null
        return when (val t = map["t"] as? String) {
            "input" -> BridgeMessage.Input(map["data"] as? String ?: return null)
            "resize" -> BridgeMessage.Resize(
                intOf(map["cols"]) ?: return null,
                intOf(map["rows"]) ?: return null,
            )
            "exec" -> {
                val file = map["file"] as? String ?: return null
                val args = (map["args"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList()
                BridgeMessage.Exec(file, args)
            }
            "stop" -> BridgeMessage.Stop
            "ping" -> BridgeMessage.Ping
            "out" -> BridgeMessage.Out(map["data"] as? String ?: return null)
            "exit" -> BridgeMessage.Exit(intOf(map["code"]))
            "status" -> BridgeMessage.Status(
                state = map["state"] as? String ?: return null,
                progress = intOf(map["progress"]) ?: return null,
                message = map["message"] as? String ?: "",
            )
            "log" -> BridgeMessage.Log(map["line"] as? String ?: return null)
            "pong" -> BridgeMessage.Pong
            "ready" -> BridgeMessage.Ready
            "config" -> when (val raw = map["config"]) {
                is Map<*, *> -> BridgeMessage.Config(OpenVmConfig.fromJsonValue(raw))
                is String -> BridgeMessage.Config(OpenVmConfig.fromJson(raw))
                else -> BridgeMessage.Config(null)
            }
            else -> null
        }
    }

    /** JSON numbers arrive as Long (integers) or Double; accepts integral doubles only. */
    private fun intOf(value: Any?): Int? = when (value) {
        is Long -> value.toInt()
        is Double -> if (value.isFinite() && value == kotlin.math.floor(value)) value.toInt() else null
        else -> null
    }
}
