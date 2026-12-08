package dev.openvm.app.bridge

import dev.openvm.app.config.OpenVmConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

/**
 * Plain-JVM mirror test of the JSON bridge codec (SPEC.md section 2). Verifies the exact
 * wire format per message type, encode/decode round trips for every variant, strict
 * rejection of malformed input, and base64 UTF-8 correctness for terminal output.
 */
class BridgeCodecTest {

    /** Encodes and re-decodes a message, asserting round-trip equality. */
    private fun roundTrip(msg: BridgeMessage): BridgeMessage {
        val decoded = BridgeCodec.decode(BridgeCodec.encode(msg))
        assertEquals(msg, decoded)
        return decoded!!
    }

    // ---------- exact wire format ----------

    @Test
    fun encode_input_exactJson() {
        assertEquals(
            "{\"t\":\"input\",\"data\":\"ls -la\"}",
            BridgeCodec.encode(BridgeMessage.Input("ls -la")),
        )
    }

    @Test
    fun encode_resize_exactJson() {
        assertEquals(
            "{\"t\":\"resize\",\"cols\":80,\"rows\":24}",
            BridgeCodec.encode(BridgeMessage.Resize(80, 24)),
        )
    }

    @Test
    fun encode_exec_exactJson() {
        assertEquals(
            "{\"t\":\"exec\",\"file\":\"python3\",\"args\":[\"--version\"]}",
            BridgeCodec.encode(BridgeMessage.Exec("python3", listOf("--version"))),
        )
        assertEquals(
            "{\"t\":\"exec\",\"file\":\"sh\",\"args\":[]}",
            BridgeCodec.encode(BridgeMessage.Exec("sh", emptyList())),
        )
    }

    @Test
    fun encode_stop_ping_pong_ready_exactJson() {
        assertEquals("{\"t\":\"stop\"}", BridgeCodec.encode(BridgeMessage.Stop))
        assertEquals("{\"t\":\"ping\"}", BridgeCodec.encode(BridgeMessage.Ping))
        assertEquals("{\"t\":\"pong\"}", BridgeCodec.encode(BridgeMessage.Pong))
        assertEquals("{\"t\":\"ready\"}", BridgeCodec.encode(BridgeMessage.Ready))
    }

    @Test
    fun encode_out_exactJson() {
        assertEquals(
            "{\"t\":\"out\",\"data\":\"aGFsbw==\"}",
            BridgeCodec.encode(BridgeMessage.Out("aGFsbw==")),
        )
    }

    @Test
    fun encode_exit_withCodeAndWithNull() {
        assertEquals("{\"t\":\"exit\",\"code\":0}", BridgeCodec.encode(BridgeMessage.Exit(0)))
        assertEquals("{\"t\":\"exit\",\"code\":137}", BridgeCodec.encode(BridgeMessage.Exit(137)))
        assertEquals("{\"t\":\"exit\",\"code\":null}", BridgeCodec.encode(BridgeMessage.Exit(null)))
    }

    @Test
    fun encode_status_exactJson() {
        assertEquals(
            "{\"t\":\"status\",\"state\":\"booting\",\"progress\":42,\"message\":\"Memuat distro...\"}",
            BridgeCodec.encode(BridgeMessage.Status("booting", 42, "Memuat distro...")),
        )
    }

    @Test
    fun encode_log_escapesControlCharsAndQuotes() {
        assertEquals(
            "{\"t\":\"log\",\"line\":\"baris\\n\\\"kutip\\\"\\ttab\"}",
            BridgeCodec.encode(BridgeMessage.Log("baris\n\"kutip\"\ttab")),
        )
    }

    @Test
    fun encode_config_embedsConfigJsonAndNull() {
        assertEquals(
            "{\"t\":\"config\",\"config\":null}",
            BridgeCodec.encode(BridgeMessage.Config(null)),
        )
        assertEquals(
            "{\"t\":\"config\",\"config\":{\"ramMiB\":1024,\"cpus\":2,\"fontSize\":16," +
                "\"autoStartOnBoot\":true,\"keepScreenOn\":true," +
                "\"agentBrowserEndpoint\":\"https://example.com\"}}",
            BridgeCodec.encode(
                BridgeMessage.Config(
                    OpenVmConfig(
                        ramMiB = 1024,
                        cpus = 2,
                        fontSize = 16,
                        autoStartOnBoot = true,
                        keepScreenOn = true,
                        agentBrowserEndpoint = "https://example.com",
                    ),
                ),
            ),
        )
    }

    // ---------- round trips (every variant) ----------

    @Test
    fun roundTrip_input_resize_exec_stop_ping() {
        assertEquals("pwd", (roundTrip(BridgeMessage.Input("pwd")) as BridgeMessage.Input).data)
        assertEquals(
            BridgeMessage.Resize(120, 40),
            roundTrip(BridgeMessage.Resize(120, 40)),
        )
        assertEquals(
            BridgeMessage.Exec("opencode", listOf("--version")),
            roundTrip(BridgeMessage.Exec("opencode", listOf("--version"))),
        )
        assertEquals(
            BridgeMessage.Exec("sh", listOf("-c", "echo \"hai dunia\"")),
            roundTrip(BridgeMessage.Exec("sh", listOf("-c", "echo \"hai dunia\""))),
        )
        assertEquals(BridgeMessage.Stop, roundTrip(BridgeMessage.Stop))
        assertEquals(BridgeMessage.Ping, roundTrip(BridgeMessage.Ping))
    }

    @Test
    fun roundTrip_out_exit_status_log() {
        assertEquals(
            BridgeMessage.Out("aGVsbG8gdGVybWluYWw="),
            roundTrip(BridgeMessage.Out("aGVsbG8gdGVybWluYWw=")),
        )
        assertEquals(BridgeMessage.Exit(0), roundTrip(BridgeMessage.Exit(0)))
        assertEquals(BridgeMessage.Exit(null), roundTrip(BridgeMessage.Exit(null)))
        assertEquals(
            BridgeMessage.Status("error", 100, "Gagal memuat distro"),
            roundTrip(BridgeMessage.Status("error", 100, "Gagal memuat distro")),
        )
        assertEquals(
            BridgeMessage.Log("boots selesai"),
            roundTrip(BridgeMessage.Log("boots selesai")),
        )
    }

    @Test
    fun roundTrip_pong_ready_config() {
        assertEquals(BridgeMessage.Pong, roundTrip(BridgeMessage.Pong))
        assertEquals(BridgeMessage.Ready, roundTrip(BridgeMessage.Ready))
        assertEquals(
            BridgeMessage.Config(OpenVmConfig.DEFAULT),
            roundTrip(BridgeMessage.Config(OpenVmConfig.DEFAULT)),
        )
        assertEquals(
            BridgeMessage.Config(null),
            roundTrip(BridgeMessage.Config(null)),
        )
    }

    @Test
    fun roundTrip_logWithStringEscapes() {
        val line = "ketik \"enter\" untuk kirim\nbaris kedua\\jalur\tSelesai."
        assertEquals(line, (roundTrip(BridgeMessage.Log(line)) as BridgeMessage.Log).line)
    }

    // ---------- decode failures ----------

    @Test
    fun decode_malformedJsonYieldsNull() {
        assertNull(BridgeCodec.decode(""))
        assertNull(BridgeCodec.decode("not json"))
        assertNull(BridgeCodec.decode("{"))
        assertNull(BridgeCodec.decode("[1,2,3]"))
        assertNull(BridgeCodec.decode("{\"t\":\"stop\"} trailing garbage"))
        assertNull(BridgeCodec.decode("{\"t\":\"input\",\"data\":}"))
    }

    @Test
    fun decode_missingOrUnknownTYieldsNull() {
        assertNull(BridgeCodec.decode("{\"data\":\"x\"}"))
        assertNull(BridgeCodec.decode("{\"t\":\"mystery\"}"))
        assertNull(BridgeCodec.decode("{\"t\":123}"))
    }

    @Test
    fun decode_missingRequiredFieldsYieldsNull() {
        assertNull(BridgeCodec.decode("{\"t\":\"input\"}"))
        assertNull(BridgeCodec.decode("{\"t\":\"input\",\"data\":123}"))
        assertNull(BridgeCodec.decode("{\"t\":\"resize\",\"cols\":80}"))
        assertNull(BridgeCodec.decode("{\"t\":\"resize\",\"cols\":\"80\",\"rows\":24}"))
        assertNull(BridgeCodec.decode("{\"t\":\"exec\"}"))
        assertNull(BridgeCodec.decode("{\"t\":\"out\"}"))
        assertNull(BridgeCodec.decode("{\"t\":\"log\"}"))
        assertNull(BridgeCodec.decode("{\"t\":\"status\"}"))
        assertNull(BridgeCodec.decode("{\"t\":\"status\",\"state\":\"booting\"}"))
    }

    @Test
    fun decode_tolerantCases() {
        // exit without code -> Exit(null)
        assertEquals(BridgeMessage.Exit(null), BridgeCodec.decode("{\"t\":\"exit\"}"))
        // exec without args -> empty argument list
        assertEquals(
            BridgeMessage.Exec("uname", emptyList()),
            BridgeCodec.decode("{\"t\":\"exec\",\"file\":\"uname\"}"),
        )
        // status without message -> empty message
        assertEquals(
            BridgeMessage.Status("running", 100, ""),
            BridgeCodec.decode("{\"t\":\"status\",\"state\":\"running\",\"progress\":100}"),
        )
        // integral doubles are accepted as integers
        assertEquals(
            BridgeMessage.Resize(100, 30),
            BridgeCodec.decode("{\"t\":\"resize\",\"cols\":100.0,\"rows\":30.0}"),
        )
    }

    @Test
    fun decode_configVariants() {
        assertEquals(
            BridgeMessage.Config(null),
            BridgeCodec.decode("{\"t\":\"config\"}"),
        )
        assertEquals(
            BridgeMessage.Config(null),
            BridgeCodec.decode("{\"t\":\"config\",\"config\":null}"),
        )
        val decoded = BridgeCodec.decode(
            "{\"t\":\"config\",\"config\":{\"ramMiB\":256,\"cpus\":4,\"fontSize\":12," +
                "\"autoStartOnBoot\":false,\"keepScreenOn\":true," +
                "\"agentBrowserEndpoint\":\"http://127.0.0.1:9223\"}}",
        ) as BridgeMessage.Config
        assertEquals(
            OpenVmConfig(
                ramMiB = 256,
                cpus = 4,
                fontSize = 12,
                autoStartOnBoot = false,
                keepScreenOn = true,
                agentBrowserEndpoint = "http://127.0.0.1:9223",
            ),
            decoded.config,
        )
        // Invalid embedded config object falls back to the defaults, not to null.
        val lenient = BridgeCodec.decode(
            "{\"t\":\"config\",\"config\":{\"ramMiB\":\"bukan angka\"}}",
        ) as BridgeMessage.Config
        assertEquals(OpenVmConfig.DEFAULT, lenient.config)
    }

    // ---------- base64 UTF-8 correctness ----------

    @Test
    fun out_base64RoundTrip_asciiText() {
        val text = "Halo, dunia!"
        val b64 = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
        val decoded = roundTrip(BridgeMessage.Out(b64)) as BridgeMessage.Out
        assertEquals(text, String(Base64.getDecoder().decode(decoded.dataBase64), Charsets.UTF_8))
    }

    @Test
    fun out_base64RoundTrip_indonesianTextAndEmoji() {
        val text = "Terminal siap: ketik perintah lalu tekan Enter. 🚀 (pesan uji UTF-8)"
        val b64 = Base64.getEncoder().encodeToString(text.toByteArray(Charsets.UTF_8))
        val encoded = BridgeCodec.encode(BridgeMessage.Out(b64))
        // The base64 payload itself is pure ASCII on the wire.
        assertTrue(encoded.toByteArray(Charsets.US_ASCII).contentEquals(encoded.toByteArray()))
        val decoded = BridgeCodec.decode(encoded) as BridgeMessage.Out
        assertEquals(text, String(Base64.getDecoder().decode(decoded.dataBase64), Charsets.UTF_8))
    }

    @Test
    fun out_engineEncodedLine_decodesToRawUtf8Bytes() {
        // Simulates the engine sending terminal bytes: UTF-8 -> base64 -> JSON line.
        val bytes = "Halo dari VM! 🚀".toByteArray(Charsets.UTF_8)
        val line = "{\"t\":\"out\",\"data\":\"" +
            Base64.getEncoder().encodeToString(bytes) + "\"}"
        val decoded = BridgeCodec.decode(line) as BridgeMessage.Out
        assertTrue(bytes.contentEquals(Base64.getDecoder().decode(decoded.dataBase64)))
        assertEquals("Halo dari VM! 🚀", String(Base64.getDecoder().decode(decoded.dataBase64), Charsets.UTF_8))
    }
}
