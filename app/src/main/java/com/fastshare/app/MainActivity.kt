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
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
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
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * FastShare: peer-to-peer file sharing using Google's Nearby Connections API.
 *
 * Devices find each other over Bluetooth/BLE, then Nearby upgrades the link to Wi-Fi Direct / hotspot.
 *
 * Protocol (all control messages are small BYTES payloads):
 *   v1 (small files, old peers)  META|<filePayloadId>|<size>|<name>, then one FILE payload
 *                                TEXT|<message>
 *   v2 (files >= 64 MB)          HELLO, OFFER / ACCEPT(offset) / CHUNK + FILE payload / ACK / DONE ...
 *                                see ResumeCore.kt; an interrupted big file continues where it stopped.
 */
class MainActivity : AppCompatActivity() {

    private enum class Mode { IDLE, ADVERTISING, DISCOVERING, CONNECTED }

    private val client by lazy { Nearby.getConnectionsClient(this) }
    private val ioExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val sendExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
    private val prefs by lazy { getSharedPreferences("fastshare", MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private val history by lazy { HistoryStore(File(filesDir, "history.tsv")) }
    private val partials by lazy { PartialStore(File(filesDir, "partial")) }

    // views
    private lateinit var pageShare: View
    private lateinit var pageActivity: View
    private lateinit var pageSettings: View
    private lateinit var nav: BottomNavigationView
    private lateinit var radar: RadarView
    private lateinit var graph: SpeedGraphView
    private lateinit var tvMyName: TextView
    private lateinit var tvStateTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvLink: TextView
    private lateinit var layoutLive: View
    private lateinit var tvLive: TextView
    private lateinit var progressLive: LinearProgressIndicator
    private lateinit var roleRow: View
    private lateinit var cardWeb: View
    private lateinit var cardTip: View
    private lateinit var btnStop: View
    private lateinit var layoutConnected: View
    private lateinit var layoutDevices: View
    private lateinit var tvDevicesEmpty: TextView
    private lateinit var devicesList: LinearLayout
    private lateinit var transfersList: LinearLayout
    private lateinit var tvLiveHeader: View
    private lateinit var cardPartials: View
    private lateinit var tvPartials: TextView
    private lateinit var tvSpeedNow: TextView
    private lateinit var tvSpeedSub: TextView
    private lateinit var historyList: LinearLayout
    private lateinit var tvHistoryEmpty: View
    private lateinit var cgHistory: ChipGroup
    private lateinit var tvStorage: TextView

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

    // protocol v2 state
    private var peerVersion = 0
    private val outV2 = HashMap<Long, OutV2>()
    private val inV2 = HashMap<Long, InV2>()
    private val chunkOwner = HashMap<Long, Long>() // outgoing chunk payload id -> transfer id
    private val rx = HashMap<Long, Rx>()            // incoming FILE payloads not yet classified / processed
    private val rng = SecureRandom()

    // statistics
    private var peakSpeed = 0L
    private var sentTotal = 0L
    private var recvTotal = 0L
    private var shownBadge = -1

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

    private var prefDynamic: Boolean
        get() = prefs.getBoolean("dynamic", true)
        set(v) {
            prefs.edit().putBoolean("dynamic", v).apply()
        }

    private var prefTipDone: Boolean
        get() = prefs.getBoolean("tipDone", false)
        set(v) {
            prefs.edit().putBoolean("tipDone", v).apply()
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

        pageShare = findViewById(R.id.pageShare)
        pageActivity = findViewById(R.id.pageActivity)
        pageSettings = findViewById(R.id.pageSettings)
        nav = findViewById(R.id.nav)
        radar = findViewById(R.id.radar)
        graph = findViewById(R.id.graph)
        tvMyName = findViewById(R.id.tvMyName)
        tvStateTitle = findViewById(R.id.tvStateTitle)
        tvStatus = findViewById(R.id.tvStatus)
        tvLink = findViewById(R.id.tvLink)
        layoutLive = findViewById(R.id.layoutLive)
        tvLive = findViewById(R.id.tvLive)
        progressLive = findViewById(R.id.progressLive)
        roleRow = findViewById(R.id.roleRow)
        cardWeb = findViewById(R.id.cardWeb)
        cardTip = findViewById(R.id.cardTip)
        btnStop = findViewById(R.id.btnStop)
        layoutConnected = findViewById(R.id.layoutConnected)
        layoutDevices = findViewById(R.id.layoutDevices)
        tvDevicesEmpty = findViewById(R.id.tvDevicesEmpty)
        devicesList = findViewById(R.id.devicesList)
        transfersList = findViewById(R.id.transfersList)
        tvLiveHeader = findViewById(R.id.tvLiveHeader)
        cardPartials = findViewById(R.id.cardPartials)
        tvPartials = findViewById(R.id.tvPartials)
        tvSpeedNow = findViewById(R.id.tvSpeedNow)
        tvSpeedSub = findViewById(R.id.tvSpeedSub)
        historyList = findViewById(R.id.historyList)
        tvHistoryEmpty = findViewById(R.id.tvHistoryEmpty)
        cgHistory = findViewById(R.id.cgHistory)
        tvStorage = findViewById(R.id.tvStorage)

        findViewById<View>(R.id.btnReceive).setOnClickListener { ensurePermissions { ensureRadios { startReceiving() } } }
        findViewById<View>(R.id.btnSend).setOnClickListener { ensurePermissions { ensureRadios { startDiscovering() } } }
        btnStop.setOnClickListener { stopEverything() }
        findViewById<View>(R.id.btnDisconnect).setOnClickListener { stopEverything() }
        findViewById<View>(R.id.btnPhotos).setOnClickListener { pickFiles.launch(arrayOf("image/*", "video/*")) }
        findViewById<View>(R.id.btnFiles).setOnClickListener { pickFiles.launch(arrayOf("*/*")) }
        findViewById<View>(R.id.btnText).setOnClickListener { showSendText() }
        findViewById<View>(R.id.btnApps).setOnClickListener { AppPicker.show(this) { sendApps(it) } }
        cardWeb.setOnClickListener { startActivity(Intent(this, WebShareActivity::class.java)) }
        findViewById<View>(R.id.btnTipDismiss).setOnClickListener {
            prefTipDone = true
            refreshUi()
        }

        // Remove leftovers from earlier app bundles / chunks that were prepared for sending.
        Thread {
            File(cacheDir, "apps").deleteRecursively()
            File(cacheDir, "chunks").deleteRecursively()
            partials.sweep(7L * 24 * 3600 * 1000) // paused downloads are kept for a week
        }.start()

        setupTabs(savedInstanceState?.getInt("tab") ?: R.id.nav_share)
        setupSettings()
        setupActivityTab()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (nav.selectedItemId != R.id.nav_share) {
                    nav.selectedItemId = R.id.nav_share
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        setStatus("On one phone tap Receive, on the other tap Send.")
        refreshUi()
        handleIncomingIntent(intent)
        handler.postDelayed(ticker, 1000)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt("tab", nav.selectedItemId)
    }

    override fun onResume() {
        super.onResume()
        refreshPartials()
        refreshStorage()
        renderHistory()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        try {
            client.stopAdvertising()
            client.stopDiscovery()
            client.stopAllEndpoints()
        } catch (_: Exception) {
        }
        stopKeepAlive()
        outV2.values.toList().forEach { endOut(it) }
        inV2.values.toList().forEach { endIn(it, deletePartial = false) }
        transfers.values.forEach { closeQuietly(it) }
        ioExecutor.shutdown()
        sendExecutor.shutdown()
    }

    // -------------------------------------------------------------------- tabs

    private fun setupTabs(initial: Int) {
        nav.setOnItemSelectedListener { item ->
            showTab(item.itemId)
            true
        }
        nav.selectedItemId = initial
        showTab(initial)
    }

    private fun showTab(id: Int) {
        pageShare.visibility = if (id == R.id.nav_share) View.VISIBLE else View.GONE
        pageActivity.visibility = if (id == R.id.nav_activity) View.VISIBLE else View.GONE
        pageSettings.visibility = if (id == R.id.nav_settings) View.VISIBLE else View.GONE
        if (id == R.id.nav_activity) {
            refreshPartials()
            renderHistory()
        }
        if (id == R.id.nav_settings) refreshStorage()
    }

    private fun setupSettings() {
        val sName = findViewById<EditText>(R.id.sName)
        val swConfirm = findViewById<MaterialSwitch>(R.id.swConfirm)
        val swKeepOn = findViewById<MaterialSwitch>(R.id.swKeepOn)
        val swSpeed = findViewById<MaterialSwitch>(R.id.swSpeed)
        val swDynamic = findViewById<MaterialSwitch>(R.id.swDynamic)
        val cgTheme = findViewById<ChipGroup>(R.id.cgTheme)

        sName.setText(prefName)
        swConfirm.isChecked = prefConfirm
        swKeepOn.isChecked = prefKeepOn
        swSpeed.isChecked = prefSpeed
        cgTheme.check(
            when (prefTheme) {
                1 -> R.id.chipLight
                2 -> R.id.chipDark
                else -> R.id.chipSystem
            }
        )
        val canDynamic = Build.VERSION.SDK_INT >= 31
        swDynamic.isChecked = prefDynamic && canDynamic
        swDynamic.isEnabled = canDynamic
        findViewById<View>(R.id.tvDynamicHint).visibility = View.VISIBLE
        try {
            val v = packageManager.getPackageInfo(packageName, 0).versionName
            findViewById<TextView>(R.id.tvAbout).text = "FastShare $v • no accounts, no internet, no ads"
        } catch (_: Exception) {
        }

        fun saveName() {
            val n = sName.text.toString().trim()
            if (n.isNotEmpty() && n != prefName) {
                prefName = n
                refreshUi()
                toast("Name saved")
            }
        }
        sName.setOnFocusChangeListener { _, focus -> if (!focus) saveName() }
        sName.setOnEditorActionListener { v, action, _ ->
            if (action == EditorInfo.IME_ACTION_DONE) {
                saveName()
                v.clearFocus()
            }
            false
        }
        swConfirm.setOnCheckedChangeListener { _, c -> prefConfirm = c }
        swKeepOn.setOnCheckedChangeListener { _, c ->
            prefKeepOn = c
            applyKeepScreenOn()
        }
        swSpeed.setOnCheckedChangeListener { _, c -> prefSpeed = c }
        swDynamic.setOnCheckedChangeListener { _, c ->
            prefDynamic = c
            toast("Restart FastShare to apply")
        }
        cgTheme.setOnCheckedStateChangeListener { _, ids ->
            val newTheme = when (ids.firstOrNull()) {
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
                    toast("Theme changes next time you open FastShare")
                }
            }
        }
        findViewById<View>(R.id.btnFreeSpace).setOnClickListener { discardPartials() }
    }

    private fun setupActivityTab() {
        findViewById<View>(R.id.btnClearHistory).setOnClickListener {
            MaterialAlertDialogBuilder(this)
                .setTitle("Clear history?")
                .setMessage("This only clears the list. Your files stay in Downloads/FastShare.")
                .setPositiveButton("Clear") { _, _ ->
                    history.clear()
                    renderHistory()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
        cgHistory.setOnCheckedStateChangeListener { _, _ -> renderHistory() }
        findViewById<View>(R.id.btnDiscardPartials).setOnClickListener { discardPartials() }
    }

    private fun discardPartials() {
        if (inV2.isNotEmpty()) {
            toast("Wait until the current transfer ends")
            return
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete paused downloads?")
            .setMessage("They can no longer continue; the sender would have to start those files again.")
            .setPositiveButton("Delete") { _, _ ->
                ioExecutor.execute {
                    partials.clear()
                    runOnUiThread {
                        refreshPartials()
                        refreshStorage()
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshPartials() {
        ioExecutor.execute {
            val list = partials.list()
            val bytes = list.sumOf { it.bytes }
            runOnUiThread {
                if (list.isEmpty() || inV2.isNotEmpty()) {
                    cardPartials.visibility = View.GONE
                } else {
                    cardPartials.visibility = View.VISIBLE
                    tvPartials.text = "${list.size} unfinished file(s), ${Fmt.bytes(bytes)} already saved:\n" +
                        list.take(3).joinToString("\n") { "• ${it.name}" } +
                        (if (list.size > 3) "\n• …" else "") +
                        "\n\nThey continue automatically when the other phone sends the same file again."
                }
            }
        }
    }

    private fun refreshStorage() {
        ioExecutor.execute {
            val used = partials.totalBytes()
            runOnUiThread {
                tvStorage.text = if (used > 0) "Paused downloads use ${Fmt.bytes(used)}." else "No paused downloads."
            }
        }
    }

    // -------------------------------------------------- keep-alive & radio checks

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
                "⚠ Slow link (Bluetooth). Turn Wi-Fi ON on both phones; it should speed up shortly."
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
                    peerVersion = 0
                    applyKeepScreenOn()
                    startKeepAlive()
                    discovered.clear()
                    rebuildDevices()
                    setStatus("Connected to $connectedName.")
                    refreshUi()
                    sendControl(Wire.hello())
                    // An older FastShare never answers HELLO: after a moment fall back to the v1 protocol.
                    handler.postDelayed({
                        if (connectedId == endpointId && peerVersion == 0) {
                            peerVersion = 1
                            pumpQueue()
                        }
                    }, 3000)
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
        peerVersion = 0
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

        // Protocol v2: drop the in-flight chunks. Received data stays in the partial file for resuming.
        val resumable = HashMap<Long, String>()
        for (i in inV2.values.toList()) {
            resumable[i.t.id] = "Interrupted at ${Fmt.bytes(i.partial.length)} • continues when it is sent again"
            endIn(i, deletePartial = false)
        }
        outV2.values.toList().forEach { endOut(it) }
        chunkOwner.clear()
        rx.clear()
        knownMeta.clear()

        transfers.values.filter { !it.finished }.forEach { finish(it, resumable[it.id] ?: "Interrupted", false) }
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

    private fun sendControl(text: String) {
        val ep = connectedId ?: return
        try {
            client.sendPayload(ep, Payload.fromBytes(text.toByteArray(Charsets.UTF_8)))
        } catch (_: Exception) {
        }
    }

    // ----------------------------------------------------------------- sending

    private fun sendUris(uris: List<Uri>) {
        if (connectedId == null) {
            pendingUris.addAll(uris)
            setStatus("${pendingUris.size} file(s) ready. Tap Send to find the other phone (it must tap Receive).")
            nav.selectedItemId = R.id.nav_share
            return
        }
        sendQueue.addAll(uris)
        pumpQueue()
    }

    /** Starts the next queued file, but only when nothing else is being sent. */
    private fun pumpQueue() {
        val endpoint = connectedId
        if (endpoint != null && activeSend == null && peerVersion != 0) {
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

    private class Meta(val name: String, val size: Long, val modified: Long)

    private fun queryMeta(uri: Uri): Meta {
        var name = uri.lastPathSegment ?: "file"
        var size = -1L
        var modified = 0L
        if (uri.scheme == "file") {
            val f = File(uri.path ?: "")
            name = uri.getQueryParameter("fsname") ?: f.name
            size = f.length()
            modified = f.lastModified()
        } else {
            contentResolver.query(uri, null, null, null, null)?.use { c ->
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
        return Meta(name, size, modified)
    }

    private fun openSource(uri: Uri): InputStream =
        if (uri.scheme == "file") FileInputStream(File(uri.path ?: "")) else
            contentResolver.openInputStream(uri) ?: throw IOException("Cannot open the file")

    private fun sendOne(endpoint: String, uri: Uri) {
        val meta = try {
            queryMeta(uri)
        } catch (e: Exception) {
            null
        }
        if (meta == null) {
            failedStart(uri, uri.lastPathSegment ?: "file", "Could not read the file")
            return
        }
        if (Wire.useChunks(meta.size, peerVersion)) sendChunked(uri, meta) else sendLegacy(endpoint, uri, meta)
    }

    private fun failedStart(uri: Uri, name: String, why: String) {
        val t = Transfer(System.nanoTime(), incoming = false)
        t.name = name
        t.uri = uri
        addTransferView(t)
        updateTitle(t)
        finish(t, why, false)
    }

    /** v1: one FILE payload for the whole file (small files, or an older peer). */
    private fun sendLegacy(endpoint: String, uri: Uri, meta: Meta) {
        try {
            val pfd = contentResolver.openFileDescriptor(uri, "r")
                ?: throw IOException("Cannot open ${meta.name}")
            val filePayload = Payload.fromFile(pfd)
            val t = Transfer(filePayload.id, incoming = false)
            t.name = meta.name
            t.nameKnown = true
            t.total = meta.size
            t.pfd = pfd
            t.uri = uri
            transfers[t.id] = t
            activeSend = t
            addTransferView(t)
            updateTitle(t)
            t.info.text = "Waiting for the other phone…"
            client.sendPayload(
                endpoint,
                Payload.fromBytes("META|${filePayload.id}|${meta.size}|${meta.name}".toByteArray(Charsets.UTF_8))
            )
            client.sendPayload(endpoint, filePayload)
        } catch (e: Exception) {
            failedStart(uri, meta.name, "Could not send: ${e.message}")
        }
    }

    // ---- v2 sender

    private class OutChunk(val offset: Long, val len: Long, val file: File) {
        var sent = 0L
    }

    private inner class OutV2(val t: Transfer, val uri: Uri, val size: Long) {
        var window: SendWindow? = null
        val chunks = HashMap<Long, OutChunk>() // payload id -> chunk
        var nacks = 0
        var epoch = 0
        var dead = false
    }

    private fun sendChunked(uri: Uri, meta: Meta) {
        try {
            openSource(uri).close() // fail early if the file cannot be read
        } catch (e: Exception) {
            failedStart(uri, meta.name, "Could not read the file: ${e.message}")
            return
        }
        val tid = rng.nextLong() and Long.MAX_VALUE
        val t = Transfer(tid, incoming = false)
        t.name = meta.name
        t.nameKnown = true
        t.total = meta.size
        t.uri = uri
        transfers[tid] = t
        activeSend = t
        addTransferView(t)
        updateTitle(t)
        t.info.text = "Asking the other phone…"
        outV2[tid] = OutV2(t, uri, meta.size)
        sendControl(Wire.offer(tid, meta.size, Wire.CHUNK_SIZE, Wire.fingerprint(meta.name, meta.size, meta.modified), meta.name))
    }

    private fun onAccept(m: Msg.Accept) {
        val o = outV2[m.tid] ?: return
        if (o.window != null) return
        var start = m.offset.coerceIn(0, o.size)
        if (start != o.size) start -= start % Wire.CHUNK_SIZE
        o.window = SendWindow(o.size, Wire.CHUNK_SIZE, start)
        o.t.base = o.window!!.acked
        o.t.done = o.t.base
        o.t.info.text = if (o.t.base > 0) "Resuming from ${Fmt.bytes(o.t.base)}…" else "Starting…"
        if (o.window!!.done) {
            o.t.info.text = "Already there, finishing on the other phone…"
        } else {
            pumpChunks(o)
        }
    }

    private fun onReject(m: Msg.Reject) {
        val o = outV2[m.tid] ?: return
        endOut(o)
        finish(o.t, "The other phone declined: ${m.reason}", false)
    }

    private fun pumpChunks(o: OutV2) {
        val w = o.window ?: return
        while (!o.dead) {
            val next = w.nextChunk() ?: break
            val off = next.first
            val len = next.second
            val epoch = o.epoch
            sendExecutor.execute {
                val dir = File(cacheDir, "chunks").apply { mkdirs() }
                val f = File(dir, "${o.t.id}-$off.bin")
                try {
                    val crc = RangeCopy.copy({ openSource(o.uri) }, off, len, f)
                    runOnUiThread { launchChunk(o, epoch, off, len, crc, f) }
                } catch (e: Exception) {
                    f.delete()
                    runOnUiThread { if (!o.dead) failOut(o, "Could not read the file: ${e.message}") }
                }
            }
        }
    }

    private fun launchChunk(o: OutV2, epoch: Int, off: Long, len: Long, crc: Long, f: File) {
        val ep = connectedId
        if (o.dead || epoch != o.epoch || ep == null) {
            f.delete()
            return
        }
        try {
            val payload = Payload.fromFile(f)
            o.chunks[payload.id] = OutChunk(off, len, f)
            chunkOwner[payload.id] = o.t.id
            client.sendPayload(
                ep,
                Payload.fromBytes(Wire.chunk(o.t.id, off, len, crc, payload.id).toByteArray(Charsets.UTF_8))
            )
            client.sendPayload(ep, payload)
        } catch (e: Exception) {
            f.delete()
            failOut(o, "Could not send: ${e.message}")
        }
    }

    private fun outProgress(o: OutV2) {
        val w = o.window ?: return
        val done = w.acked + o.chunks.values.sumOf { it.sent }
        o.t.done = done
        updateProgress(o.t, done, false)
    }

    private fun onAck(m: Msg.Ack) {
        val o = outV2[m.tid] ?: return
        val w = o.window ?: return
        if (!w.onAck(m.offset)) return
        val it = o.chunks.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value.offset + e.value.len <= m.offset) {
                e.value.file.delete()
                chunkOwner.remove(e.key)
                it.remove()
            }
        }
        o.t.done = w.acked
        updateProgress(o.t, w.acked, true)
        if (w.done) o.t.info.text = "Finishing on the other phone…" else pumpChunks(o)
    }

    private fun onNack(m: Msg.Nack) {
        val o = outV2[m.tid] ?: return
        val w = o.window ?: return
        o.nacks++
        if (o.nacks > 3) {
            failOut(o, "Data kept arriving damaged")
            return
        }
        cancelOutChunks(o)
        o.epoch++
        w.rewind(m.offset)
        pumpChunks(o)
    }

    private fun onDone(m: Msg.Done) {
        val o = outV2[m.tid] ?: return
        endOut(o)
        if (m.ok) {
            sentTotal += o.size
            finish(o.t, "Sent • ${Fmt.bytes(o.size)} • avg ${Fmt.speed(avgSpeed(o.t, o.size))}", true)
        } else {
            finish(o.t, "The other phone could not save the file", false)
        }
    }

    private fun onCancel(m: Msg.Cancel) {
        outV2[m.tid]?.let {
            endOut(it)
            finish(it.t, "Canceled on the other phone", false)
        }
        inV2[m.tid]?.let {
            endIn(it, deletePartial = !m.keep)
            finish(
                it.t,
                if (m.keep) "Stopped at ${Fmt.bytes(it.partial.length)} • continues when it is sent again"
                else "Canceled by the sender",
                false
            )
        }
    }

    private fun cancelOutChunks(o: OutV2) {
        for ((pid, c) in o.chunks) {
            try {
                client.cancelPayload(pid)
            } catch (_: Exception) {
            }
            c.file.delete()
            chunkOwner.remove(pid)
        }
        o.chunks.clear()
    }

    private fun endOut(o: OutV2) {
        o.dead = true
        outV2.remove(o.t.id)
        cancelOutChunks(o)
    }

    private fun failOut(o: OutV2, why: String) {
        endOut(o)
        sendControl(Wire.cancel(o.t.id, keep = true))
        finish(o.t, "$why • tap Retry to continue where it stopped", false)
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
        history.add(HistoryItem(System.currentTimeMillis(), firstLine(text), 0, false, "", text))
        renderHistory()
        toast("Text sent")
    }

    private fun firstLine(s: String) = s.trim().lineSequence().firstOrNull().orEmpty().take(60).ifEmpty { "Text" }

    // --------------------------------------------------------------- receiving

    private class Rx {
        var payload: Payload? = null
        var hdr: Msg.Chunk? = null
        var success = false
        var bytes = 0L
        var submitted = false
    }

    private inner class InV2(val t: Transfer, val partial: Partial, val rcv: ChunkReceiver, val size: Long) {
        var bad = 0
        var dead = false
        var finalizing = false
    }

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            when (payload.type) {
                Payload.Type.BYTES -> handleBytes(payload.asBytes())
                Payload.Type.FILE -> {
                    rx.getOrPut(payload.id) { Rx() }.payload = payload
                    classify(payload.id)
                }
                else -> Unit
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            val pid = update.payloadId
            val owner = chunkOwner[pid]
            if (owner != null) {
                outV2[owner]?.let { onOutChunkUpdate(it, pid, update) }
                return
            }
            val r = rx[pid]
            if (r != null) {
                onRxUpdate(pid, r, update)
                return
            }
            // Legacy (v1) outgoing file
            val t = transfers[pid] ?: return
            if (t.incoming) return
            if (update.totalBytes > 0) t.total = update.totalBytes
            when (update.status) {
                PayloadTransferUpdate.Status.IN_PROGRESS -> updateProgress(t, update.bytesTransferred, false)
                PayloadTransferUpdate.Status.SUCCESS -> {
                    updateProgress(t, if (t.total > 0) t.total else update.bytesTransferred, true)
                    sentTotal += maxOf(t.total, 0)
                    finish(t, "Sent • ${Fmt.bytes(t.total)} • avg ${Fmt.speed(avgSpeed(t, t.total))}", true)
                }
                PayloadTransferUpdate.Status.FAILURE -> finish(t, "Failed", false)
                PayloadTransferUpdate.Status.CANCELED -> finish(t, "Canceled", false)
            }
        }
    }

    private fun onOutChunkUpdate(o: OutV2, pid: Long, u: PayloadTransferUpdate) {
        val c = o.chunks[pid] ?: return
        when (u.status) {
            PayloadTransferUpdate.Status.IN_PROGRESS -> {
                c.sent = u.bytesTransferred
                outProgress(o)
            }
            PayloadTransferUpdate.Status.SUCCESS -> {
                c.sent = c.len
                c.file.delete() // the receiver has it; only an ACK/NACK decides what happens next
                outProgress(o)
            }
            PayloadTransferUpdate.Status.FAILURE, PayloadTransferUpdate.Status.CANCELED ->
                if (!o.dead) failOut(o, "Connection problem")
        }
    }

    private fun onRxUpdate(pid: Long, r: Rx, u: PayloadTransferUpdate) {
        r.bytes = u.bytesTransferred
        val hdr = r.hdr
        when (u.status) {
            PayloadTransferUpdate.Status.IN_PROGRESS -> {
                if (hdr != null) {
                    inV2[hdr.tid]?.let { inProgress(it) }
                } else {
                    transfers[pid]?.let {
                        if (u.totalBytes > 0) it.total = u.totalBytes
                        updateProgress(it, u.bytesTransferred, false)
                    }
                }
            }
            PayloadTransferUpdate.Status.SUCCESS -> {
                r.success = true
                classify(pid)
            }
            PayloadTransferUpdate.Status.FAILURE, PayloadTransferUpdate.Status.CANCELED -> {
                rx.remove(pid)
                if (hdr == null) {
                    transfers[pid]?.let {
                        finish(it, if (u.status == PayloadTransferUpdate.Status.CANCELED) "Canceled" else "Failed", false)
                    }
                }
            }
        }
    }

    private fun inProgress(inv: InV2) {
        val tid = inv.t.id
        var done = inv.partial.length
        for (r in rx.values) if (r.hdr?.tid == tid && !r.submitted) done += r.bytes
        inv.t.done = done
        updateProgress(inv.t, done, false)
    }

    private fun handleBytes(bytes: ByteArray?) {
        val text = bytes?.toString(Charsets.UTF_8) ?: return
        when {
            text.startsWith("TEXT|") -> {
                val body = text.removePrefix("TEXT|")
                history.add(HistoryItem(System.currentTimeMillis(), firstLine(body), 0, true, "", body))
                renderHistory()
                showTextDialog(body)
            }
            text.startsWith("META|") -> {
                val parts = text.split("|", limit = 4)
                if (parts.size < 4) return
                val id = parts[1].toLongOrNull() ?: return
                knownMeta[id] = parts[3] to (parts[2].toLongOrNull() ?: -1L)
                classify(id)
            }
            else -> Wire.parse(text)?.let { onMsg(it) }
        }
    }

    private fun showTextDialog(body: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle("Message from $connectedName")
            .setMessage(body)
            .setPositiveButton("Copy") { _, _ ->
                getSystemService(ClipboardManager::class.java)
                    ?.setPrimaryClip(ClipData.newPlainText("FastShare", body))
                toast("Copied")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun onMsg(m: Msg) {
        when (m) {
            is Msg.Hello -> {
                peerVersion = m.version.coerceIn(1, Wire.VERSION)
                pumpQueue()
            }
            is Msg.Offer -> onOffer(m)
            is Msg.Accept -> onAccept(m)
            is Msg.Reject -> onReject(m)
            is Msg.Chunk -> {
                rx.getOrPut(m.payloadId) { Rx() }.hdr = m
                classify(m.payloadId)
            }
            is Msg.Ack -> onAck(m)
            is Msg.Nack -> onNack(m)
            is Msg.Done -> onDone(m)
            is Msg.Cancel -> onCancel(m)
        }
    }

    /** Decides what an incoming FILE payload is, as soon as both the payload and its description are here. */
    private fun classify(pid: Long) {
        val r = rx[pid] ?: return
        val hdr = r.hdr
        if (hdr != null) {
            val inv = inV2[hdr.tid]
            val p = r.payload
            if (inv == null) { // transfer unknown or already over: throw the data away
                p?.asFile()?.let { deleteReceived(it) }
                if (p != null || r.success) rx.remove(pid)
                return
            }
            if (r.success && p != null && !r.submitted) {
                r.submitted = true
                submitChunk(inv, pid, hdr, p)
            }
            return
        }
        val p = r.payload ?: return
        val meta = knownMeta[pid] ?: return
        val t = transfers.getOrPut(pid) {
            val nt = Transfer(pid, incoming = true)
            nt.name = meta.first
            nt.nameKnown = true
            if (meta.second > 0) nt.total = meta.second
            addTransferView(nt)
            updateTitle(nt)
            nt
        }
        t.payload = p
        if (r.success && !t.received) {
            rx.remove(pid)
            t.received = true
            tryFinalize(t)
        }
    }

    private fun submitChunk(inv: InV2, pid: Long, hdr: Msg.Chunk, payload: Payload) {
        val file = payload.asFile()
        if (file == null) {
            rx.remove(pid)
            return
        }
        val ready = ChunkReceiver.Ready(hdr.offset, hdr.len, hdr.crc, { openReceived(file) }, { deleteReceived(file) })
        ioExecutor.execute {
            if (inv.dead) {
                ready.dispose()
                runOnUiThread { rx.remove(pid) }
                return@execute
            }
            val outs = inv.rcv.offer(ready)
            runOnUiThread {
                rx.remove(pid)
                for (o in outs) {
                    when (o) {
                        is ChunkReceiver.Outcome.Stored -> onStored(inv, o.newLength)
                        is ChunkReceiver.Outcome.Bad -> onBad(inv, o.resumeFrom)
                    }
                }
            }
        }
    }

    private fun onStored(inv: InV2, length: Long) {
        if (inv.dead) return
        inv.bad = 0
        sendControl(Wire.ack(inv.t.id, length))
        inv.t.done = length
        updateProgress(inv.t, length, true)
        if (inv.partial.complete) finalizeV2(inv)
    }

    private fun onBad(inv: InV2, from: Long) {
        if (inv.dead) return
        inv.bad++
        if (inv.bad >= 3) {
            sendControl(Wire.done(inv.t.id, false))
            endIn(inv, deletePartial = false)
            finish(inv.t, "Could not store the data. Is the storage full?", false)
        } else {
            sendControl(Wire.nack(inv.t.id, from))
        }
    }

    private fun onOffer(m: Msg.Offer) {
        val name = sanitizeName(m.name)
        if (m.size <= 0 || m.chunk < (1L shl 20) || m.chunk > (256L shl 20)) {
            sendControl(Wire.reject(m.tid, "Invalid offer"))
            return
        }
        val partial = try {
            partials.open(m.fp, name, m.size, m.chunk)
        } catch (e: Exception) {
            sendControl(Wire.reject(m.tid, "Cannot store the file"))
            return
        }
        // Chunks are collected privately first and then copied to Downloads, so both copies exist briefly.
        val need = (m.size - partial.length) + m.size + (50L shl 20)
        if (filesDir.usableSpace < need) {
            sendControl(Wire.reject(m.tid, "Not enough free space (needs ${Fmt.bytes(need)})"))
            toast("Not enough free space for $name")
            return
        }
        val t = Transfer(m.tid, incoming = true)
        t.name = name
        t.nameKnown = true
        t.total = m.size
        t.base = partial.length
        t.done = partial.length
        transfers[m.tid] = t
        addTransferView(t)
        updateTitle(t)
        t.info.text = if (partial.length > 0) "Resuming from ${Fmt.bytes(partial.length)}…" else "Starting…"
        if (partial.length > 0) {
            t.bar.progress = ((partial.length * 1000) / m.size).toInt().coerceIn(0, 1000)
        }
        val inv = InV2(t, partial, ChunkReceiver(partial), m.size)
        inV2[m.tid] = inv
        sendControl(Wire.accept(m.tid, partial.length))
        if (partial.complete) finalizeV2(inv)
    }

    private fun finalizeV2(inv: InV2) {
        if (inv.finalizing) return
        inv.finalizing = true
        val t = inv.t
        t.saving = true
        t.info.text = "Saving…"
        ioExecutor.execute {
            val saved = try {
                inv.partial.input().use { saveToDownloads(t.name, it, t) }
            } catch (e: Exception) {
                null
            }
            if (saved != null) inv.partial.delete()
            runOnUiThread {
                inv.dead = true
                inV2.remove(t.id)
                sendControl(Wire.done(t.id, saved != null))
                if (saved != null) {
                    t.savedUri = saved.second
                    recvTotal += inv.size
                    finish(t, "Saved to Downloads/FastShare • ${Fmt.bytes(inv.size)} • avg ${Fmt.speed(avgSpeed(t, inv.size))}", true)
                } else {
                    finish(t, "Received, but could not save the file", false)
                }
            }
        }
    }

    private fun endIn(inv: InV2, deletePartial: Boolean) {
        inv.dead = true
        inV2.remove(inv.t.id)
        val it = rx.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.value.hdr?.tid == inv.t.id) {
                e.value.payload?.asFile()?.let { f -> deleteReceived(f) }
                it.remove()
            }
        }
        ioExecutor.execute {
            inv.rcv.dropAll()
            if (deletePartial) inv.partial.delete()
        }
    }

    // ---- legacy (v1) receive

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
                    recvTotal += maxOf(t.total, 0)
                    finish(t, "Saved to Downloads/FastShare • ${Fmt.bytes(t.total)} • avg ${Fmt.speed(avgSpeed(t, t.total))}", true)
                } else {
                    finish(t, "Received, but could not save the file", false)
                }
            }
        }
    }

    private fun copyToDownloads(t: Transfer): Pair<String, Uri?>? {
        val file = t.payload?.asFile() ?: return null
        try {
            return openReceived(file).use { saveToDownloads(t.name, it, t) }
        } finally {
            deleteReceived(file) // Nearby leaves its temporary copy in Downloads: remove it
        }
    }

    /** Opens the file Nearby received (a content Uri on Android 10+, a path before). */
    private fun openReceived(f: Payload.File): InputStream {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                f.asUri()?.let { u -> contentResolver.openInputStream(u)?.let { return it } }
            } catch (_: Exception) {
            }
        }
        return ParcelFileDescriptor.AutoCloseInputStream(f.asParcelFileDescriptor())
    }

    @Suppress("DEPRECATION")
    private fun deleteReceived(f: Payload.File) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                f.asUri()?.let { contentResolver.delete(it, null, null) }
            } else {
                f.asJavaFile()?.delete()
            }
        } catch (_: Throwable) {
        }
    }

    /** Writes [input] to Downloads/FastShare. Returns the saved display name and (Android 10+) its Uri. */
    @Suppress("DEPRECATION")
    private fun saveToDownloads(rawName: String, input: InputStream, t: Transfer): Pair<String, Uri?>? {
        val name = sanitizeName(rawName)
        var savedUri: Uri? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/FastShare")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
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
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "FastShare")
            if (!dir.exists() && !dir.mkdirs()) throw IOException("Cannot create $dir")
            val target = uniqueFile(dir, name)
            FileOutputStream(target).use { out -> copyWithProgress(input, out, t) }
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
                        t.info.text = "Saving to Downloads… ${Fmt.bytes(d)}"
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


    // ---------------------------------------------------------- transfer cards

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
        var done = 0L        // bytes done so far (including a resumed part)
        var base = 0L        // bytes that were already there when this attempt started
        val startedAt = SystemClock.elapsedRealtime()
        var lastUiAt = 0L
        var lastProgressAt = 0L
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
            icon.setImageResource(R.drawable.ic_file)
            bar.max = 1000
            action.setOnClickListener { onTransferAction(this) }
        }
    }

    private fun iconFor(name: String): Int = when (Fmt.kind(name)) {
        Fmt.Kind.IMAGE -> R.drawable.ic_image
        Fmt.Kind.VIDEO -> R.drawable.ic_video
        Fmt.Kind.AUDIO -> R.drawable.ic_audio
        Fmt.Kind.APP -> R.drawable.ic_apps
        Fmt.Kind.ARCHIVE -> R.drawable.ic_archive
        else -> R.drawable.ic_file
    }

    private fun onTransferAction(t: Transfer) {
        val retry = t.uri
        val saved = t.savedUri
        when {
            !t.finished -> cancelTransfer(t)
            saved != null && ApkInstaller.isApp(t.name) -> installApp(saved, t.name)
            saved != null -> openFile(saved)
            !t.incoming && retry != null -> {
                removeTransfer(t)
                sendUris(listOf(retry))
            }
            else -> removeTransfer(t)
        }
    }

    private fun cancelTransfer(t: Transfer) {
        val o = outV2[t.id]
        val i = inV2[t.id]
        when {
            o != null -> {
                sendControl(Wire.cancel(t.id))
                endOut(o)
                finish(t, "Canceled", false)
            }
            i != null -> {
                sendControl(Wire.cancel(t.id))
                endIn(i, deletePartial = true)
                finish(t, "Canceled", false)
            }
            else -> client.cancelPayload(t.id)
        }
    }

    private fun removeTransfer(t: Transfer) {
        transfersList.removeView(t.view)
        transfers.remove(t.id)
        updateLiveHeader()
    }

    private fun updateLiveHeader() {
        tvLiveHeader.visibility = if (transfersList.childCount > 0) View.VISIBLE else View.GONE
    }

    /** Installs a received .apk / .apks. Android still shows its own confirmation screen. */
    private fun installApp(uri: Uri, name: String) {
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
        val bundle = ApkInstaller.isBundle(name)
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
        transfersList.addView(t.view, 0)
        updateLiveHeader()
    }

    private fun updateTitle(t: Transfer) {
        t.title.text = t.name
        t.icon.setImageResource(iconFor(t.name))
    }

    private fun updateProgress(t: Transfer, transferred: Long, force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        t.lastProgressAt = now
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
        val speed = speedOf(t, transferred)
        val totalText = if (t.total > 0) " / ${Fmt.bytes(t.total)}" else ""
        val eta = if (t.total > transferred && speed > 0) " • ${Fmt.duration((t.total - transferred) / speed)} left" else ""
        val arrow = if (t.incoming) "↓ " else "↑ "
        t.info.text = "$arrow${Fmt.bytes(transferred)}$totalText • ${Fmt.speed(speed)}$eta"
    }

    private fun speedOf(t: Transfer, transferred: Long = t.done): Long =
        if (t.curSpeed > 0) t.curSpeed else avgSpeed(t, transferred)

    private fun avgSpeed(t: Transfer, bytes: Long): Long {
        val secs = ((SystemClock.elapsedRealtime() - t.startedAt) / 1000.0).coerceAtLeast(0.001)
        return ((bytes - t.base).coerceAtLeast(0) / secs).toLong()
    }

    private fun finish(t: Transfer, message: String, ok: Boolean) {
        t.finished = true
        if (ok) t.bar.progress = 1000
        t.info.text = (if (ok) "✓ " else "✗ ") + message
        val saved = t.savedUri
        when {
            ok && saved != null -> {
                t.action.text = if (ApkInstaller.isApp(t.name)) "Install" else "Open"
                t.action.visibility = View.VISIBLE
            }
            !ok && !t.incoming && t.uri != null -> {
                t.action.text = "Retry"
                t.action.visibility = View.VISIBLE
            }
            !ok -> {
                t.action.text = "Dismiss"
                t.action.visibility = View.VISIBLE
            }
            else -> t.action.visibility = View.GONE
        }
        closeQuietly(t)
        if (ok) {
            cleanupTemp(t.uri)
            history.add(
                HistoryItem(System.currentTimeMillis(), t.name, maxOf(t.total, 0), t.incoming, saved?.toString() ?: "")
            )
            renderHistory()
            // The finished card disappears by itself; the file lives on in the history list.
            handler.postDelayed({ if (transfers[t.id] === t) removeTransfer(t) }, 5000)
        }
        // Sending is strictly one file at a time: start the next queued file now.
        if (activeSend === t) activeSend = null
        if (!t.incoming) pumpQueue()
        tick(false)
    }

    private fun closeQuietly(t: Transfer) {
        try {
            t.pfd?.close()
        } catch (_: Exception) {
        }
        t.pfd = null
    }

    // ----------------------------------------------------------------- history

    private fun renderHistory() {
        if (!::historyList.isInitialized) return
        val filter = when (cgHistory.checkedChipId) {
            R.id.chipSent -> 1
            R.id.chipRecv -> 2
            else -> 0
        }
        val items = history.all().filter {
            filter == 0 || (filter == 1 && !it.incoming) || (filter == 2 && it.incoming)
        }
        historyList.removeAllViews()
        tvHistoryEmpty.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        for (h in items.take(100)) {
            val v = layoutInflater.inflate(R.layout.item_history, historyList, false)
            v.findViewById<ImageView>(R.id.hKind).setImageResource(if (h.isText) R.drawable.ic_text else iconFor(h.name))
            v.findViewById<TextView>(R.id.hName).text = h.name
            val dir = if (h.incoming) "Received" else "Sent"
            v.findViewById<TextView>(R.id.hInfo).text =
                if (h.isText) "Text $dir".lowercase().replaceFirstChar { it.uppercase() } + " • ${Fmt.ago(h.time)}"
                else "$dir • ${Fmt.bytes(h.size)} • ${Fmt.ago(h.time)}"
            v.setOnClickListener {
                when {
                    h.isText -> {
                        getSystemService(ClipboardManager::class.java)
                            ?.setPrimaryClip(ClipData.newPlainText("FastShare", h.text))
                        toast("Text copied")
                    }
                    h.uri.isNotEmpty() && ApkInstaller.isApp(h.name) -> installApp(Uri.parse(h.uri), h.name)
                    h.uri.isNotEmpty() -> openFile(Uri.parse(h.uri))
                    else -> toast("Files you sent stay on this phone, in their original place.")
                }
            }
            v.findViewById<ImageButton>(R.id.hRemove).setOnClickListener {
                history.remove(h)
                renderHistory()
            }
            historyList.addView(v)
        }
    }

    // ------------------------------------------------------------- live status

    private val ticker = object : Runnable {
        override fun run() {
            tick(true)
            handler.postDelayed(this, 1000)
        }
    }

    private fun tick(sample: Boolean) {
        val now = SystemClock.elapsedRealtime()
        val active = transfers.values.filter { !it.finished }
        val speed = active.filter { now - it.lastProgressAt < 3000 }.sumOf { speedOf(it) }
        if (sample) {
            graph.push(speed)
            if (speed > peakSpeed) peakSpeed = speed
            tvSpeedNow.text = Fmt.speed(speed)
            tvSpeedSub.text = "Peak ${Fmt.speed(peakSpeed)} • This session: ↑ ${Fmt.bytes(sentTotal)}   ↓ ${Fmt.bytes(recvTotal)}"
        }

        // Share tab: compact summary inside the hero card
        if (mode == Mode.CONNECTED && active.isNotEmpty()) {
            val up = active.count { !it.incoming }
            val down = active.count { it.incoming }
            val parts = ArrayList<String>()
            if (up > 0) parts.add("Sending $up")
            if (down > 0) parts.add("Receiving $down")
            val total = active.sumOf { maxOf(it.total, 0) }
            val doneB = active.sumOf { minOf(it.done, maxOf(it.total, 0)) }
            layoutLive.visibility = View.VISIBLE
            tvLive.text = parts.joinToString(" • ") + (if (speed > 0) " • ${Fmt.speed(speed)}" else "")
            progressLive.progress = if (total > 0) ((doneB * 1000) / total).toInt().coerceIn(0, 1000) else 0
            if (sample) {
                TransferService.update(
                    this,
                    parts.joinToString(" • ") + (if (speed > 0) " • ${Fmt.speed(speed)}" else ""),
                    if (total > 0) ((doneB * 100) / total).toInt() else -1
                )
            }
        } else {
            layoutLive.visibility = View.GONE
            if (sample && mode == Mode.CONNECTED) TransferService.update(this, "Connected to $connectedName", -1)
        }

        // Badge on the Activity tab
        val n = active.size
        if (n != shownBadge) {
            shownBadge = n
            if (n > 0) {
                nav.getOrCreateBadge(R.id.nav_activity).number = n
            } else {
                nav.removeBadge(R.id.nav_activity)
            }
        }
    }

    // ---------------------------------------------------------------- devices UI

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
        tvMyName.text = prefName
        val idle = mode == Mode.IDLE
        roleRow.visibility = if (idle) View.VISIBLE else View.GONE
        cardWeb.visibility = if (idle) View.VISIBLE else View.GONE
        cardTip.visibility = if (idle && !prefTipDone) View.VISIBLE else View.GONE
        btnStop.visibility =
            if (mode == Mode.ADVERTISING || mode == Mode.DISCOVERING) View.VISIBLE else View.GONE
        layoutConnected.visibility = if (mode == Mode.CONNECTED) View.VISIBLE else View.GONE
        layoutDevices.visibility = if (mode == Mode.DISCOVERING) View.VISIBLE else View.GONE
        radar.state = when (mode) {
            Mode.IDLE -> RadarView.State.IDLE
            Mode.CONNECTED -> RadarView.State.CONNECTED
            else -> RadarView.State.SEARCHING
        }
        updateLink()
        tvStateTitle.text = when (mode) {
            Mode.IDLE -> "Ready to share"
            Mode.ADVERTISING -> "Waiting to receive"
            Mode.DISCOVERING -> "Searching nearby"
            Mode.CONNECTED -> "Connected to $connectedName"
        }
    }

    private fun setStatus(text: String) {
        tvStatus.text = text
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    companion object {
        private const val SERVICE_ID = "com.fastshare.app.v1"
        private const val MAX_TEXT_BYTES = 30 * 1024

        /** One-to-one link: lets Nearby pick the highest-bandwidth medium (Wi-Fi Direct / hotspot). */
        private val STRATEGY = Strategy.P2P_POINT_TO_POINT
    }
}
