package com.lanaudio.sender

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import android.view.KeyEvent
import androidx.core.app.NotificationManagerCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import android.media.AudioManager

/**
 * Exists only so the user can grant this app Notification access, which Android requires before
 * an app may see other apps' media sessions. It does not read or touch any notification.
 */
class NowPlayingListener : NotificationListenerService() {
    override fun onListenerConnected() {
        Handler(Looper.getMainLooper()).post { NowPlayingTracker.refresh(this) }
    }
}

/**
 * Follows the phone's active media session (e.g. Limusic) and exposes what's playing.
 * Reference-counted: the screen and the streaming service each acquire() while they need it.
 * All calls on the main thread.
 */
object NowPlayingTracker {

    data class Track(
        val title: String? = null,
        val artist: String? = null,
        val album: String? = null,
        val art: Bitmap? = null,
        val playing: Boolean = false,
        val packageName: String? = null,
        /** Track length and playback position (ms); position was measured at [positionAt]. */
        val durationMs: Long = 0L,
        val positionMs: Long = 0L,
        val positionAt: Long = 0L,
        val speed: Float = 1f,
    ) {
        val hasInfo get() = !title.isNullOrBlank()

        /** Current position, extrapolated from the last report while playing. */
        fun positionNow(): Long {
            val p = if (playing) positionMs + ((SystemClock.elapsedRealtime() - positionAt) * speed).toLong()
            else positionMs
            return if (durationMs > 0) p.coerceIn(0, durationMs) else p.coerceAtLeast(0)
        }
    }

    private val _track = MutableStateFlow(Track())
    val track: StateFlow<Track> = _track

    /** False until the user grants Notification access to this app. */
    private val _accessGranted = MutableStateFlow(false)
    val accessGranted: StateFlow<Boolean> = _accessGranted

    private val main = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var users = 0
    private var attached = false
    private var controller: MediaController? = null

    /** Lets transport controls work (via media keys) even before anything acquired the tracker. */
    fun bind(context: Context) {
        if (app == null) app = context.applicationContext
    }

    fun hasAccess(context: Context) =
        NotificationManagerCompat.getEnabledListenerPackages(context).contains(context.packageName)

    fun acquire(context: Context) {
        app = context.applicationContext
        users++
        if (users == 1 || !attached) attach()
    }

    fun release() {
        if (users > 0) users--
        if (users == 0) detach()
    }

    /** Call when access may have changed (e.g. the user returns from Settings). */
    fun refresh(context: Context) {
        app = app ?: context.applicationContext
        _accessGranted.value = hasAccess(context)
        if (users > 0 && !attached) attach()
    }

    // --- transport controls (fall back to media keys when no session is visible) ----------

    fun pause() {
        val c = controller
        if (c != null) c.transportControls.pause() else mediaKey(KeyEvent.KEYCODE_MEDIA_PAUSE)
    }

    fun playPause() {
        val c = controller
        if (c != null) {
            if (c.playbackState?.state == PlaybackState.STATE_PLAYING) c.transportControls.pause()
            else c.transportControls.play()
        } else mediaKey(KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)
    }

    fun seekTo(positionMs: Long) {
        controller?.transportControls?.seekTo(positionMs.coerceAtLeast(0))
    }

    fun next() = controller?.transportControls?.skipToNext() ?: mediaKey(KeyEvent.KEYCODE_MEDIA_NEXT)

    fun previous() =
        controller?.transportControls?.skipToPrevious() ?: mediaKey(KeyEvent.KEYCODE_MEDIA_PREVIOUS)

    private fun mediaKey(code: Int) {
        val am = app?.getSystemService(AudioManager::class.java) ?: return
        val now = SystemClock.uptimeMillis()
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0))
        am.dispatchMediaKeyEvent(KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0))
    }

    // --- session tracking --------------------------------------------------------------------

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { list ->
        pick(list.orEmpty())
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) = publish()
        override fun onPlaybackStateChanged(state: PlaybackState?) = publish()
        override fun onSessionDestroyed() {
            controller?.unregisterCallback(this)
            controller = null
            publish()
        }
    }

    private fun attach() {
        val ctx = app ?: return
        val ok = hasAccess(ctx)
        _accessGranted.value = ok
        if (!ok || attached) return
        val msm = ctx.getSystemService(MediaSessionManager::class.java)
        val cn = ComponentName(ctx, NowPlayingListener::class.java)
        try {
            msm.addOnActiveSessionsChangedListener(sessionsListener, cn, main)
            attached = true
            pick(msm.getActiveSessions(cn))
        } catch (e: SecurityException) {
            _accessGranted.value = false
        }
    }

    private fun detach() {
        val ctx = app ?: return
        if (attached) {
            runCatching {
                ctx.getSystemService(MediaSessionManager::class.java)
                    .removeOnActiveSessionsChangedListener(sessionsListener)
            }
        }
        attached = false
        controller?.unregisterCallback(controllerCallback)
        controller = null
    }

    private fun pick(sessions: List<MediaController>) {
        val own = app?.packageName
        val candidates = sessions.filter { it.packageName != own }
        val best = candidates.firstOrNull { it.playbackState?.state == PlaybackState.STATE_PLAYING }
            ?: candidates.firstOrNull()
        if (best?.sessionToken == controller?.sessionToken) {
            publish()
            return
        }
        controller?.unregisterCallback(controllerCallback)
        controller = best
        best?.registerCallback(controllerCallback, main)
        publish()
    }

    private fun publish() {
        val c = controller
        val m = c?.metadata
        val d = m?.description
        _track.value = Track(
            title = m?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: d?.title?.toString(),
            artist = m?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                ?: m?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
                ?: d?.subtitle?.toString(),
            album = m?.getString(MediaMetadata.METADATA_KEY_ALBUM),
            art = m?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: m?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: m?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
                ?: d?.iconBitmap,
            playing = c?.playbackState?.state == PlaybackState.STATE_PLAYING,
            packageName = c?.packageName,
            durationMs = m?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0) ?: 0L,
            positionMs = c?.playbackState?.position?.coerceAtLeast(0) ?: 0L,
            positionAt = c?.playbackState?.lastPositionUpdateTime?.takeIf { it > 0 }
                ?: SystemClock.elapsedRealtime(),
            speed = c?.playbackState?.playbackSpeed?.takeIf { it > 0f } ?: 1f,
        )
    }
}
