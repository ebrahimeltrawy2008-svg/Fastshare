package com.fastshare.app

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.util.TreeMap
import java.util.zip.CRC32

/*
 * Pure-Kotlin core of resumable big-file transfers (no Android classes, so it can be unit tested on a JVM).
 *
 * A big file is cut into chunks (32 MB). Every chunk is its own Nearby FILE payload preceded by a small
 * BYTES header. The receiver appends verified chunks to a private ".part" file and tells the sender how far
 * it got (ACK). When the link drops, the .part file stays; on the next OFFER of the same file (same
 * fingerprint) the receiver answers ACCEPT with the offset it already has and the sender continues there.
 */

/** Text messages exchanged as Nearby BYTES payloads. */
sealed class Msg {
    data class Hello(val version: Int) : Msg()
    data class Offer(val tid: Long, val size: Long, val chunk: Long, val fp: String, val name: String) : Msg()
    data class Accept(val tid: Long, val offset: Long) : Msg()
    data class Reject(val tid: Long, val reason: String) : Msg()
    data class Chunk(val tid: Long, val offset: Long, val len: Long, val crc: Long, val payloadId: Long) : Msg()
    data class Ack(val tid: Long, val offset: Long) : Msg()
    data class Nack(val tid: Long, val offset: Long) : Msg()
    data class Done(val tid: Long, val ok: Boolean) : Msg()
    /** [keep] = the sender only hit a problem: the receiver keeps its partial file so a retry can continue. */
    data class Cancel(val tid: Long, val keep: Boolean = false) : Msg()
}

object Wire {
    const val VERSION = 2
    const val CHUNK_SIZE = 32L * 1024 * 1024
    const val BIG_FILE = 64L * 1024 * 1024
    const val WINDOW = 2

    fun hello() = "HELLO|$VERSION"
    fun offer(tid: Long, size: Long, chunk: Long, fp: String, name: String) =
        "OFFER|$tid|$size|$chunk|$fp|${name.replace('\n', ' ')}"

    fun accept(tid: Long, offset: Long) = "ACCEPT|$tid|$offset"
    fun reject(tid: Long, reason: String) = "REJECT|$tid|${reason.replace('|', ' ')}"
    fun chunk(tid: Long, offset: Long, len: Long, crc: Long, payloadId: Long) =
        "CHUNK|$tid|$offset|$len|$crc|$payloadId"

    fun ack(tid: Long, offset: Long) = "ACK|$tid|$offset"
    fun nack(tid: Long, offset: Long) = "NACK|$tid|$offset"
    fun done(tid: Long, ok: Boolean) = "DONE|$tid|${if (ok) 1 else 0}"
    fun cancel(tid: Long, keep: Boolean = false) = "CANCEL|$tid|${if (keep) 1 else 0}"

    /** Returns null for anything that is not a (valid) v2 control message. */
    fun parse(s: String): Msg? {
        return try {
            val p = s.split("|", limit = 6)
            when (p[0]) {
                "HELLO" -> Msg.Hello(p[1].toInt())
                "OFFER" -> Msg.Offer(p[1].toLong(), p[2].toLong(), p[3].toLong(), p[4], p[5])
                "ACCEPT" -> Msg.Accept(p[1].toLong(), p[2].toLong())
                "REJECT" -> Msg.Reject(p[1].toLong(), p.getOrElse(2) { "" })
                "CHUNK" -> Msg.Chunk(p[1].toLong(), p[2].toLong(), p[3].toLong(), p[4].toLong(), p[5].toLong())
                "ACK" -> Msg.Ack(p[1].toLong(), p[2].toLong())
                "NACK" -> Msg.Nack(p[1].toLong(), p[2].toLong())
                "DONE" -> Msg.Done(p[1].toLong(), p[2] == "1")
                "CANCEL" -> Msg.Cancel(p[1].toLong(), p.getOrNull(2) == "1")
                else -> null
            }
        } catch (e: Exception) {
            null
        }
    }

    /** Same file => same fingerprint, so a partial download can be matched to the file offered again. */
    fun fingerprint(name: String, size: Long, modified: Long): String {
        val md = MessageDigest.getInstance("SHA-1")
        val bytes = md.digest("$name|$size|$modified".toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }.take(24)
    }

    fun useChunks(size: Long, peerVersion: Int) = peerVersion >= 2 && size >= BIG_FILE
}

/** Sender-side bookkeeping: which chunk may be sent next, given the ACKs received so far. */
class SendWindow(val size: Long, val chunk: Long, start: Long, val window: Int = Wire.WINDOW) {
    var acked = start
        private set
    var next = start
        private set

    private fun inFlight(): Int = if (next <= acked) 0 else ((next - acked + chunk - 1) / chunk).toInt()

    val done: Boolean get() = acked >= size

    /** (offset, length) of the next chunk to send, or null when the window is full or all is sent. */
    fun nextChunk(): Pair<Long, Long>? {
        if (next >= size || inFlight() >= window) return null
        val len = minOf(chunk, size - next)
        val off = next
        next += len
        return off to len
    }

    /** Returns false when the ACK is not one we expect (ignored). */
    fun onAck(offset: Long): Boolean {
        if (offset <= acked || offset > next) return false
        if (offset % chunk != 0L && offset != size) return false
        acked = offset
        return true
    }

    /** The receiver rejected a chunk: continue again from [offset] (an earlier ACK point). */
    fun rewind(offset: Long) {
        if (offset in 0..next) {
            acked = offset
            next = offset
        }
    }
}

object RangeCopy {
    /** Copies [len] bytes starting at [offset] of [open]'s stream into [out]; returns the CRC32. */
    fun copy(open: () -> InputStream, offset: Long, len: Long, out: File): Long {
        val crc = CRC32()
        open().use { input ->
            skipFully(input, offset)
            out.outputStream().buffered(1 shl 16).use { o ->
                val buf = ByteArray(1 shl 20)
                var left = len
                while (left > 0) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) throw IOException("Source ended early")
                    o.write(buf, 0, n)
                    crc.update(buf, 0, n)
                    left -= n
                }
            }
        }
        return crc.value
    }

    private fun skipFully(input: InputStream, count: Long) {
        var left = count
        while (left > 0) {
            val n = input.skip(left)
            if (n > 0) {
                left -= n
            } else {
                if (input.read() < 0) throw IOException("Source ended early")
                left--
            }
        }
    }
}

/** A partially received file inside the app's private storage. */
class Partial(private val data: File, private val metaFile: File, val name: String, val size: Long, val chunk: Long) {
    /** Bytes safely stored (always a whole number of chunks, or the full size). */
    var length: Long = data.length()
        private set

    val complete: Boolean get() = length >= size

    /**
     * Appends one verified chunk. Returns false (and leaves the file unchanged) when the offset is not the
     * current end, the data is short or the CRC does not match.
     */
    fun append(offset: Long, len: Long, crc: Long, input: InputStream): Boolean {
        if (offset != length || len <= 0 || offset + len > size) return false
        val c = CRC32()
        var written = 0L
        RandomAccessFile(data, "rw").use { raf ->
            raf.seek(offset)
            val buf = ByteArray(1 shl 20)
            while (written < len) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), len - written).toInt())
                if (n < 0) break
                raf.write(buf, 0, n)
                c.update(buf, 0, n)
                written += n
            }
            if (written != len || c.value != crc) {
                raf.setLength(offset)
                return false
            }
        }
        length = offset + len
        return true
    }

    fun input(): InputStream = data.inputStream()

    fun delete() {
        data.delete()
        metaFile.delete()
    }

    fun touch() {
        data.setLastModified(System.currentTimeMillis())
    }
}

class PartialStore(private val dir: File) {
    init {
        dir.mkdirs()
    }

    private fun data(fp: String) = File(dir, "$fp.part")
    private fun meta(fp: String) = File(dir, "$fp.meta")

    /** Opens (resuming if a matching partial exists) or creates the partial for [fp]. */
    fun open(fp: String, name: String, size: Long, chunk: Long): Partial {
        require(fp.matches(Regex("[0-9a-f]{8,64}"))) { "bad fingerprint" }
        val d = data(fp)
        val m = meta(fp)
        val expect = "$name\n$size\n$chunk"
        val same = d.exists() && m.exists() && m.readText() == expect
        if (!same) {
            d.delete()
            m.writeText(expect)
        }
        // Keep only whole chunks: a half-written chunk is useless.
        var have = d.length().coerceAtMost(size)
        if (have < size) have -= have % chunk
        if (have != d.length()) RandomAccessFile(d, "rw").use { it.setLength(have) }
        val p = Partial(d, m, name, size, chunk)
        p.touch()
        return p
    }

    data class Info(val fp: String, val name: String, val size: Long, val bytes: Long)

    fun list(): List<Info> {
        val out = ArrayList<Info>()
        dir.listFiles { f -> f.name.endsWith(".part") }?.forEach { f ->
            val fp = f.name.removeSuffix(".part")
            val m = meta(fp)
            if (!m.exists()) return@forEach
            val l = m.readText().split("\n")
            if (l.size >= 2) out.add(Info(fp, l[0], l[1].toLongOrNull() ?: -1, f.length()))
        }
        return out
    }

    fun totalBytes(): Long = dir.listFiles()?.sumOf { it.length() } ?: 0L

    fun clear() {
        dir.listFiles()?.forEach { it.delete() }
    }

    /** Removes partials not touched for [maxAgeMs] (and orphans). Returns the number removed. */
    fun sweep(maxAgeMs: Long, now: Long = System.currentTimeMillis()): Int {
        var n = 0
        dir.listFiles()?.forEach { f ->
            val orphan = f.name.endsWith(".meta") && !data(f.name.removeSuffix(".meta")).exists()
            if (orphan || now - f.lastModified() > maxAgeMs) {
                if (f.delete()) n++
            }
        }
        return n
    }
}

/** Receiver-side: chunks may arrive out of order; they are appended strictly in order. */
class ChunkReceiver(val partial: Partial) {
    class Ready(
        val offset: Long,
        val len: Long,
        val crc: Long,
        val open: () -> InputStream,
        val dispose: () -> Unit
    )

    sealed class Outcome {
        data class Stored(val newLength: Long) : Outcome()
        data class Bad(val resumeFrom: Long) : Outcome()
    }

    private val waiting = TreeMap<Long, Ready>()

    fun offer(r: Ready): List<Outcome> {
        val out = ArrayList<Outcome>()
        if (r.offset < partial.length) { // a repeat of something we already have
            r.dispose()
            return out
        }
        waiting[r.offset]?.dispose()
        waiting[r.offset] = r
        while (true) {
            val next = waiting[partial.length] ?: break
            waiting.remove(next.offset)
            val ok = try {
                next.open().use { partial.append(next.offset, next.len, next.crc, it) }
            } catch (e: Exception) {
                false
            } finally {
                next.dispose()
            }
            if (ok) {
                out.add(Outcome.Stored(partial.length))
            } else {
                dropAll()
                out.add(Outcome.Bad(partial.length))
                break
            }
        }
        return out
    }

    fun dropAll() {
        waiting.values.forEach { it.dispose() }
        waiting.clear()
    }
}
