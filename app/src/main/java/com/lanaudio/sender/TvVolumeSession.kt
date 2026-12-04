package com.lanaudio.sender

import android.content.Context
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.media.VolumeProviderCompat

/**
 * Makes the phone's volume buttons adjust the TV while streaming.
 *
 * A media session with *remote* playback gets the volume keys (and the system volume slider)
 * when it is the most recently started "playing" session — the same mechanism Cast uses.
 * Limusic re-takes that spot whenever its own playback state changes (play, pause, skip), so
 * [bringToFront] is called again after each of those. Transport buttons that land here
 * (headset, lock screen) are forwarded to Limusic.
 *
 * If a phone build routes the keys elsewhere anyway, the TV volume slider in the app still works.
 */
class TvVolumeSession(
    context: Context,
    initialPercent: Int,
    private val onVolume: (percent: Int) -> Unit,
) {
    private companion object { const val STEPS = 25 }

    private var level = (initialPercent * STEPS + 50) / 100

    private val provider = object : VolumeProviderCompat(VOLUME_CONTROL_ABSOLUTE, STEPS, level) {
        override fun onAdjustVolume(direction: Int) = set(level + direction)
        override fun onSetVolumeTo(volume: Int) = set(volume)
    }

    private val session = MediaSessionCompat(context, "LanAudioTvVolume").apply {
        setPlaybackToRemote(provider)
        setCallback(object : MediaSessionCompat.Callback() {
            override fun onPlay() = NowPlayingTracker.playPause()
            override fun onPause() = NowPlayingTracker.pause()
            override fun onSkipToNext() { NowPlayingTracker.next() }
            override fun onSkipToPrevious() { NowPlayingTracker.previous() }
        })
        isActive = true
    }

    init {
        bringToFront()
    }

    /** Called when the TV volume is changed elsewhere (the app's slider). */
    fun setPercent(percent: Int) {
        level = (percent * STEPS + 50) / 100
        provider.currentVolume = level
    }

    /** A paused→playing transition moves this session to the top of the volume-key priority list. */
    fun bringToFront() {
        session.setPlaybackState(state(PlaybackStateCompat.STATE_PAUSED))
        session.setPlaybackState(state(PlaybackStateCompat.STATE_PLAYING))
    }

    fun release() {
        session.isActive = false
        session.release()
    }

    private fun set(v: Int) {
        level = v.coerceIn(0, STEPS)
        provider.currentVolume = level
        onVolume(level * 100 / STEPS)
    }

    private fun state(s: Int) = PlaybackStateCompat.Builder()
        .setActions(
            PlaybackStateCompat.ACTION_PLAY or PlaybackStateCompat.ACTION_PAUSE or
                PlaybackStateCompat.ACTION_PLAY_PAUSE or PlaybackStateCompat.ACTION_SKIP_TO_NEXT or
                PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS
        )
        .setState(s, PlaybackStateCompat.PLAYBACK_POSITION_UNKNOWN, 1f)
        .build()
}
