package com.fastshare.app

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.security.MessageDigest

/*
 * Pure-Kotlin pieces of the transfer protocol (no Android classes, so they can be unit tested on a JVM).
 *
 * The file is NOT cut into pieces any more. The two phones hold one continuous TCP stream and the
 * sender writes the file into it straight from the source file. That removes the pauses the old
 * chunked design had at every 32 MB boundary (copy to a temp file, wait for the other phone's ACK).
 *
 * Resuming still works: the receiver keeps a private ".part" file and answers every OFFER with the
 * number of bytes it already has, so the sender skips that many bytes and continues from there.
 */

/** Control frames of the link. Every frame is one UTF-8 line ending in '\n'. */
object Wire {
    const val VERSION = 3

    fun hello(key: String, name: String) = "HELLO|$VERSION|${esc(key)}|${esc(name)}"
    fun helloOk(name: String) = "HELLO|$VERSION|OK|${esc(name)}"
    fun bye(reason: String) = "BYE|${esc(reason)}"

    fun offer(tid: Long, size: Long, fp: String, name: String) = "OFFER|$tid|$size|$fp|${esc(name)}"
    fun accept(tid: Long, offset: Long) = "ACCEPT|$tid|$offset"
    fun reject(tid: Long, reason: String) = "REJECT|$tid|${esc(reason)}"
    fun data(tid: Long, offset: Long, len: Long) = "DATA|$tid|$offset|$len"
    fun end(tid: Long) = "END|$tid"
    fun done(tid: Long, ok: Boolean) = "DONE|$tid|${if (ok) 1 else 0}"
    fun cancel(tid: Long, keep: Boolean = false) = "CANCEL|$tid|${if (keep) 1 else 0}"
    fun text(body: String) = "TEXT|${esc(body)}"

    /** A '|' inside a name, key or message would break the frame, so it is escaped. */
    fun esc(s: String) = s.replace("\\", "\\\\").replace("|", "\\p").replace("\n", "\\n").replace("\r", "")

    fun unesc(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'p' -> sb.append('|')
                    'n' -> sb.append('\n')
                    '\\' -> sb.append('\\')
                    else -> sb.append(s[i + 1])
                }
                i += 2
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString()
    }

    /** Same file => same fingerprint, so a partial download can be matched to the file offered again. */
    fun fingerprint(name: String, size: Long, modified: Long): String {
        val md = MessageDigest.getInstance("SHA-1")
        val bytes = md.digest("$name|$size|$modified".toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }.take(24)
    }

    /** Skips [count] bytes of a source stream, reading when the stream cannot skip. */
    @Throws(IOException::class)
    fun skipFully(input: InputStream, count: Long) {
        var left = count
        val buf = ByteArray(1 shl 16)
        while (left > 0) {
            val n = input.skip(left)
            if (n > 0) {
                left -= n
            } else {
                val read = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (read < 0) throw IOException("Source ended early")
                left -= read
            }
        }
    }
}

/** A partially received file inside the app's private storage. */
class Partial(
    private val data: File,
    private val metaFile: File,
    val name: String,
    val size: Long
) {
    /** Bytes safely stored. */
    var length: Long = data.length()
        private set

    val complete: Boolean get() = length >= size

    /**
     * Writes exactly [len] bytes read from [input] at [offset] and returns the new length,
     * or -1 when the offset was not where the file currently ends (nothing is written then).
     */
    fun write(offset: Long, len: Long, input: InputStream): Long {
        if (offset != length || len < 0 || offset + len > size) return -1
        var written = 0L
        RandomAccessFile(data, "rw").use { raf ->
            raf.seek(offset)
            val buf = ByteArray(1 shl 20)
            while (written < len) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), len - written).toInt())
                if (n < 0) break
                raf.write(buf, 0, n)
                written += n
            }
            if (written != len) {
                raf.setLength(offset)
                return -1
            }
        }
        length = offset + len
        return length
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
    fun open(fp: String, name: String, size: Long): Partial {
        require(fp.matches(Regex("[0-9a-f]{8,64}"))) { "bad fingerprint" }
        val d = data(fp)
        val m = meta(fp)
        val expect = "$name\n$size"
        val same = d.exists() && m.exists() && m.readText() == expect
        if (!same) {
            d.delete()
            m.writeText(expect)
        }
        val have = d.length().coerceAtMost(size)
        if (have != d.length()) RandomAccessFile(d, "rw").use { it.setLength(have) }
        val p = Partial(d, m, name, size)
        p.touch()
        return p
    }

    data class Info(val fp: String, val name: String, val size: Long, val bytes: Long)

    fun list(): List<Info> {
        val result = ArrayList<Info>()
        dir.listFiles { f -> f.name.endsWith(".part") }?.forEach { f ->
            val fp = f.name.removeSuffix(".part")
            val m = meta(fp)
            if (!m.exists()) return@forEach
            val lines = m.readText().split("\n")
            if (lines.size >= 2) result.add(Info(fp, lines[0], lines[1].toLongOrNull() ?: -1, f.length()))
        }
        return result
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
