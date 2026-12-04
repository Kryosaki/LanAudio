package com.lanaudio.sender

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.lanaudio.R

/**
 * Quick Settings tile: tap to stop streaming, or to start it (which opens the app just long enough
 * for Android's capture prompt — that prompt can't be skipped).
 */
class StreamTileService : TileService() {

    companion object {
        /** Ask the system to re-read the tile's state (call whenever streaming starts/stops). */
        fun refresh(context: Context) {
            runCatching {
                requestListeningState(context, ComponentName(context, StreamTileService::class.java))
            }
        }
    }

    override fun onStartListening() {
        super.onStartListening()
        render()
    }

    @SuppressLint("StartActivityAndCollapseDeprecated")
    override fun onClick() {
        super.onClick()
        if (SenderState.status.value.running) {
            startService(CaptureService.commandIntent(this, CaptureService.ACTION_STOP))
            render(runningOverride = false)
            return
        }
        val intent = Intent(this, MainActivity::class.java)
            .putExtra(MainActivity.EXTRA_AUTOSTART, true)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        if (Build.VERSION.SDK_INT >= 34) {
            startActivityAndCollapse(
                PendingIntent.getActivity(
                    this, 0, intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
        } else {
            @Suppress("DEPRECATION")
            startActivityAndCollapse(intent)
        }
    }

    private fun render(runningOverride: Boolean? = null) {
        val tile = qsTile ?: return
        val s = SenderState.status.value
        val running = runningOverride ?: s.running
        tile.icon = Icon.createWithResource(this, R.drawable.ic_stat_stream)
        tile.label = getString(R.string.app_name)
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= 29) {
            tile.subtitle = when {
                running && s.connected -> "Streaming to TV"
                running -> "Connecting…"
                else -> "Tap to stream"
            }
        }
        tile.updateTile()
    }
}
