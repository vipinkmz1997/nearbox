package app.nearbox.core.cli

import app.nearbox.core.Control
import app.nearbox.core.Controls
import app.nearbox.core.DevType
import app.nearbox.core.EngineListener
import app.nearbox.core.FileReceiveStore
import app.nearbox.core.Identity
import app.nearbox.core.IncomingOffer
import app.nearbox.core.Json
import app.nearbox.core.LocalInfo
import app.nearbox.core.Outcome
import app.nearbox.core.PeerInfo
import app.nearbox.core.Progress
import app.nearbox.core.Receiver
import app.nearbox.core.SendRequest
import app.nearbox.core.Sender
import app.nearbox.core.TransferReport
import app.nearbox.core.collectFiles
import java.io.File
import java.util.concurrent.CountDownLatch
import kotlin.system.exitProcess

/** JVM test tool with the same commands as the Rust `nearbox-cli` (used by tools/interop). */
fun main(args: Array<String>) {
    fun arg(n: String) = args.indexOf(n).takeIf { it >= 0 }?.let { args.getOrNull(it + 1) }
    fun flag(n: String) = n in args
    fun out(m: Map<String, Any?>) = println(Json.write(m))
    val id = Identity.loadOrCreate(File(arg("--identity") ?: ".nearbox-jvm"))
    val local = LocalInfo(arg("--name") ?: "nearbox-jvm", DevType.ANDROID, arg("--token") ?: "")

    fun report(r: TransferReport) = mapOf(
        "transfer_id" to r.transferId, "outcome" to r.outcome.kind, "bytes_total" to r.bytesTotal,
        "bytes_transferred" to r.bytesTransferred, "elapsed_ms" to r.elapsedMs,
        "files" to r.files.map { mapOf("path" to it.path, "saved_as" to it.savedAs, "ok" to it.ok, "error" to it.error) },
        "text" to r.text,
        "detail" to ((r.outcome as? Outcome.Failed)?.message ?: (r.outcome as? Outcome.Declined)?.reason),
    )

    when (args.firstOrNull()) {
        "id" -> out(mapOf("event" to "id", "id" to id.deviceId))
        "receive" -> {
            val dir = File(arg("--dir") ?: error("--dir"))
            val once = flag("--once")
            val decline = flag("--decline")
            val stopAfter = (arg("--cancel-after") ?: arg("--pause-after"))?.toLong()
            val pause = arg("--pause-after") != null
            val latch = CountDownLatch(1)
            val controls = Controls()
            val store = FileReceiveStore(dir)
            val rx = Receiver(id, local, { store }, object : EngineListener {
                override fun onOffer(offer: IncomingOffer) {
                    out(mapOf("event" to "offer", "id" to offer.transferId, "sas" to offer.sas, "files" to offer.files.size.toLong(),
                        "bytes" to offer.totalBytes, "have" to offer.alreadyHaveBytes, "from" to offer.peer.name,
                        "text" to offer.text, "sync" to offer.sync, "chat" to offer.chat))
                    offer.respond(!decline)
                }
                override fun onProgress(p: Progress) {
                    if (stopAfter != null && p.bytesDone >= stopAfter) controls.cancel(p.transferId, pause)
                }
                override fun onFinished(r: TransferReport) {
                    out(mapOf("event" to "finished", "report" to report(r)))
                    if (once) latch.countDown()
                }
            }, controls)
            val port = rx.start(arg("--port")?.toInt() ?: 53870)
            out(mapOf("event" to "listening", "port" to port.toLong(), "id" to id.deviceId))
            latch.await()
            rx.stop()
        }
        "send" -> {
            val to = arg("--to") ?: error("--to HOST:PORT")
            val host = to.substringBeforeLast(':')
            val port = to.substringAfterLast(':').toInt()
            val paths = ArrayList<File>()
            var i = 1
            while (i < args.size) {
                if (args[i].startsWith("--")) { if (args[i] !in setOf("--once")) i++ } else paths.add(File(args[i]))
                i++
            }
            val (files, dirs) = collectFiles(paths)
            val control = Control()
            val stopAfter = (arg("--cancel-after") ?: arg("--pause-after"))?.toLong()
            val pause = arg("--pause-after") != null
            val req = SendRequest(host, port, arg("--id") ?: app.nearbox.core.Crypto.randomHex(16), files, dirs, arg("--expect"), arg("--token"), arg("--text"), arg("--sync"), flag("--chat"))
            var last = 0L
            val r = Sender(id, local).send(req, object : EngineListener {
                override fun onConnected(transferId: String, peer: PeerInfo, sas: String) =
                    out(mapOf("event" to "connected", "sas" to sas, "peer" to peer.name, "peer_id" to peer.id))
                override fun onAccepted(transferId: String) = out(mapOf("event" to "accepted"))
                override fun onProgress(p: Progress) {
                    if (stopAfter != null && p.bytesDone >= stopAfter) control.cancel(pause)
                    val now = System.currentTimeMillis()
                    if (now - last > 1000) {
                        last = now
                        System.err.println(String.format("%.1f%% %.1f MB/s", 100.0 * p.bytesDone / maxOf(1, p.bytesTotal), p.speedBps / 1e6))
                    }
                }
            }, control)
            out(mapOf("event" to "finished", "report" to report(r)))
            exitProcess(if (r.outcome == Outcome.Completed) 0 else 1)
        }
        "mirror-send" -> {
            // Streams made-up pictures and sound like a phone mirroring its screen (tools/interop).
            val to = arg("--to") ?: error("--to HOST:PORT")
            val secs = (arg("--secs") ?: "3").toLong()
            val fps = (arg("--fps") ?: "30").toLong()
            val stopHere = flag("--stop")
            val s = try {
                app.nearbox.core.MirrorSession.open(id, local, app.nearbox.core.MirrorRequest(to.substringBeforeLast(':'), to.substringAfterLast(':').toInt(),
                    expectedId = arg("--expect"), width = 1080, height = 2400, audio = true), object : app.nearbox.core.MirrorListener {
                    override fun onConnected(peer: PeerInfo, sas: String) = out(mapOf("event" to "connected", "sas" to sas, "peer" to peer.name))
                    override fun onEnded(reason: String, byPeer: Boolean) = out(mapOf("event" to "ended", "reason" to reason, "by_peer" to byPeer))
                }, Control())
            } catch (e: Exception) {
                out(mapOf("event" to "failed", "error" to e.message)); exitProcess(1)
            }
            out(mapOf("event" to "accepted"))
            s.video(true, false, 0, byteArrayOf(0, 0, 0, 1, 0x67, 0x64, 0, 0x28, 0, 0, 0, 1, 0x68, 0xee.toByte()))
            val t0 = System.nanoTime()
            var n = 0L
            while (!s.isEnded && (System.nanoTime() - t0) / 1_000_000_000L < secs) {
                val pts = n * 1_000_000L / fps
                val key = n % fps == 0L
                s.video(false, key, pts, byteArrayOf(0, 0, 0, 1, if (key) 0x65 else 0x41) + ByteArray(if (key) 30_000 else 3_000) { n.toByte() })
                s.audio(pts, ByteArray((48_000 / fps * 4).toInt()))
                n++
                Thread.sleep(1000 / fps)
            }
            Thread.sleep(300)
            out(mapOf("event" to "mirror-sent", "video" to n, "sent_pictures" to s.sentPictures, "dropped" to s.queue.dropped, "ended" to s.isEnded))
            if (stopHere || !s.isEnded) s.stop()
            Thread.sleep(800)
        }
        "link" -> {
            // Runs the phone's browser link (tools/link): files after the options are offered to the
            // browser, uploads go to --dir. --allow lets every browser in without asking.
            val dir = File(arg("--dir") ?: error("--dir"))
            val allowAll = flag("--allow")
            val paths = ArrayList<File>()
            var i = 1
            while (i < args.size) {
                if (args[i].startsWith("--")) { if (args[i] != "--allow") i++ } else paths.add(File(args[i]))
                i++
            }
            lateinit var server: app.nearbox.core.LinkServer
            server = app.nearbox.core.LinkServer(arg("--name") ?: "nearbox-jvm", FileReceiveStore(dir), object : app.nearbox.core.LinkServer.Listener {
                override fun onVisitor(v: app.nearbox.core.LinkServer.Visitor) {
                    out(mapOf("event" to "visitor", "agent" to v.agent, "ip" to v.ip, "code" to v.code))
                    if (allowAll) server.allow(v.id)
                }
                override fun onReceived(v: app.nearbox.core.LinkServer.Visitor, path: String, savedAs: String, size: Long) =
                    out(mapOf("event" to "received", "path" to path, "saved_as" to savedAs, "size" to size))
            })
            server.share(collectFiles(paths).first)
            val port = server.start(arg("--port")?.toInt() ?: 53874)
            out(mapOf("event" to "listening", "port" to port.toLong(), "url" to server.url("127.0.0.1")))
            // "allow" or "block" on stdin answers the browsers waiting, like tapping on the phone.
            generateSequence(::readLine).forEach { line ->
                when (line.trim()) {
                    "allow" -> server.waiting().forEach { server.allow(it.id) }
                    "block" -> server.waiting().forEach { server.block(it.id) }
                }
            }
            Thread.sleep(Long.MAX_VALUE)
        }
        else -> {
            System.err.println("usage: nearbox-jvm id|receive|send|mirror-send|link ...")
            exitProcess(2)
        }
    }
}
