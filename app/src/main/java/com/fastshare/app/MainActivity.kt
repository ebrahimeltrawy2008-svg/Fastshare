package com.fastshare.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
import com.google.android.material.bottomnavigation.BottomNavigationView
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.progressindicator.LinearProgressIndicator
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom

/**
 * FastShare: two Android phones share files with no internet and no cable.
 *
 * The phone that sends opens its own Wi-Fi hotspot and a TCP server on it, and shows a QR code with
 * the hotspot name, its password, the port and this phone's fixed pairing key. The other phone scans
 * that code, joins the hotspot and connects to it. From then on both phones are equal peers: either
 * can send files, and big files resume where they stopped if the link drops.
 */
class MainActivity : AppCompatActivity() {

    private enum class Mode { IDLE, HOSTING, JOINING, CONNECTED }

    private val prefs by lazy { getSharedPreferences("fastshare", MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private val history by lazy { HistoryStore(File(filesDir, "history.tsv")) }
    private val partials by lazy { PartialStore(File(filesDir, "partial")) }
    private val rng = SecureRandom()

    private var mode = Mode.IDLE
    private var hotspot: Hotspot? = null
    private var server: LinkServer? = null
    private var joiner: WifiJoiner? = null
    private var engine: TransferEngine? = null
    private var peerName = ""
    private var pair: PairCode? = null
    private var discovery: DiscoveryHost? = null

    private lateinit var engineRef: TransferEngine

    // share page
    private lateinit var pageShare: View
    private lateinit var pageActivity: View
    private lateinit var pageSettings: View
    private lateinit var nav: BottomNavigationView
    private lateinit var radar: RadarView
    private lateinit var tvMyName: TextView
    private lateinit var tvStateTitle: TextView
    private lateinit var tvStatus: TextView
    private lateinit var tvLink: TextView
    private lateinit var layoutLive: View
    private lateinit var tvLive: TextView
    private lateinit var progressLive: LinearProgressIndicator
    private lateinit var roleRow: View
    private lateinit var cardHost: View
    private lateinit var ivHostQr: ImageView
    private lateinit var tvHostName: TextView
    private lateinit var tvHostPass: TextView
    private lateinit var tvHostCode: TextView
    private lateinit var cardJoin: View
    private lateinit var tvJoinStatus: TextView
    private lateinit var btnReconnect: View
    private lateinit var cardWeb: View
    private lateinit var cardTip: View
    private lateinit var btnStop: View
    private lateinit var layoutConnected: View
    private lateinit var tvConnected: TextView

    // activity page
    private lateinit var graph: SpeedGraphView
    private lateinit var tvSpeedNow: TextView
    private lateinit var tvSpeedSub: TextView
    private lateinit var tvLiveHeader: View
    private lateinit var transfersList: LinearLayout
    private lateinit var cardPartials: View
    private lateinit var tvPartials: TextView
    private lateinit var historyList: LinearLayout
    private lateinit var tvHistoryEmpty: View
    private lateinit var cgHistory: ChipGroup
    private lateinit var tvStorage: TextView

    // settings page
    private lateinit var tvVersion: TextView
    private lateinit var tvUpdateStatus: TextView
    private lateinit var progressUpdate: LinearProgressIndicator

    private val cards = HashMap<Long, View>()
    private val items = HashMap<Long, TransferItem>()
    private var pendingAction: (() -> Unit)? = null
    private var peakSpeed = 0L
    private var sentTotal = 0L
    private var recvTotal = 0L
    private var shownBadge = -1

    // ------------------------------------------------------------- preferences

    private var prefName: String
        get() = prefs.getString("name", null)?.takeIf { it.isNotBlank() } ?: Build.MODEL.take(30)
        set(v) {
            prefs.edit().putString("name", v).apply()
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

    /** The app's own pairing key: created once and then never changes. */
    private val appKey: String
        get() {
            prefs.getString("key", null)?.let { return it }
            val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
            val key = (1..6).map { alphabet[rng.nextInt(alphabet.length)] }.joinToString("")
            prefs.edit().putString("key", key).apply()
            return key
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
        tvMyName = findViewById(R.id.tvMyName)
        tvStateTitle = findViewById(R.id.tvStateTitle)
        tvStatus = findViewById(R.id.tvStatus)
        tvLink = findViewById(R.id.tvLink)
        layoutLive = findViewById(R.id.layoutLive)
        tvLive = findViewById(R.id.tvLive)
        progressLive = findViewById(R.id.progressLive)
        roleRow = findViewById(R.id.roleRow)
        cardHost = findViewById(R.id.cardHost)
        ivHostQr = findViewById(R.id.ivHostQr)
        tvHostName = findViewById(R.id.tvHostName)
        tvHostPass = findViewById(R.id.tvHostPass)
        tvHostCode = findViewById(R.id.tvHostCode)
        cardJoin = findViewById(R.id.cardJoin)
        tvJoinStatus = findViewById(R.id.tvJoinStatus)
        btnReconnect = findViewById(R.id.btnReconnect)
        cardWeb = findViewById(R.id.cardWeb)
        cardTip = findViewById(R.id.cardTip)
        btnStop = findViewById(R.id.btnStop)
        layoutConnected = findViewById(R.id.layoutConnected)
        tvConnected = findViewById(R.id.tvConnected)
        graph = findViewById(R.id.graph)
        tvSpeedNow = findViewById(R.id.tvSpeedNow)
        tvSpeedSub = findViewById(R.id.tvSpeedSub)
        tvLiveHeader = findViewById(R.id.tvLiveHeader)
        transfersList = findViewById(R.id.transfersList)
        cardPartials = findViewById(R.id.cardPartials)
        tvPartials = findViewById(R.id.tvPartials)
        historyList = findViewById(R.id.historyList)
        tvHistoryEmpty = findViewById(R.id.tvHistoryEmpty)
        cgHistory = findViewById(R.id.cgHistory)
        tvStorage = findViewById(R.id.tvStorage)
        tvVersion = findViewById(R.id.tvVersion)
        tvUpdateStatus = findViewById(R.id.tvUpdateStatus)
        progressUpdate = findViewById(R.id.progressUpdate)

        engineRef = TransferEngine(applicationContext, partials, history, engineListener)
        engine = engineRef

        findViewById<View>(R.id.btnSend).setOnClickListener { ensurePermissions { startHosting() } }
        findViewById<View>(R.id.btnReceive).setOnClickListener { ensurePermissions { startScanning() } }
        findViewById<View>(R.id.btnScan).setOnClickListener { ensurePermissions { startScanning() } }
        findViewById<View>(R.id.btnTypeCode).setOnClickListener { askTypeCode() }
        btnReconnect.setOnClickListener { reconnectSaved() }
        btnStop.setOnClickListener { stopEverything("Stopped") }
        findViewById<View>(R.id.btnHostStop).setOnClickListener { stopEverything("Hotspot closed") }
        findViewById<View>(R.id.btnJoinCancel).setOnClickListener { stopEverything("Canceled") }
        findViewById<View>(R.id.btnCopyCode).setOnClickListener { copyPairCode() }
        findViewById<View>(R.id.btnDisconnect).setOnClickListener { stopEverything("Disconnected") }
        findViewById<View>(R.id.btnPhotos).setOnClickListener { pickFiles.launch(arrayOf("image/*", "video/*")) }
        findViewById<View>(R.id.btnFiles).setOnClickListener { pickFiles.launch(arrayOf("*/*")) }
        findViewById<View>(R.id.btnText).setOnClickListener { showSendText() }
        findViewById<View>(R.id.btnApps).setOnClickListener { AppPicker.show(this) { sendApps(it) } }
        cardWeb.setOnClickListener { startActivity(Intent(this, WebShareActivity::class.java)) }
        findViewById<View>(R.id.btnTipDismiss).setOnClickListener {
            prefTipDone = true
            refreshUi()
        }

        Thread {
            File(cacheDir, "apps").deleteRecursively()
            partials.sweep(7L * 24 * 3600 * 1000) // paused downloads are kept for a week
        }.start()

        setupTabs(savedInstanceState?.getInt("tab") ?: R.id.nav_share)
        setupSettings()
        setupActivityTab()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (nav.selectedItemId != R.id.nav_share) {
                    nav.selectedItemId = R.id.nav_share
                } else if (mode != Mode.IDLE) {
                    stopEverything("Stopped")
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        setStatus("Tap Send on the phone that has the files, then scan its code on this phone.")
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
        showVersion()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onDestroy() {
        super.onDestroy()
        handler.removeCallbacksAndMessages(null)
        stopEverything(null)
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
        MaterialAlertDialogBuilder(this)
            .setTitle("Delete paused downloads?")
            .setMessage("They can no longer continue; the other phone would have to send those files again.")
            .setPositiveButton("Delete") { _, _ ->
                Thread {
                    partials.clear()
                    runOnUiThread {
                        refreshPartials()
                        refreshStorage()
                    }
                }.start()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun refreshPartials() {
        Thread {
            val list = partials.list()
            val bytes = list.sumOf { it.bytes }
            runOnUiThread {
                if (list.isEmpty()) {
                    cardPartials.visibility = View.GONE
                } else {
                    cardPartials.visibility = View.VISIBLE
                    tvPartials.text = "${list.size} unfinished file(s), ${Fmt.bytes(bytes)} already saved:\n" +
                        list.take(3).joinToString("\n") { "• ${it.name}" } +
                        (if (list.size > 3) "\n• …" else "") +
                        "\n\nThey continue when the other phone sends the same file again."
                }
            }
        }.start()
    }

    private fun refreshStorage() {
        Thread {
            val used = partials.totalBytes()
            runOnUiThread {
                tvStorage.text = if (used > 0) "Paused downloads use ${Fmt.bytes(used)}." else "No paused downloads."
            }
        }.start()
    }

    // -------------------------------------------------------------- permissions

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ ->
            val action = pendingAction
            pendingAction = null
            if (requiredPermissions().all { isGranted(it) }) {
                action?.invoke()
            } else {
                showPermissionHelp()
            }
        }

    private fun requiredPermissions(): List<String> {
        val list = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 33) {
            list += Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            list += Manifest.permission.ACCESS_FINE_LOCATION
            list += Manifest.permission.ACCESS_COARSE_LOCATION
        }
        if (Build.VERSION.SDK_INT < 29) list += Manifest.permission.WRITE_EXTERNAL_STORAGE
        return list
    }

    private fun isGranted(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    private fun ensurePermissions(action: () -> Unit) {
        val missing = requiredPermissions().filter { !isGranted(it) }
        val askNotif = Build.VERSION.SDK_INT >= 33 && !isGranted(Manifest.permission.POST_NOTIFICATIONS)
        if (missing.isEmpty() && !askNotif) {
            action()
        } else {
            pendingAction = action
            val ask = if (askNotif) missing + Manifest.permission.POST_NOTIFICATIONS else missing
            MaterialAlertDialogBuilder(this)
                .setTitle("Permission needed")
                .setMessage(
                    "FastShare needs the nearby Wi-Fi permission to create or join the direct link " +
                        "between the two phones. It is used only for that, and your location is never read or stored."
                )
                .setPositiveButton("Continue") { _, _ -> permissionLauncher.launch(ask.toTypedArray()) }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun showPermissionHelp() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Permission needed")
            .setMessage(
                "FastShare needs the nearby devices permission to create and join the Wi-Fi link. " +
                    "It never reads or stores your location.\n\nOpen Settings → Permissions and allow it."
            )
            .setPositiveButton("Open settings") { _, _ ->
                startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                )
            }
            .setNegativeButton("Not now", null)
            .show()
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

    private fun sendUris(uris: List<Uri>) {
        if (mode != Mode.CONNECTED) {
            setStatus("Connect to the other phone first, then send these ${uris.size} file(s).")
            nav.selectedItemId = R.id.nav_share
            return
        }
        engine?.enqueue(uris)
        nav.selectedItemId = R.id.nav_share
    }

    private fun sendApps(apps: List<AppEntry>) {
        if (apps.isEmpty()) return
        toast("Preparing ${apps.size} app(s)…")
        Thread {
            val uris = ArrayList<Uri>()
            for (a in apps) {
                try {
                    val label = engineRef.sanitizeName(a.label)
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
        java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(java.io.FileOutputStream(out), 1 shl 20)).use { zip ->
            zip.setLevel(0) // APKs are already compressed: store them, it is much faster
            for (f in files) {
                zip.putNextEntry(java.util.zip.ZipEntry(f.name))
                f.inputStream().use { it.copyTo(zip, 1 shl 20) }
                zip.closeEntry()
            }
        }
        return out
    }

    private fun showSendText() {
        if (mode != Mode.CONNECTED) return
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
                if (text.isNotEmpty()) {
                    engine?.sendText(text)
                    history.add(HistoryItem(System.currentTimeMillis(), firstLine(text), 0, false, "", text))
                    renderHistory()
                    toast("Text sent")
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun firstLine(s: String) = s.trim().lineSequence().firstOrNull().orEmpty().take(60).ifEmpty { "Text" }

    // ------------------------------------------------------- hosting (send side)

    private fun startHosting() {
        stopEverything(null)
        mode = Mode.HOSTING
        refreshUi()
        setStatus("Starting the hotspot…")
        val hs = Hotspot(this)
        hotspot = hs
        hs.start(object : Hotspot.Callback {
            override fun onReady(ssid: String, pass: String) {
                if (mode != Mode.HOSTING) return
                try {
                    val srv = LinkServer(Link.PORT)
                    val port = srv.start()
                    server = srv
                    Thread {
                        val socket = srv.accept()
                        if (socket != null && mode == Mode.HOSTING) {
                            runOnUiThread { onSocketReady(socket, expectedKey = appKey) }
                        } else {
                            try {
                                socket?.close()
                            } catch (_: Exception) {
                            }
                        }
                    }.start()
                    val code = PairCode(ssid, pass, port, appKey, prefName)
                    pair = code
                    val host = DiscoveryHost(port, appKey.take(4), appKey, prefName)
                    host.start()
                    discovery = host
                    showHostCard(code)
                    setStatus("Waiting for the other phone to scan this code…")
                    startKeepAlive()
                } catch (e: Exception) {
                    stopEverything("Could not open the link: ${e.message}")
                }
            }

            override fun onFailed(reason: String) {
                if (mode != Mode.HOSTING) return
                stopEverything(reason)
            }
        })
    }

    private fun showHostCard(code: PairCode) {
        val bmp = Qr.bitmap(code.encode(), 720)
        ivHostQr.setImageBitmap(bmp)
        ivHostQr.visibility = if (bmp != null) View.VISIBLE else View.GONE
        tvHostName.text = code.ssid
        tvHostPass.text = code.pass.ifBlank { "(open network)" }
        tvHostCode.text = appKey.take(4)
        cardHost.visibility = View.VISIBLE
        tvStateTitle.text = "Ready to send"
    }

    // ----------------------------------------------------- joining (receive side)

    private fun startScanning() {
        stopEverything(null)
        mode = Mode.JOINING
        refreshUi()
        setStatus("Point the camera at the code on the other phone.")
        Qr.scan(this, { text ->
            val code = PairCode.parse(text)
            if (code == null) {
                tvJoinStatus.text = "That is not a FastShare code. Try the code on the other phone's screen."
                setStatus("Not a FastShare code")
            } else {
                joinPair(code)
            }
        }, { reason ->
            tvJoinStatus.text = "$reason Type the 4-character code instead."
            setStatus("Scanner unavailable")
            askTypeCode()
        })
    }

    /**
     * Short-code fallback: the receiver types the 4 characters shown on the sender's screen.
     * Works when both phones are on the same Wi-Fi network; nothing long is ever typed.
     */
    private fun askTypeCode() {
        val input = EditText(this).apply {
            hint = "4 characters"
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            filters = arrayOf(android.text.InputFilter.LengthFilter(4))
            setTextColor(getColor(R.color.m_on_surface))
            textSize = 24f
            gravity = android.view.Gravity.CENTER
            setPadding(dp(24), dp(16), dp(24), dp(16))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Type the code")
            .setMessage(
                "Read the 4 characters from the other phone's screen and type them here.\n\n" +
                    "Both phones must be on the same Wi-Fi network for this to work."
            )
            .setView(input)
            .setPositiveButton("Connect") { _, _ ->
                val code = input.text.toString().trim().uppercase()
                if (code.length < 4) toast("The code has 4 characters") else connectByCode(code)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun connectByCode(code: String) {
        stopEverything(null)
        mode = Mode.JOINING
        refreshUi()
        tvJoinStatus.text = "Looking for the other phone on this Wi-Fi…"
        setStatus("Looking for the other phone…")
        Thread {
            val found = DiscoveryClient.probe(code, 5000)
            runOnUiThread {
                if (found == null) {
                    val msg = "No phone answered. Check that both phones are on the same Wi-Fi, " +
                        "or scan the QR code instead."
                    tvJoinStatus.text = msg
                    setStatus(msg)
                    mode = Mode.IDLE
                    refreshUi()
                } else {
                    pair = PairCode("", "", found.port, found.key, found.name)
                    peerName = found.name
                    tvJoinStatus.text = "Connecting to ${found.name}…"
                    Thread { connectTo(found.host, found.port, null) }.start()
                }
            }
        }.start()
    }

    private fun joinPair(code: PairCode) {
        mode = Mode.JOINING
        pair = code
        refreshUi()
        tvJoinStatus.text = "Joining ${code.ssid}…"
        setStatus("Joining the other phone's hotspot…")
        val j = WifiJoiner(this)
        joiner = j
        j.join(code.ssid, code.pass, object : WifiJoiner.Callback {
            override fun onJoined(network: Network?, gateway: String) {
                runOnUiThread {
                    tvJoinStatus.text = "Connecting to the other phone…"
                    Thread { connectTo(gateway, code.port, network) }.start()
                }
            }

            override fun onFailed(reason: String) {
                runOnUiThread {
                    tvJoinStatus.text = reason
                    setStatus(reason)
                }
            }
        })
    }

    private fun connectTo(host: String, port: Int, network: Network?) {
        val socket = try {
            val plain = Socket()
            plain.connect(InetSocketAddress(host, port), 12_000)
            plain
        } catch (e: Exception) {
            // Some phones only route to the hotspot through the network object itself.
            try {
                network?.socketFactory?.createSocket(host, port) as? Socket ?: throw e
            } catch (e2: Exception) {
                runOnUiThread {
                    val msg = "Could not reach the other phone. Keep both phones close and scan again."
                    tvJoinStatus.text = msg
                    setStatus(msg)
                }
                return
            }
        }
        Link.tune(socket)
        runOnUiThread { onSocketReady(socket, expectedKey = null) }
    }

    private fun reconnectSaved() {
        val code = savedPair() ?: return
        ensurePermissions { joinPair(code) }
    }

    private fun savedPair(): PairCode? {
        val ssid = prefs.getString("lastSsid", null) ?: return null
        val pass = prefs.getString("lastPass", null) ?: return null
        val port = prefs.getInt("lastPort", Link.PORT)
        val key = prefs.getString("lastKey", null) ?: return null
        val host = prefs.getString("lastHost", null).orEmpty()
        return PairCode(ssid, pass, port, key, host)
    }

    private fun rememberPair(code: PairCode) {
        prefs.edit()
            .putString("lastSsid", code.ssid)
            .putString("lastPass", code.pass)
            .putInt("lastPort", code.port)
            .putString("lastKey", code.key)
            .putString("lastHost", code.host)
            .apply()
    }

    // ------------------------------------------------------------- connected

    private fun onSocketReady(socket: Socket, expectedKey: String?) {
        server?.stop()
        server = null
        // The hotspot stays up: it is the network this connection runs on.
        val connection = LinkConn(socket)
        mode = Mode.CONNECTED
        peerName = ""
        // The phone that hosts the hotspot knows its own key; the other one presents the key it was
        // given (from the QR code or from the short code), otherwise the host refuses the connection.
        val myKey = if (expectedKey != null) appKey else (pair?.key ?: appKey)
        engineRef.attach(connection, prefName, myKey, expectedKey)
        pair?.let { rememberPair(it) }
        applyKeepScreenOn()
        startKeepAlive()
        refreshUi()
        setStatus("Connected. Pick what to send.")
    }

    private fun stopEverything(message: String?) {
        try {
            engine?.shutdown(message ?: "Stopped")
        } catch (_: Exception) {
        }
        discovery?.stop()
        discovery = null
        server?.stop()
        server = null
        hotspot?.stop()
        hotspot = null
        joiner?.release()
        joiner = null
        mode = Mode.IDLE
        pair = null
        peerName = ""
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        stopKeepAlive()
        if (message != null) setStatus(message)
        refreshUi()
    }

    private fun copyPairCode() {
        val code = pair ?: return
        getSystemService(ClipboardManager::class.java)
            ?.setPrimaryClip(ClipData.newPlainText("FastShare", code.encode()))
        toast("Code copied")
    }

    private fun applyKeepScreenOn() {
        if (mode == Mode.CONNECTED && prefKeepOn) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
    }

    private fun startKeepAlive() {
        try {
            ContextCompat.startForegroundService(this, Intent(this, TransferService::class.java))
        } catch (_: Exception) {
        }
    }

    private fun stopKeepAlive() {
        try {
            stopService(Intent(this, TransferService::class.java))
        } catch (_: Exception) {
        }
    }

    // ------------------------------------------------------- engine callbacks

    private val engineListener = object : TransferEngine.Listener {
        override fun onPeerName(name: String) {
            peerName = name.ifBlank { "the other phone" }
            refreshUi()
        }

        override fun onClosed(reason: String) {
            if (mode == Mode.CONNECTED) {
                mode = Mode.IDLE
                peerName = ""
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                stopKeepAlive()
                setStatus("$reason. Connect again to continue.")
                refreshUi()
            }
        }

        override fun onStarted(item: TransferItem) {
            items[item.id] = item
            addCard(item)
        }

        override fun onProgress(item: TransferItem) {
            val card = cards[item.id] ?: return
            val bar = card.findViewById<LinearProgressIndicator>(R.id.progress)
            val info = card.findViewById<TextView>(R.id.tvInfo)
            if (item.total > 0) {
                bar.progress = ((item.done * 1000) / item.total).toInt().coerceIn(0, 1000)
            }
            if (item.info.startsWith("Saving")) {
                info.text = item.info
            } else {
                val speed = item.speed()
                val total = if (item.total > 0) " / ${Fmt.bytes(item.total)}" else ""
                val eta = if (item.total > item.done && speed > 0) {
                    " • ${Fmt.duration((item.total - item.done) / speed)} left"
                } else {
                    ""
                }
                info.text = (if (item.incoming) "↓ " else "↑ ") + Fmt.bytes(item.done) + total +
                    " • " + Fmt.speed(speed) + eta
            }
        }

        override fun onFinished(item: TransferItem, message: String, ok: Boolean) {
            items.remove(item.id)
            val card = cards[item.id]
            if (card != null) {
                card.findViewById<LinearProgressIndicator>(R.id.progress).progress = if (ok) 1000 else 0
                card.findViewById<TextView>(R.id.tvInfo).text = (if (ok) "✓ " else "✗ ") + message
                val action = card.findViewById<Button>(R.id.btnAction)
                val saved = item.savedUri
                when {
                    ok && saved != null -> {
                        action.text = if (ApkInstaller.isApp(item.name)) "Install" else "Open"
                        action.visibility = View.VISIBLE
                        action.setOnClickListener {
                            if (ApkInstaller.isApp(item.name)) installApp(saved, item.name)
                            else openFile(saved)
                        }
                    }
                    !ok -> {
                        action.text = "Dismiss"
                        action.visibility = View.VISIBLE
                        action.setOnClickListener { removeCard(item) }
                    }
                    else -> action.visibility = View.GONE
                }
                if (ok) {
                    handler.postDelayed({ if (cards[item.id] === card) removeCard(item) }, 5000)
                }
            }
            if (ok) {
                if (item.incoming) recvTotal += item.total else sentTotal += item.total
                renderHistory()
            }
            updateLiveHeader()
        }

        override fun onText(body: String) {
            MaterialAlertDialogBuilder(this@MainActivity)
                .setTitle("Message from $peerName")
                .setMessage(body)
                .setPositiveButton("Copy") { _, _ ->
                    getSystemService(ClipboardManager::class.java)
                        ?.setPrimaryClip(ClipData.newPlainText("FastShare", body))
                    toast("Copied")
                }
                .setNegativeButton("Close", null)
                .show()
        }

        override fun onQueueChanged(waiting: Int) {
            updateLink()
        }
    }

    private fun addCard(item: TransferItem) {
        val card = layoutInflater.inflate(R.layout.item_transfer, transfersList, false)
        card.findViewById<ImageView>(R.id.ivDir).setImageResource(iconFor(item.name))
        card.findViewById<TextView>(R.id.tvName).text = item.name
        card.findViewById<TextView>(R.id.tvInfo).text = if (item.incoming) "Receiving…" else "Sending…"
        val action = card.findViewById<Button>(R.id.btnAction)
        action.text = "Cancel"
        action.setOnClickListener { engine?.cancel(item.id) }
        transfersList.addView(card, 0)
        cards[item.id] = card
        updateLiveHeader()
    }

    private fun removeCard(item: TransferItem) {
        val card = cards.remove(item.id) ?: return
        transfersList.removeView(card)
        updateLiveHeader()
    }

    private fun updateLiveHeader() {
        tvLiveHeader.visibility = if (transfersList.childCount > 0) View.VISIBLE else View.GONE
    }

    private fun iconFor(name: String): Int = when (Fmt.kind(name)) {
        Fmt.Kind.IMAGE -> R.drawable.ic_image
        Fmt.Kind.VIDEO -> R.drawable.ic_video
        Fmt.Kind.AUDIO -> R.drawable.ic_audio
        Fmt.Kind.APP -> R.drawable.ic_apps
        Fmt.Kind.ARCHIVE -> R.drawable.ic_archive
        else -> R.drawable.ic_file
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

    // ----------------------------------------------------------------- history

    private fun renderHistory() {
        if (!::historyList.isInitialized) return
        val filter = when (cgHistory.checkedChipId) {
            R.id.chipSent -> 1
            R.id.chipRecv -> 2
            else -> 0
        }
        val rows = history.all().filter {
            filter == 0 || (filter == 1 && !it.incoming) || (filter == 2 && it.incoming)
        }
        historyList.removeAllViews()
        tvHistoryEmpty.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
        for (h in rows.take(100)) {
            val v = layoutInflater.inflate(R.layout.item_history, historyList, false)
            v.findViewById<ImageView>(R.id.hKind).setImageResource(if (h.isText) R.drawable.ic_text else iconFor(h.name))
            v.findViewById<TextView>(R.id.hName).text = h.name
            val dir = if (h.incoming) "Received" else "Sent"
            v.findViewById<TextView>(R.id.hInfo).text =
                if (h.isText) "$dir • ${Fmt.ago(h.time)}" else "$dir • ${Fmt.bytes(h.size)} • ${Fmt.ago(h.time)}"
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
            tick()
            handler.postDelayed(this, 1000)
        }
    }

    private fun tick() {
        val now = SystemClock.elapsedRealtime()
        var speed = 0L
        for (item in items.values) {
            if (!item.finished && now - item.lastProgressAt < 3000) speed += item.speed()
        }
        graph.push(speed)
        if (speed > peakSpeed) peakSpeed = speed
        tvSpeedNow.text = Fmt.speed(speed)
        tvSpeedSub.text = "Peak ${Fmt.speed(peakSpeed)} • This session: ↑ ${Fmt.bytes(sentTotal)}   ↓ ${Fmt.bytes(recvTotal)}"

        val active = items.size
        if (mode == Mode.CONNECTED && active > 0) {
            layoutLive.visibility = View.VISIBLE
            tvLive.text = if (speed > 0) "Transferring • ${Fmt.speed(speed)}" else "Transferring…"
            TransferService.update(this, tvLive.text.toString(), -1)
        } else {
            layoutLive.visibility = View.GONE
            if (mode == Mode.CONNECTED) TransferService.update(this, "Connected to $peerName", -1)
        }

        if (active != shownBadge) {
            shownBadge = active
            if (active > 0) nav.getOrCreateBadge(R.id.nav_activity).number = active
            else nav.removeBadge(R.id.nav_activity)
        }
    }

    // ------------------------------------------------------------------ UI glue

    private fun refreshUi() {
        tvMyName.text = prefName
        val idle = mode == Mode.IDLE
        roleRow.visibility = if (idle) View.VISIBLE else View.GONE
        cardWeb.visibility = if (idle) View.VISIBLE else View.GONE
        cardTip.visibility = if (idle && !prefTipDone) View.VISIBLE else View.GONE
        cardHost.visibility = if (mode == Mode.HOSTING && pair != null) View.VISIBLE else View.GONE
        cardJoin.visibility = if (mode == Mode.JOINING) View.VISIBLE else View.GONE
        layoutConnected.visibility = if (mode == Mode.CONNECTED) View.VISIBLE else View.GONE
        btnStop.visibility = if (mode == Mode.HOSTING || mode == Mode.JOINING) View.VISIBLE else View.GONE
        btnReconnect.visibility = if (idle && savedPair() != null) View.VISIBLE else View.GONE
        radar.state = when (mode) {
            Mode.IDLE -> RadarView.State.IDLE
            Mode.CONNECTED -> RadarView.State.CONNECTED
            else -> RadarView.State.SEARCHING
        }
        tvStateTitle.text = when (mode) {
            Mode.IDLE -> "Ready to share"
            Mode.HOSTING -> "Waiting for the other phone"
            Mode.JOINING -> "Joining the other phone"
            Mode.CONNECTED -> "Connected to $peerName"
        }
        tvConnected.text = "Connected to ${peerName.ifBlank { "the other phone" }} • key ${appKey}"
        updateLink()
    }

    private fun updateLink() {
        if (mode != Mode.CONNECTED) {
            tvLink.visibility = View.GONE
            return
        }
        tvLink.visibility = View.VISIBLE
        val waiting = engine?.waiting ?: 0
        tvLink.text = if (waiting > 0) "⚡ Direct link • $waiting file(s) waiting" else "⚡ Direct link"
    }

    private fun setStatus(text: String) {
        tvStatus.text = text
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    // ---------------------------------------------------------------- settings

    private fun setupSettings() {
        val sName = findViewById<EditText>(R.id.sName)
        val swKeepOn = findViewById<MaterialSwitch>(R.id.swKeepOn)
        val swDynamic = findViewById<MaterialSwitch>(R.id.swDynamic)
        val cgTheme = findViewById<ChipGroup>(R.id.cgTheme)

        sName.setText(prefName)
        swKeepOn.isChecked = prefKeepOn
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
        swKeepOn.setOnCheckedChangeListener { _, c ->
            prefKeepOn = c
            applyKeepScreenOn()
        }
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
                if (mode == Mode.IDLE && items.isEmpty()) {
                    AppCompatDelegate.setDefaultNightMode(nightModeFor(newTheme))
                    recreate()
                } else {
                    toast("Theme changes next time you open FastShare")
                }
            }
        }
        findViewById<View>(R.id.btnFreeSpace).setOnClickListener { discardPartials() }
        findViewById<View>(R.id.btnCheckUpdate).setOnClickListener { checkForUpdate() }
        showVersion()
    }

    private fun showVersion() {
        if (!::tvVersion.isInitialized) return
        val (name, code) = Updater.installed(this)
        tvVersion.text = "FastShare $name ($code)"
        findViewById<TextView>(R.id.tvAbout).text =
            "FastShare • no accounts, no internet, no ads\nPairing key ${appKey}"
    }

    // ----------------------------------------------------------------- updater

    private fun checkForUpdate() {
        val (current, currentCode) = Updater.installed(this)
        tvUpdateStatus.text = "Checking GitHub…"
        progressUpdate.visibility = View.GONE
        Updater.check(this) { info, error ->
            if (error != null || info == null) {
                tvUpdateStatus.text = "Could not check: ${error ?: "unknown error"}"
                return@check
            }
            val newer = (info.versionCode ?: 0) > currentCode || Updater.isNewer(info.versionName, current)
            if (!newer) {
                tvUpdateStatus.text = "You have the latest version (${info.versionName})."
                return@check
            }
            tvUpdateStatus.text = "Version ${info.versionName} is available."
            MaterialAlertDialogBuilder(this)
                .setTitle("Update to ${info.versionName}?")
                .setMessage(info.notes.ifBlank { "A newer FastShare is on GitHub." })
                .setPositiveButton("Download") { _, _ -> downloadUpdate(info) }
                .setNegativeButton("Later", null)
                .show()
        }
    }

    private fun downloadUpdate(info: UpdateInfo) {
        tvUpdateStatus.text = "Downloading ${info.versionName}… 0%"
        progressUpdate.visibility = View.VISIBLE
        progressUpdate.progress = 0
        Updater.download(this, info, { percent ->
            tvUpdateStatus.text = "Downloading ${info.versionName}… $percent%"
            progressUpdate.progress = percent
        }, { file, error ->
            progressUpdate.visibility = View.GONE
            if (file == null) {
                tvUpdateStatus.text = "Download failed: ${error ?: "unknown error"}"
                return@download
            }
            tvUpdateStatus.text = "Downloaded ${info.versionName}."
            if (!Updater.canInstall(this)) {
                tvUpdateStatus.text = "Allow FastShare to install apps, then check again."
                Updater.openInstallPermission(this)
                return@download
            }
            try {
                ApkInstaller.install(this, Uri.fromFile(file), false)
            } catch (e: Exception) {
                tvUpdateStatus.text = "Could not start the installer: ${e.message}"
            }
        })
    }
}
