package app.nearbox.core

import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Browser link: a small web server on the phone, so a computer with no Nearbox installed can
 * open `http://<phone ip>:<port>/` in any browser and move files both ways.
 *
 * - Every browser must be allowed on the phone first (the phone shows the browser, its address
 *   and a 4-digit code that the page shows too). Until then it can only ask.
 * - An allowed browser is remembered by a random session cookie (HttpOnly, SameSite=Strict)
 *   for as long as this server runs, and only from the address it was allowed at, so a copied
 *   cookie is no use from another device.
 * - Limits per address (connections, requests to connect, browsers waiting) keep one device on
 *   the Wi-Fi from filling the phone with requests or questions.
 * - Requests must name the phone by its IP address (stops DNS rebinding) and writes must come
 *   from the page itself (Origin check).
 * - The computer downloads only the files the phone added, by number, with resume (Range).
 * - The computer uploads files in pieces (`PUT /api/up/<id>?o=<offset>`); a dropped connection
 *   resumes from what the phone already has. Files are saved through [store], never overwriting.
 */
class LinkServer(
    val name: String,
    private val store: ReceiveStore,
    private val listener: Listener = object : Listener {},
) {
    interface Listener {
        /** A browser asks to connect: call [allow] or [block]. */
        fun onVisitor(v: Visitor) {}
        /** A file from a browser was saved as [savedAs] (relative to the receive folder). */
        fun onReceived(v: Visitor, path: String, savedAs: String, size: Long) {}
        /** Anything else changed (for screens that show the state). */
        fun onChanged() {}
    }

    class Visitor internal constructor(val id: String, val ip: String, val agent: String, val code: String) {
        /** waiting | allowed | blocked */
        @Volatile var state = "waiting"
            internal set
        @Volatile var lastSeen = System.currentTimeMillis()
            internal set
        val received = AtomicInteger()
        val downloaded = AtomicInteger()
        /** The page is open (it asks the phone at least every 20 s). */
        val connected: Boolean get() = System.currentTimeMillis() - lastSeen < 35_000
    }

    class Shared internal constructor(val id: Long, val src: SendSource)

    class Upload internal constructor(
        val id: String, val visitor: Visitor, val path: String, val size: Long,
        internal val session: ReceiveSession, internal var hasher: Hasher, have: Long,
    ) {
        @Volatile var have = have
            internal set
        @Volatile var done = false
            internal set
        @Volatile var savedAs: String? = null
            internal set
        @Volatile var lastMs = System.currentTimeMillis()
            internal set
        internal val lock = Any()
    }

    private val visitorMap = ConcurrentHashMap<String, Visitor>()
    private val blockedIps = ConcurrentHashMap.newKeySet<String>()
    private val sharedList = CopyOnWriteArrayList<Shared>()
    private val nextShared = AtomicLong()
    private val uploadMap = ConcurrentHashMap<String, Upload>()

    /** Browsers that opened the link (waiting, allowed or blocked), oldest first. */
    val visitors: List<Visitor> get() = visitorMap.values.sortedBy { order[it.id] ?: 0 }
    private val order = ConcurrentHashMap<String, Long>()
    private val orderNext = AtomicLong()
    /** Files the phone offers to the computer. */
    val shared: List<Shared> get() = sharedList.toList()
    /** Files coming from the computer: in progress, and finished in the last minutes. */
    val uploads: List<Upload> get() = uploadMap.values.sortedBy { it.lastMs }
    /** Bytes the computer downloaded, files downloaded to the end, files received. */
    val sentBytes = AtomicLong()
    val downloads = AtomicLong()
    val receivedFiles = AtomicLong()

    var port = 0
        private set
    @Volatile private var running = false
    private var server: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r, "nearbox-link").apply { isDaemon = true } }
    private val limit = Semaphore(64)
    private val perIp = ConcurrentHashMap<String, AtomicInteger>()
    private val hellos = ConcurrentHashMap<String, ArrayDeque<Long>>()
    /** Last time an allowed browser used the link, or a file moved (ms). */
    @Volatile var lastActive = System.currentTimeMillis()
        private set
    private val revLock = Object()
    @Volatile private var rev = 0L

    fun url(ip: String) = if (port == 80) "http://$ip/" else "http://$ip:$port/"

    fun start(preferredPort: Int = Protocol.LINK_PORT): Int {
        val s = ServerSocket()
        s.reuseAddress = true
        try { s.bind(InetSocketAddress(preferredPort)) } catch (_: Exception) { s.bind(InetSocketAddress(0)) }
        server = s
        port = s.localPort
        running = true
        Thread({ acceptLoop(s) }, "nearbox-link-accept").apply { isDaemon = true; start() }
        return port
    }

    fun stop() {
        running = false
        bump(notify = false)
        runCatching { server?.close() }
        pool.shutdownNow()
    }

    // ---------------------------------------------------------------- phone side

    fun allow(id: String) { visitorMap[id]?.let { it.state = "allowed"; bump() } }

    /** Refuses a browser (waiting or allowed); its address can't ask again while this link runs. */
    fun block(id: String) {
        val v = visitorMap[id] ?: return
        v.state = "blocked"
        blockedIps.add(v.ip)
        uploadMap.values.filter { it.visitor === v && !it.done }.forEach { uploadMap.remove(it.id) }
        bump()
    }

    fun share(files: List<SendSource>) {
        val room = MAX_SHARED - sharedList.size
        if (room <= 0) return
        sharedList.addAll(files.take(room).map { Shared(nextShared.getAndIncrement(), it) })
        bump()
    }

    fun unshare(id: Long) { sharedList.removeIf { it.id == id }; bump() }
    fun unshareAll() { sharedList.clear(); bump() }

    /** Browsers waiting for an answer (ones that stopped asking are dropped). */
    fun waiting(): List<Visitor> {
        expire()
        return visitors.filter { it.state == "waiting" }
    }

    private fun expire() {
        val now = System.currentTimeMillis()
        var changed = false
        for (v in visitorMap.values) if (v.state == "waiting" && now - v.lastSeen > 45_000) { visitorMap.remove(v.id); changed = true }
        for (u in uploadMap.values) {
            if (u.done && now - u.lastMs > 5 * 60_000) uploadMap.remove(u.id)
            // Stalled for 10 minutes: forget it here (the data stays and resumes if the browser asks again).
            else if (!u.done && now - u.lastMs > 10 * 60_000) uploadMap.remove(u.id)
        }
        if (changed) bump()
    }

    private fun bump(notify: Boolean = true) {
        synchronized(revLock) { rev++; revLock.notifyAll() }
        if (notify) runCatching { listener.onChanged() }
    }

    // ---------------------------------------------------------------- HTTP

    private fun acceptLoop(s: ServerSocket) {
        while (running) {
            val c = try { s.accept() } catch (_: Exception) { if (!running) return else continue }
            // Only devices on a local network: a phone on mobile data or with a public IPv6
            // address must not show its page to the internet.
            if (!Net.isLocal(c.inetAddress)) { runCatching { c.close() }; continue }
            val ip = c.inetAddress?.hostAddress ?: ""
            val mine = perIp.computeIfAbsent(ip) { AtomicInteger() }
            if (blockedIps.contains(ip) && visitorMap.values.none { it.ip == ip && it.state == "allowed" }) {
                // Turned away: answer quickly and cheaply.
                if (mine.get() >= 2 || !limit.tryAcquire()) { runCatching { c.close() }; continue }
            } else if (mine.get() >= MAX_PER_IP || !limit.tryAcquire()) { runCatching { c.close() }; continue }
            mine.incrementAndGet()
            fun done() { runCatching { c.close() }; limit.release(); mine.decrementAndGet() }
            try {
                pool.execute { try { handle(c) } catch (_: Throwable) {} finally { done() } }
            } catch (_: Exception) { done() }
        }
    }

    private class Req(val method: String, val path: String, val query: Map<String, String>, val headers: Map<String, String>) {
        fun header(n: String) = headers[n]
        fun cookie(n: String): String? = headers["cookie"]?.split(';')?.map { it.trim() }
            ?.firstOrNull { it.startsWith("$n=") }?.substringAfter('=')
    }

    private fun readHead(input: InputStream): Req? {
        val buf = ByteArrayOutputStream()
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
        val headers = HashMap<String, String>()
        for (l in lines.drop(1)) {
            val i = l.indexOf(':')
            if (i > 0) headers[l.substring(0, i).trim().lowercase()] = l.substring(i + 1).trim()
        }
        val target = first[1].substringBefore('#')
        val query = HashMap<String, String>()
        target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.forEach {
            query[it.substringBefore('=')] = runCatching { URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }.getOrDefault("")
        }
        return Req(first[0].uppercase(), target.substringBefore('?'), query, headers)
    }

    private fun respond(out: OutputStream, status: String, type: String, body: ByteArray, headOnly: Boolean = false, extra: String = "") {
        out.write(("HTTP/1.1 $status\r\nContent-Type: $type\r\nContent-Length: ${body.size}\r\n$SECURITY$extra\r\n").toByteArray(Charsets.ISO_8859_1))
        if (!headOnly) out.write(body)
        out.flush()
    }

    private fun json(out: OutputStream, status: String, m: Map<String, Any?>, extra: String = "") =
        respond(out, status, "application/json; charset=utf-8", Json.write(m).toByteArray(Charsets.UTF_8), extra = extra)

    private fun readBody(input: InputStream, req: Req, max: Int): ByteArray? {
        val len = req.header("content-length")?.toLongOrNull() ?: return ByteArray(0)
        if (len < 0 || len > max) return null
        val b = ByteArray(len.toInt())
        var off = 0
        while (off < b.size) {
            val n = input.read(b, off, b.size - off)
            if (n <= 0) return null
            off += n
        }
        return b
    }

    private fun handle(sock: Socket) {
        sock.soTimeout = 15_000
        sock.tcpNoDelay = true
        val input = sock.getInputStream()
        val out = sock.getOutputStream()
        val req = readHead(input) ?: return
        sock.soTimeout = 60_000
        val host = req.header("host") ?: ""
        // Only an address typed as an IP reaches the phone, so another website can't pose as it.
        if (!hostOk(host)) { respond(out, "421 Misdirected Request", "text/plain", "Open the address shown on the phone.".toByteArray()); return }
        val write = req.method == "POST" || req.method == "PUT"
        val origin = req.header("origin")
        if (write && origin != null && origin != "http://$host") { respond(out, "403 Forbidden", "text/plain", "wrong origin".toByteArray()); return }
        if (req.header("transfer-encoding") != null) { respond(out, "411 Length Required", "text/plain", ByteArray(0)); return }
        val ip = sock.inetAddress?.hostAddress ?: ""
        val headOnly = req.method == "HEAD"
        when {
            req.path == "/" || req.path == "/index.html" -> {
                if (req.method != "GET" && !headOnly) { respond(out, "405 Method Not Allowed", "text/plain", ByteArray(0)); return }
                respond(out, "200 OK", "text/html; charset=utf-8", PAGE, headOnly,
                    "Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; img-src data:; form-action 'none'; frame-ancestors 'none'\r\n")
            }
            req.path.startsWith("/api/") -> api(req, req.path.removePrefix("/api/"), ip, input, out, headOnly)
            else -> respond(out, "404 Not Found", "text/plain", "not found".toByteArray(), headOnly)
        }
    }

    private fun visitorOf(req: Req, ip: String): Visitor? {
        val sid = req.cookie(COOKIE) ?: return null
        if (sid.length != 32) return null
        // A session only works from the address that asked for it.
        return visitorMap[sid]?.takeIf { Crypto.eqHex(it.id, sid) && it.ip == ip }
    }

    /** At most [HELLOS_PER_MINUTE] new requests to connect per address each minute. */
    private fun helloAllowed(ip: String): Boolean {
        val now = System.currentTimeMillis()
        val q = hellos.computeIfAbsent(ip) { ArrayDeque() }
        synchronized(q) {
            while (q.isNotEmpty() && now - q.first() > 60_000) q.removeFirst()
            if (q.size >= HELLOS_PER_MINUTE) return false
            q.addLast(now)
            return true
        }
    }

    private fun stateMap(v: Visitor): Map<String, Any?> {
        val m = LinkedHashMap<String, Any?>()
        m["state"] = v.state
        m["code"] = v.code
        m["phone"] = name
        m["agent"] = v.agent
        m["rev"] = rev
        if (v.state == "allowed") m["files"] = sharedList.map { mapOf("i" to it.id, "p" to it.src.rel, "s" to it.src.size) }
        return m
    }

    private fun api(req: Req, route: String, ip: String, input: InputStream, out: OutputStream, headOnly: Boolean) {
        val v = visitorOf(req, ip)
        v?.lastSeen = System.currentTimeMillis()
        if (v?.state == "allowed") lastActive = System.currentTimeMillis()
        if (route == "hello") {
            if (req.method != "POST") return respond(out, "405 Method Not Allowed", "text/plain", ByteArray(0))
            readBody(input, req, 4096)
            if (v != null) return json(out, "200 OK", stateMap(v))
            if (ip in blockedIps) return json(out, "403 Forbidden", mapOf("state" to "blocked", "phone" to name))
            expire()
            if (!helloAllowed(ip) || visitorMap.values.count { it.state == "waiting" && it.ip == ip } >= 2 ||
                visitorMap.values.count { it.state == "waiting" } >= 8 || visitorMap.size >= 200) {
                return json(out, "429 Too Many Requests", mapOf("state" to "busy", "phone" to name))
            }
            val nv = Visitor(Crypto.randomHex(16), ip, describe(req.header("user-agent") ?: ""), "%04d".format(java.security.SecureRandom().nextInt(10000)))
            order[nv.id] = orderNext.getAndIncrement()
            visitorMap[nv.id] = nv
            runCatching { listener.onVisitor(nv) }
            bump()
            return json(out, "200 OK", stateMap(nv), "Set-Cookie: $COOKIE=${nv.id}; Path=/; HttpOnly; SameSite=Strict\r\n")
        }
        if (v == null) return json(out, "401 Unauthorized", mapOf("state" to "none"))
        if (route == "state") {
            val since = req.query["rev"]?.toLongOrNull()
            if (since != null && v.state != "blocked") {
                val st = v.state
                val end = System.currentTimeMillis() + 20_000
                synchronized(revLock) {
                    while (running && rev == since && v.state == st) {
                        val left = end - System.currentTimeMillis()
                        if (left <= 0) break
                        revLock.wait(left)
                    }
                }
                v.lastSeen = System.currentTimeMillis()
            }
            return json(out, "200 OK", stateMap(v))
        }
        if (route == "bye" && req.method == "POST") { v.lastSeen = 0; bump(); return json(out, "200 OK", mapOf("ok" to true)) }
        if (v.state != "allowed") return json(out, "403 Forbidden", mapOf("state" to v.state))
        when {
            route.startsWith("f/") && (req.method == "GET" || headOnly) -> {
                val id = route.removePrefix("f/").substringBefore('/').toLongOrNull()
                val f = sharedList.firstOrNull { it.id == id } ?: return respond(out, "404 Not Found", "text/plain", "not found".toByteArray(), headOnly)
                serve(out, f.src, req, headOnly, v)
            }
            route == "up" && req.method == "POST" -> startUpload(v, req, input, out)
            route.startsWith("up/") && route.endsWith("/cancel") && req.method == "POST" -> {
                val u = uploadMap[route.removePrefix("up/").removeSuffix("/cancel")]?.takeIf { it.visitor === v }
                if (u != null && !u.done) synchronized(u.lock) { runCatching { u.session.discardAll() }; uploadMap.remove(u.id); bump() }
                json(out, "200 OK", mapOf("ok" to true))
            }
            route.startsWith("up/") && req.method == "PUT" -> putChunk(v, uploadMap[route.removePrefix("up/")], req, input, out)
            else -> respond(out, "404 Not Found", "text/plain", "not found".toByteArray(), headOnly)
        }
    }

    private fun startUpload(v: Visitor, req: Req, input: InputStream, out: OutputStream) {
        val body = readBody(input, req, 64 * 1024) ?: return respond(out, "413 Payload Too Large", "text/plain", ByteArray(0))
        val m = runCatching { Json.parseObject(String(body, Charsets.UTF_8)) }.getOrNull() ?: return json(out, "400 Bad Request", mapOf("error" to "bad request"))
        val path = (m["p"] as? String)?.let { SafePaths.sanitize(it) } ?: return json(out, "400 Bad Request", mapOf("error" to "bad name"))
        val size = (m["s"] as? Number)?.toLong()?.takeIf { it in 0..MAX_UPLOAD } ?: return json(out, "400 Bad Request", mapOf("error" to "bad size"))
        val mtime = (m["m"] as? Number)?.toLong() ?: 0L
        expire()
        if (uploadMap.values.count { !it.done } >= 500) return json(out, "429 Too Many Requests", mapOf("error" to "busy"))
        // The same file (name, size, date) picks up where it stopped, even after the page reloads.
        val key = Crypto.sha256Hex("$path\u0000$size\u0000$mtime".toByteArray(Charsets.UTF_8)).substring(0, 32)
        uploadMap[key]?.let { u ->
            if (!u.done && u.visitor === v) return json(out, "200 OK", mapOf("u" to u.id, "have" to u.have, "done" to false))
            if (!u.done) return json(out, "409 Conflict", mapOf("error" to "busy"))
        }
        val files = listOf(OfferFile(path, size, mtime))
        try {
            var session = store.open(LINK_SENDER, key, files, emptyList(), merge = true)
            var have = 0L
            var hasher = Hasher()
            when (val e = session.existing(0)) {
                // Sent before and finished: this is a new send, so it becomes a new copy.
                is Existing.Done -> { session.complete(); session = store.open(LINK_SENDER, key, files, emptyList(), merge = true) }
                is Existing.Partial -> { have = e.len; hasher = e.hasher }
                Existing.None -> {}
            }
            val free = store.available()
            if (free >= 0 && free < size - have + 16 * 1024 * 1024) return json(out, "507 Insufficient Storage", mapOf("error" to "no_space"))
            val u = Upload(key, v, path, size, session, hasher, have)
            uploadMap[key] = u
            if (have == size) synchronized(u.lock) { if (size == 0L) session.openWrite(0, 0).close(); finish(u) }
            bump()
            json(out, "200 OK", mapOf("u" to u.id, "have" to u.have, "done" to u.done, "saved" to u.savedAs))
        } catch (e: Exception) {
            json(out, "500 Internal Server Error", mapOf("error" to (e.message ?: "can't save")))
        }
    }

    private fun putChunk(v: Visitor, u: Upload?, req: Req, input: InputStream, out: OutputStream) {
        if (u == null || u.visitor !== v) return json(out, "404 Not Found", mapOf("error" to "unknown upload"))
        val off = req.query["o"]?.toLongOrNull() ?: return json(out, "400 Bad Request", mapOf("error" to "no offset"))
        val len = req.header("content-length")?.toLongOrNull() ?: return respond(out, "411 Length Required", "text/plain", ByteArray(0))
        if (len < 0 || len > MAX_CHUNK || off + len > u.size) return json(out, "400 Bad Request", mapOf("error" to "bad length"))
        synchronized(u.lock) {
            if (u.done) return json(out, "200 OK", mapOf("have" to u.have, "done" to true, "saved" to u.savedAs))
            if (uploadMap[u.id] !== u) return json(out, "404 Not Found", mapOf("error" to "unknown upload"))
            if (off != u.have) return json(out, "409 Conflict", mapOf("have" to u.have))
            var left = len
            try {
                u.session.openWrite(0, off).use { w ->
                    val buf = ByteArray(256 * 1024)
                    while (left > 0) {
                        val n = input.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                        if (n <= 0) break
                        w.write(buf, 0, n)
                        u.hasher.update(buf, 0, n)
                        left -= n
                        u.have += n
                        u.lastMs = System.currentTimeMillis()
                        lastActive = u.lastMs
                    }
                }
            } catch (e: Exception) {
                // What was written stays; the browser asks again from u.have.
                return runCatching { json(out, "500 Internal Server Error", mapOf("have" to u.have, "error" to (e.message ?: "write failed"))) }.getOrDefault(Unit)
            }
            if (left > 0) return
            if (u.have == u.size) {
                try { finish(u) } catch (e: Exception) {
                    uploadMap.remove(u.id)
                    return json(out, "500 Internal Server Error", mapOf("error" to (e.message ?: "can't save")))
                }
                bump()
            }
            json(out, "200 OK", mapOf("have" to u.have, "done" to u.done, "saved" to u.savedAs))
        }
    }

    private fun finish(u: Upload) {
        val saved = u.session.finalize(0, u.hasher.hex())
        u.session.complete()
        u.savedAs = saved
        u.done = true
        u.lastMs = System.currentTimeMillis()
        u.visitor.received.incrementAndGet()
        receivedFiles.incrementAndGet()
        runCatching { listener.onReceived(u.visitor, u.path, saved, u.size) }
    }

    private fun serve(out: OutputStream, f: SendSource, req: Req, headOnly: Boolean, v: Visitor) {
        val size = f.size
        val etag = "\"${size.toString(16)}-${f.mtime.toString(16)}\""
        val lastMod = RoomServer.httpDate(f.mtime)
        val base = f.rel.substringAfterLast('/')
        val ascii = base.map { if ((it in ' '..'~') && it != '"' && it != '\\') it else '_' }.joinToString("")
        val enc = URLEncoder.encode(base, "UTF-8").replace("+", "%20")
        val ifRange = req.header("if-range")
        val rangeOk = ifRange == null || ifRange == etag || ifRange == lastMod
        val rangeHeader = req.header("range")
        val range = if (rangeOk && rangeHeader != null) RoomServer.parseRange(rangeHeader, size) ?: run {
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
            "ETag: $etag\r\nLast-Modified: $lastMod\r\nAccept-Ranges: bytes\r\n$SECURITY\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        if (headOnly || len == 0L) {
            out.flush()
            if (len == 0L && !headOnly) { downloads.incrementAndGet(); v.downloaded.incrementAndGet(); bump() }
            return
        }
        var left = len
        f.open(start).use { inp ->
            val buf = ByteArray(256 * 1024)
            while (left > 0) {
                val n = inp.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                if (n <= 0) break
                out.write(buf, 0, n)
                left -= n
                sentBytes.addAndGet(n.toLong())
                lastActive = System.currentTimeMillis()
            }
        }
        out.flush()
        if (left == 0L && end + 1 == size) { downloads.incrementAndGet(); v.downloaded.incrementAndGet(); bump() }
    }

    companion object {
        const val COOKIE = "nbl"
        const val LINK_SENDER = "browser"
        const val MAX_SHARED = 20_000
        /** Largest piece of an upload in one request. */
        const val MAX_CHUNK = 64L shl 20
        const val MAX_UPLOAD = 1L shl 42
        /** Connections one address may hold at once (a browser uses up to 6). */
        const val MAX_PER_IP = 12
        const val HELLOS_PER_MINUTE = 10
        private const val SECURITY = "X-Content-Type-Options: nosniff\r\nReferrer-Policy: no-referrer\r\nCache-Control: no-store\r\nConnection: close\r\n"
        private val PAGE: ByteArray by lazy {
            LinkServer::class.java.getResourceAsStream("/app/nearbox/core/link.html")?.use { it.readBytes() }
                ?: "<!doctype html><title>Nearbox</title><p>Nearbox link".toByteArray()
        }
        private val IPV4 = Regex("^(\\d{1,3}\\.){3}\\d{1,3}(:\\d{1,5})?$")
        private val IPV6 = Regex("^\\[[0-9a-fA-F:.%]+](:\\d{1,5})?$")

        fun hostOk(host: String): Boolean =
            IPV4.matches(host) || IPV6.matches(host) || host == "localhost" || host.startsWith("localhost:")

        /** "Chrome on Windows", from a browser's User-Agent. */
        fun describe(ua: String): String {
            val os = when {
                "Windows" in ua -> "Windows"
                "Android" in ua -> "Android"
                "iPhone" in ua || "iPad" in ua -> "iPhone or iPad"
                "Mac OS X" in ua || "Macintosh" in ua -> "Mac"
                "CrOS" in ua -> "Chromebook"
                "Linux" in ua -> "Linux"
                else -> null
            }
            val br = when {
                "Edg/" in ua -> "Edge"
                "OPR/" in ua || "Opera" in ua -> "Opera"
                "Firefox/" in ua -> "Firefox"
                "SamsungBrowser" in ua -> "Samsung Internet"
                "Chrome/" in ua || "Chromium/" in ua -> "Chrome"
                "Safari/" in ua -> "Safari"
                else -> null
            }
            return when {
                br != null && os != null -> "$br on $os"
                br != null -> br
                os != null -> "A browser on $os"
                else -> "A browser"
            }
        }
    }
}
