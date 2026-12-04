package com.lanaudio.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log

/**
 * Starts the TV receiver when the TV boots, so the phone can connect without anyone opening the
 * app on the TV. Does nothing on phones, or when "Start with TV" is off in the TV settings card.
 * (Android only delivers this after the app has been opened once since installation.)
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) return
        if (!ReceiverPrefs.startOnBoot(context)) return
        runCatching { ReceiverService.start(context, fromBoot = true) }
            .onFailure { Log.w("LanAudioBoot", "Could not start receiver at boot", it) }
    }
}
