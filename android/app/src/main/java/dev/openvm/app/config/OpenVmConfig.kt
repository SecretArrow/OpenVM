package dev.openvm.app.config

/**
 * OpenVM configuration model shared by the Android UI, the foreground service and the
 * JSON bridge. Mirrors the engine defaults pinned in SPEC.md section 2:
 * `vm.ramMiB` (default 512), `vm.cpus` (1..4, default 1), `ui.fontSize` (12-20, default 14),
 * `behavior.autoStartOnBoot` (false), `behavior.keepScreenOn` (false),
 * `agentbrowser.endpoint` (default http://127.0.0.1:9223).
 *
 * `net.mode` is intentionally absent: per SPEC it is fixed per platform, not user configurable.
 *
 * JSON encoding/decoding is hand-rolled ([MiniJson]) so this class stays dependency-free:
 * org.json inside android.jar is stubbed in local JVM unit tests (methods return defaults
 * under `unitTests.isReturnDefaultValues = true` and cannot actually parse), while this
 * parser behaves identically on Android and on the plain JVM.
 */
data class OpenVmConfig(
    val ramMiB: Int = 512,
    val cpus: Int = 1,
    val fontSize: Int = 14,
    val autoStartOnBoot: Boolean = false,
    val keepScreenOn: Boolean = false,
    val agentBrowserEndpoint: String = "http://127.0.0.1:9223",
) {

    /**
     * Validates every field. Returns a list of user-facing error messages in Indonesian
     * (empty list when the configuration is valid). Validation is range-based:
     * ramMiB in 256..2048 (any value inside the range is accepted, no 128 MiB step),
     * cpus in 1..4, fontSize in 12..20, endpoint must be an http:// or https:// URL.
     */
    fun validate(): List<String> {
        val errors = mutableListOf<String>()
        if (ramMiB !in MIN_RAM_MIB..MAX_RAM_MIB) {
            errors += "RAM tidak valid: $ramMiB MiB (harus 256-2048 MiB)"
        }
        if (cpus !in MIN_CPUS..MAX_CPUS) {
            errors += "CPU tidak valid: $cpus (harus 1-4)"
        }
        if (fontSize !in MIN_FONT_SIZE..MAX_FONT_SIZE) {
            errors += "Ukuran font tidak valid: $fontSize (harus 12-20)"
        }
        if (!isValidEndpoint(agentBrowserEndpoint)) {
            errors += "Endpoint agent-browser tidak valid: $agentBrowserEndpoint (harus dimulai dengan http:// atau https://)"
        }
        return errors
    }

    /**
     * Serializes to the canonical compact JSON form. Field order is fixed:
     * ramMiB, cpus, fontSize, autoStartOnBoot, keepScreenOn, agentBrowserEndpoint.
     */
    fun toJson(): String = buildString {
        append("{\"ramMiB\":").append(ramMiB)
        append(",\"cpus\":").append(cpus)
        append(",\"fontSize\":").append(fontSize)
        append(",\"autoStartOnBoot\":").append(autoStartOnBoot)
        append(",\"keepScreenOn\":").append(keepScreenOn)
        append(",\"agentBrowserEndpoint\":\"").append(MiniJson.jsonEscape(agentBrowserEndpoint))
        append("\"}")
    }

    companion object {
        const val MIN_RAM_MIB = 256
        const val MAX_RAM_MIB = 2048
        const val MIN_CPUS = 1
        const val MAX_CPUS = 4
        const val MIN_FONT_SIZE = 12
        const val MAX_FONT_SIZE = 20
        const val DEFAULT_AGENT_BROWSER_ENDPOINT = "http://127.0.0.1:9223"

        val DEFAULT = OpenVmConfig()

        /**
         * Tolerant parse: missing fields fall back to their defaults, unknown fields are
         * ignored, malformed input yields [DEFAULT]. Accepts numbers given as JSON numbers
         * or numeric strings, and booleans as JSON booleans or "true"/"false" strings.
         */
        fun fromJson(json: String): OpenVmConfig {
            val parsed = MiniJson.parse(json)
            if (parsed !is Map<*, *>) return DEFAULT
            return fromJsonValue(parsed)
        }

        /**
         * Builds a config from an already-parsed JSON object. Internal helper shared with
         * [dev.openvm.app.bridge.BridgeCodec]; part of the same Gradle module.
         */
        internal fun fromJsonValue(map: Map<*, *>): OpenVmConfig = OpenVmConfig(
            ramMiB = intValue(map["ramMiB"], 512),
            cpus = intValue(map["cpus"], 1),
            fontSize = intValue(map["fontSize"], 14),
            autoStartOnBoot = boolValue(map["autoStartOnBoot"], false),
            keepScreenOn = boolValue(map["keepScreenOn"], false),
            agentBrowserEndpoint = (map["agentBrowserEndpoint"] as? String)
                ?: DEFAULT_AGENT_BROWSER_ENDPOINT,
        )

        /**
         * An endpoint is valid when it starts with `http://` or `https://` (case-insensitive)
         * and has at least one character after the scheme.
         */
        fun isValidEndpoint(endpoint: String?): Boolean {
            if (endpoint == null) return false
            val https = "https://"
            val http = "http://"
            val schemeLen = when {
                endpoint.length >= https.length && endpoint.substring(0, https.length).equals(https, ignoreCase = true) -> https.length
                endpoint.length >= http.length && endpoint.substring(0, http.length).equals(http, ignoreCase = true) -> http.length
                else -> return false
            }
            return endpoint.length > schemeLen
        }

        private fun intValue(value: Any?, default: Int): Int = when (value) {
            is Long -> value.toInt()
            is Double -> value.toInt()
            is String -> value.trim().toIntOrNull() ?: default
            else -> default
        }

        private fun boolValue(value: Any?, default: Boolean): Boolean = when (value) {
            is Boolean -> value
            is String -> when (value.trim().lowercase()) {
                "true" -> true
                "false" -> false
                else -> default
            }
            else -> default
        }
    }
}

/**
 * Minimal dependency-free JSON parser/escaper shared by the config model and the bridge
 * codec (both live in the same Gradle module, hence `internal`). Supports the full JSON
 * grammar needed by the OpenVM bridge: objects, arrays, strings with all JSON escapes
 * (including \uXXXX surrogate pairs), integers, floating point numbers, booleans and null.
 *
 * [parse] returns `null` for any malformed input; it never throws.
 */
internal object MiniJson {

    /** Parses `text` completely; returns null on any syntax error or trailing garbage. */
    fun parse(text: String): Any? = try {
        val parser = Parser(text)
        val value = parser.parseValue()
        parser.skipWhitespace()
        if (!parser.atEnd()) throw ParseException("trailing characters after JSON value")
        value
    } catch (_: ParseException) {
        null
    }

    /**
     * Escapes a string for embedding inside a JSON string literal (quotes, backslashes,
     * and control characters; everything else, including non-ASCII UTF-8, passes through).
     */
    fun jsonEscape(value: String): String {
        val out = StringBuilder(value.length + 8)
        for (c in value) {
            when (c) {
                '"' -> out.append("\\\"")
                '\\' -> out.append("\\\\")
                '\n' -> out.append("\\n")
                '\r' -> out.append("\\r")
                '\t' -> out.append("\\t")
                '\b' -> out.append("\\b")
                '\u000C' -> out.append("\\f")
                else ->
                    if (c.code < 0x20) {
                        out.append("\\u")
                        out.append(HEX[(c.code shr 12) and 0xF])
                        out.append(HEX[(c.code shr 8) and 0xF])
                        out.append(HEX[(c.code shr 4) and 0xF])
                        out.append(HEX[c.code and 0xF])
                    } else {
                        out.append(c)
                    }
            }
        }
        return out.toString()
    }

    private const val HEX = "0123456789abcdef"

    private class ParseException(message: String) : Exception(message)

    private class Parser(private val src: String) {
        private var pos = 0

        fun atEnd(): Boolean = pos >= src.length

        fun skipWhitespace() {
            while (pos < src.length) {
                when (src[pos]) {
                    ' ', '\t', '\n', '\r' -> pos++
                    else -> return
                }
            }
        }

        fun parseValue(): Any? {
            skipWhitespace()
            if (atEnd()) throw ParseException("unexpected end of input")
            return when (src[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> parseLiteral("true", true)
                'f' -> parseLiteral("false", false)
                'n' -> parseLiteral("null", null)
                else -> parseNumber()
            }
        }

        private fun parseObject(): LinkedHashMap<String, Any?> {
            pos++ // consume '{'
            val map = LinkedHashMap<String, Any?>()
            skipWhitespace()
            if (!atEnd() && src[pos] == '}') {
                pos++
                return map
            }
            while (true) {
                skipWhitespace()
                if (atEnd() || src[pos] != '"') throw ParseException("expected object key")
                val key = parseString()
                skipWhitespace()
                if (atEnd() || src[pos] != ':') throw ParseException("expected ':' after object key")
                pos++
                map[key] = parseValue()
                skipWhitespace()
                if (atEnd()) throw ParseException("unterminated object")
                when (src[pos]) {
                    ',' -> pos++
                    '}' -> {
                        pos++
                        return map
                    }
                    else -> throw ParseException("expected ',' or '}' in object")
                }
            }
        }

        private fun parseArray(): ArrayList<Any?> {
            pos++ // consume '['
            val list = ArrayList<Any?>()
            skipWhitespace()
            if (!atEnd() && src[pos] == ']') {
                pos++
                return list
            }
            while (true) {
                list += parseValue()
                skipWhitespace()
                if (atEnd()) throw ParseException("unterminated array")
                when (src[pos]) {
                    ',' -> pos++
                    ']' -> {
                        pos++
                        return list
                    }
                    else -> throw ParseException("expected ',' or ']' in array")
                }
            }
        }

        private fun parseString(): String {
            if (src[pos] != '"') throw ParseException("expected string")
            pos++
            val out = StringBuilder()
            while (true) {
                if (atEnd()) throw ParseException("unterminated string")
                when (val c = src[pos++]) {
                    '"' -> return out.toString()
                    '\\' -> {
                        if (atEnd()) throw ParseException("unterminated escape sequence")
                        when (val esc = src[pos++]) {
                            '"' -> out.append('"')
                            '\\' -> out.append('\\')
                            '/' -> out.append('/')
                            'b' -> out.append('\b')
                            'f' -> out.append('\u000C')
                            'n' -> out.append('\n')
                            'r' -> out.append('\r')
                            't' -> out.append('\t')
                            'u' -> {
                                if (pos + 4 > src.length) throw ParseException("truncated unicode escape")
                                val code = src.substring(pos, pos + 4).toIntOrNull(16)
                                    ?: throw ParseException("invalid unicode escape")
                                pos += 4
                                out.append(code.toChar())
                            }
                            else -> throw ParseException("unsupported escape '\\$esc'")
                        }
                    }
                    else -> {
                        if (c.code < 0x20) throw ParseException("raw control character inside string")
                        out.append(c)
                    }
                }
            }
        }

        private fun parseLiteral(word: String, value: Any?): Any? {
            if (pos + word.length > src.length || src.substring(pos, pos + word.length) != word) {
                throw ParseException("invalid literal")
            }
            pos += word.length
            return value
        }

        private fun parseNumber(): Any {
            val start = pos
            if (!atEnd() && src[pos] == '-') pos++
            while (!atEnd() && src[pos] in '0'..'9') pos++
            var floating = false
            if (!atEnd() && src[pos] == '.') {
                floating = true
                pos++
                while (!atEnd() && src[pos] in '0'..'9') pos++
            }
            if (!atEnd() && (src[pos] == 'e' || src[pos] == 'E')) {
                floating = true
                pos++
                if (!atEnd() && (src[pos] == '+' || src[pos] == '-')) pos++
                while (!atEnd() && src[pos] in '0'..'9') pos++
            }
            val token = src.substring(start, pos)
            if (token.isEmpty() || token == "-") throw ParseException("invalid number")
            if (floating) return token.toDoubleOrNull() ?: throw ParseException("invalid number")
            return token.toLongOrNull()
                ?: (token.toDoubleOrNull() ?: throw ParseException("invalid number"))
        }
    }
}
