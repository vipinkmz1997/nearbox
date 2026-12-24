package app.nearbox

import android.content.Context
import android.os.Build
import android.provider.Settings as SysSettings
import app.nearbox.core.DevType
import app.nearbox.core.Json
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import java.io.File

data class Trusted(val id: String, val name: String, val dev: DevType)

data class AppSettings(
    val name: String,
    /** everyone | trusted | off */
    val receiveMode: String = "everyone",
    /** system | light | dark */
    val theme: String = "system",
    val trusted: List<Trusted> = emptyList(),
)

/** A file picked for sending, remembered so a paused send can be resumed. */
data class PickedItem(val uri: String, val rel: String, val size: Long, val mtime: Long)

data class HistoryItem(
    val id: String,
    val send: Boolean,
    val peerId: String,
    val peerName: String,
    val peerDev: DevType,
    val files: Int,
    val bytes: Long,
    /** completed | partial | declined | cancelled | paused | failed */
    val outcome: String,
    val detail: String?,
    val timeMs: Long,
    val names: List<String>,
    val items: List<PickedItem> = emptyList(),
    val addr: String? = null,
    val port: Int = 0,
) {
    val resumable: Boolean get() = send && items.isNotEmpty() && outcome in setOf("paused", "failed", "cancelled")
}

/** Settings in SharedPreferences, history in a small JSON file. */
class Prefs(private val ctx: Context) {
    private val sp = ctx.getSharedPreferences("nearbox", Context.MODE_PRIVATE)
    private val historyFile = File(ctx.filesDir, "history.json")

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<AppSettings> = _settings
    private val _history = MutableStateFlow(loadHistory())
    val history: StateFlow<List<HistoryItem>> = _history

    private fun defaultName(): String {
        val n = runCatching { SysSettings.Global.getString(ctx.contentResolver, SysSettings.Global.DEVICE_NAME) }.getOrNull()
        return (n?.takeIf { it.isNotBlank() } ?: Build.MODEL ?: "Android phone").take(40)
    }

    private fun loadSettings(): AppSettings {
        val trusted = runCatching {
            (Json.parse(sp.getString("trusted", "[]") ?: "[]") as List<*>).mapNotNull {
                val m = it as? Map<*, *> ?: return@mapNotNull null
                Trusted(m["id"] as? String ?: return@mapNotNull null, m["name"] as? String ?: "", DevType.parse(m["dev"] as? String))
            }
        }.getOrElse { emptyList() }
        return AppSettings(
            name = sp.getString("name", null) ?: defaultName(),
            receiveMode = sp.getString("receiveMode", "everyone") ?: "everyone",
            theme = sp.getString("theme", "system") ?: "system",
            trusted = trusted,
        )
    }

    fun update(f: (AppSettings) -> AppSettings) {
        _settings.update(f)
        val s = _settings.value
        sp.edit()
            .putString("name", s.name)
            .putString("receiveMode", s.receiveMode)
            .putString("theme", s.theme)
            .putString("trusted", Json.write(s.trusted.map { mapOf("id" to it.id, "name" to it.name, "dev" to it.dev.wire) }))
            .apply()
    }

    var onboarded: Boolean
        get() = sp.getBoolean("onboarded", false)
        set(v) { sp.edit().putBoolean("onboarded", v).apply() }

    private fun loadHistory(): List<HistoryItem> = runCatching {
        (Json.parse(historyFile.readText()) as List<*>).mapNotNull { e ->
            val m = e as? Map<*, *> ?: return@mapNotNull null
            HistoryItem(
                id = m["id"] as String,
                send = m["send"] == true,
                peerId = m["peerId"] as? String ?: "",
                peerName = m["peerName"] as? String ?: "",
                peerDev = DevType.parse(m["peerDev"] as? String),
                files = (m["files"] as? Long ?: 0L).toInt(),
                bytes = m["bytes"] as? Long ?: 0L,
                outcome = m["outcome"] as? String ?: "",
                detail = m["detail"] as? String,
                timeMs = m["timeMs"] as? Long ?: 0L,
                names = (m["names"] as? List<*>)?.mapNotNull { it as? String } ?: emptyList(),
                items = (m["items"] as? List<*>)?.mapNotNull { i ->
                    val x = i as? Map<*, *> ?: return@mapNotNull null
                    PickedItem(x["uri"] as? String ?: return@mapNotNull null, x["rel"] as? String ?: "", x["size"] as? Long ?: 0L, x["mtime"] as? Long ?: 0L)
                } ?: emptyList(),
                addr = m["addr"] as? String,
                port = (m["port"] as? Long ?: 0L).toInt(),
            )
        }
    }.getOrElse { emptyList() }

    fun addHistory(item: HistoryItem) {
        _history.update { (listOf(item) + it.filter { h -> h.id != item.id }).take(100) }
        saveHistory()
    }

    fun clearHistory() {
        _history.value = emptyList()
        saveHistory()
    }

    private fun saveHistory() {
        val list = _history.value.map { h ->
            mapOf(
                "id" to h.id, "send" to h.send, "peerId" to h.peerId, "peerName" to h.peerName, "peerDev" to h.peerDev.wire,
                "files" to h.files.toLong(), "bytes" to h.bytes, "outcome" to h.outcome, "detail" to h.detail, "timeMs" to h.timeMs,
                "names" to h.names, "addr" to h.addr, "port" to h.port.toLong(),
                "items" to h.items.map { mapOf("uri" to it.uri, "rel" to it.rel, "size" to it.size, "mtime" to it.mtime) },
            )
        }
        runCatching {
            val tmp = File(historyFile.path + ".tmp")
            tmp.writeText(Json.write(list))
            tmp.renameTo(historyFile)
        }
    }
}
