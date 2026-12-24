package app.nearbox

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.nearbox.core.Protocol
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter

/** "Connect directly": pairing links, joining the PC's network, and the phone's own hotspot. */
object Direct {
    data class PairLink(
        val host: String,
        val port: Int,
        val id: String?,
        val name: String?,
        val token: String?,
        val ssid: String?,
        val password: String?,
    )

    /** Parses `nearbox://pair?...` (from a PC's QR code) or a plain address like `192.168.1.23[:port]`. */
    fun parse(text: String): PairLink? {
        val t = text.trim()
        if (t.startsWith("nearbox://", ignoreCase = true)) {
            val u = Uri.parse(t)
            val host = u.getQueryParameter("h")?.takeIf { it.isNotBlank() } ?: return null
            return PairLink(
                host = host,
                port = u.getQueryParameter("p")?.toIntOrNull() ?: Protocol.TCP_PORT,
                id = u.getQueryParameter("id")?.takeIf { it.length == 64 },
                name = u.getQueryParameter("n"),
                token = u.getQueryParameter("t"),
                ssid = u.getQueryParameter("s"),
                password = u.getQueryParameter("k"),
            )
        }
        val m = Regex("^(\\d{1,3}(?:\\.\\d{1,3}){3})(?::(\\d{1,5}))?$").find(t) ?: return null
        val parts = m.groupValues[1].split('.').map { it.toInt() }
        if (parts.any { it > 255 }) return null
        return PairLink(m.groupValues[1], m.groupValues[2].toIntOrNull() ?: Protocol.TCP_PORT, null, null, null, null, null)
    }

    private var joinCallback: ConnectivityManager.NetworkCallback? = null

    /**
     * Joins the PC's own network (no internet) and routes this app's traffic over it.
     * Android shows a one-time system prompt to allow it.
     */
    fun joinWifi(ctx: Context, ssid: String, password: String, onResult: (Boolean) -> Unit) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        leaveWifi(ctx)
        val spec = WifiNetworkSpecifier.Builder().setSsid(ssid).setWpa2Passphrase(password).build()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val main = Handler(Looper.getMainLooper())
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                cm.bindProcessToNetwork(network)
                main.post { onResult(true) }
            }
            override fun onUnavailable() { main.post { onResult(false) } }
            override fun onLost(network: Network) { cm.bindProcessToNetwork(null) }
        }
        joinCallback = cb
        runCatching { cm.requestNetwork(req, cb, 60_000) }.onFailure { main.post { onResult(false) } }
    }

    fun leaveWifi(ctx: Context) {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        joinCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        joinCallback = null
        cm.bindProcessToNetwork(null)
    }

    val joined: Boolean get() = joinCallback != null

    /** The phone's own local-only hotspot (random name and password, no internet). */
    class PhoneHotspot(val ssid: String, val password: String, private val reservation: WifiManager.LocalOnlyHotspotReservation) {
        fun stop() = runCatching { reservation.close() }
        /** Standard Wi-Fi QR code: Windows' Camera app and phones can join by scanning it. */
        val wifiQr: String get() = "WIFI:T:WPA;S:${esc(ssid)};P:${esc(password)};;"
        private fun esc(s: String) = s.replace("\\", "\\\\").replace(";", "\\;").replace(",", "\\,").replace(":", "\\:").replace("\"", "\\\"")
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    fun startHotspot(ctx: Context, onResult: (PhoneHotspot?, String?) -> Unit) {
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val main = Handler(Looper.getMainLooper())
        try {
            wm.startLocalOnlyHotspot(object : WifiManager.LocalOnlyHotspotCallback() {
                override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                    var ssid: String? = null
                    var pass: String? = null
                    if (Build.VERSION.SDK_INT >= 30) {
                        val c = reservation.softApConfiguration
                        ssid = c.ssid
                        pass = c.passphrase
                    } else {
                        val c = reservation.wifiConfiguration
                        ssid = c?.SSID
                        pass = c?.preSharedKey
                    }
                    if (ssid == null || pass == null) {
                        reservation.close()
                        onResult(null, "The hotspot started without a name or password.")
                    } else onResult(PhoneHotspot(ssid.trim('"'), pass.trim('"'), reservation), null)
                }
                override fun onFailed(reason: Int) {
                    onResult(null, when (reason) {
                        WifiManager.LocalOnlyHotspotCallback.ERROR_TETHERING_DISALLOWED -> "Hotspots are blocked on this phone."
                        WifiManager.LocalOnlyHotspotCallback.ERROR_INCOMPATIBLE_MODE -> "Turn off the phone's regular hotspot first."
                        else -> "The phone couldn't start a hotspot (error $reason). Make sure Wi-Fi and Location are on."
                    })
                }
                override fun onStopped() {}
            }, main)
        } catch (e: SecurityException) {
            onResult(null, "Nearbox needs the Nearby devices (or Location) permission for the hotspot.")
        } catch (e: Exception) {
            onResult(null, e.message ?: "The phone couldn't start a hotspot.")
        }
    }

    fun qrBitmap(text: String, size: Int = 640): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
        val px = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) px[y * size + x] = if (m[x, y]) 0xFF0B1220.toInt() else 0xFFFFFFFF.toInt()
        return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    }
}
