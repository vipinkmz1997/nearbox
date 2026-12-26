package app.nearbox.core

import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.security.Principal
import java.security.PrivateKey
import java.security.cert.X509Certificate
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManager
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager

/** TLS 1.3 with mutual self-signed certificates (identity = public key hash). */
object Tls {
    fun context(id: Identity): SSLContext {
        val km = object : X509ExtendedKeyManager() {
            private fun ec(t: String?) = t == null || t.startsWith("EC")
            override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = if (ec(keyType)) arrayOf("nb") else null
            override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) =
                if (keyType == null || keyType.any { ec(it) }) "nb" else null
            override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) = if (ec(keyType)) arrayOf("nb") else null
            override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) = if (ec(keyType)) "nb" else null
            override fun chooseEngineClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, engine: SSLEngine?) =
                if (keyType == null || keyType.any { ec(it) }) "nb" else null
            override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) = if (ec(keyType)) "nb" else null
            override fun getCertificateChain(alias: String?): Array<X509Certificate> = arrayOf(id.cert)
            override fun getPrivateKey(alias: String?): PrivateKey = id.privateKey
        }
        val tm = object : X509ExtendedTrustManager() {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, socket: Socket?) {}
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?, engine: SSLEngine?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        return SSLContext.getInstance("TLSv1.3").apply { init(arrayOf<KeyManager>(km), arrayOf<TrustManager>(tm), null) }
    }

    fun peerId(s: SSLSocket): String? = runCatching {
        Der.deviceIdFromCert(s.session.peerCertificates[0].encoded)
    }.getOrNull()
}

/** Frame layer: `type u8 | length u32 BE | payload`. Writes are serialised with a lock. */
class FrameWriter(out: OutputStream) {
    private val o = BufferedOutputStream(out, 64 * 1024)
    private val hdr = ByteArray(5)

    @Synchronized
    fun msg(m: Map<String, Any?>) {
        val body = Json.write(m).toByteArray(Charsets.UTF_8)
        header(1, body.size)
        o.write(body)
        o.flush()
    }

    @Synchronized
    fun data(b: ByteArray, off: Int, len: Int) {
        header(2, len)
        o.write(b, off, len)
    }

    /** A mirroring frame (type 3): kind, flags, presentation time in microseconds, then the data. */
    @Synchronized
    fun media(kind: Int, flags: Int, ptsUs: Long, b: ByteArray, off: Int, len: Int) {
        header(3, len + 10)
        o.write(kind); o.write(flags)
        for (i in 7 downTo 0) o.write((ptsUs ushr (8 * i)).toInt() and 0xff)
        o.write(b, off, len)
        o.flush()
    }

    @Synchronized
    fun flush() = o.flush()

    private fun header(t: Int, len: Int) {
        hdr[0] = t.toByte()
        hdr[1] = (len ushr 24).toByte(); hdr[2] = (len ushr 16).toByte(); hdr[3] = (len ushr 8).toByte(); hdr[4] = len.toByte()
        o.write(hdr)
    }
}

sealed class Frame {
    class Msg(val m: Map<String, Any?>) : Frame() {
        val t: String get() = m.str("t") ?: ""
    }
    /** File data in a pooled buffer: call [release] when done with it. */
    class Data(val buf: ByteArray, val len: Int, private val pool: ArrayBlockingQueue<ByteArray>) : Frame() {
        fun release() { pool.offer(buf) }
    }
    class End(val error: Throwable?) : Frame()
}

/**
 * Reads frames on its own thread into a small queue, so the consumer can wait with timeouts,
 * notice a cancel while waiting for the user, and overlap network reads with disk writes.
 */
class FrameReader(input: InputStream, name: String) {
    private val din = DataInputStream(input)
    private val pool = ArrayBlockingQueue<ByteArray>(4).apply { repeat(4) { offer(ByteArray(Protocol.CHUNK)) } }
    private val queue = ArrayBlockingQueue<Frame>(8)
    private val thread = Thread({ loop() }, name).apply { isDaemon = true; start() }

    private fun loop() {
        try {
            while (true) {
                val t = din.readUnsignedByte()
                val len = din.readInt()
                when (t) {
                    1 -> {
                        if (len < 0 || len > Protocol.MAX_JSON) throw NearboxException("control message too large")
                        val body = ByteArray(len)
                        din.readFully(body)
                        queue.put(Frame.Msg(Json.parseObject(String(body, Charsets.UTF_8))))
                    }
                    2 -> {
                        if (len <= 0 || len > Protocol.CHUNK) throw NearboxException("bad data frame length")
                        val buf = pool.take()
                        din.readFully(buf, 0, len)
                        queue.put(Frame.Data(buf, len, pool))
                    }
                    else -> throw NearboxException("unknown frame type $t")
                }
            }
        } catch (e: InterruptedException) {
            queue.offer(Frame.End(e))
        } catch (e: EOFException) {
            queue.offer(Frame.End(null))
        } catch (e: Throwable) {
            queue.offer(Frame.End(e))
        }
    }

    /** Next frame, or null on timeout. */
    fun next(timeoutMs: Long): Frame? = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)

    fun nextMsg(timeoutMs: Long, what: String): Frame.Msg = when (val f = next(timeoutMs)) {
        null -> throw NearboxException("timed out waiting for $what", NearboxException.Kind.TIMEOUT)
        is Frame.Msg -> f
        is Frame.Data -> { f.release(); throw NearboxException("unexpected data") }
        is Frame.End -> throw NearboxException(f.error?.message ?: "connection closed")
    }

    fun stop() = thread.interrupt()
}

/** Rate-limited progress with a sliding-window speed. */
class Meter(
    private val transferId: String,
    private val direction: Direction,
    val bytesTotal: Long,
    val filesTotal: Int,
    private val listener: EngineListener?,
) {
    var transferred = 0L; private set
    var base = 0L; private set
    var filesDone = 0
    var currentFile = ""
    private val started = System.nanoTime()
    private var lastEmit = 0L
    private val samples = ArrayDeque<LongArray>().apply { addLast(longArrayOf(started, 0)) }

    fun add(n: Long) { transferred += n; emit(false) }
    fun skip(n: Long) { base += n }
    val elapsedMs: Long get() = (System.nanoTime() - started) / 1_000_000

    fun speed(): Double {
        val f = samples.first(); val l = samples.last()
        val dt = (l[0] - f[0]) / 1e9
        if (dt < 0.2) {
            val total = (System.nanoTime() - started) / 1e9
            return if (total > 0) transferred / total else 0.0
        }
        return (l[1] - f[1]) / dt
    }

    fun emit(force: Boolean) {
        val now = System.nanoTime()
        if (!force && now - lastEmit < 100_000_000L) return
        lastEmit = now
        samples.addLast(longArrayOf(now, transferred))
        while (samples.size > 2 && now - samples.first()[0] > 2_000_000_000L) samples.removeFirst()
        listener?.onProgress(Progress(transferId, direction, base + transferred, bytesTotal, filesDone, filesTotal, currentFile, speed()))
    }
}
