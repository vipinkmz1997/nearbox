package app.nearbox

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import app.nearbox.ui.NearboxScreen

class MainActivity : ComponentActivity() {
    /** Files shared into Nearbox from another app, waiting for a device. */
    val shared = mutableStateOf<List<Uri>>(emptyList())
    /** Text shared into Nearbox from another app (a link, a note). */
    val sharedText = mutableStateOf<String?>(null)
    /** Device picked in the share sheet's direct targets ("dev:<id>"), if any. */
    val shareTarget = mutableStateOf<String?>(null)
    /** A pairing link opened from outside (camera app). */
    val incomingLink = mutableStateOf<String?>(null)

    private val askNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    /** PC picked for screen mirroring, while Android asks for permission. */
    private var mirrorTarget: Device? = null
    private val askSound = registerForActivityResult(ActivityResultContracts.RequestPermission()) { askScreen() }
    private val askCapture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        val d = mirrorTarget ?: return@registerForActivityResult
        mirrorTarget = null
        val data = r.data
        if (r.resultCode == RESULT_OK && data != null) MirrorService.start(this, d, r.resultCode, data)
    }

    /** Shows this phone's screen on [d]: Android asks once for the sound, and each time for the screen. */
    fun startMirror(d: Device) {
        if (engine.mirror.value != null) { engine.messages.tryEmit("Your screen is already showing on ${engine.mirror.value?.pcName}."); return }
        mirrorTarget = d
        // Android shows this at most twice; after that the screen is shared without sound.
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) askSound.launch(Manifest.permission.RECORD_AUDIO)
        else askScreen()
    }

    private fun askScreen() {
        val mpm = getSystemService(android.media.projection.MediaProjectionManager::class.java)
        runCatching { askCapture.launch(mpm.createScreenCaptureIntent()) }.onFailure { mirrorTarget = null; engine.messages.tryEmit("This phone can't share its screen.") }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        handle(intent)
        setContent { NearboxScreen(this, engine) }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !engine.prefs.onboarded
        ) {
            askNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        engine.prefs.onboarded = true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        intent ?: return
        if (intent.action == Intent.ACTION_SEND || intent.action == Intent.ACTION_SEND_MULTIPLE) {
            shareTarget.value = intent.getStringExtra(Intent.EXTRA_SHORTCUT_ID)?.removePrefix("dev:")
        }
        when (intent.action) {
            Intent.ACTION_SEND -> {
                val stream = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
                val text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                if (stream != null) shared.value = listOf(stream)
                else if (!text.isNullOrBlank()) sharedText.value = text
            }
            Intent.ACTION_SEND_MULTIPLE -> IntentCompat.getParcelableArrayListExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)?.let { shared.value = it.toList() }
            Intent.ACTION_VIEW -> intent.dataString?.let { incomingLink.value = it }
        }
    }

    override fun onStart() {
        super.onStart()
        engine.onUiStart()
    }

    override fun onStop() {
        engine.onUiStop()
        super.onStop()
    }

    override fun onDestroy() {
        // Leaving Nearbox with the back button closes it; the PC then shows the phone as gone.
        if (isFinishing) engine.appClosed()
        super.onDestroy()
    }
}
