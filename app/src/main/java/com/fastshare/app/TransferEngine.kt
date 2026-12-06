package com.fastshare.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** One file on the move, in either direction. The screen binds one card to each of these. */
class TransferItem(val id: Long, val incoming: Boolean) {
    var name = "File"
    var total = -1L
    var done = 0L
    var base = 0L
    var finished = false
    var savedUri: Uri? = null
    var uri: Uri? = null
    var info = ""
    val startedAt = SystemClock.elapsedRealtime()
    var lastProgressAt = 0L
    var curSpeed = 0L
    private var sampleAt = 0L
    private var sampleBytes = 0L

    /** Speed over the last ~1.5 s, so the number follows the link instead of the whole average. */
    fun sample(transferred: Long) {
        val now = SystemClock.elapsedRealtime()
        lastProgressAt = now
        if (sampleAt == 0L) {
            sampleAt = now
            sampleBytes = transferred
        } else if (now - sampleAt >= 1500) {
            curSpeed = ((transferred - sampleBytes) * 1000) / (now - sampleAt)
            sampleAt = now
            sampleBytes = transferred
        }
        done = transferred
    }

    fun speed(): Long {
        if (curSpeed > 0) return curSpeed
        return averageSpeed()
    }

    fun averageSpeed(): Long {
        val secs = ((SystemClock.elapsedRealtime() - startedAt) / 1000.0).coerceAtLeast(0.001)
        return ((done - base).coerceAtLeast(0) / secs).toLong()
    }
}

/**
 * Everything that happens once two phones are connected: sending queued files one at a time,
 * receiving them into a private .part file, saving finished files to Downloads/FastShare,
 * text messages, and cancelling.
 *
 * One thread reads frames, one thread writes files; everything that touches the screen is posted
 * to the main thread. Files are streamed straight through the socket - no temp copies - which is
 * what keeps the speed flat instead of sawtoothing.
 */
class TransferEngine(
    private val ctx: Context,
    private val partials: PartialStore,
    private val history: HistoryStore,
    private val listener: Listener
) {

    interface Listener {
        fun onPeerName(name: String)
        fun onClosed(reason: String)
        fun onStarted(item: TransferItem)
        fun onProgress(item: TransferItem)
        fun onFinished(item: TransferItem, message: String, ok: Boolean)
        fun onText(body: String)
        fun onQueueChanged(waiting: Int)
    }

    private class Meta(val name: String, val size: Long, val modified: Long)

    private class OutT(val tid: Long, val uri: Uri, val item: TransferItem, val meta: Meta) {
        val accepted = CountDownLatch(1)
        val doneLatch = CountDownLatch(1)
        @Volatile var offset = 0L
        @Volatile var reject: String? = null
        @Volatile var completed = false
        @Volatile var cancelled = false
    }

    private class InT(val tid: Long, val item: TransferItem, val partial: Partial) {
        @Volatile var finished = false
    }

    private val main = Handler(Looper.getMainLooper())
    private val writer = Executors.newSingleThreadExecutor()
    private val saver = Executors.newSingleThreadExecutor()
    private val rng = SecureRandom()

    private val queue = ArrayDeque<Uri>()
    private val outgoing = HashMap<Long, OutT>()
    private val incoming = HashMap<Long, InT>()

    private var conn: LinkConn? = null
    private var reader: Thread? = null
    private var sending = false
    private var lastQueueSize = -1
    private var expectedKey: String? = null

    @Volatile
    var closed = true
        private set

    /** Name this phone shows to the other one. */
    var localName: String = ""

    val waiting: Int
        @Synchronized get() = queue.size

    // ------------------------------------------------------------------ attach

    /**
     * Starts the link. [expectedKey] is set on the phone that hosts the hotspot: the other phone must
     * present the key from the QR code, otherwise the connection is refused.
     */
    fun attach(connection: LinkConn, myName: String, myKey: String, expectedKey: String? = null) {
        conn = connection
        closed = false
        this.expectedKey = expectedKey
        localName = myName
        reader = Thread({
            try {
                connection.write(Wire.hello(myKey, myName))
                while (!connection.closed) {
                    val line = connection.readLine() ?: break
                    if (!handle(connection, line)) break
                }
            } catch (_: Exception) {
            }
            finishLink("The connection closed")
        }, "fastshare-reader").apply { start() }
    }

    fun shutdown(reason: String) {
        if (closed) return
        closed = true
        try {
            conn?.write(Wire.bye("bye"))
        } catch (_: Exception) {
        }
        conn?.close()
        conn = null
        finishLink(reason)
    }

    private fun finishLink(reason: String) {
        closed = true
        conn?.close()
        conn = null
        synchronized(this) {
            queue.clear()
            sending = false
        }
        for (o in outgoing.values.toList()) {
            o.cancelled = true
            o.accepted.countDown()
            o.doneLatch.countDown()
        }
        outgoing.clear()
        for (i in incoming.values.toList()) {
            val item = i.item
            if (!item.finished) {
                item.finished = true
                item.info = "Interrupted at " + Fmt.bytes(i.partial.length) + " • continues next time"
                main.post { listener.onFinished(item, item.info, false) }
            }
        }
        incoming.clear()
        reader = null
        main.post { listener.onClosed(reason) }
    }

    // ----------------------------------------------------------------- sending

    @Synchronized
    fun enqueue(uris: List<Uri>) {
        if (closed) return
        queue.addAll(uris)
        notifyQueue()
        pump()
    }

    @Synchronized
    private fun notifyQueue() {
        if (queue.size == lastQueueSize) return
        lastQueueSize = queue.size
        val n = queue.size
        main.post { listener.onQueueChanged(n) }
    }

    private fun pump() {
        val c = conn ?: return
        val next: Uri
        synchronized(this) {
            if (sending || closed) return
            next = queue.removeFirstOrNull() ?: return
            sending = true
        }
        notifyQueue()
        writer.execute {
            try {
                sendOne(c, next)
            } catch (e: Exception) {
                // sendOne reports its own failures
            } finally {
                synchronized(this) { sending = false }
                main.post { pump() }
            }
        }
    }

    private fun sendOne(c: LinkConn, uri: Uri) {
        val meta = try {
            queryMeta(uri)
        } catch (e: Exception) {
            null
        }
        if (meta == null) {
            reportQuick(uri, "Could not read the file")
            return
        }
        if (meta.size <= 0) {
            reportQuick(uri, "That file is empty or its size is unknown")
            return
        }
        val tid = rng.nextLong() and Long.MAX_VALUE
        val item = TransferItem(tid, incoming = false)
        item.name = meta.name
        item.total = meta.size
        item.uri = uri
        val o = OutT(tid, uri, item, meta)
        synchronized(this) { outgoing[tid] = o }
        main.post { listener.onStarted(item) }

        try {
            c.write(Wire.offer(tid, meta.size, Wire.fingerprint(meta.name, meta.size, meta.modified), meta.name))
        } catch (e: Exception) {
            failOut(o, "The connection closed")
            return
        }
        if (!o.accepted.await(20, TimeUnit.SECONDS)) {
            failOut(o, "The other phone did not answer")
            return
        }
        val reject = o.reject
        if (reject != null) {
            failOut(o, reject)
            return
        }
        var sent = o.offset.coerceIn(0, meta.size)
        item.base = sent
        item.done = sent
        item.info = if (sent > 0) "Resuming from ${Fmt.bytes(sent)}" else "Sending"
        main.post { listener.onProgress(item) }
        try {
            openSource(uri).use { source ->
                Wire.skipFully(source, sent)
                while (sent < meta.size && !o.cancelled && !c.closed) {
                    val len = minOf(Link.BLOCK, meta.size - sent)
                    val at = sent
                    c.writeData(
                        Wire.data(tid, at, len),
                        source,
                        len,
                        { part ->
                            item.sample(at + part)
                            main.post { listener.onProgress(item) }
                        },
                        { o.cancelled || c.closed }
                    )
                    sent += len
                }
            }
        } catch (e: Exception) {
            if (o.cancelled) {
                try {
                    c.write(Wire.cancel(tid))
                } catch (_: Exception) {
                }
                endOut(o, "Canceled", false)
            } else {
                failOut(o, "Connection problem: ${e.message ?: "interrupted"}")
            }
            return
        }
        if (o.cancelled) {
            endOut(o, "Canceled", false)
            return
        }
        try {
            c.write(Wire.end(tid))
        } catch (_: Exception) {
        }
        item.info = "Finishing on the other phone"
        main.post { listener.onProgress(item) }
        o.doneLatch.await(10, TimeUnit.MINUTES)
        if (o.completed) {
            item.done = meta.size
            endOut(o, "Sent • ${Fmt.bytes(meta.size)} • avg ${Fmt.speed(item.averageSpeed())}", true)
        } else if (o.cancelled) {
            endOut(o, "Canceled", false)
        } else {
            endOut(o, "The other phone could not save the file", false)
        }
    }

    private fun reportQuick(uri: Uri, why: String) {
        val item = TransferItem(rng.nextLong() and Long.MAX_VALUE, incoming = false)
        item.name = uri.lastPathSegment ?: "File"
        item.uri = uri
        item.finished = true
        main.post {
            listener.onStarted(item)
            listener.onFinished(item, why, false)
        }
    }

    private fun failOut(o: OutT, why: String) = endOut(o, why, false)

    private fun endOut(o: OutT, message: String, ok: Boolean) {
        synchronized(this) { outgoing.remove(o.tid) }
        o.doneLatch.countDown()
        o.accepted.countDown()
        val item = o.item
        if (item.finished) return
        item.finished = true
        item.info = message
        main.post {
            listener.onFinished(item, message, ok)
            if (ok) {
                history.add(HistoryItem(System.currentTimeMillis(), item.name, item.total, false, ""))
            }
        }
    }

    fun cancel(id: Long) {
        val o = synchronized(this) { outgoing[id] }
        if (o != null) {
            o.cancelled = true
            o.accepted.countDown()
            return
        }
        val i = synchronized(this) { incoming[id] }
        if (i != null) {
            i.finished = true
            try {
                conn?.write(Wire.cancel(id))
            } catch (_: Exception) {
            }
            synchronized(this) { incoming.remove(id) }
            saver.execute { i.partial.delete() }
            val item = i.item
            item.finished = true
            item.info = "Canceled"
            main.post { listener.onFinished(item, "Canceled", false) }
        }
    }

    fun sendText(body: String) {
        val c = conn ?: return
        Thread {
            try {
                c.write(Wire.text(body))
            } catch (_: Exception) {
            }
        }.start()
    }

    // --------------------------------------------------------------- receiving

    /** Returns false when the link should be closed. */
    private fun handle(c: LinkConn, line: String): Boolean {
        if (line.isEmpty()) return true
        val parts = line.split("|", limit = 8)
        return when (parts[0]) {
            "HELLO" -> {
                val third = parts.getOrNull(2).orEmpty()
                val name = if (parts.size > 3) Wire.unesc(parts[3]) else ""
                val want = expectedKey
                if (want != null && third != "OK") {
                    // The phone that opened the hotspot checks the key from its QR code.
                    if (third != want) {
                        reply(c, Wire.bye("key"))
                        main.post { listener.onClosed("The pairing key did not match") }
                        return false
                    }
                    reply(c, Wire.helloOk(localName))
                }
                main.post { listener.onPeerName(name) }
                true
            }
            "BYE" -> false
            "OFFER" -> {
                if (parts.size >= 5) {
                    onOffer(
                        c,
                        parts[1].toLongOrNull() ?: return true,
                        parts[2].toLongOrNull() ?: 0L,
                        parts[3],
                        Wire.unesc(parts[4])
                    )
                }
                true
            }
            "ACCEPT" -> {
                val tid = parts[1].toLongOrNull()
                val o = tid?.let { synchronized(this) { outgoing[it] } }
                if (o != null) {
                    o.offset = parts.getOrNull(2)?.toLongOrNull() ?: 0L
                    o.accepted.countDown()
                }
                true
            }
            "REJECT" -> {
                val tid = parts[1].toLongOrNull()
                val o = tid?.let { synchronized(this) { outgoing[it] } }
                if (o != null) {
                    o.reject = Wire.unesc(parts.getOrNull(2).orEmpty()).ifBlank { "Refused" }
                    o.accepted.countDown()
                }
                true
            }
            "DATA" -> {
                val tid = parts[1].toLongOrNull() ?: return true
                val offset = parts.getOrNull(2)?.toLongOrNull() ?: 0L
                val len = parts.getOrNull(3)?.toLongOrNull() ?: 0L
                onData(c, tid, offset, len)
                true
            }
            "END" -> {
                val tid = parts[1].toLongOrNull()
                if (tid != null) onEnd(c, tid)
                true
            }
            "DONE" -> {
                val tid = parts[1].toLongOrNull()
                val o = tid?.let { synchronized(this) { outgoing[it] } }
                if (o != null) {
                    o.completed = parts.getOrNull(2) == "1"
                    o.doneLatch.countDown()
                }
                true
            }
            "CANCEL" -> {
                val tid = parts[1].toLongOrNull()
                val o = tid?.let { synchronized(this) { outgoing[it] } }
                if (o != null) {
                    o.cancelled = true
                    o.accepted.countDown()
                    o.doneLatch.countDown()
                }
                val i = tid?.let { synchronized(this) { incoming[it] } }
                if (i != null) {
                    val keep = parts.getOrNull(2) == "1"
                    synchronized(this) { incoming.remove(tid) }
                    i.finished = true
                    val item = i.item
                    item.finished = true
                    item.info = if (keep) "Stopped at ${Fmt.bytes(i.partial.length)}" else "Canceled by the other phone"
                    if (!keep) saver.execute { i.partial.delete() }
                    main.post { listener.onFinished(item, item.info, false) }
                }
                true
            }
            "TEXT" -> {
                val body = Wire.unesc(line.removePrefix("TEXT|"))
                history.add(
                    HistoryItem(
                        System.currentTimeMillis(),
                        body.lineSequence().firstOrNull().orEmpty().take(60),
                        0,
                        true,
                        "",
                        body
                    )
                )
                main.post { listener.onText(body) }
                true
            }
            else -> true
        }
    }

    private fun onOffer(c: LinkConn, tid: Long, size: Long, fp: String, name: String) {
        if (size <= 0 || fp.isBlank()) {
            reply(c, Wire.reject(tid, "Invalid offer"))
            return
        }
        val partial = try {
            partials.open(fp, name, size)
        } catch (e: Exception) {
            reply(c, Wire.reject(tid, "Cannot store the file"))
            return
        }
        val need = (size - partial.length) + size + (50L shl 20)
        if (ctx.filesDir.usableSpace < need) {
            reply(c, Wire.reject(tid, "Not enough free space"))
            main.post { listener.onText("Not enough free space for $name") }
            return
        }
        val item = TransferItem(tid, incoming = true)
        item.name = name
        item.total = size
        item.base = partial.length
        item.done = partial.length
        item.info = if (partial.length > 0) "Resuming from ${Fmt.bytes(partial.length)}" else "Receiving"
        synchronized(this) { incoming[tid] = InT(tid, item, partial) }
        main.post { listener.onStarted(item) }
        reply(c, Wire.accept(tid, partial.length))
    }

    private fun onData(c: LinkConn, tid: Long, offset: Long, len: Long) {
        val inv = synchronized(this) { incoming[tid] }
        if (inv == null || inv.finished) {
            // Nothing waits for this block any more: read it out so the stream stays in step.
            try {
                c.skipData(len)
            } catch (_: Exception) {
            }
            return
        }
        if (offset != inv.partial.length) {
            try {
                c.skipData(len)
            } catch (_: Exception) {
            }
            return
        }
        val written = try {
            inv.partial.write(offset, len, c.data(len))
        } catch (e: Exception) {
            -1L
        }
        if (written < 0) {
            synchronized(this) { incoming.remove(tid) }
            reply(c, Wire.reject(tid, "Could not save the data"))
            inv.finished = true
            val item = inv.item
            item.finished = true
            main.post { listener.onFinished(item, "Could not save the data. Is the storage full?", false) }
            return
        }
        val item = inv.item
        item.sample(written)
        main.post { listener.onProgress(item) }
    }

    private fun onEnd(c: LinkConn, tid: Long) {
        val inv = synchronized(this) { incoming[tid] }
        if (inv == null) {
            reply(c, Wire.done(tid, false))
            return
        }
        inv.finished = true
        synchronized(this) { incoming.remove(tid) }
        val item = inv.item
        val partial = inv.partial
        if (!partial.complete) {
            reply(c, Wire.done(tid, false))
            item.finished = true
            main.post { listener.onFinished(item, "Received ${Fmt.bytes(partial.length)} of ${Fmt.bytes(item.total)}", false) }
            return
        }
        item.info = "Saving to Downloads"
        main.post { listener.onProgress(item) }
        saver.execute {
            val saved = try {
                partial.input().use { saveToDownloads(item.name, it, item) }
            } catch (e: Exception) {
                null
            }
            if (saved != null) partial.delete()
            reply(c, Wire.done(tid, saved != null))
            item.finished = true
            if (saved != null) {
                item.savedUri = saved.second
                item.done = item.total
                item.info = "Saved to Downloads/FastShare • ${Fmt.bytes(item.total)} • avg ${Fmt.speed(item.averageSpeed())}"
                history.add(HistoryItem(System.currentTimeMillis(), item.name, item.total, true, saved.second?.toString() ?: ""))
                main.post { listener.onFinished(item, item.info, true) }
            } else {
                main.post { listener.onFinished(item, "Received, but could not save the file", false) }
            }
        }
    }

    private fun reply(c: LinkConn, line: String) {
        try {
            c.write(line)
        } catch (_: Exception) {
        }
    }

    // ----------------------------------------------------------------- helpers

    private fun openSource(uri: Uri): InputStream =
        if (uri.scheme == "file") FileInputStream(File(uri.path ?: "")) else
            ctx.contentResolver.openInputStream(uri) ?: throw IOException("Cannot open the file")

    private fun queryMeta(uri: Uri): Meta? {
        var name = uri.lastPathSegment ?: "file"
        var size = -1L
        var modified = 0L
        if (uri.scheme == "file") {
            val f = File(uri.path ?: "")
            name = uri.getQueryParameter("fsname") ?: f.name
            size = f.length()
            modified = f.lastModified()
        } else {
            ctx.contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0) c.getString(ni)?.let { name = it }
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                    val mi = c.getColumnIndex("last_modified")
                    val di = c.getColumnIndex("date_modified")
                    if (mi >= 0 && !c.isNull(mi)) {
                        modified = c.getLong(mi)
                    } else if (di >= 0 && !c.isNull(di)) {
                        modified = c.getLong(di) * 1000
                    }
                }
            }
        }
        if (size < 0) return null
        return Meta(sanitizeName(name), size, modified)
    }

    /** Writes [input] to Downloads/FastShare. Returns the saved name and (Android 10+) its Uri. */
    @Suppress("DEPRECATION")
    private fun saveToDownloads(rawName: String, input: InputStream, item: TransferItem): Pair<String, Uri?>? {
        val name = sanitizeName(rawName)
        var savedUri: Uri? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/FastShare")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            try {
                val out = ctx.contentResolver.openOutputStream(uri) ?: throw IOException("No output stream")
                out.use { copyWithProgress(input, it, item) }
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                ctx.contentResolver.update(uri, done, null, null)
                savedUri = uri
            } catch (e: Exception) {
                ctx.contentResolver.delete(uri, null, null)
                throw e
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "FastShare")
            if (!dir.exists() && !dir.mkdirs()) throw IOException("Cannot create $dir")
            val target = uniqueFile(dir, name)
            FileOutputStream(target).use { out -> copyWithProgress(input, out, item) }
        }
        return name to savedUri
    }

    private fun copyWithProgress(input: InputStream, out: OutputStream, item: TransferItem) {
        val buf = ByteArray(2 shl 20)
        var done = 0L
        var lastUi = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            done += n
            val now = SystemClock.elapsedRealtime()
            if (now - lastUi > 400) {
                lastUi = now
                val d = done
                main.post {
                    if (item.total > 0) {
                        item.info = "Saving to Downloads… ${((d * 100) / item.total).coerceIn(0, 100)}%"
                        listener.onProgress(item)
                    }
                }
            }
        }
    }

    fun sanitizeName(raw: String): String {
        val cleaned = raw.replace(Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]"), "_").trim().trimStart('.')
        return cleaned.ifEmpty { "file" }.take(150)
    }

    private fun uniqueFile(dir: File, name: String): File {
        var f = File(dir, name)
        if (!f.exists()) return f
        val dot = name.lastIndexOf('.')
        val base = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var i = 1
        while (f.exists()) {
            f = File(dir, "$base ($i)$ext")
            i++
        }
        return f
    }
}
