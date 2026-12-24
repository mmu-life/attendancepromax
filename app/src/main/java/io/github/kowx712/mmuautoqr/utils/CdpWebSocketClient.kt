package io.github.kowx712.mmuautoqr.utils

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale

private const val WEBSOCKET_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
private const val MAX_HTTP_HEADER_BYTES = 64 * 1024
private const val MAX_WEBSOCKET_MESSAGE_BYTES = 64 * 1024 * 1024

internal data class SimpleHttpResponse(
    val statusCode: Int,
    val headers: Map<String, String>,
    val body: ByteArray,
)

internal object CdpHttpWire {
    fun get(
        inputStream: InputStream,
        outputStream: OutputStream,
        path: String,
        host: String = "localhost",
    ): SimpleHttpResponse {
        val bufferedInput = inputStream as? BufferedInputStream ?: BufferedInputStream(inputStream)
        val request = buildString {
            append("GET ").append(path).append(" HTTP/1.1\r\n")
            append("Host: ").append(host).append("\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        outputStream.write(request.toByteArray(Charsets.US_ASCII))
        outputStream.flush()

        val (statusCode, headers) = readHttpHeaders(bufferedInput)
        val body = when {
            headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true ->
                readChunkedBody(bufferedInput)
            headers["content-length"] != null -> {
                val length = headers["content-length"]!!.trim().toIntOrNull()
                    ?: throw IOException("Invalid Content-Length: ${headers["content-length"]}")
                if (length < 0 || length > MAX_WEBSOCKET_MESSAGE_BYTES) {
                    throw IOException("Unsupported Content-Length: $length")
                }
                readExactBytes(bufferedInput, length)
            }
            else -> readUntilEof(bufferedInput)
        }
        return SimpleHttpResponse(statusCode, headers, body)
    }

    internal fun readHttpHeaders(input: BufferedInputStream): Pair<Int, Map<String, String>> {
        val headerBuffer = ByteArrayOutputStream()
        var state = 0
        while (true) {
            val b = input.read()
            if (b == -1) {
                throw EOFException("Unexpected EOF while reading HTTP response headers")
            }
            headerBuffer.write(b)
            if (headerBuffer.size() > MAX_HTTP_HEADER_BYTES) {
                throw IOException("HTTP response headers exceeded $MAX_HTTP_HEADER_BYTES bytes")
            }
            state = when (state) {
                0 -> if (b == '\r'.code) 1 else 0
                1 -> if (b == '\n'.code) 2 else if (b == '\r'.code) 1 else 0
                2 -> if (b == '\r'.code) 3 else 0
                3 -> if (b == '\n'.code) 4 else if (b == '\r'.code) 1 else 0
                else -> 0
            }
            if (state == 4) break
        }

        val headerText = headerBuffer.toString(Charsets.ISO_8859_1.name())
        val lines = headerText.split("\r\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) {
            throw IOException("Empty HTTP response status line")
        }
        val statusParts = lines.first().split(' ')
        val statusCode = statusParts.getOrNull(1)?.toIntOrNull()
            ?: throw IOException("Malformed HTTP status line: ${lines.first()}")

        val headers = LinkedHashMap<String, String>()
        for (index in 1 until lines.size) {
            val line = lines[index]
            val colonIndex = line.indexOf(':')
            if (colonIndex > 0) {
                val name = line.substring(0, colonIndex).trim().lowercase(Locale.US)
                val value = line.substring(colonIndex + 1).trim()
                val existing = headers[name]
                headers[name] = if (existing == null) value else "$existing\n$value"
            }
        }
        return statusCode to headers
    }

    private fun readChunkedBody(input: BufferedInputStream): ByteArray {
        val output = ByteArrayOutputStream()
        while (true) {
            val sizeLine = readCrLfLine(input).substringBefore(';').trim()
            val chunkSize = sizeLine.toIntOrNull(16)
                ?: throw IOException("Invalid chunk size: $sizeLine")
            if (chunkSize == 0) {
                // Consume trailer headers up to empty CRLF line
                while (readCrLfLine(input).isNotEmpty()) {
                    // skip trailers
                }
                break
            }
            if (output.size() + chunkSize > MAX_WEBSOCKET_MESSAGE_BYTES) {
                throw IOException("Chunked HTTP body exceeded max size")
            }
            val chunk = readExactBytes(input, chunkSize)
            output.write(chunk)
            // Consume trailing CRLF after chunk payload
            val cr = input.read()
            val lf = input.read()
            if (cr != '\r'.code || lf != '\n'.code) {
                throw IOException("Malformed chunk terminator")
            }
        }
        return output.toByteArray()
    }

    private fun readCrLfLine(input: BufferedInputStream): String {
        val buffer = ByteArrayOutputStream()
        var prevCr = false
        while (true) {
            val b = input.read()
            if (b == -1) throw EOFException("Unexpected EOF while reading chunk line")
            if (prevCr && b == '\n'.code) {
                val bytes = buffer.toByteArray()
                return String(bytes, 0, bytes.size - 1, Charsets.ISO_8859_1)
            }
            prevCr = (b == '\r'.code)
            buffer.write(b)
            if (buffer.size() > MAX_HTTP_HEADER_BYTES) {
                throw IOException("Line exceeded max length")
            }
        }
    }

    private fun readUntilEof(input: BufferedInputStream): ByteArray {
        val output = ByteArrayOutputStream()
        val chunk = ByteArray(8192)
        while (true) {
            val read = input.read(chunk)
            if (read == -1) break
            if (output.size() + read > MAX_WEBSOCKET_MESSAGE_BYTES) {
                throw IOException("HTTP body exceeded max size")
            }
            output.write(chunk, 0, read)
        }
        return output.toByteArray()
    }

    internal fun readExactBytes(input: InputStream, count: Int): ByteArray {
        val buffer = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val read = input.read(buffer, offset, count - offset)
            if (read == -1) {
                throw EOFException("Unexpected EOF after reading $offset of $count bytes")
            }
            offset += read
        }
        return buffer
    }
}

internal class CdpWebSocketConnection private constructor(
    private val input: BufferedInputStream,
    private val output: OutputStream,
    private val onCloseTransport: () -> Unit,
    private val random: SecureRandom,
) : Closeable {
    private val writeLock = Any()

    @Volatile
    private var closed = false

    fun sendText(text: String) {
        sendFrame(OPCODE_TEXT, text.toByteArray(Charsets.UTF_8))
    }

    fun readNextTextMessage(): String? {
        var fragmentBuffer: ByteArrayOutputStream? = null
        var fragmentOpcode = -1

        while (!closed) {
            val b0 = input.read()
            if (b0 == -1) {
                return null
            }
            val b1 = input.read()
            if (b1 == -1) {
                return null
            }

            val fin = (b0 and 0x80) != 0
            val opcode = b0 and 0x0F
            val masked = (b1 and 0x80) != 0
            val len7 = b1 and 0x7F

            val payloadLength: Long = when {
                len7 < 126 -> len7.toLong()
                len7 == 126 -> {
                    val ext = CdpHttpWire.readExactBytes(input, 2)
                    (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
                }
                else -> {
                    val ext = CdpHttpWire.readExactBytes(input, 8)
                    var length = 0L
                    for (i in 0 until 8) {
                        length = (length shl 8) or (ext[i].toInt() and 0xFF).toLong()
                    }
                    length
                }
            }

            if (payloadLength < 0 || payloadLength > MAX_WEBSOCKET_MESSAGE_BYTES) {
                throw IOException("Unsupported WebSocket frame size: $payloadLength")
            }

            val maskKey = if (masked) CdpHttpWire.readExactBytes(input, 4) else null
            val payload = if (payloadLength == 0L) {
                ByteArray(0)
            } else {
                CdpHttpWire.readExactBytes(input, payloadLength.toInt())
            }
            if (maskKey != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                }
            }

            // Control frames may be interleaved between fragmented data frames (RFC 6455 §5.4).
            when (opcode) {
                OPCODE_CLOSE -> {
                    if (!closed) {
                        val closeAck = if (payload.size >= 2) payload.copyOfRange(0, 2) else ByteArray(0)
                        try {
                            sendFrame(OPCODE_CLOSE, closeAck)
                        } catch (_: Exception) {}
                    }
                    return null
                }
                OPCODE_PING -> {
                    try {
                        sendFrame(OPCODE_PONG, payload)
                    } catch (_: Exception) {}
                }
                OPCODE_PONG -> Unit
                OPCODE_TEXT, OPCODE_BINARY -> {
                    if (fin) {
                        if (opcode == OPCODE_TEXT) {
                            return String(payload, Charsets.UTF_8)
                        }
                    } else {
                        fragmentOpcode = opcode
                        fragmentBuffer = ByteArrayOutputStream(payload.size.coerceAtLeast(1024)).apply {
                            write(payload)
                        }
                    }
                }
                OPCODE_CONTINUATION -> {
                    val buffer = fragmentBuffer ?: continue
                    if (buffer.size() + payload.size > MAX_WEBSOCKET_MESSAGE_BYTES) {
                        throw IOException("Fragmented WebSocket message exceeded max size")
                    }
                    buffer.write(payload)
                    if (fin) {
                        val completed = buffer.toByteArray()
                        val completedOpcode = fragmentOpcode
                        fragmentBuffer = null
                        fragmentOpcode = -1
                        if (completedOpcode == OPCODE_TEXT) {
                            return String(completed, Charsets.UTF_8)
                        }
                    }
                }
            }
        }
        return null
    }

    private fun sendFrame(opcode: Int, payload: ByteArray) {
        synchronized(writeLock) {
            if (closed && opcode != OPCODE_CLOSE) {
                throw IOException("WebSocket connection is closed")
            }
            val mask = ByteArray(4)
            random.nextBytes(mask)

            val length = payload.size
            val header = ByteArrayOutputStream(14)
            header.write(0x80 or (opcode and 0x0F))
            when {
                length < 126 -> header.write(0x80 or length)
                length <= 0xFFFF -> {
                    header.write(0x80 or 126)
                    header.write((length ushr 8) and 0xFF)
                    header.write(length and 0xFF)
                }
                else -> {
                    header.write(0x80 or 127)
                    val lenLong = length.toLong()
                    for (shift in 56 downTo 0 step 8) {
                        header.write(((lenLong ushr shift) and 0xFF).toInt())
                    }
                }
            }
            header.write(mask)

            val maskedPayload = ByteArray(length)
            for (i in 0 until length) {
                maskedPayload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            }

            output.write(header.toByteArray())
            output.write(maskedPayload)
            output.flush()
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        try {
            sendFrame(OPCODE_CLOSE, byteArrayOf(0x03, 0xE8.toByte())) // 1000 Normal Closure
        } catch (_: Exception) {}
        try {
            onCloseTransport()
        } catch (_: Exception) {}
    }

    companion object {
        private const val OPCODE_CONTINUATION = 0x0
        private const val OPCODE_TEXT = 0x1
        private const val OPCODE_BINARY = 0x2
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xA

        fun connect(
            inputStream: InputStream,
            outputStream: OutputStream,
            wsPath: String,
            host: String = "localhost",
            onCloseTransport: () -> Unit = {},
            random: SecureRandom = SecureRandom(),
        ): CdpWebSocketConnection {
            val bufferedInput = inputStream as? BufferedInputStream ?: BufferedInputStream(inputStream)
            val nonce = ByteArray(16)
            random.nextBytes(nonce)
            val secKey = Base64.getEncoder().encodeToString(nonce)

            val handshake = buildString {
                append("GET ").append(wsPath).append(" HTTP/1.1\r\n")
                append("Host: ").append(host).append("\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(secKey).append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                append("\r\n")
            }
            outputStream.write(handshake.toByteArray(Charsets.US_ASCII))
            outputStream.flush()

            val (statusCode, headers) = CdpHttpWire.readHttpHeaders(bufferedInput)
            if (statusCode != 101) {
                throw IOException("WebSocket upgrade failed with HTTP $statusCode")
            }
            val expectedAccept = computeWebSocketAccept(secKey)
            val actualAccept = headers["sec-websocket-accept"]?.trim()
            if (actualAccept != expectedAccept) {
                throw IOException("Invalid Sec-WebSocket-Accept header: expected $expectedAccept, got $actualAccept")
            }

            return CdpWebSocketConnection(
                input = bufferedInput,
                output = outputStream,
                onCloseTransport = onCloseTransport,
                random = random,
            )
        }

        internal fun computeWebSocketAccept(secKey: String): String {
            val digest = MessageDigest.getInstance("SHA-1")
                .digest((secKey + WEBSOCKET_GUID).toByteArray(Charsets.US_ASCII))
            return Base64.getEncoder().encodeToString(digest)
        }
    }
}
