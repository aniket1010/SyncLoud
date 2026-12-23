package com.syncloud.party

import com.syncloud.party.net.WebSocketCodec
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayInputStream

class WebSocketCodecTest {

    @Test
    fun computesRfc6455AcceptKeyVector() {
        val key = "dGhlIHNhbXBsZSBub25jZQ=="
        assertEquals("s3pPLMBiTxaQ9kYGzzhZRbK+xOo=", WebSocketCodec.computeAcceptKey(key))
    }

    @Test
    fun roundTripsMaskedAndUnmaskedFramesAcrossSizes() {
        val shortMsg = "hello syncloud".toByteArray(Charsets.UTF_8)
        val mediumMsg = "M".repeat(420).toByteArray(Charsets.UTF_8)
        val largeMsg = "L".repeat(70000).toByteArray(Charsets.UTF_8)

        for (mask in listOf(false, true)) {
            for (payload in listOf(shortMsg, mediumMsg, largeMsg)) {
                val wire = WebSocketCodec.encodeFrame(WebSocketCodec.OPCODE_TEXT, payload, mask)
                val decoded = WebSocketCodec.readMessage(ByteArrayInputStream(wire))
                assertNotNull(decoded)
                assertEquals(WebSocketCodec.OPCODE_TEXT, decoded!!.opcode)
                assertArrayEquals(payload, decoded.payload)
            }
        }
    }

    @Test
    fun closeFrameReturnsNull() {
        val wire = WebSocketCodec.encodeFrame(WebSocketCodec.OPCODE_CLOSE, ByteArray(0), mask = true)
        assertNull(WebSocketCodec.readMessage(ByteArrayInputStream(wire)))
    }
}
