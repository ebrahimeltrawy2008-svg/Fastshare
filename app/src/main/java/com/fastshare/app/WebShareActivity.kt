package com.fastshare.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import java.util.Locale

/** Screen that starts / stops the web server and shows the address, QR code and PIN. */
class WebShareActivity : AppCompatActivity() {

    private val prefs by lazy { getSharedPreferences("fastshare", MODE_PRIVATE) }
    private val handler = Handler(Looper.getMainLooper())
    private var treeUri: Uri? = null

    private lateinit var tvFolder: TextView
    private lateinit var swUpload: MaterialSwitch
    private lateinit var btnToggle: MaterialButton
    private lateinit var cardRunning: View
    private lateinit var ivQr: ImageView
    private lateinit var tvUrl: TextView
    private lateinit var tvOther: TextView
    private lateinit var tvPin: TextView
    private lateinit var tvStats: TextView

    private val ticker = object : Runnable {
        override fun run() {
            refreshStats()
            handler.postDelayed(this, 1500)
        }
    }

    private val pickFolder =
        registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Exception) {
                }
                prefs.edit().putString("webTree", uri.toString()).apply()
                treeUri = uri
                refreshFolder()
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_webshare)

        val root = findViewById<View>(R.id.root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        tvFolder = findViewById(R.id.tvFolder)
        swUpload = findViewById(R.id.swUpload)
        btnToggle = findViewById(R.id.btnToggle)
        cardRunning = findViewById(R.id.cardRunning)
        ivQr = findViewById(R.id.ivQr)
        tvUrl = findViewById(R.id.tvUrl)
        tvOther = findViewById(R.id.tvOther)
        tvPin = findViewById(R.id.tvPin)
        tvStats = findViewById(R.id.tvStats)

        treeUri = prefs.getString("webTree", null)?.let { Uri.parse(it) }
        swUpload.isChecked = prefs.getBoolean("webUpload", true)
        swUpload.setOnCheckedChangeListener { _, checked ->
            prefs.edit().putBoolean("webUpload", checked).apply()
        }

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
        findViewById<View>(R.id.btnFolder).setOnClickListener { pickFolder.launch(null) }
        findViewById<View>(R.id.btnNoFolder).setOnClickListener {
            prefs.edit().remove("webTree").apply()
            treeUri = null
            refreshFolder()
        }
        btnToggle.setOnClickListener {
            if (WebShareService.server?.running == true) stopSharing() else startSharing()
        }
        findViewById<View>(R.id.btnCopy).setOnClickListener {
            val s = WebShareService.server ?: return@setOnClickListener
            val text = shareText(s)
            getSystemService(ClipboardManager::class.java)
                ?.setPrimaryClip(ClipData.newPlainText("FastShare", text))
            toast("Copied")
        }
        findViewById<View>(R.id.btnShareLink).setOnClickListener {
            val s = WebShareService.server ?: return@setOnClickListener
            startActivity(
                Intent.createChooser(
                    Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, shareText(s)),
                    "Share address"
                )
            )
        }
        findViewById<View>(R.id.btnSignOut).setOnClickListener {
            WebShareService.server?.signOutAll()
            toast("All devices signed out")
            refreshStats()
        }

        refreshFolder()
    }

    override fun onResume() {
        super.onResume()
        if (WebShareService.server?.running == true) showRunning() else showStopped()
        handler.post(ticker)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(ticker)
    }

    // ---------------------------------------------------------------- start / stop

    private fun startSharing() {
        val uploads = swUpload.isChecked
        if (treeUri == null && !uploads) {
            toast("Choose a folder to share, or allow uploads.")
            return
        }
        if (localIps().isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("No network found")
                .setMessage("Connect this phone to Wi-Fi, or turn on its hotspot and connect the other device to it, then try again.")
                .setPositiveButton("OK", null)
                .show()
            return
        }
        btnToggle.isEnabled = false
        val pin = String.format(Locale.US, "%06d", SecureRandom().nextInt(1_000_000))
        val server = WebServer(applicationContext, treeUri, pin, uploads)
        Thread {
            try {
                server.start()
                runOnUiThread {
                    WebShareService.server = server
                    try {
                        ContextCompat.startForegroundService(this, Intent(this, WebShareService::class.java))
                    } catch (_: Exception) {
                        // The server still works while this screen is open.
                    }
                    btnToggle.isEnabled = true
                    showRunning()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    btnToggle.isEnabled = true
                    toast("Could not start: ${e.message}")
                }
            }
        }.start()
    }

    private fun stopSharing() {
        WebShareService.server?.stop()
        WebShareService.server = null
        try {
            stopService(Intent(this, WebShareService::class.java))
        } catch (_: Exception) {
        }
        showStopped()
    }

    // -------------------------------------------------------------------------- UI

    private fun showStopped() {
        cardRunning.visibility = View.GONE
        btnToggle.text = "Start sharing"
        btnToggle.isEnabled = true
    }

    private fun showRunning() {
        val s = WebShareService.server ?: return showStopped()
        btnToggle.text = "Stop sharing"
        cardRunning.visibility = View.VISIBLE
        tvPin.text = s.pin

        val urls = localIps().map { "http://$it:${s.port}" }
        if (urls.isEmpty()) {
            tvUrl.text = "No Wi-Fi or hotspot address found"
            tvOther.text = ""
            ivQr.visibility = View.GONE
        } else {
            tvUrl.text = urls[0]
            tvOther.text = if (urls.size > 1) "Other addresses: " + urls.drop(1).joinToString("  ") else ""
            // The PIN rides in the part after "#", which a browser never sends over the network.
            val bmp = qr(urls[0] + "/#pin=" + s.pin, 720)
            ivQr.setImageBitmap(bmp)
            ivQr.visibility = if (bmp != null) View.VISIBLE else View.GONE
        }
        refreshStats()
    }

    private fun refreshStats() {
        val s = WebShareService.server
        if (s == null || !s.running) {
            if (cardRunning.visibility == View.VISIBLE) {
                showStopped()
                toast("Web share stopped")
            }
            return
        }
        tvStats.text = "Signed in: ${s.signedIn}  •  Sent ${fmt(s.sentBytes.get())}  •  Received ${fmt(s.receivedBytes.get())}"
    }

    private fun refreshFolder() {
        val t = treeUri
        tvFolder.text = if (t == null) {
            "None chosen. Browsing is off; the browser can only upload files to this phone."
        } else {
            val id = Uri.decode(t.lastPathSegment ?: "")
            id.replaceFirst("primary:", "Internal storage/").replace(':', '/')
        }
    }

    private fun shareText(s: WebServer): String {
        val url = localIps().firstOrNull()?.let { "http://$it:${s.port}" } ?: "(no network)"
        return "Open $url in a browser and enter PIN ${s.pin}"
    }

    // --------------------------------------------------------------------- helpers

    /** This phone's IPv4 addresses on Wi-Fi / hotspot, best first (mobile data and VPNs are skipped). */
    private fun localIps(): List<String> {
        val found = ArrayList<Pair<Int, String>>()
        try {
            val all = NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
            for (ni in all) {
                if (!ni.isUp || ni.isLoopback) continue
                val name = ni.name.lowercase(Locale.US)
                if (name.startsWith("rmnet") || name.startsWith("ccmni") || name.startsWith("tun") ||
                    name.startsWith("dummy") || name.startsWith("v4-") || name.startsWith("ppp")
                ) continue
                for (addr in ni.inetAddresses.toList()) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress && addr.isSiteLocalAddress) {
                        val host = addr.hostAddress ?: continue
                        val rank = when {
                            name.startsWith("wlan") -> 0
                            name.startsWith("ap") || name.startsWith("swlan") -> 1
                            else -> 2
                        }
                        found.add(rank to host)
                    }
                }
            }
        } catch (_: Exception) {
        }
        return found.sortedBy { it.first }.map { it.second }.distinct()
    }

    /** Black-on-white QR code (always light, so every scanner can read it, even in dark mode). */
    private fun qr(text: String, size: Int): Bitmap? {
        return try {
            val hints = mapOf<EncodeHintType, Any>(EncodeHintType.MARGIN to 1)
            val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints)
            val pixels = IntArray(size * size)
            for (y in 0 until size) {
                for (x in 0 until size) {
                    pixels[y * size + x] = if (m.get(x, y)) Color.BLACK else Color.WHITE
                }
            }
            Bitmap.createBitmap(pixels, size, size, Bitmap.Config.ARGB_8888)
        } catch (_: Exception) {
            null
        }
    }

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

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
