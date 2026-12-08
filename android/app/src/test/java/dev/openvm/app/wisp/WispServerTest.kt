package dev.openvm.app.wisp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Plain-JVM tests of [WispServer] (no Android, no emulator): the server runs on
 * 127.0.0.1 and a `java.net.http` WebSocket client speaks the wisp protocol of
 * docs/WISP_BRIDGE.md against a local TCP echo server.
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
    }

    /** Listener that queues every binary (wisp) message for polling. */
    private class QueueListener : WebSocket.Listener {
        val frames = LinkedBlockingQueue<ByteArray>()
        val closed = CompletableFuture<String>()

        override fun onBinary(webSocket: WebSocket, data: ByteBuffer): CompletionStage<*>? {
            val bytes = ByteArray(data.remaining())
            data.get(bytes)
            frames.add(bytes)
            webSocket.request(1)
            return null
        }

        override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
            closed.complete(reason)
            return null
        }

        override fun onError(webSocket: WebSocket, error: Throwable): CompletionStage<*>? {
            closed.completeExceptionally(error)
            return null
        }
    }

    // --- tiny wire helpers (mirror of WispFrames, kept local to stay pure) ---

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

    private fun connectWisp(server: WispServer): Pair<WebSocket, QueueListener> {
        val listener = QueueListener()
        val ws = HttpClient.newHttpClient()
            .newWebSocketBuilder()
            .buildAsync(URI("ws://127.0.0.1:${server.port}/"), listener)
            .get(5, TimeUnit.SECONDS)
        return Pair(ws, listener)
    }

    /** The handshake CONTINUE(0, credit) the server sends right after the upgrade. */
    private fun assertHandshakeContinue(listener: QueueListener) {
        val frame = listener.frames.poll(5, TimeUnit.SECONDS)
            ?: throw AssertionError("no handshake CONTINUE received")
        assertEquals("opcode CONTINUE", OP_CONTINUE, frame[0].toInt())
        assertEquals("stream 0", 0, getU32(frame, 1))
        assertEquals("initial credit", INITIAL_CREDIT, getU32(frame, 5))
    }

    @Test
    fun relaysTcpBothWaysAndTearsDownCleanly() {
        val echo = startEchoServer()
        val server = WispServer()
        server.start()
        try {
            assertTrue(server.port > 0)
            val (ws, listener) = connectWisp(server)
            assertHandshakeContinue(listener)

            // CONNECT → accept CONTINUE
            ws.sendBinary(ByteBuffer.wrap(wispFrame(OP_CONNECT, 7, connectPayload(echo.localPort, "127.0.0.1"))), true)
                .get(5, TimeUnit.SECONDS)
            val accept = listener.frames.poll(5, TimeUnit.SECONDS)
                ?: throw AssertionError("no accept CONTINUE received")
            assertEquals("opcode CONTINUE", OP_CONTINUE, accept[0].toInt())
            assertEquals("stream id", 7, getU32(accept, 1))
            assertEquals("accept credit", INITIAL_CREDIT, getU32(accept, 5))

            // DATA → echo → DATA back
            ws.sendBinary(ByteBuffer.wrap(dataFrame(7, "halo-openvm")), true).get(5, TimeUnit.SECONDS)
            val back = listener.frames.poll(5, TimeUnit.SECONDS)
                ?: throw AssertionError("no echoed DATA received")
            assertEquals("opcode DATA", OP_DATA, back[0].toInt())
            assertEquals("stream id", 7, getU32(back, 1))
            assertEquals("echoed payload", "halo-openvm", frameText(back))

            // Client-initiated clean close: no CLOSE reply, but a NEW stream works.
            ws.sendBinary(ByteBuffer.wrap(wispFrame(OP_CLOSE, 7, byteArrayOf(CLOSE_CLEAN.toByte()))), true)
                .get(5, TimeUnit.SECONDS)
            ws.sendBinary(ByteBuffer.wrap(wispFrame(OP_CONNECT, 9, connectPayload(echo.localPort, "127.0.0.1"))), true)
                .get(5, TimeUnit.SECONDS)
            val accept2 = listener.frames.poll(5, TimeUnit.SECONDS)
                ?: throw AssertionError("server unusable after clean close")
            assertEquals("second stream accepted", 9, getU32(accept2, 1))
            assertEquals("second opcode CONTINUE", OP_CONTINUE, accept2[0].toInt())

            // Final clean close of the whole connection.
            val closeDone = ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS)
            assertNotNull(closeDone)
        } finally {
            server.stop()
            try {
                echo.close()
            } catch (_: Exception) {
            }
        }
    }

    @Test
    fun refusedConnectionYieldsCloseReason44() {
        // Grab a free port, then release it: connecting there is refused.
        val probe = ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))
        val refusedPort = probe.localPort
        probe.close()

        val server = WispServer()
        server.start()
        try {
            val (ws, listener) = connectWisp(server)
            assertHandshakeContinue(listener)
            ws.sendBinary(ByteBuffer.wrap(wispFrame(OP_CONNECT, 3, connectPayload(refusedPort, "127.0.0.1"))), true)
                .get(5, TimeUnit.SECONDS)
            val close = listener.frames.poll(5, TimeUnit.SECONDS)
                ?: throw AssertionError("no CLOSE for refused connection")
            assertEquals("opcode CLOSE", OP_CLOSE, close[0].toInt())
            assertEquals("stream id", 3, getU32(close, 1))
            assertEquals("refused reason", CLOSE_CONNECTION_REFUSED, close[5].toInt() and 0xFF)
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS)
        } finally {
            server.stop()
        }
    }

    @Test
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
        try {
            val (ws, listener) = connectWisp(server)
            assertHandshakeContinue(listener)
            ws.sendBinary(ByteBuffer.wrap(wispFrame(OP_CONNECT, 5, connectPayload(dying.localPort, "127.0.0.1"))), true)
                .get(5, TimeUnit.SECONDS)
            var close: ByteArray? = null
            // The accept CONTINUE may arrive first; poll until the CLOSE shows up.
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (System.nanoTime() < deadline) {
                val frame = listener.frames.poll(1, TimeUnit.SECONDS) ?: continue
                if (frame[0].toInt() == OP_CLOSE && getU32(frame, 1) == 5) {
                    close = frame
                    break
                }
            }
            assertNotNull("no clean CLOSE after destination EOF", close)
            assertEquals("clean close reason", CLOSE_CLEAN, close!![5].toInt() and 0xFF)
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(5, TimeUnit.SECONDS)
        } finally {
            server.stop()
            try {
                dying.close()
            } catch (_: Exception) {
            }
        }
    }
}
