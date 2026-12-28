package app.nearbox.core

import java.io.File
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Browser link: a computer with no app moves files with the phone through its browser. */
class LinkTest {
    private class Resp(val status: Int, val head: String, val body: ByteArray) {
        val json: Map<String, Any?> get() = Json.parseObject(String(body, Charsets.UTF_8))
        fun cookie(): String? = Regex("Set-Cookie: nbl=([0-9a-f]+)").find(head)?.groupValues?.get(1)
    }

    private fun http(port: Int, method: String, path: String, body: ByteArray = ByteArray(0), cookie: String? = null,
                     host: String = "127.0.0.1:$port", origin: String? = null, extra: String = "", from: String = "127.0.0.1"): Resp {
        Socket().use { s ->
            s.bind(java.net.InetSocketAddress(from, 0))
            s.connect(java.net.InetSocketAddress("127.0.0.1", port))
            val h = StringBuilder("$method $path HTTP/1.1\r\nHost: $host\r\n")
            if (cookie != null) h.append("Cookie: nbl=$cookie\r\n")
            if (origin != null) h.append("Origin: $origin\r\n")
            h.append("User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/131.0 Safari/537.36\r\n")
            if (method == "POST" || method == "PUT") h.append("Content-Length: ${body.size}\r\n")
            h.append(extra).append("\r\n")
            s.getOutputStream().write(h.toString().toByteArray())
            s.getOutputStream().write(body)
            val all = s.getInputStream().readBytes()
            var i = 0
            while (i + 3 < all.size && !(all[i] == 13.toByte() && all[i + 1] == 10.toByte() && all[i + 2] == 13.toByte() && all[i + 3] == 10.toByte())) i++
            val head = String(all, 0, i, Charsets.UTF_8)
            return Resp(head.substringAfter(' ').take(3).toInt(), head, all.copyOfRange(minOf(all.size, i + 4), all.size))
        }
    }

    private fun jsonBody(m: Map<String, Any?>) = Json.write(m).toByteArray()

    @Test fun browserMustBeAllowedThenMovesFilesBothWays() {
        val src = createTempDirectory().toFile()
        val photo = ByteArray(700_000) { (it * 7 % 253).toByte() }
        File(src, "beach.jpg").writeBytes(photo)
        val inbox = File(createTempDirectory().toFile(), "in")
        val asked = LinkedBlockingQueue<LinkServer.Visitor>()
        val got = LinkedBlockingQueue<String>()
        val link = LinkServer("Vipin's phone", FileReceiveStore(inbox), object : LinkServer.Listener {
            override fun onVisitor(v: LinkServer.Visitor) { asked.add(v) }
            override fun onReceived(v: LinkServer.Visitor, path: String, savedAs: String, size: Long) { got.add(savedAs) }
        })
        link.share(collectFiles(listOf(File(src, "beach.jpg"))).first)
        val port = link.start(0)
        try {
            // The page loads; the API needs a session.
            val page = http(port, "GET", "/")
            assertEquals(200, page.status)
            assertTrue(String(page.body).contains("Allow this computer"))
            assertEquals(401, http(port, "GET", "/api/state").status)
            // Another website reaching the phone through a name (DNS rebinding) is refused.
            assertEquals(421, http(port, "GET", "/", host = "evil.example:$port").status)

            val hello = http(port, "POST", "/api/hello", "{}".toByteArray(), origin = "http://127.0.0.1:$port")
            assertEquals(200, hello.status)
            assertEquals("waiting", hello.json["state"])
            val sid = hello.cookie()!!
            val v = asked.poll(2, TimeUnit.SECONDS)!!
            assertEquals("Chrome on Windows", v.agent)
            assertEquals(hello.json["code"], v.code)
            // Waiting: no files listed, nothing can be downloaded or sent.
            assertEquals(null, http(port, "GET", "/api/state", cookie = sid).json["files"])
            assertEquals(403, http(port, "GET", "/api/f/0", cookie = sid).status)
            assertEquals(403, http(port, "POST", "/api/up", jsonBody(mapOf("p" to "a.txt", "s" to 1L)), cookie = sid).status)

            // A long poll returns as soon as the phone answers.
            val rev = (http(port, "GET", "/api/state", cookie = sid).json["rev"] as Number).toLong()
            Thread { Thread.sleep(300); link.allow(v.id) }.start()
            val t0 = System.currentTimeMillis()
            val st = http(port, "GET", "/api/state?rev=$rev", cookie = sid)
            assertTrue(System.currentTimeMillis() - t0 < 5000)
            assertEquals("allowed", st.json["state"])
            val files = st.json["files"] as List<*>
            assertEquals(1, files.size)
            val f0 = files[0] as Map<*, *>
            assertEquals("beach.jpg", f0["p"])

            // Download, whole and resumed.
            val whole = http(port, "GET", "/api/f/${f0["i"]}", cookie = sid)
            assertEquals(200, whole.status)
            assertContentEquals(photo, whole.body)
            val part = http(port, "GET", "/api/f/${f0["i"]}", cookie = sid, extra = "Range: bytes=500000-\r\n")
            assertEquals(206, part.status)
            assertContentEquals(photo.copyOfRange(500_000, photo.size), part.body)
            // Both reached the end of the file.
            assertEquals(2L, link.downloads.get())

            // Writes from another site are refused.
            assertEquals(403, http(port, "POST", "/api/up", jsonBody(mapOf("p" to "x", "s" to 1L)), cookie = sid, origin = "http://evil.example").status)
            // Unsafe names are refused.
            assertEquals(400, http(port, "POST", "/api/up", jsonBody(mapOf("p" to "../../etc/passwd", "s" to 4L)), cookie = sid).status)

            // Upload in pieces, with a wrong offset and a dropped piece in between.
            val doc = ByteArray(1_000_000) { (it % 241).toByte() }
            val start = http(port, "POST", "/api/up", jsonBody(mapOf("p" to "Trip/report.pdf", "s" to doc.size.toLong(), "m" to 1700000000000L)), cookie = sid)
            assertEquals(200, start.status)
            val u = start.json["u"] as String
            assertEquals(0L, (start.json["have"] as Number).toLong())
            assertEquals(200, http(port, "PUT", "/api/up/$u?o=0", doc.copyOfRange(0, 400_000), cookie = sid).status)
            val wrong = http(port, "PUT", "/api/up/$u?o=0", doc.copyOfRange(0, 10), cookie = sid)
            assertEquals(409, wrong.status)
            assertEquals(400_000L, (wrong.json["have"] as Number).toLong())
            // The connection drops halfway through the next piece.
            Socket("127.0.0.1", port).use { s ->
                s.getOutputStream().write(("PUT /api/up/$u?o=400000 HTTP/1.1\r\nHost: 127.0.0.1:$port\r\nCookie: nbl=$sid\r\nContent-Length: 600000\r\n\r\n").toByteArray())
                s.getOutputStream().write(doc, 400_000, 100_000)
                s.getOutputStream().flush()
                Thread.sleep(300)
            }
            Thread.sleep(300)
            // Asking again (as after a page reload) says what the phone already has.
            val again = http(port, "POST", "/api/up", jsonBody(mapOf("p" to "Trip/report.pdf", "s" to doc.size.toLong(), "m" to 1700000000000L)), cookie = sid)
            val have = (again.json["have"] as Number).toLong()
            assertEquals(500_000L, have)
            val last = http(port, "PUT", "/api/up/$u?o=$have", doc.copyOfRange(have.toInt(), doc.size), cookie = sid)
            assertEquals(200, last.status)
            assertEquals(true, last.json["done"])
            assertEquals("Trip/report.pdf", got.poll(2, TimeUnit.SECONDS))
            assertContentEquals(doc, File(inbox, "Trip/report.pdf").readBytes())

            // The same file again is a new copy, never an overwrite; folders merge.
            val second = http(port, "POST", "/api/up", jsonBody(mapOf("p" to "Trip/report.pdf", "s" to doc.size.toLong(), "m" to 1700000000000L)), cookie = sid)
            assertEquals(0L, (second.json["have"] as Number).toLong())
            val u2 = second.json["u"] as String
            assertEquals(true, http(port, "PUT", "/api/up/$u2?o=0", doc, cookie = sid).json["done"])
            assertEquals("Trip/report (1).pdf", got.poll(2, TimeUnit.SECONDS))
            // Empty file.
            val empty = http(port, "POST", "/api/up", jsonBody(mapOf("p" to "empty.txt", "s" to 0L)), cookie = sid)
            assertEquals(true, empty.json["done"])
            assertEquals(0L, File(inbox, "empty.txt").length())

            // The allowed session is no use from another address (a copied cookie).
            assertEquals(401, http(port, "GET", "/api/state", cookie = sid, from = "127.0.0.2").status)
            // One address can't keep the phone asking: at most two waiting at once.
            assertEquals(200, http(port, "POST", "/api/hello", "{}".toByteArray(), from = "127.0.0.3").status)
            assertEquals(200, http(port, "POST", "/api/hello", "{}".toByteArray(), from = "127.0.0.3").status)
            assertEquals(429, http(port, "POST", "/api/hello", "{}".toByteArray(), from = "127.0.0.3").status)
            asked.poll(2, TimeUnit.SECONDS); asked.poll(2, TimeUnit.SECONDS)

            // A second browser has to ask too; blocking it shuts out its address.
            val other = http(port, "POST", "/api/hello", "{}".toByteArray())
            val sid2 = other.cookie()!!
            val v2 = asked.poll(2, TimeUnit.SECONDS)!!
            link.block(v2.id)
            assertEquals("blocked", http(port, "GET", "/api/state", cookie = sid2).json["state"])
            assertEquals("blocked", http(port, "POST", "/api/hello", "{}".toByteArray()).json["state"])

            // Removing a shared file hides it.
            link.unshare((f0["i"] as Number).toLong())
            assertEquals(404, http(port, "GET", "/api/f/${f0["i"]}", cookie = sid).status)
        } finally {
            link.stop()
        }
    }

    @Test fun describesBrowsers() {
        assertEquals("Edge on Windows", LinkServer.describe("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"))
        assertEquals("Safari on Mac", LinkServer.describe("Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.1 Safari/605.1.15"))
        assertEquals("Firefox on Linux", LinkServer.describe("Mozilla/5.0 (X11; Linux x86_64; rv:133.0) Gecko/20100101 Firefox/133.0"))
        assertTrue(LinkServer.hostOk("192.168.1.7:53874"))
        assertTrue(LinkServer.hostOk("[fe80::1]:53874"))
        assertTrue(!LinkServer.hostOk("nearbox.example:53874"))
        for (a in listOf("192.168.1.7", "10.0.2.2", "172.20.1.1", "127.0.0.1", "169.254.3.4", "fe80::1", "fd12::3", "::1"))
            assertTrue(Net.isLocal(java.net.InetAddress.getByName(a)), a)
        for (a in listOf("8.8.8.8", "2001:4860::8888")) assertTrue(!Net.isLocal(java.net.InetAddress.getByName(a)), a)
    }
}
