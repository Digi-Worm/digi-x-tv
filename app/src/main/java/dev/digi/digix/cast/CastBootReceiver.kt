package dev.digi.digix.cast

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Restart the cast receiver after a TV reboot so phones can still find the TV
 * without opening the app first. If the OS refuses a background foreground
 * service start, the receiver simply starts when the app is next opened.
 */
class CastBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != Intent.ACTION_BOOT_COMPLETED) return
        if (!CastReceiverHub.isTelevision(context)) return
        Log.i("CastBootReceiver", "boot completed; starting cast receiver")
        CastReceiverService.start(context)
    }
}
