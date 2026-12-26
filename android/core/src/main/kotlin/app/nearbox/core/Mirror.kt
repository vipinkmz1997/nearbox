package app.nearbox.core

import java.net.InetSocketAddress
import java.net.Socket
import java.util.ArrayDeque
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import javax.net.ssl.SSLSocket
import kotlin.concurrent.withLock

/**
 * Screen mirroring, phone to PC (view only, with sound). The phone connects and pairs like a
 * sender, offers `mirror` instead of files, and after the PC accepts streams media frames
 * (frame type 3): `kind u8 | flags u8 | pts u64 BE (microseconds) | data`.
 */
object MirrorWire {
    const val KIND_CONFIG = 1
    const val KIND_VIDEO = 2
    const val KIND_AUDIO = 3
    const val FLAG_KEY = 1
    const val MAX_MEDIA = 4 shl 20
    const val HDR = 10
    /** Sent when nothing else went out for this long, so the PC knows the phone is still there. */
    const val PING_MS = 2_000L
}

class MirrorRequest(
    val host: String,
    val port: Int,
    val transferId: String = Crypto.randomHex(16),
    val expectedId: String? = null,
    val qrToken: String? = null,
    val width: Int,
    val height: Int,
    val audio: Boolean,
    val rate: Int = 48_000,
    val channels: Int = 2,
)

class MirrorPacket(val kind: Int, val key: Boolean, val ptsUs: Long, val data: ByteArray)

/**
 * What waits to go out. When the network can't keep up, pictures are dropped rather than queued
 * (a late picture is useless), and the encoder is asked for a fresh key frame to recover.
 */
class MirrorQueue(
    private val maxVideoFrames: Int = 3,
    private val maxBytes: Int = 3 shl 20,
    /** About 200 ms of 48 kHz stereo sound. */
    private val maxAudioBytes: Int = 38_400,
) {
    private val lock = ReentrantLock()
    private val ready = lock.newCondition()
    private val q = ArrayDeque<MirrorPacket>()
    private var bytes = 0
    private var videoFrames = 0
    private var audioBytes = 0
    private var waitKey = false
    @Volatile var closed = false
        private set
    @Volatile var dropped = 0L
        private set
    /** Called (outside the lock) when a key frame is needed to recover from dropped pictures. */
    var onNeedKey: (() -> Unit)? = null

    /** Returns false if the packet was dropped. */
    fun offer(p: MirrorPacket): Boolean {
        var needKey = false
        val ok = lock.withLock {
            if (closed) return false
            when {
                p.kind == MirrorWire.KIND_CONFIG -> add(p)
                p.kind == MirrorWire.KIND_VIDEO && p.key -> {
                    // A key frame makes waiting pictures pointless: send it next.
                    if (videoFrames >= maxVideoFrames || bytes > maxBytes) removeWaitingPictures()
                    waitKey = false
                    add(p)
                }
                p.kind == MirrorWire.KIND_VIDEO -> {
                    if (waitKey) { dropped++; false }
                    else if (videoFrames >= maxVideoFrames || bytes + p.data.size > maxBytes) {
                        dropped++; waitKey = true; needKey = true; false
                    } else add(p)
                }
                else -> {
                    // Sound: drop the oldest when the network is behind, so it stays in step.
                    while (audioBytes + p.data.size > maxAudioBytes && removeOldestAudio()) dropped++
                    add(p)
                }
            }
        }
        if (needKey) onNeedKey?.let { runCatching { it() } }
        return ok
    }

    private fun add(p: MirrorPacket): Boolean {
        q.addLast(p)
        account(p, 1)
        ready.signal()
        return true
    }

    private fun account(p: MirrorPacket, sign: Int) {
        bytes += sign * p.data.size
        if (p.kind == MirrorWire.KIND_VIDEO) videoFrames += sign
        if (p.kind == MirrorWire.KIND_AUDIO) audioBytes += sign * p.data.size
    }

    private fun removeWaitingPictures() {
        val it = q.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (p.kind == MirrorWire.KIND_VIDEO) { it.remove(); account(p, -1); dropped++ }
        }
    }

    private fun removeOldestAudio(): Boolean {
        val it = q.iterator()
        while (it.hasNext()) {
            val p = it.next()
            if (p.kind == MirrorWire.KIND_AUDIO) { it.remove(); account(p, -1); return true }
        }
        return false
    }

    /** Next packet, or null after [timeoutMs] (or when closed). */
    fun take(timeoutMs: Long): MirrorPacket? = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (q.isEmpty() && !closed && left > 0) left = ready.awaitNanos(left)
        val p = q.pollFirst() ?: return null
        account(p, -1)
        p
    }

    fun close() = lock.withLock { closed = true; q.clear(); bytes = 0; videoFrames = 0; audioBytes = 0; ready.signalAll() }

    val size: Int get() = lock.withLock { q.size }
}

interface MirrorListener {
    fun onConnected(peer: PeerInfo, sas: String) {}
    /** The stream ended. [byPeer]: the PC stopped it (or went away) rather than this phone. */
    fun onEnded(reason: String, byPeer: Boolean) {}
}

/**
 * One mirroring connection. [MirrorSession.open] connects, pairs and waits for the PC to accept;
 * then [video] and [audio] queue packets that a writer thread sends.
 */
class MirrorSession private constructor(
    private val sock: SSLSocket,
    private val w: FrameWriter,
    private val r: FrameReader,
    val peer: PeerInfo,
    val sas: String,
    private val listener: MirrorListener?,
) {
    val queue = MirrorQueue()
    private val ended = AtomicBoolean(false)
    @Volatile var sentBytes = 0L
        private set
    @Volatile var sentPictures = 0L
        private set
    private val writer = Thread({ writeLoop() }, "nearbox-mirror-tx").apply { isDaemon = true }
    private val reader = Thread({ readLoop() }, "nearbox-mirror-rx").apply { isDaemon = true }

    val isEnded: Boolean get() = ended.get()

    companion object {
        /** Blocks until the PC accepts; throws [NearboxException] (kind DECLINED, TIMEOUT, ...) otherwise. */
        fun open(identity: Identity, local: LocalInfo, req: MirrorRequest, listener: MirrorListener?, control: Control): MirrorSession {
            val tcp = Socket()
            control.onCancel { closeQuietly(tcp) }
            try {
                tcp.connect(InetSocketAddress(req.host, req.port), 10_000)
            } catch (e: Exception) {
                control.check()
                throw NearboxException("could not reach the PC (${e.message})", NearboxException.Kind.TIMEOUT)
            }
            tcp.tcpNoDelay = true
            // Pictures are small and frequent: a bigger send buffer smooths Wi-Fi bursts.
            runCatching { tcp.sendBufferSize = 1 shl 20 }
            val sock = Tls.context(identity).socketFactory.createSocket(tcp, req.host, req.port, true) as SSLSocket
            var ok = false
            try {
                sock.enabledProtocols = arrayOf("TLSv1.3")
                sock.soTimeout = 15_000
                sock.startHandshake()
                sock.soTimeout = 0
                val peerId = Tls.peerId(sock) ?: throw NearboxException("no peer certificate")
                if (req.expectedId != null && !Crypto.eqHex(req.expectedId, peerId)) throw NearboxException("wrong peer", NearboxException.Kind.WRONG_PEER)
                val w = FrameWriter(sock.outputStream)
                val r = FrameReader(sock.inputStream, "nearbox-mirror-read")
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
                listener?.onConnected(peer, sas)
                w.msg(linkedMapOf("t" to "offer", "id" to req.transferId, "files" to emptyList<Any>(), "dirs" to emptyList<Any>(),
                    "mirror" to linkedMapOf("w" to req.width.toLong(), "h" to req.height.toLong(), "audio" to req.audio,
                        "rate" to req.rate.toLong(), "ch" to req.channels.toLong())))
                control.onCancel {
                    runCatching { w.msg(mapOf("t" to "cancel", "reason" to "user")) }
                    closeQuietly(sock)
                }
                val ans = try { r.nextMsg(135_000, "the PC to accept") } catch (e: Exception) { control.check(); throw e }
                when (ans.t) {
                    "accept" -> {}
                    "decline" -> throw NearboxException(ans.m.str("reason") ?: "declined", NearboxException.Kind.DECLINED)
                    "cancel" -> throw NearboxException("cancelled on the PC", NearboxException.Kind.PEER_CANCELLED)
                    else -> throw NearboxException("expected accept")
                }
                control.onCancel(null)
                val s = MirrorSession(sock, w, r, peer, sas, listener)
                s.writer.start()
                s.reader.start()
                ok = true
                return s
            } finally {
                if (!ok) { control.onCancel(null); closeQuietly(sock) }
            }
        }
    }

    /** Queues an encoded picture or parameter sets. Returns false if it was dropped. */
    fun video(config: Boolean, key: Boolean, ptsUs: Long, data: ByteArray): Boolean {
        if (data.size + MirrorWire.HDR > MirrorWire.MAX_MEDIA) return false
        return queue.offer(MirrorPacket(if (config) MirrorWire.KIND_CONFIG else MirrorWire.KIND_VIDEO, key, ptsUs, data))
    }

    /** Queues PCM sound (s16le, interleaved). */
    fun audio(ptsUs: Long, data: ByteArray): Boolean = queue.offer(MirrorPacket(MirrorWire.KIND_AUDIO, false, ptsUs, data))

    /** Stops from this phone: tells the PC and closes. */
    fun stop() {
        if (!ended.compareAndSet(false, true)) return
        queue.close()
        runCatching { w.msg(mapOf("t" to "fin")) }
        Thread { Thread.sleep(500); r.stop(); closeQuietly(sock) }.apply { isDaemon = true }.start()
        listener?.onEnded("stopped", byPeer = false)
    }

    private fun end(reason: String) {
        if (!ended.compareAndSet(false, true)) return
        queue.close()
        r.stop()
        closeQuietly(sock)
        listener?.onEnded(reason, byPeer = true)
    }

    private fun writeLoop() {
        try {
            while (!ended.get()) {
                val p = queue.take(MirrorWire.PING_MS)
                if (ended.get()) break
                if (p == null) { w.msg(mapOf("t" to "ping")); continue }
                w.media(p.kind, if (p.key) MirrorWire.FLAG_KEY else 0, p.ptsUs, p.data, 0, p.data.size)
                sentBytes += p.data.size
                if (p.kind == MirrorWire.KIND_VIDEO) sentPictures++
            }
        } catch (e: Exception) {
            end("connection lost")
        }
    }

    private fun readLoop() {
        while (!ended.get()) {
            when (val f = r.next(1_000)) {
                null -> continue
                is Frame.Msg -> if (f.t == "cancel") { end("stopped on the PC"); return } else if (f.t != "ping") { end("unexpected ${f.t}"); return }
                is Frame.Data -> { f.release(); end("unexpected data"); return }
                is Frame.End -> { end(if (f.error == null) "the PC closed the connection" else "connection lost"); return }
            }
        }
    }
}
