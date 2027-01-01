package dev.digi.digix.cast

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

import dev.digi.digix.data.TvChannelSyncJob

/**
 * Restart the cast receiver and re-schedule home screen channel sync after a
 * TV reboot so phones can still find the TV and new releases keep updating
 * without opening the app first. If the OS refuses a background foreground
 * service start, the receiver simply starts when the app is next opened.
 */
class CastBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!CastReceiverHub.isTelevision(context)) return
        Log.i("CastBootReceiver", "boot completed; starting cast receiver & scheduling home sync")
        TvChannelSyncJob.schedule(context)
        CastReceiverService.start(context)
    }
}
