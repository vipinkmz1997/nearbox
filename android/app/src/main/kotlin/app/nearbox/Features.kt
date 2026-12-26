package app.nearbox

import android.content.Context
import app.nearbox.core.DevType
import app.nearbox.core.Json
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.io.File

/** One chat message. [status]: sending | waiting | sent | declined | failed | received. */
data class ChatMsg(val id: String, val out: Boolean, val text: String, val timeMs: Long, val status: String, val code: String? = null)

/** Messages with one device. [allowed]: its messages arrive without asking. */
data class Conversation(val peerId: String, val name: String, val dev: DevType, val allowed: Boolean, val unread: Int, val msgs: List<ChatMsg>)

/** Conversations, kept in the app's private storage (chats.json). */
class ChatStore(ctx: Context) {
    private val file = File(ctx.filesDir, "chats.json")
    private val _flow = MutableStateFlow(load())
    val flow: StateFlow<Map<String, Conversation>> = _flow

    @Synchronized
    private fun change(peerId: String, name: String?, dev: DevType?, f: (Conversation) -> Conversation) {
        val old = _flow.value[peerId] ?: Conversation(peerId, name ?: "", dev ?: DevType.PC, false, 0, emptyList())
        var c = f(if (!name.isNullOrEmpty()) old.copy(name = name) else old)
        if (c.msgs.size > KEEP) c = c.copy(msgs = c.msgs.takeLast(KEEP))
        _flow.value = _flow.value + (peerId to c)
        save()
    }

    fun allowed(peerId: String) = _flow.value[peerId]?.allowed == true
    fun allow(peerId: String, name: String, dev: DevType) = change(peerId, name, dev) { it.copy(allowed = true) }

    /** A message from this phone; replies to it come in without asking. */
    fun send(peerId: String, name: String, dev: DevType, id: String, text: String) = change(peerId, name, dev) {
        it.copy(allowed = true, msgs = it.msgs + ChatMsg(id, true, text, System.currentTimeMillis(), "sending"))
    }

    fun receive(peerId: String, name: String, dev: DevType, id: String, text: String, read: Boolean) = change(peerId, name, dev) {
        it.copy(allowed = true, unread = if (read) 0 else it.unread + 1, msgs = it.msgs + ChatMsg(id, false, text, System.currentTimeMillis(), "received"))
    }

    fun setStatus(peerId: String, id: String, status: String, code: String?) = change(peerId, null, null) { c ->
        c.copy(msgs = c.msgs.map { if (it.id == id) it.copy(status = status, code = code) else it })
    }

    /** Takes a message out (to send it again) and returns its text. */
    fun remove(peerId: String, id: String): String? {
        val m = _flow.value[peerId]?.msgs?.firstOrNull { it.id == id && it.out } ?: return null
        change(peerId, null, null) { c -> c.copy(msgs = c.msgs.filter { it.id != id }) }
        return m.text
    }

    fun read(peerId: String) { if ((_flow.value[peerId]?.unread ?: 0) > 0) change(peerId, null, null) { it.copy(unread = 0) } }
    fun clear(peerId: String) = change(peerId, null, null) { it.copy(unread = 0, msgs = emptyList()) }

    private fun save() {
        runCatching {
            val list = _flow.value.values.map { c ->
                mapOf("peer" to c.peerId, "name" to c.name, "dev" to c.dev.wire, "allowed" to c.allowed, "unread" to c.unread.toLong(),
                    "msgs" to c.msgs.map { m -> mapOf("id" to m.id, "out" to m.out, "text" to m.text, "t" to m.timeMs, "s" to m.status) })
            }
            val tmp = File(file.path + ".tmp")
            tmp.writeText(Json.write(list))
            tmp.renameTo(file)
        }
    }

    private fun load(): Map<String, Conversation> = runCatching {
        (Json.parse(file.readText()) as List<*>).mapNotNull { e ->
            val m = e as? Map<*, *> ?: return@mapNotNull null
            val peer = m["peer"] as? String ?: return@mapNotNull null
            val msgs = (m["msgs"] as? List<*>).orEmpty().mapNotNull { x ->
                val mm = x as? Map<*, *> ?: return@mapNotNull null
                // A send that was still going when the app closed didn't arrive.
                val s = (mm["s"] as? String ?: "sent").let { if (it == "sending" || it == "waiting") "failed" else it }
                ChatMsg(mm["id"] as? String ?: "", mm["out"] == true, mm["text"] as? String ?: "", (mm["t"] as? Number)?.toLong() ?: 0, s)
            }
            peer to Conversation(peer, m["name"] as? String ?: "", DevType.parse(m["dev"] as? String), m["allowed"] == true, (m["unread"] as? Number)?.toInt() ?: 0, msgs)
        }.toMap()
    }.getOrElse { emptyMap() }

    companion object { const val KEEP = 300 }
}
