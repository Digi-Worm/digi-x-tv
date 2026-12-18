package dev.digi.digix.cast

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import dev.digi.digix.MainActivity
import dev.digi.digix.R

/**
 * Keeps the TV-side cast receiver alive while the TV is on, even if the app UI
 * is in the background or was closed.
 *
 * Without this service the receiver lived in MainViewModel: pressing Home or
 * closing the app could kill the process, so phones found no Digi X TV target
 * (or found a stale NSD entry that then rejected the cast). The service is a
 * foreground service so Android TV keeps the process and the listening socket.
 */
class CastReceiverService : Service() {
    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForegroundCompat()
        CastReceiverHub.ensureStarted(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        CastReceiverHub.ensureStarted(this)
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        // Keep the receiver until the process really goes away: the Activity may
        // still be alive when the system recreates the service. Start-sticky
        // will bring the service back and ensureStarted() is idempotent.
        super.onDestroy()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val existing = manager.getNotificationChannel(CHANNEL_ID)
        if (existing != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Cast ready",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Keeps Digi X TV discoverable to phones on the same Wi-Fi."
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        manager.createNotificationChannel(channel)
    }

    private fun startForegroundCompat() {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Digi X TV is ready to cast")
            .setContentText("Use Cast on your phone to send a stream to this TV")
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        } else {
            0
        }
        runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification, type)
        }.onFailure { Log.w(TAG, "startForeground failed; receiver runs without FGS", it) }
    }

    companion object {
        private const val TAG = "CastReceiverService"
        private const val CHANNEL_ID = "digix_cast_ready"
        private const val NOTIFICATION_ID = 4201

        /** Start (or ensure) the persistent receiver on TVs. Never throws. */
        fun start(context: Context) {
            if (!CastReceiverHub.isTelevision(context)) return
            runCatching {
                ContextCompat.startForegroundService(
                    context,
                    Intent(context, CastReceiverService::class.java),
                )
            }.onFailure { Log.w(TAG, "could not start cast service", it) }
        }
    }
}
