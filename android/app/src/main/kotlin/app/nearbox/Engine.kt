package app.nearbox

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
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
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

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
    /** A room this device is broadcasting. */
    val room: app.nearbox.core.RoomAd? = null,
    /** Unread chat messages from this device. */
    val unread: Int = 0,
    /** The device can catch files by gesture. */
    val gesture: Boolean = false,
) {
    val receiving: Boolean get() = port > 0
}

data class TransferUi(
    val id: String,
    val send: Boolean,
    val peerId: String,
    val peerName: String,
    val peerDev: DevType,
    /** connecting | waiting | transferring | reconnecting */
    val status: String,
    val sas: String? = null,
    val bytesDone: Long = 0,
    val bytesTotal: Long = 0,
    val filesDone: Int = 0,
    val filesTotal: Int = 0,
    val currentFile: String = "",
    val speedBps: Double = 0.0,
    /** files | text | sync | chat */
    val kind: String = "files",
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
    /** Text sent with the offer (first 2000 characters). */
    val text: String? = null,
    val textLen: Int = 0,
    val sync: String? = null,
    /** A chat message from a device that hasn't been allowed to message yet. */
    val chat: Boolean = false,
)

/** What the folder sync is doing, for the screen. */
data class SyncUi(
    val running: Boolean = false,
    val lastMs: Long = 0,
    val lastFiles: Int = 0,
    val synced: Int = 0,
    val error: String? = null,
)

/** Gesture sharing: one device a held file is being copied to early. */
data class GestureTarget(val transferId: String, val deviceId: String, val name: String, val dev: DevType)

/** Gesture sharing, this phone holding a file it grabbed. */
data class GestureUi(
    val grab: String,
    val names: List<String>,
    val count: Int,
    val bytes: Long,
    val targets: List<GestureTarget>,
    /** holding | aiming (about to send, can still undo) | sending | sent | cancelled | failed */
    val state: String,
    val target: GestureTarget? = null,
    /** When holding ends by itself, or when aiming turns into sending. */
    val untilMs: Long = 0,
    val note: String? = null,
)

/** Gesture sharing: a file another device is holding for this phone (copied early, still hidden). */
data class HeldUi(val transferId: String, val peerId: String, val peerName: String, val names: List<String>, val count: Int, val bytes: Long, val claimed: Boolean = false)

/** A grab is let go by itself if nobody catches it and no swipe picks a device in this time. */
const val GESTURE_HOLD_MS = 10_000L
/** After a swipe or drag picks a device, this long to undo before it is sent. */
const val GESTURE_UNDO_MS = 1_500L

/** Text that just arrived, shown once on screen. */
data class ReceivedText(val from: String, val text: String, val copied: Boolean)

/** A send that lost its connection and is reconnecting by itself. */
private class Reconnect(
    val items: List<PickedItem>, val dirs: List<String>, val host: String, val port: Int,
    val peerId: String, val name: String, val dev: DevType, @Volatile var deadline: Long,
) {
    @Volatile var next = 0L
    @Volatile var attempts = 0
    @Volatile var stuck = 0
    @Volatile var running = false
}

/** A send whose connection drops keeps reconnecting for this long after it last moved data. */
const val RECONNECT_WINDOW_MS = 10 * 60_000L
/** Give up early if this many reconnects in a row reach the other device but move nothing. */
private const val RECONNECT_MAX_STUCK = 4
private fun backoff(attempts: Int) = when (attempts) { 0 -> 2_000L; 1 -> 4_000L; 2 -> 8_000L; else -> 15_000L }
private fun approvalKey(peerId: String, transferId: String) = "$peerId:$transferId"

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

    private val _sync = MutableStateFlow(SyncUi())
    val sync: StateFlow<SyncUi> = _sync
    /** Text that arrived while the app was open (the screen offers Copy and Open link). */
    val receivedText = MutableSharedFlow<ReceivedText>(extraBufferCapacity = 4)

    private val main = Handler(Looper.getMainLooper())
    private val responders = ConcurrentHashMap<String, (Boolean) -> Unit>()
    private val recvKind = ConcurrentHashMap<String, String>()
    private val sentText = ConcurrentHashMap<String, String>()
    private val syncing = AtomicBoolean(false)
    @Volatile private var syncTid: String? = null
    @Volatile private var syncBatch: Map<String, String> = emptyMap()
    @Volatile private var syncRetryAfter = 0L
    private val synced: MutableSet<String> = java.util.Collections.synchronizedSet(prefs.loadSynced())
    private val ticker = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "nearbox-sync").apply { isDaemon = true } }
    /** "sender id:transfer id" the user accepted (kept 7 days), so resuming needs no new approval. */
    private val approved = ConcurrentHashMap<String, Long>(prefs.loadApproved())
    private val sendMeta = ConcurrentHashMap<String, Triple<List<PickedItem>, String, Int>>()
    private val sendDirs = ConcurrentHashMap<String, List<String>>()
    private val reconnect = ConcurrentHashMap<String, Reconnect>()
    /** Reports for these sends are final (stopped by the user, or reconnecting gave up). */
    private val noRetry = ConcurrentHashMap.newKeySet<String>()
    /** Conversations by device id. */
    val chats = ChatStore(ctx)
    /** Chat sends: transfer id -> (device id, message id). */
    private val chatSends = ConcurrentHashMap<String, Pair<String, String>>()
    /** The room this phone is broadcasting. */
    val room = MutableStateFlow<app.nearbox.core.RoomServer?>(null)
    /** This phone's screen showing on a PC, while it is. */
    val mirror = MutableStateFlow<MirrorUi?>(null)
    /** Gesture sharing: the file this phone is holding, if any. */
    val gesture = MutableStateFlow<GestureUi?>(null)
    /** Gesture sharing: files other devices are holding for this phone. */
    val held = MutableStateFlow<List<HeldUi>>(emptyList())
    private val gestureTids = ConcurrentHashMap.newKeySet<String>()
    private val heldTids = ConcurrentHashMap.newKeySet<String>()
    /** The phone's own hotspot ("Connect directly"), if started. */
    val hotspot = MutableStateFlow<Direct.PhoneHotspot?>(null)
    private var receiver: Receiver? = null
    private var discovery: Discovery? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    @Volatile private var uiVisible = 0

    init {
        prefs.settings.value.let { local.name = it.name; local.gesture = it.gesture }
        _sync.value = SyncUi(synced = synced.size)
        // Folder sync checks the folder every 20 s while Nearbox is looking for devices.
        ticker.scheduleWithFixedDelay({ runCatching { if (discovery != null) maybeSync() } }, 20, 20, TimeUnit.SECONDS)
        // Interrupted sends reconnect by themselves.
        ticker.scheduleWithFixedDelay({ runCatching { reconnectTick() } }, 1, 1, TimeUnit.SECONDS)
        updateShortcuts()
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
        val wanted = uiVisible > 0 || _backgroundUntil.value > now || activeTransfers > 0 || room.value != null
        val mode = prefs.settings.value.receiveMode
        val receive = wanted && mode != "off"
        if (receive && receiver == null) {
            val r = Receiver(identity, local, { MediaStoreReceiveStore(ctx) }, this, controls)
            runCatching { r.start(Protocol.TCP_PORT) }.onSuccess { receiver = r }.onFailure { messages.tryEmit("Can't receive files: ${it.message}") }
        } else if (!receive && receiver != null && activeTransfers == 0) {
            receiver?.stop(); receiver = null
        }
        _receiving.value = receiver != null
        val discover = uiVisible > 0 || _backgroundUntil.value > now || room.value != null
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

    fun needsService(): Boolean = activeTransfers > 0 || _backgroundUntil.value > System.currentTimeMillis() || room.value != null

    // ---------------- devices ----------------

    private fun rebuildDevices() {
        val trusted = prefs.settings.value.trusted.associateBy { it.id }
        val convs = chats.flow.value
        val before = _devices.value
        val list = ArrayList<Device>()
        val seen = HashSet<String>()
        for (p in discovered.value) {
            seen.add(p.id)
            list.add(Device(p.id, p.name, p.dev, p.ip, p.port, p.id in trusted, false, manual.value[p.id]?.token, p.room, convs[p.id]?.unread ?: 0, p.gesture))
            trusted[p.id]?.let { t -> if (t.name != p.name) prefs.update { s -> s.copy(trusted = s.trusted.map { if (it.id == p.id) it.copy(name = p.name) else it }) } }
        }
        for (m in manual.value.values) if (m.id !in seen) list.add(m.copy(trusted = m.id in trusted, unread = convs[m.id]?.unread ?: 0))
        list.sortWith(compareBy<Device>({ !it.trusted }, { it.name.lowercase() }))
        _devices.value = list
        // A device that came back: reconnect its interrupted sends now.
        reconnect.values.forEach { rc -> if (before.none { it.id == rc.peerId && it.receiving } && list.any { it.id == rc.peerId && it.receiving }) rc.next = 0 }
        // The sync device just came nearby: copy what's new right away.
        prefs.settings.value.sync?.let { c ->
            if (before.none { it.id == c.deviceId && it.receiving } && list.any { it.id == c.deviceId && it.receiving }) io.execute { maybeSync() }
        }
    }

    /** Adds a device from a QR link or a typed address and pokes it. */
    fun addManual(link: Direct.PairLink) {
        val id = link.id ?: ("manual-" + link.host)
        manual.update { it + (id to Device(id, link.name ?: link.host, link.dev, link.host, link.port, false, true, link.token)) }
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
    fun setGesture(on: Boolean) { prefs.update { it.copy(gesture = on) }; local.gesture = on }
    /** Gesture sharing: which side of this phone a device sits on ("left", "right", or null). */
    fun setSide(deviceId: String, side: String?) = prefs.update { s -> s.copy(sides = if (side == null) s.sides - deviceId else s.sides + (deviceId to side)) }
    fun forget(id: String) {
        prefs.update { s -> s.copy(trusted = s.trusted.filter { it.id != id }, sync = s.sync?.takeIf { it.deviceId != id }) }
        rebuildDevices(); updateShortcuts()
    }

    /** Accept from a trusted device without asking (or ask again). */
    fun setAutoAccept(id: String, on: Boolean) = prefs.update { s -> s.copy(trusted = s.trusted.map { if (it.id == id) it.copy(autoAccept = on) else it }) }

    /** Trusts a nearby device (from the sync setup). */
    fun trust(d: Device, auto: Boolean) {
        if (d.manual && d.id.startsWith("manual-")) return
        prefs.update { s ->
            if (s.trusted.any { it.id == d.id }) s.copy(trusted = s.trusted.map { if (it.id == d.id) it.copy(autoAccept = auto || it.autoAccept) else it })
            else s.copy(trusted = s.trusted + Trusted(d.id, d.name, d.dev, auto))
        }
        rebuildDevices(); updateShortcuts()
    }

    /** Trusted devices appear as direct targets in Android's share sheet. */
    private fun updateShortcuts() {
        runCatching {
            val list = prefs.settings.value.trusted.take(4).map { t ->
                ShortcutInfoCompat.Builder(ctx, "dev:" + t.id)
                    .setShortLabel(t.name.ifEmpty { "Nearbox device" })
                    .setLongLabel("Send to ${t.name}")
                    .setIcon(IconCompat.createWithResource(ctx, R.mipmap.ic_launcher))
                    .setIntent(Intent(ctx, MainActivity::class.java).setAction(Intent.ACTION_MAIN))
                    .setLongLived(true)
                    .setCategories(setOf(SHARE_CATEGORY))
                    .build()
            }
            ShortcutManagerCompat.setDynamicShortcuts(ctx, list)
        }
    }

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
        sendTo(device.ip, device.port, expectedOf(device), device.token, device.name, device.dev, items, emptyDirs, transferId)
    }

    /** Sends the same files to several devices at once: each gets its own transfer, progress and answer. */
    fun sendMany(devices: List<Device>, items: List<PickedItem>, emptyDirs: List<String> = emptyList()) {
        devices.forEach { send(it, items, emptyDirs) }
    }

    private fun expectedOf(d: Device) = if (d.manual && d.id.startsWith("manual-")) null else d.id

    /** Sends text (for example the clipboard). It lands on the other device's clipboard. */
    fun sendText(device: Device, text: String) {
        if (text.isBlank()) { messages.tryEmit("There's no text to send."); return }
        if (text.toByteArray().size > Protocol.MAX_TEXT) { messages.tryEmit("That text is too long to send (1 MB at most)."); return }
        if (!device.receiving) { messages.tryEmit("${device.name} isn't receiving right now."); return }
        val tid = Crypto.randomHex(16)
        sentText[tid] = text
        sendTo(device.ip, device.port, expectedOf(device), device.token, device.name, device.dev, emptyList(), emptyList(), tid, text = text)
    }

    private fun sendTo(
        host: String, port: Int, expectedId: String?, token: String?, name: String, dev: DevType, items: List<PickedItem>,
        emptyDirs: List<String>, transferId: String, text: String? = null, sync: String? = null, chat: Boolean = false,
        gesture: String? = null,
    ) {
        val kind = if (gesture != null) "gesture" else if (chat) "chat" else if (sync != null) "sync" else if (text != null && items.isEmpty()) "text" else "files"
        // A reconnect keeps showing how far it got.
        val before = _transfers.value[transferId]?.takeIf { it.status == "reconnecting" }
        _transfers.update { it + (transferId to TransferUi(transferId, true, expectedId ?: "", name, dev, "connecting", bytesDone = before?.bytesDone ?: 0,
            bytesTotal = items.sumOf { i -> i.size }, filesDone = before?.filesDone ?: 0, filesTotal = items.size, kind = kind)) }
        sendMeta[transferId] = Triple(items, host, port)
        sendDirs[transferId] = emptyDirs
        val control = controls.register(transferId)
        refreshServices()
        io.execute {
            val sources = items.map { UriSource(ctx, it) }
            val report = Sender(identity, local).send(SendRequest(host, port, transferId, sources, emptyDirs, expectedId, token, text, sync, chat, gesture), this, control)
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

    // ---------------- gesture sharing ----------------

    /**
     * Picks up [items] (a fist over the file, or a finger on it): starts copying them, hidden, to every
     * trusted device nearby that can catch, so most of it is there by the time one is chosen.
     */
    @Synchronized
    fun grab(items: List<PickedItem>): Boolean {
        val cur = gesture.value
        if (cur != null && cur.state in setOf("holding", "aiming")) return false
        if (items.isEmpty()) { messages.tryEmit("Choose a file to hold first."); return false }
        val ds = _devices.value.filter { it.trusted && it.receiving && it.gesture }
        if (ds.isEmpty()) {
            messages.tryEmit(if (_devices.value.any { it.receiving && it.gesture })
                "Gestures only reach devices you trust. Send them a file once and tick “Remember this device”."
            else "No device nearby can catch files yet. Open Nearbox on the other device.")
            return false
        }
        val grab = Crypto.randomHex(8)
        val targets = ds.map { GestureTarget(Crypto.randomHex(16), it.id, it.name, it.dev) }
        val g = GestureUi(grab, items.take(3).map { it.rel.substringAfterLast('/') }, items.size, items.sumOf { it.size }, targets, "holding",
            untilMs = System.currentTimeMillis() + GESTURE_HOLD_MS)
        gesture.value = g
        for (t in targets) {
            val d = ds.first { it.id == t.deviceId }
            gestureTids.add(t.transferId)
            sendTo(d.ip, d.port, expectedOf(d), d.token, d.name, d.dev, items, emptyList(), t.transferId, gesture = grab)
        }
        main.postDelayed({
            val now = gesture.value
            if (now?.grab == grab && now.state == "holding") letGo("Nobody caught it, so nothing was sent.")
        }, GESTURE_HOLD_MS)
        return true
    }

    /** The device a swipe or drag towards [side] means: the only one, or the one placed on that side. */
    fun gestureTarget(side: String?): GestureTarget? {
        val g = gesture.value ?: return null
        if (g.targets.size == 1) return g.targets[0]
        val sides = prefs.settings.value.sides
        return side?.let { s -> g.targets.filter { sides[it.deviceId] == s }.singleOrNull() }
    }

    /** A swipe or drag towards [side]: shows "Sending to …" for a moment (undo), then sends. */
    @Synchronized
    fun drop(side: String?) {
        val g = gesture.value ?: return
        if (g.state != "holding") return
        val t = gestureTarget(side)
        if (t == null) {
            messages.tryEmit("Set which side each device is on (Sides), or let the other device catch it with an open hand.")
            return
        }
        gesture.value = g.copy(state = "aiming", target = t, untilMs = System.currentTimeMillis() + GESTURE_UNDO_MS)
        main.postDelayed({
            val now = gesture.value
            if (now?.grab == g.grab && now.state == "aiming" && now.target?.transferId == t.transferId) commit(t.transferId, null)
        }, GESTURE_UNDO_MS)
    }

    /** Tapped a device's name while holding: same as a toss towards it. */
    @Synchronized
    fun dropTo(transferId: String) {
        val g = gesture.value ?: return
        if (g.state != "holding") return
        val t = g.targets.firstOrNull { it.transferId == transferId } ?: return
        gesture.value = g.copy(state = "aiming", target = t, untilMs = System.currentTimeMillis() + GESTURE_UNDO_MS)
        main.postDelayed({
            val now = gesture.value
            if (now?.grab == g.grab && now.state == "aiming" && now.target?.transferId == transferId) commit(transferId, null)
        }, GESTURE_UNDO_MS)
    }

    /** Undo during "Sending to …": keep holding. */
    @Synchronized
    fun undoDrop() {
        val g = gesture.value ?: return
        if (g.state == "aiming") gesture.value = g.copy(state = "holding", target = null, untilMs = maxOf(g.untilMs, System.currentTimeMillis() + 4000))
    }

    /** Gives the held file to one device; the others delete their hidden copy. */
    @Synchronized
    private fun commit(transferId: String, note: String?) {
        val g = gesture.value ?: return
        val t = g.targets.firstOrNull { it.transferId == transferId } ?: return
        if (g.state !in setOf("holding", "aiming")) return
        controls.release(transferId)
        for (o in g.targets) if (o.transferId != transferId) controls.cancel(o.transferId, false)
        gesture.value = g.copy(state = "sending", target = t, note = note)
    }

    /** Opening the hand over this phone, or Cancel: nothing is sent, the other devices delete their copies. */
    @Synchronized
    fun letGo(note: String? = null) {
        val g = gesture.value ?: return
        if (g.state !in setOf("holding", "aiming")) return
        for (t in g.targets) controls.cancel(t.transferId, false)
        gesture.value = g.copy(state = "cancelled", note = note ?: "Let go. Nothing was sent.")
        main.postDelayed({ if (gesture.value?.grab == g.grab && gesture.value?.state == "cancelled") gesture.value = null }, 2500)
    }

    override fun onGestureClaim(transferId: String) {
        main.post {
            val g = gesture.value ?: return@post
            val t = g.targets.firstOrNull { it.transferId == transferId } ?: return@post
            commit(transferId, "${t.name} caught it")
        }
    }

    /** Catches a file another device is holding (open hand or the Catch button). The newest one by default. */
    fun catchHeld(transferId: String? = null) {
        val h = held.value.lastOrNull { transferId == null || it.transferId == transferId } ?: return
        if (h.claimed) return
        controls.claim(h.transferId)
        held.update { l -> l.map { if (it.transferId == h.transferId) it.copy(claimed = true) else it } }
    }

    /** Gesture transfers end here; returns true when there's nothing more to do (no history line). */
    private fun finishGesture(r: TransferReport): Boolean {
        if (heldTids.remove(r.transferId)) {
            held.update { l -> l.filter { it.transferId != r.transferId } }
            if (r.outcome != Outcome.Completed && r.outcome != Outcome.Partial) {
                // Never released to this phone: it was never shared, so leave no trace.
                _transfers.update { it - r.transferId }
                return true
            }
            return false
        }
        if (!gestureTids.remove(r.transferId)) return false
        val g = gesture.value
        if (g != null && g.target?.transferId == r.transferId && g.state == "sending") {
            val ok = r.outcome == Outcome.Completed
            gesture.value = g.copy(state = if (ok) "sent" else "failed", note = if (ok) "Sent to ${g.target?.name}" else "It didn't arrive. Try again.")
            main.postDelayed({ if (gesture.value?.grab == g.grab) gesture.value = null }, 2500)
            if (ok) return false
        }
        // Not the device that got it, or it failed: the other side deleted its hidden copy.
        _transfers.update { it - r.transferId }
        sendMeta.remove(r.transferId)
        sendDirs.remove(r.transferId)
        return true
    }

    // ---------------- folder sync ----------------

    /** Keep the picked folder copied to a trusted device whenever it is nearby. */
    fun setSync(tree: Uri, label: String, device: Device) {
        trust(device, false)
        val old = prefs.settings.value.sync
        if (old?.treeUri != tree.toString()) { synced.clear(); prefs.saveSynced(emptySet()) }
        prefs.update { it.copy(sync = SyncSettings(tree.toString(), label.replace('/', '_'), device.id, device.name)) }
        syncRetryAfter = 0
        _sync.value = SyncUi(synced = synced.size)
        io.execute { maybeSync() }
    }

    /** Pause or resume folder sync; pausing also pauses a round that is running. */
    fun pauseSync(paused: Boolean) {
        prefs.update { s -> s.copy(sync = s.sync?.copy(paused = paused)) }
        syncRetryAfter = 0
        _sync.update { it.copy(error = null) }
        if (paused) syncTid?.let { controls.cancel(it, true) } else io.execute { maybeSync() }
    }

    fun stopSync() {
        syncTid?.let { controls.cancel(it, true) }
        prefs.update { it.copy(sync = null) }
        synced.clear(); prefs.saveSynced(emptySet())
        _sync.value = SyncUi()
    }

    fun syncNow() { syncRetryAfter = 0; io.execute { maybeSync() } }

    /** Starts a sync round if sync is on, its device is nearby and something in the folder is new. */
    fun maybeSync() {
        val c = prefs.settings.value.sync ?: return
        if (c.paused || System.currentTimeMillis() < syncRetryAfter) return
        val dev = _devices.value.firstOrNull { it.id == c.deviceId && it.receiving } ?: return
        if (!syncing.compareAndSet(false, true)) return
        var started = false
        try {
            val (files, _) = runCatching { Picks.walkTree(ctx, Uri.parse(c.treeUri)) }.getOrElse {
                _sync.update { s -> s.copy(error = "Can't read the folder. Pick it again.", lastMs = System.currentTimeMillis()) }
                syncRetryAfter = System.currentTimeMillis() + 60_000
                return
            }
            // walkTree names the top folder after the provider's display name; sync uses the saved label.
            val items = files.map { f -> f.copy(rel = c.label + "/" + f.rel.substringAfter('/')) }
            fun key(f: PickedItem) = "${f.rel}\u0000${f.size}\u0000${f.mtime}"
            val todo = items.filter { key(it) !in synced }.take(1000)
            if (todo.isEmpty()) {
                _sync.update { it.copy(error = null, lastMs = System.currentTimeMillis(), synced = synced.size) }
                return
            }
            if (prefs.settings.value.sync?.paused != false) return
            val tid = Crypto.randomHex(16)
            syncBatch = todo.associate { it.rel to key(it) }
            syncTid = tid
            _sync.update { it.copy(running = true, error = null) }
            started = true
            sendTo(dev.ip, dev.port, dev.id, dev.token, dev.name, dev.dev, todo, emptyList(), tid, sync = c.label)
        } finally {
            if (!started) syncing.set(false)
        }
    }

    private fun finishSyncRound(r: TransferReport) {
        val batch = syncBatch
        var copied = 0
        r.files.filter { it.ok }.forEach { f -> batch[f.path]?.let { synced.add(it); copied++ } }
        prefs.saveSynced(HashSet(synced))
        val err = when (val o = r.outcome) {
            is Outcome.Declined -> when (o.reason) {
                "declined" -> "The other device declined. Turn on “Accept without asking” for this phone there."
                "no_space" -> "The other device is out of space."
                else -> "The other device refused (${o.reason})."
            }
            is Outcome.Failed -> "The connection dropped. Nearbox will try again."
            else -> null
        }
        syncRetryAfter = when (r.outcome) {
            is Outcome.Declined -> System.currentTimeMillis() + 10 * 60_000
            is Outcome.Failed -> System.currentTimeMillis() + 60_000
            else -> 0
        }
        _sync.value = SyncUi(false, System.currentTimeMillis(), copied, synced.size, err)
        syncTid = null
        syncBatch = emptyMap()
        syncing.set(false)
        if (r.outcome == Outcome.Completed) io.execute { Thread.sleep(500); maybeSync() }
    }

    fun cancel(id: String, pause: Boolean) {
        if (controls.cancel(id, pause)) return
        if (stopReconnect(id, if (pause) Outcome.Paused else Outcome.Cancelled)) return
        respond(id, accept = false, remember = false)
    }

    // ---------------- reconnecting ----------------

    /** Ends a send that is waiting to reconnect, with [outcome] in the history. */
    private fun stopReconnect(id: String, outcome: Outcome): Boolean {
        val rc = reconnect[id] ?: return false
        if (rc.running) return false
        reconnect.remove(id)
        noRetry.add(id)
        val v = _transfers.value[id] ?: return false
        onFinished(TransferReport(id, Direction.SEND, PeerInfo(v.peerId, v.peerName, v.peerDev, ""), outcome, emptyList(), v.bytesTotal, 0, 0))
        return true
    }

    /** Every second: retries sends whose connection dropped, and gives up on old ones. */
    private fun reconnectTick() {
        if (reconnect.isEmpty()) return
        val now = System.currentTimeMillis()
        for ((id, rc) in reconnect.entries.toList()) {
            if (rc.running) continue
            if (now >= rc.deadline) { stopReconnect(id, Outcome.Failed("The connection was lost and didn't come back.")); continue }
            if (now < rc.next) continue
            rc.running = true
            rc.attempts++
            // Nearby again: use its current address. Otherwise try the last one (discovery can be
            // blocked, or paused in the background, while the device is still reachable).
            val d = _devices.value.firstOrNull { it.id == rc.peerId && it.receiving }
            // Always check it is the same device as before.
            sendTo(d?.ip ?: rc.host, d?.port ?: rc.port, rc.peerId.ifEmpty { null }, d?.token, rc.name, rc.dev, rc.items, rc.dirs, id)
        }
    }

    // ---------------- receiving ----------------

    fun respond(id: String, accept: Boolean, remember: Boolean, auto: Boolean = false) {
        val offer = _offers.value.firstOrNull { it.id == id }
        _offers.update { l -> l.filter { it.id != id } }
        Notifications.cancelOffer(ctx, id)
        if (accept) {
            if (offer != null) {
                approved[approvalKey(offer.peer.id, id)] = System.currentTimeMillis()
                if (approved.size > 500) approved.values.removeIf { it < System.currentTimeMillis() - APPROVED_KEEP_MS }
                prefs.saveApproved(HashMap(approved))
                if (offer.chat) chats.allow(offer.peer.id, offer.peer.name, offer.peer.dev)
            }
            if (remember && offer != null && prefs.settings.value.trusted.none { it.id == offer.peer.id }) {
                prefs.update { it.copy(trusted = it.trusted + Trusted(offer.peer.id, offer.peer.name, offer.peer.dev, auto)) }
                rebuildDevices(); updateShortcuts()
            } else if (auto && offer != null) setAutoAccept(offer.peer.id, true)
        }
        responders.remove(id)?.invoke(accept)
    }

    override fun onOffer(offer: IncomingOffer) {
        val s = prefs.settings.value
        val t = s.trusted.firstOrNull { it.id == offer.peer.id }
        val trusted = t != null
        if (s.receiveMode == "off" || (s.receiveMode == "trusted" && !trusted)) { offer.respond(false); return }
        if (offer.gesture != null) {
            // Gesture sharing: only from trusted devices, and only a hidden early copy. Nothing is saved
            // unless the sender releases it to this phone (open hand, Catch, or the sender's swipe).
            // Turned away quietly: no history line for a grab that wasn't meant to reach this phone.
            if (!trusted || !s.gesture) { heldTids.add(offer.transferId); offer.respond(false); return }
            recvKind[offer.transferId] = "gesture"
            heldTids.add(offer.transferId)
            held.update { it + HeldUi(offer.transferId, offer.peer.id, offer.peer.name, offer.files.take(3).map { f -> f.path.substringAfterLast('/') }, offer.files.size, offer.totalBytes) }
            offer.respond(true)
            return
        }
        recvKind[offer.transferId] = if (offer.chat) "chat" else if (offer.sync != null) "sync" else if (offer.text != null && offer.files.isEmpty()) "text" else "files"
        // Resuming a transfer the user already accepted, a trusted device let in without asking, or a device allowed to
        // message this phone.
        if (approved.containsKey(approvalKey(offer.peer.id, offer.transferId)) || t?.autoAccept == true ||
            (offer.chat && chats.allowed(offer.peer.id))) { offer.respond(true); return }
        responders[offer.transferId] = offer.respond
        val ui = OfferUi(offer.transferId, offer.peer, offer.sas, trusted, offer.qrVerified, offer.files.size, offer.totalBytes,
            offer.alreadyHaveBytes, offer.files.take(6).map { it.path }, offer.text?.take(2000), offer.text?.length ?: 0, offer.sync, offer.chat)
        _offers.update { it + ui }
        if (uiVisible == 0) Notifications.showOffer(ctx, ui)
    }

    override fun onOfferWithdrawn(transferId: String) {
        responders.remove(transferId)
        recvKind.remove(transferId)
        _offers.update { l -> l.filter { it.id != transferId } }
        Notifications.cancelOffer(ctx, transferId)
    }

    override fun onConnected(transferId: String, peer: PeerInfo, sas: String) {
        chatSends[transferId]?.let { (pid, mid) ->
            val trusted = prefs.settings.value.trusted.any { it.id == peer.id }
            chats.setStatus(pid, mid, "waiting", if (trusted) null else sas)
        }
        _transfers.update { m -> m[transferId]?.let { m + (transferId to it.copy(status = "waiting", sas = sas, peerId = peer.id, peerName = peer.name, peerDev = peer.dev)) } ?: m }
    }

    override fun onAccepted(transferId: String) {
        _transfers.update { m -> m[transferId]?.let { m + (transferId to it.copy(status = "transferring")) } ?: m }
    }

    override fun onStarted(transferId: String, peer: PeerInfo, direction: Direction, bytesTotal: Long, filesTotal: Int) {
        val kind = recvKind.remove(transferId) ?: "files"
        _transfers.update { it + (transferId to TransferUi(transferId, direction == Direction.SEND, peer.id, peer.name, peer.dev, "transferring", bytesTotal = bytesTotal, filesTotal = filesTotal, kind = kind)) }
        refreshServices()
    }

    override fun onProgress(p: Progress) {
        _transfers.update { m ->
            m[p.transferId]?.let { m + (p.transferId to it.copy(bytesDone = p.bytesDone, bytesTotal = p.bytesTotal, filesDone = p.filesDone, filesTotal = p.filesTotal, currentFile = p.currentFile, speedBps = p.speedBps)) } ?: m
        }
    }

    override fun onFinished(r: TransferReport) {
        if (finishChat(r)) { refreshServices(); return }
        if (finishGesture(r)) { refreshServices(); return }
        val view = _transfers.value[r.transferId]
        // The connection dropped after the other device had accepted: keep the transfer on screen and
        // reconnect by itself. The receiver keeps what arrived, so it continues where it stopped.
        val finalReport = noRetry.remove(r.transferId)
        val o0 = r.outcome
        val m0 = sendMeta[r.transferId]
        if (r.direction == Direction.SEND && !finalReport && o0 is Outcome.Failed && view != null && m0 != null) {
            val retrying = reconnect.containsKey(r.transferId)
            val accepted = view.status == "transferring"
            if ((accepted || retrying) && view.kind == "files" && m0.first.isNotEmpty() && r.transferId != syncTid && !o0.message.contains("identity changed")) {
                val now = System.currentTimeMillis()
                val rc = reconnect.getOrPut(r.transferId) {
                    Reconnect(m0.first, sendDirs[r.transferId] ?: emptyList(), m0.second, m0.third, view.peerId, view.peerName, view.peerDev, now + RECONNECT_WINDOW_MS)
                }
                rc.running = false
                if (r.bytesTransferred > 0) { rc.deadline = now + RECONNECT_WINDOW_MS; rc.stuck = 0 } else if (accepted) rc.stuck++
                if (now < rc.deadline && rc.stuck < RECONNECT_MAX_STUCK) {
                    rc.next = now + backoff(rc.attempts)
                    _transfers.update { it + (r.transferId to view.copy(status = "reconnecting", speedBps = 0.0, sas = null)) }
                    refreshServices()
                    return
                }
            }
        }
        val resumed = reconnect.remove(r.transferId) != null
        _transfers.update { it - r.transferId }
        _offers.update { l -> l.filter { it.id != r.transferId } }
        val meta = sendMeta.remove(r.transferId)
        sendDirs.remove(r.transferId)
        var (outcome, detail) = when (val o = r.outcome) {
            Outcome.Completed -> "completed" to null
            Outcome.Partial -> "partial" to null
            is Outcome.Declined -> "declined" to o.reason
            Outcome.Cancelled -> "cancelled" to null
            Outcome.Paused -> "paused" to null
            is Outcome.Failed -> "failed" to o.message
        }
        if (resumed && outcome == "completed") detail = "Picked up where it stopped after the connection dropped."
        val send = r.direction == Direction.SEND
        val peerName = r.peer?.name ?: view?.peerName ?: "Unknown device"
        val isSync = r.transferId == syncTid
        if (isSync) finishSyncRound(r)
        val kind = view?.kind ?: if (isSync) "sync" else "files"
        val text = if (send) sentText.remove(r.transferId) else r.text
        val syncLabel = if (isSync || kind == "sync") r.files.firstOrNull()?.path?.substringBefore('/') ?: prefs.settings.value.sync?.label else null
        prefs.addHistory(HistoryItem(
            id = r.transferId, send = send, peerId = r.peer?.id ?: view?.peerId ?: "", peerName = peerName,
            peerDev = r.peer?.dev ?: view?.peerDev ?: DevType.PC,
            files = if (r.files.isNotEmpty()) r.files.size else (view?.filesTotal ?: 0), bytes = r.bytesTotal,
            outcome = outcome, detail = detail, timeMs = System.currentTimeMillis(),
            names = r.files.filter { it.ok }.take(4).map { it.savedAs ?: it.path },
            items = if (send) meta?.first ?: emptyList() else emptyList(),
            addr = meta?.second, port = meta?.third ?: 0,
            text = text?.take(4000), sync = syncLabel,
        ))
        var copied = false
        if (!send && outcome == "completed" && text != null) {
            copied = copyToClipboard(text)
            if (uiVisible > 0) receivedText.tryEmit(ReceivedText(peerName, text, copied)) else Notifications.showText(ctx, peerName, text, copied)
        }
        val n = r.files.size
        val msg = if (kind == "sync" && send) null else if (text != null && outcome == "completed") (if (send) "Text sent to $peerName" else null) else when (outcome) {
            "completed" -> if (send) "Sent $n file${if (n == 1) "" else "s"} to $peerName" else "Received $n file${if (n == 1) "" else "s"} from $peerName"
            "declined" -> if (send) (if (detail == "no_space") "$peerName doesn't have enough space" else "$peerName declined") else null
            "failed" -> "Transfer with $peerName was interrupted. You can resume it."
            "partial" -> "Some files didn't arrive intact. Try sending them again."
            else -> null
        }
        msg?.let { messages.tryEmit(it) }
        if (!send && outcome == "completed" && text == null && uiVisible == 0) Notifications.showReceived(ctx, peerName, n)
        refreshServices()
    }

    // ---------------- chat ----------------

    /** The conversation open on screen (its messages are read as they arrive). */
    @Volatile var openChat: String? = null

    fun sendChat(device: Device, text: String) {
        val t = text.trim()
        if (t.isEmpty()) return
        if (t.toByteArray().size > Protocol.MAX_CHAT) { messages.tryEmit("That message is too long. Send it as text instead."); return }
        if (!device.receiving) { messages.tryEmit("${device.name} isn't nearby right now."); return }
        val tid = Crypto.randomHex(16)
        val mid = Crypto.randomHex(8)
        chats.send(device.id, device.name, device.dev, mid, t)
        chatSends[tid] = device.id to mid
        sendTo(device.ip, device.port, expectedOf(device), device.token, device.name, device.dev, emptyList(), emptyList(), tid, text = t, chat = true)
    }

    fun retryChat(peerId: String, msgId: String) {
        val d = _devices.value.firstOrNull { it.id == peerId && it.receiving } ?: run { messages.tryEmit("That device isn't nearby right now."); return }
        val text = chats.remove(peerId, msgId) ?: return
        sendChat(d, text)
    }

    fun readChat(peerId: String) { chats.read(peerId); rebuildDevices() }

    fun clearChat(peerId: String) { chats.clear(peerId); rebuildDevices() }

    /** Chat messages go to their conversation, not to the history. Returns true if [r] was one. */
    private fun finishChat(r: TransferReport): Boolean {
        chatSends.remove(r.transferId)?.let { (pid, mid) ->
            _transfers.update { it - r.transferId }
            sendMeta.remove(r.transferId); sendDirs.remove(r.transferId); sentText.remove(r.transferId)
            chats.setStatus(pid, mid, when (r.outcome) { Outcome.Completed -> "sent"; is Outcome.Declined -> "declined"; else -> "failed" }, null)
            return true
        }
        val kind = recvKind[r.transferId] ?: _transfers.value[r.transferId]?.kind
        if (r.direction != Direction.RECEIVE || kind != "chat") return false
        recvKind.remove(r.transferId)
        _transfers.update { it - r.transferId }
        _offers.update { l -> l.filter { it.id != r.transferId } }
        val p = r.peer
        val text = r.text
        if (p != null && r.outcome == Outcome.Completed && text != null) {
            val open = openChat == p.id && uiVisible > 0
            chats.receive(p.id, p.name, p.dev, r.transferId, text, read = open)
            rebuildDevices()
            if (!open) {
                if (uiVisible > 0) messages.tryEmit("${p.name}: ${text.take(80)}") else Notifications.showChat(ctx, p.name, text)
            }
        }
        return true
    }

    // ---------------- room broadcast ----------------

    /** Shares [items] with everyone nearby: they open the room in a browser and pick files. */
    fun startRoom(items: List<PickedItem>, name: String) {
        if (items.isEmpty()) { messages.tryEmit("Nothing to share."); return }
        io.execute {
            room.value?.stop()
            val label = name.trim().filter { !it.isISOControl() }.take(60).ifEmpty { "Files from ${local.name}" }
            val server = app.nearbox.core.RoomServer(label, items.map { UriSource(ctx, it) })
            runCatching { server.start() }.onSuccess {
                room.value = server
                local.room = server.ad()
                main.post { refreshServices() }
            }.onFailure { messages.tryEmit("Couldn't open the room: ${it.message}") }
        }
    }

    fun stopRoom() {
        room.value?.stop()
        room.value = null
        local.room = null
        refreshServices()
    }

    /** Address for the room's code: the phone's own hotspot when it is on, otherwise its Wi-Fi address. */
    fun roomHosts(): List<String> {
        val all = myAddresses()
        val hs = if (hotspot.value != null) Direct.hotspotIp(null) else null
        return (listOfNotNull(hs) + all).distinct()
    }

    /** Writing the clipboard is allowed from the background on Android 10+ (reading isn't). */
    fun copyToClipboard(text: String): Boolean {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching { ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Nearbox", text)); true }.getOrDefault(false)
        }
        val done = java.util.concurrent.CountDownLatch(1)
        var ok = false
        main.post {
            ok = runCatching { ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Nearbox", text)); true }.getOrDefault(false)
            done.countDown()
        }
        done.await(2, TimeUnit.SECONDS)
        return ok
    }

    companion object {
        const val SHARE_CATEGORY = "app.nearbox.SHARE_TARGET"
    }
}
