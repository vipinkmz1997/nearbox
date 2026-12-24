package app.nearbox

import android.content.Context
import android.net.Uri
import android.net.wifi.WifiManager
import app.nearbox.core.Controls
import app.nearbox.core.Crypto
import app.nearbox.core.DevType
import app.nearbox.core.Direction
import app.nearbox.core.Discovery
import app.nearbox.core.EngineListener
import app.nearbox.core.Identity
import app.nearbox.core.IncomingOffer
import app.nearbox.core.LocalInfo
import app.nearbox.core.Outcome
import app.nearbox.core.Peer
import app.nearbox.core.PeerInfo
import app.nearbox.core.Progress
import app.nearbox.core.Protocol
import app.nearbox.core.Receiver
import app.nearbox.core.SendRequest
import app.nearbox.core.Sender
import app.nearbox.core.TransferReport
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

data class Device(
    val id: String,
    val name: String,
    val dev: DevType,
    val ip: String,
    val port: Int,
    val trusted: Boolean,
    val manual: Boolean,
    /** QR token, when this device was added by scanning its code. */
    val token: String? = null,
) {
    val receiving: Boolean get() = port > 0
}

data class TransferUi(
    val id: String,
    val send: Boolean,
    val peerId: String,
    val peerName: String,
    val peerDev: DevType,
    /** connecting | waiting | transferring */
    val status: String,
    val sas: String? = null,
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    val filesDone: Int = 0,
    val filesTotal: Int = 0,
    val currentFile: String = "",
    val speedBps: Double = 0.0,
)

data class OfferUi(
    val id: String,
    val peer: PeerInfo,
    val sas: String,
    val trusted: Boolean,
    val qrVerified: Boolean,
    val files: Int,
    val bytes: Long,
    val haveBytes: Long,
    val sample: List<String>,
)

/** Everything the app does, independent of screens. One instance per process. */
class Engine(private val ctx: Context) : EngineListener {
    val identity: Identity = Identity.loadOrCreate(File(ctx.filesDir, "identity"))
    val prefs = Prefs(ctx)
    val local = LocalInfo(prefs.settings.value.name, DevType.ANDROID, Crypto.randomHex(16))
    val controls = Controls()
    private val io = Executors.newCachedThreadPool { r -> Thread(r, "nearbox-io").apply { isDaemon = true } }

    private val discovered = MutableStateFlow<List<Peer>>(emptyList())
    private val manual = MutableStateFlow<Map<String, Device>>(emptyMap())
    private val _devices = MutableStateFlow<List<Device>>(emptyList())
    val devices: StateFlow<List<Device>> = _devices
    private val _offers = MutableStateFlow<List<OfferUi>>(emptyList())
    val offers: StateFlow<List<OfferUi>> = _offers
    private val _transfers = MutableStateFlow<Map<String, TransferUi>>(emptyMap())
    val transfers: StateFlow<Map<String, TransferUi>> = _transfers
    private val _receiving = MutableStateFlow(false)
    val receiving: StateFlow<Boolean> = _receiving
    /** Background receiving is on until this time (ms), 0 = off. */
    private val _backgroundUntil = MutableStateFlow(0L)
    val backgroundUntil: StateFlow<Long> = _backgroundUntil
    /** Short messages for the UI (toasts). */
    val messages = MutableSharedFlow<String>(extraBufferCapacity = 16)

    private val responders = ConcurrentHashMap<String, (Boolean) -> Unit>()
    private val approved = ConcurrentHashMap.newKeySet<String>()
    private val sendMeta = ConcurrentHashMap<String, Triple<List<PickedItem>, String, Int>>()
    private var receiver: Receiver? = null
    private var discovery: Discovery? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var uiVisible = 0

    init {
        prefs.settings.value.let { local.name = it.name }
    }

    // ---------------- lifecycle ----------------

    @Synchronized fun onUiStart() { uiVisible++; refreshServices() }
    @Synchronized fun onUiStop() { uiVisible = maxOf(0, uiVisible - 1); refreshServices() }

    val activeTransfers: Int get() = _transfers.value.size

    /** Starts or stops the receiver and discovery according to what is needed right now. */
    @Synchronized
    fun refreshServices() {
        val now = System.currentTimeMillis()
        if (_backgroundUntil.value in 1 until now) _backgroundUntil.value = 0
        val wanted = uiVisible > 0 || _backgroundUntil.value > now || activeTransfers > 0
        val mode = prefs.settings.value.receiveMode
        val receive = wanted && mode != "off"
        if (receive && receiver == null) {
            val r = Receiver(identity, local, { MediaStoreReceiveStore(ctx) }, this, controls)
            runCatching { r.start(Protocol.TCP_PORT) }.onSuccess { receiver = r }.onFailure { messages.tryEmit("Can't receive files: ${it.message}") }
        } else if (!receive && receiver != null && activeTransfers == 0) {
            receiver?.stop(); receiver = null
        }
        _receiving.value = receiver != null
        val discover = uiVisible > 0 || _backgroundUntil.value > now
        if (discover && discovery == null) {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            multicastLock = wm.createMulticastLock("nearbox").apply { setReferenceCounted(false); acquire() }
            val d = Discovery(identity.deviceId, local, { receiver?.port ?: 0 }, { list -> discovered.value = list; rebuildDevices() })
            runCatching { d.start() }.onSuccess { discovery = d }
        } else if (!discover && discovery != null) {
            discovery?.stop(); discovery = null
            multicastLock?.let { if (it.isHeld) it.release() }
            multicastLock = null
            discovered.value = emptyList()
            rebuildDevices()
        }
        TransferService.sync(ctx)
    }

    /** Restart networking after the phone joins or leaves a direct network. */
    @Synchronized
    fun restartNetworking() {
        receiver?.stop(); receiver = null
        discovery?.stop(); discovery = null
        refreshServices()
    }

    fun setBackgroundReceive(on: Boolean) {
        _backgroundUntil.value = if (on) System.currentTimeMillis() + 10 * 60_000L else 0L
        refreshServices()
    }

    fun needsService(): Boolean = activeTransfers > 0 || _backgroundUntil.value > System.currentTimeMillis()

    // ---------------- devices ----------------

    private fun rebuildDevices() {
        val trusted = prefs.settings.value.trusted.associateBy { it.id }
        val list = ArrayList<Device>()
        val seen = HashSet<String>()
        for (p in discovered.value) {
            seen.add(p.id)
            list.add(Device(p.id, p.name, p.dev, p.ip, p.port, p.id in trusted, false, manual.value[p.id]?.token))
            trusted[p.id]?.let { t -> if (t.name != p.name) prefs.update { s -> s.copy(trusted = s.trusted.map { if (it.id == p.id) it.copy(name = p.name) else it }) } }
        }
        for (m in manual.value.values) if (m.id !in seen) list.add(m.copy(trusted = m.id in trusted))
        list.sortWith(compareBy<Device>({ !it.trusted }, { it.name.lowercase() }))
        _devices.value = list
    }

    /** Adds a device from a QR link or a typed address and pokes it. */
    fun addManual(link: Direct.PairLink) {
        val id = link.id ?: ("manual-" + link.host)
        manual.update { it + (id to Device(id, link.name ?: link.host, DevType.PC, link.host, link.port, false, true, link.token)) }
        discovery?.announceTo(link.host)
        rebuildDevices()
    }

    fun myAddresses(): List<String> = runCatching {
        NetworkInterface.getNetworkInterfaces().toList().filter { it.isUp && !it.isLoopback }
            .flatMap { it.inetAddresses.toList() }.filterIsInstance<Inet4Address>().map { it.hostAddress ?: "" }.filter { it.isNotEmpty() }
    }.getOrElse { emptyList() }

    // ---------------- settings ----------------

    fun setName(name: String) {
        val n = name.trim().filter { !it.isISOControl() }.take(40)
        if (n.isEmpty()) return
        prefs.update { it.copy(name = n) }
        local.name = n
    }

    fun setReceiveMode(mode: String) { prefs.update { it.copy(receiveMode = mode) }; refreshServices() }
    fun setTheme(theme: String) = prefs.update { it.copy(theme = theme) }
    fun forget(id: String) { prefs.update { s -> s.copy(trusted = s.trusted.filter { it.id != id }) }; rebuildDevices() }

    // ---------------- sending ----------------

    /** Resolves picked documents and folders into files (runs off the main thread). */
    fun prepare(uris: List<Uri>, trees: List<Uri>, done: (List<PickedItem>, List<String>) -> Unit) {
        io.execute {
            val items = ArrayList<PickedItem>()
            val dirs = ArrayList<String>()
            uris.forEach { u -> Picks.describe(ctx, u)?.let { items.add(it) } }
            trees.forEach { t -> runCatching { Picks.walkTree(ctx, t) }.getOrNull()?.let { (f, d) -> items.addAll(f); dirs.addAll(d) } }
            done(items, dirs)
        }
    }

    fun send(device: Device, items: List<PickedItem>, emptyDirs: List<String> = emptyList(), transferId: String = Crypto.randomHex(16)) {
        if (!device.receiving) { messages.tryEmit("${device.name} isn't receiving files right now."); return }
        if (items.isEmpty() && emptyDirs.isEmpty()) { messages.tryEmit("Nothing to send."); return }
        sendTo(device.ip, device.port, if (device.manual && device.id.startsWith("manual-")) null else device.id, device.token, device.name, device.dev, items, emptyDirs, transferId)
    }

    private fun sendTo(host: String, port: Int, expectedId: String?, token: String?, name: String, dev: DevType, items: List<PickedItem>, emptyDirs: List<String>, transferId: String) {
        _transfers.update { it + (transferId to TransferUi(transferId, true, expectedId ?: "", name, dev, "connecting", bytesTotal = items.sumOf { i -> i.size }, filesTotal = items.size)) }
        sendMeta[transferId] = Triple(items, host, port)
        val control = controls.register(transferId)
        refreshServices()
        io.execute {
            val sources = items.map { UriSource(ctx, it) }
            val report = Sender(identity, local).send(SendRequest(host, port, transferId, sources, emptyDirs, expectedId, token), this, control)
            controls.remove(transferId)
            onFinished(report)
        }
    }

    fun resume(h: HistoryItem) {
        val dev = _devices.value.firstOrNull { it.id == h.peerId && it.receiving }
        if (dev != null) send(dev, h.items, transferId = h.id)
        else if (h.addr != null && h.port > 0) sendTo(h.addr, h.port, h.peerId.ifEmpty { null }, null, h.peerName, h.peerDev, h.items, emptyList(), h.id)
        else messages.tryEmit("${h.peerName} isn't nearby.")
    }

    fun cancel(id: String, pause: Boolean) {
        if (!controls.cancel(id, pause)) respond(id, accept = false, remember = false)
    }

    // ---------------- receiving ----------------

    fun respond(id: String, accept: Boolean, remember: Boolean) {
        val offer = _offers.value.firstOrNull { it.id == id }
        _offers.update { l -> l.filter { it.id != id } }
        Notifications.cancelOffer(ctx, id)
        if (accept) {
            approved.add(id)
            if (remember && offer != null && prefs.settings.value.trusted.none { it.id == offer.peer.id }) {
                prefs.update { it.copy(trusted = it.trusted + Trusted(offer.peer.id, offer.peer.name, offer.peer.dev)) }
                rebuildDevices()
            }
        }
        responders.remove(id)?.invoke(accept)
    }

    override fun onOffer(offer: IncomingOffer) {
        val s = prefs.settings.value
        val trusted = s.trusted.any { it.id == offer.peer.id }
        if (s.receiveMode == "off" || (s.receiveMode == "trusted" && !trusted)) { offer.respond(false); return }
        if (offer.transferId in approved) { offer.respond(true); return } // resuming a transfer the user already accepted
        responders[offer.transferId] = offer.respond
        val ui = OfferUi(offer.transferId, offer.peer, offer.sas, trusted, offer.qrVerified, offer.files.size, offer.totalBytes,
            offer.alreadyHaveBytes, offer.files.take(6).map { it.path })
        _offers.update { it + ui }
        if (uiVisible == 0) Notifications.showOffer(ctx, ui)
    }

    override fun onOfferWithdrawn(transferId: String) {
        responders.remove(transferId)
        _offers.update { l -> l.filter { it.id != transferId } }
        Notifications.cancelOffer(ctx, transferId)
    }

    override fun onConnected(transferId: String, peer: PeerInfo, sas: String) {
        _transfers.update { m -> m[transferId]?.let { m + (transferId to it.copy(status = "waiting", sas = sas, peerId = peer.id, peerName = peer.name, peerDev = peer.dev)) } ?: m }
    }

    override fun onAccepted(transferId: String) {
        _transfers.update { m -> m[transferId]?.let { m + (transferId to it.copy(status = "transferring")) } ?: m }
    }

    override fun onStarted(transferId: String, peer: PeerInfo, direction: Direction, bytesTotal: Long, filesTotal: Int) {
        _transfers.update { it + (transferId to TransferUi(transferId, direction == Direction.SEND, peer.id, peer.name, peer.dev, "transferring", bytesTotal = bytesTotal, filesTotal = filesTotal)) }
        refreshServices()
    }

    override fun onProgress(p: Progress) {
        _transfers.update { m ->
            m[p.transferId]?.let { m + (p.transferId to it.copy(bytesDone = p.bytesDone, bytesTotal = p.bytesTotal, filesDone = p.filesDone, filesTotal = p.filesTotal, currentFile = p.currentFile, speedBps = p.speedBps)) } ?: m
        }
    }

    override fun onFinished(r: TransferReport) {
        val view = _transfers.value[r.transferId]
        _transfers.update { it - r.transferId }
        _offers.update { l -> l.filter { it.id != r.transferId } }
        val meta = sendMeta.remove(r.transferId)
        val (outcome, detail) = when (val o = r.outcome) {
            Outcome.Completed -> "completed" to null
            Outcome.Partial -> "partial" to null
            is Outcome.Declined -> "declined" to o.reason
            Outcome.Cancelled -> "cancelled" to null
            Outcome.Paused -> "paused" to null
            is Outcome.Failed -> "failed" to o.message
        }
        val send = r.direction == Direction.SEND
        val peerName = r.peer?.name ?: view?.peerName ?: "Unknown device"
        prefs.addHistory(HistoryItem(
            id = r.transferId, send = send, peerId = r.peer?.id ?: view?.peerId ?: "", peerName = peerName,
            peerDev = r.peer?.dev ?: view?.peerDev ?: DevType.PC,
            files = if (r.files.isNotEmpty()) r.files.size else (view?.filesTotal ?: 0), bytes = r.bytesTotal,
            outcome = outcome, detail = detail, timeMs = System.currentTimeMillis(),
            names = r.files.filter { it.ok }.take(4).map { it.savedAs ?: it.path },
            items = if (send) meta?.first ?: emptyList() else emptyList(),
            addr = meta?.second, port = meta?.third ?: 0,
        ))
        val n = r.files.size
        val msg = when (outcome) {
            "completed" -> if (send) "Sent $n file${if (n == 1) "" else "s"} to $peerName" else "Received $n file${if (n == 1) "" else "s"} from $peerName"
            "declined" -> if (send) (if (detail == "no_space") "$peerName doesn't have enough space" else "$peerName declined") else null
            "failed" -> "Transfer with $peerName was interrupted. You can resume it."
            "partial" -> "Some files didn't arrive intact. Try sending them again."
            else -> null
        }
        msg?.let { messages.tryEmit(it) }
        if (!send && outcome == "completed" && uiVisible == 0) Notifications.showReceived(ctx, peerName, n)
        refreshServices()
    }
}
