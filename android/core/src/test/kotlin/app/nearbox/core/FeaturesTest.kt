package app.nearbox.core

import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** 0.4.0: chat, point to send, room broadcast and scan to PC. */
class FeaturesTest {
    @Test fun chatAndPointFlags() {
        val dir = File(createTempDirectory().toFile(), "inbox")
        val point = "aabbccddeeff00112233445566778899"
        val offers = LinkedBlockingQueue<IncomingOffer>()
        val rxId = Identity.generate()
        val receiver = Receiver(rxId, LocalInfo("PC", DevType.PC, "00112233445566778899aabbccddeeff", listOf(point)), { FileReceiveStore(dir) },
            object : EngineListener { override fun onOffer(offer: IncomingOffer) { offers.add(offer); offer.respond(true) } }, Controls())
        val port = receiver.start(0)
        val sender = Sender(Identity.generate(), LocalInfo("Phone", DevType.ANDROID))
        val chat = sender.send(SendRequest("127.0.0.1", port, files = emptyList(), expectedId = rxId.deviceId, text = "hi", chat = true), null)
        assertEquals(Outcome.Completed, chat.outcome)
        val o1 = offers.poll(5, TimeUnit.SECONDS)!!
        assertTrue(o1.chat); assertEquals("hi", o1.text); assertTrue(!o1.point)
        val src = createTempDirectory().toFile()
        File(src, "a.txt").writeText("abcd")
        val (files, _) = collectFiles(listOf(File(src, "a.txt")))
        // A chat message can't carry files.
        val bad = sender.send(SendRequest("127.0.0.1", port, files = files, text = "x", chat = true), null)
        assertEquals(Outcome.Declined("invalid"), bad.outcome)
        val pointed = sender.send(SendRequest("127.0.0.1", port, files = files, qrToken = point), null)
        assertEquals(Outcome.Completed, pointed.outcome)
        val o2 = offers.poll(5, TimeUnit.SECONDS)!!
        assertTrue(o2.point && o2.qrVerified && !o2.chat)
        receiver.stop()
    }

    private fun get(port: Int, path: String, extra: String = ""): Pair<String, ByteArray> {
        Socket("127.0.0.1", port).use { s ->
            s.getOutputStream().write("GET $path HTTP/1.1\r\nHost: x\r\n$extra\r\n".toByteArray())
            val all = s.getInputStream().readBytes()
            var i = 0
            while (i + 3 < all.size && !(all[i] == '\r'.code.toByte() && all[i + 1] == '\n'.code.toByte() && all[i + 2] == '\r'.code.toByte() && all[i + 3] == '\n'.code.toByte())) i++
            return String(all, 0, i, Charsets.UTF_8) to all.copyOfRange(i + 4, all.size)
        }
    }

    @Test fun roomServesFilesWithRanges() {
        val src = createTempDirectory().toFile()
        val data = ByteArray(300_000) { (it % 251).toByte() }
        File(src, "Physics").mkdirs()
        File(src, "Physics/notes week 1.pdf").writeBytes(data)
        val (files, _) = collectFiles(listOf(File(src, "Physics")))
        val room = RoomServer("Physics", files)
        val port = room.start(0)
        val base = "/r/${room.token}/"
        val (h0, page) = get(port, base)
        assertTrue(h0.startsWith("HTTP/1.1 200"), h0)
        assertTrue(String(page).contains("Nearbox room"), "page missing")
        val (h1, list) = get(port, base + "list")
        assertTrue(h1.startsWith("HTTP/1.1 200"))
        val m = Json.parseObject(String(list))
        assertEquals("Physics", m["name"])
        assertEquals("Physics/notes week 1.pdf", ((m["files"] as List<*>)[0] as Map<*, *>)["p"])
        val (h2, body) = get(port, base + "f/0/x")
        assertTrue(h2.startsWith("HTTP/1.1 200") && h2.contains("filename*=UTF-8''notes%20week%201.pdf"), h2)
        assertTrue(body.contentEquals(data))
        val etag = h2.lines().first { it.startsWith("ETag: ") }.removePrefix("ETag: ")
        val (h3, part) = get(port, base + "f/0/x", "Range: bytes=1000-\r\nIf-Range: $etag\r\n")
        assertTrue(h3.startsWith("HTTP/1.1 206") && h3.contains("Content-Range: bytes 1000-299999/300000"), h3)
        assertTrue(part.contentEquals(data.copyOfRange(1000, data.size)))
        for (badPath in listOf("/r/${"0".repeat(32)}/list", base + "f/1/x", base + "f/../x", "/", base + "../etc")) {
            assertTrue(get(port, badPath).first.startsWith("HTTP/1.1 404"), badPath)
        }
        assertEquals(2L, room.downloads.get())
        assertEquals(Pair(90L, 99L), RoomServer.parseRange("bytes=-10", 100))
        assertNull(RoomServer.parseRange("bytes=100-", 100))
        assertEquals("Thu, 01 Jan 1970 00:00:00 GMT", RoomServer.httpDate(0))
        room.stop()
    }

    /** A light page, turned by 12 degrees, on a dark desk with some text on it. */
    private fun photo(w: Int, h: Int, quad: FloatArray): IntArray {
        val px = IntArray(w * h) { 0xff202830.toInt() }
        fun inside(x: Float, y: Float): Boolean {
            for (i in 0 until 4) {
                val j = (i + 1) % 4
                val cr = (quad[j * 2] - quad[i * 2]) * (y - quad[i * 2 + 1]) - (quad[j * 2 + 1] - quad[i * 2 + 1]) * (x - quad[i * 2])
                if (cr < 0) return false
            }
            return true
        }
        for (y in 0 until h) for (x in 0 until w) if (inside(x + 0.5f, y + 0.5f)) {
            val text = (y % 14 < 3) && (x % 9 < 6)
            val v = if (text) 40 else 235 - x / 20
            px[y * w + x] = (0xff shl 24) or (v shl 16) or (v shl 8) or v
        }
        return px
    }

    @Test fun findsATiltedPage() {
        val w = 400; val h = 300
        val a = Math.toRadians(12.0); val cx = 200.0; val cy = 150.0
        val corners = listOf(-110.0 to -80.0, 110.0 to -80.0, 110.0 to 80.0, -110.0 to 80.0)
        val quad = FloatArray(8)
        corners.forEachIndexed { i, (x, y) ->
            quad[i * 2] = (cx + x * cos(a) - y * sin(a)).toFloat(); quad[i * 2 + 1] = (cy + x * sin(a) + y * cos(a)).toFloat()
        }
        val found = assertNotNull(DocScan.detect(photo(w, h, quad), w, h), "no page found")
        for (i in 0 until 4) {
            val dx = found[i * 2] - quad[i * 2]; val dy = found[i * 2 + 1] - quad[i * 2 + 1]
            assertTrue(dx * dx + dy * dy < 7f * 7f, "corner $i: ${found.toList()} vs ${quad.toList()}")
        }
        // A plain dark photo has no page.
        assertNull(DocScan.detect(IntArray(w * h) { 0xff202830.toInt() }, w, h))
        val (pw, ph) = DocScan.pageSize(found)
        assertTrue(pw in 210..232 && ph in 150..172, "$pw x $ph")
    }

    @Test fun cleaningEvensOutShadows() {
        val w = 200; val h = 100
        // Paper going from bright to shadowed, with dark text.
        val px = IntArray(w * h) { i -> val x = i % w; val y = i / w; val v = if (y % 20 < 3 && x % 10 < 6) 30 else 230 - x / 2; (0xff shl 24) or (v shl 16) or (v shl 8) or v }
        DocScan.enhance(px, w, h, DocScan.Mode.CLEAN)
        val left = px[5 * w + 8] and 255; val right = px[5 * w + 190] and 255
        assertTrue(left > 240 && right > 240, "paper not white: $left $right")
        val ink = px[1 * w + 182] and 255
        assertTrue(ink < 90, "text lost: $ink")
    }

    @Test fun pdfHasPagesAndXref() {
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 1, 2, 3, 0xff.toByte(), 0xd9.toByte())
        val out = ByteArrayOutputStream()
        Pdf.write(listOf(Pdf.Page(jpeg, 1000, 1400), Pdf.Page(jpeg, 1400, 1000)), out)
        val s = String(out.toByteArray(), Charsets.ISO_8859_1)
        assertTrue(s.startsWith("%PDF-1.4") && s.trimEnd().endsWith("%%EOF"))
        assertTrue(s.contains("/Count 2") && s.contains("/MediaBox [0 0 601 842]") && s.contains("/MediaBox [0 0 842 601]"), s)
        // Every xref offset points at its object.
        val xref = s.substring(s.indexOf("xref\n")).lines().drop(3).takeWhile { it.endsWith(" n ") }
        xref.forEachIndexed { i, l -> assertTrue(s.startsWith("${i + 1} 0 obj", l.take(10).toInt()), "object ${i + 1}") }
        assertEquals(8, xref.size)
    }
}
