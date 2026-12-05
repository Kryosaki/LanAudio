package com.lanaudio.receiver

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.BitmapFactory
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.support.v4.media.MediaMetadataCompat
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.lanaudio.AppLogs
import com.lanaudio.R
import com.lanaudio.protocol.LanAudioProtocol
import com.lanaudio.protocol.Opus
import com.lanaudio.protocol.PacketReader
import com.lanaudio.protocol.PacketWriter
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONObject

/**
 * TV side: listens for a phone on [LanAudioProtocol.DEFAULT_PORT], advertises itself over mDNS
 * and plays whatever it receives. A new connection replaces the old one.
 */
class ReceiverService : Service() {

    companion object {
        private const val TAG = "LanAudioReceiver"
        private const val CHANNEL_ID = "receiver"
        private const val NOTIF_ID = 1

        private const val EXTRA_BOOT = "boot"

        fun start(context: Context, fromBoot: Boolean = false) =
            ContextCompat.startForegroundService(
                context, Intent(context, ReceiverService::class.java).putExtra(EXTRA_BOOT, fromBoot)
            )

        fun stop(context: Context) =
            context.stopService(Intent(context, ReceiverService::class.java))

        @Volatile var activePlayer: JitterBufferPlayer? = null
            private set

        @Volatile private var instance: ReceiverService? = null

        /** Forwards a transport command (play/pause, next, previous) to the phone. */
        fun sendCommand(cmd: Int) {
            instance?.sendToPhone(LanAudioProtocol.CODEC_COMMAND, byteArrayOf(cmd.toByte()))
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private lateinit var player: JitterBufferPlayer
    private lateinit var nsd: NsdManager

    @Volatile private var closed = false
    @Volatile private var serverSocket: ServerSocket? = null
    @Volatile private var clientSocket: Socket? = null
    private var acceptThread: Thread? = null
    private val packets = AtomicLong()

    private var registration: NsdManager.RegistrationListener? = null

    private lateinit var audioManager: AudioManager
    // Single thread for everything we send back, so packets never interleave.
    private val reportExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var replyWriter: PacketWriter? = null
    @Volatile private var lastReported = -1
    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", -1)
            if (stream == AudioManager.STREAM_MUSIC) reportVolume()
        }
    }
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    private val statusTicker = object : Runnable {
        override fun run() {
            ReceiverState.update {
                it.copy(
                    bufferedMs = player.bufferedMs(),
                    targetMs = player.targetMs,
                    underruns = player.underruns.get(),
                    drops = player.drops.get(),
                    packets = packets.get(),
                    localIp = localIpv4(),
                    driftPpm = player.driftPpm,
                )
            }
            main.postDelayed(this, 500)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()

        nsd = getSystemService(NsdManager::class.java)
        player = JitterBufferPlayer(ReceiverPrefs.targetMs(this), ReceiverPrefs.autoBuffer(this))
        player.onTargetLearned = { v -> ReceiverPrefs.setTargetMs(applicationContext, v) }
        activePlayer = player
        acquireLocks()
        instance = this
        audioManager = getSystemService(AudioManager::class.java)
        ContextCompat.registerReceiver(
            this, volumeReceiver, IntentFilter("android.media.VOLUME_CHANGED_ACTION"),
            ContextCompat.RECEIVER_EXPORTED,
        )

        ReceiverState.update {
            ReceiverState.Status(localIp = localIpv4(), targetMs = player.targetMs)
        }
        acceptThread = Thread({ acceptLoop() }, "lanaudio-accept").apply { start() }
        main.post(statusTicker)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground(fromBoot = intent?.getBooleanExtra(EXTRA_BOOT, false) == true)
        return START_STICKY
    }

    override fun onDestroy() {
        instance = null
        releaseMediaSession()
        runCatching { unregisterReceiver(volumeReceiver) }
        reportExecutor.shutdownNow()
        closed = true
        main.removeCallbacks(statusTicker)
        runCatching { serverSocket?.close() }
        runCatching { clientSocket?.close() }
        acceptThread?.interrupt()
        registration?.let { runCatching { nsd.unregisterService(it) } }
        registration = null
        player.release()
        activePlayer = null
        releaseLocks()
        ReceiverState.update { it.copy(listening = false, client = null) }
        super.onDestroy()
    }

    private fun acceptLoop() {
        val ss = try {
            ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(LanAudioProtocol.DEFAULT_PORT))
            }
        } catch (e: IOException) {
            Log.e(TAG, "Cannot listen on ${LanAudioProtocol.DEFAULT_PORT}", e)
            ReceiverState.update { it.copy(error = "Port ${LanAudioProtocol.DEFAULT_PORT} busy: ${e.message}") }
            return
        }
        serverSocket = ss
        main.post { registerNsd(ss.localPort) }
        ReceiverState.update { it.copy(listening = true, port = ss.localPort, error = null) }
        Log.i(TAG, "Listening on ${ss.localPort}")

        while (!closed) {
            val s = try {
                ss.accept()
            } catch (e: IOException) {
                if (closed) break
                Log.w(TAG, "accept failed", e)
                continue
            }
            // The current phone keeps the TV until the new one has proved it's paired.
            Thread({ handleClient(s) }, "lanaudio-client").start()
        }
    }

    private fun handleClient(s: Socket) {
        val peer = s.inetAddress?.hostAddress ?: "?"
        Log.i(TAG, "Sender connected: $peer")
        var authorized = false
        var phoneId = ""
        var code: String? = null
        var wrongCodes = 0
        var decoder: Opus.Decoder? = null
        try {
            s.tcpNoDelay = true
            s.receiveBufferSize = 64 * 1024
            s.soTimeout = 10_000 // the phone sends silence when idle, so 10 s of nothing = dead
            val reader = PacketReader(DataInputStream(BufferedInputStream(s.getInputStream(), 16 * 1024)))
            val writer = PacketWriter(BufferedOutputStream(s.getOutputStream(), 1024))
            fun reply(codec: Int, json: JSONObject) {
                val bytes = json.toString().toByteArray(Charsets.UTF_8)
                runCatching { reportExecutor.execute { runCatching { writer.writeControl(codec, bytes) } } }
            }
            fun takeOver() {
                authorized = true
                clientSocket?.let { runCatching { it.close() } }
                clientSocket = s
                replyWriter = writer
                lastReported = -1
                if (pairingSocket === s) clearPairing()
                ReceiverState.update { it.copy(client = peer) }
                reportVolume()
                main.post { createMediaSession() }
            }
            fun newCode(name: String) {
                code = String.format(Locale.US, "%04d", random.nextInt(10_000))
                pairingSocket = s
                ReceiverState.update { it.copy(pairingCode = code, pairingPhone = name) }
            }

            var lastFormat = -1L
            var meterPeak = 0
            var meterPackets = 0
            while (!closed && (!authorized || clientSocket === s)) {
                val h = reader.readHeader()
                val buf = ByteArray(h.payloadLength)
                reader.readPayload(buf, h.payloadLength)

                if (!authorized) {
                    // Until the phone is paired, ignore everything except hello and the code.
                    val json = runCatching { JSONObject(String(buf, Charsets.UTF_8)) }.getOrNull()
                    when (h.codec) {
                        LanAudioProtocol.CODEC_HELLO -> {
                            onHello(buf)
                            phoneId = json?.optString("id").orEmpty()
                            val known = phoneId.isNotEmpty() && phoneId in ReceiverPrefs.pairedPhones(this)
                            reply(LanAudioProtocol.CODEC_HELLO, helloJson().put("paired", known))
                            if (known) takeOver() else newCode(json?.optString("name").orEmpty())
                        }
                        LanAudioProtocol.CODEC_PAIR -> {
                            val ok = code != null && phoneId.isNotEmpty() && json?.optString("code") == code
                            reply(LanAudioProtocol.CODEC_PAIR, JSONObject().put("ok", ok))
                            if (ok) {
                                ReceiverPrefs.addPairedPhone(this, phoneId)
                                takeOver()
                            } else {
                                Thread.sleep(1000) // slow down guessing
                                if (++wrongCodes >= 3) {
                                    wrongCodes = 0
                                    newCode(ReceiverState.status.value.pairingPhone.orEmpty())
                                }
                            }
                        }
                    }
                    continue
                }

                val compressed = h.codec == LanAudioProtocol.CODEC_OPUS
                when (h.codec) {
                    LanAudioProtocol.CODEC_PCM16, LanAudioProtocol.CODEC_OPUS -> Unit
                    LanAudioProtocol.CODEC_LOGS -> { sendLogs(); continue }
                    LanAudioProtocol.CODEC_STYLE -> { onStyle(buf); continue }
                    LanAudioProtocol.CODEC_META -> { onMeta(buf); continue }
                    LanAudioProtocol.CODEC_ART -> { onArt(buf); continue }
                    LanAudioProtocol.CODEC_VOLUME -> { onVolume(buf); continue }
                    LanAudioProtocol.CODEC_HELLO -> continue
                    else -> continue // unknown type, newer sender
                }

                val format = (h.sampleRate.toLong() shl 9) or (h.channels.toLong() shl 1) or
                    (if (compressed) 1L else 0L)
                if (format != lastFormat) {
                    player.configure(h.sampleRate, h.channels)
                    lastFormat = format
                    decoder?.release()
                    decoder = if (compressed) Opus.Decoder(h.channels) else null
                    ReceiverState.update {
                        it.copy(sampleRate = h.sampleRate, channels = h.channels, compressed = compressed)
                    }
                }

                fun play(pcm: ByteArray) {
                    player.enqueue(pcm)
                    packets.incrementAndGet()
                    val peak = peakOf(pcm)
                    if (peak > meterPeak) meterPeak = peak
                    if (++meterPackets >= 10) {
                        val level = toMeterLevel(meterPeak)
                        ReceiverState.update { it.copy(level = level) }
                        meterPeak = 0
                        meterPackets = 0
                    }
                }
                val dec = decoder
                if (dec != null) dec.decode(buf) { play(it) } else play(buf)
            }
        } catch (e: IOException) {
            Log.i(TAG, "Sender $peer disconnected: ${e.message}")
        } catch (e: Exception) {
            // e.g. the Opus decoder failing; drop this connection and let the phone reconnect
            Log.w(TAG, "Dropping $peer", e)
        } finally {
            runCatching { s.close() }
            decoder?.let { runCatching { it.release() } }
            if (pairingSocket === s) clearPairing()
            if (clientSocket === s) {
                clientSocket = null
                replyWriter = null
                main.post { releaseMediaSession() }
                ReceiverState.update { it.copy(versionNote = null) }
                player.flush()
                ReceiverState.update {
                    it.copy(client = null, level = 0f, title = "", artist = "", source = "", art = null)
                }
            }
        }
    }

    private fun onMeta(json: ByteArray) {
        val o = runCatching { JSONObject(String(json, Charsets.UTF_8)) }.getOrNull() ?: return
        ReceiverState.update {
            it.copy(
                title = o.optString("title"),
                artist = o.optString("artist"),
                source = o.optString("source"),
                playing = o.optBoolean("playing"),
                durationMs = o.optLong("duration"),
                positionMs = o.optLong("position"),
                positionAt = android.os.SystemClock.elapsedRealtime(),
                speed = o.optDouble("speed", 1.0).toFloat(),
            )
        }
        main.post { updateSessionMetadata() }
    }

    /** Sets the TV's media volume, or our own gain if the TV's volume is fixed (soundbar etc). */
    private fun onVolume(payload: ByteArray) {
        if (payload.isEmpty()) return
        val v = (payload[0].toInt() and 0xFF).coerceIn(0, 100)
        if (audioManager.isVolumeFixed) {
            player.setVolume(v)
        } else {
            player.setVolume(100)
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            val index = (v * max + 50) / 100
            runCatching { audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, index, 0) }
                .onFailure { Log.w(TAG, "setStreamVolume refused; using playback gain", it); player.setVolume(v) }
        }
        ReceiverState.update {
            it.copy(volume = v, volumeChangedAt = android.os.SystemClock.elapsedRealtime())
        }
    }

    private fun onArt(jpeg: ByteArray) {
        val bmp = if (jpeg.isEmpty()) null else BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size)
        ReceiverState.update { it.copy(art = bmp) }
        main.post { updateSessionMetadata() }
    }

    private val opusDecoding by lazy { runCatching { Opus.canDecode() }.getOrDefault(false) }

    private fun helloJson(): JSONObject = JSONObject()
        .put("level", LanAudioProtocol.FEATURE_LEVEL)
        .put("opus", opusDecoding)
        .put("logs", true)
        .put("version", runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull())

    private fun onStyle(json: ByteArray) {
        val obj = runCatching { JSONObject(String(json, Charsets.UTF_8)) }.getOrNull() ?: return
        if (!obj.has("accent")) return
        val accent = obj.optInt("accent") or 0xFF000000.toInt()
        if (accent == ReceiverPrefs.accent(this)) return
        ReceiverPrefs.setAccent(this, accent)
        ReceiverState.update { it.copy(styleVersion = it.styleVersion + 1) }
    }

    /** Our own log, for the phone's "Share logs". */
    private fun sendLogs() {
        Thread({
            val text = AppLogs.read("TV (${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE})")
            sendToPhone(LanAudioProtocol.CODEC_LOGS, text.toByteArray(Charsets.UTF_8))
        }, "lanaudio-logs").start()
    }

    private val random = SecureRandom()
    @Volatile private var pairingSocket: Socket? = null

    private fun clearPairing() {
        pairingSocket = null
        ReceiverState.update { it.copy(pairingCode = null, pairingPhone = null) }
    }

    private fun onHello(json: ByteArray) {
        val level = runCatching { JSONObject(String(json, Charsets.UTF_8)).optInt("level", 0) }.getOrDefault(0)
        val note = when {
            level < LanAudioProtocol.FEATURE_LEVEL -> "Update LAN Audio on your phone"
            level > LanAudioProtocol.FEATURE_LEVEL -> "Update LAN Audio on this TV"
            else -> null
        }
        ReceiverState.update { it.copy(versionNote = note) }
    }

    private fun sendToPhone(codec: Int, payload: ByteArray) {
        runCatching {
            reportExecutor.execute {
                val w = replyWriter ?: return@execute
                runCatching { w.writeControl(codec, payload) }
            }
        }
    }

    // Media session so remote media keys reach us even when the app isn't in front.
    private var mediaSession: MediaSessionCompat? = null

    private fun createMediaSession() {
        if (mediaSession != null || closed) return
        mediaSession = MediaSessionCompat(this, "LanAudioReceiver").apply {
            setCallback(object : MediaSessionCompat.Callback() {
                override fun onPlay() = ReceiverService.sendCommand(LanAudioProtocol.CMD_PLAY_PAUSE)
                override fun onPause() = ReceiverService.sendCommand(LanAudioProtocol.CMD_PLAY_PAUSE)
                override fun onSkipToNext() = ReceiverService.sendCommand(LanAudioProtocol.CMD_NEXT)
                override fun onSkipToPrevious() = ReceiverService.sendCommand(LanAudioProtocol.CMD_PREVIOUS)
            })
            setPlaybackState(
                PlaybackStateCompat.Builder()
                    .setActions(
                        PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                            PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                            PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
                    )
                    .setState(PlaybackStateCompat.STATE_PLAYING, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1f)
                    .build()
            )
            isActive = true
        }
        updateSessionMetadata()
    }

    private fun updateSessionMetadata() {
        val session = mediaSession ?: return
        val st = ReceiverState.status.value
        session.setMetadata(
            MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, st.title.ifBlank { "LAN Audio" })
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, st.artist.ifBlank { st.source })
                .apply { st.art?.let { putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, it) } }
                .build()
        )
    }

    private fun releaseMediaSession() {
        mediaSession?.let { it.isActive = false; it.release() }
        mediaSession = null
    }

    private fun currentVolumePercent(): Int {
        if (audioManager.isVolumeFixed) return player.volumePercent
        val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return (audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 + max / 2) / max
    }


    private fun reportVolume() {
        runCatching {
            reportExecutor.execute {
                val w = replyWriter ?: return@execute
                val v = currentVolumePercent()
                if (v == lastReported) return@execute
                lastReported = v
                ReceiverState.update { it.copy(volume = v) }
                runCatching { w.writeControl(LanAudioProtocol.CODEC_VOLUME, byteArrayOf(v.toByte())) }
            }
        }
    }

    private fun peakOf(buf: ByteArray): Int {
        var peak = 0
        var i = 0
        while (i + 1 < buf.size) {
            val sample = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
            val a = if (sample < 0) -sample else sample
            if (a > peak) peak = a
            i += 2
        }
        return peak
    }

    private fun toMeterLevel(peak: Int): Float {
        if (peak <= 0) return 0f
        val db = 20.0 * kotlin.math.log10(peak / 32768.0)
        return ((db + 50.0) / 50.0).toFloat().coerceIn(0f, 1f)
    }

    private fun registerNsd(port: Int) {
        if (closed || registration != null) return
        val info = NsdServiceInfo().apply {
            serviceName = "LAN Audio – ${Build.MODEL}"
            serviceType = LanAudioProtocol.SERVICE_TYPE
            setPort(port)
        }
        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                Log.i(TAG, "mDNS registered as '${info.serviceName}'")
            }
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.w(TAG, "mDNS registration failed: $errorCode")
                main.post { registration = null }
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) = Unit
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) = Unit
        }
        registration = listener
        runCatching { nsd.registerService(info, NsdManager.PROTOCOL_DNS_SD, listener) }
            .onFailure { Log.w(TAG, "registerService threw", it); registration = null }
    }

    private fun localIpv4(): String? = runCatching {
        val cm = getSystemService(ConnectivityManager::class.java)
        cm.getLinkProperties(cm.activeNetwork)?.linkAddresses
            ?.map { it.address }
            ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
            ?.hostAddress
    }.getOrNull()

    // Android 15 doesn't allow mediaPlayback FGS from BOOT_COMPLETED, so boot starts use
    // connectedDevice and get upgraded once the app is opened.
    private var foregroundStarted = false

    private fun startInForeground(fromBoot: Boolean) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Receiver", NotificationManager.IMPORTANCE_LOW)
        )
        val n: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_stream)
            .setContentTitle("LAN Audio Receiver")
            .setContentText("Listening for the phone on port ${LanAudioProtocol.DEFAULT_PORT}")
            .setOngoing(true)
            .setSilent(true)
            .build()
        val type = when {
            Build.VERSION.SDK_INT < 29 -> 0
            fromBoot && !foregroundStarted -> ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
            else -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK or
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, n, type)
            foregroundStarted = true
        } catch (e: Exception) {
            Log.w(TAG, "startForeground($type) refused", e)
            if (!foregroundStarted) stopSelf()
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireLocks() {
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LanAudio:receiver")
            .apply { setReferenceCounted(false); acquire() }

        val wm = applicationContext.getSystemService(WifiManager::class.java)
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
        else WifiManager.WIFI_MODE_FULL_HIGH_PERF
        wifiLock = runCatching {
            wm.createWifiLock(mode, "LanAudio:receiverWifi").apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
        // Some Wi-Fi drivers drop multicast in power save, which breaks mDNS.
        multicastLock = runCatching {
            wm.createMulticastLock("LanAudio:mdns").apply { setReferenceCounted(false); acquire() }
        }.getOrNull()
    }

    private fun releaseLocks() {
        multicastLock?.let { runCatching { if (it.isHeld) it.release() } }
        wifiLock?.let { runCatching { if (it.isHeld) it.release() } }
        wakeLock?.let { runCatching { if (it.isHeld) it.release() } }
        multicastLock = null
        wifiLock = null
        wakeLock = null
    }
}
