package app.nearbox.ui

import android.Manifest
import android.app.DownloadManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import android.content.ClipboardManager
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.nearbox.Device
import app.nearbox.Direct
import app.nearbox.Engine
import app.nearbox.Format
import app.nearbox.HistoryItem
import app.nearbox.MainActivity
import app.nearbox.MirrorService
import app.nearbox.MirrorUi
import app.nearbox.canShowScreen
import app.nearbox.OfferUi
import app.nearbox.PickedItem
import app.nearbox.Picks
import app.nearbox.ReceivedText
import app.nearbox.SyncUi
import app.nearbox.TransferUi
import app.nearbox.core.DevType
import app.nearbox.core.Identity
import app.nearbox.core.Protocol
import kotlinx.coroutines.launch

internal data class Pending(val items: List<PickedItem>, val dirs: List<String>)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NearboxScreen(activity: MainActivity, engine: Engine) {
    val settings by engine.prefs.settings.collectAsStateWithLifecycle()
    NearboxTheme(settings.theme) {
        val ctx = LocalContext.current
        val devices by engine.devices.collectAsStateWithLifecycle()
        val offers by engine.offers.collectAsStateWithLifecycle()
        val transfers by engine.transfers.collectAsStateWithLifecycle()
        val history by engine.prefs.history.collectAsStateWithLifecycle()
        val receiving by engine.receiving.collectAsStateWithLifecycle()
        val bgUntil by engine.backgroundUntil.collectAsStateWithLifecycle()
        val snack = remember { SnackbarHostState() }
        val scope = rememberCoroutineScope()
        // Devices to send to: one by a tap on its card, several with the tick on each card.
        var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
        fun targets() = devices.filter { it.id in selected }.ifEmpty { listOfNotNull(devices.singleOrNull()) }
        var pending by remember { mutableStateOf<Pending?>(null) }
        var preparing by remember { mutableStateOf(false) }
        var sheet by remember { mutableStateOf<String?>(null) } // settings | connect | pick
        var scanning by remember { mutableStateOf(false) }
        val syncUi by engine.sync.collectAsStateWithLifecycle()
        var textDraft by remember { mutableStateOf<String?>(null) } // open text sheet with this text
        var incomingText by remember { mutableStateOf<ReceivedText?>(null) }
        var syncTree by remember { mutableStateOf<Pair<Uri, String>?>(null) } // folder picked for sync, waiting for a device
        var chatWith by remember { mutableStateOf<String?>(null) } // conversation open in the chat sheet
        var roomItems by remember { mutableStateOf<Pending?>(null) } // files picked for a room, waiting for its name
        val roomOpen by engine.room.collectAsStateWithLifecycle()
        val linkOpen by engine.link.collectAsStateWithLifecycle()
        val linkAsks by engine.linkAsks.collectAsStateWithLifecycle()
        val mirror by engine.mirror.collectAsStateWithLifecycle()

        LaunchedEffect(Unit) { engine.messages.collect { snack.showSnackbar(it) } }
        LaunchedEffect(Unit) { engine.receivedText.collect { incomingText = it } }

        fun deliver(p: Pending) {
            val ts = targets()
            if (ts.isNotEmpty()) { engine.sendMany(ts, p.items, p.dirs); pending = null; selected = ts.map { it.id }.toSet() }
            else { pending = p; sheet = "pick" }
        }

        fun prepareAndSend(uris: List<Uri>, trees: List<Uri>) {
            if (uris.isEmpty() && trees.isEmpty()) return
            preparing = true
            engine.prepare(uris, trees) { items, dirs ->
                activity.runOnUiThread {
                    preparing = false
                    if (items.isEmpty() && dirs.isEmpty()) scope.launch { snack.showSnackbar("Couldn't read the selected files.") }
                    else deliver(Pending(items, dirs))
                }
            }
        }

        // A device picked in the share sheet's direct targets.
        val shareTarget by activity.shareTarget
        LaunchedEffect(shareTarget) { shareTarget?.let { selected = setOf(it); activity.shareTarget.value = null } }
        // Text shared from other apps: open the text sheet with it.
        val sharedText by activity.sharedText
        LaunchedEffect(sharedText) { sharedText?.let { textDraft = it; activity.sharedText.value = null; sheet = "text" } }
        // Files waiting for the device picked in the share sheet: send as soon as it shows up.
        LaunchedEffect(devices, pending, selected) {
            val p = pending ?: return@LaunchedEffect
            val ds = devices.filter { it.id in selected && it.receiving }.ifEmpty { return@LaunchedEffect }
            engine.sendMany(ds, p.items, p.dirs); pending = null; if (sheet == "pick") sheet = null
        }
        // Files shared from other apps.
        val shared by activity.shared
        LaunchedEffect(shared) {
            if (shared.isNotEmpty()) { val s = shared; activity.shared.value = emptyList(); prepareAndSend(s, emptyList()) }
        }
        // Pairing link opened by the camera app.
        val link by activity.incomingLink
        LaunchedEffect(link) {
            link?.let { activity.incomingLink.value = null; handleLink(activity, engine, it) { m -> scope.launch { snack.showSnackbar(m) } } }
        }

        val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            uris.forEach { Picks.persist(ctx, it) }
            prepareAndSend(uris, emptyList())
        }
        val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(50)) { uris -> prepareAndSend(uris, emptyList()) }
        val pickTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) { Picks.persist(ctx, uri); prepareAndSend(emptyList(), listOf(uri)) }
        }
        val camera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> if (ok) scanning = true }
        fun roomPrepare(uris: List<Uri>, trees: List<Uri>) {
            if (uris.isEmpty() && trees.isEmpty()) return
            preparing = true
            engine.prepare(uris, trees) { items, dirs -> activity.runOnUiThread { preparing = false; if (items.isNotEmpty()) { roomItems = Pending(items, dirs); sheet = "room" } } }
        }
        val pickRoomFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> uris.forEach { Picks.persist(ctx, it) }; roomPrepare(uris, emptyList()) }
        val pickRoomTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> if (uri != null) { Picks.persist(ctx, uri); roomPrepare(emptyList(), listOf(uri)) } }
        fun linkPrepare(uris: List<Uri>, trees: List<Uri>) {
            if (uris.isEmpty() && trees.isEmpty()) return
            preparing = true
            engine.prepare(uris, trees) { items, _ ->
                activity.runOnUiThread {
                    preparing = false
                    if (items.isEmpty()) scope.launch { snack.showSnackbar("Couldn't read the selected files.") } else engine.linkShare(items)
                }
            }
        }
        val pickLinkFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> uris.forEach { Picks.persist(ctx, it) }; linkPrepare(uris, emptyList()) }
        val pickLinkTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri -> if (uri != null) { Picks.persist(ctx, uri); linkPrepare(emptyList(), listOf(uri)) } }
        val pickSyncTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) {
                Picks.persist(ctx, uri)
                val name = Picks.treeName(ctx, uri)
                syncTree = uri to name
                sheet = "syncdevice"
            }
        }

        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
            LazyColumn(
                Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 18.dp, end = 18.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                item { Header(settings.name, engine.identity, receiving, settings.receiveMode, onSettings = { sheet = "settings" }) }
                mirror?.let { m -> item(key = "mirror") { MirrorCard(m) { MirrorService.stop(ctx) } } }
                item {
                    Section("Nearby", action = "Connect directly", onAction = { sheet = "connect" }) {
                        DeviceRow(devices, targets().map { it.id }.toSet(),
                            onClick = { d ->
                                selected = setOf(d.id)
                                pending?.let { p -> engine.send(d, p.items, p.dirs); pending = null }
                            },
                            onToggle = { d -> selected = targets().map { it.id }.toSet().let { s -> if (d.id in s) s - d.id else s + d.id } },
                            onRoom = { d -> d.room?.let { r -> openWeb(ctx, r.url(d.ip)) } },
                        )
                    }
                }
                item {
                    SendCard(
                        targets = targets(),
                        preparing = preparing,
                        onFiles = { pickFiles.launch(arrayOf("*/*")) },
                        onMedia = { pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
                        onFolder = { pickTree.launch(null) },
                        onText = { textDraft = ""; sheet = "text" },
                        onRoom = { sheet = "room" },
                        onLink = { sheet = "link" },
                        linkOpen = linkOpen != null,
                        onChat = { chatWith = null; sheet = "chat" },
                        onScreen = {
                            val pcs = devices.filter { it.canShowScreen() }
                            val pick = targets().singleOrNull()?.takeIf { it.canShowScreen() } ?: pcs.singleOrNull()
                            when {
                                mirror != null -> scope.launch { snack.showSnackbar("Your screen is showing on ${mirror?.pcName}. Stop it at the top.") }
                                pick != null -> activity.startMirror(pick)
                                pcs.isEmpty() -> scope.launch { snack.showSnackbar("Open Nearbox on your PC first. Your screen can show on a PC.") }
                                else -> sheet = "mirror"
                            }
                            Unit
                        },
                        unread = devices.sumOf { it.unread },
                        roomOpen = roomOpen != null,
                        mirroring = mirror != null,
                    )
                }
                item {
                    ReceiveCard(receiving, settings.receiveMode, bgUntil > System.currentTimeMillis(), engine.myAddresses(),
                        onBackground = { engine.setBackgroundReceive(it) })
                }
                item { SyncCard(settings.sync, syncUi, devices, engine, onSetup = { pickSyncTree.launch(null) }) }
                val shown = transfers.values.filter { it.kind != "chat" }
                if (shown.isNotEmpty()) {
                    item { SectionTitle("In progress") }
                    items(shown, key = { "t" + it.id }) { t -> TransferCard(t, engine) }
                }
                item {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        SectionTitle("Recent")
                        Spacer(Modifier.weight(1f))
                        if (history.isNotEmpty()) TextButton(onClick = { engine.prefs.clearHistory() }) { Text("Clear") }
                    }
                }
                if (history.isEmpty()) item { Text("Files you send and receive will show up here.", color = LocalExtra.current.muted, style = MaterialTheme.typography.bodyMedium) }
                items(history.take(40), key = { "h" + it.id }) { h -> HistoryRow(h, engine) }
            }
            SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).navigationBarsPadding().padding(12.dp))
        }

        val firstOffer = offers.firstOrNull()
        if (firstOffer != null) OfferDialog(firstOffer) { accept, remember, auto -> engine.respond(firstOffer.id, accept, remember, auto) }
        else linkAsks.firstOrNull()?.let { v -> LinkAskDialog(engine, v) }
        incomingText?.let { t -> TextReceivedDialog(t) { incomingText = null } }

        when (sheet) {
            "settings" -> ModalBottomSheet(onDismissRequest = { sheet = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                SettingsSheet(engine)
            }
            "connect" -> ModalBottomSheet(onDismissRequest = { sheet = null; scanning = false }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                ConnectSheet(
                    activity, engine, scanning,
                    onScan = {
                        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) scanning = true
                        else camera.launch(Manifest.permission.CAMERA)
                    },
                    onScanned = { text ->
                        scanning = false; sheet = null
                        handleLink(activity, engine, text) { m -> scope.launch { snack.showSnackbar(m) } }
                    },
                    onMessage = { m -> scope.launch { snack.showSnackbar(m) } },
                )
            }
            "text" -> ModalBottomSheet(onDismissRequest = { sheet = null; textDraft = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                TextSheet(textDraft ?: "", devices, selected.firstOrNull()) { d, text -> engine.sendText(d, text); selected = setOf(d.id); sheet = null; textDraft = null }
            }
            "syncdevice" -> ModalBottomSheet(onDismissRequest = { sheet = null; syncTree = null }) {
                val st = syncTree
                PickDeviceSheet(devices, 0, title = "Keep “${st?.second ?: "folder"}” copied to…",
                    note = "New and changed files are copied whenever both devices are nearby. Nothing is deleted on either side.") { d ->
                    if (st != null) engine.setSync(st.first, st.second, d)
                    syncTree = null; sheet = null
                }
            }
            "chat" -> ModalBottomSheet(onDismissRequest = { sheet = null; chatWith = null; engine.openChat = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                ChatSheet(engine, devices, chatWith) { chatWith = it }
            }
            "room" -> ModalBottomSheet(onDismissRequest = { sheet = null; roomItems = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                RoomSheet(engine, roomItems, onPickFiles = { pickRoomFiles.launch(arrayOf("*/*")) }, onPickFolder = { pickRoomTree.launch(null) },
                    onStart = { name -> roomItems?.let { engine.startRoom(it.items, name) }; roomItems = null })
            }
            "link" -> ModalBottomSheet(onDismissRequest = { sheet = null }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
                LinkSheet(activity, engine, onAddFiles = { pickLinkFiles.launch(arrayOf("*/*")) }, onAddFolder = { pickLinkTree.launch(null) },
                    onClose = { sheet = null }, onMessage = { m -> scope.launch { snack.showSnackbar(m) } })
            }
            "mirror" -> ModalBottomSheet(onDismissRequest = { sheet = null }) {
                PickDeviceSheet(devices.filter { it.canShowScreen() }, 0, title = "Show your screen on…",
                    note = "The PC can only watch, with your phone's sound. Android asks you each time before it shares the screen.") { d ->
                    sheet = null
                    activity.startMirror(d)
                }
            }
            "pick" -> ModalBottomSheet(onDismissRequest = { sheet = null; pending = null }) {
                PickDeviceSheet(devices, pending?.items?.size ?: 0) { d ->
                    pending?.let { p -> engine.send(d, p.items, p.dirs) }
                    selected = setOf(d.id); pending = null; sheet = null
                }
            }
        }
    }
}

/** Opens a pairing link or address: joins the PC's network if the link has one, then adds the PC. */
private fun handleLink(activity: MainActivity, engine: Engine, text: String, msg: (String) -> Unit) {
    // A room's or a link's code opens its page in the browser, if this phone can reach it.
    if (text.trim().startsWith("http://", ignoreCase = true)) {
        val url = text.trim()
        val u = runCatching { android.net.Uri.parse(url) }.getOrNull()
        val host = u?.host ?: ""
        val port = u?.port?.takeIf { it > 0 } ?: 80
        Thread {
            if (host.isEmpty() || Direct.reachable(host, port)) activity.runOnUiThread { openWeb(activity, url) }
            else msg(Direct.unreachableAdvice("the other phone", host))
        }.start()
        return
    }
    val link = Direct.parse(text) ?: run { msg("That isn't a Nearbox code."); return }
    if (link.ssid != null && link.password != null) {
        msg("Joining ${link.ssid}… Android will ask you to allow it.")
        Direct.joinWifiGateway(activity, link.ssid, link.password) { ok, gateway ->
            val host = link.host.ifEmpty { gateway ?: "" }
            if (ok && host.isNotEmpty()) {
                engine.restartNetworking(); engine.addManual(link.copy(host = host))
                msg(if (link.dev == DevType.ANDROID) "Connected to ${link.name ?: "the other phone"}'s hotspot." else "Connected to your PC's network.")
            } else if (ok) { engine.restartNetworking(); msg("Joined ${link.ssid}. Looking for the other device…") }
            else msg("Couldn't join ${link.ssid}. Try again, or use the other device's hotspot.")
        }
    } else {
        engine.addManual(link)
        val who = link.name ?: link.host
        msg("Added $who.")
        // A code from a device on another network adds a device that can't be reached: say so now.
        if (link.port > 0) Thread {
            if (!Direct.reachable(link.host, link.port)) msg(Direct.unreachableAdvice(who, link.host))
        }.start()
    }
}

// ---------------------------------------------------------------- pieces

@Composable
private fun Header(name: String, id: Identity, receiving: Boolean, mode: String, onSettings: () -> Unit) {
    Row(Modifier.fillMaxWidth().statusBarsPadding().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Logo(44)
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("Nearbox", style = MaterialTheme.typography.headlineSmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Dot(if (!receiving || mode == "off") LocalExtra.current.muted else if (mode == "trusted") Warn else Ok)
                Spacer(Modifier.width(6.dp))
                Text(
                    "$name · " + when { mode == "off" -> "not receiving"; !receiving -> "starting"; mode == "trusted" -> "trusted only"; else -> "ready" },
                    style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(onClick = onSettings) { Icon(Glyphs.Settings, "Settings") }
    }
}

@Composable
fun Logo(size: Int) {
    Box(Modifier.size(size.dp).clip(RoundedCornerShape((size * 0.27).dp)).background(BrandGradient), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size((size * 0.62).dp)) {
            val w = this.size.width
            val stroke = w * 0.1f
            val r = w * 0.3f
            val cy = w * 0.62f
            drawArc(Color.White, 180f, 180f, false, topLeft = androidx.compose.ui.geometry.Offset(w / 2 - r, cy - r), size = androidx.compose.ui.geometry.Size(r * 2, r * 2), style = Stroke(stroke))
            val r2 = w * 0.47f
            drawArc(Color.White.copy(alpha = 0.6f), 212f, 116f, false, topLeft = androidx.compose.ui.geometry.Offset(w / 2 - r2, cy - r2), size = androidx.compose.ui.geometry.Size(r2 * 2, r2 * 2), style = Stroke(stroke * 0.65f, cap = androidx.compose.ui.graphics.StrokeCap.Round))
            drawCircle(Color.White, w * 0.1f, androidx.compose.ui.geometry.Offset(w / 2 - r, cy))
            drawCircle(Color.White, w * 0.1f, androidx.compose.ui.geometry.Offset(w / 2 + r, cy))
        }
    }
}

@Composable
internal fun Dot(c: Color) = Box(Modifier.size(8.dp).clip(CircleShape).background(c))

@Composable
private fun SectionTitle(t: String) =
    Text(t.uppercase(), style = MaterialTheme.typography.labelMedium, color = LocalExtra.current.muted, modifier = Modifier.padding(top = 6.dp))

@Composable
internal fun Card(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier = modifier.fillMaxWidth().border(1.dp, LocalExtra.current.line, RoundedCornerShape(22.dp)),
        shape = RoundedCornerShape(22.dp), color = MaterialTheme.colorScheme.surface, shadowElevation = 1.dp,
    ) { Box(Modifier.padding(16.dp)) { content() } }
}

@Composable
private fun Section(title: String, action: String? = null, onAction: () -> Unit = {}, content: @Composable () -> Unit) {
    Card {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title.uppercase(), style = MaterialTheme.typography.labelMedium, color = LocalExtra.current.muted)
                Spacer(Modifier.weight(1f))
                if (action != null) Text(action, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClick = onAction).padding(6.dp))
            }
            Spacer(Modifier.height(8.dp))
            content()
        }
    }
}

@Composable
private fun DeviceRow(devices: List<Device>, selected: Set<String>, onClick: (Device) -> Unit, onToggle: (Device) -> Unit, onRoom: (Device) -> Unit = {}) {
    if (devices.isEmpty()) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 6.dp)) {
            Radar()
            Spacer(Modifier.width(14.dp))
            Column {
                Text("Looking for devices…", style = MaterialTheme.typography.titleMedium)
                Text("Open Nearbox on your PC or another phone. Both need to be on the same Wi-Fi, or use Connect directly.",
                    style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
            }
        }
        return
    }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        items(devices, key = { it.id }) { d -> DeviceCard(d, d.id in selected, showTick = devices.size > 1, onToggle = { onToggle(d) }, onRoom = { onRoom(d) }) { onClick(d) } }
    }
    if (devices.size > 1) {
        Spacer(Modifier.height(8.dp))
        Text(
            if (selected.size > 1) "Files go to all ${selected.size} at once. Each one accepts on its own." else "Tap the circle on more devices to send to several at once.",
            style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted,
        )
    }
}

@Composable
private fun Radar() {
    val t = rememberInfiniteTransition(label = "radar")
    val p by t.animateFloat(0f, 1f, infiniteRepeatable(tween(2200, easing = LinearEasing), RepeatMode.Restart), label = "p")
    val color = MaterialTheme.colorScheme.primary
    Canvas(Modifier.size(64.dp)) {
        val c = center
        for (k in 0..2) {
            val f = (p + k / 3f) % 1f
            drawCircle(color.copy(alpha = (1f - f) * 0.7f), radius = size.minDimension / 2 * f, center = c, style = Stroke(2.dp.toPx()))
        }
        drawCircle(color, radius = size.minDimension * 0.12f, center = c)
    }
}

@Composable
private fun DeviceCard(d: Device, selected: Boolean, showTick: Boolean, onToggle: () -> Unit, onRoom: () -> Unit = {}, onClick: () -> Unit) {
    val ex = LocalExtra.current
    Column(
        Modifier.width(150.dp).clip(RoundedCornerShape(18.dp))
            .border(if (selected) 2.dp else 1.dp, if (selected) MaterialTheme.colorScheme.primary else ex.line, RoundedCornerShape(18.dp))
            .background(ex.card2).clickable(onClick = onClick).padding(14.dp),
    ) {
        Row {
            Box(Modifier.size(42.dp).clip(RoundedCornerShape(13.dp)).background(BrandGradient), contentAlignment = Alignment.Center) {
                Icon(if (d.dev == DevType.PC) Glyphs.Pc else Glyphs.Phone, null, tint = Color.White, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.weight(1f))
            if (d.unread > 0) Text("${d.unread}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White,
                modifier = Modifier.padding(end = 4.dp).clip(RoundedCornerShape(99.dp)).background(MaterialTheme.colorScheme.primary).padding(horizontal = 7.dp, vertical = 2.dp))
            if (d.trusted) Text("TRUSTED", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Warn,
                modifier = Modifier.clip(RoundedCornerShape(99.dp)).background(Warn.copy(alpha = 0.14f)).padding(horizontal = 6.dp, vertical = 2.dp))
        }
        Spacer(Modifier.height(10.dp))
        Text(d.name, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Dot(if (d.receiving) Ok else ex.muted)
            Spacer(Modifier.width(6.dp))
            Text(if (d.receiving) "Ready" else "Not receiving", style = MaterialTheme.typography.bodySmall, color = ex.muted)
            if (showTick) {
                Spacer(Modifier.weight(1f))
                // Adds or removes this device from the ones the files go to.
                Box(
                    Modifier.size(24.dp).clip(CircleShape)
                        .background(if (selected) MaterialTheme.colorScheme.primary else Color.Transparent)
                        .border(1.5.dp, if (selected) MaterialTheme.colorScheme.primary else ex.muted, CircleShape)
                        .clickable(onClickLabel = if (selected) "Don't send to ${d.name}" else "Also send to ${d.name}", onClick = onToggle),
                    contentAlignment = Alignment.Center,
                ) { if (selected) Text("✓", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold) }
            }
        }
        d.room?.let { r ->
            Spacer(Modifier.height(8.dp))
            Text("Room: ${r.name} ›", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable(onClickLabel = "Open ${r.name}", onClick = onRoom).padding(vertical = 2.dp))
        }
    }
}

@Composable
private fun SendCard(
    targets: List<Device>, preparing: Boolean, onFiles: () -> Unit, onMedia: () -> Unit, onFolder: () -> Unit, onText: () -> Unit,
    onRoom: () -> Unit = {}, onChat: () -> Unit = {}, unread: Int = 0, roomOpen: Boolean = false,
    onScreen: () -> Unit = {}, mirroring: Boolean = false,
    onLink: () -> Unit = {}, linkOpen: Boolean = false,
) {
    Surface(shape = RoundedCornerShape(24.dp), color = Color.Transparent, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.background(BrandGradient).padding(20.dp)) {
            Text(
                when (targets.size) {
                    0 -> "Send files"
                    1 -> "Send to ${targets[0].name}"
                    2 -> "Send to ${targets[0].name} and ${targets[1].name}"
                    else -> "Send to ${targets.size} devices"
                },
                color = Color.White, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Text(
                if (preparing) "Getting your files ready…" else "Photos, videos, documents, folders, or a copied link. Straight to the other device, no internet.",
                color = Color.White.copy(alpha = 0.85f), style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(16.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SendButton(Glyphs.Photo, "Photos", Modifier.weight(1f), onMedia)
                SendButton(Glyphs.File, "Files", Modifier.weight(1f), onFiles)
                SendButton(Glyphs.Folder, "Folder", Modifier.weight(1f), onFolder)
                SendButton(Glyphs.File, "Text", Modifier.weight(1f), onText)
            }
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SendButton(Glyphs.Room, if (roomOpen) "Room on" else "Room", Modifier.weight(1f), onRoom)
                SendButton(Glyphs.Chat, if (unread > 0) "Chat ($unread)" else "Chat", Modifier.weight(1f), onChat)
                SendButton(Glyphs.Screen, if (mirroring) "Screen on" else "Screen", Modifier.weight(1f), onScreen)
                SendButton(Glyphs.Link, if (linkOpen) "Link on" else "Link", Modifier.weight(1f), onLink)
            }
        }
    }
}

/** Shown while this phone's screen is mirrored to a PC. */
@Composable
private fun MirrorCard(m: MirrorUi, onStop: () -> Unit) {
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(BrandGradient), contentAlignment = Alignment.Center) {
                Icon(Glyphs.Screen, null, tint = Color.White)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    when (m.status) {
                        "live" -> "Showing your screen on ${m.pcName}"
                        "waiting" -> "Waiting for the OK on ${m.pcName}"
                        else -> "Connecting to ${m.pcName}…"
                    },
                    style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when (m.status) {
                        "live" -> (if (m.audio) "With sound. " else "Without sound (allow Nearbox to record audio in Android's settings to add it). ") +
                            (if (m.sent == 0L) "No pictures sent yet." else "${m.sent} pictures sent" + (if (m.dropped > 0) ", ${m.dropped} skipped for Wi-Fi." else "."))
                        "waiting" -> "Check the code ${Format.code(m.sas)} matches the one on the PC"
                        else -> "Starting the screen…"
                    },
                    style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted,
                )
            }
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onStop) { Text("Stop", color = Bad) }
        }
    }
}

@Composable
private fun SendButton(icon: ImageVector, label: String, modifier: Modifier, onClick: () -> Unit) {
    Column(
        modifier.clip(RoundedCornerShape(16.dp)).background(Color.White.copy(alpha = 0.18f)).clickable(onClick = onClick).padding(vertical = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, null, tint = Color.White)
        Spacer(Modifier.height(6.dp))
        Text(label, color = Color.White, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
private fun ReceiveCard(receiving: Boolean, mode: String, background: Boolean, addresses: List<String>, onBackground: (Boolean) -> Unit) {
    Card {
        Column {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        when { mode == "off" -> "Receiving is off"; mode == "trusted" -> "Receiving from trusted devices"; else -> "Ready to receive" },
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        if (mode == "off") "Turn it on in Settings." else "While Nearbox is open, nearby devices can send you files. You approve each one, unless you let a trusted device in without asking.",
                        style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted,
                    )
                }
            }
            if (mode != "off") {
                Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Keep receiving in the background", style = MaterialTheme.typography.bodyMedium)
                        Text("For 10 minutes, with a notification", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                    }
                    Switch(checked = background, onCheckedChange = onBackground)
                }
            }
            if (receiving && addresses.isNotEmpty()) {
                Spacer(Modifier.height(6.dp))
                Text("This phone: " + addresses.joinToString(", "), style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted, fontFamily = FontFamily.Monospace)
            }
        }
    }
}

@Composable
private fun TransferCard(t: TransferUi, engine: Engine) {
    val pct = if (t.bytesTotal > 0) (t.bytesDone.toFloat() / t.bytesTotal).coerceIn(0f, 1f) else 0f
    val anim by animateFloatAsState(pct, tween(250), label = "progress")
    AnimatedVisibility(visible = true, enter = fadeIn() + slideInVertically()) {
        Card {
            Column {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(LocalExtra.current.card2), contentAlignment = Alignment.Center) {
                        Icon(if (t.send) Glyphs.Up else Glyphs.Down, null, tint = if (t.send) Indigo else Sky)
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            when (t.status) {
                                "connecting" -> "Connecting to ${t.peerName}…"
                                "reconnecting" -> "Reconnecting to ${t.peerName}…"
                                "waiting" -> "Waiting for ${t.peerName}"
                                else -> when (t.kind) {
                                    "sync" -> (if (t.send) "Syncing to " else "Sync from ") + t.peerName
                                    "text" -> (if (t.send) "Sending text to " else "Text from ") + t.peerName
                                    else -> (if (t.send) "Sending to " else "Receiving from ") + t.peerName
                                }
                            },
                            style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            when (t.status) {
                                "waiting" -> "Check the code ${Format.code(t.sas)} matches the other screen"
                                "reconnecting" -> "Connection dropped. It picks up from here when it's back."
                                "connecting" -> "${t.filesTotal} file${if (t.filesTotal == 1) "" else "s"} · ${Format.bytes(t.bytesTotal)}"
                                else -> listOf(t.currentFile.substringAfterLast('/'), Format.speed(t.speedBps), Format.eta(t.bytesTotal - t.bytesDone, t.speedBps)).filter { it.isNotEmpty() }.joinToString(" · ")
                            },
                            style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                Spacer(Modifier.height(10.dp))
                LinearProgressIndicator(progress = { anim }, modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(99.dp)),
                    trackColor = LocalExtra.current.card2, drawStopIndicator = {})
                Spacer(Modifier.height(6.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${Format.bytes(t.bytesDone)} of ${Format.bytes(t.bytesTotal)}", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                    Spacer(Modifier.weight(1f))
                    if (t.status == "transferring") TextButton(onClick = { engine.cancel(t.id, pause = true) }) { Text("Pause") }
                    if (t.status == "reconnecting") TextButton(onClick = { engine.cancel(t.id, pause = true) }) { Text("Stop trying") }
                    TextButton(onClick = { engine.cancel(t.id, pause = false) }) { Text("Cancel", color = Bad) }
                }
            }
        }
    }
}

@Composable
private fun HistoryRow(h: HistoryItem, engine: Engine) {
    val ctx = LocalContext.current
    val ex = LocalExtra.current
    val (label, color) = when (h.outcome) {
        "completed" -> (if (h.send) "Sent" else "Received") to Ok
        "partial" -> "Some failed" to Warn
        "declined" -> (if (h.detail == "no_space") "No space" else "Declined") to Bad
        "paused" -> "Paused" to Warn
        "failed" -> "Interrupted" to Bad
        else -> "Cancelled" to ex.muted
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(MaterialTheme.colorScheme.surface)
            .border(1.dp, ex.line, RoundedCornerShape(16.dp)).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(36.dp).clip(RoundedCornerShape(11.dp)).background(ex.card2), contentAlignment = Alignment.Center) {
            Icon(if (h.send) Glyphs.Up else Glyphs.Down, null, tint = ex.muted, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            val what = when {
                h.text != null -> "“" + h.text.take(80).replace('\n', ' ') + (if (h.text.length > 80) "…" else "") + "”"
                h.sync != null -> "Folder sync: ${h.sync} (${h.files} file${if (h.files == 1) "" else "s"})"
                h.names.isNotEmpty() -> h.names.take(2).joinToString(", ") { it.substringAfterLast('/') } + if (h.files > 2) " +${h.files - 2}" else ""
                else -> "${h.files} file${if (h.files == 1) "" else "s"}"
            }
            Text(what, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${if (h.send) "To" else "From"} ${h.peerName}${if (h.text != null) "" else " · " + Format.bytes(h.bytes)} · ${Format.ago(h.timeMs)}",
                style = MaterialTheme.typography.bodySmall, color = ex.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(8.dp))
        when {
            h.text != null && h.outcome == "completed" -> TextButton(onClick = { engine.copyToClipboard(h.text); engine.messages.tryEmit("Copied") }) { Text("Copy") }
            h.resumable -> TextButton(onClick = { engine.resume(h) }) { Text(if (h.outcome == "paused") "Resume" else "Retry") }
            !h.send && h.outcome == "completed" -> TextButton(onClick = {
                runCatching { ctx.startActivity(Intent(DownloadManager.ACTION_VIEW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
            }) { Text("Open") }
            else -> Text(label, color = color, style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.clip(RoundedCornerShape(99.dp)).background(color.copy(alpha = 0.12f)).padding(horizontal = 8.dp, vertical = 3.dp))
        }
    }
}

@Composable
private fun OfferDialog(o: OfferUi, onAnswer: (Boolean, Boolean, Boolean) -> Unit) {
    var remember by remember(o.id) { mutableStateOf(false) }
    var auto by remember(o.id) { mutableStateOf(!o.trusted) }
    val isText = o.text != null && o.files == 0
    val ex = LocalExtra.current
    AlertDialog(
        onDismissRequest = {},
        shape = RoundedCornerShape(26.dp),
        icon = {
            Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp)).background(BrandGradient), contentAlignment = Alignment.Center) {
                Icon(if (o.peer.dev == DevType.PC) Glyphs.Pc else Glyphs.Phone, null, tint = Color.White)
            }
        },
        title = {
            Text(when {
                o.chat -> "${o.peer.name} wants to message you"
                isText -> "${o.peer.name} wants to send you text"
                o.sync != null -> "${o.peer.name} wants to sync ${o.files} new file${if (o.files == 1) "" else "s"} from “${o.sync}”"
                else -> "${o.peer.name} wants to send you ${o.files} file${if (o.files == 1) "" else "s"}"
            }, style = MaterialTheme.typography.titleLarge)
        },
        text = {
            Column {
                Text((if (o.chat) "Accept to start a conversation. Later messages from it arrive without asking" else if (isText) "${o.textLen} characters, copied to your clipboard when you accept" else Format.bytes(o.bytes) +
                    (if (o.haveBytes > 0) " · ${Format.bytes(o.haveBytes)} already here, will resume" else "")) +
                    " · device ${Identity.shortId(o.peer.id)}", color = ex.muted, style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(10.dp))
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(ex.card2).padding(10.dp)) {
                    if (isText) Text(o.text ?: "", style = MaterialTheme.typography.bodyMedium, maxLines = 8, overflow = TextOverflow.Ellipsis)
                    o.sample.forEach { Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                    if (o.files > o.sample.size) Text("and ${o.files - o.sample.size} more…", style = MaterialTheme.typography.bodySmall, color = ex.muted)
                }
                Spacer(Modifier.height(12.dp))
                when {
                    o.trusted -> Text("✓ ${o.peer.name} is a trusted device.", style = MaterialTheme.typography.bodySmall, color = ex.muted)
                    o.qrVerified -> Text("✓ Connected by scanning this phone's code.", style = MaterialTheme.typography.bodySmall, color = ex.muted)
                    else -> Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Indigo.copy(alpha = 0.1f)).padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Check this code", style = MaterialTheme.typography.labelLarge)
                            Text("It must match the one on ${o.peer.name}.", style = MaterialTheme.typography.bodySmall, color = ex.muted)
                        }
                        Text(Format.code(o.sas), fontSize = 22.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.5.sp)
                    }
                }
                if (!o.trusted) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { remember = !remember }) {
                    Checkbox(checked = remember, onCheckedChange = { remember = it })
                    Text("Remember this device", style = MaterialTheme.typography.bodyMedium)
                }
                if (o.trusted || remember) Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { auto = !auto }) {
                    Checkbox(checked = auto, onCheckedChange = { auto = it })
                    Text("Accept from ${o.peer.name} without asking from now on", style = MaterialTheme.typography.bodyMedium)
                }
            }
        },
        confirmButton = { Button(onClick = { onAnswer(true, remember, auto && (o.trusted || remember)) }) { Text("Accept") } },
        dismissButton = { OutlinedButton(onClick = { onAnswer(false, false, false) }) { Text("Decline") } },
    )
}

@Composable
private fun PickDeviceSheet(devices: List<Device>, count: Int, title: String? = null, note: String? = null, onPick: (Device) -> Unit) {
    Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
        Text(title ?: "Send $count file${if (count == 1) "" else "s"} to…", style = MaterialTheme.typography.titleLarge)
        if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
        Spacer(Modifier.height(14.dp))
        if (devices.isEmpty()) Row(verticalAlignment = Alignment.CenterVertically) {
            Radar(); Spacer(Modifier.width(12.dp)); Text("Looking for devices… Open Nearbox on the other device.", color = LocalExtra.current.muted)
        }
        devices.forEach { d ->
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable { onPick(d) }.padding(vertical = 10.dp, horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(Modifier.size(42.dp).clip(RoundedCornerShape(13.dp)).background(BrandGradient), contentAlignment = Alignment.Center) {
                    Icon(if (d.dev == DevType.PC) Glyphs.Pc else Glyphs.Phone, null, tint = Color.White)
                }
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text(d.name, style = MaterialTheme.typography.titleMedium)
                    Text(if (d.receiving) "Ready" else "Not receiving", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsSheet(engine: Engine) {
    val s by engine.prefs.settings.collectAsStateWithLifecycle()
    var name by remember { mutableStateOf(s.name) }
    Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
        Text("Settings", style = MaterialTheme.typography.titleLarge)
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(name, { name = it.take(40); engine.setName(name) }, label = { Text("Device name") }, singleLine = true, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(18.dp))
        Text("Who can send you files", style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(6.dp))
        Segmented(listOf("everyone" to "Everyone", "trusted" to "Trusted", "off" to "No one"), s.receiveMode) { engine.setReceiveMode(it) }
        Spacer(Modifier.height(18.dp))
        Text("Theme", style = MaterialTheme.typography.labelLarge)
        Spacer(Modifier.height(6.dp))
        Segmented(listOf("system" to "System", "light" to "Light", "dark" to "Dark"), s.theme) { engine.setTheme(it) }
        Spacer(Modifier.height(18.dp))
        Text("Trusted devices", style = MaterialTheme.typography.labelLarge)
        if (s.trusted.isEmpty()) Text("None yet. Tick “Remember this device” when you accept files.", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
        else Text("Trusted devices show up in Android's share menu. Switch one on to accept from it without asking.", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
        s.trusted.forEach { t ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(t.name)
                    Text(if (t.autoAccept) "Accepts without asking" else "Asks each time", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                }
                Switch(checked = t.autoAccept, onCheckedChange = { engine.setAutoAccept(t.id, it) })
                TextButton(onClick = { engine.forget(t.id) }) { Text("Forget") }
            }
        }
        Spacer(Modifier.height(18.dp))
        Text("Received files are saved in Downloads/Nearbox. Nearbox works without internet; files go straight between your devices over an encrypted connection.",
            style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
        Text("This phone: ${engine.identity.shortId}", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.height(6.dp))
        Text("Nearbox ${app.nearbox.BuildConfig.VERSION_NAME} · built " +
            java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.MEDIUM, java.text.DateFormat.SHORT).format(java.util.Date(app.nearbox.BuildConfig.BUILD_TIME)),
            style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Segmented(options: List<Pair<String, String>>, value: String, onChange: (String) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        options.forEachIndexed { i, (v, label) ->
            SegmentedButton(selected = v == value, onClick = { onChange(v) }, shape = SegmentedButtonDefaults.itemShape(i, options.size)) { Text(label) }
        }
    }
}

@Composable
private fun ConnectSheet(
    activity: MainActivity,
    engine: Engine,
    scanning: Boolean,
    onScan: () -> Unit,
    onScanned: (String) -> Unit,
    onMessage: (String) -> Unit,
) {
    val hotspot by engine.hotspot.collectAsStateWithLifecycle()
    var starting by remember { mutableStateOf(false) }
    var address by remember { mutableStateOf("") }
    var showMine by remember { mutableStateOf(false) }
    var forPc by remember { mutableStateOf(false) }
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
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { } }
    Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
        Text("Connect directly", style = MaterialTheme.typography.titleLarge)
        Text("For places without shared Wi-Fi. No internet needed.", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
        Spacer(Modifier.height(16.dp))
        if (scanning) {
            Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(22.dp)).background(Color.Black)) {
                QrScanner(Modifier.fillMaxSize(), onScanned)
                Box(Modifier.align(Alignment.Center).size(220.dp).border(3.dp, Color.White.copy(alpha = 0.85f), RoundedCornerShape(24.dp)))
            }
            Spacer(Modifier.height(8.dp))
            Text("Point at the code in Nearbox on the other device.", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
            return@Column
        }
        Option(Glyphs.Qr, "Scan a code", "Scan the code on your PC (under Receive), or the hotspot code on another phone. Nearbox joins its network by itself.", "Scan", onScan)
        Spacer(Modifier.height(10.dp))
        if (!showMine) Option(Glyphs.Phone, "Show this phone's code", "For another phone on the same Wi-Fi that can't find this one.", "Show") { showMine = true }
        else {
            val ip = engine.myAddresses().firstOrNull()
            val link = Direct.phoneLink(ip, Protocol.TCP_PORT, engine.identity.deviceId, engine.local.name, engine.local.qrToken)
            Card {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(Direct.qrBitmap(link).asImageBitmap(), "This phone's code", Modifier.size(140.dp).clip(RoundedCornerShape(12.dp)))
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text("Scan with Nearbox on the other phone", style = MaterialTheme.typography.titleMedium)
                        Text(ip ?: "No network yet", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted, fontFamily = FontFamily.Monospace)
                        Text("Works only when both phones are on the same Wi-Fi. On different networks, use Start a hotspot here instead.",
                            style = MaterialTheme.typography.bodySmall, color = Warn)
                        TextButton(onClick = { showMine = false }) { Text("Hide") }
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        val h = hotspot
        if (h == null) {
            Option(Glyphs.Wifi, "Start a hotspot here", "No Wi-Fi around? This phone makes a private network. Another phone scans its code; a PC joins it from its Wi-Fi menu.",
                if (starting) "Starting…" else "Start") {
                val p = if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES) else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                perms.launch(p)
            }
        } else {
            var hostIp by remember(h) { mutableStateOf<String?>(null) }
            LaunchedEffect(h) {
                // The hotspot's address appears a moment after it starts.
                repeat(10) { if (hostIp == null) { hostIp = Direct.hotspotIp(null); if (hostIp == null) kotlinx.coroutines.delay(500) } }
            }
            val phoneCode = Direct.phoneLink(hostIp, Protocol.TCP_PORT, engine.identity.deviceId, engine.local.name, engine.local.qrToken, h)
            Card {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Image(Direct.qrBitmap(if (forPc) h.wifiQr else phoneCode).asImageBitmap(), if (forPc) "Wi-Fi code" else "Nearbox code",
                        Modifier.size(140.dp).clip(RoundedCornerShape(12.dp)))
                    Spacer(Modifier.width(14.dp))
                    Column {
                        Text(if (forPc) "For a PC: scan with the Camera app, or join from its Wi-Fi menu:" else "Another phone: scan this in Nearbox. A PC joins:",
                            style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                        Text(h.ssid, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
                        Spacer(Modifier.height(6.dp))
                        Text("Password", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                        Text(h.password, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
                        Row {
                            TextButton(onClick = { forPc = !forPc }) { Text(if (forPc) "Code for a phone" else "Code for a PC") }
                            TextButton(onClick = { h.stop(); engine.hotspot.value = null; engine.restartNetworking() }) { Text("Stop") }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Text("Or type the other device's address", style = MaterialTheme.typography.labelLarge)
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(address, { address = it.trim() }, placeholder = { Text("192.168.1.23") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.weight(1f))
            Spacer(Modifier.width(8.dp))
            Button(onClick = {
                val l = Direct.parse(address)
                if (l == null) onMessage("Type an address like 192.168.1.23") else { engine.addManual(l); onMessage("Looking for ${l.host}…") }
            }, colors = ButtonDefaults.buttonColors()) { Text("Add") }
        }
        Text("A PC shows its address in Nearbox → Settings; a phone shows it under Receive.", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
    }
}

@Composable
private fun Option(icon: ImageVector, title: String, text: String, action: String, onClick: () -> Unit) {
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(42.dp).clip(RoundedCornerShape(13.dp)).background(LocalExtra.current.card2), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = MaterialTheme.colorScheme.primary)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(text, style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
            }
            Spacer(Modifier.width(8.dp))
            Button(onClick = onClick, contentPadding = PaddingValues(horizontal = 14.dp)) { Text(action) }
        }
    }
}

@Composable
private fun TextSheet(initial: String, devices: List<Device>, selected: String?, onSend: (Device, String) -> Unit) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf(initial) }
    var target by remember { mutableStateOf(devices.firstOrNull { it.id == selected } ?: devices.singleOrNull()) }
    LaunchedEffect(Unit) {
        // Fill in what was copied, if nothing was shared in. Reading the clipboard works while Nearbox is on screen.
        if (text.isEmpty()) {
            text = runCatching { ctx.getSystemService(ClipboardManager::class.java).primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString() }.getOrNull().orEmpty()
        }
    }
    Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 32.dp)) {
        Text("Send text", style = MaterialTheme.typography.titleLarge)
        Text("It lands on the other device's clipboard.", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
        Spacer(Modifier.height(12.dp))
        OutlinedTextField(text, { text = it }, placeholder = { Text("A link, a note, a code…") }, minLines = 4, maxLines = 10, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(12.dp))
        if (devices.isEmpty()) Text("Looking for devices…", color = LocalExtra.current.muted)
        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(devices, key = { it.id }) { d ->
                val on = d.id == target?.id
                Text(d.name, maxLines = 1, color = if (on) Color.White else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.clip(RoundedCornerShape(99.dp)).background(if (on) MaterialTheme.colorScheme.primary else LocalExtra.current.card2)
                        .clickable { target = d }.padding(horizontal = 14.dp, vertical = 8.dp))
            }
        }
        Spacer(Modifier.height(12.dp))
        Button(onClick = { target?.let { onSend(it, text) } }, enabled = target != null && text.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
            Text(target?.let { "Send to ${it.name}" } ?: "Pick a device")
        }
    }
}

@Composable
private fun TextReceivedDialog(t: ReceivedText, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val link = Regex("https?://[^\\s\"<>]+").find(t.text)?.value
    AlertDialog(
        onDismissRequest = onClose,
        shape = RoundedCornerShape(26.dp),
        title = { Text("Text from ${t.from}", style = MaterialTheme.typography.titleLarge) },
        text = {
            Column {
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(LocalExtra.current.card2).padding(12.dp)) {
                    Text(t.text, style = MaterialTheme.typography.bodyMedium, maxLines = 12, overflow = TextOverflow.Ellipsis)
                }
                Spacer(Modifier.height(8.dp))
                Text(if (t.copied) "Copied to your clipboard." else "Tap Copy to put it on your clipboard.", style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
            }
        },
        confirmButton = {
            if (link != null) Button(onClick = {
                runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                onClose()
            }) { Text("Open link") }
            else Button(onClick = onClose) { Text("Done") }
        },
        dismissButton = {
            OutlinedButton(onClick = {
                runCatching { ctx.getSystemService(ClipboardManager::class.java).setPrimaryClip(android.content.ClipData.newPlainText("Nearbox", t.text)) }
                onClose()
            }) { Text("Copy") }
        },
    )
}

@Composable
private fun SyncCard(cfg: app.nearbox.SyncSettings?, st: SyncUi, devices: List<Device>, engine: Engine, onSetup: () -> Unit) {
    val ex = LocalExtra.current
    Card {
        Column {
            Text("FOLDER SYNC", style = MaterialTheme.typography.labelMedium, color = ex.muted)
            Spacer(Modifier.height(8.dp))
            if (cfg == null) {
                Text("Keep a folder copied to your PC", style = MaterialTheme.typography.titleMedium)
                Text("For example your camera photos. New files are copied whenever both devices are nearby. Nothing is deleted on either side.",
                    style = MaterialTheme.typography.bodySmall, color = ex.muted)
                Spacer(Modifier.height(10.dp))
                Button(onClick = onSetup) { Text("Choose a folder") }
                return@Column
            }
            val online = devices.any { it.id == cfg.deviceId && it.receiving }
            Text("${cfg.label} → ${cfg.deviceName}", style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                when {
                    cfg.paused -> "Paused"
                    st.running -> "Copying new files…"
                    st.error != null -> st.error
                    !online -> "Waiting for ${cfg.deviceName} to be nearby"
                    st.lastMs > 0 -> "Up to date · checked ${Format.ago(st.lastMs)}"
                    else -> "Checking…"
                } + " · ${st.synced} copied so far",
                style = MaterialTheme.typography.bodySmall, color = ex.muted,
            )
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (cfg.paused) Button(onClick = { engine.pauseSync(false) }) { Text("Resume") }
                else OutlinedButton(onClick = { engine.pauseSync(true) }) { Text("Pause") }
                Spacer(Modifier.width(8.dp))
                if (!cfg.paused) TextButton(onClick = { engine.syncNow() }) { Text("Sync now") }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { engine.stopSync() }) { Text("Stop", color = Bad) }
            }
            if (!cfg.paused) Text("Syncs while Nearbox is open or receiving in the background.", style = MaterialTheme.typography.bodySmall, color = ex.muted)
        }
    }
}
