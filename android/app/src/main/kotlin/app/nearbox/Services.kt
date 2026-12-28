package app.nearbox

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat

class NearboxApp : Application() {
    lateinit var engine: Engine
        private set

    override fun onCreate() {
        super.onCreate()
        engine = Engine(this)
        Notifications.createChannels(this)
    }
}

val Context.engine: Engine get() = (applicationContext as NearboxApp).engine

object Notifications {
    const val CH_TRANSFER = "transfers"
    const val CH_OFFER = "offers"
    const val ID_SERVICE = 1

    fun createChannels(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CH_TRANSFER, "Transfers", NotificationManager.IMPORTANCE_LOW).apply {
            description = "Progress of files being sent or received"
        })
        nm.createNotificationChannel(NotificationChannel(CH_OFFER, "Incoming files", NotificationManager.IMPORTANCE_HIGH).apply {
            description = "Someone nearby wants to send you files"
        })
    }

    private fun canPost(ctx: Context) = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    private fun openApp(ctx: Context): PendingIntent = PendingIntent.getActivity(
        ctx, 0, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    private fun notifId(transferId: String) = 1000 + (transferId.hashCode() and 0xffff)

    fun showOffer(ctx: Context, o: OfferUi) {
        if (!canPost(ctx)) return
        fun action(accept: Boolean) = PendingIntent.getBroadcast(
            ctx, notifId(o.id) * 2 + if (accept) 1 else 0,
            Intent(ctx, OfferActionReceiver::class.java).putExtra("id", o.id).putExtra("accept", accept),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val code = if (o.trusted || o.qrVerified) "" else " · code ${o.sas.take(3)} ${o.sas.drop(3)}"
        val n = NotificationCompat.Builder(ctx, CH_OFFER)
            .setSmallIcon(R.drawable.ic_stat_nearbox)
            .setContentTitle(when {
                o.text != null && o.files == 0 -> "${o.peer.name} wants to send you text"
                o.sync != null -> "${o.peer.name} wants to sync ${o.files} new file${if (o.files == 1) "" else "s"}"
                else -> "${o.peer.name} wants to send you ${o.files} file${if (o.files == 1) "" else "s"}"
            })
            .setContentText((if (o.text != null && o.files == 0) o.text.take(80) else Format.bytes(o.bytes)) + code)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .addAction(0, "Decline", action(false))
            .addAction(0, "Accept", action(true))
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(notifId(o.id), n) }
    }

    fun showChat(ctx: Context, from: String, text: String) {
        if (!canPost(ctx)) return
        val n = NotificationCompat.Builder(ctx, CH_OFFER)
            .setSmallIcon(R.drawable.ic_stat_nearbox)
            .setContentTitle(from)
            .setContentText(text.take(200))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.take(1000)))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(4 + (from.hashCode() and 0xff), n) }
    }

    fun showText(ctx: Context, from: String, text: String, copied: Boolean) {
        if (!canPost(ctx)) return
        val n = NotificationCompat.Builder(ctx, CH_OFFER)
            .setSmallIcon(R.drawable.ic_stat_nearbox)
            .setContentTitle(if (copied) "Text from $from, copied" else "Text from $from")
            .setContentText(text.take(200))
            .setStyle(NotificationCompat.BigTextStyle().bigText(text.take(1000)))
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(3, n) }
    }

    fun cancelOffer(ctx: Context, id: String) = NotificationManagerCompat.from(ctx).cancel(notifId(id))

    fun showReceived(ctx: Context, from: String, n: Int) {
        if (!canPost(ctx)) return
        val notif = NotificationCompat.Builder(ctx, CH_TRANSFER)
            .setSmallIcon(R.drawable.ic_stat_nearbox)
            .setContentTitle("Received $n file${if (n == 1) "" else "s"} from $from")
            .setContentText("Saved in Downloads/Nearbox")
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(2, notif) }
    }

    /** A browser opened the link while Nearbox is in the background. */
    fun showLinkAsk(ctx: Context, agent: String, code: String) {
        if (!canPost(ctx)) return
        val n = NotificationCompat.Builder(ctx, CH_OFFER)
            .setSmallIcon(R.drawable.ic_stat_nearbox)
            .setContentTitle("A computer wants to connect")
            .setContentText("$agent · code $code. Open Nearbox to allow it or turn it away.")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setContentIntent(openApp(ctx))
            .setAutoCancel(true)
            .build()
        runCatching { NotificationManagerCompat.from(ctx).notify(ID_LINK_ASK, n) }
    }

    fun cancelLinkAsk(ctx: Context) { runCatching { NotificationManagerCompat.from(ctx).cancel(ID_LINK_ASK) } }
    private const val ID_LINK_ASK = 300

    fun service(ctx: Context, e: Engine): Notification {
        val t = e.transfers.value.values.firstOrNull { it.kind != "chat" }
        val room = e.room.value
        val link = e.link.value
        val b = NotificationCompat.Builder(ctx, CH_TRANSFER)
            .setSmallIcon(R.drawable.ic_stat_nearbox)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp(ctx))
        if (t != null) {
            val pct = if (t.bytesTotal > 0) (100 * t.bytesDone / t.bytesTotal).toInt() else 0
            b.setContentTitle((if (t.send) "Sending to " else "Receiving from ") + t.peerName)
                .setContentText(listOf(Format.bytes(t.bytesDone) + " of " + Format.bytes(t.bytesTotal), Format.speed(t.speedBps)).filter { it.isNotEmpty() }.joinToString(" · "))
                .setProgress(100, pct, t.status != "transferring")
        } else if (link != null) {
            val on = link.visitors.count { it.state == "allowed" && it.connected }
            b.setContentTitle("Link open for a computer")
                .setContentText((if (on == 0) "No computer connected" else "$on computer${if (on == 1) "" else "s"} connected") + " · ${link.receivedFiles.get()} received · ${link.downloads.get()} downloaded")
        } else if (room != null) {
            b.setContentTitle("Room open: ${room.name}").setContentText("${room.visitorCount} opened it · ${room.downloads.get()} downloads · ${room.active.get()} downloading now")
        } else if (e.appOpen) {
            b.setContentTitle("Nearbox is on").setContentText("Your PC and other devices nearby can see this phone. Close Nearbox to stop.")
                .addAction(0, "Close Nearbox", PendingIntent.getService(ctx, 9, Intent(ctx, TransferService::class.java).setAction(TransferService.ACTION_CLOSE), PendingIntent.FLAG_IMMUTABLE))
        } else {
            b.setContentTitle("Ready to receive").setContentText("Nearby devices can send you files for a few minutes")
        }
        return b.build()
    }
}

/** Accept / Decline buttons on the incoming-files notification. */
class OfferActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val id = intent.getStringExtra("id") ?: return
        context.engine.respond(id, intent.getBooleanExtra("accept", false), remember = false)
    }
}

/**
 * Keeps transfers running when the app is in the background, and holds Wi-Fi and CPU awake
 * only while a transfer is active. Stops itself as soon as nothing needs it.
 */
class TransferService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null

    companion object {
        const val ACTION_CLOSE = "app.nearbox.action.CLOSE"
        fun sync(ctx: Context) {
            val e = ctx.engine
            val intent = Intent(ctx, TransferService::class.java)
            if (e.needsService()) runCatching { ContextCompat.startForegroundService(ctx, intent) }
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            val e = engine
            if (!e.needsService()) {
                e.refreshServices()
                stopSelf()
                return
            }
            // With the screen off the CPU and Wi-Fi sleep unless held, and the PC would lose this phone.
            locks(e.activeTransfers > 0 || e.keepAwakeInBackground())
            runCatching { getSystemService(NotificationManager::class.java).notify(Notifications.ID_SERVICE, Notifications.service(this@TransferService, e)) }
            handler.postDelayed(this, 1000)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CLOSE) engine.appClosed()
        val n = Notifications.service(this, engine)
        if (Build.VERSION.SDK_INT >= 29) startForeground(Notifications.ID_SERVICE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        else startForeground(Notifications.ID_SERVICE, n)
        handler.removeCallbacks(tick)
        handler.post(tick)
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION")
    private fun locks(on: Boolean) {
        if (on) {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY else WifiManager.WIFI_MODE_FULL_HIGH_PERF
                wifiLock = wm.createWifiLock(mode, "nearbox:transfer").apply { setReferenceCounted(false); acquire() }
            }
            if (wakeLock == null) {
                val pm = getSystemService(PowerManager::class.java)
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nearbox:transfer").apply { setReferenceCounted(false); acquire(6 * 3600_000L) }
            }
        } else {
            wifiLock?.let { if (it.isHeld) it.release() }; wifiLock = null
            wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        }
    }

    /** Swiped away from recent apps: that closes Nearbox. */
    override fun onTaskRemoved(rootIntent: Intent?) {
        engine.appClosed()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        locks(false)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}

object Format {
    fun bytes(n: Long): String {
        if (n < 1000) return "$n B"
        val u = arrayOf("KB", "MB", "GB", "TB")
        var v = n / 1000.0
        var i = 0
        while (v >= 1000 && i < u.size - 1) { v /= 1000; i++ }
        return (if (v < 10) String.format("%.2f", v) else if (v < 100) String.format("%.1f", v) else String.format("%.0f", v)) + " " + u[i]
    }

    fun speed(bps: Double): String = if (bps <= 0) "" else String.format(if (bps < 1e7) "%.1f MB/s" else "%.0f MB/s", bps / 1e6)

    fun eta(left: Long, bps: Double): String {
        if (bps <= 0 || left <= 0) return ""
        val s = (left / bps).toLong()
        return when {
            s < 60 -> "$s s left"
            s < 3600 -> "${s / 60} min ${s % 60} s left"
            else -> "${s / 3600} h ${(s % 3600) / 60} min left"
        }
    }

    fun ago(ms: Long): String {
        val s = (System.currentTimeMillis() - ms) / 1000
        return when {
            s < 60 -> "just now"
            s < 3600 -> "${s / 60} min ago"
            s < 86400 -> "${s / 3600} h ago"
            else -> java.text.DateFormat.getDateInstance(java.text.DateFormat.SHORT).format(java.util.Date(ms))
        }
    }

    fun code(sas: String?) = if (sas == null || sas.length != 6) "" else sas.take(3) + " " + sas.drop(3)
}
