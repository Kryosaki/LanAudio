package com.lanaudio.receiver

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import com.lanaudio.protocol.LanAudioProtocol
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

object ReceiverState {

    data class Status(
        val listening: Boolean = false,
        val localIp: String? = null,
        val port: Int = LanAudioProtocol.DEFAULT_PORT,
        val client: String? = null,
        val sampleRate: Int = 0,
        val channels: Int = 0,
        val compressed: Boolean = false,
        /** Bumped when the phone sends a new accent colour. */
        val styleVersion: Int = 0,
        val bufferedMs: Int = 0,
        val targetMs: Int = ReceiverPrefs.DEFAULT_TARGET_MS,
        val underruns: Long = 0,
        val drops: Long = 0,
        val packets: Long = 0,
        val error: String? = null,
        val level: Float = 0f,
        val title: String = "",
        val artist: String = "",
        val source: String = "",
        val art: Bitmap? = null,
        // positionAt is our elapsedRealtime when the phone reported positionMs
        val playing: Boolean = false,
        val durationMs: Long = 0L,
        val positionMs: Long = 0L,
        val positionAt: Long = 0L,
        val speed: Float = 1f,
        val volume: Int = 100,
        val volumeChangedAt: Long = 0L,
        val driftPpm: Int = 0,
        val versionNote: String? = null,
        /** Set while an unknown phone is waiting to be paired. */
        val pairingCode: String? = null,
        val pairingPhone: String? = null,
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

object ReceiverPrefs {
    const val DEFAULT_TARGET_MS = 120
    const val MIN_TARGET_MS = 20
    const val MAX_TARGET_MS = 500

    private fun prefs(c: Context) = c.getSharedPreferences("receiver", Context.MODE_PRIVATE)

    fun pairedPhones(c: Context): Set<String> = prefs(c).getStringSet("pairedPhones", null) ?: emptySet()
    fun addPairedPhone(c: Context, id: String) =
        prefs(c).edit().putStringSet("pairedPhones", pairedPhones(c) + id).apply()
    fun forgetPairedPhones(c: Context) = prefs(c).edit().remove("pairedPhones").apply()

    fun targetMs(c: Context) = prefs(c).getInt("targetMs", DEFAULT_TARGET_MS)
    fun setTargetMs(c: Context, v: Int) = prefs(c).edit().putInt("targetMs", v).apply()

    // seconds, 0 = always
    val SHOW_INFO_CHOICES = intArrayOf(5, 15, 30, 60, 0)
    fun showInfoSec(c: Context) = prefs(c).getInt("showInfoSec", 5)
    fun setShowInfoSec(c: Context, v: Int) = prefs(c).edit().putInt("showInfoSec", v).apply()

    fun autoBuffer(c: Context) = prefs(c).getBoolean("autoBuffer", true)
    fun setAutoBuffer(c: Context, v: Boolean) = prefs(c).edit().putBoolean("autoBuffer", v).apply()

    fun startOnBoot(c: Context) = prefs(c).getBoolean("startOnBoot", true)
    fun setStartOnBoot(c: Context, v: Boolean) = prefs(c).edit().putBoolean("startOnBoot", v).apply()

    /** Visualizer colours: 0 rainbow, 1 album art, 2 the phone's accent. */
    fun visualizerColors(c: Context) =
        prefs(c).getInt("vizColors", if (prefs(c).getBoolean("albumColors", false)) 1 else 0)
    fun setVisualizerColors(c: Context, v: Int) = prefs(c).edit().putInt("vizColors", v).apply()

    /** The phone's accent colour, remembered so the TV looks right before a phone connects. */
    fun accent(c: Context) = prefs(c).getInt("accent", com.lanaudio.ui.Accent.DEFAULT)
    fun setAccent(c: Context, v: Int) = prefs(c).edit().putInt("accent", v).apply()

    /** Tone colours down for dark rooms. */
    fun dimColors(c: Context) = prefs(c).getBoolean("dimColors", false)
    fun setDimColors(c: Context, v: Boolean) = prefs(c).edit().putBoolean("dimColors", v).apply()

    // 0 off, 1 wave, 2 spectrum
    fun visualizer(c: Context) = prefs(c).getInt("visualizer", 1)
    fun setVisualizer(c: Context, v: Int) = prefs(c).edit().putInt("visualizer", v).apply()

    fun showOnNewSong(c: Context) = prefs(c).getBoolean("showOnNewSong", false)
    fun setShowOnNewSong(c: Context, v: Boolean) = prefs(c).edit().putBoolean("showOnNewSong", v).apply()

    // On by default, otherwise the screensaver kicks in.
    fun keepScreenOn(c: Context) = prefs(c).getBoolean("keepScreenOn", true)
    fun setKeepScreenOn(c: Context, v: Boolean) = prefs(c).edit().putBoolean("keepScreenOn", v).apply()
}
