package com.lanaudio.sender

import android.content.Context
import android.support.v4.media.session.MediaSessionCompat
import android.support.v4.media.session.PlaybackStateCompat
import androidx.media.VolumeProviderCompat

/**
 * Remote-playback media session so the volume keys control the TV (same trick Cast uses).
 *
 * The keys go to the most recently "started" playing session, and the music app takes that
 * back whenever its state changes, so the service calls [bringToFront] after each change.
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

    fun setPercent(percent: Int) {
        level = (percent * STEPS + 50) / 100
        provider.currentVolume = level
    }

    // paused -> playing moves us to the top of the list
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
