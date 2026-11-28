package com.fastshare.app

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.BandwidthInfo
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionOptions
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionType
import com.google.android.gms.nearby.connection.ConnectionsStatusCodes
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.Executors
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * FastShare: peer-to-peer file sharing using Google's Nearby Connections API.
 *
 * Devices find each other over Bluetooth/BLE, then Nearby automatically upgrades
 * the link to Wi-Fi Direct / hotspot, which is what makes transfers fast.
 *
 * Protocol (very small):
 *   BYTES  "META|<filePayloadId>|<sizeBytes>|<fileName>"   sent just before a file
 *   FILE   the file itself, streamed straight from the content URI
 *   BYTES  "TEXT|<message>"                                 a text / link message
 */
class MainActivity : AppCompatActivity() {

    private enum class Mode { IDLE, ADVERTISING, DISCOVERING, CONNECTED }

    private val client by lazy { Nearby.getConnectionsClient(this) }
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("fastshare", MODE_PRIVATE) }

    private lateinit var tvMyName: TextView
    private lateinit var tvStateTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvLink: TextView
    private lateinit var progressSearch: View
    private lateinit var roleRow: View
    private lateinit var btnSend: View
    private lateinit var btnReceive: View
    private lateinit var btnStop: View
    private lateinit var layoutConnected: View
    private lateinit var layoutDevices: View
    private lateinit var layoutTransfers: View
    private lateinit var tvDevicesEmpty: TextView
    private lateinit var devicesList: LinearLayout
    private lateinit var transfersList: LinearLayout

    private var mode = Mode.IDLE
    private var connectedId: String? = null
    private var connectedName: String = ""
    private var pendingAction: (() -> Unit)? = null

    private val discovered = LinkedHashMap<String, String>()
    private val transfers = HashMap<Long, Transfer>()
    private val knownMeta = HashMap<Long, Pair<String, Long>>()
    private val pendingUris = ArrayList<Uri>()

    /** Files wait here and are sent strictly one at a time (parallel sends slow each other down). */
    private val sendQueue = ArrayDeque<Uri>()
    private var activeSend: Transfer? = null

    /** Last link quality reported by Nearby (null until the first report). */
    private var linkQuality: Int? = null

    // ------------------------------------------------------------- preferences

    private var prefSpeed: Boolean
        get() = prefs.getBoolean("speed", true)
        set(v) {
            prefs.edit().putBoolean("speed", v).apply()
        }

    private val connectionType: Int
        get() = if (prefSpeed) ConnectionType.DISRUPTIVE else ConnectionType.BALANCED


    private var prefName: String
        get() = prefs.getString("name", null)?.takeIf { it.isNotBlank() } ?: Build.MODEL.take(30)
        set(v) {
            prefs.edit().putString("name", v).apply()
        }

    private var prefConfirm: Boolean
        get() = prefs.getBoolean("confirm", true)
        set(v) {
            prefs.edit().putBoolean("confirm", v).apply()
        }

    private var prefKeepOn: Boolean
        get() = prefs.getBoolean("keepOn", true)
        set(v) {
            prefs.edit().putBoolean("keepOn", v).apply()
        }

    /** 0 = follow system, 1 = light, 2 = dark */
    private var prefTheme: Int
        get() = prefs.getInt("theme", 0)
        set(v) {
            prefs.edit().putInt("theme", v).apply()
        }

    private fun nightModeFor(theme: Int): Int = when (theme) {
        1 -> AppCompatDelegate.MODE_NIGHT_NO
        2 -> AppCompatDelegate.MODE_NIGHT_YES
        else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
    }

    // --------------------------------------------------------------- lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        AppCompatDelegate.setDefaultNightMode(nightModeFor(prefTheme))
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)

        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        tvMyName = findViewById(R.id.tvMyName)
        tvStateTitle = findViewById(R.id.tvStateTitle)
        tvStatus = findViewById(R.id.tvStatus)
        tvLink = findViewById(R.id.tvLink)
        progressSearch = findViewById(R.id.progressSearch)
        roleRow = findViewById(R.id.roleRow)
        btnSend = findViewById(R.id.btnSend)
        btnReceive = findViewById(R.id.btnReceive)
        btnStop = findViewById(R.id.btnStop)
        layoutConnected = findViewById(R.id.layoutConnected)
        layoutDevices = findViewById(R.id.layoutDevices)
        layoutTransfers = findViewById(R.id.layoutTransfers)
        tvDevicesEmpty = findViewById(R.id.tvDevicesEmpty)
        devicesList = findViewById(R.id.devicesList)
        transfersList = findViewById(R.id.transfersList)

        btnReceive.setOnClickListener { ensurePermissions { ensureRadios { startReceiving() } } }
        btnSend.setOnClickListener { ensurePermissions { ensureRadios { startDiscovering() } } }
        btnStop.setOnClickListener { stopEverything() }
        findViewById<View>(R.id.btnDisconnect).setOnClickListener { stopEverything() }
        findViewById<View>(R.id.btnSettings).setOnClickListener { showSettings() }
        findViewById<View>(R.id.btnPhotos).setOnClickListener {
            pickFiles.launch(arrayOf("image/*", "video/*"))
        }
        findViewById<View>(R.id.btnFiles).setOnClickListener { pickFiles.launch(arrayOf("*/*")) }
        findViewById<View>(R.id.btnText).setOnClickListener { showSendText() }
        findViewById<View>(R.id.btnApps).setOnClickListener { AppPicker.show(this) { sendApps(it) } }
        findViewById<View>(R.id.btnWeb).setOnClickListener {
            startActivity(Intent(this, WebShareActivity::class.java))
        }

        // Remove leftovers from earlier app bundles that were prepared for sending.
        Thread { File(cacheDir, "apps").deleteRecursively() }.start()
        findViewById<View>(R.id.btnClear).setOnClickListener { clearFinished() }

        setStatus("On one phone tap Receive, on the other tap Send.")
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
        stopKeepAlive()
        transfers.values.forEach { closeQuietly(it) }
        ioExecutor.shutdown()
    }

    // -------------------------------------------------- keep-alive & radio checks

    private fun startKeepAlive() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, TransferService::class.java))
        } catch (_: Exception) {
            // Transfers still work while the app is open.
        }
    }

    private fun stopKeepAlive() {
        try {
            stopService(Intent(this, TransferService::class.java))
        } catch (_: Exception) {
        }
    }

    /**
     * Bluetooth finds the other phone, but the fast data link needs Wi-Fi switched on. Nearby is
     * also about to stop switching radios on by itself, so we check and ask the user.
     */
    private fun ensureRadios(action: () -> Unit) {
        val wifiOn = getSystemService(WifiManager::class.java)?.isWifiEnabled ?: true
        val btOn = getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled ?: true
        if (wifiOn && btOn) {
            action()
            return
        }
        val what = when {
            !wifiOn && !btOn -> "Wi-Fi and Bluetooth"
            !wifiOn -> "Wi-Fi"
            else -> "Bluetooth"
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Turn on $what")
            .setMessage(
                "Bluetooth finds the other phone and Wi-Fi carries the fast transfer. " +
                    "Turn both on, on both phones. You do not need to be connected to a Wi-Fi network. " +
                    "Without Wi-Fi, large files can be extremely slow."
            )
            .setPositiveButton("Open settings") { _, _ ->
                try {
                    startActivity(
                        Intent(if (!wifiOn) Settings.ACTION_WIFI_SETTINGS else Settings.ACTION_BLUETOOTH_SETTINGS)
                    )
                } catch (_: Exception) {
                }
            }
            .setNeutralButton("Continue anyway") { _, _ -> action() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun updateLink() {
        if (mode != Mode.CONNECTED) {
            tvLink.visibility = View.GONE
            return
        }
        tvLink.visibility = View.VISIBLE
        val q = linkQuality
        val base = when {
            q == null -> "Checking link speed…"
            q == BandwidthInfo.Quality.LOW ->
                "⚠ Slow link (Bluetooth). Make sure Wi-Fi is ON on both phones; it should speed up shortly."
            else -> "⚡ Fast link"
        }
        val waiting = sendQueue.size
        tvLink.text = if (waiting > 0) "$base • $waiting file(s) waiting" else base
    }

    // -------------------------------------------------------------- permissions

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            val action = pendingAction
            pendingAction = null
            // Only the permissions Nearby really needs must be granted (not notifications).
            if (requiredPermissions().all { isGranted(it) }) {
                action?.invoke()
            } else {
                showPermissionHelp()
            }
        }

    /**
     * Google's Nearby service insists on location permission on every Android version
     * (it reports 8034 MISSING_PERMISSION_ACCESS_COARSE_LOCATION without it), in addition to
     * the Bluetooth / Nearby-devices permissions of newer Android versions.
     */
    private fun requiredPermissions(): List<String> {
        val p = mutableListOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= 31) {
            p += Manifest.permission.BLUETOOTH_ADVERTISE
            p += Manifest.permission.BLUETOOTH_CONNECT
            p += Manifest.permission.BLUETOOTH_SCAN
        }
        if (Build.VERSION.SDK_INT >= 33) p += Manifest.permission.NEARBY_WIFI_DEVICES
        if (Build.VERSION.SDK_INT < 29) p += Manifest.permission.WRITE_EXTERNAL_STORAGE
        return p
    }

    private fun isGranted(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermissions(action: () -> Unit) {
        val missing = requiredPermissions().filter { !isGranted(it) }
        // Notifications are optional: they only show the "connected" notification.
        val askNotif = Build.VERSION.SDK_INT >= 33 && !isGranted(Manifest.permission.POST_NOTIFICATIONS)
        if (missing.isEmpty() && !askNotif) {
            action()
        } else {
            pendingAction = action
            val ask = if (askNotif) missing + Manifest.permission.POST_NOTIFICATIONS else missing
            permissionLauncher.launch(ask.toTypedArray())
        }
    }

    private fun showPermissionHelp() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Permissions needed")
            .setMessage(
                "FastShare needs Location and Nearby devices access to find phones around you. " +
                    "It never reads or stores your location.\n\n" +
                    "Open Settings → Permissions and allow them."
            )
            .setPositiveButton("Open settings") { _, _ ->
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                )
            }
            .setNegativeButton("Not now", null)
            .show()
    }

    private fun explain(e: Exception, what: String): String {
        val m = e.message ?: ""
        return when {
            m.contains("MISSING_PERMISSION") -> {
                showPermissionHelp()
                "A permission is missing. Allow Location and Nearby devices in Settings, then try again."
            }
            m.contains("8007") || m.contains("RADIO") ->
                "Turn on Bluetooth and Wi-Fi (and Location), then try again."
            else -> "$what: $m"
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
        setStatus("Visible as \"${prefName}\". On the other phone tap Send and choose this device.")
        refreshUi()
        val options = AdvertisingOptions.Builder()
            .setStrategy(STRATEGY)
            .setConnectionType(connectionType)
            .build()
        client.startAdvertising(prefName, SERVICE_ID, connectionCallback, options)
            .addOnFailureListener { e ->
                mode = Mode.IDLE
                refreshUi()
                setStatus(explain(e, "Could not start receiving"))
            }
    }

    private fun startDiscovering() {
        resetNearby()
        mode = Mode.DISCOVERING
        setStatus("Looking for phones that are on Receive…")
        refreshUi()
        val options = DiscoveryOptions.Builder().setStrategy(STRATEGY).build()
        client.startDiscovery(SERVICE_ID, discoveryCallback, options)
            .addOnFailureListener { e ->
                mode = Mode.IDLE
                refreshUi()
                setStatus(explain(e, "Could not start searching"))
            }
    }

    private fun connectTo(endpointId: String, name: String) {
        setStatus("Connecting to $name…")
        val options = ConnectionOptions.Builder().setConnectionType(connectionType).build()
        client.requestConnection(prefName, endpointId, connectionCallback, options)
            .addOnFailureListener { e -> setStatus(explain(e, "Could not connect to $name")) }
    }

    private fun stopEverything() {
        connectedId?.let { client.disconnectFromEndpoint(it) }
        onLinkDown("Stopped.", keepQueue = false)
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
            if (!prefConfirm) {
                connectedName = name
                client.acceptConnection(endpointId, payloadCallback)
                return
            }
            MaterialAlertDialogBuilder(this@MainActivity)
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
                    linkQuality = null
                    applyKeepScreenOn()
                    startKeepAlive()
                    discovered.clear()
                    rebuildDevices()
                    setStatus("Connected to $connectedName.")
                    refreshUi()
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

        override fun onBandwidthChanged(endpointId: String, bandwidthInfo: BandwidthInfo) {
            linkQuality = bandwidthInfo.quality
            updateLink()
        }

        override fun onDisconnected(endpointId: String) {
            onLinkDown("Disconnected.", keepQueue = true)
        }
    }

    private fun onLinkDown(message: String, keepQueue: Boolean) {
        try {
            client.stopAdvertising()
            client.stopDiscovery()
            client.stopAllEndpoints()
        } catch (_: Exception) {
        }
        connectedId = null
        mode = Mode.IDLE
        linkQuality = null
        discovered.clear()
        rebuildDevices()
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        stopKeepAlive()

        // Files that were mid-transfer or waiting are kept and re-sent automatically on reconnect.
        val unfinished = transfers.values.filter { !it.finished && !it.incoming }.mapNotNull { it.uri }
        if (keepQueue) {
            pendingUris.addAll(0, unfinished + sendQueue.toList())
            // They are re-sent automatically on reconnect, so no manual "Retry" (it would send twice).
            transfers.values.filter { !it.finished && !it.incoming }.forEach { it.uri = null }
        }
        sendQueue.clear()
        activeSend = null

        transfers.values.filter { !it.finished }.forEach { finish(it, "Interrupted", false) }
        val kept = if (keepQueue && pendingUris.isNotEmpty()) {
            "\n${pendingUris.size} file(s) will be sent when you reconnect."
        } else ""
        setStatus(message + kept)
        refreshUi()
    }

    private fun applyKeepScreenOn() {
        if (mode == Mode.CONNECTED && prefKeepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    // ----------------------------------------------------------------- sending

    private fun sendUris(uris: List<Uri>) {
        if (connectedId == null) {
            pendingUris.addAll(uris)
            setStatus("${pendingUris.size} file(s) ready. Tap Send to find the other phone (it must tap Receive).")
            return
        }
        sendQueue.addAll(uris)
        pumpQueue()
    }

    /** Starts the next queued file, but only when nothing else is being sent. */
    private fun pumpQueue() {
        val endpoint = connectedId
        if (endpoint != null && activeSend == null) {
            val next = sendQueue.removeFirstOrNull()
            if (next != null) sendOne(endpoint, next)
        }
        updateLink()
    }

    /**
     * Sends installed apps. An app with one APK is sent as it is; an app made of several split APKs
     * (most modern apps) is first zipped into a single ".apks" bundle so it installs as one unit.
     */
    private fun sendApps(apps: List<AppEntry>) {
        if (apps.isEmpty()) return
        toast("Preparing ${apps.size} app(s)…")
        Thread {
            val uris = ArrayList<Uri>()
            for (a in apps) {
                try {
                    val label = sanitizeName(a.label)
                    val uri = if (!a.isSplit) {
                        Uri.fromFile(a.files[0]).buildUpon()
                            .appendQueryParameter("fsname", "$label.apk").build()
                    } else {
                        Uri.fromFile(buildBundle(label, a.files)).buildUpon()
                            .appendQueryParameter("fsname", "$label.apks").build()
                    }
                    uris.add(uri)
                } catch (e: Exception) {
                    runOnUiThread { toast("Could not prepare ${a.label}: ${e.message}") }
                }
            }
            runOnUiThread { if (uris.isNotEmpty()) sendUris(uris) }
        }.start()
    }

    private fun buildBundle(label: String, files: List<File>): File {
        val dir = File(cacheDir, "apps").apply { mkdirs() }
        val out = File(dir, "$label.apks")
        ZipOutputStream(BufferedOutputStream(FileOutputStream(out), 1 shl 20)).use { zip ->
            zip.setLevel(0) // APKs are already compressed: store them, it is much faster
            for (f in files) {
                zip.putNextEntry(ZipEntry(f.name))
                f.inputStream().use { it.copyTo(zip, 1 shl 20) }
                zip.closeEntry()
            }
        }
        return out
    }

    private fun sendOne(endpoint: String, uri: Uri) {
        var name = uri.lastPathSegment ?: "file"
        var size = -1L
        try {
            if (uri.scheme == "file") {
                val f = File(uri.path ?: "")
                name = uri.getQueryParameter("fsname") ?: f.name
                size = f.length()
            } else {
                contentResolver.query(uri, null, null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (ni >= 0) c.getString(ni)?.let { name = it }
                        val si = c.getColumnIndex(OpenableColumns.SIZE)
                        if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                    }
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
            t.uri = uri
            transfers[t.id] = t
            activeSend = t
            addTransferView(t)
            updateTitle(t)
            t.info.text = "Waiting for the other phone…"

            client.sendPayload(endpoint, meta)
            client.sendPayload(endpoint, filePayload)
        } catch (e: Exception) {
            val t = Transfer(System.nanoTime(), incoming = false)
            t.name = name
            t.uri = uri
            addTransferView(t)
            updateTitle(t)
            finish(t, "Could not send: ${e.message}", false)
        }
    }

    private fun showSendText() {
        val endpoint = connectedId ?: return
        val input = EditText(this).apply {
            hint = "Type a message or paste a link"
            minLines = 3
            maxLines = 8
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Send text")
            .setView(input)
            .setPositiveButton("Send") { _, _ ->
                val text = input.text.toString().trim()
                if (text.isNotEmpty()) sendText(endpoint, text)
            }
            .setNeutralButton("Paste") { _, _ ->
                val cm = getSystemService(ClipboardManager::class.java)
                val pasted = cm?.primaryClip?.takeIf { it.itemCount > 0 }
                    ?.getItemAt(0)?.coerceToText(this)?.toString()?.trim().orEmpty()
                if (pasted.isNotEmpty()) sendText(endpoint, pasted) else toast("Clipboard is empty")
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun sendText(endpoint: String, text: String) {
        val bytes = "TEXT|$text".toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_TEXT_BYTES) {
            toast("Text is too long (max about 30 KB). Send it as a file instead.")
            return
        }
        client.sendPayload(endpoint, Payload.fromBytes(bytes))
        addTextCard("Text sent", text)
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
        when {
            text.startsWith("TEXT|") -> {
                addTextCard("Text from $connectedName", text.removePrefix("TEXT|"))
                toast("Message received")
            }
            text.startsWith("META|") -> {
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
                    t.savedUri = saved.second
                    finish(t, "Saved to Downloads/FastShare • ${fmt(t.total)} • avg ${fmt(avgSpeed(t, t.total))}/s", true)
                } else {
                    finish(t, "Received, but could not save the file", false)
                }
            }
        }
    }

    /** Returns the saved display name and (on Android 10+) its content Uri. */
    @Suppress("DEPRECATION")
    private fun copyToDownloads(t: Transfer): Pair<String, Uri?>? {
        val payload = t.payload ?: return null
        val received = payload.asFile() ?: return null
        val pfd = received.asParcelFileDescriptor()
        val name = sanitizeName(t.name)
        var savedUri: Uri? = null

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
                    out.use { copyWithProgress(input, it, t) }
                    val done = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                    contentResolver.update(uri, done, null, null)
                    savedUri = uri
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
                FileOutputStream(target).use { out -> copyWithProgress(input, out, t) }
            }
        }
        // Remove Nearby's temporary copy (returns null / fails harmlessly on newer Android).
        try {
            received.asJavaFile()?.delete()
        } catch (_: Throwable) {
        }
        return name to savedUri
    }

    /** Copies with a big buffer and shows "Saving… x%" so a large file never looks frozen. */
    private fun copyWithProgress(input: InputStream, out: OutputStream, t: Transfer) {
        val buf = ByteArray(2 shl 20)
        var done = 0L
        var lastUi = 0L
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            out.write(buf, 0, n)
            done += n
            val now = SystemClock.elapsedRealtime()
            if (now - lastUi > 300) {
                lastUi = now
                val d = done
                runOnUiThread {
                    if (t.total > 0) {
                        t.bar.progress = ((d * 1000) / t.total).toInt().coerceIn(0, 1000)
                        t.info.text = "Saving to Downloads… ${(d * 100 / t.total).coerceIn(0, 100)}%"
                    } else {
                        t.info.text = "Saving to Downloads… ${fmt(d)}"
                    }
                }
            }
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

    // ---------------------------------------------------------------- settings

    private fun showSettings() {
        val v = layoutInflater.inflate(R.layout.dialog_settings, null)
        val sName = v.findViewById<EditText>(R.id.sName)
        val swConfirm = v.findViewById<MaterialSwitch>(R.id.swConfirm)
        val swKeepOn = v.findViewById<MaterialSwitch>(R.id.swKeepOn)
        val swSpeed = v.findViewById<MaterialSwitch>(R.id.swSpeed)
        val cgTheme = v.findViewById<ChipGroup>(R.id.cgTheme)

        sName.setText(prefName)
        sName.isEnabled = mode == Mode.IDLE
        swConfirm.isChecked = prefConfirm
        swKeepOn.isChecked = prefKeepOn
        swSpeed.isChecked = prefSpeed
        swSpeed.isEnabled = mode == Mode.IDLE // applies the next time you connect
        cgTheme.check(
            when (prefTheme) {
                1 -> R.id.chipLight
                2 -> R.id.chipDark
                else -> R.id.chipSystem
            }
        )

        MaterialAlertDialogBuilder(this)
            .setTitle("Settings")
            .setView(v)
            .setPositiveButton("Save") { _, _ ->
                if (mode == Mode.IDLE) {
                    val n = sName.text.toString().trim()
                    if (n.isNotEmpty()) prefName = n
                }
                prefConfirm = swConfirm.isChecked
                prefKeepOn = swKeepOn.isChecked
                if (mode == Mode.IDLE) prefSpeed = swSpeed.isChecked
                applyKeepScreenOn()

                val newTheme = when (cgTheme.checkedChipId) {
                    R.id.chipLight -> 1
                    R.id.chipDark -> 2
                    else -> 0
                }
                if (newTheme != prefTheme) {
                    prefTheme = newTheme
                    if (mode == Mode.IDLE && transfers.isEmpty()) {
                        AppCompatDelegate.setDefaultNightMode(nightModeFor(newTheme))
                        recreate()
                    } else {
                        toast("Theme will change next time you open FastShare")
                    }
                }
                refreshUi()
            }
            .setNegativeButton("Cancel", null)
            .show()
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
        var savedUri: Uri? = null
        var uri: Uri? = null // source of an outgoing file, kept so it can be retried
        val startedAt = SystemClock.elapsedRealtime()
        var lastUiAt = 0L
        var sampleAt = 0L // for the live (recent) speed
        var sampleBytes = 0L
        var curSpeed = 0L

        val view: View = layoutInflater.inflate(R.layout.item_transfer, transfersList, false)
        val icon: ImageView = view.findViewById(R.id.ivDir)
        val title: TextView = view.findViewById(R.id.tvName)
        val info: TextView = view.findViewById(R.id.tvInfo)
        val bar: LinearProgressIndicator = view.findViewById(R.id.progress)
        val action: Button = view.findViewById(R.id.btnAction)

        init {
            icon.setImageResource(if (incoming) R.drawable.ic_receive else R.drawable.ic_send)
            bar.max = 1000
            action.setOnClickListener { onTransferAction(this) }
        }
    }

    private fun onTransferAction(t: Transfer) {
        val retry = t.uri
        when {
            !t.finished -> client.cancelPayload(t.id)
            t.savedUri != null && ApkInstaller.isApp(t.name) -> installApp(t)
            t.savedUri != null -> openFile(t.savedUri!!)
            !t.incoming && retry != null -> {
                t.action.visibility = View.GONE
                t.info.text = "Retrying…"
                sendUris(listOf(retry))
            }
        }
    }

    /** Installs a received .apk / .apks. Android still shows its own confirmation screen. */
    private fun installApp(t: Transfer) {
        val uri = t.savedUri ?: return
        if (Build.VERSION.SDK_INT >= 26 && !packageManager.canRequestPackageInstalls()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Allow installing apps")
                .setMessage(
                    "To install apps received through FastShare, allow FastShare under " +
                        "\"Install unknown apps\", then come back and tap Install again."
                )
                .setPositiveButton("Open settings") { _, _ ->
                    try {
                        startActivity(
                            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
                        )
                    } catch (_: Exception) {
                    }
                }
                .setNegativeButton("Cancel", null)
                .show()
            return
        }
        toast("Preparing install…")
        val bundle = ApkInstaller.isBundle(t.name)
        Thread {
            try {
                ApkInstaller.install(this, uri, bundle)
            } catch (e: Exception) {
                runOnUiThread { toast("Could not install: ${e.message}") }
            }
        }.start()
    }

    /** Deletes a temporary app bundle once it has been sent. */
    private fun cleanupTemp(uri: Uri?) {
        val u = uri ?: return
        if (u.scheme != "file") return
        val f = File(u.path ?: return)
        if (f.path.startsWith(File(cacheDir, "apps").path)) f.delete()
    }

    private fun openFile(uri: Uri) {
        try {
            val open = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, contentResolver.getType(uri) ?: "*/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(open)
        } catch (e: Exception) {
            toast("No app found to open this file. Find it in Downloads/FastShare.")
        }
    }

    private fun addTransferView(t: Transfer) {
        layoutTransfers.visibility = View.VISIBLE
        transfersList.addView(t.view, 0)
    }

    private fun addTextCard(label: String, text: String) {
        val v = layoutInflater.inflate(R.layout.item_text, transfersList, false)
        v.findViewById<TextView>(R.id.tvTextLabel).text = label
        v.findViewById<TextView>(R.id.tvTextBody).text = text
        v.findViewById<View>(R.id.btnCopy).setOnClickListener {
            val cm = getSystemService(ClipboardManager::class.java)
            cm?.setPrimaryClip(ClipData.newPlainText("FastShare", text))
            toast("Copied")
        }
        v.tag = "done"
        layoutTransfers.visibility = View.VISIBLE
        transfersList.addView(v, 0)
    }

    private fun clearFinished() {
        for (i in transfersList.childCount - 1 downTo 0) {
            if (transfersList.getChildAt(i).tag == "done") transfersList.removeViewAt(i)
        }
        transfers.entries.removeAll { it.value.finished }
        if (transfersList.childCount == 0) layoutTransfers.visibility = View.GONE
    }

    private fun updateTitle(t: Transfer) {
        t.title.text = t.name
    }

    private fun updateProgress(t: Transfer, transferred: Long, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - t.lastUiAt < 200) return
        t.lastUiAt = now
        if (t.total > 0) {
            t.bar.progress = ((transferred * 1000) / t.total).toInt().coerceIn(0, 1000)
        }
        // Show the speed of the last ~1.5 s, not the average since the start: the average is dragged
        // down by the slow Bluetooth phase before the link upgrades to Wi-Fi.
        if (t.sampleAt == 0L) {
            t.sampleAt = now
            t.sampleBytes = transferred
        } else if (now - t.sampleAt >= 1500) {
            t.curSpeed = ((transferred - t.sampleBytes) * 1000) / (now - t.sampleAt)
            t.sampleAt = now
            t.sampleBytes = transferred
        }
        val speed = if (t.curSpeed > 0) t.curSpeed else avgSpeed(t, transferred)
        val totalText = if (t.total > 0) " / ${fmt(t.total)}" else ""
        val eta = if (t.total > transferred && speed > 0) " • ${fmtTime((t.total - transferred) / speed)} left" else ""
        t.info.text = "${fmt(transferred)}$totalText • ${fmt(speed)}/s$eta"
    }

    private fun avgSpeed(t: Transfer, bytes: Long): Long {
        val secs = ((SystemClock.elapsedRealtime() - t.startedAt) / 1000.0).coerceAtLeast(0.001)
        return (bytes / secs).toLong()
    }

    private fun finish(t: Transfer, message: String, ok: Boolean) {
        t.finished = true
        if (ok) t.bar.progress = 1000
        t.info.text = (if (ok) "✓ " else "✗ ") + message
        when {
            ok && t.savedUri != null -> {
                t.action.text = if (ApkInstaller.isApp(t.name)) "Install" else "Open"
                t.action.visibility = View.VISIBLE
            }
            !ok && !t.incoming && t.uri != null -> {
                t.action.text = "Retry"
                t.action.visibility = View.VISIBLE
            }
            else -> t.action.visibility = View.GONE
        }
        t.view.tag = "done"
        closeQuietly(t)
        if (ok && !t.incoming) cleanupTemp(t.uri)
        // Sending is strictly one file at a time: start the next queued file now.
        if (activeSend === t) activeSend = null
        if (!t.incoming) pumpQueue()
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
            val v = layoutInflater.inflate(R.layout.item_device, devicesList, false)
            v.findViewById<TextView>(R.id.tvAvatar).text =
                name.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "?"
            v.findViewById<TextView>(R.id.tvDeviceName).text = name
            v.setOnClickListener { connectTo(id, name) }
            devicesList.addView(v)
        }
        tvDevicesEmpty.visibility = if (discovered.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun refreshUi() {
        tvMyName.text = "Visible as ${prefName}"
        roleRow.visibility = if (mode == Mode.IDLE) View.VISIBLE else View.GONE
        findViewById<View>(R.id.btnWeb).visibility = if (mode == Mode.IDLE) View.VISIBLE else View.GONE
        btnStop.visibility =
            if (mode == Mode.ADVERTISING || mode == Mode.DISCOVERING) View.VISIBLE else View.GONE
        layoutConnected.visibility = if (mode == Mode.CONNECTED) View.VISIBLE else View.GONE
        layoutDevices.visibility = if (mode == Mode.DISCOVERING) View.VISIBLE else View.GONE
        updateLink()
        progressSearch.visibility =
            if (mode == Mode.ADVERTISING || mode == Mode.DISCOVERING) View.VISIBLE else View.GONE
        tvStateTitle.text = when (mode) {
            Mode.IDLE -> "Ready"
            Mode.ADVERTISING -> "Waiting to receive"
            Mode.DISCOVERING -> "Searching nearby"
            Mode.CONNECTED -> "Connected"
        }
    }

    private fun setStatus(text: String) {
        tvStatus.text = text
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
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

    private fun fmtTime(secs: Long): String =
        if (secs < 60) "${secs}s" else String.format(Locale.US, "%d:%02d min", secs / 60, secs % 60)

    companion object {
        private const val SERVICE_ID = "com.fastshare.app.v1"
        private const val MAX_TEXT_BYTES = 30 * 1024

        /** One-to-one link: lets Nearby pick the highest-bandwidth medium (Wi-Fi Direct / hotspot). */
        private val STRATEGY = Strategy.P2P_POINT_TO_POINT
    }
}
