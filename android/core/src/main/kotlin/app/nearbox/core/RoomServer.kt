package app.nearbox.core

import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Room broadcast: a small read-only web server that lists the files this device shares and serves
 * them by number, so anyone nearby can pick and download them in a browser, with no app needed.
 * Only the chosen files can be reached (by index, never by path), and only under `/r/<token>/`.
 * The page is the same file the Windows app serves (protocol/room/index.html).
 */
class RoomServer(val name: String, files: List<SendSource>) {
    val files: List<SendSource> = files.take(MAX_FILES)
    val token: String = Crypto.randomHex(16)
    val bytes: Long = this.files.sumOf { it.size }
    var port = 0
        private set

    /** Files downloaded to the end. */
    val downloads = AtomicLong()
    /** Bytes sent. */
    val sent = AtomicLong()
    /** Downloads running now. */
    val active = AtomicInteger()
    private val visitors = Collections.synchronizedSet(HashSet<String>())
    val visitorCount: Int get() = visitors.size

    private var server: ServerSocket? = null
    @Volatile private var running = false
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "nearbox-room").apply { isDaemon = true } }
    private val limit = Semaphore(64)

    fun url(ip: String) = "http://$ip:$port/r/$token/"
    fun ad() = RoomAd(name.take(40), port, token, files.size.toLong())

    fun start(preferredPort: Int = Protocol.ROOM_PORT): Int {
        val s = ServerSocket()
        s.reuseAddress = true
        try { s.bind(InetSocketAddress(preferredPort)) } catch (_: Exception) { s.bind(InetSocketAddress(0)) }
        server = s
        port = s.localPort
        running = true
        Thread({ acceptLoop(s) }, "nearbox-room-accept").apply { isDaemon = true; start() }
        return port
    }

    fun stop() {
        running = false
        closeQuietly(server)
        pool.shutdownNow()
    }

    private fun acceptLoop(s: ServerSocket) {
        while (running) {
            val c = try { s.accept() } catch (_: Exception) { if (!running) return else continue }
            if (!Net.isLocal(c.inetAddress)) { closeQuietly(c); continue }
            if (!limit.tryAcquire()) { closeQuietly(c); continue }
            try {
                pool.execute { try { handle(c) } catch (_: Throwable) {} finally { closeQuietly(c); limit.release() } }
            } catch (_: Exception) { closeQuietly(c); limit.release() }
        }
    }

    private class Request(val method: String, val path: String, val range: String?, val ifRange: String?)

    private fun readHead(input: InputStream): Request? {
        val buf = java.io.ByteArrayOutputStream()
        var last = 0
        while (true) {
            val b = input.read()
            if (b < 0) return null
            buf.write(b)
            last = (last shl 8) or b
            if (last == 0x0d0a0d0a) break
            if (buf.size() > 16 * 1024) return null
        }
        val lines = buf.toString("ISO-8859-1").split("\r\n")
        val first = lines.firstOrNull()?.split(' ') ?: return null
        if (first.size < 2) return null
        var range: String? = null
        var ifRange: String? = null
        for (l in lines.drop(1)) {
            val i = l.indexOf(':')
            if (i <= 0) continue
            when (l.substring(0, i).trim().lowercase()) {
                "range" -> range = l.substring(i + 1).trim()
                "if-range" -> ifRange = l.substring(i + 1).trim()
            }
        }
        return Request(first[0], first[1].substringBefore('?').substringBefore('#'), range, ifRange)
    }

    private fun simple(out: OutputStream, status: String, type: String, body: ByteArray, headOnly: Boolean, extra: String = "") {
        out.write(("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n$SECURITY$extra\r\n").toByteArray(Charsets.ISO_8859_1))
        if (!headOnly) out.write(body)
        out.flush()
    }

    private fun handle(sock: Socket) {
        sock.soTimeout = 15_000
        sock.tcpNoDelay = true
        val input = sock.getInputStream()
        val out = sock.getOutputStream()
        val req = readHead(input) ?: return
        sock.soTimeout = 60_000
        val headOnly = req.method == "HEAD"
        if (req.method != "GET" && !headOnly) { simple(out, "405 Method Not Allowed", "text/plain", ByteArray(0), false, "Allow: GET, HEAD\r\n"); return }
        val parts = req.path.trimStart('/').split('/', limit = 4)
        val ok = parts.size >= 2 && parts[0] == "r" && parts[1].length == token.length && Crypto.eqHex(parts[1], token)
        if (!ok) { simple(out, "404 Not Found", "text/html; charset=utf-8", CLOSED, headOnly); return }
        val who = sock.inetAddress?.hostAddress ?: ""
        when {
            parts.size == 2 -> simple(out, "301 Moved Permanently", "text/plain", ByteArray(0), headOnly, "Location: /r/$token/\r\n")
            parts[2] == "" && parts.size == 3 -> {
                visitors.add(who)
                simple(out, "200 OK", "text/html; charset=utf-8", PAGE, headOnly,
                    "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; img-src data:\r\n")
            }
            parts[2] == "list" && parts.size == 3 -> {
                visitors.add(who)
                val body = Json.write(mapOf("name" to name, "files" to files.mapIndexed { i, f -> mapOf("i" to i.toLong(), "p" to f.rel, "s" to f.size) }))
                simple(out, "200 OK", "application/json", body.toByteArray(Charsets.UTF_8), headOnly)
            }
            parts[2] == "f" && parts.size == 4 -> {
                val f = parts[3].substringBefore('/').toIntOrNull()?.let { files.getOrNull(it) }
                if (f == null) simple(out, "404 Not Found", "text/plain", "not found".toByteArray(), headOnly) else serve(out, f, req, headOnly)
            }
            else -> simple(out, "404 Not Found", "text/plain", "not found".toByteArray(), headOnly)
        }
    }

    private fun serve(out: OutputStream, f: SendSource, req: Request, headOnly: Boolean) {
        val size = f.size
        val etag = "\"${size.toString(16)}-${f.mtime.toString(16)}\""
        val lastMod = httpDate(f.mtime)
        val base = f.rel.substringAfterLast('/')
        val ascii = base.map { if ((it in ' '..'~') && it != '"' && it != '\\') it else '_' }.joinToString("")
        val enc = URLEncoder.encode(base, "UTF-8").replace("+", "%20")
        val rangeOk = req.ifRange == null || req.ifRange == etag || req.ifRange == lastMod
        val range = if (rangeOk && req.range != null) parseRange(req.range, size) ?: run {
            out.write("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$size\r\nContent-Length: 0\r\n$SECURITY\r\n".toByteArray(Charsets.ISO_8859_1))
            return
        } else null
        val start = range?.first ?: 0L
        val end = range?.second ?: (size - 1)
        val len = if (size == 0L) 0L else end - start + 1
        val status = if (range != null) "206 Partial Content" else "200 OK"
        val cr = if (range != null) "Content-Range: bytes $start-$end/$size\r\n" else ""
        val head = "HTTP/1.1 $status\r\nContent-Type: application/octet-stream\r\nContent-Length: $len\r\n$cr" +
            "Content-Disposition: attachment; filename=\"$ascii\"; filename*=UTF-8''$enc\r\n" +
            "ETag: $etag\r\nLast-Modified: $lastMod\r\nAccept-Ranges: bytes\r\nX-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        if (headOnly || len == 0L) { out.flush(); if (len == 0L && !headOnly) downloads.incrementAndGet(); return }
        active.incrementAndGet()
        var left = len
        try {
            f.open(start).use { inp ->
                val buf = ByteArray(256 * 1024)
                while (left > 0) {
                    val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    left -= n
                    sent.addAndGet(n.toLong())
                }
            }
            out.flush()
        } finally {
            active.decrementAndGet()
        }
        if (left == 0L && end + 1 == size) downloads.incrementAndGet()
    }

    companion object {
        const val MAX_FILES = 20_000
        private const val SECURITY = "X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nCache-Control: no-store\r\nConnection: close\r\n"
        private val PAGE: ByteArray by lazy {
            RoomServer::class.java.getResourceAsStream("/app/nearbox/core/room.html")?.use { it.readBytes() }
                ?: "<!doctype html><title>Nearbox room</title><p>Nearbox room".toByteArray()
        }
        private val CLOSED = ("<!doctype html><meta charset=utf-8><meta name=viewport content='width=device-width'><title>Nearbox</title>" +
            "<body style='font:16px system-ui;padding:40px;text-align:center'><h2>This room isn't open</h2><p>Ask the person sharing to show you the code again.</p>").toByteArray()

        /** `bytes=a-b`, `bytes=a-` or `bytes=-n` for a file of [size] bytes; null if it can't be served. */
        fun parseRange(v: String, size: Long): Pair<Long, Long>? {
            val r = v.removePrefix("bytes=").takeIf { v.startsWith("bytes=") }?.trim() ?: return null
            if (',' in r || size <= 0) return null
            val dash = r.indexOf('-').takeIf { it >= 0 } ?: return null
            val a = r.substring(0, dash)
            val b = r.substring(dash + 1)
            val (start, end) = if (a.isEmpty()) {
                val n = b.toLongOrNull() ?: return null
                if (n <= 0) return null
                maxOf(0, size - n) to size - 1
            } else {
                val s = a.toLongOrNull() ?: return null
                val e = if (b.isEmpty()) size - 1 else (b.toLongOrNull() ?: return null).coerceAtMost(size - 1)
                s to e
            }
            return if (start in 0..end && end < size) start to end else null
        }

        fun httpDate(ms: Long): String = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss 'GMT'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("GMT") }.format(Date(ms))
    }
}
