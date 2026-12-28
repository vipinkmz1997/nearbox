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
import app.nearbox.core.DevType
import app.nearbox.core.Protocol
import java.net.Inet4Address
import java.net.NetworkInterface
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
        val dev: DevType = DevType.PC,
    )

    /** Parses `nearbox://pair?...` (from a PC's QR code) or a plain address like `192.168.1.23[:port]`. */
    fun parse(text: String): PairLink? {
        val t = text.trim()
        if (t.startsWith("nearbox://", ignoreCase = true)) {
            val u = Uri.parse(t)
            val ssid = u.getQueryParameter("s")?.takeIf { it.isNotEmpty() }
            // A phone hotspot code may have no address: the phone that joins uses the network's gateway.
            val host = u.getQueryParameter("h")?.takeIf { it.isNotBlank() } ?: if (ssid != null) "" else return null
            return PairLink(
                host = host,
                port = u.getQueryParameter("p")?.toIntOrNull() ?: Protocol.TCP_PORT,
                id = u.getQueryParameter("id")?.takeIf { it.length == 64 },
                name = u.getQueryParameter("n"),
                token = u.getQueryParameter("t"),
                ssid = ssid,
                password = u.getQueryParameter("k"),
                dev = DevType.parse(u.getQueryParameter("d")),
            )
        }
        val m = Regex("^(\\d{1,3}(?:\\.\\d{1,3}){3})(?::(\\d{1,5}))?$").find(t) ?: return null
        val parts = m.groupValues[1].split('.').map { it.toInt() }
        if (parts.any { it > 255 }) return null
        return PairLink(m.groupValues[1], m.groupValues[2].toIntOrNull() ?: Protocol.TCP_PORT, null, null, null, null, null)
    }

    private var joinCallback: ConnectivityManager.NetworkCallback? = null

    /** `nearbox://pair` link for this phone, so another phone can scan it. Adds the hotspot when given. */
    fun phoneLink(host: String?, port: Int, id: String, name: String, token: String, hotspot: PhoneHotspot? = null): String {
        fun enc(v: String) = Uri.encode(v)
        val b = StringBuilder("nearbox://pair?v=1")
        if (!host.isNullOrEmpty()) b.append("&h=").append(enc(host))
        b.append("&p=").append(port).append("&id=").append(id).append("&n=").append(enc(name)).append("&t=").append(token).append("&d=android")
        if (hotspot != null) b.append("&s=").append(enc(hotspot.ssid)).append("&k=").append(enc(hotspot.password))
        return b.toString()
    }

    /**
     * This phone's address on the hotspot it hosts. Android doesn't say which interface that is,
     * so this prefers hotspot-style interface names and otherwise any address that isn't [stationIp].
     */
    fun hotspotIp(stationIp: String?): String? = runCatching {
        val all = NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { i -> i.inetAddresses.toList().filterIsInstance<Inet4Address>().filter { it.isSiteLocalAddress }.map { i.name to (it.hostAddress ?: "") } }
            .filter { it.second.isNotEmpty() && it.second != stationIp }
        val ap = Regex("^(swlan|ap|softap|wlan[1-9]|wigig)", RegexOption.IGNORE_CASE)
        (all.firstOrNull { ap.containsMatchIn(it.first) } ?: all.firstOrNull { !it.first.startsWith("rmnet") && !it.first.startsWith("ccmni") })?.second
    }.getOrNull()

    /**
     * Joins another device's own network (no internet) and routes this app's traffic over it.
     * Android shows a one-time system prompt to allow it. [onResult] gets the network's gateway
     * address (the device that hosts it), or null when joining failed.
     */
    fun joinWifi(ctx: Context, ssid: String, password: String, onResult: (Boolean) -> Unit) = joinWifiGateway(ctx, ssid, password) { ok, _ -> onResult(ok) }

    fun joinWifiGateway(ctx: Context, ssid: String, password: String, onResult: (Boolean, String?) -> Unit) {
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
                val lp = runCatching { cm.getLinkProperties(network) }.getOrNull()
                val gw = lp?.let { p ->
                    (if (Build.VERSION.SDK_INT >= 30) p.dhcpServerAddress?.hostAddress else null)
                        ?: p.routes.firstOrNull { it.hasGateway() && it.gateway is Inet4Address }?.gateway?.hostAddress
                }
                main.post { onResult(true, gw) }
            }
            override fun onUnavailable() { main.post { onResult(false, null) } }
            override fun onLost(network: Network) { cm.bindProcessToNetwork(null) }
        }
        joinCallback = cb
        runCatching { cm.requestNetwork(req, cb, 60_000) }.onFailure { main.post { onResult(false, null) } }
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

    /** True if a connection to [host]:[port] opens within [timeoutMs]. Call off the main thread. */
    fun reachable(host: String, port: Int, timeoutMs: Int = 3000): Boolean = runCatching {
        java.net.Socket().use { it.connect(java.net.InetSocketAddress(host, port), timeoutMs) }
        true
    }.getOrDefault(false)

    /** What to do when a scanned code points at a device this phone can't reach. */
    fun unreachableAdvice(who: String, host: String): String =
        "Can't reach $who at $host. The two devices are probably on different networks. " +
            "Put both on the same Wi-Fi, or on $who tap Connect directly, then Start a hotspot here, and scan that code instead."

    fun qrBitmap(text: String, size: Int = 640): Bitmap {
        val m = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, mapOf(EncodeHintType.MARGIN to 1))
        val px = IntArray(size * size)
        for (y in 0 until size) for (x in 0 until size) px[y * size + x] = if (m[x, y]) 0xFF0B1220.toInt() else 0xFFFFFFFF.toInt()
        return Bitmap.createBitmap(px, size, size, Bitmap.Config.ARGB_8888)
    }
}
