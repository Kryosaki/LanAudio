package com.lanaudio.sender

import android.content.Context

/** Phone-side settings shared by the screen, the streaming service, the tile and the widget. */
object SenderPrefs {
    private fun p(c: Context) = c.getSharedPreferences("sender", Context.MODE_PRIVATE)

    /** TV playback volume, 0..100. */
    fun tvVolume(c: Context) = p(c).getInt("tv_volume", 100)
    fun setTvVolume(c: Context, v: Int) = p(c).edit().putInt("tv_volume", v.coerceIn(0, 100)).apply()

    /** Phone volume buttons adjust the TV while streaming. */
    fun volumeKeysToTv(c: Context) = p(c).getBoolean("volume_keys_tv", true)
    fun setVolumeKeysToTv(c: Context, v: Boolean) = p(c).edit().putBoolean("volume_keys_tv", v).apply()

    /** The chosen TV (same keys the screen uses). */
    fun host(c: Context) = p(c).getString("host", "").orEmpty()
    fun port(c: Context) = p(c).getInt("port", com.lanaudio.protocol.LanAudioProtocol.DEFAULT_PORT)
    fun tvName(c: Context): String? = p(c).getString("name", null)
    fun setTarget(c: Context, host: String, port: Int) =
        p(c).edit().putString("host", host).putInt("port", port).apply()

    /** TV's MAC address for Wake-on-LAN (optional, "AA:BB:CC:DD:EE:FF"). */
    fun tvMac(c: Context) = p(c).getString("tv_mac", "").orEmpty()
    fun setTvMac(c: Context, v: String) = p(c).edit().putString("tv_mac", v.trim()).apply()

    /** Stop streaming after the music has been paused this many minutes; 0 = never. */
    val AUTO_STOP_CHOICES = intArrayOf(0, 10, 30)
    fun autoStopMin(c: Context) = p(c).getInt("auto_stop_min", 10)
    fun setAutoStopMin(c: Context, v: Int) = p(c).edit().putInt("auto_stop_min", v).apply()
}
