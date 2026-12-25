package app.nearbox.core

import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TransferTest {
    private class Rx(val policy: Policy) {
        enum class Kind { ACCEPT, DECLINE, STOP }
        data class Policy(val kind: Kind, val after: Long = 0, val pause: Boolean = false)

        val dir: File = File(createTempDirectory().toFile(), "inbox")
        val id = Identity.generate()
        val reports = LinkedBlockingQueue<TransferReport>()
        val sas = LinkedBlockingQueue<String>()
        @Volatile var current = policy
        val controls = Controls()
        val receiver = Receiver(id, LocalInfo("Test PC", DevType.PC), { FileReceiveStore(dir) }, object : EngineListener {
            override fun onOffer(offer: IncomingOffer) { sas.add(offer.sas); offer.respond(current.kind != Kind.DECLINE) }
            override fun onProgress(p: Progress) {
                if (current.kind == Kind.STOP && p.bytesDone >= current.after) controls.cancel(p.transferId, current.pause)
            }
            override fun onFinished(r: TransferReport) { reports.add(r) }
        }, controls)
        val port = receiver.start(0)
        fun report(): TransferReport = reports.poll(60, TimeUnit.SECONDS) ?: error("no receiver report")
    }

    private val sender = Sender(Identity.generate(), LocalInfo("Test Phone", DevType.ANDROID))

    private fun random(f: File, size: Int, seed: Int) {
        f.parentFile.mkdirs()
        val r = java.util.Random(seed.toLong())
        f.writeBytes(ByteArray(size).also { r.nextBytes(it) })
    }

    private fun hash(f: File) = Crypto.sha256Hex(f.readBytes())

    private fun send(rx: Rx, paths: List<File>, tid: String = Crypto.randomHex(16), expect: String? = null, slow: SendSource.() -> SendSource = { this }): Pair<TransferReport, String?> {
        val (files, dirs) = collectFiles(paths)
        var sas: String? = null
        val r = sender.send(SendRequest("127.0.0.1", rx.port, tid, files.map { it.slow() }, dirs, expect), object : EngineListener {
            override fun onConnected(transferId: String, peer: PeerInfo, s: String) { sas = s }
        })
        return r to sas
    }

    /** Wraps a source so it is read slowly (makes cancel/pause tests deterministic). */
    private class Slow(val s: SendSource) : SendSource by s {
        override fun open(offset: Long) = object : java.io.FilterInputStream(s.open(offset)) {
            override fun read(b: ByteArray, off: Int, len: Int): Int { Thread.sleep(20); return super.read(b, off, minOf(len, 512 * 1024)) }
        }
    }

    @Test fun foldersArriveIntact() {
        val rx = Rx(Rx.Policy(Rx.Kind.ACCEPT))
        val src = createTempDirectory().toFile()
        random(File(src, "photo.jpg"), 300_000, 1)
        random(File(src, "Trip/day 1/a.bin"), 2_500_000, 2)
        File(src, "Trip/empty.txt").writeBytes(ByteArray(0))
        File(src, "Trip/nothing here").mkdirs()
        val (r, sas) = send(rx, listOf(File(src, "photo.jpg"), File(src, "Trip")), expect = rx.id.deviceId)
        assertEquals(Outcome.Completed, r.outcome)
        assertEquals(Outcome.Completed, rx.report().outcome)
        for (p in listOf("photo.jpg", "Trip/day 1/a.bin", "Trip/empty.txt")) assertEquals(hash(File(src, p)), hash(File(rx.dir, p)), p)
        assertTrue(File(rx.dir, "Trip/nothing here").isDirectory)
        assertEquals(sas, rx.sas.poll())
        assertTrue(File(rx.dir, ".nearbox-parts").listFiles()!!.isEmpty())
    }

    @Test fun neverOverwrites() {
        val rx = Rx(Rx.Policy(Rx.Kind.ACCEPT))
        val src = createTempDirectory().toFile()
        random(File(src, "photo.jpg"), 1000, 1)
        random(File(src, "Trip/a.jpg"), 1000, 2)
        repeat(3) {
            assertEquals(Outcome.Completed, send(rx, listOf(File(src, "photo.jpg"), File(src, "Trip"))).first.outcome)
            rx.report()
        }
        for (n in listOf("photo.jpg", "photo (1).jpg", "photo (2).jpg", "Trip/a.jpg", "Trip (1)/a.jpg", "Trip (2)/a.jpg"))
            assertTrue(File(rx.dir, n).isFile, n)
    }

    @Test fun declineAndWrongPeer() {
        val rx = Rx(Rx.Policy(Rx.Kind.DECLINE))
        val src = createTempDirectory().toFile()
        random(File(src, "x.bin"), 100, 1)
        assertEquals(Outcome.Declined("declined"), send(rx, listOf(File(src, "x.bin"))).first.outcome)
        rx.report()
        assertFalse(File(rx.dir, "x.bin").exists())
        val r = send(rx, listOf(File(src, "x.bin")), expect = "ab".repeat(32)).first
        assertTrue(r.outcome is Outcome.Failed)
    }

    @Test fun receiverCancelDeletesPartials() {
        val rx = Rx(Rx.Policy(Rx.Kind.STOP, after = 3L shl 20))
        val src = createTempDirectory().toFile()
        random(File(src, "big.bin"), 16 shl 20, 7)
        val r = send(rx, listOf(File(src, "big.bin"))) { Slow(this) }.first
        assertEquals(Outcome.Cancelled, r.outcome)
        assertEquals(Outcome.Cancelled, rx.report().outcome)
        assertFalse(File(rx.dir, "big.bin").exists())
        assertEquals(0, File(rx.dir, ".nearbox-parts").listFiles()!!.count { it.name.endsWith(".part") })
    }

    @Test fun pauseThenResume() {
        val rx = Rx(Rx.Policy(Rx.Kind.STOP, after = 6L shl 20, pause = true))
        val src = createTempDirectory().toFile()
        random(File(src, "Album/first.bin"), 2 shl 20, 1)
        random(File(src, "Album/second.bin"), 16 shl 20, 2)
        val tid = Crypto.randomHex(16)
        assertEquals(Outcome.Paused, send(rx, listOf(File(src, "Album")), tid) { Slow(this) }.first.outcome)
        assertEquals(Outcome.Paused, rx.report().outcome)
        rx.current = Rx.Policy(Rx.Kind.ACCEPT)
        val r2 = send(rx, listOf(File(src, "Album")), tid).first
        assertEquals(Outcome.Completed, r2.outcome)
        assertTrue(r2.bytesTransferred < (18L shl 20) - (3L shl 20), "resent ${r2.bytesTransferred}")
        rx.report()
        assertEquals(hash(File(src, "Album/second.bin")), hash(File(rx.dir, "Album/second.bin")))
        assertFalse(File(rx.dir, "Album/first (1).bin").exists())
        assertFalse(File(rx.dir, "Album (1)").exists())
    }

    @Test fun senderCancel() {
        val rx = Rx(Rx.Policy(Rx.Kind.ACCEPT))
        val src = createTempDirectory().toFile()
        random(File(src, "big.bin"), 16 shl 20, 3)
        val (files, _) = collectFiles(listOf(File(src, "big.bin")))
        val control = Control()
        val r = sender.send(SendRequest("127.0.0.1", rx.port, files = files.map { Slow(it) }), object : EngineListener {
            override fun onProgress(p: Progress) { if (p.bytesDone > 2L shl 20) control.cancel(false) }
        }, control)
        assertEquals(Outcome.Cancelled, r.outcome)
        assertEquals(Outcome.Cancelled, rx.report().outcome)
        assertFalse(File(rx.dir, "big.bin").exists())
    }

    @Test fun maliciousOfferIsRejected() {
        val rx = Rx(Rx.Policy(Rx.Kind.ACCEPT))
        for (evil in listOf("../evil.txt", "a/../../evil.txt", "/etc/evil.txt", "C:\\evil.txt")) {
            val src = object : SendSource {
                override val rel = evil; override val size = 4L; override val mtime = 0L
                override fun open(offset: Long) = "evil".byteInputStream()
            }
            val r = sender.send(SendRequest("127.0.0.1", rx.port, files = listOf(src)), null)
            assertEquals(Outcome.Declined("invalid"), r.outcome, evil)
        }
        assertFalse(File(rx.dir.parentFile, "evil.txt").exists())
        assertTrue(rx.sas.isEmpty())
    }

    @Test fun textArrivesWithoutFiles() {
        val rx = Rx(Rx.Policy(Rx.Kind.ACCEPT))
        val text = "https://example.com/?q=1\nline two ✓"
        val r = sender.send(SendRequest("127.0.0.1", rx.port, files = emptyList(), text = text), null)
        assertEquals(Outcome.Completed, r.outcome)
        val rr = rx.report()
        assertEquals(Outcome.Completed, rr.outcome)
        assertEquals(text, rr.text)
        assertEquals(Outcome.Declined("invalid"), sender.send(SendRequest("127.0.0.1", rx.port, files = emptyList(), text = ""), null).outcome)
    }

    @Test fun syncMergesIntoOneFolder() {
        val rx = Rx(Rx.Policy(Rx.Kind.ACCEPT))
        val src = createTempDirectory().toFile()
        random(File(src, "Camera/a.jpg"), 40_000, 5)
        val first = collectFiles(listOf(File(src, "Camera"))).first
        assertEquals(Outcome.Completed, sender.send(SendRequest("127.0.0.1", rx.port, files = first, sync = "Camera"), null).outcome)
        rx.report()
        random(File(src, "Camera/b.jpg"), 50_000, 6)
        val second = collectFiles(listOf(File(src, "Camera"))).first.filter { it.rel.endsWith("b.jpg") }
        assertEquals(Outcome.Completed, sender.send(SendRequest("127.0.0.1", rx.port, files = second, sync = "Camera"), null).outcome)
        assertEquals("Camera/b.jpg", rx.report().files.single().savedAs)
        assertEquals(hash(File(src, "Camera/b.jpg")), hash(File(rx.dir, "Camera/b.jpg")))
        assertFalse(File(rx.dir, "Camera (1)").exists())
        // Files outside the sync folder, or a bad label, are refused.
        val outside = collectFiles(listOf(File(src, "Camera/a.jpg"))).first
        assertEquals(Outcome.Declined("invalid"), sender.send(SendRequest("127.0.0.1", rx.port, files = outside, sync = "Camera"), null).outcome)
        assertEquals(Outcome.Declined("invalid"), sender.send(SendRequest("127.0.0.1", rx.port, files = first, sync = "../x"), null).outcome)
    }

    /**
     * Forwards to the receiver. On the first connection, after [cut] bytes it hangs up on the sender but
     * keeps the receiver's side open and silent, like Wi-Fi that dropped without the receiver noticing.
     */
    private fun halfDeadProxy(port: Int, cut: Long): Int {
        val server = java.net.ServerSocket(0)
        Thread {
            var first = true
            while (true) {
                val c = runCatching { server.accept() }.getOrNull() ?: return@Thread
                val fault = first
                first = false
                Thread {
                    val s = java.net.Socket("127.0.0.1", port)
                    val down = Thread { runCatching { s.getInputStream().copyTo(c.getOutputStream()) }; if (!fault) runCatching { c.close() } }.apply { isDaemon = true; start() }
                    val buf = ByteArray(65536)
                    var total = 0L
                    val inp = c.getInputStream()
                    val out = s.getOutputStream()
                    while (true) {
                        val n = runCatching { inp.read(buf) }.getOrDefault(-1)
                        if (n <= 0) break
                        val take = if (fault) minOf(n.toLong(), cut - total).toInt() else n
                        runCatching { out.write(buf, 0, take) }
                        total += take
                        if (fault && total >= cut) break
                    }
                    if (fault) {
                        runCatching { c.close() }
                        Thread.sleep(120_000)
                    } else runCatching { s.shutdownOutput() }
                    down.join(1000)
                }.apply { isDaemon = true; start() }
            }
        }.apply { isDaemon = true; start() }
        return server.localPort
    }

    @Test fun reconnectTakesOverAStaleSession() {
        val rx = Rx(Rx.Policy(Rx.Kind.ACCEPT))
        val proxy = halfDeadProxy(rx.port, 7L shl 20)
        val src = createTempDirectory().toFile()
        random(File(src, "movie.mkv"), 20 shl 20, 21)
        val (files, dirs) = collectFiles(listOf(File(src, "movie.mkv")))
        val tid = Crypto.randomHex(16)
        val r1 = sender.send(SendRequest("127.0.0.1", proxy, tid, files, dirs, null), null)
        assertTrue(r1.outcome is Outcome.Failed, "${r1.outcome}")
        // Same transfer again while the receiver still holds the dead connection: it hands over at
        // once (not after the 60 s idle timeout) and only the missing part is sent.
        val t0 = System.currentTimeMillis()
        val r2 = sender.send(SendRequest("127.0.0.1", proxy, tid, files, dirs, null), null)
        assertEquals(Outcome.Completed, r2.outcome)
        assertTrue(System.currentTimeMillis() - t0 < 20_000, "took too long")
        assertTrue(r2.bytesTransferred < 15L shl 20, "resent ${r2.bytesTransferred} bytes")
        val rep = rx.report()
        assertEquals(Outcome.Completed, rep.outcome)
        assertEquals(tid, rep.transferId)
        assertEquals(hash(File(src, "movie.mkv")), hash(File(rx.dir, "movie.mkv")))
        assertEquals(null, rx.reports.poll(2, TimeUnit.SECONDS), "the stale session must not report")
    }
}
