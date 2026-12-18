package dev.digi.digix.cast

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.digi.digix.MainActivity
import dev.digi.digix.R
import dev.digi.digix.data.CastRequest
import dev.digi.digix.data.CastStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** What this device advertises to phones for the manual "connect by IP" path. */
data class CastReceiverInfo(
    val name: String,
    val host: String?,
    val port: Int,
)

/**
 * Process-wide owner of the TV-side cast receiver.
 *
 * The receiver used to live inside [dev.digi.digix.ui.MainViewModel]. That made
 * it disappear the moment the TV app was closed: the process could be killed
 * and, even while alive, `onCleared` tore the socket down. The phone then saw
 * only Chromecast targets (or a stale "Digi X TV" entry that rejected the
 * cast), which is exactly the "can't find my TV / can't connect" report.
 *
 * A foreground [CastReceiverService] keeps this hub alive on TVs. Incoming
 * requests stay in [incoming] so an Activity that is created in response can
 * pick them up; when the app is already running, the shell observes the same
 * flow and switches to the player.
 */
object CastReceiverHub {
    private const val TAG = "CastReceiverHub"

    private val _incoming = MutableStateFlow<CastRequest?>(null)
    val incoming: StateFlow<CastRequest?> = _incoming.asStateFlow()

    private val _stopSignal = MutableStateFlow(0)
    val stopSignal: StateFlow<Int> = _stopSignal.asStateFlow()

    private val _info = MutableStateFlow<CastReceiverInfo?>(null)
    val info: StateFlow<CastReceiverInfo?> = _info.asStateFlow()

    @Volatile
    private var server: CastReceiverServer? = null

    @Volatile
    private var appContext: Context? = null

    /** Set by AppRoot's lifecycle observer; exposed through `/health`. */
    @Volatile
    private var appVisible: Boolean = false

    fun setAppVisible(visible: Boolean) {
        appVisible = visible
    }

    /** True on Android TV / Google TV / Leanback boxes. */
    fun isTelevision(context: Context): Boolean = runCatching {
        val pm = context.packageManager
        pm.hasSystemFeature(PackageManager.FEATURE_LEANBACK) ||
            pm.hasSystemFeature("android.hardware.type.television")
    }.getOrDefault(false)

    /**
     * Start the receiver if it is not running. Safe from any thread and safe to
     * call repeatedly (service, MainViewModel and boot receiver all call it).
     */
    @Synchronized
    fun ensureStarted(context: Context) {
        val app = context.applicationContext
        appContext = app
        if (server != null) return

        val name = buildDeviceName()
        val s = CastReceiverServer(
            context = app,
            deviceName = name,
            onCast = { request ->
                Log.i(
                    TAG,
                    "cast received: title=${request.title} hash=${request.infoHash?.take(12)} " +
                        "url=${request.url?.take(60)}",
                )
                _incoming.value = request
                // Bring the TV app forward so the viewer sees the cast. Android
                // 10+ blocks background activity starts from a foreground service
                // on many builds, so also post a high-priority full-screen
                // notification: the request stays pending in [incoming] and the
                // notification opens the player if the direct start is blocked.
                runCatching {
                    val intent = Intent(app, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    }
                    app.startActivity(intent)
                }.onFailure { Log.w(TAG, "could not bring player forward", it) }
                runCatching { showIncomingNotification(app, request.title) }
                    .onFailure { Log.w(TAG, "incoming cast notification failed", it) }
            },
            onStopCast = {
                Log.i(TAG, "cast stop requested")
                _incoming.value = null
                cancelIncomingNotification(app)
                _stopSignal.value = _stopSignal.value + 1
            },
            foregroundProvider = { appVisible },
        )
        server = s
        // NSD and the socket can both fail (port taken, no LAN). That must never
        // take the app down — the TV simply is not castable from a phone.
        runCatching { s.start() }.onFailure { Log.w(TAG, "cast receiver failed to start", it) }

        // localIp enumerates interfaces; never do that on the main thread.
        Thread({
            val host = runCatching { s.localIp }.getOrNull()
            val port = s.port
            if (port > 0) {
                _info.value = CastReceiverInfo(name = name, host = host, port = port)
                Log.i(TAG, "receiver ready on ${host ?: "unknown"}:$port")
            }
        }, "cast-receiver-info").apply { isDaemon = true }.start()
    }

    /** The shell consumed the pending request. Does not stop a live cast. */
    fun clearIncoming() {
        _incoming.value = null
        appContext?.let { cancelIncomingNotification(it) }
    }

    /** Called when a phone presses Stop; the shell reacts via [stopSignal]. */
    fun publishStatus(status: CastStatus) {
        server?.publishStatus(status)
    }

    /** Stop the receiver entirely (service teardown / tests). */
    @Synchronized
    fun stop() {
        val current = server
        server = null
        _incoming.value = null
        _info.value = null
        runCatching { current?.stop() }.onFailure { Log.w(TAG, "cast receiver stop failed", it) }
        appContext = null
    }

    /** The port actually bound, or 0 when not started. */
    fun boundPort(): Int = server?.port ?: 0

    // --- Incoming-cast notification -----------------------------------------

    private const val INCOMING_CHANNEL_ID = "digix_cast_incoming"
    private const val INCOMING_NOTIFICATION_ID = 4202

    /**
     * A high-priority notification with a full-screen intent. On a TV the direct
     * `startActivity` is often dropped by background-launch limits; this is the
     * fallback that still surfaces the cast, and tapping it opens the player
     * (the request is already queued in [incoming]).
     */
    private fun showIncomingNotification(context: Context, title: String) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && manager != null) {
            val existing = manager.getNotificationChannel(INCOMING_CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    INCOMING_CHANNEL_ID,
                    "Incoming casts",
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = "A phone is casting to this TV"
                    setShowBadge(true)
                    enableVibration(false)
                    setSound(null, null)
                }
                manager.createNotificationChannel(channel)
            }
        }
        val open = PendingIntent.getActivity(
            context,
            1,
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(context, INCOMING_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("Casting to this TV")
            .setContentText(title.ifBlank { "Tap to start playback" })
            .setContentIntent(open)
            .setFullScreenIntent(open, true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_EVENT)
            .setAutoCancel(true)
            .setTimeoutAfter(30_000L)
            .build()
        NotificationManagerCompat.from(context).notify(INCOMING_NOTIFICATION_ID, notification)
    }

    private fun cancelIncomingNotification(context: Context) {
        runCatching { NotificationManagerCompat.from(context).cancel(INCOMING_NOTIFICATION_ID) }
    }
}

/**
 * The name a phone sees in its cast list. Prefers the room/device name the
 * viewer set on the TV, then the model, so two identical boxes are still
 * distinguishable.
 */
internal fun buildDeviceName(): String {
    val model = Build.MODEL?.trim().orEmpty()
    val brand = Build.MANUFACTURER?.trim().orEmpty()
    val name = when {
        model.isBlank() -> "Digi X TV"
        model.startsWith(brand, ignoreCase = true) -> model
        brand.isBlank() -> model
        else -> "$brand $model"
    }
    return name.replace(Regex("[^A-Za-z0-9 ._-]"), " ").trim().take(40)
        .ifBlank { "Digi X TV" }
}
