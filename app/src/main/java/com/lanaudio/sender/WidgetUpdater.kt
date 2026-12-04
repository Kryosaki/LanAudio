package com.lanaudio.sender

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.View
import android.widget.RemoteViews
import com.lanaudio.R

/** Home-screen widget: artwork, title, artist, ⏮ ⏯ ⏭ and a Start/Stop button. */
class LanAudioWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) {
        WidgetUpdater.update(context)
    }
}

/** Handles the widget's transport buttons (they control Limusic). */
class WidgetActionReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        NowPlayingTracker.bind(context)
        when (intent.action) {
            WidgetUpdater.ACTION_PREV -> NowPlayingTracker.previous()
            WidgetUpdater.ACTION_PLAY -> NowPlayingTracker.playPause()
            WidgetUpdater.ACTION_NEXT -> NowPlayingTracker.next()
        }
    }
}

object WidgetUpdater {
    const val ACTION_PREV = "com.lanaudio.widget.PREV"
    const val ACTION_PLAY = "com.lanaudio.widget.PLAY"
    const val ACTION_NEXT = "com.lanaudio.widget.NEXT"

    private var lastArt: Bitmap? = null
    private var lastRounded: Bitmap? = null

    fun update(context: Context) {
        val app = context.applicationContext
        val manager = AppWidgetManager.getInstance(app)
        val ids = manager.getAppWidgetIds(ComponentName(app, LanAudioWidget::class.java))
        if (ids.isEmpty()) return

        val t = NowPlayingTracker.track.value
        val s = SenderState.status.value
        val v = RemoteViews(app.packageName, R.layout.widget_now_playing)

        val art = t.art?.let { rounded(it) }
        if (art != null) {
            v.setImageViewBitmap(R.id.widgetArt, art)
            v.setViewVisibility(R.id.widgetArt, View.VISIBLE)
            v.setViewVisibility(R.id.widgetArtPlaceholder, View.GONE)
        } else {
            v.setViewVisibility(R.id.widgetArt, View.GONE)
            v.setViewVisibility(R.id.widgetArtPlaceholder, View.VISIBLE)
        }
        v.setTextViewText(R.id.widgetTitle, t.title?.takeIf { it.isNotBlank() } ?: "LAN Audio")
        v.setTextViewText(R.id.widgetArtist, t.artist?.takeIf { it.isNotBlank() } ?: "Nothing playing")
        v.setTextViewText(
            R.id.widgetStatus,
            when {
                s.running && s.connected -> "● Streaming to TV"
                s.running -> "Connecting…"
                else -> "Not streaming"
            }
        )
        v.setTextColor(
            R.id.widgetStatus,
            app.getColor(if (s.running && s.connected) R.color.tv_ok else R.color.idle)
        )
        v.setImageViewResource(R.id.widgetPlay, if (t.playing) R.drawable.ic_pause else R.drawable.ic_play)

        v.setOnClickPendingIntent(R.id.widgetPrev, broadcast(app, ACTION_PREV, 1))
        v.setOnClickPendingIntent(R.id.widgetPlay, broadcast(app, ACTION_PLAY, 2))
        v.setOnClickPendingIntent(R.id.widgetNext, broadcast(app, ACTION_NEXT, 3))

        // Start needs Android's capture prompt, so it opens the app; Stop goes straight to the service.
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val toggle = if (s.running) {
            PendingIntent.getService(
                app, 4, CaptureService.commandIntent(app, CaptureService.ACTION_STOP), flags
            )
        } else {
            PendingIntent.getActivity(
                app, 5,
                Intent(app, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_AUTOSTART, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                flags,
            )
        }
        v.setOnClickPendingIntent(R.id.widgetToggle, toggle)
        v.setImageViewResource(R.id.widgetToggle, if (s.running) R.drawable.ic_stop else R.drawable.ic_stat_stream)
        v.setOnClickPendingIntent(
            R.id.widgetRoot,
            PendingIntent.getActivity(
                app, 6, Intent(app, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), flags
            )
        )

        manager.updateAppWidget(ids, v)
    }

    private fun broadcast(c: Context, action: String, code: Int): PendingIntent =
        PendingIntent.getBroadcast(
            c, code, Intent(c, WidgetActionReceiver::class.java).setAction(action),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

    /** 192 px rounded-corner copy of the artwork (widgets can't clip images themselves). */
    private fun rounded(src: Bitmap): Bitmap {
        if (src === lastArt) lastRounded?.let { return it }
        val size = 192
        val out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val scaled = Bitmap.createScaledBitmap(src, size, size, true)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
        }
        Canvas(out).drawRoundRect(RectF(0f, 0f, size.toFloat(), size.toFloat()), 24f, 24f, paint)
        lastArt = src
        lastRounded = out
        return out
    }
}
