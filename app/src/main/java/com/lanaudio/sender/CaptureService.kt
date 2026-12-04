package com.lanaudio.sender

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.IntentFilter
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.wifi.WifiManager
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import com.lanaudio.protocol.LanAudioProtocol
import com.lanaudio.R
import com.lanaudio.protocol.PacketReader
import com.lanaudio.protocol.PacketWriter
import java.io.BufferedInputStream
import java.io.DataInputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min

/**
 * Foreground service (type = mediaProjection) that:
 *  1. turns a MediaProjection grant into an audio-only AudioPlaybackCapture AudioRecord,
 *  2. reads 10 ms PCM chunks on a high-priority thread,
 *  3. ships them to the TV over TCP on a second thread (bounded queue between the two,
 *     dropping the oldest audio if the network stalls so latency never builds up).
 *
 * Lock-screen survival:
 *  - No VirtualDisplay is ever created. Android 15 QPR1+ stops MediaProjection sessions on
 *    keyguard lock, but only sessions that own a virtual display — an audio-only session keeps
 *    running. (If your One UI build behaves differently, the onStop() callback below fires and
 *    you get a notification explaining it.)
 *  - PARTIAL_WAKE_LOCK keeps the CPU running; Wi-Fi locks keep the radio out of power-save.
 */
class CaptureService : Service() {

    companion object {
        private const val TAG = "LanAudioSender"

        const val ACTION_START = "com.lanaudio.sender.action.START"
        const val ACTION_STOP = "com.lanaudio.sender.action.STOP"
        const val ACTION_PLAY_PAUSE = "com.lanaudio.sender.action.PLAY_PAUSE"
        const val ACTION_NEXT = "com.lanaudio.sender.action.NEXT"
        const val ACTION_PREV = "com.lanaudio.sender.action.PREV"
        const val ACTION_SET_VOLUME = "com.lanaudio.sender.action.SET_VOLUME"
        const val ACTION_SLEEP = "com.lanaudio.sender.action.SLEEP"
        /** Percent for [ACTION_SET_VOLUME]; minutes for [ACTION_SLEEP] (0 = off, −1 = end of song). */
        const val EXTRA_VALUE = "value"

        private const val EXTRA_RESULT_CODE = "resultCode"
        private const val EXTRA_RESULT_DATA = "resultData"
        private const val EXTRA_HOST = "host"
        private const val EXTRA_PORT = "port"
        private const val EXTRA_MUTE = "mute"

        private const val CHANNEL_STREAM = "stream"
        private const val CHANNEL_ALERTS = "alerts"
        private const val NOTIF_STREAM = 1
        private const val NOTIF_ALERT = 2

        /** 50 × 10 ms = at most 0.5 s of audio held while (re)connecting. */
        private const val QUEUE_CAPACITY = 50
        /** How long "media playing but capture is all zeros" must last before we warn. */
        private const val SILENCE_ALERT_MS = 4_000L
        /** Long-standing (hidden but universally sent) broadcast for stream volume changes. */
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"

        fun startIntent(
            context: Context, resultCode: Int, resultData: Intent,
            host: String, port: Int, muteLocal: Boolean,
        ): Intent = Intent(context, CaptureService::class.java)
            .setAction(ACTION_START)
            .putExtra(EXTRA_RESULT_CODE, resultCode)
            .putExtra(EXTRA_RESULT_DATA, resultData)
            .putExtra(EXTRA_HOST, host)
            .putExtra(EXTRA_PORT, port)
            .putExtra(EXTRA_MUTE, muteLocal)

        fun valueIntent(context: Context, action: String, value: Int): Intent =
            commandIntent(context, action).putExtra(EXTRA_VALUE, value)

        fun commandIntent(context: Context, action: String): Intent =
            Intent(context, CaptureService::class.java).setAction(action)
    }

    private class Chunk(val data: ByteArray, val length: Int, val timestampNanos: Long)

    private val running = AtomicBoolean(false)
    private val queue = ArrayBlockingQueue<Chunk>(QUEUE_CAPACITY)
    private val dropped = AtomicLong()
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var audioManager: AudioManager
    private lateinit var notificationManager: NotificationManager

    private var projection: MediaProjection? = null
    private var record: AudioRecord? = null
    private var captureThread: Thread? = null
    private var senderThread: Thread? = null
    @Volatile private var socket: Socket? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private val wifiLocks = mutableListOf<WifiManager.WifiLock>()
    /** Media volume before we silenced the phone; −1 when we haven't touched it. */
    private var savedVolume = -1

    @Volatile private var host = ""

    // --- now playing → TV ----------------------------------------------------------------
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var trackJob: Job? = null
    private var trackerAcquired = false
    @Volatile private var metaJson: ByteArray = ByteArray(0)
    @Volatile private var artJpeg: ByteArray = ByteArray(0)
    private val metaDirty = AtomicBoolean(true)
    private val artDirty = AtomicBoolean(true)
    private var lastArt: Bitmap? = null
    private var lastTitle: String? = null
    private var lastPlaying: Boolean? = null

    // --- TV volume, sleep timer, auto-stop ---------------------------------------------------
    @Volatile private var tvVolume = 100
    private val volumeDirty = AtomicBoolean(true)
    private var volumeSession: TvVolumeSession? = null
    private var pausedSince = 0L
    private val bringVolumeToFront = Runnable { volumeSession?.bringToFront() }
    private val ticker = object : Runnable {
        override fun run() {
            if (!running.get()) return
            checkTimers()
            mainHandler.postDelayed(this, 1_000)
        }
    }
    @Volatile private var port = LanAudioProtocol.DEFAULT_PORT

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.w(TAG, "MediaProjection stopped by the system")
            val wasRunning = running.get()
            shutdown()
            if (wasRunning) {
                SenderState.update { it.copy(message = "Capture was ended by Android", error = true) }
                showAlert(
                    "Audio capture stopped by Android",
                    "The system ended the capture session (status-bar stop button, another app " +
                        "started screen sharing, or a screen-lock policy on this One UI build). " +
                        "Open LAN Audio Sender and tap Start again."
                )
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        audioManager = getSystemService(AudioManager::class.java)
        notificationManager = getSystemService(NotificationManager::class.java)
        createChannels()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> handleStart(intent)
            ACTION_STOP -> shutdown()
            // Notification transport controls are forwarded to whichever app owns the active
            // media session (Limusic) — they control the player, not our stream.
            ACTION_PLAY_PAUSE -> NowPlayingTracker.playPause()
            ACTION_NEXT -> NowPlayingTracker.next()
            ACTION_PREV -> NowPlayingTracker.previous()
            ACTION_SET_VOLUME -> setTvVolume(intent.getIntExtra(EXTRA_VALUE, 100), fromSlider = true)
            ACTION_SLEEP -> setSleep(intent.getIntExtra(EXTRA_VALUE, 0))
            // Restarted by the system with no intent: a MediaProjection grant can't be restored.
            else -> if (!running.get()) shutdown()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopStreaming()
        scope.cancel()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ start / stop

    private fun handleStart(intent: Intent) {
        if (running.get()) stopStreaming() // restarting with a fresh grant

        host = intent.getStringExtra(EXTRA_HOST).orEmpty()
        port = intent.getIntExtra(EXTRA_PORT, LanAudioProtocol.DEFAULT_PORT)
        val mute = intent.getBooleanExtra(EXTRA_MUTE, false)

        // Must be in the foreground (with type mediaProjection) BEFORE getMediaProjection().
        try {
            ServiceCompat.startForeground(
                this, NOTIF_STREAM, buildNotification("Connecting to $host:$port…"),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
            fail("Could not start foreground service: ${e.message}")
            return
        }

        val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
        val data = IntentCompat.getParcelableExtra(intent, EXTRA_RESULT_DATA, Intent::class.java)
        if (data == null || resultCode != Activity.RESULT_OK) {
            fail("No screen-capture permission. Tap Start again.")
            return
        }

        val mpm = getSystemService(MediaProjectionManager::class.java)
        val mp = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (e: Exception) {
            Log.e(TAG, "getMediaProjection failed", e)
            null
        }
        if (mp == null) {
            fail("Android rejected the capture grant (grants are single-use). Tap Start again.")
            return
        }
        // Android 14+ requires a registered callback before the projection is used.
        mp.registerCallback(projectionCallback, mainHandler)
        projection = mp

        startStreaming(mp, mute)
    }

    @SuppressLint("MissingPermission") // checked explicitly below
    private fun startStreaming(mp: MediaProjection, muteLocal: Boolean) {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            fail("RECORD_AUDIO permission missing.")
            return
        }

        // Audio-only capture: deliberately NO createVirtualDisplay() anywhere in this app.
        val config = AudioPlaybackCaptureConfiguration.Builder(mp)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)   // Limusic / ExoPlayer music
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN) // players that forget to set a usage
            .excludeUid(applicationInfo.uid)                 // never capture ourselves
            .build()

        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(LanAudioProtocol.SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()

        val minBuf = AudioRecord.getMinBufferSize(
            LanAudioProtocol.SAMPLE_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT
        )
        val rec = try {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(max(minBuf, LanAudioProtocol.CHUNK_BYTES * 4))
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "AudioRecord build failed", e)
            fail("Could not create the capture recorder: ${e.message}")
            return
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            fail("Capture recorder failed to initialise.")
            return
        }
        record = rec

        acquireLocks()
        if (muteLocal) muteLocalOutput()

        queue.clear()
        dropped.set(0)
        running.set(true)
        SenderState.update {
            SenderState.Status(running = true, target = "$host:$port", message = "Connecting…")
        }

        NowPlayingTracker.acquire(this)
        trackerAcquired = true
        trackJob = scope.launch {
            launch { NowPlayingTracker.track.collect { onTrackChanged(it) } }
            launch {
                SenderState.status.collect {
                    StreamTileService.refresh(this@CaptureService)
                    WidgetUpdater.update(this@CaptureService)
                }
            }
        }

        tvVolume = SenderPrefs.tvVolume(this)
        volumeDirty.set(false) // the TV reports its real volume when we connect
        if (SenderPrefs.volumeKeysToTv(this)) {
            volumeSession = runCatching {
                TvVolumeSession(this, tvVolume) { v -> setTvVolume(v, fromSlider = false) }
            }.onFailure { Log.w(TAG, "Remote volume session unavailable", it) }.getOrNull()
        }
        pausedSince = 0L
        mainHandler.post(ticker)

        // Optional Wake-on-LAN, in case the TV is in standby.
        SenderPrefs.tvMac(this).takeIf { WakeOnLan.isValidMac(it) }?.let { WakeOnLan.send(it, host) }

        captureThread = Thread({ captureLoop(rec) }, "lanaudio-capture").apply { start() }
        senderThread = Thread({ senderLoop() }, "lanaudio-sender").apply { start() }
    }

    /** Stops capture + networking and releases everything. Safe to call repeatedly. */
    private fun stopStreaming() {
        val wasRunning = running.getAndSet(false)

        runCatching { socket?.close() }          // unblocks a write() stuck on the network
        captureThread?.let { it.interrupt(); runCatching { it.join(1_000) } }
        senderThread?.let { it.interrupt(); runCatching { it.join(1_000) } }
        captureThread = null
        senderThread = null

        record?.let { r ->
            runCatching { r.stop() }
            r.release()
        }
        record = null

        projection?.let { p ->
            p.unregisterCallback(projectionCallback)
            runCatching { p.stop() }
        }
        projection = null

        queue.clear()
        trackJob?.cancel()
        trackJob = null
        mainHandler.removeCallbacks(ticker)
        mainHandler.removeCallbacks(helloTimeout)
        stopRediscovery.run()
        mainHandler.removeCallbacks(bringVolumeToFront)
        volumeSession?.release()
        volumeSession = null
        lastPlaying = null
        if (trackerAcquired) {
            NowPlayingTracker.release()
            trackerAcquired = false
        }
        restoreLocalOutput()
        releaseLocks()

        SenderState.update {
            it.copy(
                running = false, connected = false, captureBlocked = false, level = 0f,
                sleepAt = 0L, sleepEndOfSong = false, versionNote = null,
                message = if (wasRunning) "Stopped" else it.message,
            )
        }
        StreamTileService.refresh(this)
        WidgetUpdater.update(this)
    }

    private fun shutdown() {
        stopStreaming()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun fail(message: String) {
        Log.e(TAG, message)
        shutdown()
        SenderState.update { it.copy(running = false, connected = false, message = message, error = true) }
        showAlert("LAN Audio problem", message)
    }

    // ------------------------------------------------------------------ worker threads

    private fun captureLoop(rec: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        try {
            rec.startRecording()
        } catch (e: IllegalStateException) {
            Log.e(TAG, "startRecording failed", e)
            mainHandler.post { fail("Audio capture could not start: ${e.message}") }
            return
        }

        val bytesPerMs = LanAudioProtocol.SAMPLE_RATE * LanAudioProtocol.BYTES_PER_FRAME / 1000
        var silentMs = 0L
        var warned = false
        var meterPeak = 0
        var meterChunks = 0

        while (running.get()) {
            val buf = ByteArray(LanAudioProtocol.CHUNK_BYTES)
            val n = rec.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
            if (n < 0) {
                Log.e(TAG, "AudioRecord.read error $n")
                if (n == AudioRecord.ERROR_DEAD_OBJECT || n == AudioRecord.ERROR_INVALID_OPERATION) break
                continue
            }
            if (n == 0) continue
            val ts = SystemClock.elapsedRealtimeNanos()

            // --- Capture-blocked detection -------------------------------------------------
            // AudioPlaybackCapture delivers exact zeros (not just quiet audio) for apps that opt
            // out. Exact zeros while AudioManager reports active music = blocked or muted capture.
            val peak = peakOf(buf, n)

            // --- Level meter: publish the loudest sample of the last ~100 ms ----------------
            if (peak > meterPeak) meterPeak = peak
            if (++meterChunks >= 10) {
                val level = toMeterLevel(meterPeak)
                SenderState.update { it.copy(level = level) }
                meterPeak = 0
                meterChunks = 0
            }

            if (peak == 0) {
                silentMs += n / bytesPerMs
                if (!warned && silentMs >= SILENCE_ALERT_MS && audioManager.isMusicActive) {
                    warned = true
                    onCaptureBlocked()
                }
            } else {
                silentMs = 0
                if (warned) {
                    warned = false
                    onCaptureRecovered()
                }
            }

            // --- Hand off to the network thread; drop the oldest chunk if the queue is full --
            val chunk = Chunk(buf, n, ts)
            if (!queue.offer(chunk)) {
                queue.poll()
                queue.offer(chunk)
                dropped.incrementAndGet()
            }
        }
    }

    private fun senderLoop() {
        var backoffMs = 500L
        var failures = 0
        var sequence = 0
        var sent = 0L

        while (running.get()) {
            val s = Socket()
            try {
                SenderState.update { it.copy(connected = false, message = "Connecting to $host:$port…") }
                s.tcpNoDelay = true
                s.sendBufferSize = 64 * 1024
                runCatching { s.trafficClass = 0xB8 } // DSCP EF → Wi-Fi WMM voice/video queue on most routers
                s.connect(InetSocketAddress(host, port), 3_000)
                socket = s
                backoffMs = 500L
                failures = 0
                queue.clear() // don't flush stale audio after a reconnect
                metaDirty.set(true)
                artDirty.set(true)

                val writer = PacketWriter(BufferedOutputStream(s.getOutputStream(), 8 * 1024))
                // Version handshake: the TV answers with its own hello. No answer = an old TV app.
                helloReceived = false
                writer.writeControl(LanAudioProtocol.CODEC_HELLO, helloJson())
                mainHandler.removeCallbacks(helloTimeout)
                mainHandler.postDelayed(helloTimeout, 4_000)
                startReplyReader(s)
                SenderState.update {
                    it.copy(connected = true, message = "Streaming 48 kHz / 16-bit stereo PCM")
                }
                updateNotification("Streaming to $host:$port")

                var lastStatus = 0L
                while (running.get()) {
                    if (metaDirty.getAndSet(false)) writer.writeControl(LanAudioProtocol.CODEC_META, metaJson)
                    if (artDirty.getAndSet(false)) writer.writeControl(LanAudioProtocol.CODEC_ART, artJpeg)
                    if (volumeDirty.getAndSet(false)) {
                        writer.writeControl(LanAudioProtocol.CODEC_VOLUME, byteArrayOf(tvVolume.toByte()))
                    }
                    val c = queue.poll(250, TimeUnit.MILLISECONDS) ?: continue
                    writer.write(c.data, c.length, sequence++, c.timestampNanos)
                    sent++
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastStatus >= 1_000) {
                        lastStatus = now
                        SenderState.update { it.copy(packetsSent = sent, dropped = dropped.get()) }
                    }
                }
            } catch (e: IOException) {
                if (!running.get()) break
                Log.w(TAG, "Connection error: ${e.message}")
                SenderState.update {
                    it.copy(connected = false, message = "TV not reachable (${e.message}) – retrying…")
                }
                updateNotification("Reconnecting to $host:$port…")
                // The TV may have a new address (e.g. it moved from Wi-Fi to Ethernet): after two
                // failed attempts, look it up again by name on the network.
                if (++failures == 2) mainHandler.post { rediscoverTv() }
                try {
                    Thread.sleep(backoffMs)
                } catch (ie: InterruptedException) {
                    break
                }
                backoffMs = min(backoffMs * 2, 5_000L)
            } catch (ie: InterruptedException) {
                break
            } finally {
                runCatching { s.close() }
                if (socket === s) socket = null
            }
        }
    }

    /** Largest absolute 16-bit sample in the buffer (0 means exact digital silence). */
    private fun peakOf(buf: ByteArray, len: Int): Int {
        var peak = 0
        var i = 0
        while (i + 1 < len) {
            val sample = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xFF)).toShort().toInt()
            val a = if (sample < 0) -sample else sample
            if (a > peak) peak = a
            i += 2
        }
        return peak
    }

    /** Peak sample → 0..1 on a log scale with a −50 dBFS floor. */
    private fun toMeterLevel(peak: Int): Float {
        if (peak <= 0) return 0f
        val db = 20.0 * log10(peak / 32768.0)
        return ((db + 50.0) / 50.0).toFloat().coerceIn(0f, 1f)
    }

    private fun onCaptureBlocked() {
        Log.w(TAG, "Media is playing but captured audio is pure digital silence")
        SenderState.update { it.copy(captureBlocked = true) }
        showAlert(
            "Playing app may block capture",
            "Music is playing on the phone but the captured stream is pure silence. Either the " +
                "playing app disallows capture (allowAudioPlaybackCapture=false or " +
                "ALLOW_CAPTURE_BY_NONE). See the README's ADB check."
        )
    }

    private fun onCaptureRecovered() {
        SenderState.update { it.copy(captureBlocked = false) }
        notificationManager.cancel(NOTIF_ALERT)
    }

    // ------------------------------------------------------------------ power / audio helpers

    @SuppressLint("WakelockTimeout") // intentionally held for the whole streaming session
    private fun acquireLocks() {
        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LanAudio:stream").apply {
            setReferenceCounted(false)
            acquire()
        }

        val wm = applicationContext.getSystemService(WifiManager::class.java)
        // LOW_LATENCY is honoured while the screen is on; HIGH_PERF is deprecated on API 34+
        // but still honoured by many OEM builds while the screen is off. Holding both is harmless.
        @Suppress("DEPRECATION")
        val modes = listOf(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, WifiManager.WIFI_MODE_FULL_HIGH_PERF)
        for (mode in modes) {
            runCatching {
                wm.createWifiLock(mode, "LanAudio:wifi$mode").apply {
                    setReferenceCounted(false)
                    acquire()
                }
            }.onSuccess { wifiLocks += it }
                .onFailure { Log.w(TAG, "Wi-Fi lock mode $mode unavailable", it) }
        }
    }

    private fun releaseLocks() {
        wifiLocks.forEach { runCatching { if (it.isHeld) it.release() } }
        wifiLocks.clear()
        wakeLock?.let { runCatching { if (it.isHeld) it.release() } }
        wakeLock = null
    }

    /**
     * Keeps the phone's media volume at 0 while streaming. Playback capture on this phone taps
     * the mix before stream volume (verified: TV level is unchanged at phone volume 0), so the TV
     * keeps full-level audio. If the volume keys raise it, we put it straight back to 0.
     * The user's previous volume is restored when streaming stops.
     */
    private fun muteLocalOutput() {
        if (savedVolume >= 0) return
        savedVolume = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC)
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        ContextCompat.registerReceiver(
            this, volumeReceiver, IntentFilter(VOLUME_CHANGED_ACTION), ContextCompat.RECEIVER_EXPORTED
        )
    }

    private fun restoreLocalOutput() {
        if (savedVolume < 0) return
        runCatching { unregisterReceiver(volumeReceiver) }
        audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, savedVolume, 0)
        savedVolume = -1
    }

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (savedVolume >= 0 && audioManager.getStreamVolume(AudioManager.STREAM_MUSIC) > 0) {
                audioManager.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
            }
        }
    }

    /** Re-encodes now-playing info for the TV when the track (or its artwork) changes. */
    private fun onTrackChanged(t: NowPlayingTracker.Track) {
        val json = JSONObject()
            .put("title", t.title ?: "")
            .put("artist", t.artist ?: "")
            .put("album", t.album ?: "")
            .put("playing", t.playing)
            .put("source", deviceName())
            .put("duration", t.durationMs)
            .put("position", t.positionNow())
            .put("speed", t.speed.toDouble())
            .toString().toByteArray(Charsets.UTF_8)
        if (!json.contentEquals(metaJson)) {
            metaJson = json
            metaDirty.set(true)
        }
        if (t.art !== lastArt) {
            lastArt = t.art
            artJpeg = t.art?.let { encodeArt(it) } ?: ByteArray(0)
            artDirty.set(true)
        }
        val titleChanged = t.title != lastTitle
        if (titleChanged) {
            lastTitle = t.title
            updateNotification(t.title?.let { "$it — streaming to TV" } ?: "Streaming to $host:$port")
            val s = SenderState.status.value
            if (s.sleepEndOfSong && lastPlaying != null) sleepNow()
        }
        // Limusic retakes the volume keys whenever its playback state changes; take them back.
        if (titleChanged || t.playing != lastPlaying) {
            mainHandler.removeCallbacks(bringVolumeToFront)
            mainHandler.postDelayed(bringVolumeToFront, 700)
        }
        if (t.playing) pausedSince = 0L
        else if (lastPlaying != false || pausedSince == 0L) pausedSince = SystemClock.elapsedRealtime()
        lastPlaying = t.playing
    }

    // --- TV volume ---------------------------------------------------------------------------

    /** Reads what the TV sends back (its current volume) for as long as this connection lives. */
    private fun startReplyReader(s: Socket) {
        Thread({
            try {
                val reader = PacketReader(DataInputStream(BufferedInputStream(s.getInputStream(), 1024)))
                while (running.get() && !s.isClosed) {
                    val h = reader.readHeader()
                    val buf = ByteArray(h.payloadLength)
                    reader.readPayload(buf, h.payloadLength)
                    when (h.codec) {
                        LanAudioProtocol.CODEC_VOLUME -> if (buf.isNotEmpty()) {
                            val v = (buf[0].toInt() and 0xFF).coerceIn(0, 100)
                            mainHandler.post { onTvReportedVolume(v) }
                        }
                        LanAudioProtocol.CODEC_HELLO -> {
                            val level = runCatching {
                                JSONObject(String(buf, Charsets.UTF_8)).optInt("level", 0)
                            }.getOrDefault(0)
                            mainHandler.post { onTvHello(level) }
                        }
                        LanAudioProtocol.CODEC_COMMAND -> if (buf.isNotEmpty()) {
                            // TV remote play/pause/next/previous → Limusic.
                            when (buf[0].toInt()) {
                                LanAudioProtocol.CMD_PLAY_PAUSE -> mainHandler.post { NowPlayingTracker.playPause() }
                                LanAudioProtocol.CMD_NEXT -> mainHandler.post { NowPlayingTracker.next() }
                                LanAudioProtocol.CMD_PREVIOUS -> mainHandler.post { NowPlayingTracker.previous() }
                            }
                        }
                    }
                }
            } catch (e: IOException) {
                // connection closed; the sender loop handles reconnecting
            }
        }, "lanaudio-reply").apply { isDaemon = true }.start()
    }

    // --- version handshake ---------------------------------------------------------------------

    @Volatile private var helloReceived = false

    private val helloTimeout = Runnable {
        if (running.get() && SenderState.status.value.connected && !helloReceived) {
            SenderState.update {
                it.copy(versionNote = "The TV app is out of date. Install the latest LAN Audio on the TV.")
            }
        }
    }

    private fun helloJson(): ByteArray = JSONObject()
        .put("level", LanAudioProtocol.FEATURE_LEVEL)
        .put("version", appVersion())
        .toString().toByteArray(Charsets.UTF_8)

    private fun appVersion(): String =
        runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "?"

    private fun onTvHello(level: Int) {
        helloReceived = true
        mainHandler.removeCallbacks(helloTimeout)
        val note = when {
            level < LanAudioProtocol.FEATURE_LEVEL -> "The TV app is older than this one. Install the latest LAN Audio on the TV."
            level > LanAudioProtocol.FEATURE_LEVEL -> "The TV app is newer than this one. Update LAN Audio on this phone."
            else -> null
        }
        SenderState.update { it.copy(versionNote = note) }
    }

    // --- finding the TV again ------------------------------------------------------------------

    private var rediscovery: ReceiverDiscovery? = null
    private val stopRediscovery = Runnable { rediscovery?.stop(); rediscovery = null }

    /** Looks the saved TV up by name via mDNS; if its address changed, switch to the new one. */
    private fun rediscoverTv() {
        if (!running.get() || rediscovery != null) return
        val name = SenderPrefs.tvName(this) ?: return
        val d = ReceiverDiscovery(this) { list -> onRediscovered(list, name) }
        rediscovery = d
        d.start()
        mainHandler.postDelayed(stopRediscovery, 20_000)
    }

    private fun onRediscovered(list: List<DiscoveredReceiver>, name: String) {
        val match = list.firstOrNull { it.name == name } ?: return
        run {
            if (match.host != host || match.port != port) {
                Log.i(TAG, "TV moved: $host:$port → ${match.host}:${match.port}")
                host = match.host
                port = match.port
                SenderPrefs.setTarget(this, match.host, match.port)
                SenderState.update { it.copy(target = "${match.host}:${match.port}") }
            }
            mainHandler.post(stopRediscovery)
        }
    }

    /** The TV told us its volume (on connect, or after its remote changed it). Don't echo it back. */
    private fun onTvReportedVolume(v: Int) {
        tvVolume = v
        SenderPrefs.setTvVolume(this, v)
        volumeSession?.setPercent(v)
        SenderState.update { it.copy(tvVolume = v) }
    }

    private fun setTvVolume(percent: Int, fromSlider: Boolean) {
        tvVolume = percent.coerceIn(0, 100)
        SenderPrefs.setTvVolume(this, tvVolume)
        SenderState.update { it.copy(tvVolume = tvVolume) }
        volumeDirty.set(true)
        if (fromSlider) volumeSession?.setPercent(tvVolume)
    }

    // --- sleep timer + auto-stop -------------------------------------------------------------

    private fun setSleep(minutes: Int) {
        SenderState.update {
            when {
                minutes < 0 -> it.copy(sleepAt = 0L, sleepEndOfSong = true)
                minutes == 0 -> it.copy(sleepAt = 0L, sleepEndOfSong = false)
                else -> it.copy(
                    sleepAt = SystemClock.elapsedRealtime() + minutes * 60_000L, sleepEndOfSong = false
                )
            }
        }
    }

    private fun checkTimers() {
        val now = SystemClock.elapsedRealtime()
        val s = SenderState.status.value
        if (s.sleepAt in 1..now) {
            sleepNow()
            return
        }
        val autoStop = SenderPrefs.autoStopMin(this)
        if (autoStop > 0 && pausedSince > 0 && now - pausedSince >= autoStop * 60_000L) {
            shutdown()
            SenderState.update { it.copy(message = "Stopped after $autoStop min paused") }
            showAlert(
                "Streaming stopped",
                "The music was paused for $autoStop minutes, so LAN Audio stopped to save battery. " +
                    "Tap Start (or the Quick Settings tile) to stream again."
            )
        }
    }

    /** Sleep timer ran out: pause the music first so nothing plays from the phone, then stop. */
    private fun sleepNow() {
        if (NowPlayingTracker.track.value.playing) NowPlayingTracker.pause()
        mainHandler.postDelayed({
            shutdown()
            SenderState.update { it.copy(message = "Sleep timer ended") }
        }, 400)
    }

    /** Album art, scaled to 400 px and JPEG-compressed so it fits comfortably in one packet. */
    private fun encodeArt(src: Bitmap): ByteArray {
        val size = 400
        val scale = size.toFloat() / maxOf(src.width, src.height)
        val bmp = if (scale < 1f) {
            Bitmap.createScaledBitmap(src, (src.width * scale).toInt(), (src.height * scale).toInt(), true)
        } else src
        var quality = 85
        while (true) {
            val out = ByteArrayOutputStream()
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, out)
            val bytes = out.toByteArray()
            if (bytes.size < 200_000 || quality <= 40) return bytes
            quality -= 15
        }
    }

    /** The phone's user-visible name ("Galaxy S22 Ultra"), falling back to the model. */
    private fun deviceName(): String =
        Settings.Global.getString(contentResolver, "device_name")?.takeIf { it.isNotBlank() } ?: Build.MODEL

    // ------------------------------------------------------------------ notifications

    private fun createChannels() {
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_STREAM, "Streaming", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while audio is being streamed to the TV"
                setShowBadge(false)
            }
        )
        notificationManager.createNotificationChannel(
            NotificationChannel(CHANNEL_ALERTS, "Problems", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Capture blocked, capture stopped, connection problems"
            }
        )
    }

    private fun buildNotification(text: String): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            flags,
        )
        fun action(icon: Int, title: String, act: String, requestCode: Int) = NotificationCompat.Action(
            icon, title, PendingIntent.getService(this, requestCode, commandIntent(this, act), flags)
        )

        return NotificationCompat.Builder(this, CHANNEL_STREAM)
            .setSmallIcon(R.drawable.ic_stat_stream)
            .setContentTitle("Streaming to your TV")
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC) // controls visible on the lock screen
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(action(android.R.drawable.ic_media_previous, "Previous", ACTION_PREV, 1))
            .addAction(action(android.R.drawable.ic_media_play, "Play/Pause", ACTION_PLAY_PAUSE, 2))
            .addAction(action(android.R.drawable.ic_media_next, "Next", ACTION_NEXT, 3))
            .addAction(action(android.R.drawable.ic_menu_close_clear_cancel, "Stop", ACTION_STOP, 4))
            .setStyle(
                androidx.media.app.NotificationCompat.MediaStyle()
                    .setShowActionsInCompactView(0, 1, 3)
            )
            .build()
    }

    private fun updateNotification(text: String) {
        if (!running.get()) return
        runCatching { notificationManager.notify(NOTIF_STREAM, buildNotification(text)) }
    }

    private fun showAlert(title: String, text: String) {
        val n = NotificationCompat.Builder(this, CHANNEL_ALERTS)
            .setSmallIcon(R.drawable.ic_stat_stream)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 10, Intent(this, MainActivity::class.java),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
                )
            )
            .build()
        runCatching { notificationManager.notify(NOTIF_ALERT, n) }
    }
}
