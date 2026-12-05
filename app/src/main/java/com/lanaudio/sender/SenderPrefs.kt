package com.lanaudio.sender

import android.content.Context

object SenderPrefs {
    private fun p(c: Context) = c.getSharedPreferences("sender", Context.MODE_PRIVATE)

    fun tvVolume(c: Context) = p(c).getInt("tv_volume", 100)
    fun setTvVolume(c: Context, v: Int) = p(c).edit().putInt("tv_volume", v.coerceIn(0, 100)).apply()

    fun volumeKeysToTv(c: Context) = p(c).getBoolean("volume_keys_tv", true)
    fun setVolumeKeysToTv(c: Context, v: Boolean) = p(c).edit().putBoolean("volume_keys_tv", v).apply()

    fun host(c: Context) = p(c).getString("host", "").orEmpty()
    fun port(c: Context) = p(c).getInt("port", com.lanaudio.protocol.LanAudioProtocol.DEFAULT_PORT)
    fun tvName(c: Context): String? = p(c).getString("name", null)
    fun setTarget(c: Context, host: String, port: Int) =
        p(c).edit().putString("host", host).putInt("port", port).apply()

    // optional, for Wake-on-LAN
    /** Random ID the TV uses to remember this phone after pairing. */
    fun deviceId(c: Context): String {
        val prefs = p(c)
        return prefs.getString("device_id", null) ?: java.util.UUID.randomUUID().toString().also {
            prefs.edit().putString("device_id", it).apply()
        }
    }

    fun tvMac(c: Context) = p(c).getString("tv_mac", "").orEmpty()
    fun setTvMac(c: Context, v: String) = p(c).edit().putString("tv_mac", v.trim()).apply()

    // minutes paused before we stop; 0 = never
    val AUTO_STOP_CHOICES = intArrayOf(0, 10, 30)
    /** Send Opus instead of PCM (TV must support it). */
    fun compressed(c: Context) = p(c).getBoolean("compressed", false)
    fun setCompressed(c: Context, v: Boolean) = p(c).edit().putBoolean("compressed", v).apply()

    fun autoStopMin(c: Context) = p(c).getInt("auto_stop_min", 10)
    fun setAutoStopMin(c: Context, v: Int) = p(c).edit().putInt("auto_stop_min", v).apply()
}
