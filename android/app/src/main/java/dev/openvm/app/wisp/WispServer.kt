package dev.openvm.app.wisp

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.PortUnreachableException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * On-device Wisp relay: an RFC 6455 WebSocket server on 127.0.0.1 that speaks the
 * wisp protocol documented in docs/WISP_BRIDGE.md and relays guest streams to real
 * TCP sockets (and UDP datagrams). Pure JVM: no android.* imports, so the class is
 * unit-testable on a plain JVM (see WispServerTest).
 *
 * Wire summary (docs/WISP_BRIDGE.md is authoritative):
 *  - frame: opcode u8 | streamId u32 LE | payload
 *  - opcodes: 1 CONNECT, 2 DATA, 3 CONTINUE, 4 CLOSE
 *  - CONNECT payload: type u8 (1 TCP / 2 UDP), port u16 LE, host UTF-8
 *  - after upgrade the server sends CONTINUE(streamId=0, credit=65536); the client
 *    applies that credit to every stream and sends DATA only while credit > 0.
 *  - CONTINUE payload replaces the client's credit; the server re-grants after
 *    REFILL_THRESHOLD consumed packets. UDP is never credit-gated.
 *  - CLOSE reason 0x02 is a clean close; 0x41 invalid info, 0x42 host unreachable,
 *    0x43 connect timeout, 0x44 refused, 0x49 throttled, 0x03 network error.
 */
class WispServer(private val maxStreams: Int = DEFAULT_MAX_STREAMS) {

    companion object {
        const val DEFAULT_MAX_STREAMS = 16
        const val INITIAL_CREDIT = 65536
        const val REFILL_THRESHOLD = 1024
        const val CONNECT_TIMEOUT_MS = 10_000
        const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        const val MAX_INBOUND_FRAME = 1 shl 20
        const val MAX_PENDING_BYTES = 1 shl 20
        const val RELAY_CHUNK = 64 * 1024
        const val MAX_DATAGRAM = 65536

        const val OP_CONNECT = 1
        const val OP_DATA = 2
        const val OP_CONTINUE = 3
        const val OP_CLOSE = 4

        const val WISP_TCP = 1
        const val WISP_UDP = 2

        const val CLOSE_UNSPECIFIED = 0x01
        const val CLOSE_CLEAN = 0x02
        const val CLOSE_NETWORK_ERROR = 0x03
        const val CLOSE_INVALID_INFO = 0x41
        const val CLOSE_HOST_UNREACHABLE = 0x42
        const val CLOSE_CONNECT_TIMEOUT = 0x43
        const val CLOSE_CONNECTION_REFUSED = 0x44
        const val CLOSE_THROTTLED = 0x49

        const val WS_OP_CONTINUATION = 0x0
        const val WS_OP_TEXT = 0x1
        const val WS_OP_BINARY = 0x2
        const val WS_OP_CLOSE = 0x8
        const val WS_OP_PING = 0x9
        const val WS_OP_PONG = 0xA

        const val WS_CLOSE_NORMAL = 1000
        const val WS_CLOSE_PROTOCOL_ERROR = 1002
        const val WS_CLOSE_TOO_BIG = 1009
        const val WS_CLOSE_INTERNAL = 1011
    }

    private val running = AtomicBoolean(false)
    private val serverSocket = ServerSocket()

    /** Port the server listens on; -1 before start(). */
    var port: Int = -1
        private set

    private val connections = ConcurrentHashMap<Int, WsConnection>()
    private val nextConnId = AtomicInteger(0)
    private val acceptThread = Thread({ acceptLoop() }, "wisp-accept")

    /** Binds 127.0.0.1 on a free ephemeral port and starts accepting. */
    fun start() {
        check(running.compareAndSet(false, true)) { "WispServer already running" }
        serverSocket.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 8)
        port = serverSocket.localPort
        acceptThread.isDaemon = true
        acceptThread.start()
    }

    /** Stops accepting, tears down every connection and stream, releases the port. */
    fun stop() {
        if (!running.compareAndSet(true, false)) return
        port = -1
        try {
            serverSocket.close()
        } catch (_: IOException) {
        }
        for (conn in connections.values.toTypedArray()) conn.shutdown()
        acceptThread.interrupt()
    }

    private fun acceptLoop() {
        while (running.get()) {
            val socket = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            val conn = WsConnection(nextConnId.incrementAndGet(), socket)
            connections[conn.id] = conn
            Thread({
                try {
                    conn.serve()
                } finally {
                    connections.remove(conn.id)
                }
            }, "wisp-conn-${conn.id}").apply { isDaemon = true }.start()
        }
    }

    // ---------------------------------------------------------------------
    // Per-connection state
    // ---------------------------------------------------------------------

    private inner class WsConnection(val id: Int, private val socket: Socket) {
        private val streams = ConcurrentHashMap<Int, Stream>()
        private val outputLock = Any()
        private var output: OutputStream? = null
        private val alive = AtomicBoolean(true)

        fun serve() {
            socket.tcpNoDelay = true
            try {
                if (!performHandshake()) return
                val input = socket.getInputStream()
                output = socket.getOutputStream().also { sendHandshakeContinue(it) }
                readFrames(input)
            } catch (_: IOException) {
                // transport died: fall through to teardown
            } finally {
                shutdown()
            }
        }

        /** Blocking accept loop over wisp frames until the socket fails. */
        private fun readFrames(input: InputStream) {
            val fragments = ArrayList<ByteArray>()
            while (alive.get()) {
                val b0 = input.read()
                if (b0 < 0) break
                val b1 = input.read()
                if (b1 < 0) break
                val fin = b0 and 0x80 != 0
                val opcode = b0 and 0x0F
                if (b0 and 0x70 != 0) { // RSV bits must be zero (no extensions negotiated)
                    protocolError(WS_CLOSE_PROTOCOL_ERROR)
                    return
                }
                val masked = b1 and 0x80 != 0
                var len = b1 and 0x7F
                when (len) {
                    126 -> len = readU16(input)
                    127 -> {
                        val v = readU64(input)
                        if (v > MAX_INBOUND_FRAME) {
                            protocolError(WS_CLOSE_TOO_BIG)
                            return
                        }
                        len = v.toInt()
                    }
                }
                if (len > MAX_INBOUND_FRAME) {
                    protocolError(WS_CLOSE_TOO_BIG)
                    return
                }
                val maskKey = IntArray(4)
                if (masked) {
                    for (i in 0 until 4) {
                        val m = input.read()
                        if (m < 0) throw EOFException("mask truncated")
                        maskKey[i] = m
                    }
                }
                val payload = ByteArray(len)
                readFully(input, payload)
                if (masked) unmask(payload, maskKey)

                when (opcode) {
                    WS_OP_CONTINUATION -> {
                        fragments.add(payload)
                        if (fragments.size * MAX_INBOUND_FRAME > MAX_INBOUND_FRAME) {
                            protocolError(WS_CLOSE_TOO_BIG)
                            return
                        }
                        if (fin) {
                            val assembled = join(fragments)
                            fragments.clear()
                            handleWispFrame(assembled)
                        }
                    }
                    WS_OP_BINARY -> handleWispFrame(payload)
                    WS_OP_TEXT -> {
                        // unkernel only sends binary; ignore stray text frames
                        if (fin) fragments.clear()
                    }
                    WS_OP_PING -> sendFrame(WS_OP_PONG, payload)
                    WS_OP_PONG -> {}
                    WS_OP_CLOSE -> {
                        sendFrame(WS_OP_CLOSE, payload.copyOfRange(0, minOf(payload.size, 2)))
                        return
                    }
                    else -> {
                        protocolError(WS_CLOSE_PROTOCOL_ERROR)
                        return
                    }
                }
            }
        }

        private fun handleWispFrame(msg: ByteArray) {
            if (msg.size < 5) return
            val op = msg[0].toInt() and 0xFF
            val streamId = (msg[1].toInt() and 0xFF) or
                ((msg[2].toInt() and 0xFF) shl 8) or
                ((msg[3].toInt() and 0xFF) shl 16) or
                ((msg[4].toInt() and 0xFF) shl 24)
            val payload = if (msg.size > 5) msg.copyOfRange(5, msg.size) else ByteArray(0)
            when (op) {
                OP_CONNECT -> onConnect(streamId, payload)
                OP_DATA -> onData(streamId, payload)
                OP_CONTINUE -> {} // server direction only; ignore from client
                OP_CLOSE -> onCloseFrame(streamId)
            }
        }

        // -----------------------------------------------------------------
        // Wisp stream handling
        // -----------------------------------------------------------------

        private fun onConnect(streamId: Int, payload: ByteArray) {
            if (streamId == 0 || payload.size < 4) {
                closeStream(streamId, CLOSE_INVALID_INFO, reply = streamId != 0)
                return
            }
            val type = payload[0].toInt() and 0xFF
            val dstPort = (payload[1].toInt() and 0xFF) or ((payload[2].toInt() and 0xFF) shl 8)
            val host = String(payload, 3, payload.size - 3, StandardCharsets.UTF_8)
            if ((type != WISP_TCP && type != WISP_UDP) ||
                dstPort < 1 || dstPort > 65535 ||
                host.isEmpty() || host.length > 255
            ) {
                closeStream(streamId, CLOSE_INVALID_INFO)
                return
            }
            if (streams.size >= maxStreams) {
                closeStream(streamId, CLOSE_THROTTLED)
                return
            }
            val stream = Stream(streamId, type == WISP_UDP, host, dstPort)
            if (streams.putIfAbsent(streamId, stream) != null) {
                closeStream(streamId, CLOSE_INVALID_INFO)
                return
            }
            val worker = Thread({
                if (stream.udp) openUdp(stream) else openTcp(stream)
            }, "wisp-dial-$streamId")
            worker.isDaemon = true
            worker.start()
        }

        private fun openTcp(stream: Stream) {
            val socket = Socket()
            try {
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress(stream.host, stream.port), CONNECT_TIMEOUT_MS)
            } catch (e: UnknownHostException) {
                streams.remove(stream.id)
                sendWispClose(stream.id, CLOSE_HOST_UNREACHABLE)
                return
            } catch (e: SocketTimeoutException) {
                streams.remove(stream.id)
                sendWispClose(stream.id, CLOSE_CONNECT_TIMEOUT)
                return
            } catch (e: IOException) {
                streams.remove(stream.id)
                sendWispClose(stream.id, CLOSE_CONNECTION_REFUSED)
                return
            }
            if (!alive.get() || stream.closed) {
                // The client closed the stream while the dial was in flight:
                // never answer a dead stream with an accept CONTINUE.
                try {
                    socket.close()
                } catch (_: IOException) {
                }
                streams.remove(stream.id)
                return
            }
            stream.tcpSocket = socket
            stream.tcpOut = socket.getOutputStream()
            // Accept reply: grant the initial send credit, then release buffered data.
            sendWispContinue(stream.id, INITIAL_CREDIT)
            flushPending(stream)
            stream.open = true
            try {
                val input = socket.getInputStream()
                val buf = ByteArray(RELAY_CHUNK)
                while (alive.get() && !stream.closed) {
                    val n = input.read(buf)
                    if (n < 0) {
                        closeStream(stream.id, CLOSE_CLEAN)
                        return
                    }
                    if (n > 0) sendWispData(stream.id, buf, n)
                }
            } catch (_: IOException) {
                closeStream(stream.id, if (stream.closed) -1 else CLOSE_NETWORK_ERROR)
            }
        }

        private fun openUdp(stream: Stream) {
            val socket = DatagramSocket(null)
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(InetAddress.getByName("0.0.0.0"), 0))
                socket.connect(InetSocketAddress(stream.host, stream.port))
            } catch (e: UnknownHostException) {
                streams.remove(stream.id)
                sendWispClose(stream.id, CLOSE_HOST_UNREACHABLE)
                return
            } catch (e: IOException) {
                streams.remove(stream.id)
                sendWispClose(stream.id, CLOSE_CONNECTION_REFUSED)
                return
            }
            if (!alive.get() || stream.closed) {
                socket.close()
                streams.remove(stream.id)
                return
            }
            stream.udpSocket = socket
            stream.open = true
            try {
                val buf = ByteArray(MAX_DATAGRAM)
                val packet = DatagramPacket(buf, buf.size)
                while (alive.get() && !stream.closed) {
                    socket.receive(packet)
                    sendWispData(stream.id, packet.data, packet.length)
                }
            } catch (e: PortUnreachableException) {
                closeStream(stream.id, if (stream.closed) -1 else CLOSE_CONNECTION_REFUSED)
            } catch (_: IOException) {
                closeStream(stream.id, if (stream.closed) -1 else CLOSE_NETWORK_ERROR)
            }
        }

        private fun onData(streamId: Int, payload: ByteArray) {
            val stream = streams[streamId] ?: return
            if (stream.closed) return
            if (stream.udp) {
                val socket = stream.udpSocket ?: return
                try {
                    socket.send(DatagramPacket(payload, payload.size))
                } catch (e: PortUnreachableException) {
                    closeStream(streamId, CLOSE_CONNECTION_REFUSED)
                } catch (_: IOException) {
                    closeStream(streamId, CLOSE_NETWORK_ERROR)
                }
                return
            }
            if (!stream.open) {
                synchronized(stream.pendingLock) {
                    if (stream.pendingBytes + payload.size > MAX_PENDING_BYTES) {
                        stream.pendingOverflow = true
                        return
                    }
                    stream.pending.add(payload)
                    stream.pendingBytes += payload.size
                }
                return
            }
            val out = stream.tcpOut ?: return
            try {
                out.write(payload)
                out.flush()
            } catch (_: IOException) {
                closeStream(streamId, CLOSE_NETWORK_ERROR)
                return
            }
            val consumed = stream.packetsSinceContinue.incrementAndGet()
            if (consumed >= REFILL_THRESHOLD) {
                stream.packetsSinceContinue.set(0)
                sendWispContinue(streamId, INITIAL_CREDIT)
            }
        }

        private fun onCloseFrame(streamId: Int) {
            val stream = streams.remove(streamId) ?: return
            stream.closed = true
            closeSockets(stream)
        }

        /** Tears the stream down; reason -1 means "no CLOSE frame back". */
        fun closeStream(streamId: Int, reason: Int, reply: Boolean = true) {
            val stream = streams.remove(streamId) ?: return
            stream.closed = true
            closeSockets(stream)
            if (reply && reason >= 0) sendWispClose(streamId, reason)
        }

        private fun closeSockets(stream: Stream) {
            try {
                stream.tcpSocket?.close()
            } catch (_: IOException) {
            }
            try {
                stream.udpSocket?.close()
            } catch (_: IOException) {
            }
        }

        private fun flushPending(stream: Stream) {
            val out = stream.tcpOut ?: return
            synchronized(stream.pendingLock) {
                for (chunk in stream.pending) {
                    try {
                        out.write(chunk)
                    } catch (_: IOException) {
                        return
                    }
                }
                stream.pending.clear()
                stream.pendingBytes = 0
                if (stream.pendingOverflow) {
                    stream.pendingOverflow = false
                    closeStream(stream.id, CLOSE_NETWORK_ERROR)
                    return
                }
                try {
                    out.flush()
                } catch (_: IOException) {
                }
            }
        }

        // -----------------------------------------------------------------
        // Wire writers (all synchronized on outputLock)
        // -----------------------------------------------------------------

        private fun sendFrame(opcode: Int, payload: ByteArray) {
            val out = output ?: return
            synchronized(outputLock) {
                try {
                    out.write(frameHeader(opcode, payload.size))
                    out.write(payload)
                    out.flush()
                } catch (_: IOException) {
                    alive.set(false)
                }
            }
        }

        private fun sendWispData(streamId: Int, src: ByteArray, len: Int) {
            val payload = ByteArray(5 + len)
            payload[0] = OP_DATA.toByte()
            putU32(payload, 1, streamId)
            System.arraycopy(src, 0, payload, 5, len)
            sendFrame(WS_OP_BINARY, payload)
        }

        private fun sendWispContinue(streamId: Int, credit: Int) {
            val payload = ByteArray(9)
            payload[0] = OP_CONTINUE.toByte()
            putU32(payload, 1, streamId)
            putU32(payload, 5, credit)
            sendFrame(WS_OP_BINARY, payload)
        }

        private fun sendWispClose(streamId: Int, reason: Int) {
            val payload = ByteArray(6)
            payload[0] = OP_CLOSE.toByte()
            putU32(payload, 1, streamId)
            payload[5] = reason.toByte()
            sendFrame(WS_OP_BINARY, payload)
        }

        private fun sendHandshakeContinue(out: OutputStream) {
            // The handshake CONTINUE on stream 0 (docs/WISP_BRIDGE.md §3).
            val payload = ByteArray(9)
            payload[0] = OP_CONTINUE.toByte()
            putU32(payload, 1, 0)
            putU32(payload, 5, INITIAL_CREDIT)
            synchronized(outputLock) {
                out.write(frameHeader(WS_OP_BINARY, payload.size))
                out.write(payload)
                out.flush()
            }
        }

        fun shutdown() {
            if (!alive.compareAndSet(true, false)) return
            for (stream in streams.values.toTypedArray()) {
                stream.closed = true
                closeSockets(stream)
            }
            streams.clear()
            try {
                socket.close()
            } catch (_: IOException) {
            }
        }

        // -----------------------------------------------------------------
        // RFC 6455 handshake + helpers
        // -----------------------------------------------------------------

        private fun performHandshake(): Boolean {
            val request = StringBuilder()
            val buf = ByteArray(1)
            val input = socket.getInputStream()
            var lastFour = 0
            while (lastFour != 0x0D0A0D0A) {
                val n = input.read(buf)
                if (n < 0) return false
                request.append(buf[0].toInt().toChar())
                lastFour = (lastFour shl 8) or (buf[0].toInt() and 0xFF)
                if (request.length > 16384) return false
            }
            var requestLine = ""
            val headers = HashMap<String, String>()
            for (rawLine in request.toString().split("\r\n")) {
                if (rawLine.isEmpty()) continue
                if (requestLine.isEmpty()) {
                    requestLine = rawLine
                    continue
                }
                val idx = rawLine.indexOf(':')
                if (idx > 0) {
                    headers[rawLine.substring(0, idx).trim().lowercase(Locale.US)] =
                        rawLine.substring(idx + 1).trim()
                }
            }
            if (!requestLine.startsWith("GET ")) return false
            val upgrade = headers["upgrade"]?.lowercase(Locale.US) ?: ""
            val connection = headers["connection"]?.lowercase(Locale.US) ?: ""
            val key = headers["sec-websocket-key"]
            if (!upgrade.contains("websocket") || !connection.contains("upgrade") || key.isNullOrEmpty()) {
                writeRaw(
                    "HTTP/1.1 400 Bad Request\r\nConnection: close\r\n" +
                        "Content-Length: 0\r\n\r\n"
                )
                return false
            }
            val digest = MessageDigest.getInstance("SHA-1")
                .digest((key + WS_GUID).toByteArray(StandardCharsets.US_ASCII))
            val accept = Base64.getEncoder().encodeToString(digest)
            writeRaw(
                "HTTP/1.1 101 Switching Protocols\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n" +
                    "\r\n"
            )
            return true
        }

        private fun writeRaw(text: String) {
            val out = socket.getOutputStream()
            out.write(text.toByteArray(StandardCharsets.US_ASCII))
            out.flush()
        }

        private fun protocolError(code: Int) {
            val payload = ByteArray(2)
            payload[0] = ((code shr 8) and 0xFF).toByte()
            payload[1] = (code and 0xFF).toByte()
            sendFrame(WS_OP_CLOSE, payload)
            alive.set(false)
        }

        private fun frameHeader(opcode: Int, len: Int): ByteArray {
            val header: ByteArray
            var pos = 0
            when {
                len < 126 -> {
                    header = ByteArray(2)
                    header[1] = len.toByte()
                }
                len < 65536 -> {
                    header = ByteArray(4)
                    header[1] = 126.toByte()
                    header[2] = ((len shr 8) and 0xFF).toByte()
                    header[3] = (len and 0xFF).toByte()
                }
                else -> {
                    header = ByteArray(10)
                    header[1] = 127.toByte()
                    var v = len.toLong()
                    for (i in 9 downTo 2) {
                        header[i] = (v and 0xFF).toByte()
                        v = v shr 8
                    }
                }
            }
            header[pos] = (0x80 or opcode).toByte() // FIN + opcode, server frames unmasked
            return header
        }

        private fun readU16(input: InputStream): Int {
            val b = ByteArray(2)
            readFully(input, b)
            return ((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)
        }

        private fun readU64(input: InputStream): Long {
            val b = ByteArray(8)
            readFully(input, b)
            var v = 0L
            for (i in 0 until 8) v = (v shl 8) or (b[i].toLong() and 0xFF)
            return v
        }
    }

    private class Stream(
        val id: Int,
        val udp: Boolean,
        val host: String,
        val port: Int,
    ) {
        val pendingLock = Any()
        val pending = ArrayList<ByteArray>()
        var pendingBytes = 0
        var pendingOverflow = false
        val packetsSinceContinue = AtomicInteger(0)
        @Volatile var open = false
        @Volatile var closed = false
        @Volatile var tcpSocket: Socket? = null
        @Volatile var udpSocket: DatagramSocket? = null
        @Volatile var tcpOut: OutputStream? = null
    }

    private fun unmask(payload: ByteArray, maskKey: IntArray) {
        for (i in payload.indices) {
            payload[i] = (payload[i].toInt() xor maskKey[i and 3]).toByte()
        }
    }

    private fun join(fragments: List<ByteArray>): ByteArray {
        var total = 0
        for (f in fragments) total += f.size
        val out = ByteArray(total)
        var pos = 0
        for (f in fragments) {
            System.arraycopy(f, 0, out, pos, f.size)
            pos += f.size
        }
        return out
    }

    private fun putU32(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value shr 8) and 0xFF).toByte()
        target[offset + 2] = ((value shr 16) and 0xFF).toByte()
        target[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun readFully(input: InputStream, target: ByteArray) {
        var pos = 0
        while (pos < target.size) {
            val n = input.read(target, pos, target.size - pos)
            if (n < 0) throw EOFException("stream truncated")
            pos += n
        }
    }
}
