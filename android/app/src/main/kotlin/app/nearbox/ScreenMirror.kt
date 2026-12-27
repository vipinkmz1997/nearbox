package app.nearbox

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.util.DisplayMetrics
import android.view.Display
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import app.nearbox.core.Control
import app.nearbox.core.DevType
import app.nearbox.core.MirrorListener
import app.nearbox.core.MirrorRequest
import app.nearbox.core.MirrorSession
import app.nearbox.core.NearboxException
import app.nearbox.core.PeerInfo
import java.util.concurrent.atomic.AtomicBoolean

/** What the app shows while the screen is mirrored to a PC. */
data class MirrorUi(
    val pcName: String,
    /** connecting | waiting | live */
    val status: String,
    val sas: String? = null,
    val audio: Boolean = false,
    val size: String = "",
    /** Pictures sent so far (shown so a stuck stream can be told apart from a stuck PC). */
    val sent: Long = 0,
    val dropped: Long = 0,
)

/**
 * Mirrors this phone's screen (and its sound, where allowed) to a PC. Android hands the screen over
 * through MediaProjection after the user agrees; it must run in a foreground service of the
 * "mediaProjection" type, started after that consent.
 */
class MirrorService : Service() {
    companion object {
        const val ACTION_STOP = "app.nearbox.action.MIRROR_STOP"
        const val NOTIF_ID = 7

        fun start(ctx: Context, d: Device, resultCode: Int, data: Intent) {
            val expected = if (d.manual && d.id.startsWith("manual-")) null else d.id
            val i = Intent(ctx, MirrorService::class.java)
                .putExtra("code", resultCode).putExtra("data", data)
                .putExtra("host", d.ip).putExtra("port", d.port).putExtra("id", expected)
                .putExtra("token", d.token).putExtra("name", d.name)
            ContextCompat.startForegroundService(ctx, i)
        }

        fun stop(ctx: Context) {
            runCatching { ctx.startService(Intent(ctx, MirrorService::class.java).setAction(ACTION_STOP)) }
        }
    }

    private var run: MirrorRun? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            run?.stop(null) ?: stopSelf()
            return START_NOT_STICKY
        }
        val name = intent?.getStringExtra("name") ?: "the PC"
        val n = notification(this, "Starting to show your screen", "On $name")
        startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        if (run != null) return START_NOT_STICKY
        val data = intent?.let { IntentCompat.getParcelableExtra(it, "data", Intent::class.java) }
        val host = intent?.getStringExtra("host")
        val projection = if (data != null && host != null) runCatching {
            getSystemService(MediaProjectionManager::class.java).getMediaProjection(intent.getIntExtra("code", 0), data)
        }.getOrNull() else null
        if (projection == null || host == null) {
            engine.messages.tryEmit("Android didn't hand over the screen. Try again.")
            done()
            return START_NOT_STICKY
        }
        run = MirrorRun(this, projection, host, intent.getIntExtra("port", 0), intent.getStringExtra("id"), intent.getStringExtra("token"), name).also { it.start() }
        return START_NOT_STICKY
    }

    fun update(title: String, text: String) {
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        runCatching { NotificationManagerCompat.from(this).notify(NOTIF_ID, notification(this, title, text)) }
    }

    fun done() {
        run = null
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        run?.stop(null)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun notification(ctx: Context, title: String, text: String): Notification {
        val stop = PendingIntent.getService(ctx, 70, Intent(ctx, MirrorService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE)
        val open = PendingIntent.getActivity(ctx, 71, Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(ctx, Notifications.CH_TRANSFER)
            .setSmallIcon(R.drawable.ic_stat_nearbox)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }
}

private class Size(val w: Int, val h: Int, val fps: Int, val bitrate: Int) {
    override fun equals(other: Any?) = other is Size && other.w == w && other.h == h
    override fun hashCode() = w * 31 + h
    override fun toString() = "${w}×$h"
}

/** One mirroring session: connect and wait for the PC's OK, then capture, encode and stream. */
private class MirrorRun(
    private val svc: MirrorService,
    private val projection: MediaProjection,
    private val host: String,
    private val port: Int,
    private val expectedId: String?,
    private val token: String?,
    private val pcName: String,
) {
    private val engine = svc.engine
    private val control = Control()
    private val stopped = AtomicBoolean(false)
    private val thread = HandlerThread("nearbox-mirror").apply { start() }
    private val h = Handler(thread.looper)
    @Volatile private var session: MirrorSession? = null
    @Volatile private var codec: MediaCodec? = null
    private var drain: Thread? = null
    private var display: VirtualDisplay? = null
    private var size: Size? = null
    private var dpi = 320
    private var audio: AudioRecord? = null
    private var audioThread: Thread? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val encoderInfo: MediaCodecInfo? = pickEncoder()

    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) {}
        override fun onDisplayRemoved(displayId: Int) {}
        override fun onDisplayChanged(displayId: Int) {
            // The phone turned: follow it (Android 14 and newer report this through the projection).
            if (displayId == Display.DEFAULT_DISPLAY && Build.VERSION.SDK_INT < 34) {
                val (w, hh) = screen()
                h.removeCallbacks(resizeLater); pendingResize = w to hh; h.postDelayed(resizeLater, 200)
            }
        }
    }
    private var pendingResize: Pair<Int, Int>? = null
    private val resizeLater = Runnable { pendingResize?.let { (w, hh) -> resizeTo(w, hh) } }

    fun start() {
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stop("Screen sharing stopped") }
            override fun onCapturedContentResize(width: Int, height: Int) {
                h.removeCallbacks(resizeLater); pendingResize = width to height; h.postDelayed(resizeLater, 150)
            }
        }, h)
        locks(true)
        engine.mirror.value = MirrorUi(pcName, "connecting")
        Thread({ connect() }, "nearbox-mirror-connect").apply { isDaemon = true }.start()
    }

    private fun connect() {
        val (sw, sh) = screen()
        val first = pickSize(sw, sh)
        val rec = buildAudio()
        val listener = object : MirrorListener {
            override fun onConnected(peer: PeerInfo, sas: String) {
                engine.mirror.value = MirrorUi(pcName, "waiting", sas)
                svc.update("Waiting for the OK on $pcName", "Check the code there: ${Format.code(sas)}")
            }
            override fun onEnded(reason: String, byPeer: Boolean) {
                if (byPeer) stop(if (reason == "stopped on the PC") "$pcName stopped showing your screen" else "The connection to $pcName dropped")
            }
        }
        val s = try {
            MirrorSession.open(engine.identity, engine.local,
                MirrorRequest(host, port, expectedId = expectedId, qrToken = token, width = first.w, height = first.h, audio = rec != null), listener, control)
        } catch (e: Exception) {
            rec?.release()
            if (stopped.get()) return
            val k = (e as? NearboxException)?.kind
            stop(when {
                k == NearboxException.Kind.DECLINED && e.message == "invalid" -> "Update Nearbox on $pcName to show your screen there"
                k == NearboxException.Kind.DECLINED && e.message == "timeout" -> "No one answered on $pcName"
                k == NearboxException.Kind.DECLINED && e.message == "busy" -> "$pcName is busy. Try again in a moment"
                k == NearboxException.Kind.DECLINED -> "$pcName declined"
                k == NearboxException.Kind.WRONG_PEER -> "That isn't the PC you picked"
                k == NearboxException.Kind.TIMEOUT -> "Couldn't reach $pcName"
                else -> "Couldn't show your screen: ${e.message}"
            })
            return
        }
        if (stopped.get()) { s.stop(); rec?.release(); return }
        session = s
        s.queue.onNeedKey = { requestKey() }
        h.post {
            if (stopped.get()) return@post
            try {
                startVideo(first)
            } catch (e: Exception) {
                stop("This phone's video encoder didn't start: ${e.message}")
                return@post
            }
            if (rec != null) startAudio(rec)
            svc.getSystemService(DisplayManager::class.java).registerDisplayListener(displayListener, h)
            engine.mirror.value = MirrorUi(pcName, "live", audio = rec != null, size = first.toString())
            svc.update("Showing your screen on $pcName", if (rec != null) "With sound. Tap Stop to end." else "Tap Stop to end.")
            h.postDelayed(counter, 1000)
        }
    }

    private val counter = object : Runnable {
        override fun run() {
            val s = session ?: return
            if (stopped.get()) return
            engine.mirror.value = engine.mirror.value?.copy(sent = s.sentPictures, dropped = s.queue.dropped)
            h.postDelayed(this, 1000)
        }
    }

    /** Ends everything once. [message] is shown in the app (null when the user stopped it). */
    fun stop(message: String?) {
        if (!stopped.compareAndSet(false, true)) return
        control.cancel(false)
        h.post {
            session?.stop()
            runCatching { svc.getSystemService(DisplayManager::class.java).unregisterDisplayListener(displayListener) }
            stopAudio()
            stopCodec(codec)
            codec = null
            runCatching { display?.release() }
            display = null
            runCatching { projection.stop() }
            locks(false)
            engine.mirror.value = null
            if (message != null) engine.messages.tryEmit(message)
            svc.done()
            thread.quitSafely()
        }
    }

    // ---------------- video ----------------

    @Suppress("DEPRECATION")
    private fun screen(): Pair<Int, Int> {
        val d = svc.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        val m = DisplayMetrics()
        d.getRealMetrics(m)
        dpi = m.densityDpi
        return m.widthPixels to m.heightPixels
    }

    private fun pickEncoder(): MediaCodecInfo? {
        val all = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, true) }
        }
        return all.firstOrNull { it.isHardwareAccelerated } ?: all.firstOrNull()
    }

    /** Largest size up to 1920 on the long side that the encoder takes, keeping the screen's shape. */
    private fun pickSize(sw: Int, sh: Int): Size {
        val caps = encoderInfo?.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)?.videoCapabilities
        val long = maxOf(sw, sh).coerceAtLeast(1)
        for (target in intArrayOf(1920, 1600, 1280, 1024, 800, 640)) {
            if (encoderLevel >= 2 && target > 1280) continue
            val s = minOf(1.0, target.toDouble() / long)
            val w = ((sw * s).toInt() / 16 * 16).coerceAtLeast(16)
            val hh = ((sh * s).toInt() / 16 * 16).coerceAtLeast(16)
            if (caps != null && !caps.isSizeSupported(w, hh)) continue
            val fps = if (caps == null || runCatching { caps.areSizeAndRateSupported(w, hh, 60.0) }.getOrDefault(false)) 60 else 30
            var bitrate = (w.toLong() * hh * fps * 0.08).toInt().coerceIn(3_000_000, 12_000_000)
            caps?.bitrateRange?.let { bitrate = it.clamp(bitrate) }
            return Size(w, hh, fps, bitrate)
        }
        return Size(720 / 16 * 16, 1280, 30, 4_000_000)
    }

    private fun format(s: Size, extras: Boolean) = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, s.w, s.h).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        setInteger(MediaFormat.KEY_BIT_RATE, s.bitrate)
        setInteger(MediaFormat.KEY_FRAME_RATE, s.fps)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
        // A still screen still sends a picture now and then, so the PC stays current.
        setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
        if (extras) {
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            if (Build.VERSION.SDK_INT >= 30) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        }
    }

    private fun newCodec(s: Size): MediaCodec {
        for (extras in if (encoderLevel == 0) listOf(true, false) else listOf(false)) {
            val c = encoderInfo?.let { MediaCodec.createByCodecName(it.name) } ?: MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            try {
                c.configure(format(s, extras), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                return c
            } catch (e: Exception) {
                c.release()
                if (!extras) throw e
            }
        }
        error("unreachable")
    }

    private fun startVideo(s: Size) {
        val c = newCodec(s)
        val surface = c.createInputSurface()
        c.start()
        val vd = display
        if (vd == null) {
            display = projection.createVirtualDisplay("Nearbox", s.w, s.h, dpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, surface, null, h)
        } else {
            // Take the old surface off first: Android works out where the screen goes inside the
            // picture when a surface is put on, and some phones keep the old placement otherwise
            // (the screen showed small, in a corner, after turning the phone back).
            vd.surface = null
            vd.resize(s.w, s.h, dpi)
            vd.surface = surface
            // Once more when the turn has settled, in case the phone placed it before that.
            h.postDelayed({
                if (!stopped.get() && codec === c && display === vd) {
                    vd.surface = null
                    vd.surface = surface
                    requestKey()
                }
            }, 500)
        }
        val old = codec
        val oldDrain = drain
        outputs.set(0)
        codec = c
        size = s
        drain = Thread({ drainLoop(c) }, "nearbox-mirror-enc").apply { isDaemon = true; start() }
        watch(c)
        if (old != null) {
            oldDrain?.join(500)
            stopCodec(old)
        }
    }

    private fun resizeTo(cw: Int, ch: Int) {
        if (stopped.get() || codec == null || cw <= 0 || ch <= 0) return
        if (Build.VERSION.SDK_INT < 34) screen()
        val s = pickSize(cw, ch)
        if (s == size) return
        try {
            startVideo(s)
            engine.mirror.value = engine.mirror.value?.copy(size = s.toString())
        } catch (e: Exception) {
            stop("Couldn't follow the screen turning: ${e.message}")
        }
    }

    /** Parameter sets last seen (from the encoder's output format or its config buffer). */
    @Volatile private var lastConfig: ByteArray? = null
    /** Pictures the current encoder has put out. */
    private val outputs = java.util.concurrent.atomic.AtomicLong()

    private fun drainLoop(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (!stopped.get() && codec === c) {
            val i = try { c.dequeueOutputBuffer(info, 20_000) } catch (e: Exception) { break }
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                // Many encoders give the parameter sets only here (csd-0 = SPS, csd-1 = PPS).
                val f = runCatching { c.outputFormat }.getOrNull()
                val csd = annexB(f, "csd-0") + annexB(f, "csd-1")
                if (csd.isNotEmpty()) { lastConfig = csd; session?.video(true, false, 0, csd) }
                continue
            }
            if (i < 0) continue
            try {
                val buf = c.getOutputBuffer(i)
                if (buf != null && info.size > 0) {
                    val b = ByteArray(info.size)
                    buf.position(info.offset)
                    buf.get(b, 0, info.size)
                    val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                    val hasPicture = H264.has(b, 5) || H264.has(b, 1)
                    if (config && !hasPicture) {
                        lastConfig = b
                        session?.video(true, false, info.presentationTimeUs, b)
                    } else {
                        // Some encoders don't mark key frames, or put the parameter sets in front of them.
                        val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 || H264.has(b, 5)
                        if (key) {
                            val inBand = H264.parameterSets(b)
                            if (inBand != null) lastConfig = inBand
                            // Every key frame goes with its parameter sets, so the PC can always start.
                            lastConfig?.let { cfg -> session?.video(true, false, info.presentationTimeUs, cfg) }
                        }
                        outputs.incrementAndGet()
                        session?.video(false, key, info.presentationTimeUs, b)
                    }
                }
                c.releaseOutputBuffer(i, false)
            } catch (e: Exception) {
                break
            }
        }
    }

    private fun annexB(f: MediaFormat?, name: String): ByteArray {
        val bb = runCatching { f?.getByteBuffer(name) }.getOrNull() ?: return ByteArray(0)
        val d = ByteArray(bb.remaining())
        bb.duplicate().get(d)
        if (d.isEmpty()) return d
        val startCode = (d.size > 3 && d[0] == 0.toByte() && d[1] == 0.toByte() && (d[2] == 1.toByte() || (d[2] == 0.toByte() && d[3] == 1.toByte())))
        return if (startCode) d else byteArrayOf(0, 0, 0, 1) + d
    }

    /**
     * Some phones' encoders take the screen but never put out a picture with the fastest settings.
     * If nothing comes within 4 s, start again with plain settings, then also a smaller size.
     */
    private var encoderLevel = 0
    private fun watch(c: MediaCodec) {
        h.postDelayed({
            if (stopped.get() || codec !== c || outputs.get() > 0) return@postDelayed
            if (encoderLevel >= 2) {
                stop("This phone's video encoder isn't sending pictures. Please tell the developer the phone model.")
                return@postDelayed
            }
            encoderLevel++
            val (w, hh) = screen()
            try {
                startVideo(pickSize(w, hh))
                engine.mirror.value = engine.mirror.value?.copy(size = size.toString())
            } catch (e: Exception) {
                stop("This phone's video encoder didn't start: ${e.message}")
            }
        }, 4000)
    }

    private fun requestKey() {
        runCatching { codec?.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }) }
    }

    private fun stopCodec(c: MediaCodec?) {
        c ?: return
        runCatching { c.stop() }
        runCatching { c.release() }
    }

    // ---------------- sound ----------------

    @SuppressLint("MissingPermission")
    private fun buildAudio(): AudioRecord? {
        if (ContextCompat.checkSelfPermission(svc, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return null
        return runCatching {
            val cfg = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val fmt = AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(48_000).setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build()
            val min = AudioRecord.getMinBufferSize(48_000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(maxOf(min, CHUNK * 8)).setAudioPlaybackCaptureConfig(cfg).build()
                .takeIf { it.state == AudioRecord.STATE_INITIALIZED }
        }.getOrNull()
    }

    private fun startAudio(rec: AudioRecord) {
        audio = rec
        audioThread = Thread({
            runCatching { rec.startRecording() }.onFailure { return@Thread }
            val buf = ByteArray(CHUNK)
            while (!stopped.get()) {
                var got = 0
                while (got < CHUNK && !stopped.get()) {
                    val n = rec.read(buf, got, CHUNK - got)
                    if (n <= 0) break
                    got += n
                }
                if (got <= 0) break
                session?.audio(System.nanoTime() / 1000, buf.copyOf(got))
            }
        }, "nearbox-mirror-audio").apply { isDaemon = true; start() }
    }

    private fun stopAudio() {
        val r = audio ?: return
        audio = null
        runCatching { r.stop() }
        audioThread?.join(300)
        runCatching { r.release() }
    }

    // ---------------- keep Wi-Fi fast and the CPU awake ----------------

    @Suppress("DEPRECATION")
    private fun locks(on: Boolean) {
        if (on) {
            val wm = svc.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "nearbox:mirror").apply { setReferenceCounted(false); runCatching { acquire() } }
            wakeLock = svc.getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "nearbox:mirror")
                .apply { setReferenceCounted(false); acquire(4 * 3600_000L) }
        } else {
            wifiLock?.let { if (it.isHeld) it.release() }; wifiLock = null
            wakeLock?.let { if (it.isHeld) it.release() }; wakeLock = null
        }
    }

    companion object {
        /** 20 ms of 48 kHz stereo 16-bit sound. */
        const val CHUNK = 3840
    }
}

/** Small helpers for H.264 in Annex B form (NAL units after 00 00 01 start codes). */
internal object H264 {
    private inline fun each(d: ByteArray, f: (type: Int, start: Int, header: Int) -> Boolean) {
        var i = 0
        while (i + 3 < d.size) {
            if (d[i] == 0.toByte() && d[i + 1] == 0.toByte() && d[i + 2] == 1.toByte()) {
                val start = if (i > 0 && d[i - 1] == 0.toByte()) i - 1 else i
                if (!f(d[i + 3].toInt() and 0x1f, start, i + 3)) return
                i += 3
            } else i++
        }
    }

    /** Whether [d] holds a NAL unit of [type] (5 = key picture, 1 = other picture, 7 = SPS). */
    fun has(d: ByteArray, type: Int): Boolean {
        var found = false
        each(d) { t, _, _ -> if (t == type) { found = true; false } else true }
        return found
    }

    /** The SPS and PPS at the front of a key frame, with their start codes, or null. */
    fun parameterSets(d: ByteArray): ByteArray? {
        var from = -1
        var to = -1
        each(d) { t, start, _ ->
            when {
                t == 7 && from < 0 -> { from = start; true }
                from >= 0 && t != 7 && t != 8 -> { to = start; false }
                else -> true
            }
        }
        if (from < 0 || to <= from) return null
        return d.copyOfRange(from, to)
    }
}

/** Only PCs can show a phone's screen. */
fun Device.canShowScreen() = dev == DevType.PC && receiving
