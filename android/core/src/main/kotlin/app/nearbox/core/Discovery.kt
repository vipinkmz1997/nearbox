package app.nearbox.core

import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

data class Peer(val id: String, val name: String, val dev: DevType, val ip: String, val port: Int, val room: RoomAd? = null, val gesture: Boolean = false)

/**
 * UDP discovery (protocol section 3). On Android the app must hold a
 * WifiManager.MulticastLock while this runs, or multicast is silently dropped.
 */
class Discovery(
    private val myId: String,
    private val local: LocalInfo,
    /** Current TCP receive port, 0 when not receiving. */
    private val port: () -> Int,
    private val onPeers: (List<Peer>) -> Unit,
    private val udpPort: Int = Protocol.UDP_PORT,
) {
    private var sock: MulticastSocket? = null
    @Volatile private var running = false
    private val peers = ConcurrentHashMap<String, Pair<Peer, Long>>()
    private var lastSent: List<Peer> = emptyList()
    private val group = InetAddress.getByName(Protocol.MULTICAST)

    fun start() {
        if (running) return
        val s = MulticastSocket(null)
        s.reuseAddress = true
        s.broadcast = true
        s.bind(InetSocketAddress(udpPort))
        runCatching { s.timeToLive = 1 }
        sock = s
        running = true
        join(s)
        Thread({ receiveLoop(s) }, "nearbox-disc-rx").apply { isDaemon = true; start() }
        Thread({ sendLoop(s) }, "nearbox-disc-tx").apply { isDaemon = true; start() }
    }

    fun stop() {
        running = false
        closeQuietly(sock)
        sock = null
        peers.clear()
        publish()
    }

    /** Sends our announce straight to [ip] (from a QR code or a typed address). */
    fun announceTo(ip: String) {
        val s = sock ?: return
        Thread {
            runCatching {
                val b = packet(true)
                s.send(DatagramPacket(b, b.size, InetAddress.getByName(ip), udpPort))
            }
        }.start()
    }

    private fun ipv4Interfaces(): List<Pair<NetworkInterface, List<java.net.InterfaceAddress>>> =
        runCatching {
            NetworkInterface.getNetworkInterfaces().toList()
                .filter { it.isUp && !it.isLoopback }
                .map { it to it.interfaceAddresses.filter { a -> a.address is Inet4Address } }
                .filter { it.second.isNotEmpty() }
        }.getOrElse { emptyList() }

    private fun join(s: MulticastSocket) {
        for ((nif, _) in ipv4Interfaces()) {
            if (!runCatching { nif.supportsMulticast() }.getOrDefault(false)) continue
            runCatching { s.joinGroup(InetSocketAddress(group, 0), nif) }
        }
    }

    private fun packet(q: Boolean): ByteArray {
        val m = linkedMapOf<String, Any?>("nb" to 1L, "t" to "announce", "id" to myId, "name" to local.name, "dev" to local.dev.wire,
            "port" to port().toLong(), "q" to q)
        local.room?.let { r -> m["room"] = mapOf("n" to r.name.take(40), "p" to r.port.toLong(), "t" to r.token, "c" to r.count) }
        if (local.gesture) m["g"] = true
        return Json.write(m).toByteArray(Charsets.UTF_8)
    }

    private fun sendLoop(s: MulticastSocket) {
        var first = true
        var tick = 0
        while (running) {
            val b = packet(first)
            first = false
            val targets = ArrayList<InetAddress>()
            targets.add(group)
            targets.add(InetAddress.getByName("255.255.255.255"))
            for ((_, addrs) in ipv4Interfaces()) addrs.mapNotNull { it.broadcast }.forEach { targets.add(it) }
            for (t in targets) runCatching { s.send(DatagramPacket(b, b.size, t, udpPort)) }
            val now = System.currentTimeMillis()
            peers.entries.removeIf { now - it.value.second > 7_000 }
            publish()
            if (++tick % 5 == 0) join(s) // interfaces come and go (hotspots)
            try { Thread.sleep(2_000) } catch (_: InterruptedException) { return }
        }
    }

    private fun receiveLoop(s: MulticastSocket) {
        val buf = ByteArray(2048)
        while (running) {
            val p = DatagramPacket(buf, buf.size)
            try { s.receive(p) } catch (e: Exception) { if (!running) return else continue }
            val from = p.address as? Inet4Address ?: continue
            val m = runCatching { Json.parseObject(String(p.data, p.offset, p.length, Charsets.UTF_8)) }.getOrNull() ?: continue
            if (m.long("nb") != 1L || m.str("t") != "announce") continue
            val id = m.str("id") ?: continue
            if (id == myId || id.length != 64) continue
            if (m["q"] == true) runCatching {
                val b = packet(false)
                s.send(DatagramPacket(b, b.size, from, udpPort))
            }
            val name = (m.str("name") ?: "").filter { !it.isISOControl() }.take(64)
            @Suppress("UNCHECKED_CAST") val rm = m["room"] as? Map<String, Any?>
            val room = rm?.let { r ->
                val t = r.str("t") ?: ""
                val p = (r.long("p") ?: 0L).toInt()
                if (p in 1..65535 && t.length == 32 && t.all { Character.digit(it, 16) >= 0 })
                    RoomAd((r.str("n") ?: "").filter { !it.isISOControl() }.take(60), p, t, r.long("c") ?: 0L) else null
            }
            val peer = Peer(id, name, DevType.parse(m.str("dev")), from.hostAddress, (m.long("port") ?: 0L).toInt(), room, m["g"] == true)
            peers[id] = peer to System.currentTimeMillis()
            publish()
        }
    }

    @Synchronized
    private fun publish() {
        val list = peers.values.map { it.first }.sortedWith(compareBy({ it.name }, { it.id }))
        if (list != lastSent) {
            lastSent = list
            runCatching { onPeers(list) }
        }
    }
}
