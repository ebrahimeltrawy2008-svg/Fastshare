package com.fastshare.app

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * A tiny HTTP server that lets a browser on the same Wi-Fi / hotspot browse a folder on this phone,
 * download from it (with resume support) and upload files to Downloads/FastShare.
 *
 * Security: every request except the page itself needs a login cookie obtained with the PIN shown on
 * the phone. Wrong PINs are rate limited, uploads need a custom header (blocks cross-site posts), and
 * the browser can only reach files inside the folder the user picked (Android enforces that).
 */
class WebServer(
    private val ctx: Context,
    private val tree: Uri?,
    val pin: String,
    val allowUpload: Boolean
) {
    @Volatile
    var port: Int = 0
        private set

    @Volatile
    var running: Boolean = false
        private set

    @Volatile
    var lastActivity: Long = System.currentTimeMillis()
        private set

    val sentBytes = AtomicLong()
    val receivedBytes = AtomicLong()
    val signedIn: Int get() = tokens.size

    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool()
    private val tokens: MutableSet<String> = ConcurrentHashMap.newKeySet()
    private val attempts = ConcurrentHashMap<String, LongArray>() // ip -> [failures, lockedUntil]
    private val random = SecureRandom()
    private var indexBytes: ByteArray? = null

    // ------------------------------------------------------------------ lifecycle

    @Throws(IOException::class)
    fun start() {
        val ss = bindServer()
        server = ss
        port = ss.localPort
        running = true
        lastActivity = System.currentTimeMillis()
        Thread({ acceptLoop(ss) }, "fastshare-web").start()
    }

    fun stop() {
        running = false
        tokens.clear()
        try {
            server?.close()
        } catch (_: IOException) {
        }
        pool.shutdownNow()
    }

    fun signOutAll() {
        tokens.clear()
    }

    private fun touch() {
        lastActivity = System.currentTimeMillis()
    }

    private fun bindServer(): ServerSocket {
        for (p in 8080..8099) {
            val s = ServerSocket()
            try {
                s.reuseAddress = true
                s.bind(InetSocketAddress(p))
                return s
            } catch (_: IOException) {
                try {
                    s.close()
                } catch (_: IOException) {
                }
            }
        }
        val s = ServerSocket()
        s.reuseAddress = true
        s.bind(InetSocketAddress(0))
        return s
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running && !ss.isClosed) {
            val s = try {
                ss.accept()
            } catch (_: IOException) {
                break
            }
            try {
                pool.execute {
                    try {
                        handle(s)
                    } catch (_: Exception) {
                        // client went away or sent something odd: just drop the connection
                    } finally {
                        try {
                            s.close()
                        } catch (_: IOException) {
                        }
                    }
                }
            } catch (_: Exception) {
                try {
                    s.close()
                } catch (_: IOException) {
                }
                break
            }
        }
    }

    // -------------------------------------------------------------------- routing

    private fun handle(s: Socket) {
        s.soTimeout = 60_000
        s.tcpNoDelay = true
        val input = BufferedInputStream(s.getInputStream(), 64 * 1024)
        val out = BufferedOutputStream(s.getOutputStream(), 64 * 1024)
        touch()

        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) return
        val method = parts[0]
        val target = parts[1]

        val headers = HashMap<String, String>()
        var total = 0
        while (true) {
            val h = readLine(input) ?: return
            if (h.isEmpty()) break
            total += h.length
            if (total > 32 * 1024) {
                sendText(out, 431, "Request Header Fields Too Large", "too large")
                return
            }
            val i = h.indexOf(':')
            if (i > 0) headers[h.substring(0, i).trim().lowercase(Locale.US)] = h.substring(i + 1).trim()
        }

        val qi = target.indexOf('?')
        val path = if (qi >= 0) target.substring(0, qi) else target
        val params = parseQuery(if (qi >= 0) target.substring(qi + 1) else "")
        val ip = s.inetAddress?.hostAddress ?: "?"

        when {
            method == "GET" && path == "/" -> serveIndex(out)
            method == "POST" && path == "/api/login" -> login(out, input, headers, ip)
            !isAuthed(headers) -> sendText(out, 401, "Unauthorized", "unauthorized")
            method == "GET" && path == "/api/list" -> listFolder(out, params["id"])
            method == "GET" && path == "/dl" ->
                download(out, params["id"], params["inline"] == "1", headers["range"])
            method == "POST" && path == "/api/upload" -> upload(out, input, params["name"], headers)
            else -> sendText(out, 404, "Not Found", "not found")
        }
    }

    // ----------------------------------------------------------------------- auth

    private fun isAuthed(headers: Map<String, String>): Boolean {
        val cookie = headers["cookie"] ?: return false
        for (part in cookie.split(';')) {
            val p = part.trim()
            if (p.startsWith("fs=")) return tokens.contains(p.substring(3))
        }
        return false
    }

    private fun login(out: OutputStream, input: InputStream, headers: Map<String, String>, ip: String) {
        val now = System.currentTimeMillis()
        val state = attempts.getOrPut(ip) { LongArray(2) }
        val locked = synchronized(state) { state[1] > now }
        if (locked) {
            sendText(out, 429, "Too Many Requests", "locked")
            return
        }
        val len = headers["content-length"]?.toIntOrNull() ?: 0
        if (len < 1 || len > 64) {
            sendText(out, 400, "Bad Request", "bad request")
            return
        }
        val body = ByteArray(len)
        DataInputStream(input).readFully(body)
        val given = String(body, Charsets.UTF_8).trim().toByteArray(Charsets.UTF_8)
        val ok = MessageDigest.isEqual(given, pin.toByteArray(Charsets.UTF_8))
        if (ok) {
            synchronized(state) {
                state[0] = 0
                state[1] = 0
            }
            val raw = ByteArray(16)
            random.nextBytes(raw)
            val token = raw.joinToString("") { String.format(Locale.US, "%02x", it) }
            tokens.add(token)
            send(
                out, 200, "OK", "text/plain", "ok".toByteArray(),
                listOf("Set-Cookie" to "fs=$token; Path=/; HttpOnly; SameSite=Strict")
            )
        } else {
            synchronized(state) {
                state[0]++
                if (state[0] >= 5) {
                    state[0] = 0
                    state[1] = now + 60_000
                }
            }
            sendText(out, 401, "Unauthorized", "bad pin")
        }
    }

    // ------------------------------------------------------------------- the page

    private fun serveIndex(out: OutputStream) {
        val bytes = indexBytes ?: ctx.assets.open("index.html").use { it.readBytes() }.also { indexBytes = it }
        send(
            out, 200, "OK", "text/html; charset=utf-8", bytes,
            listOf(
                "Content-Security-Policy" to "default-src 'self'; script-src 'unsafe-inline'; " +
                    "style-src 'unsafe-inline'; img-src 'self' data: blob:; media-src 'self'; " +
                    "connect-src 'self'; frame-ancestors 'none'",
                "X-Frame-Options" to "DENY"
            )
        )
    }

    // -------------------------------------------------------------------- listing

    private fun listFolder(out: OutputStream, id: String?) {
        val t = tree
        val sb = StringBuilder()
        sb.append("{\"canUpload\":").append(allowUpload)
        sb.append(",\"canBrowse\":").append(t != null)
        if (t == null) {
            sb.append(",\"id\":\"\",\"name\":\"\",\"entries\":[]}")
            sendJson(out, sb.toString())
            return
        }
        try {
            val rootId = DocumentsContract.getTreeDocumentId(t)
            val docId = id ?: rootId
            sb.append(",\"id\":").append(jstr(docId))
            if (id == null) sb.append(",\"name\":").append(jstr(rootDisplayName(t, rootId)))
            sb.append(",\"entries\":[")
            val uri = DocumentsContract.buildChildDocumentsUriUsingTree(t, docId)
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            var first = true
            var count = 0
            ctx.contentResolver.query(uri, cols, null, null, null)?.use { c ->
                while (c.moveToNext() && count < 20000) {
                    val isDir = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR
                    if (!first) sb.append(',')
                    first = false
                    count++
                    sb.append("{\"id\":").append(jstr(c.getString(0) ?: ""))
                    sb.append(",\"n\":").append(jstr(c.getString(1) ?: ""))
                    sb.append(",\"d\":").append(isDir)
                    sb.append(",\"s\":").append(if (c.isNull(3)) -1L else c.getLong(3))
                    sb.append(",\"m\":").append(if (c.isNull(4)) 0L else c.getLong(4))
                    sb.append('}')
                }
            }
            sb.append("]}")
            sendJson(out, sb.toString())
        } catch (e: SecurityException) {
            sendText(out, 403, "Forbidden", "forbidden")
        } catch (e: Exception) {
            sendText(out, 404, "Not Found", "not found")
        }
    }

    private fun rootDisplayName(t: Uri, rootId: String): String {
        var name: String? = null
        try {
            val uri = DocumentsContract.buildDocumentUriUsingTree(t, rootId)
            ctx.contentResolver.query(
                uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null
            )?.use { c ->
                if (c.moveToFirst()) name = c.getString(0)
            }
        } catch (_: Exception) {
        }
        return name ?: "Shared folder"
    }

    // ------------------------------------------------------------------- download

    private fun download(out: OutputStream, id: String?, inline: Boolean, range: String?) {
        val t = tree
        if (t == null || id == null) {
            sendText(out, 404, "Not Found", "not found")
            return
        }
        try {
            val uri = DocumentsContract.buildDocumentUriUsingTree(t, id)
            var name = "file"
            var size = -1L
            var mime = "application/octet-stream"
            var found = false
            ctx.contentResolver.query(
                uri,
                arrayOf(
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                    DocumentsContract.Document.COLUMN_SIZE,
                    DocumentsContract.Document.COLUMN_MIME_TYPE
                ),
                null, null, null
            )?.use { c ->
                if (c.moveToFirst()) {
                    found = true
                    name = c.getString(0) ?: "file"
                    if (!c.isNull(1)) size = c.getLong(1)
                    mime = c.getString(2) ?: mime
                }
            }
            if (!found || mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                sendText(out, 404, "Not Found", "not found")
                return
            }
            val pfd = ctx.contentResolver.openFileDescriptor(uri, "r")
            if (pfd == null) {
                sendText(out, 404, "Not Found", "not found")
                return
            }
            pfd.use {
                if (size < 0) size = pfd.statSize
                var start = 0L
                var end = size - 1
                var partial = false
                if (range != null && range.startsWith("bytes=") && size >= 0) {
                    val spec = range.substring(6).split(",")[0].trim()
                    val dash = spec.indexOf('-')
                    if (dash >= 0) {
                        val a = spec.substring(0, dash)
                        val b = spec.substring(dash + 1)
                        if (a.isEmpty()) {
                            val n = b.toLongOrNull()
                            if (n != null) start = maxOf(0L, size - n)
                        } else {
                            start = a.toLongOrNull() ?: 0L
                            if (b.isNotEmpty()) end = minOf(end, b.toLongOrNull() ?: end)
                        }
                        partial = true
                        if (start > end || start >= size) {
                            send(
                                out, 416, "Range Not Satisfiable", "text/plain", ByteArray(0),
                                listOf("Content-Range" to "bytes */$size")
                            )
                            return
                        }
                    }
                }
                val length = if (size >= 0) end - start + 1 else -1L
                val safeMime = mime.startsWith("image/") || mime.startsWith("video/") ||
                    mime.startsWith("audio/") || mime == "application/pdf"
                val showInline = inline && safeMime
                val cleanName = name.replace(Regex("[\\r\\n\"\\\\]"), "_")
                val encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
                val disposition = (if (showInline) "inline" else "attachment") +
                    "; filename=\"$cleanName\"; filename*=UTF-8''$encoded"

                val head = StringBuilder()
                head.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
                head.append("Content-Type: ").append(if (showInline) mime else "application/octet-stream").append("\r\n")
                if (length >= 0) head.append("Content-Length: ").append(length).append("\r\n")
                if (partial) head.append("Content-Range: bytes $start-$end/$size\r\n")
                head.append("Accept-Ranges: bytes\r\n")
                head.append("Content-Disposition: ").append(disposition).append("\r\n")
                head.append("Content-Security-Policy: sandbox\r\n")
                head.append("X-Content-Type-Options: nosniff\r\n")
                head.append("Cache-Control: no-store\r\n")
                head.append("Connection: close\r\n\r\n")
                out.write(head.toString().toByteArray(Charsets.ISO_8859_1))

                val fis = FileInputStream(pfd.fileDescriptor)
                if (start > 0) {
                    try {
                        fis.channel.position(start)
                    } catch (_: Exception) {
                        var skipped = 0L
                        while (skipped < start) {
                            val n = fis.skip(start - skipped)
                            if (n <= 0) break
                            skipped += n
                        }
                    }
                }
                val buf = ByteArray(256 * 1024)
                var left = if (length >= 0) length else Long.MAX_VALUE
                while (left > 0) {
                    val n = fis.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n)
                    left -= n
                    sentBytes.addAndGet(n.toLong())
                    touch()
                }
                out.flush()
            }
        } catch (e: SecurityException) {
            sendText(out, 403, "Forbidden", "forbidden")
        } catch (e: IOException) {
            throw e // client disconnected mid-download: handled by the caller
        } catch (e: Exception) {
            sendText(out, 404, "Not Found", "not found")
        }
    }

    // --------------------------------------------------------------------- upload

    private fun upload(out: OutputStream, input: InputStream, rawName: String?, headers: Map<String, String>) {
        if (!allowUpload) {
            sendText(out, 403, "Forbidden", "uploads are off")
            return
        }
        // A custom header cannot be added by another website's form, which blocks cross-site uploads.
        if (headers["x-fs"] != "1") {
            sendText(out, 403, "Forbidden", "forbidden")
            return
        }
        val len = headers["content-length"]?.toLongOrNull()
        if (len == null || len < 0) {
            sendText(out, 411, "Length Required", "length required")
            return
        }
        val name = sanitizeName(rawName ?: "upload.bin")
        try {
            saveUpload(name, input, len)
        } catch (e: IOException) {
            throw e
        } catch (e: Exception) {
            sendText(out, 500, "Server Error", "could not save")
            return
        }
        sendJson(out, "{\"ok\":true}")
    }

    @Suppress("DEPRECATION")
    private fun saveUpload(name: String, input: InputStream, len: Long) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/FastShare")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Cannot create file")
            try {
                val os = ctx.contentResolver.openOutputStream(uri) ?: throw IOException("No output stream")
                os.use { copyExact(input, it, len) }
                val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                ctx.contentResolver.update(uri, done, null, null)
            } catch (e: Exception) {
                ctx.contentResolver.delete(uri, null, null) // never leave a half-written file behind
                throw e
            }
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "FastShare")
            if (!dir.exists() && !dir.mkdirs()) throw IOException("Cannot create folder")
            val target = uniqueFile(dir, name)
            try {
                FileOutputStream(target).use { copyExact(input, it, len) }
            } catch (e: Exception) {
                target.delete()
                throw e
            }
        }
    }

    private fun copyExact(input: InputStream, output: OutputStream, len: Long) {
        val buf = ByteArray(256 * 1024)
        var left = len
        while (left > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
            if (n < 0) throw EOFException("Upload interrupted")
            output.write(buf, 0, n)
            left -= n
            receivedBytes.addAndGet(n.toLong())
            touch()
        }
    }

    private fun sanitizeName(raw: String): String {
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

    // ---------------------------------------------------------------- HTTP helpers

    private fun readLine(input: InputStream): String? {
        val sb = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) sb.append(c.toChar())
            if (sb.length > 8192) return null
        }
        return sb.toString()
    }

    private fun parseQuery(q: String): Map<String, String> {
        val map = HashMap<String, String>()
        if (q.isEmpty()) return map
        for (pair in q.split('&')) {
            val i = pair.indexOf('=')
            val k = if (i >= 0) pair.substring(0, i) else pair
            val v = if (i >= 0) pair.substring(i + 1) else ""
            try {
                map[URLDecoder.decode(k, "UTF-8")] = URLDecoder.decode(v, "UTF-8")
            } catch (_: Exception) {
            }
        }
        return map
    }

    private fun send(
        out: OutputStream,
        code: Int,
        status: String,
        type: String,
        body: ByteArray,
        extra: List<Pair<String, String>> = emptyList()
    ) {
        val head = StringBuilder()
        head.append("HTTP/1.1 ").append(code).append(' ').append(status).append("\r\n")
        head.append("Content-Type: ").append(type).append("\r\n")
        head.append("Content-Length: ").append(body.size).append("\r\n")
        head.append("Connection: close\r\n")
        head.append("Cache-Control: no-store\r\n")
        head.append("X-Content-Type-Options: nosniff\r\n")
        for ((k, v) in extra) head.append(k).append(": ").append(v).append("\r\n")
        head.append("\r\n")
        out.write(head.toString().toByteArray(Charsets.ISO_8859_1))
        out.write(body)
        out.flush()
    }

    private fun sendText(out: OutputStream, code: Int, status: String, text: String) =
        send(out, code, status, "text/plain; charset=utf-8", text.toByteArray(Charsets.UTF_8))

    private fun sendJson(out: OutputStream, json: String) =
        send(out, 200, "OK", "application/json; charset=utf-8", json.toByteArray(Charsets.UTF_8))

    private fun jstr(s: String): String {
        val sb = StringBuilder("\"")
        for (ch in s) {
            when {
                ch == '"' -> sb.append("\\\"")
                ch == '\\' -> sb.append("\\\\")
                ch == '\n' -> sb.append("\\n")
                ch == '\r' -> sb.append("\\r")
                ch == '\t' -> sb.append("\\t")
                ch.code < 0x20 -> sb.append(String.format(Locale.US, "\\u%04x", ch.code))
                else -> sb.append(ch)
            }
        }
        return sb.append('"').toString()
    }
}
