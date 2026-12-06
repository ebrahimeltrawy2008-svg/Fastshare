package com.fastshare.app

import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * The short-code fallback, for when the QR code cannot be scanned.
 *
 * Both phones must be on the same Wi-Fi network (home Wi-Fi, or a phone's hotspot). The receiver
 * types the 4-character code shown on the sender's screen; the app broadcasts that code on the local
 * network, the sender answers with its address, port and pairing key, and the two connect exactly
 * like they do after a scan. Nothing is typed except four characters, and the file still travels
 * over one direct TCP connection.
 */
object Discovery {
    const val PORT = 8849
    const val PROBE = "FS4?"
    const val REPLY = "FS4!"
}

/** The answer to a short-code probe. */
data class Found(val host: String, val port: Int, val name: String, val key: String)

/** Runs on the phone that is hosting: answers probes whose code matches. */
class DiscoveryHost(
    private val tcpPort: Int,
    private val code: String,
    private val key: String,
    private val name: String
) {
    private var socket: DatagramSocket? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    fun start() {
        if (running) return
        try {
            val s = DatagramSocket(null)
            s.reuseAddress = true
            s.broadcast = true
            s.bind(InetSocketAddress(Discovery.PORT))
            socket = s
            running = true
            thread = Thread({
                val buffer = ByteArray(256)
                while (running) {
                    try {
                        val packet = DatagramPacket(buffer, buffer.size)
                        s.receive(packet)
                        val text = String(packet.data, 0, packet.length).trim()
                        if (!text.startsWith(Discovery.PROBE)) continue
                        val asked = text.removePrefix(Discovery.PROBE).trim().uppercase()
                        if (asked != code.uppercase()) continue
                        val reply = Discovery.REPLY + "|" + tcpPort + "|" + Wire.esc(name) + "|" + Wire.esc(key)
                        val bytes = reply.toByteArray(Charsets.UTF_8)
                        s.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
                    } catch (_: Exception) {
                        if (!running) break
                    }
                }
            }, "fastshare-discovery").apply {
                isDaemon = true
                start()
            }
        } catch (_: Exception) {
            // The short code simply stays unavailable; the QR code still works.
        }
    }

    fun stop() {
        running = false
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        socket = null
        thread = null
    }
}

/** Runs on the phone that is joining: broadcasts the typed code and waits for an answer. */
object DiscoveryClient {

    fun probe(code: String, timeoutMs: Int): Found? {
        val payload = (Discovery.PROBE + code.uppercase()).toByteArray(Charsets.UTF_8)
        var socket: DatagramSocket? = null
        try {
            val s = DatagramSocket()
            socket = s
            s.broadcast = true
            s.soTimeout = 700
            val broadcast = InetAddress.getByName("255.255.255.255")
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                try {
                    s.send(DatagramPacket(payload, payload.size, broadcast, Discovery.PORT))
                } catch (_: Exception) {
                }
                val buffer = ByteArray(512)
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    s.receive(packet)
                    val text = String(packet.data, 0, packet.length)
                    if (!text.startsWith(Discovery.REPLY)) continue
                    val parts = text.split("|")
                    if (parts.size < 4) continue
                    return Found(
                        host = packet.address.hostAddress ?: continue,
                        port = parts[1].toIntOrNull() ?: Link.PORT,
                        name = Wire.unesc(parts[2]),
                        key = Wire.unesc(parts[3])
                    )
                } catch (_: SocketTimeoutException) {
                }
            }
        } catch (_: Exception) {
        } finally {
            try {
                socket?.close()
            } catch (_: Exception) {
            }
        }
        return null
    }
}
