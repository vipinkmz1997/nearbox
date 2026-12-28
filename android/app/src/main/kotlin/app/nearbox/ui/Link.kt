@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.nearbox.ui

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.nearbox.Direct
import app.nearbox.Engine
import app.nearbox.Format
import app.nearbox.MainActivity
import app.nearbox.core.LinkServer
import kotlinx.coroutines.delay

/**
 * Link a computer: the phone opens a small web page, and any computer's browser on the same Wi-Fi
 * (or on this phone's hotspot) sends and gets files with it. Nothing is installed on the computer.
 */
@Composable
internal fun LinkSheet(activity: MainActivity, engine: Engine, onAddFiles: () -> Unit, onAddFolder: () -> Unit, onClose: () -> Unit, onMessage: (String) -> Unit) {
    val ex = LocalExtra.current
    val link by engine.link.collectAsStateWithLifecycle()
    val hotspot by engine.hotspot.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) { if (engine.link.value == null) engine.startLink() }
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(700); tick++ } }
    var starting by remember { mutableStateOf(false) }
    val perms = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        if (res.values.all { it }) {
            starting = true
            Direct.startHotspot(activity) { h, err ->
                starting = false
                engine.hotspot.value = h
                if (h != null) engine.restartNetworking() else onMessage(err ?: "Couldn't start the hotspot.")
            }
        } else onMessage("Nearbox needs that permission to start the hotspot.")
    }
    Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
        Text("Link a computer", style = MaterialTheme.typography.titleLarge)
        Text("Any computer can send and get files through its web browser. Nothing to install on it, and no internet needed.",
            style = MaterialTheme.typography.bodySmall, color = ex.muted)
        Spacer(Modifier.height(14.dp))
        val s = link
        if (s == null) {
            Text("Opening the link…", color = ex.muted)
            return@Column
        }
        val hosts = remember(s, hotspot, tick / 7) { engine.roomHosts() }
        var host by remember(s) { mutableStateOf<String?>(null) }
        val ip = host?.takeIf { it in hosts } ?: hosts.firstOrNull()
        val h = hotspot
        if (ip == null) {
            Text("Connect this phone to Wi-Fi, or start its hotspot below, to get the address.", color = Warn)
        } else {
            val url = s.url(ip)
            if (h != null) {
                Text("1. On the computer, join this Wi-Fi", style = MaterialTheme.typography.labelLarge)
                SelectionContainer {
                    Column {
                        Text(h.ssid, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Text("Password: ${h.password}", fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodyMedium)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Text("2. Open this address in its browser", style = MaterialTheme.typography.labelLarge)
            } else {
                Text("On the computer, open this address in any browser", style = MaterialTheme.typography.labelLarge)
            }
            SelectionContainer {
                Text(url.removeSuffix("/").removePrefix("http://"), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold, modifier = Modifier.padding(vertical = 4.dp))
            }
            if (hosts.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                hosts.forEach { a -> FilterChip(selected = a == ip, onClick = { host = a }, label = { Text(a) }) }
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                if (h != null) QrTile(h.wifiQr, "Join the Wi-Fi")
                QrTile(url, "Or scan the address")
            }
            Spacer(Modifier.height(8.dp))
            Text("You allow each computer here before it can see or send anything.", style = MaterialTheme.typography.bodySmall, color = ex.muted)
        }
        if (h == null) {
            // The address only opens on the same network as this phone: the hotspot is the way round that.
            Spacer(Modifier.height(12.dp))
            Card { Column {
                Text("Page won't open?", style = MaterialTheme.typography.titleSmall)
                Text("The other device has to be on the same Wi-Fi as this phone. If it's on another network, or there's no Wi-Fi, use this phone's hotspot: it joins that, then opens the address.",
                    style = MaterialTheme.typography.bodySmall, color = ex.muted, modifier = Modifier.padding(vertical = 6.dp))
                OutlinedButton(enabled = !starting, onClick = {
                    perms.launch(if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION))
                }) { Text(if (starting) "Starting the hotspot…" else "Use this phone's hotspot") }
            } }
        } else {
            Text("A phone that joins the hotspot may need its mobile data off for a moment to open the page.",
                style = MaterialTheme.typography.bodySmall, color = ex.muted, modifier = Modifier.padding(top = 6.dp))
        }

        // Read the server's state again on every tick.
        val visitors = remember(s, tick) { s.visitors.filter { it.state == "allowed" } }
        val shared = remember(s, tick) { s.shared }
        val uploads = remember(s, tick) { s.uploads.reversed() }

        if (visitors.isNotEmpty()) {
            Heading("Computers")
            visitors.forEach { v ->
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Icon(Glyphs.Pc, null, modifier = Modifier.size(22.dp))
                    Spacer(Modifier.width(10.dp))
                    Column(Modifier.weight(1f)) {
                        Text(v.agent, style = MaterialTheme.typography.titleSmall)
                        Text("${v.ip} · ${if (v.connected) "connected" else "page closed"} · ${v.received.get()} received · ${v.downloaded.get()} downloaded",
                            style = MaterialTheme.typography.bodySmall, color = ex.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = { engine.linkAnswer(v.id, false) }) { Text("Remove", color = Bad) }
                }
            }
        }

        Heading("Send to the computer")
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = onAddFiles, modifier = Modifier.weight(1f)) { Text("Add files") }
            OutlinedButton(onClick = onAddFolder, modifier = Modifier.weight(1f)) { Text("Add a folder") }
        }
        if (shared.isEmpty()) {
            Text("Files you add show up on the computer's page, ready to download.", style = MaterialTheme.typography.bodySmall, color = ex.muted,
                modifier = Modifier.padding(top = 6.dp))
        } else {
            shared.take(30).forEach { f -> SharedRow(f) { s.unshare(f.id); tick++ } }
            if (shared.size > 30) Text("and ${shared.size - 30} more", style = MaterialTheme.typography.bodySmall, color = ex.muted)
            if (shared.size > 1) TextButton(onClick = { s.unshareAll(); tick++ }) { Text("Remove all") }
        }

        if (uploads.isNotEmpty()) {
            Heading("From the computer")
            uploads.take(20).forEach { u -> UploadRow(u) }
            Text("Saved in Download/Nearbox.", style = MaterialTheme.typography.bodySmall, color = ex.muted, modifier = Modifier.padding(top = 4.dp))
        }

        Spacer(Modifier.height(18.dp))
        OutlinedButton(onClick = { engine.stopLink(); onClose() }) { Text("Close the link") }
        Text("The link also closes when you close Nearbox.", style = MaterialTheme.typography.bodySmall, color = ex.muted, modifier = Modifier.padding(top = 4.dp))
    }
}

@Composable
private fun Heading(t: String) {
    Text(t, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 18.dp, bottom = 6.dp))
}

@Composable
private fun SharedRow(f: LinkServer.Shared, onRemove: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text(f.src.rel.substringAfterLast('/'), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(Format.bytes(f.src.size), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
        }
        IconButton(onClick = onRemove) { Icon(Glyphs.Close, "Stop offering ${f.src.rel.substringAfterLast('/')}", modifier = Modifier.size(18.dp)) }
    }
}

@Composable
private fun UploadRow(u: LinkServer.Upload) {
    val ex = LocalExtra.current
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(u.path.substringAfterLast('/'), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (u.done) {
            Text("Saved" + (u.savedAs?.let { " as $it" } ?: "") + " · ${Format.bytes(u.size)}", style = MaterialTheme.typography.bodySmall, color = Ok,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        } else {
            val frac = if (u.size > 0) (u.have.toFloat() / u.size).coerceIn(0f, 1f) else 0f
            LinearProgressIndicator(progress = { frac }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
            Text("${Format.bytes(u.have)} of ${Format.bytes(u.size)}", style = MaterialTheme.typography.bodySmall, color = ex.muted)
        }
    }
}

/** Asks whether a browser that opened the link may connect. */
@Composable
internal fun LinkAskDialog(engine: Engine, v: LinkServer.Visitor) {
    // A browser that stops asking (page closed) drops off by itself.
    LaunchedEffect(v.id) { while (true) { delay(3000); engine.refreshLinkAsks() } }
    AlertDialog(
        onDismissRequest = {},
        title = { Text("Let this computer connect?") },
        text = {
            Column {
                Text("${v.agent} at ${v.ip} opened your link. Once you allow it, it can download the files you add and send files to this phone.")
                Spacer(Modifier.height(12.dp))
                Text("Check the computer shows this code", style = MaterialTheme.typography.labelLarge, color = LocalExtra.current.muted)
                Text(v.code, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
            }
        },
        confirmButton = { Button(onClick = { engine.linkAnswer(v.id, true) }) { Text("Allow") } },
        dismissButton = { TextButton(onClick = { engine.linkAnswer(v.id, false) }) { Text("Turn away", color = Bad) } },
    )
}
