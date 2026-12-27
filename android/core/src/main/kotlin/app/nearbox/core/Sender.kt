package app.nearbox.core

import java.io.File
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SSLSocket

/** Something to send. Android implements this over content URIs. */
interface SendSource {
    val rel: String
    val size: Long
    val mtime: Long
    /** Opens the data positioned at [offset]. */
    fun open(offset: Long): InputStream
}

class FileSource(val file: File, override val rel: String) : SendSource {
    override val size: Long = file.length()
    override val mtime: Long = file.lastModified()
    override fun open(offset: Long): InputStream = file.inputStream().also { s ->
        var left = offset
        while (left > 0) { val n = s.skip(left); if (n <= 0) break; left -= n }
    }
}

/** Files are sent by name; folders keep their structure under their own name. Links are skipped. */
fun collectFiles(paths: List<File>): Pair<List<SendSource>, List<String>> {
    val files = ArrayList<SendSource>()
    val empty = ArrayList<String>()
    fun walk(dir: File, rel: String) {
        val before = files.size + empty.size
        dir.listFiles()?.sortedBy { it.name }?.forEach {
            if (java.nio.file.Files.isSymbolicLink(it.toPath())) return@forEach
            if (it.isDirectory) walk(it, "$rel/${it.name}") else if (it.isFile) files.add(FileSource(it, "$rel/${it.name}"))
        }
        if (files.size + empty.size == before) empty.add(rel)
    }
    for (p in paths) {
        if (java.nio.file.Files.isSymbolicLink(p.toPath())) continue
        if (p.isDirectory) walk(p, p.name) else if (p.isFile) files.add(FileSource(p, p.name))
    }
    return files to empty
}

class SendRequest(
    val host: String,
    val port: Int,
    val transferId: String = Crypto.randomHex(16),
    val files: List<SendSource>,
    val emptyDirs: List<String> = emptyList(),
    /** Abort unless the receiver is this device. */
    val expectedId: String? = null,
    /** Token from the receiver's QR code, if scanned. */
    val qrToken: String? = null,
    /** Text or clipboard to send (with or without files). */
    val text: String? = null,
    /** Folder sync label; every file path must start with it. */
    val sync: String? = null,
    /** Send [text] as a chat message. */
    val chat: Boolean = false,
    /**
     * Gesture sharing: the grab id. The files are copied early and the receiver keeps them hidden until
     * [Control.release] is called for this transfer (or deletes them on cancel).
     */
    val gesture: String? = null,
)

/** Longest a gesture copy waits for a release after all data is sent. The app gives up much sooner. */
const val GESTURE_HOLD_MS = 60_000L

class Sender(private val identity: Identity, private val local: LocalInfo) {

    /** Runs a whole transfer on the calling thread and always returns a report. */
    fun send(req: SendRequest, listener: EngineListener?, control: Control = Control()): TransferReport {
        val total = req.files.sumOf { it.size }
        val meter = Meter(req.transferId, Direction.SEND, total, req.files.size, listener)
        var peer: PeerInfo? = null
        var outcome: Outcome
        var files: List<FileResult> = emptyList()
        try {
            files = run(req, listener, control, meter) { peer = it }
            outcome = if (files.all { it.ok }) Outcome.Completed else Outcome.Partial
        } catch (e: Throwable) {
            val k = (e as? NearboxException)?.kind
            outcome = when {
                k == NearboxException.Kind.DECLINED -> Outcome.Declined(e.message ?: "declined")
                k == NearboxException.Kind.PEER_PAUSED -> Outcome.Paused
                k == NearboxException.Kind.PEER_CANCELLED -> Outcome.Cancelled
                control.cancelled -> if (control.pause) Outcome.Paused else Outcome.Cancelled
                k == NearboxException.Kind.WRONG_PEER -> Outcome.Failed("the other device's identity changed")
                else -> Outcome.Failed(e.message ?: e.javaClass.simpleName)
            }
        }
        meter.emit(true)
        return TransferReport(req.transferId, Direction.SEND, peer, outcome, files, total, meter.transferred, meter.elapsedMs)
    }

    private fun run(req: SendRequest, listener: EngineListener?, control: Control, meter: Meter, onPeer: (PeerInfo) -> Unit): List<FileResult> {
        val tcp = Socket()
        control.onCancel { closeQuietly(tcp) }
        try {
            tcp.connect(InetSocketAddress(req.host, req.port), 10_000)
        } catch (e: Exception) {
            control.check()
            throw NearboxException("could not reach the other device (${e.message})", NearboxException.Kind.TIMEOUT)
        }
        tcp.tcpNoDelay = true
        val sock = Tls.context(identity).socketFactory.createSocket(tcp, req.host, req.port, true) as SSLSocket
        sock.enabledProtocols = arrayOf("TLSv1.3")
        sock.soTimeout = 15_000
        sock.startHandshake()
        sock.soTimeout = 0
        val peerId = Tls.peerId(sock) ?: throw NearboxException("no peer certificate")
        if (req.expectedId != null && !Crypto.eqHex(req.expectedId, peerId)) {
            closeQuietly(sock)
            throw NearboxException("wrong peer", NearboxException.Kind.WRONG_PEER)
        }
        val w = FrameWriter(sock.outputStream)
        val r = FrameReader(sock.inputStream, "nearbox-tx-read")
        try {
            val nonceA = Crypto.randomBytes(32)
            w.msg(LinkedHashMap<String, Any?>().apply {
                put("t", "hello"); put("v", Protocol.VERSION); put("name", local.name); put("dev", local.dev.wire)
                put("commit", Crypto.sha256Hex(nonceA)); req.qrToken?.let { put("token", it) }
            })
            val hello = r.nextMsg(60_000, "hello").m
            val nonceB = hello.str("nonce")
            if (hello.str("t") != "hello" || hello.long("v") != Protocol.VERSION || nonceB == null) throw NearboxException("expected hello")
            w.msg(mapOf("t" to "reveal", "nonce" to Crypto.hex(nonceA)))
            val sas = Crypto.sas(identity.deviceId, peerId, Crypto.hex(nonceA), nonceB) ?: throw NearboxException("bad nonce")
            val peer = PeerInfo(peerId, (hello.str("name") ?: "").filter { !it.isISOControl() }.take(64), DevType.parse(hello.str("dev")), req.host)
            onPeer(peer)
            listener?.onConnected(req.transferId, peer, sas)

            val offerMsg = linkedMapOf<String, Any?>("t" to "offer", "id" to req.transferId,
                "files" to req.files.map { mapOf("p" to it.rel, "s" to it.size, "m" to it.mtime) }, "dirs" to req.emptyDirs)
            req.text?.let { offerMsg["text"] = it }
            req.sync?.let { offerMsg["sync"] = it }
            if (req.chat) offerMsg["chat"] = true
            req.gesture?.let { offerMsg["gesture"] = mapOf("g" to it) }
            w.msg(offerMsg)
            // While waiting for approval, a user cancel sends a cancel message.
            control.onCancel {
                runCatching { w.msg(mapOf("t" to "cancel", "reason" to if (control.pause) "pause" else "user")) }
                closeQuietly(sock)
            }
            val ans = try { r.nextMsg(135_000, "approval on the other device") } catch (e: Exception) { control.check(); throw e }
            val accept = when (ans.t) {
                "accept" -> ans.m.list("files") ?: emptyList()
                "decline" -> throw NearboxException(ans.m.str("reason") ?: "declined", NearboxException.Kind.DECLINED)
                "cancel" -> throw peerCancel(ans)
                else -> throw NearboxException("expected accept")
            }
            if (accept.size != req.files.size) throw NearboxException("accept does not match the offer")
            // The send loop notices the cancel between chunks and tells the receiver; if the
            // network is stuck in a write, close the socket after a grace period.
            control.onCancel { Thread { Thread.sleep(2000); closeQuietly(sock) }.apply { isDaemon = true }.start() }
            listener?.onAccepted(req.transferId)

            val buf = ByteArray(Protocol.CHUNK)
            fun checkAll() {
                if (control.cancelled) {
                    runCatching { w.msg(mapOf("t" to "cancel", "reason" to if (control.pause) "pause" else "user")) }
                    control.check()
                }
                while (true) {
                    val f = r.next(0) ?: return
                    if (f is Frame.Msg && f.t == "claim" && req.gesture != null) { listener?.onGestureClaim(req.transferId); continue }
                    if (f is Frame.Msg && f.t == "cancel") throw peerCancel(f)
                    if (f is Frame.End) throw NearboxException(f.error?.message ?: "connection closed")
                    throw NearboxException("unexpected message while sending")
                }
            }
            var releaseSent = req.gesture == null
            fun maybeRelease() {
                if (!releaseSent && control.released) { releaseSent = true; w.msg(mapOf("t" to "release")) }
            }
            try {
                req.files.forEachIndexed { i, src ->
                    checkAll()
                    meter.currentFile = src.rel
                    @Suppress("UNCHECKED_CAST") val a = accept[i] as? Map<String, Any?> ?: emptyMap()
                    val ao = a.long("o") ?: 0L
                    val ah = a.str("h")
                    var offset = 0L
                    var hasher = Hasher()
                    if (ao > 0 && ao <= src.size && ah != null) {
                        runCatching {
                            val h = Hasher()
                            src.open(0).use { input ->
                                var left = ao
                                while (left > 0) {
                                    val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                                    if (n <= 0) throw NearboxException("file is shorter than expected")
                                    h.update(buf, 0, n); left -= n
                                }
                            }
                            if (Crypto.eqHex(h.peekHex(), ah)) { offset = ao; hasher = h }
                        }
                    }
                    w.msg(mapOf("t" to "file", "i" to i.toLong(), "o" to offset))
                    meter.skip(offset)
                    var left = src.size - offset
                    if (left > 0) {
                        src.open(offset).use { input ->
                            while (left > 0) {
                                val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                                if (n <= 0) throw NearboxException("${src.rel} got shorter while sending")
                                hasher.update(buf, 0, n)
                                w.data(buf, 0, n)
                                left -= n
                                meter.add(n.toLong())
                                checkAll()
                                maybeRelease()
                            }
                        }
                    }
                    w.msg(mapOf("t" to "end", "i" to i.toLong(), "h" to hasher.hex()))
                    meter.filesDone++
                    meter.emit(true)
                }
                // Gesture sharing: everything is there but hidden; wait for the user to pick this device.
                if (!releaseSent) {
                    val until = System.currentTimeMillis() + GESTURE_HOLD_MS
                    var nextPing = System.currentTimeMillis() + 15_000
                    while (!control.released) {
                        checkAll()
                        val now = System.currentTimeMillis()
                        if (now >= until) control.cancel(false)
                        if (now >= nextPing) { w.msg(mapOf("t" to "ping")); nextPing = now + 15_000 }
                        control.awaitRelease(100)
                    }
                    maybeRelease()
                }
                w.msg(mapOf("t" to "fin"))
            } catch (e: Exception) {
                if (e is NearboxException) throw e
                // A write error is often the receiver hanging up after a cancel: look for it.
                val end = System.currentTimeMillis() + 1500
                while (System.currentTimeMillis() < end) {
                    val f = r.next(100) ?: continue
                    if (f is Frame.Msg && f.t == "cancel") throw peerCancel(f)
                    if (f is Frame.End) break
                }
                control.check()
                throw e
            }
            var done = r.nextMsg(120_000, "the other device to confirm")
            // A late claim (palm shown just as we released) changes nothing.
            while (done.t == "claim") done = r.nextMsg(120_000, "the other device to confirm")
            if (done.t == "cancel") throw peerCancel(done)
            if (done.t != "done") throw NearboxException("expected done")
            val out = req.files.map { FileResult(it.rel, null, it.size, false, "missing") }.toMutableList()
            for (d in done.m.list("files") ?: emptyList()) {
                @Suppress("UNCHECKED_CAST") val m = d as? Map<String, Any?> ?: continue
                val i = m.long("i")?.toInt() ?: continue
                if (i !in out.indices) continue
                val ok = m["ok"] == true
                out[i] = out[i].copy(ok = ok, savedAs = m.str("name"), error = if (ok) null else (m.str("err") ?: "failed"))
            }
            return out
        } finally {
            control.onCancel(null)
            r.stop()
            closeQuietly(sock)
        }
    }

    private fun peerCancel(f: Frame.Msg) = NearboxException("cancelled on the other device",
        if (f.m.str("reason") == "pause") NearboxException.Kind.PEER_PAUSED else NearboxException.Kind.PEER_CANCELLED)
}
