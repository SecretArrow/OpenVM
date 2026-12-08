package dev.openvm.app.wisp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure framing-logic tests for [WispFrames] (the wisp protocol used by the Android Wisp
 * proxy, derived from the unkernel 0.3.0 wisp client). This is NOT the socket-level
 * WispServerTest (RFC6455 relay), which belongs to the WispServer owner.
 *
 * Reference frame layout: `[opcode: u8][streamId: u32 LE][payload: ...]`
 * - 0x01 CONNECT: `[transport u8][port u16 LE][host UTF-8]` (1=TCP, 2=UDP)
 * - 0x02 DATA: raw bytes
 * - 0x03 CONTINUE: `[credit u32 LE]` (frame >= 9 bytes; server's first frame is CONTINUE
 *   on stream 0 with the initial credit)
 * - 0x04 CLOSE: `[reason u8]` (empty payload -> reason 1; client sends 2 for a clean close)
 */
class WispFramingTest {

    // ---------- CONNECT ----------

    @Test
    fun connect_tcpToExampleCom443_exactByteLayout() {
        val frame = WispFrames.encodeConnect(streamId = 7, host = "example.com", port = 443)
        val expected = byteArrayOf(
            0x01,                                    // opcode: CONNECT
            0x07, 0x00, 0x00, 0x00,                  // stream id 7, u32 little-endian
            0x01,                                    // transport: TCP
            0xBB.toByte(), 0x01,                     // port 443 = 0x01BB, u16 little-endian
            0x65, 0x78, 0x61, 0x6D, 0x70, 0x6C, 0x65, 0x2E, 0x63, 0x6F, 0x6D, // "example.com"
        )
        assertEquals(expected.size, frame.size)
        assertTrue(expected.contentEquals(frame))
    }

    @Test
    fun connect_udpTransportSetsTypeByte() {
        val frame = WispFrames.encodeConnect(streamId = 2, host = "8.8.8.8", port = 53, transport = WispFrames.TYPE_UDP)
        assertEquals(WispFrames.OP_CONNECT, frame[0].toInt() and 0xFF)
        assertEquals(WispFrames.TYPE_UDP, frame[5].toInt() and 0xFF)
        assertEquals(53, (frame[6].toInt() and 0xFF) or ((frame[7].toInt() and 0xFF) shl 8))
    }

    @Test
    fun connect_roundTripThroughDecodeFrame() {
        val wire = WispFrames.encodeConnect(42, "proxy.example.co.id", 8080)
        val frame = WispFrames.decodeFrame(wire)!!
        assertEquals(WispFrames.OP_CONNECT, frame.opcode)
        assertEquals(42, frame.streamId)
        val request = WispFrames.parseConnectPayload(frame.payload)!!
        assertEquals(WispFrames.TYPE_TCP, request.transport)
        assertEquals("proxy.example.co.id", request.host)
        assertEquals(8080, request.port)
    }

    @Test
    fun connect_portByteOrderIsLittleEndian() {
        // Port 1 = 0x0001 must serialize as 01 00 (low byte first).
        val frame = WispFrames.encodeConnect(1, "h", 1)
        assertEquals(0x01, frame[6].toInt() and 0xFF)
        assertEquals(0x00, frame[7].toInt() and 0xFF)
    }

    @Test
    fun connect_rejectsOutOfRangePortAndTransport() {
        var thrown = false
        try {
            WispFrames.encodeConnect(1, "h", 65536)
        } catch (_: IllegalArgumentException) {
            thrown = true
        }
        assertTrue("expected port 65536 to be rejected", thrown)
        thrown = false
        try {
            WispFrames.encodeConnect(1, "h", 80, transport = 3)
        } catch (_: IllegalArgumentException) {
            thrown = true
        }
        assertTrue("expected transport 3 to be rejected", thrown)
    }

    // ---------- DATA ----------

    @Test
    fun data_roundTrip_binaryPayloadWithZeroBytes() {
        val payload = byteArrayOf(0x00, 0x01, 0x41, 0x00, -1, 0x7F)
        val frame = WispFrames.decodeFrame(WispFrames.encodeData(5, payload))!!
        assertEquals(WispFrames.OP_DATA, frame.opcode)
        assertEquals(5, frame.streamId)
        assertTrue(payload.contentEquals(frame.payload))
    }

    @Test
    fun data_emptyPayloadRoundTrip() {
        val frame = WispFrames.decodeFrame(WispFrames.encodeData(9, ByteArray(0)))!!
        assertEquals(WispFrames.OP_DATA, frame.opcode)
        assertEquals(9, frame.streamId)
        assertEquals(0, frame.payload.size)
    }

    @Test
    fun data_maxCoalescedPayloadSize() {
        val payload = ByteArray(WispFrames.MAX_PACKET) { (it % 251).toByte() }
        val frame = WispFrames.decodeFrame(WispFrames.encodeData(1, payload))!!
        assertEquals(WispFrames.MAX_PACKET, frame.payload.size)
        assertTrue(payload.contentEquals(frame.payload))
    }

    @Test
    fun data_utf8TerminalOutputSurvives() {
        val payload = "Halo dari terminal VM! 🚀".toByteArray(Charsets.UTF_8)
        val frame = WispFrames.decodeFrame(WispFrames.encodeData(11, payload))!!
        assertEquals(payload.size.toLong(), frame.payload.size.toLong())
        assertTrue(payload.contentEquals(frame.payload))
    }

    // ---------- CONTINUE (server -> client flow control) ----------

    @Test
    fun continue_initialHandshakeFrame_decode() {
        // The very first frame a wisp server sends: opcode 3, stream 0, initial credit u32 LE.
        val handshake = byteArrayOf(0x03, 0x00, 0x00, 0x00, 0x00, 0x10, 0x00, 0x00, 0x00)
        val frame = WispFrames.decodeFrame(handshake)!!
        assertEquals(WispFrames.OP_CONTINUE, frame.opcode)
        assertEquals(0, frame.streamId)
        assertEquals(16, WispFrames.parseContinueCredit(frame.payload))
    }

    @Test
    fun continue_encodeRoundTrip() {
        val frame = WispFrames.decodeFrame(WispFrames.encodeContinue(streamId = 3, credit = 8))!!
        assertEquals(WispFrames.OP_CONTINUE, frame.opcode)
        assertEquals(3, frame.streamId)
        assertEquals(9, WispFrames.HEADER_BYTES + frame.payload.size)
        assertEquals(8, WispFrames.parseContinueCredit(frame.payload))
    }

    @Test
    fun continue_creditLayoutIsLittleEndian() {
        // Credit 0x0000A5B2 must serialize as B2 A5 00 00.
        val frame = WispFrames.encodeContinue(0, 0x0000A5B2)
        assertEquals(0xB2.toByte(), frame[5])
        assertEquals(0xA5.toByte(), frame[6])
        assertEquals(0x00, frame[7].toInt())
        assertEquals(0x00, frame[8].toInt())
    }

    @Test
    fun continue_shortPayloadRejected() {
        // Fewer than 4 payload bytes cannot carry a u32 credit (reference: m.length >= 9).
        val frame = WispFrames.decodeFrame(byteArrayOf(0x03, 0x01, 0x00, 0x00, 0x00, 0x10, 0x00))!!
        assertNull(WispFrames.parseContinueCredit(frame.payload))
    }

    // ---------- CLOSE ----------

    @Test
    fun close_cleanCloseEncoding() {
        val frame = WispFrames.decodeFrame(WispFrames.encodeClose(9, WispFrames.CLOSE_CLEAN))!!
        assertEquals(WispFrames.OP_CLOSE, frame.opcode)
        assertEquals(9, frame.streamId)
        assertEquals(1, frame.payload.size)
        assertEquals(WispFrames.CLOSE_CLEAN, WispFrames.parseCloseReason(frame.payload))
    }

    @Test
    fun close_emptyPayloadDefaultsToUnspecified() {
        val frame = WispFrames.decodeFrame(byteArrayOf(0x04, 0x09, 0x00, 0x00, 0x00))!!
        assertEquals(WispFrames.OP_CLOSE, frame.opcode)
        assertEquals(WispFrames.CLOSE_UNSPECIFIED, WispFrames.parseCloseReason(frame.payload))
    }

    @Test
    fun close_connectionRefusedReasonRoundTrip() {
        val frame = WispFrames.decodeFrame(WispFrames.encodeClose(17, 68))!!
        assertEquals(68, WispFrames.parseCloseReason(frame.payload))
        assertEquals("connection refused", WispFrames.closeReasonName(68))
    }

    @Test
    fun close_reasonNames_matchReferenceTable() {
        assertEquals("unspecified", WispFrames.closeReasonName(1))
        assertEquals("closed normally", WispFrames.closeReasonName(2))
        assertEquals("network error", WispFrames.closeReasonName(3))
        assertEquals("invalid info", WispFrames.closeReasonName(65))
        assertEquals("host unreachable", WispFrames.closeReasonName(66))
        assertEquals("connect timed out", WispFrames.closeReasonName(67))
        assertEquals("transfer timed out", WispFrames.closeReasonName(71))
        assertEquals("blocked by the proxy", WispFrames.closeReasonName(72))
        assertEquals("throttled", WispFrames.closeReasonName(73))
        assertEquals("close reason 0x63", WispFrames.closeReasonName(99))
    }

    @Test
    fun close_rejectsReasonBeyondU8() {
        var thrown = false
        try {
            WispFrames.encodeClose(1, 256)
        } catch (_: IllegalArgumentException) {
            thrown = true
        }
        assertTrue("expected close reason 256 to be rejected", thrown)
    }

    // ---------- malformed frames ----------

    @Test
    fun decode_truncatedAndEmptyInputYieldNull() {
        assertNull(WispFrames.decodeFrame(ByteArray(0)))
        assertNull(WispFrames.decodeFrame(byteArrayOf(0x01)))
        assertNull(WispFrames.decodeFrame(byteArrayOf(0x01, 0x02, 0x03)))
        assertNull(WispFrames.decodeFrame(byteArrayOf(0x01, 0x02, 0x03, 0x04)))
    }

    @Test
    fun decode_unknownOpcodesYieldNull() {
        assertNull(WispFrames.decodeFrame(byteArrayOf(0x00, 0x01, 0x00, 0x00, 0x00)))
        assertNull(WispFrames.decodeFrame(byteArrayOf(0x05, 0x01, 0x00, 0x00, 0x00)))
        assertNull(WispFrames.decodeFrame(byteArrayOf(0x7F, 0x01, 0x00, 0x00, 0x00)))
        assertNull(WispFrames.decodeFrame(byteArrayOf(0xFF.toByte(), 0x01, 0x00, 0x00, 0x00)))
    }

    @Test
    fun decode_connectPayloadTooShortYieldsNull() {
        // Frame decodes, but a 2-byte CONNECT payload lacks the host field entirely
        // (needs transport + u16 port + host).
        val frame = WispFrames.decodeFrame(byteArrayOf(0x01, 0x01, 0x00, 0x00, 0x00, 0x01, 0xBB.toByte()))!!
        assertNull(WispFrames.parseConnectPayload(frame.payload))
    }

    @Test
    fun decode_connectUnknownTransportYieldsNull() {
        val payload = byteArrayOf(0x07, 0x50.toByte(), 0x00, 0x68) // transport 7, port 80, 'h'
        val frame = WispFrames.decodeFrame(WispFrames.encodeData(1, payload))!!
        assertNull(WispFrames.parseConnectPayload(frame.payload))
    }

    // ---------- stream id semantics (u32 little-endian) ----------

    @Test
    fun streamId_multiByteValuesRoundTrip() {
        val wire = WispFrames.encodeConnect(0x01020304, "h", 80)
        assertEquals(0x04, wire[1].toInt())
        assertEquals(0x03, wire[2].toInt())
        assertEquals(0x02, wire[3].toInt())
        assertEquals(0x01, wire[4].toInt())
        assertEquals(0x01020304, WispFrames.decodeFrame(wire)!!.streamId)
    }

    @Test
    fun streamId_u32MaxUsesFullBitPattern() {
        // 0xFFFFFFFF is the u32 max; in Kotlin Int bit patterns it reads back as -1.
        val wire = WispFrames.encodeData(-1, byteArrayOf(1))
        assertTrue(byteArrayOf(-1, -1, -1, -1).contentEquals(wire.copyOfRange(1, 5)))
        assertEquals(-1, WispFrames.decodeFrame(wire)!!.streamId)
    }

    // ---------- frame equality ----------

    @Test
    fun wispFrame_equalityIsByContent() {
        val a = WispFrames.decodeFrame(WispFrames.encodeData(3, byteArrayOf(1, 2)))!!
        val b = WispFrames.decodeFrame(WispFrames.encodeData(3, byteArrayOf(1, 2)))!!
        assertEquals(a, b)
        assertEquals(a.hashCode(), b.hashCode())
    }
}
