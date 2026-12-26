@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.nearbox.ui

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Matrix
import android.graphics.Paint
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.nearbox.ChatMsg
import app.nearbox.Device
import app.nearbox.Direct
import app.nearbox.Engine
import app.nearbox.Format
import app.nearbox.core.DevType
import app.nearbox.core.DocScan
import app.nearbox.core.Pdf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/** Opens a web page (a room) in the browser. */
internal fun openWeb(ctx: Context, url: String) {
    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
}

@Composable
private fun Avatar(dev: DevType, size: Int = 40) {
    Box(Modifier.size(size.dp).clip(RoundedCornerShape((size / 3).dp)).background(BrandGradient), contentAlignment = Alignment.Center) {
        Icon(if (dev == DevType.PC) Glyphs.Pc else Glyphs.Phone, null, tint = Color.White, modifier = Modifier.size((size / 2).dp))
    }
}

// ---------------------------------------------------------------- chat

@Composable
internal fun ChatSheet(engine: Engine, devices: List<Device>, peer: String?, onPeer: (String?) -> Unit) {
    val convs by engine.chats.flow.collectAsStateWithLifecycle()
    val ex = LocalExtra.current
    if (peer == null) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
            Text("Messages", style = MaterialTheme.typography.titleLarge)
            Text("Quick messages to phones and PCs nearby, with no internet.", style = MaterialTheme.typography.bodySmall, color = ex.muted)
            Spacer(Modifier.height(12.dp))
            val list = convs.values.filter { it.msgs.isNotEmpty() }.sortedByDescending { it.msgs.last().timeMs }
            val others = devices.filter { d -> d.receiving && list.none { it.peerId == d.id } }
            list.forEach { c ->
                ConvRow(c.dev, c.name, (if (c.msgs.last().out) "You: " else "") + c.msgs.last().text, c.unread) { onPeer(c.peerId) }
            }
            if (others.isNotEmpty()) {
                Text("Nearby", style = MaterialTheme.typography.labelLarge, color = ex.muted, modifier = Modifier.padding(top = 10.dp, bottom = 4.dp))
                others.forEach { d -> ConvRow(d.dev, d.name, "Start a conversation", 0) { onPeer(d.id) } }
            }
            if (list.isEmpty() && others.isEmpty()) Text("Open Nearbox on the other device first. It appears here when it's nearby.", color = ex.muted)
        }
        return
    }
    val c = convs[peer]
    val d = devices.firstOrNull { it.id == peer }
    val name = d?.name ?: c?.name ?: "Device"
    val msgs = c?.msgs ?: emptyList()
    DisposableEffect(peer) { engine.openChat = peer; onDispose { engine.openChat = null } }
    LaunchedEffect(peer, msgs.size) { engine.readChat(peer) }
    var draft by remember(peer) { mutableStateOf("") }
    val state = rememberLazyListState()
    LaunchedEffect(msgs.size) { if (msgs.isNotEmpty()) state.animateScrollToItem(msgs.size - 1) }
    Column(Modifier.fillMaxWidth().heightIn(min = 360.dp, max = 640.dp).imePadding().padding(bottom = 16.dp)) {
        Row(Modifier.padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { onPeer(null) }) { Icon(Glyphs.Back, "All messages") }
            Avatar(d?.dev ?: c?.dev ?: DevType.PC, 34)
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (d?.receiving == true) "Nearby" else "Not nearby", style = MaterialTheme.typography.bodySmall, color = ex.muted)
            }
            if (msgs.isNotEmpty()) TextButton(onClick = { engine.clearChat(peer) }) { Text("Clear") }
        }
        LazyColumn(Modifier.weight(1f, fill = false).fillMaxWidth().padding(horizontal = 14.dp), state = state, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (msgs.isEmpty()) item {
                Text("No messages yet. Messages go straight to $name over your local network.", color = ex.muted, style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(vertical = 24.dp))
            }
            items(msgs, key = { it.id }) { m -> Bubble(m, name) { engine.retryChat(peer, m.id) } }
        }
        Row(Modifier.padding(horizontal = 14.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(draft, { draft = it.take(4000) }, Modifier.weight(1f), enabled = d?.receiving == true, maxLines = 4,
                placeholder = { Text(if (d?.receiving == true) "Message" else "$name isn't nearby right now") }, shape = RoundedCornerShape(18.dp))
            Spacer(Modifier.width(8.dp))
            IconButton(onClick = { if (d != null) { engine.sendChat(d, draft); draft = "" } }, enabled = d?.receiving == true && draft.isNotBlank(),
                modifier = Modifier.clip(CircleShape).background(MaterialTheme.colorScheme.primary)) { Icon(Glyphs.Send, "Send", tint = Color.White) }
        }
    }
}

@Composable
private fun ConvRow(dev: DevType, name: String, sub: String, unread: Int, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Avatar(dev)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (unread > 0) Text("$unread", color = Color.White, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.labelMedium,
            modifier = Modifier.clip(RoundedCornerShape(99.dp)).background(MaterialTheme.colorScheme.primary).padding(horizontal = 8.dp, vertical = 2.dp))
    }
}

@Composable
private fun Bubble(m: ChatMsg, name: String, onRetry: () -> Unit) {
    val ex = LocalExtra.current
    val time = remember(m.timeMs) { SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(m.timeMs)) }
    Column(Modifier.fillMaxWidth(), horizontalAlignment = if (m.out) Alignment.End else Alignment.Start) {
        Text(m.text, color = if (m.out) Color.White else MaterialTheme.colorScheme.onSurface, style = MaterialTheme.typography.bodyLarge,
            modifier = Modifier.widthIn(max = 300.dp).clip(RoundedCornerShape(18.dp)).background(if (m.out) MaterialTheme.colorScheme.primary else ex.card2)
                .padding(horizontal = 12.dp, vertical = 8.dp))
        val warn = m.out && (m.status == "failed" || m.status == "declined")
        val label = when {
            !m.out || m.status == "sent" -> time
            m.status == "waiting" -> if (m.code != null) "Waiting for $name to accept · code ${Format.code(m.code)}" else "Waiting for $name…"
            m.status == "sending" -> "Sending…"
            m.status == "declined" -> "$name declined · tap to try again"
            else -> "Not delivered · tap to try again"
        }
        Text(label, style = MaterialTheme.typography.labelSmall, color = if (warn) Warn else ex.muted,
            modifier = (if (warn) Modifier.clickable(onClick = onRetry) else Modifier).padding(horizontal = 6.dp, vertical = 2.dp))
    }
}


// ---------------------------------------------------------------- room broadcast

@Composable
internal fun RoomSheet(engine: Engine, picked: Pending?, onPickFiles: () -> Unit, onPickFolder: () -> Unit, onStart: (String) -> Unit) {
    val ex = LocalExtra.current
    val room by engine.room.collectAsStateWithLifecycle()
    val hotspot by engine.hotspot.collectAsStateWithLifecycle()
    Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
        Text("Share with a room", style = MaterialTheme.typography.titleLarge)
        val r = room
        if (r != null) {
            var tick by remember { mutableIntStateOf(0) }
            LaunchedEffect(r) { while (true) { delay(2000); tick++ } }
            val hosts = remember(r, hotspot, tick / 5) { engine.roomHosts() }
            var host by remember(r) { mutableStateOf<String?>(null) }
            val ip = host?.takeIf { it in hosts } ?: hosts.firstOrNull() ?: "0.0.0.0"
            val url = r.url(ip)
            Text("${r.name} · ${r.files.size} file${if (r.files.size == 1) "" else "s"} · ${Format.bytes(r.bytes)}", style = MaterialTheme.typography.bodySmall, color = ex.muted)
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                val h = hotspot
                if (h != null) QrTile(h.wifiQr, "1. Join Wi-Fi ${h.ssid}")
                QrTile(url, if (h != null) "2. Open the room" else "Scan with a phone camera")
            }
            Spacer(Modifier.height(10.dp))
            Text(url, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            if (hosts.size > 1) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                hosts.forEach { a -> FilterChip(selected = a == ip, onClick = { host = a }, label = { Text(a) }) }
            }
            Spacer(Modifier.height(10.dp))
            key(tick) {
                Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                    Stat("${r.visitorCount}", "opened it"); Stat("${r.downloads.get()}", "downloads"); Stat("${r.active.get()}", "downloading now")
                }
            }
            Spacer(Modifier.height(8.dp))
            Text("People need to be on the same Wi-Fi as this phone, or join its hotspot (Connect directly). If the page won't open on a phone, turning off its mobile data for a moment usually helps. The room stays open while Nearbox runs.",
                style = MaterialTheme.typography.bodySmall, color = ex.muted)
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = { engine.stopRoom() }) { Text("Stop sharing") }
        } else if (picked != null) {
            var name by remember(picked) { mutableStateOf(picked.items.singleOrNull()?.rel?.substringAfterLast('/') ?: picked.items.first().rel.substringBefore('/').takeIf { picked.items.all { i -> i.rel.startsWith("$it/") } } ?: "Files from ${engine.local.name}") }
            Text("${picked.items.size} file${if (picked.items.size == 1) "" else "s"} · ${Format.bytes(picked.items.sumOf { it.size })}. Everyone on this network can open the room and download them until you stop sharing.",
                style = MaterialTheme.typography.bodySmall, color = ex.muted)
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(name, { name = it.take(60) }, label = { Text("Room name (people see this)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(12.dp))
            Button(onClick = { onStart(name) }, modifier = Modifier.fillMaxWidth()) { Text("Open room") }
        } else {
            Text("Let everyone nearby pick files from this phone, like a class or a meeting. They scan a code with their camera and download in the browser. No app or account needed.",
                style = MaterialTheme.typography.bodySmall, color = ex.muted)
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = onPickFiles, modifier = Modifier.weight(1f)) { Text("Share files") }
                OutlinedButton(onClick = onPickFolder, modifier = Modifier.weight(1f)) { Text("Share a folder") }
            }
        }
    }
}

@Composable
private fun Stat(v: String, label: String) {
    Column {
        Text(v, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
        Text(label, style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
    }
}

@Composable
private fun QrTile(text: String, label: String) {
    val bmp = remember(text) { Direct.qrBitmap(text, 520).asImageBitmap() }
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Image(bmp, label, Modifier.size(150.dp).clip(RoundedCornerShape(12.dp)))
        Spacer(Modifier.height(6.dp))
        Text(label, style = MaterialTheme.typography.labelMedium, maxLines = 2)
    }
}

// ---------------------------------------------------------------- point to send

@Composable
internal fun PointSheet(count: Int, onResult: (String) -> Unit) {
    Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
        Text("Point at your PC", style = MaterialTheme.typography.titleLarge)
        Text("Aim at the code under Receive in Nearbox on the PC. ${if (count == 1) "Your file goes" else "Your $count files go"} straight to it, with no question on the PC.",
            style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
        Spacer(Modifier.height(14.dp))
        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(22.dp)).background(Color.Black)) {
            QrScanner(Modifier.fillMaxSize(), onResult)
            Box(Modifier.align(Alignment.Center).size(220.dp).border(3.dp, Color.White.copy(alpha = 0.85f), RoundedCornerShape(24.dp)))
        }
    }
}

// ---------------------------------------------------------------- scan to PC

private class ScanPage(val bitmap: Bitmap)

/** Takes photos of a document, finds its edges, straightens and cleans each page and sends them as one PDF. */
@Composable
internal fun ScanScreen(engine: Engine, devices: List<Device>, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val pages = remember { mutableStateListOf<ScanPage>() }
    var photo by remember { mutableStateOf<Bitmap?>(null) }
    var quad by remember { mutableStateOf<FloatArray?>(null) }
    var mode by remember { mutableStateOf(DocScan.Mode.CLEAN) }
    var busy by remember { mutableStateOf(false) }
    var picking by remember { mutableStateOf(false) }
    val capture = remember { ImageCapture.Builder().setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY).build() }
    val ex = LocalExtra.current

    fun finish(target: Device?) {
        busy = true
        scope.launch {
            val file = withContext(Dispatchers.Default) { runCatching { writePdf(ctx, pages.map { it.bitmap }) }.getOrNull() }
            busy = false
            if (file == null) { engine.messages.tryEmit("Couldn't make the PDF."); return@launch }
            if (target != null) engine.sendFile(target, file) else {
                val ok = withContext(Dispatchers.IO) { saveToDownloads(ctx, file) }
                engine.messages.tryEmit(if (ok) "Saved ${file.name} in Downloads/Nearbox" else "Couldn't save the PDF.")
            }
            onClose()
        }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            val p = photo
            val q = quad
            when {
                picking -> Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding().navigationBarsPadding()) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { picking = false }) { Icon(Glyphs.Back, "Back") }
                        Text("Send ${pages.size} page${if (pages.size == 1) "" else "s"} as PDF", style = MaterialTheme.typography.titleLarge)
                    }
                    val pcs = devices.sortedBy { it.dev != DevType.PC }
                    PickDeviceSheet(pcs, pages.size, title = "Send the PDF to…", note = "Or keep it on this phone.") { d -> picking = false; finish(d) }
                    TextButton(onClick = { picking = false; finish(null) }, modifier = Modifier.padding(horizontal = 12.dp)) { Text("Save on this phone instead") }
                }
                p != null && q != null -> Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                    Text("Drag the corners to the page's edges", color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(16.dp))
                    CornerEditor(p, q, Modifier.weight(1f).fillMaxWidth()) { quad = it }
                    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(DocScan.Mode.CLEAN to "Clean", DocScan.Mode.GRAY to "Black and white", DocScan.Mode.COLOR to "Photo").forEach { (m, label) ->
                            FilterChip(selected = mode == m, onClick = { mode = m }, label = { Text(label) })
                        }
                    }
                    Row(Modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedButton(onClick = { photo = null; quad = null }, modifier = Modifier.weight(1f)) { Text("Retake", color = Color.White) }
                        Button(onClick = {
                            busy = true
                            val src = p; val corners = q; val m = mode
                            scope.launch {
                                val page = withContext(Dispatchers.Default) { straighten(src, corners, m) }
                                pages.add(ScanPage(page)); photo = null; quad = null; busy = false
                            }
                        }, modifier = Modifier.weight(1f), enabled = !busy) { Text("Keep page") }
                    }
                }
                else -> Box(Modifier.fillMaxSize()) {
                    CameraPreview(capture, Modifier.fillMaxSize())
                    Column(Modifier.align(Alignment.TopStart).statusBarsPadding().padding(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(onClick = onClose) { Icon(Glyphs.Close, "Close", tint = Color.White) }
                            Text(if (pages.isEmpty()) "Scan to PC" else "Page ${pages.size + 1}", color = Color.White, style = MaterialTheme.typography.titleMedium)
                        }
                        Text("Lay the page on a darker surface, in good light.", color = Color.White.copy(alpha = 0.8f), style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(start = 12.dp))
                    }
                    Column(Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(bottom = 20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        if (pages.isNotEmpty()) LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 14.dp)) {
                            items(pages.size) { i ->
                                Box {
                                    Image(pages[i].bitmap.asImageBitmap(), "Page ${i + 1}", Modifier.size(56.dp, 74.dp).clip(RoundedCornerShape(6.dp)), contentScale = ContentScale.Crop)
                                    Text("✕", color = Color.White, modifier = Modifier.align(Alignment.TopEnd).clip(CircleShape).background(Color.Black.copy(alpha = 0.6f))
                                        .clickable { pages.removeAt(i) }.padding(horizontal = 6.dp))
                                }
                            }
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                            Spacer(Modifier.width(96.dp))
                            Box(Modifier.size(76.dp).clip(CircleShape).border(4.dp, Color.White, CircleShape).padding(8.dp).clip(CircleShape).background(Color.White)
                                .clickable(enabled = !busy) {
                                    busy = true
                                    takePhoto(ctx, capture) { bmp ->
                                        busy = false
                                        if (bmp == null) engine.messages.tryEmit("Couldn't take the photo. Try again.")
                                        else { photo = bmp; quad = findPage(bmp) }
                                    }
                                })
                            if (pages.isNotEmpty()) Button(onClick = { picking = true }, modifier = Modifier.width(96.dp)) { Text("Done") } else Spacer(Modifier.width(96.dp))
                        }
                    }
                }
            }
            if (busy) CircularProgressIndicator(Modifier.align(Alignment.Center), color = Color.White)
        }
    }
}

@Composable
private fun CameraPreview(capture: ImageCapture, modifier: Modifier) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    DisposableEffect(Unit) { onDispose { runCatching { ProcessCameraProvider.getInstance(ctx).get().unbindAll() } } }
    AndroidView(modifier = modifier, factory = { c ->
        val view = PreviewView(c)
        val future = ProcessCameraProvider.getInstance(c)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build()
            preview.setSurfaceProvider(view.surfaceProvider)
            runCatching {
                provider.unbindAll()
                provider.bindToLifecycle(owner, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture)
            }
        }, ContextCompat.getMainExecutor(c))
        view
    })
}

/** The photo with the page outline; the four corners can be dragged. */
@Composable
private fun CornerEditor(photo: Bitmap, quad: FloatArray, modifier: Modifier, onChange: (FloatArray) -> Unit) {
    val img = remember(photo) { photo.asImageBitmap() }
    val current by rememberUpdatedState(quad)
    val handle = with(LocalDensity.current) { 14.dp.toPx() }
    BoxWithConstraints(modifier.padding(16.dp)) {
        val bw = constraints.maxWidth.toFloat(); val bh = constraints.maxHeight.toFloat()
        val s = min(bw / photo.width, bh / photo.height)
        val ox = (bw - photo.width * s) / 2; val oy = (bh - photo.height * s) / 2
        var active by remember { mutableIntStateOf(-1) }
        Image(img, "Photo", Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        Canvas(Modifier.fillMaxSize().pointerInput(photo) {
            detectDragGestures(
                onDragStart = { pos ->
                    active = (0 until 4).minByOrNull { k -> val dx = ox + current[k * 2] * s - pos.x; val dy = oy + current[k * 2 + 1] * s - pos.y; dx * dx + dy * dy } ?: -1
                },
                onDragEnd = { active = -1 },
                onDrag = { change, drag ->
                    change.consume()
                    val k = active
                    if (k >= 0) {
                        val n = current.copyOf()
                        n[k * 2] = (n[k * 2] + drag.x / s).coerceIn(0f, photo.width.toFloat())
                        n[k * 2 + 1] = (n[k * 2 + 1] + drag.y / s).coerceIn(0f, photo.height.toFloat())
                        onChange(n)
                    }
                },
            )
        }) {
            val pts = (0 until 4).map { Offset(ox + quad[it * 2] * s, oy + quad[it * 2 + 1] * s) }
            val path = Path().apply { moveTo(pts[0].x, pts[0].y); for (i in 1..3) lineTo(pts[i].x, pts[i].y); close() }
            drawPath(path, Color(0x335B5FF1))
            drawPath(path, Color(0xFF7C83FF), style = Stroke(3.dp.toPx()))
            pts.forEachIndexed { i, o ->
                drawCircle(Color.White, handle * (if (i == active) 1.3f else 1f), o)
                drawCircle(Color(0xFF5B5FF1), handle * 0.55f, o)
            }
        }
    }
}

private fun takePhoto(ctx: Context, capture: ImageCapture, done: (Bitmap?) -> Unit) {
    capture.takePicture(ContextCompat.getMainExecutor(ctx), object : ImageCapture.OnImageCapturedCallback() {
        override fun onCaptureSuccess(image: ImageProxy) {
            val rotation = image.imageInfo.rotationDegrees
            val buf = image.planes[0].buffer
            val bytes = ByteArray(buf.remaining()).also { buf.get(it) }
            image.close()
            Thread {
                val bmp = runCatching { decode(bytes, rotation) }.getOrNull()
                ContextCompat.getMainExecutor(ctx).execute { done(bmp) }
            }.start()
        }
        override fun onError(exception: ImageCaptureException) = done(null)
    })
}

/** Decodes the camera's JPEG at a size that keeps text sharp (long side about 2000 to 4000 pixels), upright. */
private fun decode(jpeg: ByteArray, rotation: Int): Bitmap {
    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
    var sample = 1
    while (max(o.outWidth, o.outHeight) / (sample * 2) >= 2000) sample *= 2
    val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, BitmapFactory.Options().apply { inSampleSize = sample })
    if (rotation == 0) return bmp
    val r = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
    if (r !== bmp) bmp.recycle()
    return r
}

/** Corners of the page in [photo], found on a small copy. */
private fun findPage(photo: Bitmap): FloatArray {
    val scale = 400f / max(photo.width, photo.height)
    val w = max(16, (photo.width * scale).toInt()); val h = max(16, (photo.height * scale).toInt())
    val small = Bitmap.createScaledBitmap(photo, w, h, true)
    val px = IntArray(w * h).also { small.getPixels(it, 0, w, 0, 0, w, h) }
    if (small !== photo) small.recycle()
    val q = DocScan.detect(px, w, h) ?: return DocScan.defaultQuad(photo.width, photo.height)
    val sx = photo.width.toFloat() / w; val sy = photo.height.toFloat() / h
    return FloatArray(8) { if (it % 2 == 0) q[it] * sx else q[it] * sy }
}

/** Cuts the page out along its corners, makes it rectangular and cleans it. */
private fun straighten(photo: Bitmap, quad: FloatArray, mode: DocScan.Mode): Bitmap {
    val q = DocScan.order(quad)
    val (w, h) = DocScan.pageSize(q)
    val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    val m = Matrix()
    m.setPolyToPoly(q, 0, floatArrayOf(0f, 0f, w.toFloat(), 0f, w.toFloat(), h.toFloat(), 0f, h.toFloat()), 0, 4)
    AndroidCanvas(out).apply { drawColor(android.graphics.Color.WHITE); drawBitmap(photo, m, Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG)) }
    if (mode != DocScan.Mode.COLOR) {
        val px = IntArray(w * h)
        out.getPixels(px, 0, w, 0, 0, w, h)
        DocScan.enhance(px, w, h, mode)
        out.setPixels(px, 0, w, 0, 0, w, h)
    }
    return out
}

private fun writePdf(ctx: Context, pages: List<Bitmap>): File {
    val dir = File(ctx.cacheDir, "scans").apply { mkdirs() }
    // Old scans are only needed until they are sent.
    dir.listFiles()?.filter { System.currentTimeMillis() - it.lastModified() > 24 * 3600_000L }?.forEach { it.delete() }
    val f = File(dir, "Scan " + SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).format(Date()) + ".pdf")
    val list = pages.map { b ->
        val bytes = ByteArrayOutputStream().also { b.compress(Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        Pdf.Page(bytes, b.width, b.height)
    }
    f.outputStream().use { Pdf.write(list, it) }
    return f
}

private fun saveToDownloads(ctx: Context, f: File): Boolean {
    val cv = ContentValues().apply {
        put(MediaStore.Downloads.DISPLAY_NAME, f.name)
        put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
        put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Nearbox")
    }
    return runCatching {
        val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
        val out = uri?.let { ctx.contentResolver.openOutputStream(it) }
        out?.use { o -> f.inputStream().use { it.copyTo(o) } } != null
    }.getOrDefault(false)
}
