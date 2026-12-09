package dev.openvm.app.wisp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedInputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Plain-JVM tests of [WispServer] (no Android, no emulator): the server runs on
 * 127.0.0.1 and a minimal hand-rolled RFC 6455 client (raw sockets — unit tests
 * compile against android.jar, which has no java.net.http) speaks the wisp
 * protocol of docs/WISP_BRIDGE.md against a local TCP echo server.
 */
class WispServerTest {

    companion object {
        const val INITIAL_CREDIT = 65536
        const val OP_CONNECT = 1
        const val OP_DATA = 2
        const val OP_CONTINUE = 3
        const val OP_CLOSE = 4
        const val CLOSE_CLEAN = 0x02
        const val CLOSE_CONNECTION_REFUSED = 0x44
        const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    }

    // ------------------------------------------------------------------
    // Minimal WebSocket client (RFC 6455 over a raw Socket)
    // ------------------------------------------------------------------

    /** Blocking client that queues every server binary message for polling. */
    private class WsClient(port: Int) : AutoCloseable {
        private val socket: Socket = Socket("127.0.0.1", port)
        private val input = BufferedInputStream(socket.getInputStream())
        private val frames = LinkedBlockingQueue<ByteArray>()

        init {
            socket.tcpNoDelay = true
            // Every read is bounded: a dead server must fail the test in seconds,
            // not hang the CI job for the whole timeout window.
            socket.soTimeout = 15_000
            val key = java.util.Base64.getEncoder()
                .encodeToString(ByteArray(16) { it.toByte() })
            socket.getOutputStream().write(
                (
                    "GET / HTTP/1.1\r\n" +
                        "Host: 127.0.0.1:$port\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Key: $key\r\n" +
                        "Sec-WebSocket-Version: 13\r\n" +
                        "\r\n"
                    ).toByteArray(Charsets.US_ASCII),
            )
            socket.getOutputStream().flush()
            // Read the 101 response headers byte-by-byte up to the blank line.
            // A BufferedReader would over-read past "\r\n\r\n" and swallow the
            // first bytes of the handshake CONTINUE frame the server sends
            // immediately after the upgrade (they often arrive in the same TCP
            // segment), which made pollWispFrame block on input.read() forever.
            val head = StringBuilder()
            var lastFour = 0
            while (lastFour != 0x0D0A0D0A) {
                val b = input.read()
                if (b < 0) throw AssertionError("handshake EOF")
                head.append(b.toChar())
                lastFour = (lastFour shl 8) or (b and 0xFF)
                if (head.length > 16384) throw AssertionError("handshake header too long")
            }
            val status = head.toString().split("\r\n").firstOrNull() ?: ""
            if (!status.contains("101")) throw AssertionError("handshake failed: $status")
        }

        /** Reads one server (unmasked) binary frame; queues wisp frames. */
        fun pollWispFrame(timeoutSeconds: Long = 5): ByteArray? {
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds)
            while (System.nanoTime() < deadline) {
                frames.poll(100, TimeUnit.MILLISECONDS)?.let { return it }
                // soTimeout bounds each read; a quiet socket just means the
                // deadline check gets another chance.
                val frame = try {
                    readServerFrame()
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                } ?: continue
                when (frame.opcode) {
                    0x2 -> frames.add(frame.payload)
                    0x9 -> sendRawFrame(0xA, frame.payload) // ping -> pong
                    0x8 -> throw AssertionError("server closed the WebSocket")
                }
            }
            return null
        }

        /** Sends one wisp frame inside a masked WS binary message. */
        fun sendWisp(wispFrame: ByteArray) {
            sendRawFrame(0x2, wispFrame)
        }

        fun sendWsClose() {
            sendRawFrame(0x8, ByteArray(2)) // code 1000
        }

        private class RawFrame(val opcode: Int, val payload: ByteArray)

        private fun readServerFrame(): RawFrame? {
            val b0 = input.read()
            if (b0 < 0) return null
            val b1 = input.read()
            if (b1 < 0) return null
            val opcode = b0 and 0x0F
            var len = b1 and 0x7F
            if (len == 126) {
                len = (input.read() shl 8) or input.read()
            } else if (len == 127) {
                // 64-bit length: server relay chunks (64 KiB + 5) use this form.
                var v = 0L
                for (i in 0 until 8) v = (v shl 8) or input.read().toLong()
                len = v.toInt()
            }
            if (b1 and 0x80 != 0) {
                for (i in 0 until 4) input.read() // server frames must be unmasked
            }
            val payload = ByteArray(len)
            var pos = 0
            while (pos < len) {
                val n = input.read(payload, pos, len - pos)
                if (n < 0) return null
                pos += n
            }
            return RawFrame(opcode, payload)
        }

        private fun sendRawFrame(opcode: Int, payload: ByteArray) {
            val mask = byteArrayOf(0x11, 0x22, 0x33, 0x44)
            val header = java.io.ByteArrayOutputStream()
            header.write(0x80 or opcode)
            when {
                payload.size < 126 -> header.write(0x80 or payload.size)
                payload.size < 65536 -> {
                    header.write(0x80 or 126)
                    header.write((payload.size shr 8) and 0xFF)
                    header.write(payload.size and 0xFF)
                }
                else -> {
                    header.write(0x80 or 127)
                    val v = payload.size.toLong()
                    for (i in 7 downTo 0) header.write(((v shr (8 * i)) and 0xFF).toInt())
                }
            }
            header.write(mask)
            val out = socket.getOutputStream()
            out.write(header.toByteArray())
            val masked = ByteArray(payload.size)
            for (i in payload.indices) masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            out.write(masked)
            out.flush()
        }

        override fun close() {
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    // --- wire helpers (mirror of WispFrames, kept local to stay pure) ---

    private fun putU32(target: ByteArray, offset: Int, value: Int) {
        for (i in 0..3) target[offset + i] = ((value shr (8 * i)) and 0xFF).toByte()
    }

    private fun getU32(source: ByteArray, offset: Int): Int {
        var v = 0
        for (i in 0..3) v = v or ((source[offset + i].toInt() and 0xFF) shl (8 * i))
        return v
    }

    private fun wispFrame(op: Int, streamId: Int, payload: ByteArray = ByteArray(0)): ByteArray {
        val out = ByteArray(5 + payload.size)
        out[0] = op.toByte()
        putU32(out, 1, streamId)
        payload.copyInto(out, 5)
        return out
    }

    private fun connectPayload(port: Int, host: String): ByteArray {
        val hostBytes = host.toByteArray(Charsets.UTF_8)
        val out = ByteArray(3 + hostBytes.size)
        out[0] = 1 // TCP
        out[1] = (port and 0xFF).toByte()
        out[2] = ((port shr 8) and 0xFF).toByte()
        hostBytes.copyInto(out, 3)
        return out
    }

    private fun dataFrame(streamId: Int, text: String): ByteArray =
        wispFrame(OP_DATA, streamId, text.toByteArray(Charsets.UTF_8))

    private fun frameText(frame: ByteArray): String =
        String(frame, 5, frame.size - 5, Charsets.UTF_8)

    /** TCP echo server: every received byte is echoed back. */
    private fun startEchoServer(): ServerSocket {
        val server = ServerSocket(0, 8, java.net.InetAddress.getByName("127.0.0.1"))
        Thread({
            while (!server.isClosed) {
                val client = try {
                    server.accept()
                } catch (_: Exception) {
                    return@Thread
                }
                Thread {
                    try {
                        client.getInputStream().copyTo(client.getOutputStream())
                    } catch (_: Exception) {
                    } finally {
                        try {
                            client.close()
                        } catch (_: Exception) {
                        }
                    }
                }.apply { isDaemon = true }.start()
            }
        }, "echo-accept").apply { isDaemon = true }.start()
        return server
    }

    /** The handshake CONTINUE(0, credit) the server sends right after the upgrade. */
    private fun assertHandshakeContinue(client: WsClient) {
        val frame = client.pollWispFrame()
            ?: throw AssertionError("no handshake CONTINUE received")
        assertEquals("opcode CONTINUE", OP_CONTINUE, frame[0].toInt())
        assertEquals("stream 0", 0, getU32(frame, 1))
        assertEquals("initial credit", INITIAL_CREDIT, getU32(frame, 5))
    }

    @Test(timeout = 30_000L)  // CI safety: no single wisp test may hang the job
    fun relaysTcpBothWaysAndTearsDownCleanly() {
        val echo = startEchoServer()
        val server = WispServer()
        server.start()
        WsClient(server.port).use { client ->
            try {
                assertTrue(server.port > 0)
                assertHandshakeContinue(client)

                // CONNECT → accept CONTINUE
                client.sendWisp(wispFrame(OP_CONNECT, 7, connectPayload(echo.localPort, "127.0.0.1")))
                val accept = client.pollWispFrame()
                    ?: throw AssertionError("no accept CONTINUE received")
                assertEquals("opcode CONTINUE", OP_CONTINUE, accept[0].toInt())
                assertEquals("stream id", 7, getU32(accept, 1))
                assertEquals("accept credit", INITIAL_CREDIT, getU32(accept, 5))

                // DATA → echo → DATA back
                client.sendWisp(dataFrame(7, "halo-openvm"))
                val back = client.pollWispFrame()
                    ?: throw AssertionError("no echoed DATA received")
                assertEquals("opcode DATA", OP_DATA, back[0].toInt())
                assertEquals("stream id", 7, getU32(back, 1))
                assertEquals("echoed payload", "halo-openvm", frameText(back))

                // Client-initiated clean close: no CLOSE reply, but a NEW stream works.
                client.sendWisp(wispFrame(OP_CLOSE, 7, byteArrayOf(CLOSE_CLEAN.toByte())))
                client.sendWisp(wispFrame(OP_CONNECT, 9, connectPayload(echo.localPort, "127.0.0.1")))
                val accept2 = client.pollWispFrame()
                    ?: throw AssertionError("server unusable after clean close")
                assertEquals("second stream accepted", 9, getU32(accept2, 1))
                assertEquals("second opcode CONTINUE", OP_CONTINUE, accept2[0].toInt())

                // Final clean close of the whole WebSocket connection.
                client.sendWsClose()
            } finally {
                server.stop()
                try {
                    echo.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    @Test(timeout = 30_000L)  // CI safety: no single wisp test may hang the job
    fun refusedConnectionYieldsCloseReason44() {
        // Grab a free port, then release it: connecting there is refused.
        val probe = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val refusedPort = probe.localPort
        probe.close()

        val server = WispServer()
        server.start()
        WsClient(server.port).use { client ->
            try {
                assertHandshakeContinue(client)
                client.sendWisp(wispFrame(OP_CONNECT, 3, connectPayload(refusedPort, "127.0.0.1")))
                val close = client.pollWispFrame()
                    ?: throw AssertionError("no CLOSE for refused connection")
                assertEquals("opcode CLOSE", OP_CLOSE, close[0].toInt())
                assertEquals("stream id", 3, getU32(close, 1))
                assertEquals("refused reason", CLOSE_CONNECTION_REFUSED, close[5].toInt() and 0xFF)
            } finally {
                server.stop()
            }
        }
    }

    @Test(timeout = 30_000L)  // CI safety: no single wisp test may hang the job
    fun destinationEofSendsCleanClose() {
        // A destination that accepts and immediately closes: the relay must
        // answer EOF with CLOSE(0x02) per docs/WISP_BRIDGE.md §7.
        val dying = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        Thread({
            val client = try {
                dying.accept()
            } catch (_: Exception) {
                return@Thread
            }
            try {
                client.close()
            } catch (_: Exception) {
            }
        }, "dying-accept").apply { isDaemon = true }.start()

        val server = WispServer()
        server.start()
        WsClient(server.port).use { client ->
            try {
                assertHandshakeContinue(client)
                client.sendWisp(wispFrame(OP_CONNECT, 5, connectPayload(dying.localPort, "127.0.0.1")))
                var close: ByteArray? = null
                // The accept CONTINUE may arrive first; poll until the CLOSE shows up.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (System.nanoTime() < deadline) {
                    val frame = client.pollWispFrame(1) ?: continue
                    if (frame[0].toInt() == OP_CLOSE && getU32(frame, 1) == 5) {
                        close = frame
                        break
                    }
                }
                assertNotNull("no clean CLOSE after destination EOF", close)
                assertEquals("clean close reason", CLOSE_CLEAN, close!![5].toInt() and 0xFF)
            } finally {
                server.stop()
                try {
                    dying.close()
                } catch (_: Exception) {
                }
            }
        }
    }
}
