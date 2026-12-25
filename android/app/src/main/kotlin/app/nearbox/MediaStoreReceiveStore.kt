package app.nearbox

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import app.nearbox.core.Existing
import app.nearbox.core.Hasher
import app.nearbox.core.Json
import app.nearbox.core.OfferFile
import app.nearbox.core.Protocol
import app.nearbox.core.ReceiveSession
import app.nearbox.core.ReceiveStore
import app.nearbox.core.partialKey
import java.io.File
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * Saves received files to Download/Nearbox through MediaStore (no storage permission needed).
 * Each file is written to a pending MediaStore entry, hashed while it arrives, and only
 * published once its hash matches. Pending entries are kept between attempts so an
 * interrupted transfer resumes; Android deletes unpublished entries after a week.
 * MediaStore picks a unique name itself ("photo (1).jpg"), so nothing is overwritten.
 */
class MediaStoreReceiveStore(private val ctx: Context) : ReceiveStore {
    private val cr = ctx.contentResolver
    private val stateDir = File(ctx.filesDir, "receive-state").apply { mkdirs() }
    private val collection: Uri = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)

    companion object {
        const val BASE = "Nearbox"
        val basePath: String get() = Environment.DIRECTORY_DOWNLOADS + "/" + BASE + "/"
    }

    override fun available(): Long = runCatching {
        StatFs(Environment.getExternalStorageDirectory().path).availableBytes
    }.getOrDefault(-1L)

    override fun cleanupOld() {
        val cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
        stateDir.listFiles()?.forEach { f ->
            if (f.lastModified() < cutoff) {
                runCatching { State.parse(f.readText()).pending.values.forEach { cr.delete(Uri.parse(it), null, null) } }
                f.delete()
            }
        }
    }

    override fun open(senderId: String, transferId: String, files: List<OfferFile>, dirs: List<String>, merge: Boolean): ReceiveSession {
        // Android picks unique names itself and keeps folders as they are, so a sync merges by default.
        val tid = transferId.filter { it.isLetterOrDigit() }.take(32)
        val stateFile = File(stateDir, "${senderId.take(16)}-$tid.json")
        val state = runCatching { State.parse(stateFile.readText()) }.getOrElse { State() }
        val occ = HashMap<String, Int>()
        val keys = files.map {
            val k = occ.getOrDefault(it.path, 0)
            occ[it.path] = k + 1
            partialKey(senderId, it.path, it.size, it.mtime, k)
        }
        return Session(stateFile, state, files, keys).also { it.save() }
    }

    private class State {
        val pending = LinkedHashMap<String, String>()
        val done = LinkedHashMap<String, Triple<String, String, String>>() // key -> (name, hash, uri)

        fun json(): String = Json.write(mapOf(
            "pending" to pending,
            "done" to done.mapValues { mapOf("name" to it.value.first, "h" to it.value.second, "uri" to it.value.third) },
        ))

        companion object {
            fun parse(s: String): State {
                val m = Json.parseObject(s)
                val st = State()
                (m["pending"] as? Map<*, *>)?.forEach { (k, v) -> if (k is String && v is String) st.pending[k] = v }
                (m["done"] as? Map<*, *>)?.forEach { (k, v) ->
                    val e = v as? Map<*, *> ?: return@forEach
                    val n = e["name"] as? String; val h = e["h"] as? String; val u = e["uri"] as? String
                    if (k is String && n != null && h != null && u != null) st.done[k] = Triple(n, h, u)
                }
                return st
            }
        }
    }

    private fun exists(uri: Uri): Boolean = runCatching {
        cr.query(uri, arrayOf(MediaStore.MediaColumns._ID), null, null, null)?.use { it.moveToFirst() } ?: false
    }.getOrDefault(false)

    private fun sizeOf(uri: Uri): Long = runCatching {
        cr.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
    }.getOrDefault(-1L)

    private inner class Session(
        val stateFile: File,
        val state: State,
        val files: List<OfferFile>,
        val keys: List<String>,
    ) : ReceiveSession {

        fun save() {
            val tmp = File(stateFile.path + ".tmp")
            tmp.writeText(state.json())
            if (!tmp.renameTo(stateFile)) { stateFile.delete(); tmp.renameTo(stateFile) }
        }

        override fun existing(i: Int): Existing {
            val key = keys[i]
            state.done[key]?.let { (name, h, uri) -> if (exists(Uri.parse(uri))) return Existing.Done(name, h) }
            val uri = state.pending[key]?.let { Uri.parse(it) } ?: return Existing.None
            val len = sizeOf(uri)
            if (len <= 0) return Existing.None
            if (len > files[i].size) {
                runCatching { cr.delete(uri, null, null) }
                state.pending.remove(key); save()
                return Existing.None
            }
            val h = Hasher()
            var total = 0L
            cr.openInputStream(uri)?.use { input ->
                val buf = ByteArray(Protocol.CHUNK)
                while (total < len) {
                    val n = input.read(buf, 0, minOf(buf.size.toLong(), len - total).toInt())
                    if (n <= 0) break
                    h.update(buf, 0, n); total += n
                }
            } ?: return Existing.None
            return Existing.Partial(total, h)
        }

        private fun insert(i: Int): Uri {
            val rel = files[i].path
            val dir = rel.substringBeforeLast('/', "")
            val name = rel.substringAfterLast('/')
            val ext = name.substringAfterLast('.', "").lowercase()
            val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, basePath + if (dir.isEmpty()) "" else "$dir/")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = cr.insert(collection, values) ?: throw IOException("Android refused to create $name in Downloads")
            state.pending[keys[i]] = uri.toString()
            save()
            return uri
        }

        override fun openWrite(i: Int, offset: Long): OutputStream {
            val uri = state.pending[keys[i]]?.let { Uri.parse(it) }?.takeIf { exists(it) } ?: insert(i)
            val pfd = cr.openFileDescriptor(uri, "rw") ?: throw IOException("cannot open ${files[i].path}")
            val fos = FileOutputStream(pfd.fileDescriptor)
            val ch = fos.channel
            ch.truncate(offset)
            ch.position(offset)
            return object : FilterOutputStream(fos) {
                override fun write(b: ByteArray, off: Int, len: Int) = out.write(b, off, len)
                override fun close() {
                    runCatching { super.close() }
                    pfd.close()
                }
            }
        }

        override fun finalize(i: Int, hash: String): String {
            val key = keys[i]
            val uri = Uri.parse(state.pending[key] ?: throw IOException("nothing to publish"))
            cr.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            var saved = files[i].path
            runCatching {
                cr.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)?.use { c ->
                    if (c.moveToFirst()) {
                        val name = c.getString(0)
                        val path = c.getString(1) ?: ""
                        saved = path.removePrefix(basePath) + name
                    }
                }
            }
            state.pending.remove(key)
            state.done[key] = Triple(saved, hash, uri.toString())
            save()
            return saved
        }

        override fun discard(i: Int) {
            state.pending.remove(keys[i])?.let { runCatching { cr.delete(Uri.parse(it), null, null) } }
            save()
        }

        /** MediaStore has no empty folders; empty folders in an offer are skipped on Android. */
        override fun createDirs() {}

        override fun complete() { stateFile.delete() }

        override fun discardAll() {
            state.pending.values.forEach { runCatching { cr.delete(Uri.parse(it), null, null) } }
            stateFile.delete()
        }
    }
}
