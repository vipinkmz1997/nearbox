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
                        "text" to offer.text, "sync" to offer.sync, "chat" to offer.chat, "point" to offer.point))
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
        else -> {
            System.err.println("usage: nearbox-jvm id|receive|send ...")
            exitProcess(2)
        }
    }
}
