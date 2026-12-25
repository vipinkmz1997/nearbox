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
}
