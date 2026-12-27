package app.nearbox.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.nearbox.Device
import app.nearbox.Engine
import app.nearbox.Format
import app.nearbox.GestureUi
import app.nearbox.HeldUi
import app.nearbox.PickedItem
import app.nearbox.Picks
import app.nearbox.core.GestureTracker
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * Front camera with on-device hand tracking (MediaPipe, no internet). Reports the 21 points of one hand
 * per frame, in the user's view (mirrored, x grows to the user's right), or null when no hand is seen.
 * The camera runs only while this is on screen.
 */
@Composable
fun HandCamera(modifier: Modifier, onHand: (Long, List<FloatArray>?) -> Unit, onError: (String) -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val hand by rememberUpdatedState(onHand)
    val err by rememberUpdatedState(onError)
    val main = remember { Handler(Looper.getMainLooper()) }
    val executor = remember { Executors.newSingleThreadExecutor() }
    val landmarker = remember {
        runCatching {
            val base = BaseOptions.builder().setModelAssetPath("hand_landmarker.task").setDelegate(Delegate.CPU).build()
            val opts = HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(base)
                .setRunningMode(RunningMode.LIVE_STREAM)
                .setNumHands(1)
                .setMinHandDetectionConfidence(0.5f)
                .setMinHandPresenceConfidence(0.5f)
                .setMinTrackingConfidence(0.5f)
                .setResultListener { result, _ ->
                    val pts = result.landmarks().firstOrNull()?.map { floatArrayOf(it.x(), it.y()) }
                    val t = result.timestampMs()
                    main.post { hand(t, pts) }
                }
                .setErrorListener { e -> main.post { err(e.message ?: "Hand tracking stopped") } }
                .build()
            HandLandmarker.createFromOptions(ctx, opts)
        }.onFailure { e ->
            android.util.Log.e("Nearbox", "hand tracker failed to start", e)
            main.post { err("Hand tracking couldn't start on this phone. Dragging the file card still works.\n\n" + describeError(e)) }
        }.getOrNull()
    }
    DisposableEffect(Unit) {
        onDispose {
            runCatching { ProcessCameraProvider.getInstance(ctx).get().unbindAll() }
            executor.shutdown()
            runCatching { executor.awaitTermination(500, TimeUnit.MILLISECONDS) }
            runCatching { landmarker?.close() }
        }
    }
    AndroidView(modifier = modifier, factory = { c ->
        val view = PreviewView(c).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
        val future = ProcessCameraProvider.getInstance(c)
        future.addListener({
            val provider = future.get()
            val preview = Preview.Builder().build()
            preview.setSurfaceProvider(view.surfaceProvider)
            val analysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()
            var last = 0L
            analysis.setAnalyzer(executor) { img ->
                try {
                    val lm = landmarker ?: return@setAnalyzer
                    val bmp = img.toBitmap()
                    // Upright, then mirrored so that moving the hand right moves it right on screen too.
                    val m = Matrix().apply { postRotate(img.imageInfo.rotationDegrees.toFloat()); postScale(-1f, 1f) }
                    val up = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
                    val t = maxOf(SystemClock.uptimeMillis(), last + 1)
                    last = t
                    lm.detectAsync(BitmapImageBuilder(up).build(), t)
                } catch (_: Throwable) {
                } finally {
                    img.close()
                }
            }
            runCatching {
                provider.unbindAll()
                provider.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, preview, analysis)
            }.onFailure { e -> err("Can't open the front camera (${e.message})") }
        }, ContextCompat.getMainExecutor(c))
        view
    })
}

/** Short technical detail for a screenshot: the error, its cause, and where it happened. */
internal fun describeError(e: Throwable): String {
    val parts = ArrayList<String>()
    var t: Throwable? = e
    var depth = 0
    while (t != null && depth < 3) {
        parts.add("${t.javaClass.simpleName}: ${t.message ?: ""}".trim())
        t.stackTrace.take(2).forEach { parts.add("  at ${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}") }
        t = t.cause
        depth++
    }
    return parts.joinToString("\n").take(900)
}

/** Gesture sharing: hold a file with a fist (or a finger), toss it towards a device; or catch one with an open hand. */
@Composable
fun GestureScreen(engine: Engine, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val devices by engine.devices.collectAsStateWithLifecycle()
    val g by engine.gesture.collectAsStateWithLifecycle()
    val held by engine.held.collectAsStateWithLifecycle()
    val transfers by engine.transfers.collectAsStateWithLifecycle()
    val settings by engine.prefs.settings.collectAsStateWithLifecycle()
    var items by remember { mutableStateOf<List<PickedItem>>(emptyList()) }
    var preparing by remember { mutableStateOf(false) }
    var camOn by remember { mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) }
    var camError by remember { mutableStateOf<String?>(null) }
    var handText by remember { mutableStateOf("Show your open hand to the front camera") }
    var handSeen by remember { mutableLongStateOf(0L) }
    var sides by remember { mutableStateOf(false) }
    val tracker = remember { GestureTracker() }
    val catchers = devices.filter { it.trusted && it.receiving && it.gesture }

    val askCamera = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> camOn = ok }
    fun prepare(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        preparing = true
        engine.prepare(uris, emptyList()) { picked, _ -> Handler(Looper.getMainLooper()).post { preparing = false; items = picked } }
    }
    val pickFiles = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris -> uris.forEach { Picks.persist(ctx, it) }; prepare(uris) }
    val pickMedia = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(20)) { uris -> prepare(uris) }

    // The camera watches for an open hand to catch with whenever another device holds something here.
    tracker.catching = held.any { !it.claimed } && (g == null || g?.state !in setOf("holding", "aiming"))
    // A grab that ended (sent, let go, timed out) starts over.
    LaunchedEffect(g?.state, g?.grab) { if (g == null || g?.state !in setOf("holding", "aiming")) { if (tracker.state != GestureTracker.State.IDLE && tracker.state != GestureTracker.State.READY) tracker.reset() } }
    DisposableEffect(Unit) { onDispose { engine.letGo() } }

    fun onEvent(e: GestureTracker.Event) {
        when (e) {
            GestureTracker.Event.HandSeen -> handText = if (items.isEmpty() && !tracker.catching) "Hand seen. Choose a file, then close your hand to grab it" else if (tracker.catching) "Open hand seen" else "Hand seen. Close it into a fist to grab"
            GestureTracker.Event.Grab -> if (items.isEmpty() || !engine.grab(items)) { tracker.reset(); if (items.isEmpty()) handText = "Choose a file first" } else handText = "Holding. Toss it sideways towards a device and open your hand"
            is GestureTracker.Event.Swipe -> handText = "Tossing ${if (e.side == GestureTracker.Side.LEFT) "left" else "right"}…"
            is GestureTracker.Event.Drop -> engine.drop(if (e.side == GestureTracker.Side.LEFT) "left" else "right")
            GestureTracker.Event.LetGo -> { engine.letGo(); handText = "Let go" }
            GestureTracker.Event.Catch -> { engine.catchHeld(); handText = "Caught!" }
        }
    }

    Dialog(onDismissRequest = onClose, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onClose) { Icon(Glyphs.Back, "Back") }
                    Text("Gesture sharing", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                    TextButton(onClick = { sides = true }) { Text("Sides") }
                }
                Text(
                    "Grab a file with your fist, toss it sideways towards a device and open your hand. Or drag the file card to the edge facing that device. " +
                        "Only trusted devices nearby can catch, and nothing is saved there unless it's sent to them.",
                    style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted,
                )
                Spacer(Modifier.height(12.dp))

                // Camera with what it sees.
                Box(Modifier.fillMaxWidth().height(260.dp).clip(RoundedCornerShape(22.dp)).background(Color.Black), contentAlignment = Alignment.Center) {
                    if (camOn && camError == null) {
                        HandCamera(Modifier.fillMaxSize(), onHand = { t, pts ->
                            if (pts != null) handSeen = t
                            tracker.update(t, pts)?.let { onEvent(it) }
                        }, onError = { camError = it })
                    } else if (camError != null) {
                        Text(camError ?: "", color = Color.White, textAlign = TextAlign.Center, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(16.dp))
                    } else {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("The camera watches your hand. It stays on this phone and only runs on this screen.", color = Color.White, textAlign = TextAlign.Center, modifier = Modifier.padding(16.dp))
                            Button(onClick = { askCamera.launch(Manifest.permission.CAMERA) }) { Text("Use the camera") }
                        }
                    }
                    if (camOn && camError == null) {
                        Surface(shape = RoundedCornerShape(14.dp), color = Color.Black.copy(alpha = 0.55f), modifier = Modifier.align(Alignment.BottomCenter).padding(10.dp)) {
                            Text(handText, color = Color.White, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp))
                        }
                    }
                }
                Spacer(Modifier.height(14.dp))

                // Files another device is holding for this phone.
                held.forEach { h -> HeldCard(h, transfers[h.transferId]?.let { it.bytesDone to it.bytesTotal }) { engine.catchHeld(h.transferId) } }

                // The file to grab, draggable to a screen edge.
                FileToGrab(items, preparing, g, engine, onPickMedia = { pickMedia.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageAndVideo)) },
                    onPickFiles = { pickFiles.launch(arrayOf("*/*")) })
                Spacer(Modifier.height(14.dp))
                g?.let { GestureStatus(it, transfers[it.target?.transferId]?.let { t -> t.bytesDone to t.bytesTotal }, engine) }
                Spacer(Modifier.height(14.dp))
                Text("Can catch", style = MaterialTheme.typography.labelLarge)
                if (catchers.isEmpty()) Text("No trusted device nearby with Nearbox open. Gestures only reach devices you've chosen to remember.",
                    style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                catchers.forEach { d ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 4.dp)) {
                        Icon(if (d.dev == app.nearbox.core.DevType.PC) Glyphs.Pc else Glyphs.Phone, null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(d.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(when (settings.sides[d.id]) { "left" -> "on the left"; "right" -> "on the right"; else -> if (catchers.size == 1) "any side" else "side not set" },
                            style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted)
                    }
                }
            }
        }
        if (sides) SidesDialog(catchers.ifEmpty { devices.filter { it.trusted } }, settings.sides, onSet = { id, s -> engine.setSide(id, s) }, onClose = { sides = false })
    }
}

@Composable
private fun HeldCard(h: HeldUi, progress: Pair<Long, Long>?, onCatch: () -> Unit) {
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.primaryContainer, modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)) {
        Column(Modifier.padding(14.dp)) {
            Text(if (h.claimed) "Catching from ${h.peerName}…" else "${h.peerName} is holding ${describe(h.names, h.count)}",
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(if (h.claimed) "It's yours once it arrives." else "Open your hand to the camera, or tap Catch. ${Format.bytes(h.bytes)}",
                style = MaterialTheme.typography.bodySmall)
            progress?.let { (d, t) -> if (t > 0) LinearProgressIndicator(progress = { (d.toFloat() / t).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) }
            if (!h.claimed) Button(onClick = onCatch, modifier = Modifier.padding(top = 8.dp)) { Text("Catch") }
        }
    }
}

private fun describe(names: List<String>, count: Int) = when {
    count <= 0 -> "a file"
    count == 1 -> names.firstOrNull() ?: "a file"
    else -> "${names.firstOrNull() ?: "files"} and ${count - 1} more"
}

@Composable
private fun FileToGrab(items: List<PickedItem>, preparing: Boolean, g: GestureUi?, engine: Engine, onPickMedia: () -> Unit, onPickFiles: () -> Unit) {
    var dx by remember { mutableFloatStateOf(0f) }
    var dy by remember { mutableFloatStateOf(0f) }
    var width by remember { mutableIntStateOf(1) }
    val holding = g?.state == "holding" || g?.state == "aiming"
    Box(Modifier.fillMaxWidth().onSizeChanged { width = it.width }, contentAlignment = Alignment.Center) {
        if (items.isEmpty()) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                Text(if (preparing) "Getting the file ready…" else "Choose what to hold", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(onClick = onPickMedia) { Text("Photos") }
                    OutlinedButton(onClick = onPickFiles) { Text("Files") }
                }
            }
        } else {
            val side = when { dx > width * 0.3f -> "right"; dx < -width * 0.3f -> "left"; else -> null }
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = if (holding) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier
                    .offset { IntOffset(dx.roundToInt(), dy.roundToInt()) }
                    .border(if (holding) 2.dp else 0.dp, if (holding) MaterialTheme.colorScheme.primary else Color.Transparent, RoundedCornerShape(20.dp))
                    .pointerInput(items) {
                        detectDragGestures(
                            onDragStart = { engine.grab(items) },
                            onDrag = { change, amount -> change.consume(); dx += amount.x; dy += amount.y },
                            onDragEnd = {
                                val s = when { dx > width * 0.3f -> "right"; dx < -width * 0.3f -> "left"; else -> null }
                                if (s != null) engine.drop(s) else engine.letGo()
                                dx = 0f; dy = 0f
                            },
                            onDragCancel = { engine.letGo(); dx = 0f; dy = 0f },
                        )
                    },
            ) {
                Column(Modifier.padding(horizontal = 22.dp, vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Glyphs.File, null, Modifier.size(34.dp))
                    Text(describe(items.map { it.rel.substringAfterLast('/') }, items.size), maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = FontWeight.SemiBold)
                    Text(Format.bytes(items.sumOf { it.size }), style = MaterialTheme.typography.bodySmall)
                    Text(
                        when {
                            side != null -> "Let go to send ${engine.gestureTarget(side)?.name?.let { "to $it" } ?: "this way"}"
                            holding -> "Drag to the edge facing a device"
                            else -> "Close your hand over the camera, or drag this card"
                        },
                        style = MaterialTheme.typography.bodySmall, color = LocalExtra.current.muted,
                    )
                }
            }
        }
    }
    if (items.isNotEmpty() && !holding) {
        Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.Center) {
            TextButton(onClick = onPickMedia) { Text("Other photo") }
            TextButton(onClick = onPickFiles) { Text("Other file") }
        }
    }
}

@Composable
private fun GestureStatus(g: GestureUi, progress: Pair<Long, Long>?, engine: Engine) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(g.state, g.untilMs) { while (true) { now = System.currentTimeMillis(); kotlinx.coroutines.delay(200) } }
    val left = ((g.untilMs - now) / 1000.0).coerceAtLeast(0.0)
    Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp)) {
            val title = when (g.state) {
                "holding" -> "Holding ${describe(g.names, g.count)}"
                "aiming" -> "Sending to ${g.target?.name}…"
                "sending" -> g.note ?: "Sending to ${g.target?.name}"
                "sent" -> g.note ?: "Sent"
                else -> g.note ?: "Let go"
            }
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            when (g.state) {
                "holding" -> Text("Lets go by itself in ${left.roundToInt()} s. ${g.targets.joinToString { it.name }} can catch it.", style = MaterialTheme.typography.bodySmall)
                "aiming" -> Text("Sends in ${String.format("%.1f", left)} s.", style = MaterialTheme.typography.bodySmall)
            }
            if (g.state == "sending" || g.state == "aiming") progress?.let { (d, t) ->
                if (t > 0) LinearProgressIndicator(progress = { (d.toFloat() / t).coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 8.dp)) {
                if (g.state == "aiming") OutlinedButton(onClick = { engine.undoDrop() }) { Text("Undo") }
                if (g.state == "holding" || g.state == "aiming") OutlinedButton(onClick = { engine.letGo() }) { Text("Cancel") }
                if (g.state == "holding" && g.targets.size > 1) g.targets.forEach { t ->
                    TextButton(onClick = { engine.dropTo(t.transferId) }) { Text(t.name, maxLines = 1) }
                }
            }
        }
    }
}

@Composable
private fun SidesDialog(devices: List<Device>, sides: Map<String, String>, onSet: (String, String?) -> Unit, onClose: () -> Unit) {
    AlertDialog(
        onDismissRequest = onClose,
        confirmButton = { TextButton(onClick = onClose) { Text("Done") } },
        title = { Text("Where are your devices?") },
        text = {
            Column {
                Text("Hold this phone the way you use it. A toss to the left goes to the device on your left. With one device nearby, any toss goes to it.",
                    style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(10.dp))
                if (devices.isEmpty()) Text("No trusted devices yet.")
                devices.forEach { d ->
                    Text(d.name, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))
                    Segmented(listOf("left" to "Left", "none" to "Not set", "right" to "Right"), sides[d.id] ?: "none") { v -> onSet(d.id, v.takeIf { it != "none" }) }
                }
            }
        },
    )
}

