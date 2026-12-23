package com.syncloud.party.net

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import kotlin.random.Random

/**
 * Pure Kotlin RFC-6455 WebSocket framing codec shared by the embedded host server
 * and the native Android speaker client.
 */
object WebSocketCodec {
    private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
    const val OPCODE_CONTINUATION = 0x0
    const val OPCODE_TEXT = 0x1
    const val OPCODE_BINARY = 0x2
    const val OPCODE_CLOSE = 0x8
    const val OPCODE_PING = 0x9
    const val OPCODE_PONG = 0xA
    private const val MAX_PAYLOAD_BYTES = 2 * 1024 * 1024

    data class Frame(val opcode: Int, val payload: ByteArray) {
        fun asText(): String = payload.toString(Charsets.UTF_8)
    }

    fun computeAcceptKey(clientKey: String): String {
        val digest = MessageDigest.getInstance("SHA-1")
            .digest((clientKey.trim() + WS_GUID).toByteArray(Charsets.US_ASCII))
        return encodeBase64(digest)
    }

    fun encodeFrame(opcode: Int, payload: ByteArray, mask: Boolean): ByteArray {
        val len = payload.size
        val out = ByteArrayOutputStream(len + 14)
        out.write(0x80 or (opcode and 0x0F))

        val maskBit = if (mask) 0x80 else 0x00
        when {
            len <= 125 -> {
                out.write(maskBit or len)
            }
            len <= 65535 -> {
                out.write(maskBit or 126)
                out.write((len shr 8) and 0xFF)
                out.write(len and 0xFF)
            }
            else -> {
                out.write(maskBit or 127)
                val l = len.toLong()
                for (shift in 56 downTo 0 step 8) {
                    out.write(((l shr shift) and 0xFFL).toInt())
                }
            }
        }

        if (mask) {
            val maskKey = ByteArray(4)
            Random.nextBytes(maskKey)
            out.write(maskKey)
            val masked = ByteArray(len)
            for (i in 0 until len) {
                masked[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
            }
            out.write(masked)
        } else {
            out.write(payload)
        }
        return out.toByteArray()
    }

    fun writeText(out: OutputStream, text: String, mask: Boolean) {
        val bytes = encodeFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8), mask)
        synchronized(out) {
            out.write(bytes)
            out.flush()
        }
    }

    fun writePong(out: OutputStream, payload: ByteArray, mask: Boolean) {
        val bytes = encodeFrame(OPCODE_PONG, payload, mask)
        synchronized(out) {
            out.write(bytes)
            out.flush()
        }
    }

    fun writeClose(out: OutputStream, mask: Boolean) {
        val bytes = encodeFrame(OPCODE_CLOSE, ByteArray(0), mask)
        synchronized(out) {
            out.write(bytes)
            out.flush()
        }
    }

    /**
     * Reads one complete message (reassembling continuation fragments) from a WebSocket stream.
     * Returns null on clean EOF or close frame.
     */
    fun readMessage(input: InputStream, onPing: ((ByteArray) -> Unit)? = null): Frame? {
        var messageOpcode = -1
        val accumulator = ByteArrayOutputStream()

        while (true) {
            val b0 = input.read()
            if (b0 < 0) return null
            val b1 = input.read()
            if (b1 < 0) throw EOFException("Unexpected EOF in WebSocket header")

            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            var payloadLen = (b1 and 0x7F).toLong()

            if (payloadLen == 126L) {
                val hi = readExactByte(input)
                val lo = readExactByte(input)
                payloadLen = ((hi shl 8) or lo).toLong()
            } else if (payloadLen == 127L) {
                var len64 = 0L
                for (i in 0 until 8) {
                    len64 = (len64 shl 8) or readExactByte(input).toLong()
                }
                payloadLen = len64
            }

            if (payloadLen < 0 || payloadLen > MAX_PAYLOAD_BYTES ||
                accumulator.size() + payloadLen > MAX_PAYLOAD_BYTES
            ) {
                throw IllegalStateException("WebSocket payload exceeds limit: $payloadLen")
            }

            val maskKey = if (masked) readExactBytes(input, 4) else null
            val payload = readExactBytes(input, payloadLen.toInt())
            if (maskKey != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                }
            }

            when (opcode) {
                OPCODE_CLOSE -> return null
                OPCODE_PING -> onPing?.invoke(payload)
                OPCODE_PONG -> {
                    // Ignored; app-level ping/pong handles monotonic timestamps.
                }
                OPCODE_TEXT, OPCODE_BINARY -> {
                    messageOpcode = opcode
                    accumulator.reset()
                    accumulator.write(payload)
                    if (fin) return Frame(messageOpcode, accumulator.toByteArray())
                }
                OPCODE_CONTINUATION -> {
                    if (messageOpcode >= 0) {
                        accumulator.write(payload)
                        if (fin) return Frame(messageOpcode, accumulator.toByteArray())
                    }
                }
            }
        }
    }

    private fun readExactByte(input: InputStream): Int {
        val b = input.read()
        if (b < 0) throw EOFException("Unexpected EOF")
        return b
    }

    private fun readExactBytes(input: InputStream, count: Int): ByteArray {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(buf, offset, count - offset)
            if (n < 0) throw EOFException("Unexpected EOF reading $count bytes")
            offset += n
        }
        return buf
    }

    // Pure-JVM Base64 encoder (avoids android.util.Base64 dependency so unit tests run directly).
    private const val B64_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

    internal fun encodeBase64(data: ByteArray): String {
        val sb = StringBuilder(((data.size + 2) / 3) * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val hasB1 = i + 1 < data.size
            val hasB2 = i + 2 < data.size
            val b1 = if (hasB1) data[i + 1].toInt() and 0xFF else 0
            val b2 = if (hasB2) data[i + 2].toInt() and 0xFF else 0

            val triple = (b0 shl 16) or (b1 shl 8) or b2
            sb.append(B64_CHARS[(triple shr 18) and 0x3F])
            sb.append(B64_CHARS[(triple shr 12) and 0x3F])
            sb.append(if (hasB1) B64_CHARS[(triple shr 6) and 0x3F] else '=')
            sb.append(if (hasB2) B64_CHARS[triple and 0x3F] else '=')
            i += 3
        }
        return sb.toString()
    }

    fun generateClientKey(): String {
        val bytes = ByteArray(16)
        Random.nextBytes(bytes)
        return encodeBase64(bytes)
    }
}
