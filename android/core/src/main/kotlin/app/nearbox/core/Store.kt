package app.nearbox.core

import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.channels.Channels
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/** What the receiver already holds for one offered file. */
sealed class Existing {
    object None : Existing()
    class Partial(val len: Long, val hasher: Hasher) : Existing()
    class Done(val name: String, val hash: String) : Existing()
}

/** Where received files go. The JVM build uses [FileReceiveStore]; Android uses MediaStore. */
interface ReceiveStore {
    /** Free bytes at the destination, or -1 if unknown. */
    fun available(): Long
    fun open(senderId: String, transferId: String, files: List<OfferFile>, dirs: List<String>, merge: Boolean = false): ReceiveSession
    fun cleanupOld() {}
}

interface ReceiveSession {
    fun existing(i: Int): Existing
    /** Opens file [i] for writing at [offset] (data after it is discarded). */
    fun openWrite(i: Int, offset: Long): OutputStream
    /** The hash matched: move to the final unique name, return it (relative, `/`-separated). */
    fun finalize(i: Int, hash: String): String
    fun discard(i: Int)
    fun createDirs()
    /** All files arrived: forget resume state. */
    fun complete()
    /** User cancelled: delete partial data and state. */
    fun discardAll()
}

/** Hashes the first [max] bytes of [f]. */
fun hashPrefix(f: File, max: Long): Pair<Long, Hasher> {
    val h = Hasher()
    var total = 0L
    f.inputStream().use { input ->
        val buf = ByteArray(Protocol.CHUNK)
        while (total < max) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), max - total).toInt())
            if (n <= 0) break
            h.update(buf, 0, n)
            total += n
        }
    }
    return total to h
}

/** Partial-data key (protocol section 5) plus an occurrence counter for duplicate paths. */
fun partialKey(senderId: String, path: String, size: Long, mtime: Long, occurrence: Int): String {
    val sb = StringBuilder()
    for (p in listOf(senderId, path, size.toString(), mtime.toString())) { sb.append(p); sb.append('\u0000') }
    sb.append(occurrence)
    return Crypto.sha256Hex(sb.toString().toByteArray(Charsets.UTF_8)).substring(0, 32)
}

/** Filesystem store with a `.nearbox-parts` staging folder (same layout as the Windows app). */
class FileReceiveStore(val root: File) : ReceiveStore {
    val staging = File(root, ".nearbox-parts")

    override fun available(): Long = root.apply { mkdirs() }.usableSpace

    override fun cleanupOld() {
        val cutoff = System.currentTimeMillis() - 7L * 24 * 3600 * 1000
        staging.listFiles()?.forEach { if (it.lastModified() < cutoff) it.delete() }
    }

    override fun open(senderId: String, transferId: String, files: List<OfferFile>, dirs: List<String>, merge: Boolean): ReceiveSession {
        staging.mkdirs()
        if (!staging.isDirectory) throw IOException("cannot create ${staging.path}")
        val tid = transferId.filter { it.isLetterOrDigit() }.take(32)
        val stateFile = File(staging, "${senderId.take(16)}-$tid.json")
        val state = runCatching { State.parse(stateFile.readText()) }.getOrElse { State() }
        val tops = LinkedHashSet<String>()
        files.filter { '/' in it.path }.forEach { tops.add(it.path.substringBefore('/')) }
        dirs.forEach { tops.add(it.substringBefore('/')) }
        val chosen = HashSet(state.top.values)
        for (t in tops) {
            if (t in state.top) continue
            // Folder sync reuses the folder instead of making "Camera (1)".
            if (merge) { state.top[t] = t; continue }
            val n = SafePaths.uniqueName(t) { exists(File(root, it)) || it in chosen }
            chosen.add(n)
            state.top[t] = n
        }
        val occ = HashMap<String, Int>()
        val keys = files.map {
            val k = occ.getOrDefault(it.path, 0)
            occ[it.path] = k + 1
            partialKey(senderId, it.path, it.size, it.mtime, k)
        }
        return Session(stateFile, state, files, dirs, keys).also { it.save() }
    }

    private fun exists(f: File) = Files.exists(f.toPath(), LinkOption.NOFOLLOW_LINKS)

    internal class State {
        val top = LinkedHashMap<String, String>()
        val done = LinkedHashMap<String, Pair<String, String>>()

        fun json(): String = Json.write(
            mapOf("top" to top, "done" to done.mapValues { mapOf("name" to it.value.first, "h" to it.value.second) }),
        )

        companion object {
            fun parse(s: String): State {
                val m = Json.parseObject(s)
                val st = State()
                (m["top"] as? Map<*, *>)?.forEach { (k, v) -> if (k is String && v is String) st.top[k] = v }
                (m["done"] as? Map<*, *>)?.forEach { (k, v) ->
                    val e = v as? Map<*, *> ?: return@forEach
                    val n = e["name"] as? String; val h = e["h"] as? String
                    if (k is String && n != null && h != null) st.done[k] = n to h
                }
                return st
            }
        }
    }

    private inner class Session(
        val stateFile: File,
        val state: State,
        val files: List<OfferFile>,
        val dirs: List<String>,
        val keys: List<String>,
    ) : ReceiveSession {
        fun part(i: Int) = File(staging, "${keys[i]}.part")

        fun save() {
            val tmp = File(stateFile.path + ".tmp")
            tmp.writeText(state.json())
            Files.move(tmp.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }

        override fun existing(i: Int): Existing {
            state.done[keys[i]]?.let { (name, h) -> if (exists(File(root, name))) return Existing.Done(name, h) }
            val p = part(i)
            if (!p.isFile || p.length() == 0L) return Existing.None
            if (p.length() > files[i].size) { p.delete(); return Existing.None }
            val (len, h) = hashPrefix(p, files[i].size)
            return Existing.Partial(len, h)
        }

        override fun openWrite(i: Int, offset: Long): OutputStream {
            val raf = RandomAccessFile(part(i), "rw")
            raf.setLength(offset)
            raf.seek(offset)
            return Channels.newOutputStream(raf.channel)
        }

        fun mapped(rel: String): String {
            val slash = rel.indexOf('/')
            if (slash < 0) return rel
            val top = rel.substring(0, slash)
            return (state.top[top] ?: top) + rel.substring(slash)
        }

        fun safeDir(relDir: String): File {
            var p = root
            for (c in relDir.split('/').filter { it.isNotEmpty() }) {
                p = File(p, c)
                val path = p.toPath()
                when {
                    Files.isSymbolicLink(path) -> throw IOException("refusing to follow a link")
                    Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> {}
                    exists(p) -> throw IOException("a file is in the way")
                    else -> if (!p.mkdir()) throw IOException("cannot create folder $c")
                }
            }
            if (!p.canonicalPath.startsWith(root.canonicalPath)) throw IOException("path escapes the receive folder")
            return p
        }

        override fun finalize(i: Int, hash: String): String {
            val rel = mapped(files[i].path)
            val dirRel = rel.substringBeforeLast('/', "")
            val name = rel.substringAfterLast('/')
            val dir = safeDir(dirRel)
            repeat(100) {
                val finalName = SafePaths.uniqueName(name) { exists(File(dir, it)) }
                val target = File(dir, finalName)
                // Reserve the name atomically so nothing existing is ever replaced.
                try {
                    Files.createFile(target.toPath())
                } catch (e: java.nio.file.FileAlreadyExistsException) {
                    return@repeat
                }
                try {
                    Files.move(part(i).toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } catch (e: IOException) {
                    target.delete(); throw e
                }
                val saved = if (dirRel.isEmpty()) finalName else "$dirRel/$finalName"
                state.done[keys[i]] = saved to hash
                runCatching { save() }
                return saved
            }
            throw IOException("could not find a free name for $name")
        }

        override fun discard(i: Int) { part(i).delete() }
        override fun createDirs() { dirs.forEach { safeDir(mapped(it)) } }
        override fun complete() { stateFile.delete() }
        override fun discardAll() { files.indices.forEach { part(it).delete() }; complete() }
    }
}
