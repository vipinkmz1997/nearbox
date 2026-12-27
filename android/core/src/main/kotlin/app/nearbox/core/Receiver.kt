package app.nearbox.core

import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * TLS server that receives files (protocol section 4). One thread per connection.
 * [store] is asked for the destination each time an offer arrives, so the app can change it.
 */
class Receiver(
    private val identity: Identity,
    private val local: LocalInfo,
    private val store: () -> ReceiveStore,
    private val listener: EngineListener,
    val controls: Controls = Controls(),
) {
    private var server: SSLServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "nearbox-rx").apply { isDaemon = true } }
    private val limit = Semaphore(16)
    private val pending = ConcurrentHashMap.newKeySet<String>()
    @Volatile var port: Int = 0; private set

    /** Starts listening on [preferredPort], or any free port if it is taken. Returns the port. */
    fun start(preferredPort: Int = Protocol.TCP_PORT): Int {
        val factory = Tls.context(identity).serverSocketFactory
        val s = try {
            factory.createServerSocket().apply { reuseAddress = true; bind(InetSocketAddress(preferredPort)) }
        } catch (e: SocketException) {
            factory.createServerSocket(0)
        } as SSLServerSocket
        s.needClientAuth = true
        s.enabledProtocols = arrayOf("TLSv1.3")
        server = s
        port = s.localPort
        runCatching { store().cleanupOld() }
        Thread({ acceptLoop(s) }, "nearbox-accept").apply { isDaemon = true; start() }
        return port
    }

    fun stop() {
        closeQuietly(server)
        server = null
        port = 0
    }

    private fun acceptLoop(s: SSLServerSocket) {
        while (!s.isClosed) {
            val sock = try { s.accept() as SSLSocket } catch (e: Exception) { if (s.isClosed) return else continue }
            if (!limit.tryAcquire()) { closeQuietly(sock); continue }
            pool.execute {
                try { handle(sock) } catch (_: Throwable) {} finally { closeQuietly(sock); limit.release() }
            }
        }
    }

    private class Pairing(val peer: PeerInfo, val sas: String, val qrVerified: Boolean)

    private fun pair(sock: SSLSocket, r: FrameReader, w: FrameWriter, peerId: String): Pairing {
        val hello = r.nextMsg(60_000, "hello").m
        if (hello.str("t") != "hello" || hello.long("v") != Protocol.VERSION) throw NearboxException("expected hello")
        val commit = hello.str("commit") ?: throw NearboxException("missing commitment")
        val nonceB = Crypto.randomHex(32)
        w.msg(mapOf("t" to "hello", "v" to Protocol.VERSION, "name" to local.name, "dev" to local.dev.wire, "nonce" to nonceB))
        val reveal = r.nextMsg(60_000, "reveal").m
        val nonceA = reveal.str("nonce")?.takeIf { reveal.str("t") == "reveal" } ?: throw NearboxException("expected reveal")
        val na = Crypto.unhex(nonceA)
        if (na == null || na.size != 32 || !Crypto.eqHex(Crypto.sha256Hex(na), commit)) throw NearboxException("pairing commitment mismatch")
        val sas = Crypto.sas(peerId, identity.deviceId, nonceA, nonceB) ?: throw NearboxException("bad ids")
        val token = hello.str("token")
        val qr = token != null && local.qrToken.isNotEmpty() && Crypto.eqHex(token, local.qrToken)
        val name = (hello.str("name") ?: "").filter { !it.isISOControl() }.take(64)
        val addr = sock.inetAddress?.hostAddress ?: ""
        return Pairing(PeerInfo(peerId, name, DevType.parse(hello.str("dev")), addr), sas, qr)
    }

    private fun handle(sock: SSLSocket) {
        sock.tcpNoDelay = true
        sock.soTimeout = 15_000
        sock.startHandshake()
        sock.soTimeout = 0 // the reader thread uses queue timeouts instead
        val peerId = Tls.peerId(sock) ?: return
        val w = FrameWriter(sock.outputStream)
        val r = FrameReader(sock.inputStream, "nearbox-rx-read")
        var pendingKey: String? = null
        try {
            pendingKey = session(sock, r, w, peerId)
        } finally {
            pendingKey?.let { pending.remove(it) }
            r.stop()
        }
    }

    /** Returns the pending-offer key still held, if any. */
    private fun session(sock: SSLSocket, r: FrameReader, w: FrameWriter, peerId: String): String? {
        val p = pair(sock, r, w, peerId)
        val offer = r.nextMsg(60_000, "offer").m
        if (offer.str("t") != "offer") throw NearboxException("expected offer")
        val transferId = offer.str("id") ?: ""
        val wireFiles = offer.list("files") ?: emptyList()
        val wireDirs = offer.list("dirs") ?: emptyList()
        fun decline(reason: String) = w.msg(mapOf("t" to "decline", "reason" to reason))
        val text = offer["text"] as? String
        val rawSync = offer["sync"]
        val sync = (rawSync as? String)?.let { SafePaths.sanitize(it) }?.takeIf { '/' !in it }

        var valid = (wireFiles.isNotEmpty() || wireDirs.isNotEmpty() || !text.isNullOrEmpty()) &&
            (text == null || text.toByteArray().size <= Protocol.MAX_TEXT) && (rawSync == null || sync != null) && wireFiles.size <= Protocol.MAX_FILES &&
            wireDirs.size <= Protocol.MAX_DIRS && transferId.length == 32 && transferId.all { Character.digit(it, 16) >= 0 }
        // A chat message is text only.
        val chat = offer["chat"] == true
        // Gesture sharing: files only, and nothing is saved until the sender releases them.
        @Suppress("UNCHECKED_CAST") val rawGesture = offer["gesture"] as? Map<String, Any?>
        val gesture = rawGesture?.str("g")
        if (offer["gesture"] != null && (gesture == null || gesture.length !in 8..64 || !gesture.all { Character.digit(it, 16) >= 0 } ||
                wireFiles.isEmpty() || text != null || rawSync != null || chat)) valid = false
        if (chat && (wireFiles.isNotEmpty() || wireDirs.isNotEmpty() || rawSync != null || text == null || text.toByteArray().size > Protocol.MAX_CHAT)) valid = false
        val files = ArrayList<OfferFile>()
        val dirs = ArrayList<String>()
        if (valid) {
            for (f in wireFiles) {
                @Suppress("UNCHECKED_CAST") val m = f as? Map<String, Any?>
                val path = m?.str("p")?.let { SafePaths.sanitize(it) }
                val size = m?.long("s")
                if (path == null || size == null || size < 0 || (sync != null && !path.startsWith("$sync/"))) { valid = false; break }
                files.add(OfferFile(path, size, m.long("m") ?: 0))
            }
            for (d in wireDirs) {
                val path = (d as? String)?.let { SafePaths.sanitize(it) }
                if (path == null) { valid = false; break }
                dirs.add(path)
            }
        }
        val total = files.sumOf { it.size }
        fun report(o: Outcome, files: List<FileResult> = emptyList(), transferred: Long = 0, elapsed: Long = 0) =
            TransferReport(transferId, Direction.RECEIVE, p.peer, o, files, total, transferred, elapsed, if (o == Outcome.Completed) text else null)
        if (!valid) {
            decline("invalid")
            listener.onFinished(report(Outcome.Declined("invalid")))
            return null
        }
        if (!pending.add(peerId)) { decline("busy"); return null }
        var pendingKey: String? = peerId

        // The sender reconnected after its connection dropped, while our side of the old connection
        // hasn't noticed yet: end the old session (keeping its data) before looking at what we hold.
        if (controls.takeOver(transferId, peerId)) {
            val until = System.currentTimeMillis() + 5000
            while (controls.contains(transferId) && System.currentTimeMillis() < until) Thread.sleep(40)
        }

        val st = store()
        val session = st.open(peerId, transferId, files, dirs, sync != null)
        val existing = files.indices.map { runCatching { session.existing(it) }.getOrElse { Existing.None } }.toMutableList()
        val have = existing.mapIndexed { i, e ->
            when (e) { is Existing.Partial -> e.len; is Existing.Done -> files[i].size; else -> 0L }
        }
        val haveTotal = have.sum()
        val free = st.available()
        if (free >= 0 && free < total - haveTotal + (64L shl 20)) {
            decline("no_space")
            listener.onFinished(report(Outcome.Declined("no_space")))
            return pendingKey
        }

        // Ask the user, while watching for the sender giving up.
        val answer = CompletableFuture<Boolean>()
        listener.onOffer(IncomingOffer(transferId, p.peer, p.sas, p.qrVerified, files, dirs.size, total, haveTotal, text, sync, chat, gesture) { answer.complete(it) })
        val deadline = System.currentTimeMillis() + 120_000
        var accepted: Boolean? = null
        while (accepted == null) {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) {
                listener.onOfferWithdrawn(transferId)
                decline("timeout")
                return pendingKey
            }
            accepted = runCatching { answer.get(minOf(left, 200), TimeUnit.MILLISECONDS) }.getOrNull()
            if (accepted == null) {
                val f = r.next(0)
                if (f != null) {
                    if (f is Frame.Data) f.release()
                    listener.onOfferWithdrawn(transferId)
                    return pendingKey
                }
            }
        }
        if (accepted != true) {
            decline("declined")
            listener.onFinished(report(Outcome.Declined("declined")))
            return pendingKey
        }
        pending.remove(peerId)
        pendingKey = null

        w.msg(mapOf("t" to "accept", "files" to existing.mapIndexed { i, e ->
            when (e) {
                is Existing.Partial -> mapOf("o" to have[i], "h" to e.hasher.peekHex())
                is Existing.Done -> mapOf("o" to have[i], "h" to e.hash)
                else -> mapOf("o" to 0L)
            }
        }))
        val control = controls.register(transferId, peerId)
        listener.onStarted(transferId, p.peer, Direction.RECEIVE, total, files.size)
        val meter = Meter(transferId, Direction.RECEIVE, total, files.size, listener)
        control.onCancel {
            // A newer connection took over: this one is dead, just close it.
            if (control.superseded) { closeQuietly(sock); return@onCancel }
            // Tell the sender; the receive loop then drains briefly before the socket closes, so the
            // message isn't lost to a connection reset. A stuck connection is closed after a grace period.
            runCatching { w.msg(mapOf("t" to "cancel", "reason" to if (control.pause) "pause" else "user")) }
            Thread { Thread.sleep(3000); closeQuietly(sock) }.apply { isDaemon = true }.start()
        }
        // Gesture sharing: the user here showed an open palm or pressed Catch.
        if (gesture != null) control.onClaim { runCatching { w.msg(mapOf("t" to "claim")) } }
        var outcome: Outcome
        var results: List<FileResult> = emptyList()
        try {
            results = receiveData(r, w, session, existing, files, control, meter, gesture != null)
            val allOk = results.all { it.ok }
            if (allOk) session.complete()
            outcome = if (allOk) Outcome.Completed else Outcome.Partial
        } catch (e: Throwable) {
            if (control.cancelled && !control.superseded) {
                val end = System.currentTimeMillis() + 2000
                while (System.currentTimeMillis() < end) {
                    when (val f = r.next(100)) { is Frame.Data -> f.release(); is Frame.End -> break; else -> {} }
                }
            }
            outcome = when {
                control.cancelled -> { if (!control.pause) session.discardAll(); if (control.pause) Outcome.Paused else Outcome.Cancelled }
                e is NearboxException && e.kind == NearboxException.Kind.PEER_PAUSED -> Outcome.Paused
                e is NearboxException && e.kind == NearboxException.Kind.PEER_CANCELLED -> { session.discardAll(); Outcome.Cancelled }
                else -> {
                    // A held gesture copy that never got released was never shared: leave nothing.
                    if (gesture != null) session.discardAll()
                    Outcome.Failed(e.message ?: e.javaClass.simpleName)
                }
            }
            if (gesture != null && outcome == Outcome.Paused) session.discardAll()
        } finally {
            control.onCancel(null)
            control.onClaim(null)
        }
        if (control.superseded) {
            // The newer connection carries on with this transfer and reports the outcome.
            controls.remove(transferId, control)
            return pendingKey
        }
        meter.emit(true)
        listener.onFinished(report(outcome, results, meter.transferred, meter.elapsedMs))
        // Removed only after the report, so a reconnecting sender that waits for this session sees events in order.
        controls.remove(transferId, control)
        return pendingKey
    }

    private fun receiveData(
        r: FrameReader,
        w: FrameWriter,
        session: ReceiveSession,
        existing: MutableList<Existing>,
        files: List<OfferFile>,
        control: Control,
        meter: Meter,
        gesture: Boolean = false,
    ): List<FileResult> {
        val results = arrayOfNulls<FileResult>(files.size)
        // Gesture sharing: complete, checked files waiting for the sender's release (index to hash).
        var released = !gesture
        val held = ArrayList<Pair<Int, String>>()
        var curI = -1
        var out: OutputStream? = null
        var hasher = Hasher()
        var remaining = 0L
        var done: Existing.Done? = null
        try {
            while (true) {
                var f: Frame? = null
                var waited = 0L
                while (f == null) {
                    control.check()
                    f = r.next(250)
                    waited += 250
                    if (f == null && waited >= 60_000) throw NearboxException("timed out waiting for data", NearboxException.Kind.TIMEOUT)
                }
                control.check()
                when (f) {
                    is Frame.End -> { control.check(); throw NearboxException(f.error?.message ?: "connection closed") }
                    is Frame.Data -> {
                        try {
                            val o = out
                            if (curI < 0 || o == null || f.len > remaining) throw NearboxException("unexpected data")
                            o.write(f.buf, 0, f.len)
                            hasher.update(f.buf, 0, f.len)
                            remaining -= f.len
                            meter.add(f.len.toLong())
                        } finally { f.release() }
                    }
                    is Frame.Msg -> when (f.t) {
                        "file" -> {
                            val i = f.m.long("i")?.toInt() ?: -1
                            val o = f.m.long("o") ?: -1
                            if (curI >= 0 || i !in files.indices || results[i] != null) throw NearboxException("unexpected file header")
                            val size = files[i].size
                            if (o < 0 || o > size) throw NearboxException("bad offset")
                            meter.currentFile = files[i].path
                            val ex = existing[i]
                            existing[i] = Existing.None
                            done = null
                            when {
                                ex is Existing.Done && o == size -> { done = ex; meter.skip(size); remaining = 0 }
                                ex is Existing.Partial && o == ex.len && o > 0 -> {
                                    meter.skip(o); hasher = ex.hasher; out = session.openWrite(i, o); remaining = size - o
                                }
                                o == 0L -> { hasher = Hasher(); out = session.openWrite(i, 0); remaining = size }
                                else -> throw NearboxException("offset does not match what we hold")
                            }
                            curI = i
                            meter.emit(true)
                        }
                        "end" -> {
                            val i = f.m.long("i")?.toInt() ?: -1
                            val h = f.m.str("h") ?: ""
                            if (curI != i || remaining != 0L) throw NearboxException("file ended early")
                            val size = files[i].size
                            val d = done
                            results[i] = if (d != null) {
                                if (Crypto.eqHex(d.hash, h)) FileResult(files[i].path, d.name, size, true, null)
                                else FileResult(files[i].path, null, size, false, "hash_mismatch")
                            } else {
                                out?.close(); out = null
                                val got = hasher.hex()
                                if (Crypto.eqHex(got, h) && !released) {
                                    // Checked, but stays hidden until released.
                                    held.add(i to got)
                                    FileResult(files[i].path, null, size, true, null)
                                } else if (Crypto.eqHex(got, h)) {
                                    try { FileResult(files[i].path, session.finalize(i, got), size, true, null) } catch (e: Exception) {
                                        FileResult(files[i].path, null, size, false, "save_failed: ${e.message}")
                                    }
                                } else {
                                    session.discard(i)
                                    FileResult(files[i].path, null, size, false, "hash_mismatch")
                                }
                            }
                            curI = -1; done = null
                            meter.filesDone++
                            meter.emit(true)
                        }
                        "release" -> {
                            if (released) throw NearboxException("unexpected release")
                            released = true
                            for ((i, hash) in held) {
                                val size = files[i].size
                                results[i] = try { FileResult(files[i].path, session.finalize(i, hash), size, true, null) } catch (e: Exception) {
                                    FileResult(files[i].path, null, size, false, "save_failed: ${e.message}")
                                }
                            }
                            held.clear()
                        }
                        "ping" -> if (!gesture) throw NearboxException("unexpected ping")
                        "fin" -> {
                            if (!released) throw NearboxException("finished before the file was released")
                            if (curI >= 0 || results.any { it == null }) throw NearboxException("finished before all files were sent")
                            runCatching { session.createDirs() }
                            val list = results.map { it!! }
                            w.msg(mapOf("t" to "done", "files" to list.mapIndexed { i, x ->
                                LinkedHashMap<String, Any?>().apply {
                                    put("i", i.toLong()); put("ok", x.ok)
                                    x.savedAs?.let { put("name", it) }; x.error?.let { put("err", it) }
                                }
                            }))
                            return list
                        }
                        "cancel" -> {
                            val pause = f.m.str("reason") == "pause"
                            throw NearboxException("cancelled on the other device",
                                if (pause) NearboxException.Kind.PEER_PAUSED else NearboxException.Kind.PEER_CANCELLED)
                        }
                        else -> throw NearboxException("unexpected ${f.t}")
                    }
                }
            }
        } finally {
            runCatching { out?.close() }
        }
    }
}
