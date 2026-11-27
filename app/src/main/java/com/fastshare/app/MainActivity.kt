package com.fastshare.app

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.Executors

/**
 * FastShare: peer-to-peer file sharing using Google's Nearby Connections API.
 *
 * Devices find each other over Bluetooth/BLE, then Nearby automatically upgrades
 * the link to Wi-Fi Direct / hotspot, which is what makes transfers fast.
 *
 * Protocol (very small):
 *   1. Sender sends a BYTES payload  "META|<filePayloadId>|<sizeBytes>|<fileName>"
 *   2. Sender sends the FILE payload (streamed straight from the content URI)
 *   3. Receiver copies the finished file to Downloads/FastShare using the real name
 */
class MainActivity : AppCompatActivity() {

    private enum class Mode { IDLE, ADVERTISING, DISCOVERING, CONNECTED }

    private val client by lazy { Nearby.getConnectionsClient(this) }
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private lateinit var etName: EditText
    private lateinit var btnSend: Button
    private lateinit var btnReceive: Button
    private lateinit var btnPick: Button
    private lateinit var btnStop: Button
    private lateinit var tvStatus: TextView
    private lateinit var tvDevices: TextView
    private lateinit var devicesList: LinearLayout
    private lateinit var tvTransfers: TextView
    private lateinit var transfersList: LinearLayout

    private var mode = Mode.IDLE
    private var connectedId: String? = null
    private var connectedName: String = ""
    private var pendingAction: (() -> Unit)? = null

    private val discovered = LinkedHashMap<String, String>()
    private val transfers = HashMap<Long, Transfer>()
    private val knownMeta = HashMap<Long, Pair<String, Long>>()
    private val pendingUris = ArrayList<Uri>()

    // ---------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        etName = findViewById(R.id.etName)
        btnSend = findViewById(R.id.btnSend)
        btnReceive = findViewById(R.id.btnReceive)
        btnPick = findViewById(R.id.btnPick)
        btnStop = findViewById(R.id.btnStop)
        tvStatus = findViewById(R.id.tvStatus)
        tvDevices = findViewById(R.id.tvDevices)
        devicesList = findViewById(R.id.devicesList)
        tvTransfers = findViewById(R.id.tvTransfers)
        transfersList = findViewById(R.id.transfersList)

        etName.setText(Build.MODEL.take(30))

        btnReceive.setOnClickListener { ensurePermissions { startReceiving() } }
        btnSend.setOnClickListener { ensurePermissions { startDiscovering() } }
        btnPick.setOnClickListener { pickFiles.launch(arrayOf("*/*")) }
        btnStop.setOnClickListener { stopEverything() }

        refreshUi()
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        try {
            client.stopAdvertising()
            client.stopDiscovery()
            client.stopAllEndpoints()
        } catch (_: Exception) {
        }
        transfers.values.forEach { closeQuietly(it) }
        ioExecutor.shutdown()
    }

    // -------------------------------------------------------------- permissions

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            val action = pendingAction
            pendingAction = null
            if (result.values.all { it }) {
                action?.invoke()
            } else {
                setStatus("Permissions are required for nearby sharing. Please allow them and try again.")
            }
        }

    private fun requiredPermissions(): List<String> = when {
        Build.VERSION.SDK_INT >= 33 -> listOf(
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.NEARBY_WIFI_DEVICES
        )
        Build.VERSION.SDK_INT >= 31 -> listOf(
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.ACCESS_FINE_LOCATION
        )
        Build.VERSION.SDK_INT >= 29 -> listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        else -> listOf(
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
    }

    private fun ensurePermissions(action: () -> Unit) {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            action()
        } else {
            pendingAction = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    // ------------------------------------------------------------ file picking

    private val pickFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) sendUris(uris)
        }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val uris: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND ->
                listOfNotNull(IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java))
            Intent.ACTION_SEND_MULTIPLE ->
                IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                    ?: emptyList()
            else -> return
        }
        intent.action = null // do not process the same share twice
        if (uris.isNotEmpty()) sendUris(uris)
    }

    // ------------------------------------------------------ advertise / discover

    private fun deviceName(): String =
        etName.text.toString().trim().ifEmpty { Build.MODEL.take(30) }

    private fun resetNearby() {
        client.stopAdvertising()
        client.stopDiscovery()
        client.stopAllEndpoints()
        discovered.clear()
        connectedId = null
        rebuildDevices()
    }

    private fun startReceiving() {
        resetNearby()
        mode = Mode.ADVERTISING
        refreshUi()
        setStatus("Waiting for a sender…\nOn the other phone tap Send and choose \"${deviceName()}\".")
        val options = AdvertisingOptions.Builder().setStrategy(STRATEGY).build()
        client.startAdvertising(deviceName(), SERVICE_ID, connectionCallback, options)
            .addOnFailureListener { e ->
                mode = Mode.IDLE
                refreshUi()
                setStatus("Could not start receiving: ${e.message}\nMake sure Bluetooth, Wi-Fi and Location are on.")
            }
    }

    private fun startDiscovering() {
        resetNearby()
        mode = Mode.DISCOVERING
        refreshUi()
        setStatus("Searching for nearby phones…\nOn the other phone open FastShare and tap Receive.")
        val options = DiscoveryOptions.Builder().setStrategy(STRATEGY).build()
        client.startDiscovery(SERVICE_ID, discoveryCallback, options)
            .addOnFailureListener { e ->
                mode = Mode.IDLE
                refreshUi()
                setStatus("Could not start searching: ${e.message}\nMake sure Bluetooth, Wi-Fi and Location are on.")
            }
    }

    private fun connectTo(endpointId: String, name: String) {
        setStatus("Connecting to $name…")
        client.requestConnection(deviceName(), endpointId, connectionCallback)
            .addOnFailureListener { e -> setStatus("Could not connect to $name: ${e.message}") }
    }

    private fun stopEverything() {
        connectedId?.let { client.disconnectFromEndpoint(it) }
        onLinkDown("Stopped.")
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            discovered[endpointId] = info.endpointName
            rebuildDevices()
            setStatus("Found ${discovered.size} device(s). Tap one to connect.")
        }

        override fun onEndpointLost(endpointId: String) {
            discovered.remove(endpointId)
            rebuildDevices()
        }
    }

    private val connectionCallback = object : ConnectionLifecycleCallback() {
        @Suppress("DEPRECATION")
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            val name = info.endpointName
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Connect to $name?")
                .setMessage("Check that this code is the same on both phones:\n\n${info.authenticationToken}")
                .setCancelable(false)
                .setPositiveButton("Accept") { _, _ ->
                    connectedName = name
                    client.acceptConnection(endpointId, payloadCallback)
                }
                .setNegativeButton("Reject") { _, _ -> client.rejectConnection(endpointId) }
                .show()
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            when (result.status.statusCode) {
                ConnectionsStatusCodes.STATUS_OK -> {
                    client.stopAdvertising()
                    client.stopDiscovery()
                    connectedId = endpointId
                    mode = Mode.CONNECTED
                    window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    discovered.clear()
                    rebuildDevices()
                    refreshUi()
                    setStatus("Connected to $connectedName. Keep this screen open while sending.")
                    if (pendingUris.isNotEmpty()) {
                        val list = pendingUris.toList()
                        pendingUris.clear()
                        sendUris(list)
                    }
                }
                ConnectionsStatusCodes.STATUS_CONNECTION_REJECTED ->
                    setStatus("Connection was rejected.")
                else ->
                    setStatus("Connection failed (${result.status.statusMessage ?: result.status.statusCode}).")
            }
        }

        override fun onDisconnected(endpointId: String) {
            onLinkDown("Disconnected.")
        }
    }

    private fun onLinkDown(message: String) {
        try {
            client.stopAdvertising()
            client.stopDiscovery()
            client.stopAllEndpoints()
        } catch (_: Exception) {
        }
        connectedId = null
        mode = Mode.IDLE
        discovered.clear()
        rebuildDevices()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        transfers.values.filter { !it.finished }.forEach { finish(it, "Interrupted", false) }
        refreshUi()
        setStatus(message)
    }

    // ----------------------------------------------------------------- sending

    private fun sendUris(uris: List<Uri>) {
        val endpoint = connectedId
        if (endpoint == null) {
            pendingUris.addAll(uris)
            setStatus("${pendingUris.size} file(s) ready. Tap Send to find the other phone (it must tap Receive).")
            return
        }
        uris.forEach { sendOne(endpoint, it) }
    }

    private fun sendOne(endpoint: String, uri: Uri) {
        var name = uri.lastPathSegment ?: "file"
        var size = -1L
        try {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (ni >= 0) c.getString(ni)?.let { name = it }
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
            val pfd = contentResolver.openFileDescriptor(uri, "r")
                ?: throw IOException("Cannot open $name")
            val filePayload = Payload.fromFile(pfd)
            val meta = Payload.fromBytes("META|${filePayload.id}|$size|$name".toByteArray(Charsets.UTF_8))

            val t = Transfer(filePayload.id, incoming = false)
            t.name = name
            t.nameKnown = true
            t.total = size
            t.pfd = pfd
            transfers[t.id] = t
            addTransferView(t)
            updateTitle(t)
            t.info.text = "Waiting for the other phone…"

            client.sendPayload(endpoint, meta)
            client.sendPayload(endpoint, filePayload)
        } catch (e: Exception) {
            val t = Transfer(System.nanoTime(), incoming = false)
            t.name = name
            addTransferView(t)
            updateTitle(t)
            finish(t, "Could not send: ${e.message}", false)
        }
    }

    // --------------------------------------------------------------- receiving

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            when (payload.type) {
                Payload.Type.BYTES -> handleBytes(payload.asBytes())
                Payload.Type.FILE -> {
                    val t = transfers.getOrPut(payload.id) { newIncoming(payload.id) }
                    t.payload = payload
                }
                else -> Unit
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            val t = transfers[update.payloadId] ?: return // bytes payloads land here too: ignore
            if (update.totalBytes > 0) t.total = update.totalBytes
            when (update.status) {
                PayloadTransferUpdate.Status.IN_PROGRESS -> updateProgress(t, update.bytesTransferred, false)
                PayloadTransferUpdate.Status.SUCCESS -> {
                    updateProgress(t, if (t.total > 0) t.total else update.bytesTransferred, true)
                    if (t.incoming) {
                        t.received = true
                        tryFinalize(t)
                    } else {
                        finish(t, "Sent • ${fmt(t.total)} • avg ${fmt(avgSpeed(t, t.total))}/s", true)
                    }
                }
                PayloadTransferUpdate.Status.FAILURE -> finish(t, "Failed", false)
                PayloadTransferUpdate.Status.CANCELED -> finish(t, "Canceled", false)
            }
        }
    }

    private fun handleBytes(bytes: ByteArray?) {
        val text = bytes?.toString(Charsets.UTF_8) ?: return
        if (!text.startsWith("META|")) return
        val parts = text.split("|", limit = 4)
        if (parts.size < 4) return
        val id = parts[1].toLongOrNull() ?: return
        val size = parts[2].toLongOrNull() ?: -1L
        val name = parts[3]
        knownMeta[id] = name to size
        transfers[id]?.let { t ->
            t.name = name
            t.nameKnown = true
            if (size > 0) t.total = size
            updateTitle(t)
            tryFinalize(t)
        }
    }

    private fun newIncoming(id: Long): Transfer {
        val t = Transfer(id, incoming = true)
        knownMeta[id]?.let { (n, s) ->
            t.name = n
            t.nameKnown = true
            if (s > 0) t.total = s
        }
        addTransferView(t)
        updateTitle(t)
        return t
    }

    /** Save once both the file bytes and the real file name have arrived. */
    private fun tryFinalize(t: Transfer) {
        if (!t.incoming || !t.received || !t.nameKnown || t.saving || t.finished) return
        t.saving = true
        t.info.text = "Saving…"
        ioExecutor.execute {
            val saved = try {
                copyToDownloads(t)
            } catch (e: Exception) {
                null
            }
            runOnUiThread {
                if (saved != null) {
                    finish(t, "Saved to Downloads/FastShare • ${fmt(t.total)} • avg ${fmt(avgSpeed(t, t.total))}/s", true)
                } else {
                    finish(t, "Received, but could not save the file", false)
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun copyToDownloads(t: Transfer): String? {
        val payload = t.payload ?: return null
        val received = payload.asFile() ?: return null
        val pfd = received.asParcelFileDescriptor()
        val name = sanitizeName(t.name)

        ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/FastShare")
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                    ?: return null
                try {
                    val out = contentResolver.openOutputStream(uri) ?: throw IOException("No output stream")
                    out.use { input.copyTo(it, 1 shl 20) }
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    contentResolver.update(uri, done, null, null)
                } catch (e: Exception) {
                    contentResolver.delete(uri, null, null)
                    throw e
                }
            } else {
                val dir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "FastShare"
                )
                if (!dir.exists() && !dir.mkdirs()) throw IOException("Cannot create $dir")
                val target = uniqueFile(dir, name)
                FileOutputStream(target).use { out -> input.copyTo(out, 1 shl 20) }
            }
        }
        // Remove Nearby's temporary copy (returns null / fails harmlessly on newer Android).
        try {
            received.asJavaFile()?.delete()
        } catch (_: Throwable) {
        }
        return name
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

    // ---------------------------------------------------------------------- UI

    private inner class Transfer(val id: Long, val incoming: Boolean) {
        var name = "Incoming file"
        var nameKnown = false
        var total = -1L
        var payload: Payload? = null
        var pfd: ParcelFileDescriptor? = null
        var received = false
        var saving = false
        var finished = false
        val startedAt = SystemClock.elapsedRealtime()
        var lastUiAt = 0L

        val title = TextView(this@MainActivity).apply { textSize = 15f }
        val bar = ProgressBar(this@MainActivity, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 1000
        }
        val info = TextView(this@MainActivity).apply { textSize = 12f }
        val view = LinearLayout(this@MainActivity).apply {
            orientation = LinearLayout.VERTICAL
            val pad = dp(12)
            setPadding(pad, pad, pad, pad)
            setBackgroundResource(R.drawable.card_bg)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
            addView(title)
            addView(bar)
            addView(info)
        }
    }

    private fun addTransferView(t: Transfer) {
        tvTransfers.visibility = View.VISIBLE
        transfersList.addView(t.view, 0)
    }

    private fun updateTitle(t: Transfer) {
        t.title.text = (if (t.incoming) "↓  " else "↑  ") + t.name
    }

    private fun updateProgress(t: Transfer, transferred: Long, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - t.lastUiAt < 200) return
        t.lastUiAt = now
        if (t.total > 0) {
            t.bar.isIndeterminate = false
            t.bar.progress = ((transferred * 1000) / t.total).toInt().coerceIn(0, 1000)
        } else {
            t.bar.isIndeterminate = true
        }
        val totalText = if (t.total > 0) " / ${fmt(t.total)}" else ""
        t.info.text = "${fmt(transferred)}$totalText • ${fmt(avgSpeed(t, transferred))}/s"
    }

    private fun avgSpeed(t: Transfer, bytes: Long): Long {
        val secs = ((SystemClock.elapsedRealtime() - t.startedAt) / 1000.0).coerceAtLeast(0.001)
        return (bytes / secs).toLong()
    }

    private fun finish(t: Transfer, message: String, ok: Boolean) {
        t.finished = true
        t.bar.isIndeterminate = false
        if (ok) t.bar.progress = 1000
        t.info.text = (if (ok) "✓ " else "✗ ") + message
        closeQuietly(t)
    }

    private fun closeQuietly(t: Transfer) {
        try {
            t.pfd?.close()
        } catch (_: Exception) {
        }
        t.pfd = null
    }

    private fun rebuildDevices() {
        devicesList.removeAllViews()
        for ((id, name) in discovered) {
            val b = Button(this).apply {
                text = "📱  $name"
                isAllCaps = false
                setOnClickListener { connectTo(id, name) }
            }
            devicesList.addView(
                b,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )
        }
    }

    private fun refreshUi() {
        val idle = mode == Mode.IDLE
        btnSend.isEnabled = idle
        btnReceive.isEnabled = idle
        etName.isEnabled = idle
        btnPick.visibility = if (mode == Mode.CONNECTED) View.VISIBLE else View.GONE
        btnStop.visibility = if (idle) View.GONE else View.VISIBLE
        btnStop.text = if (mode == Mode.CONNECTED) "Disconnect" else "Stop"
        val showDevices = mode == Mode.DISCOVERING
        tvDevices.visibility = if (showDevices) View.VISIBLE else View.GONE
        devicesList.visibility = if (showDevices) View.VISIBLE else View.GONE
    }

    private fun setStatus(text: String) {
        tvStatus.text = text
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun fmt(bytes: Long): String {
        if (bytes < 1024) return "$bytes B"
        val units = arrayOf("KB", "MB", "GB", "TB")
        var v = bytes.toDouble()
        var i = -1
        do {
            v /= 1024
            i++
        } while (v >= 1024 && i < units.lastIndex)
        return String.format(Locale.US, "%.1f %s", v, units[i])
    }

    companion object {
        private const val SERVICE_ID = "com.fastshare.app.v1"

        /** One-to-one link: lets Nearby pick the highest-bandwidth medium (Wi-Fi Direct / hotspot). */
        private val STRATEGY = Strategy.P2P_POINT_TO_POINT
    }
}
