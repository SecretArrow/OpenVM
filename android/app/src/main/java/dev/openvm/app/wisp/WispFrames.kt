package dev.openvm.app.wisp

import java.nio.charset.StandardCharsets

/**
 * Pure Kotlin implementation of the wisp wire framing used by the OpenVM Android Wisp
 * proxy (the in-app relay that bridges the WebView engine's WebSocket streams to real
 * TCP sockets). `WispServer` composes these helpers for encoding/decoding on the socket.
 *
 * Protocol derived byte-for-byte from the unkernel wisp client
 * (`unkernel 0.3.0-261207-8a09fc1`, `dist/_chunks/core.mjs`, function `wispBackend`):
 *
 * - **Frame** = 5-byte header + payload:
 *   `[opcode: u8][streamId: u32 little-endian][payload: n bytes]`
 *   (`packet()` in the reference: `b[0]=type; DataView.setUint32(1, id, true); b.set(payload, 5)`).
 *
 * - **0x01 CONNECT** (client->server): payload = `[transport: u8][port: u16 little-endian][host: UTF-8]`
 *   (transport byte first, then port, then host — see `open()`:
 *   `req[0]=type; setUint16(1, port, true); req.set(host, 3)`). Transports:
 *   1 = TCP ([TYPE_TCP]), 2 = UDP ([TYPE_UDP]). The reference client numbers streams
 *   starting at 1.
 *
 * - **0x02 DATA** (both directions): payload = raw stream bytes. The reference client
 *   coalesces queued bytes into frames of up to [MAX_PACKET] = 65536 payload bytes.
 *
 * - **0x03 CONTINUE** (server->client): payload = `[credit: u32 little-endian]`, i.e. the
 *   frame is at least 9 bytes. This is also the very first frame the server sends after
 *   the WebSocket handshake: opcode 0x03 on stream id 0 carrying the initial credit
 *   (`initialCredit = getUint32(5, true)`; the reference rejects a handshake frame that is
 *   shorter than 9 bytes or does not start with opcode 3).
 *
 * - **0x04 CLOSE** (both directions): payload = `[reason: u8]`. The client sends reason 2
 *   ([CLOSE_CLEAN]) when it drops a stream itself ([CLOSE_CLEAN] means "closed normally,
 *   not an error" for the receiving side). A CLOSE frame with an empty payload defaults to
 *   reason 1 ([CLOSE_UNSPECIFIED]).
 *
 * - **Close reasons** (reference `CLOSE_REASONS`): 1 unspecified, 3 network error,
 *   65 invalid info, 66 host unreachable, 67 connect timed out, 68 connection refused,
 *   71 transfer timed out, 72 blocked by the proxy, 73 throttled.
 *
 * This object does no socket I/O and imports no Android classes, so the framing is fully
 * unit-testable on the plain JVM.
 */
object WispFrames {
    const val OP_CONNECT = 0x1
    const val OP_DATA = 0x2
    const val OP_CONTINUE = 0x3
    const val OP_CLOSE = 0x4

    /** CONNECT transport selector: 1 = TCP (first byte of the CONNECT payload). */
    const val TYPE_TCP = 1

    /** CONNECT transport selector: 2 = UDP (first byte of the CONNECT payload). */
    const val TYPE_UDP = 2

    /** CLOSE reason sent by the client for a normal local close. */
    const val CLOSE_CLEAN = 2

    /** CLOSE reason assumed when the CLOSE payload is missing. */
    const val CLOSE_UNSPECIFIED = 1

    /** Maximum DATA payload the reference client assembles into a single frame. */
    const val MAX_PACKET = 65536

    /** Header size: 1 opcode byte + 4 stream-id bytes (u32 LE). */
    const val HEADER_BYTES = 5

    /** CONNECT payload prefix: 1 transport byte + 2 port bytes before the host bytes. */
    const val CONNECT_PREFIX_BYTES = 3

    /**
     * Encodes a CONNECT frame: `[0x01][streamId u32 LE][transport u8][port u16 LE][host UTF-8]`.
     *
     * @param transport [TYPE_TCP] or [TYPE_UDP]
     * @throws IllegalArgumentException when `port` is outside 0..65535 or the transport is
     *         not TCP/UDP
     */
    fun encodeConnect(streamId: Int, host: String, port: Int, transport: Int = TYPE_TCP): ByteArray {
        require(port in 0..0xFFFF) { "port out of u16 range: $port" }
        require(transport == TYPE_TCP || transport == TYPE_UDP) { "unsupported transport: $transport" }
        val hostBytes = host.toByteArray(StandardCharsets.UTF_8)
        val out = ByteArray(HEADER_BYTES + CONNECT_PREFIX_BYTES + hostBytes.size)
        out[0] = OP_CONNECT.toByte()
        putU32Le(out, 1, streamId)
        out[5] = transport.toByte()
        out[6] = (port and 0xFF).toByte()
        out[7] = ((port shr 8) and 0xFF).toByte()
        hostBytes.copyInto(out, HEADER_BYTES + CONNECT_PREFIX_BYTES)
        return out
    }

    /** Encodes a DATA frame: `[0x02][streamId u32 LE][payload bytes]`. */
    fun encodeData(streamId: Int, bytes: ByteArray): ByteArray {
        val out = ByteArray(HEADER_BYTES + bytes.size)
        out[0] = OP_DATA.toByte()
        putU32Le(out, 1, streamId)
        bytes.copyInto(out, HEADER_BYTES)
        return out
    }

    /** Encodes a CONTINUE frame: `[0x03][streamId u32 LE][credit u32 LE]` (9 bytes total). */
    fun encodeContinue(streamId: Int, credit: Int): ByteArray {
        val out = ByteArray(HEADER_BYTES + 4)
        out[0] = OP_CONTINUE.toByte()
        putU32Le(out, 1, streamId)
        putU32Le(out, 5, credit)
        return out
    }

    /** Encodes a CLOSE frame: `[0x04][streamId u32 LE][reason u8]` (6 bytes total). */
    fun encodeClose(streamId: Int, code: Int): ByteArray {
        require(code in 0..0xFF) { "close reason out of u8 range: $code" }
        val out = ByteArray(HEADER_BYTES + 1)
        out[0] = OP_CLOSE.toByte()
        putU32Le(out, 1, streamId)
        out[5] = code.toByte()
        return out
    }

    /**
     * Decodes a full frame from `bytes`. Returns null when the buffer is shorter than
     * [HEADER_BYTES] (truncated header) or the opcode is not one of 0x01..0x04. The
     * payload (possibly empty) is copied out; payload-level validation happens in the
     * per-opcode parsers below.
     */
    fun decodeFrame(bytes: ByteArray): WispFrame? {
        if (bytes.size < HEADER_BYTES) return null
        val opcode = bytes[0].toInt() and 0xFF
        if (opcode < OP_CONNECT || opcode > OP_CLOSE) return null
        val streamId = getU32Le(bytes, 1)
        val payload = bytes.copyOfRange(HEADER_BYTES, bytes.size)
        return WispFrame(opcode, streamId, payload)
    }

    /**
     * Parses a CONNECT payload into `[transport, host, port]`. Returns null when the
     * payload is shorter than [CONNECT_PREFIX_BYTES] or the transport byte is neither
     * TCP nor UDP.
     */
    fun parseConnectPayload(payload: ByteArray): WispConnect? {
        if (payload.size < CONNECT_PREFIX_BYTES) return null
        val transport = payload[0].toInt() and 0xFF
        if (transport != TYPE_TCP && transport != TYPE_UDP) return null
        val port = (payload[1].toInt() and 0xFF) or ((payload[2].toInt() and 0xFF) shl 8)
        val host = String(payload, CONNECT_PREFIX_BYTES, payload.size - CONNECT_PREFIX_BYTES, StandardCharsets.UTF_8)
        return WispConnect(transport, host, port)
    }

    /** Parses a CONTINUE payload into the credit value; null when fewer than 4 bytes. */
    fun parseContinueCredit(payload: ByteArray): Int? {
        if (payload.size < 4) return null
        return getU32Le(payload, 0)
    }

    /** Parses a CLOSE payload into the reason; empty payload means [CLOSE_UNSPECIFIED]. */
    fun parseCloseReason(payload: ByteArray): Int {
        if (payload.isEmpty()) return CLOSE_UNSPECIFIED
        return payload[0].toInt() and 0xFF
    }

    /** Human-readable close reason, mirroring the reference `CLOSE_REASONS` table. */
    fun closeReasonName(code: Int): String = when (code) {
        CLOSE_CLEAN -> "closed normally"
        CLOSE_UNSPECIFIED -> "unspecified"
        3 -> "network error"
        65 -> "invalid info"
        66 -> "host unreachable"
        67 -> "connect timed out"
        68 -> "connection refused"
        71 -> "transfer timed out"
        72 -> "blocked by the proxy"
        73 -> "throttled"
        else -> "close reason 0x" + code.toString(16)
    }

    /** Writes `value` as a 32-bit unsigned little-endian integer at `offset`. */
    private fun putU32Le(dst: ByteArray, offset: Int, value: Int) {
        dst[offset] = (value and 0xFF).toByte()
        dst[offset + 1] = ((value shr 8) and 0xFF).toByte()
        dst[offset + 2] = ((value shr 16) and 0xFF).toByte()
        dst[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    /** Reads a 32-bit unsigned little-endian integer at `offset` (Int bit pattern). */
    private fun getU32Le(src: ByteArray, offset: Int): Int =
        (src[offset].toInt() and 0xFF) or
            ((src[offset + 1].toInt() and 0xFF) shl 8) or
            ((src[offset + 2].toInt() and 0xFF) shl 16) or
            ((src[offset + 3].toInt() and 0xFF) shl 24)
}

/**
 * A decoded wisp frame. `streamId` holds the 32-bit stream identifier as the Int bit
 * pattern (identifiers above 0x7FFFFFFF read back as negative Ints; the reference client
 * numbers streams from 1, so this is rare).
 */
class WispFrame(val opcode: Int, val streamId: Int, val payload: ByteArray) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is WispFrame) return false
        return opcode == other.opcode &&
            streamId == other.streamId &&
            payload.contentEquals(other.payload)
    }

    override fun hashCode(): Int {
        var result = opcode
        result = 31 * result + streamId
        result = 31 * result + payload.contentHashCode()
        return result
    }

    override fun toString(): String =
        "WispFrame(opcode=0x" + opcode.toString(16) + ", streamId=" + streamId +
            ", payloadBytes=" + payload.size + ")"
}

/** A parsed CONNECT payload. */
data class WispConnect(
    /** [WispFrames.TYPE_TCP] or [WispFrames.TYPE_UDP]. */
    val transport: Int,
    /** Hostname or IPv4 address as sent by the guest. */
    val host: String,
    /** Destination port, 0..65535. */
    val port: Int,
)
