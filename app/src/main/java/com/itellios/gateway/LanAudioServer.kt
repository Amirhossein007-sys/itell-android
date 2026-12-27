package com.itellios.gateway

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64

/**
 * Minimal RFC 6455 WebSocket server used for the HD audio path (port 8765).
 * The iPhone connects with ws://<android-ip>:8765 and exchanges binary PCM frames.
 */
class LanAudioServer(private val port: Int) {
    private var server: ServerSocket? = null
    @Volatile private var client: Socket? = null
    @Volatile private var out: OutputStream? = null
    private val writeLock = Any()

    @Volatile
    var running = false
        private set

    var onText: ((String) -> Unit)? = null
    var onBinary: ((ByteArray) -> Unit)? = null
    var onClientChanged: ((Boolean) -> Unit)? = null
    var onLog: ((String) -> Unit)? = null

    val hasClient: Boolean get() = client?.isConnected == true && out != null

    fun start(): Boolean {
        if (running) return true
        return try {
            val s = ServerSocket()
            s.reuseAddress = true
            s.bind(InetSocketAddress("0.0.0.0", port))
            server = s
            running = true
            Thread({ acceptLoop(s) }, "lan-audio-accept").apply {
                isDaemon = true
                start()
            }
            onLog?.invoke("LAN: سرور صوت روی پورت $port فعال شد")
            true
        } catch (e: Exception) {
            onLog?.invoke("LAN: خطا در باز کردن پورت $port (${e.message})")
            false
        }
    }

    fun stop() {
        running = false
        try {
            client?.close()
        } catch (_: Exception) {
        }
        client = null
        out = null
        try {
            server?.close()
        } catch (_: Exception) {
        }
        server = null
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running) {
            val socket = try {
                s.accept()
            } catch (_: Exception) {
                break
            }
            Thread({ handleClient(socket) }, "lan-audio-client").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            val input = BufferedInputStream(socket.getInputStream())
            val output = socket.getOutputStream()
            if (!handshake(input, output)) {
                socket.close()
                return
            }
            try {
                client?.close()
            } catch (_: Exception) {
            }
            client = socket
            out = output
            onClientChanged?.invoke(true)
            onLog?.invoke("LAN: آیفون متصل شد")

            val reader = FrameReader(input)
            while (running && !socket.isClosed) {
                val frame = reader.next() ?: break
                when (frame.opcode) {
                    0x1 -> onText?.invoke(String(frame.payload, Charsets.UTF_8))
                    0x2 -> onBinary?.invoke(frame.payload)
                    0x8 -> break
                    0x9 -> sendFrame(0xA, frame.payload)
                }
            }
        } catch (_: Exception) {
        } finally {
            if (client === socket) {
                client = null
                out = null
                onClientChanged?.invoke(false)
                onLog?.invoke("LAN: اتصال آیفون قطع شد")
            }
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun handshake(input: InputStream, output: OutputStream): Boolean {
        val header = StringBuilder()
        var tail = 0
        while (true) {
            val b = input.read()
            if (b < 0) return false
            header.append(b.toChar())
            tail = ((tail shl 8) or b) and 0xFFFFFFFF.toInt()
            if (tail == 0x0D0A0D0A) break
            if (header.length > 8192) return false
        }
        val text = header.toString()
        val keyLine = text.lines().firstOrNull { it.lowercase().startsWith("sec-websocket-key:") } ?: return false
        val key = keyLine.substringAfter(":").trim()
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1")
                .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII))
        )
        val response = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        output.write(response.toByteArray(Charsets.US_ASCII))
        output.flush()
        return true
    }

    fun sendText(text: String): Boolean = sendFrame(0x1, text.toByteArray(Charsets.UTF_8))

    fun sendBinary(data: ByteArray): Boolean = sendFrame(0x2, data)

    private fun sendFrame(opcode: Int, payload: ByteArray): Boolean {
        val stream = out ?: return false
        synchronized(writeLock) {
            return try {
                val header = ByteArrayOutputStream()
                header.write(0x80 or opcode)
                when {
                    payload.size < 126 -> header.write(payload.size)
                    payload.size <= 0xFFFF -> {
                        header.write(126)
                        header.write((payload.size shr 8) and 0xFF)
                        header.write(payload.size and 0xFF)
                    }
                    else -> {
                        header.write(127)
                        val len = payload.size.toLong()
                        for (i in 7 downTo 0) header.write(((len shr (8 * i)) and 0xFF).toInt())
                    }
                }
                stream.write(header.toByteArray())
                stream.write(payload)
                stream.flush()
                true
            } catch (_: Exception) {
                false
            }
        }
    }

    private class Frame(val opcode: Int, val payload: ByteArray)

    private class FrameReader(private val input: InputStream) {
        fun next(): Frame? {
            val b0 = input.read()
            if (b0 < 0) return null
            val opcode = b0 and 0x0F
            val b1 = input.read()
            if (b1 < 0) return null
            val masked = (b1 and 0x80) != 0
            var len = (b1 and 0x7F).toLong()
            if (len == 126L) {
                val hi = input.read()
                val lo = input.read()
                if (hi < 0 || lo < 0) return null
                len = ((hi shl 8) or lo).toLong()
            } else if (len == 127L) {
                var v = 0L
                for (i in 0 until 8) {
                    val x = input.read()
                    if (x < 0) return null
                    v = (v shl 8) or x.toLong()
                }
                len = v
            }
            if (len < 0 || len > 1_000_000) return null
            val mask = if (masked) ByteArray(4).also { readFully(it) } else null
            val payload = ByteArray(len.toInt())
            readFully(payload)
            if (mask != null) {
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                }
            }
            return Frame(opcode, payload)
        }

        private fun readFully(buf: ByteArray) {
            var off = 0
            while (off < buf.size) {
                val n = input.read(buf, off, buf.size - off)
                if (n < 0) throw EOFException()
                off += n
            }
        }
    }
}
