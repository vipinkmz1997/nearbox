package app.nearbox.core

import java.io.File
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Gesture sharing: the copy stays hidden until the sender releases it; a cancelled grab leaves nothing. */
class GestureTest {
    @Test fun holdClaimReleaseAndCancel() {
        val dir = File(createTempDirectory().toFile(), "inbox")
        val controls = Controls()
        val reports = LinkedBlockingQueue<TransferReport>()
        val grabs = LinkedBlockingQueue<String>()
        val receiver = Receiver(Identity.generate(), LocalInfo("PC", DevType.PC, gesture = true), { FileReceiveStore(dir) }, object : EngineListener {
            override fun onOffer(offer: IncomingOffer) {
                grabs.add(offer.gesture ?: "")
                offer.respond(true)
                // Claim the grab whose id ends in "c1" after a moment (the user shows an open palm).
                if (offer.gesture?.endsWith("c1") == true) Thread { Thread.sleep(600); controls.claim(offer.transferId) }.start()
            }
            override fun onFinished(r: TransferReport) { reports.add(r) }
        }, controls)
        val port = receiver.start(0)
        val src = createTempDirectory().toFile()
        File(src, "photo.jpg").writeBytes(ByteArray(3 shl 20).also { java.util.Random(7).nextBytes(it) })
        val sender = Sender(Identity.generate(), LocalInfo("Phone", DevType.ANDROID))
        fun visible() = dir.listFiles()?.map { it.name }?.filter { !it.startsWith(".") }?.sorted() ?: emptyList()
        fun send(grab: String, control: Control): () -> TransferReport {
            val (files, _) = collectFiles(listOf(File(src, "photo.jpg")))
            val out = LinkedBlockingQueue<TransferReport>()
            Thread {
                out.add(sender.send(SendRequest("127.0.0.1", port, files = files, gesture = grab), object : EngineListener {
                    // Like the app: the first claim wins and gets the file.
                    override fun onGestureClaim(transferId: String) { control.release() }
                }, control))
            }.start()
            return { out.poll(30, TimeUnit.SECONDS) ?: error("sender did not finish") }
        }
        fun report() = reports.poll(10, TimeUnit.SECONDS) ?: error("no receiver report")

        // 1. Held until the receiver claims it, then saved.
        val r1 = send("0123456789abc0c1", Control())
        Thread.sleep(400)
        assertEquals(emptyList(), visible(), "held file must stay hidden")
        assertEquals(Outcome.Completed, r1().outcome)
        assertEquals(Outcome.Completed, report().outcome)
        assertEquals(listOf("photo.jpg"), visible())
        assertTrue(File(dir, "photo.jpg").readBytes().contentEquals(File(src, "photo.jpg").readBytes()))

        // 2. Nobody claims and the grab is let go: nothing is saved and the hidden copy is deleted.
        val c2 = Control()
        val r2 = send("0123456789abc0c2", c2)
        Thread.sleep(500)
        c2.cancel(false)
        assertEquals(Outcome.Cancelled, r2().outcome)
        assertEquals(Outcome.Cancelled, report().outcome)
        assertEquals(listOf("photo.jpg"), visible())
        assertEquals(0, File(dir, ".nearbox-parts").listFiles()?.count { it.name.endsWith(".part") } ?: 0, "staging must be empty")

        // 3. The sender swipes to this device (release without a claim).
        val c3 = Control().also { it.release() }
        assertEquals(Outcome.Completed, send("0123456789abc0c3", c3)().outcome)
        assertEquals(Outcome.Completed, report().outcome)
        assertEquals(listOf("photo (1).jpg", "photo.jpg"), visible())
        assertEquals(3, grabs.size)
        receiver.stop()
    }
}
