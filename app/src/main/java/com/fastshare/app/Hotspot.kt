package com.fastshare.app

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * The hotspot the sender creates for the transfer, using Android's Local Only Hotspot API.
 *
 * The name and password are chosen by Android, not by the app (a normal app cannot set them; the
 * system ignores an app-supplied configuration). That is fine here: the QR code carries them, so
 * nobody types anything, and the app's own pairing key - the part the user cares about - never changes.
 */
class Hotspot(private val ctx: Context) {

    interface Callback {
        fun onReady(ssid: String, pass: String)
        fun onFailed(reason: String)
    }

    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private val handler = Handler(Looper.getMainLooper())

    @Volatile
    var running = false
        private set

    @Suppress("DEPRECATION")
    fun start(cb: Callback) {
        if (running) {
            cb.onFailed("The hotspot is already on")
            return
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            cb.onFailed("This Android version cannot create a hotspot from an app (Android 8 or newer is needed).")
            return
        }
        val wm = ctx.applicationContext.getSystemService(WifiManager::class.java)
        if (wm == null) {
            cb.onFailed("Wi-Fi is not available on this device")
            return
        }
        try {
            wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                    reservation = res
                    running = true
                    val creds = credentials(res)
                    handler.post {
                        if (creds == null) {
                            stop()
                            cb.onFailed("The hotspot started but Android did not report its name and password.")
                        } else {
                            cb.onReady(creds.first, creds.second)
                        }
                    }
                }

                override fun onStopped() {
                    running = false
                    reservation = null
                }

                override fun onFailed(reason: Int) {
                    running = false
                    reservation = null
                    handler.post { cb.onFailed(describe(reason)) }
                }
            }, handler)
        } catch (e: SecurityException) {
            cb.onFailed("Android refused to start the hotspot. Allow Location for FastShare and turn Wi-Fi on.")
        } catch (e: Exception) {
            cb.onFailed(e.message ?: "Could not start the hotspot")
        }
    }

    fun stop() {
        try {
            reservation?.close()
        } catch (_: Exception) {
        }
        reservation = null
        running = false
    }

    @Suppress("DEPRECATION")
    private fun credentials(res: WifiManager.LocalOnlyHotspotReservation): Pair<String, String>? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val cfg = res.softApConfiguration
            val ssid = cfg?.ssid
            if (!ssid.isNullOrBlank()) return unquote(ssid) to (cfg?.passphrase ?: "")
        }
        val legacy = res.wifiConfiguration ?: return null
        val ssid = legacy.SSID ?: return null
        return unquote(ssid) to (legacy.preSharedKey ?: "")
    }

    private fun unquote(s: String): String = s.trim().removeSurrounding("\"")

    private fun describe(reason: Int): String = when (reason) {
        WifiManager.LocalOnlyHotspotCallback.ERROR_NO_CHANNEL -> "No free Wi-Fi channel right now. Try again."
        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE ->
            "The phone is in a mode that blocks a hotspot (Airplane mode or a USB tether?)."
        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED ->
            "Android does not allow a hotspot right now (device policy)."
        else -> "Could not start the hotspot (code $reason)."
    }
}

/**
 * The receiving side: joins the sender's hotspot and hands back the network plus the sender's
 * address, which is the hotspot's gateway.
 */
class WifiJoiner(private val ctx: Context) {

    interface Callback {
        fun onJoined(network: Network?, gateway: String)
        fun onFailed(reason: String)
    }

    private val cm by lazy { ctx.applicationContext.getSystemService(ConnectivityManager::class.java) }
    private var pending: ConnectivityManager.NetworkCallback? = null

    fun join(ssid: String, pass: String, cb: Callback) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            // Before Android 10 the app cannot join a network by itself: the user joins it in Settings
            // and we only need the gateway of the network the phone is on.
            val gateway = gatewayOf(cm?.activeNetwork)
            if (gateway != null) cb.onJoined(null, gateway)
            else cb.onFailed("Join the FastShare hotspot in Wi-Fi settings, then tap again.")
            return
        }
        release()
        val spec = try {
            WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(pass).build()
        } catch (e: Exception) {
            cb.onFailed("The QR code's Wi-Fi details are not valid")
            return
        }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        var answered = false
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                if (answered) return
                val gateway = gatewayOf(network)
                if (gateway == null) {
                    answered = true
                    cb.onFailed("Joined the hotspot but could not find the other phone's address")
                    return
                }
                answered = true
                cb.onJoined(network, gateway)
            }

            override fun onUnavailable() {
                if (answered) return
                answered = true
                cb.onFailed("Could not join the hotspot. Keep both phones close and try again.")
            }

            override fun onLost(network: Network) {
                if (!answered) {
                    answered = true
                    cb.onFailed("The hotspot connection was lost")
                }
            }
        }
        pending = callback
        try {
            cm?.requestNetwork(request, callback, 60_000)
        } catch (e: SecurityException) {
            cb.onFailed("Android blocked the connection because a permission is missing. Update FastShare and try again.")
        } catch (e: Exception) {
            cb.onFailed(e.message ?: "Could not join the hotspot")
        }
    }

    fun release() {
        try {
            pending?.let { cm?.unregisterNetworkCallback(it) }
        } catch (_: Exception) {
        }
        pending = null
    }

    /** The hotspot's own address is the gateway of the network we just joined. */
    private fun gatewayOf(network: Network?): String? {
        val cm = this.cm ?: return null
        val net = network ?: cm.activeNetwork ?: return null
        val lp: LinkProperties = cm.getLinkProperties(net) ?: return null
        lp.routes?.firstOrNull { it.isDefaultRoute && it.gateway != null }?.gateway?.let { return it.hostAddress }
        lp.routes?.firstOrNull { it.gateway != null }?.gateway?.let { return it.hostAddress }
        lp.dhcpServerAddress?.let { return it.hostAddress }
        return null
    }
}
