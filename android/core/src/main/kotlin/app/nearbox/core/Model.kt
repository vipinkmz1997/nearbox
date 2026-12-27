package app.nearbox.core

import java.io.Closeable
import java.util.concurrent.ConcurrentHashMap

object Protocol {
    const val VERSION = 1L
    const val TCP_PORT = 53870
    const val UDP_PORT = 53871
    const val MULTICAST = "239.255.53.87"
    const val CHUNK = 1 shl 20
    const val MAX_JSON = 16 shl 20
    const val MAX_FILES = 100_000
    const val MAX_DIRS = 10_000
    /** Longest text accepted in one offer. */
    const val MAX_TEXT = 1 shl 20
    /** Longest chat message. */
    const val MAX_CHAT = 16 shl 10
    /** Port of a room's web page (any free port when it is taken). */
    const val ROOM_PORT = 53872
}

enum class DevType(val wire: String) {
    PC("pc"), ANDROID("android");

    companion object {
        fun parse(s: String?) = if (s == "android") ANDROID else PC
    }
}

class LocalInfo(
    @Volatile var name: String,
    val dev: DevType,
    @Volatile var qrToken: String = "",
    /** Room this device is broadcasting, announced in discovery. */
    @Volatile var room: RoomAd? = null,
    /** Accepts gesture sharing (announced as `"g":true`). */
    @Volatile var gesture: Boolean = false,
)

/** A broadcast room as announced: name, web port, access token and file count. */
data class RoomAd(val name: String, val port: Int, val token: String, val count: Long) {
    fun url(ip: String) = "http://$ip:$port/r/$token/"
}

data class PeerInfo(val id: String, val name: String, val dev: DevType, val addr: String)

data class OfferFile(val path: String, val size: Long, val mtime: Long = 0)

enum class Direction { SEND, RECEIVE }

data class Progress(
    val transferId: String,
    val direction: Direction,
    val bytesDone: Long,
    val bytesTotal: Long,
    val filesDone: Int,
    val filesTotal: Int,
    val currentFile: String,
    val speedBps: Double,
)

sealed class Outcome {
    object Completed : Outcome()
    object Partial : Outcome()
    data class Declined(val reason: String) : Outcome()
    object Cancelled : Outcome()
    object Paused : Outcome()
    data class Failed(val message: String) : Outcome()

    val kind: String get() = when (this) {
        Completed -> "completed"; Partial -> "partial"; is Declined -> "declined"
        Cancelled -> "cancelled"; Paused -> "paused"; is Failed -> "failed"
    }
}

data class FileResult(val path: String, val savedAs: String?, val size: Long, val ok: Boolean, val error: String?)

data class TransferReport(
    val transferId: String,
    val direction: Direction,
    val peer: PeerInfo?,
    val outcome: Outcome,
    val files: List<FileResult>,
    val bytesTotal: Long,
    val bytesTransferred: Long,
    val elapsedMs: Long,
    /** Receive side: text that came with the transfer. */
    val text: String? = null,
)

/** An incoming offer waiting for the user's answer: call [respond] exactly once. */
class IncomingOffer(
    val transferId: String,
    val peer: PeerInfo,
    val sas: String,
    val qrVerified: Boolean,
    val files: List<OfferFile>,
    val emptyDirs: Int,
    val totalBytes: Long,
    val alreadyHaveBytes: Long,
    /** Text or clipboard sent with the offer. */
    val text: String? = null,
    /** Folder sync label: files go into this folder, merged with what is there. */
    val sync: String? = null,
    /** A chat message (the text is the message). */
    val chat: Boolean = false,
    /**
     * Gesture sharing: the grab id. Accepting only starts a hidden early copy; nothing is saved until
     * the sender releases the file to this device (palm, Catch, or the sender's swipe).
     */
    val gesture: String? = null,
    val respond: (accept: Boolean) -> Unit,
)

/** Everything the engine tells the app. Callbacks arrive on engine threads. */
interface EngineListener {
    fun onOffer(offer: IncomingOffer) {}
    fun onOfferWithdrawn(transferId: String) {}
    fun onConnected(transferId: String, peer: PeerInfo, sas: String) {}
    fun onAccepted(transferId: String) {}
    fun onStarted(transferId: String, peer: PeerInfo, direction: Direction, bytesTotal: Long, filesTotal: Int) {}
    fun onProgress(p: Progress) {}
    fun onFinished(r: TransferReport) {}
    /** Sender side, gesture sharing: the receiver claimed the held file. Release it to the winner. */
    fun onGestureClaim(transferId: String) {}
}

class NearboxException(message: String, val kind: Kind = Kind.PROTOCOL) : Exception(message) {
    enum class Kind { PROTOCOL, TIMEOUT, WRONG_PEER, DECLINED, CANCELLED, PAUSED, PEER_CANCELLED, PEER_PAUSED }
}

/** Cancel or pause a running transfer from any thread. [peer] is the device on the other end. */
class Control(val peer: String = "") {
    @Volatile var cancelled = false
        private set
    /** A newer connection for the same transfer took over: this one ends quietly, keeping its data. */
    @Volatile var superseded = false
        private set
    fun supersede() { superseded = true; cancel(pause = true) }
    @Volatile var pause = false
        private set
    @Volatile private var onCancel: (() -> Unit)? = null

    fun cancel(pause: Boolean) {
        this.pause = pause
        cancelled = true
        onCancel?.let { runCatching { it() } }
        synchronized(lock) { lock.notifyAll() }
    }

    fun onCancel(f: (() -> Unit)?) {
        onCancel = f
        if (cancelled && f != null) runCatching { f() }
    }

    /** Gesture sharing, sender side: the held file goes to this receiver. */
    @Volatile var released = false
        private set
    /** Gesture sharing, receiver side: this device's user wants the held file. */
    @Volatile var claimed = false
        private set
    @Volatile private var onClaim: (() -> Unit)? = null
    private val lock = Object()

    fun release() {
        released = true
        synchronized(lock) { lock.notifyAll() }
    }

    fun claim() {
        claimed = true
        onClaim?.let { runCatching { it() } }
    }

    fun onClaim(f: (() -> Unit)?) {
        onClaim = f
        if (claimed && f != null) runCatching { f() }
    }

    /** Waits up to [ms] for [release] or a cancel. */
    fun awaitRelease(ms: Long) {
        synchronized(lock) { if (!released && !cancelled) lock.wait(ms) }
    }

    fun check() {
        if (cancelled) throw NearboxException(if (pause) "paused" else "cancelled", if (pause) NearboxException.Kind.PAUSED else NearboxException.Kind.CANCELLED)
    }
}

class Controls {
    private val map = ConcurrentHashMap<String, Control>()
    fun register(id: String, peer: String = ""): Control = Control(peer).also { map[id] = it }
    fun remove(id: String) { map.remove(id) }
    /** Removes [id] only if it still belongs to [c] (a newer session may have registered since). */
    fun remove(id: String, c: Control) { map.remove(id, c) }
    fun contains(id: String) = map.containsKey(id)
    /**
     * The same device reconnected for a transfer that is still running here (its old connection died
     * without us noticing yet): end the old session quietly. Returns true if there was one.
     */
    fun takeOver(id: String, peer: String): Boolean = map[id]?.takeIf { it.peer == peer }?.let { it.supersede(); true } ?: false
    fun cancel(id: String, pause: Boolean): Boolean = map[id]?.let { it.cancel(pause); true } ?: false
    /** Gesture sharing, sender side: give the held file to this transfer's receiver. */
    fun release(id: String): Boolean = map[id]?.let { it.release(); true } ?: false
    /** Gesture sharing, receiver side: claim the held file of this transfer. */
    fun claim(id: String): Boolean = map[id]?.let { it.claim(); true } ?: false
    fun get(id: String): Control? = map[id]
    val active: Int get() = map.size
}

internal fun closeQuietly(c: Closeable?) { runCatching { c?.close() } }
