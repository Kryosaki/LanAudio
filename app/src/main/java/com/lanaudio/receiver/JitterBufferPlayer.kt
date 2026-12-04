package com.lanaudio.receiver

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Process
import android.os.SystemClock
import android.util.Log
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * PCM jitter buffer in front of a streaming AudioTrack.
 *
 *  - Network thread calls [enqueue] with each 10 ms chunk.
 *  - Playback thread waits until [targetMs] of audio is queued ("priming"), then writes chunks
 *    to the AudioTrack with blocking writes, so the track's clock paces consumption.
 *
 * Clock-drift correction: the phone's and TV's audio clocks never run at exactly the same speed,
 * so the queue slowly grows or shrinks. Every half second the player nudges the AudioTrack's
 * playback rate by up to ±0.1 % (far below what anyone can hear) to keep the queue at the target.
 * The old safety nets — re-prime on underrun, drop on a large overrun — remain, but should now
 * almost never fire.
 *
 * Auto buffer ([autoTarget]): on any underrun the target rises 40 ms at once. It only comes down
 * (by 10 ms) after 2 minutes with no dropout in which the queue never dipped below 60 ms, so it
 * settles instead of see-sawing. Bounds 80–400 ms. [onTargetLearned] lets the service remember
 * the learned value, so the next session starts where this one ended.
 */
class JitterBufferPlayer(@Volatile var targetMs: Int, @Volatile var autoTarget: Boolean) {

    /** Called (on the playback thread) whenever auto mode changes the target. */
    @Volatile var onTargetLearned: ((Int) -> Unit)? = null

    private val lock = ReentrantLock()
    private val dataAvailable = lock.newCondition()
    private val queue = ArrayDeque<ByteArray>()
    private var queuedBytes = 0
    private var needPrime = true

    @Volatile private var sampleRate = 0
    @Volatile private var channels = 0
    @Volatile private var bytesPerMs = 0
    @Volatile private var running = false
    @Volatile private var track: AudioTrack? = null
    private var thread: Thread? = null

    /** 0..100, applied with a perceptual curve. */
    @Volatile var volumePercent = 100
        private set

    /** Current drift correction in parts per million (for the stats line). */
    @Volatile var driftPpm = 0
        private set

    val underruns = AtomicLong()
    val drops = AtomicLong()

    /** (Re)creates the AudioTrack if the stream format changed. Cheap no-op otherwise. */
    @Synchronized
    fun configure(rate: Int, ch: Int) {
        if (rate == sampleRate && ch == channels && track != null) return
        releaseTrack()

        val mask = if (ch == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val minBuf = AudioTrack.getMinBufferSize(rate, mask, AudioFormat.ENCODING_PCM_16BIT)
        val bpms = rate * ch * 2 / 1000
        // Default performance mode (not LOW_LATENCY): only a normal track can change its playback
        // rate, which drift correction needs. It adds ~10–20 ms, well inside the jitter buffer.
        val t = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(rate)
                    .setChannelMask(mask)
                    .build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(max(minBuf * 2, bpms * 20))
            .build()

        sampleRate = rate
        channels = ch
        bytesPerMs = bpms
        track = t
        applyVolume(t)
        lock.withLock { needPrime = true }
        running = true
        thread = Thread({ playLoop(t) }, "lanaudio-playback").apply { start() }
        Log.i(TAG, "AudioTrack ready: $rate Hz, $ch ch, buffer ${t.bufferSizeInFrames} frames")
    }

    fun setVolume(percent: Int) {
        volumePercent = percent.coerceIn(0, 100)
        track?.let { applyVolume(it) }
    }

    private fun applyVolume(t: AudioTrack) {
        val v = volumePercent / 100f
        runCatching { t.setVolume(v * v) } // squared ≈ perceived loudness
    }

    fun enqueue(data: ByteArray) {
        val bpms = bytesPerMs
        if (bpms == 0) return
        lock.withLock {
            queue.addLast(data)
            queuedBytes += data.size
            val maxBytes = (targetMs * 2 + 60) * bpms
            if (queuedBytes > maxBytes) {
                val targetBytes = targetMs * bpms
                while (queuedBytes > targetBytes && queue.size > 1) {
                    val d = queue.removeFirstOrNull() ?: break
                    queuedBytes -= d.size
                    drops.incrementAndGet()
                }
            }
            dataAvailable.signal()
        }
    }

    /** Drops everything queued (e.g. when the sender disconnects). */
    fun flush() {
        lock.withLock {
            queue.clear()
            queuedBytes = 0
            needPrime = true
        }
        track?.let { runCatching { it.pause(); it.flush(); it.play() } }
    }

    fun bufferedMs(): Int {
        val bpms = bytesPerMs
        return if (bpms == 0) 0 else lock.withLock { queuedBytes / bpms }
    }

    @Synchronized
    fun release() = releaseTrack()

    private fun releaseTrack() {
        running = false
        thread?.let { it.interrupt(); runCatching { it.join(500) } }
        thread = null
        track?.let { t ->
            runCatching { t.pause(); t.flush(); t.stop() }
            t.release()
        }
        track = null
        sampleRate = 0
        channels = 0
        bytesPerMs = 0
        driftPpm = 0
        lock.withLock {
            queue.clear()
            queuedBytes = 0
        }
    }

    private fun playLoop(t: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        runCatching { t.play() }

        val baseRate = sampleRate
        var lastRate = baseRate
        var fillEma = -1f
        var lastControl = SystemClock.uptimeMillis()
        var windowStart = lastControl
        var windowMin = Int.MAX_VALUE

        try {
            // `track === t` makes a stale thread exit even if a join timed out during reconfigure.
            while (running && track === t) {
                var underran = false
                val chunk: ByteArray? = lock.withLock {
                    if (needPrime) {
                        if (queuedBytes >= targetMs * bytesPerMs) {
                            needPrime = false
                        } else {
                            dataAvailable.await(20, TimeUnit.MILLISECONDS)
                        }
                        null
                    } else {
                        if (queue.isEmpty()) dataAvailable.await(40, TimeUnit.MILLISECONDS)
                        val d = queue.removeFirstOrNull()
                        if (d == null) {
                            needPrime = true
                            underruns.incrementAndGet()
                            underran = true
                        } else {
                            queuedBytes -= d.size
                        }
                        d
                    }
                }

                if (underran) {
                    fillEma = -1f
                    if (autoTarget) {
                        targetMs = min(MAX_AUTO_MS, max(MIN_AUTO_MS, targetMs) + 40)
                        onTargetLearned?.invoke(targetMs)
                    }
                    windowStart = SystemClock.uptimeMillis()
                    windowMin = Int.MAX_VALUE
                    if (lastRate != baseRate) {
                        runCatching { t.setPlaybackRate(baseRate) }
                        lastRate = baseRate
                        driftPpm = 0
                    }
                }

                if (chunk != null) {
                    SpectrumAnalyzer.feed(chunk, channels, sampleRate)
                    val written = t.write(chunk, 0, chunk.size, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) {
                        Log.e(TAG, "AudioTrack.write error $written")
                        if (written == AudioTrack.ERROR_DEAD_OBJECT) break
                    }

                    val fill = bufferedMs()
                    fillEma = if (fillEma < 0) fill.toFloat() else fillEma * 0.95f + fill * 0.05f
                    windowMin = min(windowMin, fill)

                    val now = SystemClock.uptimeMillis()
                    if (now - lastControl >= 500) {
                        lastControl = now
                        // Drift control: 25 ppm per ms of error, capped at ±1000 ppm (0.1 %).
                        val ppm = ((fillEma - targetMs) * 25f).roundToInt().coerceIn(-1000, 1000)
                        val rate = (baseRate * (1.0 + ppm / 1_000_000.0)).roundToInt()
                        if (rate != lastRate && runCatching { t.setPlaybackRate(rate) }.getOrNull() == AudioTrack.SUCCESS) {
                            lastRate = rate
                        }
                        driftPpm = ((lastRate - baseRate) * 1_000_000L / baseRate).toInt()
                    }
                    if (autoTarget && now - windowStart >= 120_000) {
                        if (windowMin != Int.MAX_VALUE && windowMin > 60 && targetMs > MIN_AUTO_MS) {
                            targetMs = max(MIN_AUTO_MS, targetMs - 10)
                            onTargetLearned?.invoke(targetMs)
                        }
                        windowStart = now
                        windowMin = Int.MAX_VALUE
                    }
                }
            }
        } catch (e: InterruptedException) {
            // shutting down
        }
    }

    private companion object {
        const val TAG = "LanAudioPlayer"
        const val MIN_AUTO_MS = 80
        const val MAX_AUTO_MS = 400
    }
}
