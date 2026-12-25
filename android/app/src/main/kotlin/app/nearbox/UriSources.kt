package app.nearbox

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import app.nearbox.core.SendSource
import java.io.FileInputStream
import java.io.InputStream

/** A picked document sent by its content URI. */
class UriSource(private val ctx: Context, val item: PickedItem) : SendSource {
    override val rel: String get() = item.rel
    override val size: Long get() = item.size
    override val mtime: Long get() = item.mtime
    val uri: Uri = Uri.parse(item.uri)

    override fun open(offset: Long): InputStream {
        val cr = ctx.contentResolver
        if (offset > 0) {
            // Seek directly when the provider gives a real file descriptor.
            runCatching {
                val pfd = cr.openFileDescriptor(uri, "r")!!
                val fis = object : FileInputStream(pfd.fileDescriptor) {
                    override fun close() { super.close(); pfd.close() }
                }
                fis.channel.position(offset)
                return fis
            }
        }
        val s = cr.openInputStream(uri) ?: throw java.io.IOException("cannot read $rel")
        var left = offset
        while (left > 0) {
            val n = s.skip(left)
            if (n <= 0) {
                if (s.read() < 0) break
                left -= 1
            } else left -= n
        }
        return s
    }
}

object Picks {
    /** Keeps read access across app restarts where the provider allows it (needed for resume). */
    fun persist(ctx: Context, uri: Uri) {
        runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    fun describe(ctx: Context, uri: Uri, relPrefix: String = ""): PickedItem? {
        val cr = ctx.contentResolver
        var name: String? = null
        var size = -1L
        var mtime = 0L
        runCatching {
            cr.query(uri, null, null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    val mi = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (ni >= 0 && !c.isNull(ni)) name = c.getString(ni)
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                    if (mi >= 0 && !c.isNull(mi)) mtime = c.getLong(mi)
                }
            }
        }
        if (size < 0) size = runCatching { cr.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L }.getOrDefault(-1L)
        if (size < 0) return null // size unknown: can't be offered
        val n = (name ?: uri.lastPathSegment?.substringAfterLast('/') ?: "file").replace('/', '_')
        return PickedItem(uri.toString(), relPrefix + n, size, mtime)
    }

    /** The display name of a picked folder. */
    fun treeName(ctx: Context, tree: Uri): String = runCatching {
        ctx.contentResolver.query(
            DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)),
            arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null,
        )?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()?.replace('/', '_')?.takeIf { it.isNotBlank() } ?: "Folder"

    /** Every file inside a picked folder, keeping the folder's structure. */
    fun walkTree(ctx: Context, tree: Uri): Pair<List<PickedItem>, List<String>> {
        val cr = ctx.contentResolver
        val files = ArrayList<PickedItem>()
        val empty = ArrayList<String>()
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val rootName = runCatching {
            cr.query(DocumentsContract.buildDocumentUriUsingTree(tree, rootId), arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: "Folder"

        fun walk(docId: String, rel: String, depth: Int) {
            if (depth > 64) return
            val before = files.size + empty.size
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            val cols = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            )
            val rows = ArrayList<Array<Any?>>()
            runCatching {
                cr.query(children, cols, null, null, null)?.use { c ->
                    while (c.moveToNext()) {
                        rows.add(arrayOf(c.getString(0), c.getString(1), c.getString(2), if (c.isNull(3)) -1L else c.getLong(3), if (c.isNull(4)) 0L else c.getLong(4)))
                    }
                }
            }
            rows.sortBy { (it[1] as? String ?: "").lowercase() }
            for (r in rows) {
                val id = r[0] as String
                val name = (r[1] as? String ?: "file").replace('/', '_')
                if (r[2] == DocumentsContract.Document.MIME_TYPE_DIR) {
                    walk(id, "$rel/$name", depth + 1)
                } else {
                    val uri = DocumentsContract.buildDocumentUriUsingTree(tree, id)
                    var size = r[3] as Long
                    if (size < 0) size = runCatching { cr.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L }.getOrDefault(-1L)
                    if (size >= 0) files.add(PickedItem(uri.toString(), "$rel/$name", size, r[4] as Long))
                }
            }
            if (files.size + empty.size == before) empty.add(rel)
        }
        walk(rootId, rootName.replace('/', '_'), 0)
        return files to empty
    }
}
