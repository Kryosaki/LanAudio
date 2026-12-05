package com.lanaudio.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log

/** Starts the receiver on boot (TV only, if enabled). Needs the app to have been opened once. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!context.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) return
        if (!ReceiverPrefs.startOnBoot(context)) return
        runCatching { ReceiverService.start(context, fromBoot = true) }
            .onFailure { Log.w("LanAudioBoot", "Could not start receiver at boot", it) }
    }
}
