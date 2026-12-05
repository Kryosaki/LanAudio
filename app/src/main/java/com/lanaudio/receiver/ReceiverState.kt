package com.lanaudio.receiver

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.lanaudio.protocol.LanAudioProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** Process-wide status shared between [ReceiverService] and [BlackActivity]. */
object ReceiverState {

    data class Status(
        val listening: Boolean = false,
        val localIp: String? = null,
        val port: Int = LanAudioProtocol.DEFAULT_PORT,
        val client: String? = null,
        val sampleRate: Int = 0,
        val channels: Int = 0,
        val bufferedMs: Int = 0,
        val targetMs: Int = ReceiverPrefs.DEFAULT_TARGET_MS,
        val underruns: Long = 0,
        val drops: Long = 0,
        val packets: Long = 0,
        val error: String? = null,
        /** Peak level of the incoming audio, 0..1 (log scale, −50 dBFS floor). */
        val level: Float = 0f,
        /** Now playing, as reported by the phone (empty until it sends any). */
        val title: String = "",
        val artist: String = "",
        val source: String = "",
        val art: Bitmap? = null,
        /** Playback progress from the phone; position measured at [positionAt] (TV elapsedRealtime). */
        val playing: Boolean = false,
        val durationMs: Long = 0L,
        val positionMs: Long = 0L,
        val positionAt: Long = 0L,
        val speed: Float = 1f,
        /** TV volume set from the phone (0..100) and when it last changed. */
        val volume: Int = 100,
        val volumeChangedAt: Long = 0L,
        val driftPpm: Int = 0,
        /** Shown when the phone app is a different version ("Update LAN Audio on your phone"). */
        val versionNote: String? = null,
    ) {
        fun positionNow(): Long {
            val p = if (playing) positionMs + ((SystemClock.elapsedRealtime() - positionAt) * speed).toLong()
            else positionMs
            return if (durationMs > 0) p.coerceIn(0, durationMs) else p.coerceAtLeast(0)
        }
    }

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status

    fun update(block: (Status) -> Status) = _status.update(block)
}

/** Tiny SharedPreferences wrapper for the two user-tunable settings. */
object ReceiverPrefs {
    const val DEFAULT_TARGET_MS = 120
    const val MIN_TARGET_MS = 20
    const val MAX_TARGET_MS = 500

    private fun prefs(c: Context) = c.getSharedPreferences("receiver", Context.MODE_PRIVATE)

    fun targetMs(c: Context) = prefs(c).getInt("targetMs", DEFAULT_TARGET_MS)
    fun setTargetMs(c: Context, v: Int) = prefs(c).edit().putInt("targetMs", v).apply()

    /** How long the info overlay stays up, in seconds; 0 = always on. */
    val SHOW_INFO_CHOICES = intArrayOf(5, 15, 30, 60, 0)
    fun showInfoSec(c: Context) = prefs(c).getInt("showInfoSec", 5)
    fun setShowInfoSec(c: Context, v: Int) = prefs(c).edit().putInt("showInfoSec", v).apply()

    /** Latency buffer chosen automatically (default) or fixed at [targetMs]. */
    fun autoBuffer(c: Context) = prefs(c).getBoolean("autoBuffer", true)
    fun setAutoBuffer(c: Context, v: Boolean) = prefs(c).edit().putBoolean("autoBuffer", v).apply()

    /** Start listening automatically when the TV boots. */
    fun startOnBoot(c: Context) = prefs(c).getBoolean("startOnBoot", true)
    fun setStartOnBoot(c: Context, v: Boolean) = prefs(c).edit().putBoolean("startOnBoot", v).apply()

    /** Visualizer colours: false = rainbow, true = taken from the album art. */
    fun albumColors(c: Context) = prefs(c).getBoolean("albumColors", false)
    fun setAlbumColors(c: Context, v: Boolean) = prefs(c).edit().putBoolean("albumColors", v).apply()

    /** 0 = off, 1 = wave, 2 = spectrum. */
    fun visualizer(c: Context) = prefs(c).getInt("visualizer", 1)
    fun setVisualizer(c: Context, v: Int) = prefs(c).edit().putInt("visualizer", v).apply()

    /** Light up the overlay when a new song starts (default off: the screen stays as it is). */
    fun showOnNewSong(c: Context) = prefs(c).getBoolean("showOnNewSong", false)
    fun setShowOnNewSong(c: Context, v: Boolean) = prefs(c).edit().putBoolean("showOnNewSong", v).apply()

    /** Default ON: otherwise Google TV's Ambient Mode screensaver lights the panel back up. */
    fun keepScreenOn(c: Context) = prefs(c).getBoolean("keepScreenOn", true)
    fun setKeepScreenOn(c: Context, v: Boolean) = prefs(c).edit().putBoolean("keepScreenOn", v).apply()
}
