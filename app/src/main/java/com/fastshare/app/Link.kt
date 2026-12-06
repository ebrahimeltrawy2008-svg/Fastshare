package com.fastshare.app

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * The wire between the two phones: one plain TCP socket over the sender's own hotspot.
 *
 * Why a socket instead of Google's Nearby Connections: Nearby picks the medium itself, starts on
 * Bluetooth and upgrades to Wi-Fi part-way through a transfer, which is why the speed used to start
 * at a few KB/s and swing up and down. With our own hotspot the Wi-Fi link is up before the first
 * byte moves, and a TCP stream keeps it busy from start to finish.
 *
 * Every frame is one UTF-8 line ending in '\n'. A DATA frame is followed by exactly [len] raw bytes,
 * so no base64 and no temp files: the sender reads the source file straight into the socket and the
 * receiver writes it straight to its .part file.
 */
object Link {
    const val PORT = 8848

    /** Bytes moved per DATA frame. Big enough to keep the link full, small enough to show progress. */
    const val BLOCK = 1L * 1024 * 1024

    /** Socket buffers: 1 MB each way keeps the radio busy even when the CPU is writing to disk. */
    private const val SOCKET_BUFFER = 1 * 1024 * 1024
    const val MAX_LINE = 64 * 1024

    fun tune(socket: Socket) {
        try {
            socket.tcpNoDelay = true
            socket.sendBufferSize = SOCKET_BUFFER
            socket.receiveBufferSize = SOCKET_BUFFER
            socket.soTimeout = 0
        } catch (_: Exception) {
        }
    }
}

/** Server side of the link: the phone that hosts the hotspot listens here. */
class LinkServer(private val port: Int = Link.PORT) {

    private var server: ServerSocket? = null

    @Volatile
    var running = false
        private set

    @Throws(IOException::class)
    fun start(): Int {
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(port))
        server = s
        running = true
        return s.localPort
    }

    /** Blocks until the other phone connects, or returns null when the server was stopped. */
    fun accept(): Socket? {
        val s = server ?: return null
        return try {
            val socket = s.accept()
            Link.tune(socket)
            socket
        } catch (_: Exception) {
            null
        }
    }

    fun stop() {
        running = false
        try {
            server?.close()
        } catch (_: Exception) {
        }
        server = null
    }
}

/**
 * One open connection. Reads frames on the caller's thread; writes are serialised so a control
 * message can never land in the middle of a file's bytes.
 */
class LinkConn(private val socket: Socket) {

    private val input = BufferedInputStream(socket.getInputStream(), 256 * 1024)
    private val output = BufferedOutputStream(socket.getOutputStream(), 256 * 1024)
    private val writeLock = Any()

    @Volatile
    var closed = false
        private set

    /** Next frame line, or null when the other phone closed the connection. */
    fun readLine(): String? {
        val sb = StringBuilder()
        while (true) {
            val b = try {
                input.read()
            } catch (_: IOException) {
                return null
            }
            if (b < 0) return if (sb.isEmpty()) null else sb.toString()
            if (b == '\n'.code) return sb.toString()
            if (sb.length < Link.MAX_LINE) sb.append(b.toChar())
        }
    }

    @Throws(IOException::class)
    fun write(line: String) {
        synchronized(writeLock) {
            output.write(line.toByteArray(Charsets.UTF_8))
            output.write('\n'.code)
            output.flush()
        }
    }

    /**
     * Sends [header] and then [len] bytes of [src] as one DATA frame.
     * Returns the number of bytes sent; throws when the other side goes away or [cancelled] turns true.
     */
    @Throws(IOException::class)
    fun writeData(
        header: String,
        src: InputStream,
        len: Long,
        onProgress: (Long) -> Unit,
        cancelled: () -> Boolean
    ): Long {
        synchronized(writeLock) {
            output.write(header.toByteArray(Charsets.UTF_8))
            output.write('\n'.code)
            val buf = ByteArray(256 * 1024)
            var left = len
            var sent = 0L
            while (left > 0) {
                if (cancelled()) throw IOException("Canceled")
                val n = src.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n < 0) throw IOException("Source ended early")
                output.write(buf, 0, n)
                left -= n
                sent += n
                onProgress(sent)
            }
            output.flush()
            return sent
        }
    }

    /**
     * A view of the next [len] bytes of the stream. Reading it moves the connection forward by
     * exactly that many bytes, which is how a DATA frame is consumed.
     */
    fun data(len: Long): InputStream = object : InputStream() {
        private var left = len

        override fun read(): Int {
            if (left <= 0) return -1
            val b = input.read()
            if (b >= 0) left--
            return b
        }

        override fun read(b: ByteArray, off: Int, count: Int): Int {
            if (left <= 0) return -1
            val n = input.read(b, off, minOf(count.toLong(), left).toInt())
            if (n > 0) left -= n
            return n
        }
    }

    /** Throws away exactly [len] bytes (a block that no longer fits the file we already have). */
    @Throws(IOException::class)
    fun skipData(len: Long) {
        val buf = ByteArray(64 * 1024)
        var left = len
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw IOException("Connection closed")
            left -= n
        }
    }

    fun close() {
        if (closed) return
        closed = true
        try {
            output.flush()
        } catch (_: Exception) {
        }
        try {
            socket.close()
        } catch (_: Exception) {
        }
    }
}

/**
 * What the QR code carries: the hotspot to join, the port to call and this phone's fixed key.
 *
 * Format: FS3|<ssid>|<password>|<port>|<key>|<name>
 */
data class PairCode(
    val ssid: String,
    val pass: String,
    val port: Int,
    val key: String,
    val host: String
) {
    fun encode(): String = "FS3|" + Wire.esc(ssid) + "|" + Wire.esc(pass) + "|" + port + "|" +
        Wire.esc(key) + "|" + Wire.esc(host)

    companion object {
        fun parse(raw: String?): PairCode? {
            val text = raw?.trim().orEmpty()
            if (!text.startsWith("FS3|")) return null
            val p = text.split("|")
            if (p.size < 5) return null
            val port = p[3].toIntOrNull() ?: return null
            return PairCode(
                ssid = Wire.unesc(p[1]),
                pass = Wire.unesc(p[2]),
                port = port,
                key = Wire.unesc(p[4]),
                host = if (p.size > 5) Wire.unesc(p[5]) else ""
            )
        }
    }
}
