package dev.digi.digix.cast

import android.content.Context
import android.os.Build
import android.os.PowerManager
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import dev.digi.digix.DigiXApp
import dev.digi.digix.data.CastKind
import dev.digi.digix.data.CastRequest
import dev.digi.digix.data.CastTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Phone-side casting state: what the user is watching, which TV they picked,
 * and the small amount of UI state (sheet open, in-flight request, error).
 *
 * Discovery is deliberately kept in [CastDiscovery] rather than merged in here:
 * NSD registration and resolution are stateful and easy to leak, and keeping
 * them in one owned object makes "stop everything" a single call.
 *
 * All network calls are funnelled through [scope] so a screen that is closed
 * mid-request cannot leave a coroutine pointed at a dead context.
 */
@Stable
class CastController(private val context: Context) {

    val discovery = CastDiscovery(context)

    /** The request the user is trying to send; held while they choose a TV. */
    var pending by mutableStateOf<CastRequest?>(null)
        private set

    var sheetVisible by mutableStateOf(false)
        private set

    /** Non-null once a TV has accepted a cast. */
    var castingTo by mutableStateOf<CastTarget?>(null)
        private set

    var busy by mutableStateOf(false)
        private set

    var error by mutableStateOf<String?>(null)
        private set

    /** The TV's own advertised name, also shown in the sheet header. */
    val deviceName: String = friendlyDeviceName()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var discoveryJob: Job? = null

    /**
     * Live Chromecast session, if one is running.
     *
     * Kept separately from [castingTo] because a Chromecast needs an open TLS
     * socket on the receiver to issue pause/stop; closing it is how playback is
     * torn down.
     */
    private var chromecast: ChromecastClient? = null

    /**
     * Held while the phone serves a torrent to a Chromecast. Without it the CPU
     * (and with it the range server) can sleep while the viewer watches the TV.
     */
    private var serveWakeLock: PowerManager.WakeLock? = null

    /**
     * Prepare to cast [request]. Opens the picker rather than casting straight
     * away: the phone has no way to know which TV the viewer means, and
     * silently picking the first responder sends a stream to the wrong room.
     */
    fun begin(request: CastRequest) {
        android.util.Log.i("CastController", "begin cast: ${request.title}")
        pending = request
        error = null
        sheetVisible = true
        startScanning()
    }

    /** Open the sheet with an actionable error (e.g. a denied permission). */
    fun showError(message: String) {
        pending = null
        error = message
        sheetVisible = true
    }

    /** Open the picker with no pending media (browse / reconnect). */
    fun openSheet() {
        error = null
        sheetVisible = true
        startScanning()
    }

    fun dismiss() {
        sheetVisible = false
        if (castingTo == null) {
            // Leaving the picker with nothing selected: stop burning battery on
            // multicast. A live cast keeps discovery running so the sheet can
            // still show the current target.
            stopScanning()
            if (busy.not()) pending = null
        }
    }

    private fun startScanning() {
        discoveryJob?.cancel()
        discovery.start()
    }

    private fun stopScanning() {
        discoveryJob?.cancel()
        discoveryJob = null
        discovery.stop()
    }

    /** Cast to a discovered TV. */
    fun castTo(target: CastTarget) {
        val request = pending ?: return
        android.util.Log.i("CastController", "castTo ${target.name} (${target.kind}) ${target.host}:${target.port}")
        if (target.kind == CastKind.DIGIX) {
            // If the TV's app is backgrounded, Android will block bringing it
            // forward and playback would run audio/timer with no picture. When
            // the same TV also exposes a Chromecast, use that instead: the TV
            // displays immediately (phone-served for torrents). If the Digi app
            // is visible (or we cannot tell), keep the preferred in-app path.
            val chromecastPeer = discovery.findChromecastPeer(target.host)
            if (chromecastPeer == null) {
                sendToDigi(target, request)
                return
            }
            busy = true
            error = null
            scope.launch {
                val digi = runCatching { discovery.probeDigiXHost(target.host) }.getOrNull()
                busy = false
                val appVisible = digi?.appForeground
                if (appVisible == false || digi == null) {
                    android.util.Log.i(
                        "CastController",
                        "Digi app is not foreground on ${target.host}; using its Chromecast so video displays",
                    )
                    castToChromecastTarget(chromecastPeer, request)
                } else {
                    sendToDigi(target, request)
                }
            }
            return
        }
        castToChromecastTarget(target, request)
    }

    /**
     * Chromecast handling, in preference order:
     *
     * 1. Direct web media (MP4/WebM/MKV/HLS/DASH) -> the receiver fetches it.
     * 2. A torrent on a TV that also runs Digi X TV -> route to that receiver;
     *    it plays on the TV itself and survives the phone locking.
     * 3. A torrent on a Chromecast-only TV (no Digi X TV installed/running) ->
     *    run the torrent on the phone and serve it over LAN to the Chromecast.
     *    The phone must stay on the same Wi-Fi and awake; that is what makes
     *    casting work to a TV where our app is not installed.
     *
     * Containers a Chromecast cannot decode still fall back to a Digi receiver
     * if one exists, otherwise the error names the limit.
     */
    private fun castToChromecastTarget(target: CastTarget, request: CastRequest) {
        val url = request.url
        if (!url.isNullOrBlank()) {
            val contentType = ChromecastClient.contentTypeFor(url)
            if (contentType != null) {
                castUrlToChromecast(target, url, contentType, request)
            } else {
                routeToDigiPeerOrError(
                    target,
                    request,
                    "Chromecast can't play this file type. MP4, WebM, MKV, HLS and DASH " +
                        "work; for other containers install Digi X TV on the TV.",
                )
            }
            return
        }

        // Torrent: use a Digi X TV receiver at the same address only when its
        // Activity is actually on screen. A backgrounded receiver would accept
        // the cast and play audio/timer invisibly; the phone-served Chromecast
        // path produces a visible picture straight away.
        val known = discovery.findDigiPeer(target.host)
        if (known?.appForeground == true) {
            android.util.Log.i("CastController", "routing torrent to visible Digi X TV peer ${known.name}")
            sendToDigi(known, request)
            return
        }
        busy = true
        error = null
        scope.launch {
            val digi = runCatching { discovery.probeDigiXHost(target.host) }.getOrNull()
            busy = false
            if (digi != null && digi.appForeground != false) {
                android.util.Log.i("CastController", "discovered visible Digi X TV peer at ${target.host}; routing")
                sendToDigi(digi, request)
            } else {
                // No visible Digi X TV receiver: serve the torrent from the phone
                // to the Chromecast so the picture appears even without our app.
                castTorrentToChromecast(target, request)
            }
        }
    }

    /** Try a visible Digi X TV receiver at the same address; otherwise show [message]. */
    private fun routeToDigiPeerOrError(target: CastTarget, request: CastRequest, message: String) {
        val known = discovery.findDigiPeer(target.host)
        if (known?.appForeground == true) {
            sendToDigi(known, request)
            return
        }
        busy = true
        error = null
        scope.launch {
            val digi = runCatching { discovery.probeDigiXHost(target.host) }.getOrNull()
            busy = false
            if (digi != null && digi.appForeground != false) {
                sendToDigi(digi, request)
            } else {
                error = message
            }
        }
    }

    /** Send a stream descriptor to a Digi X TV receiver. */
    private fun sendToDigi(target: CastTarget, request: CastRequest) {
        busy = true
        error = null
        scope.launch {
            val ok = discovery.sendCast(target, request)
            busy = false
            if (ok) {
                castingTo = target
                pending = null
                sheetVisible = false
            } else {
                error = "Couldn't reach ${target.name}. Check that the TV is on the same Wi-Fi."
            }
        }
    }

    /** Cast a direct media URL to a Chromecast receiver. */
    private fun castUrlToChromecast(
        target: CastTarget,
        url: String,
        contentType: String,
        request: CastRequest,
    ) {
        busy = true
        error = null
        scope.launch {
            val client = ChromecastClient(target.host, target.port)
            if (!client.connect()) {
                client.close()
                busy = false
                error = "Couldn't connect to ${target.name}. Check the TV is on and on " +
                    "the same Wi-Fi."
                return@launch
            }
            val ok = client.play(
                mediaUrl = url,
                contentType = contentType,
                title = request.title,
                poster = request.poster,
                positionMs = request.positionMs,
            )
            busy = false
            if (ok) {
                chromecast = client
                castingTo = target
                pending = null
                sheetVisible = false
                acquireServeWakeLock()
            } else {
                client.close()
                error = "${target.name} couldn't play this stream. If the TV has Digi X TV " +
                    "installed, pick its Digi X TV row; otherwise try an MP4/WebM/MKV source."
            }
        }
    }

    /**
     * Run the torrent on the phone and hand the Chromecast a LAN URL served by
     * the phone's torrent range server. Used when the TV has no Digi X TV app.
     */
    private fun castTorrentToChromecast(target: CastTarget, request: CastRequest) {
        val hash = request.infoHash
        if (hash.isNullOrBlank()) {
            busy = false
            error = "This source has no playable stream on the phone."
            return
        }
        val host = discovery.localIpv4Address()
        if (host.isNullOrBlank()) {
            busy = false
            error = "Connect the phone to the same Wi-Fi as the TV so it can stream the " +
                "torrent to the Chromecast."
            return
        }
        val engine = DigiXApp.instance.torrentEngine
        busy = true
        error = null
        scope.launch {
            val opened = runCatching {
                withContext(Dispatchers.IO) {
                    engine.open(
                        infoHash = hash,
                        trackers = request.trackers,
                        saveDir = File(context.filesDir, "torrents").apply { mkdirs() },
                        fileIdx = request.fileIdx,
                    )
                }
            }.getOrDefault(false)
            if (!opened) {
                busy = false
                error = "Couldn't start this torrent on the phone. Check the connection and " +
                    "try again, or pick a source that the TV can fetch directly."
                return@launch
            }

            val fileName = engine.playableFileName()
            val contentType = fileName?.let { ChromecastClient.contentTypeFor(it) }
            if (contentType == null) {
                busy = false
                error = "The TV has no Digi X TV receiver and Chromecast can't play " +
                    "${fileName ?: "this container"}. Install Digi X TV on the TV, or pick " +
                    "an MP4/WebM/MKV source."
                return@launch
            }
            val localUrl = engine.lanUrlFor(host)
            if (localUrl == null) {
                busy = false
                error = "Couldn't start the phone's local stream server."
                return@launch
            }
            android.util.Log.i(
                "CastController",
                "serving torrent from phone $localUrl ($contentType) to Chromecast ${target.host}:${target.port}",
            )
            val client = ChromecastClient(target.host, target.port)
            if (!client.connect()) {
                client.close()
                busy = false
                error = "Couldn't connect to ${target.name}. Check the TV is on and on " +
                    "the same Wi-Fi."
                return@launch
            }
            val ok = client.play(
                mediaUrl = localUrl,
                contentType = contentType,
                title = request.title,
                poster = request.poster,
                positionMs = request.positionMs,
            )
            busy = false
            if (ok) {
                chromecast = client
                castingTo = target
                pending = null
                sheetVisible = false
                acquireServeWakeLock()
            } else {
                client.close()
                error = "${target.name} couldn't play this torrent via Chromecast. Install " +
                    "Digi X TV on the TV for direct torrent playback, or pick another source."
            }
        }
    }

    private fun acquireServeWakeLock() {
        if (serveWakeLock?.isHeld == true) return
        runCatching {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
            serveWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "digix:cast-serve").apply {
                setReferenceCounted(false)
                acquire(4L * 60L * 60L * 1000L)
            }
        }.onFailure { android.util.Log.w("CastController", "cast wake lock unavailable", it) }
    }

    private fun releaseServeWakeLock() {
        val lock = serveWakeLock ?: return
        serveWakeLock = null
        runCatching { if (lock.isHeld) lock.release() }
    }

    /**
     * Manual fallback for the common case where the TV is on a different
     * subnet or the router blocks multicast: type the address and connect
     * directly.
     */
    fun castToAddress(rawHost: String) {
        if (pending == null) return
        val host = normaliseHost(rawHost)
        if (host == null) {
            error = "Enter the TV's address, for example 192.168.1.109"
            return
        }
        busy = true
        error = null
        scope.launch {
            val target = discovery.probe(host)
            busy = false
            if (target == null) {
                error = "No TV answered at $host. Check the address and that it is on " +
                    "the same Wi-Fi."
                return@launch
            }
            // Hand off to the normal path: it knows how to route a Chromecast
            // address that also runs Digi X TV, so manual entry works for both.
            castTo(target)
        }
    }

    /** Stop playback on the TV. The phone's own player is untouched. */
    fun stopCasting() {
        val target = castingTo
        castingTo = null
        releaseServeWakeLock()
        chromecast?.let { client ->
            chromecast = null
            scope.launch { client.stop() }
            return
        }
        if (target == null) return
        scope.launch { withContext(Dispatchers.IO) { discovery.sendStop(target) } }
    }

    /**
     * Called on every player progress tick while a cast is live, so the TV's
     * status endpoint stays truthful for anything polling it.
     */
    fun publishStatus(title: String?, positionMs: Long, durationMs: Long, playing: Boolean) {
        val target = castingTo ?: return
        // A Chromecast is driven over the Cast protocol, not this app's /status
        // endpoint, and pushing there would just log a failure every second.
        if (target.kind == CastKind.CHROMECAST) return
        val status = dev.digi.digix.data.CastStatus(
            deviceName = deviceName,
            title = title,
            positionMs = positionMs,
            durationMs = durationMs,
            playing = playing,
        )
        scope.launch { withContext(Dispatchers.IO) { discovery.pushStatus(target, status) } }
    }

    fun clearError() {
        error = null
    }

    private companion object {
        /**
         * Accepts "192.168.1.109", "192.168.1.109:47823" and "host.local".
         * Returns the bare host, since [CastDiscovery.probe] owns the port.
         */
        fun normaliseHost(raw: String): String? {
            val trimmed = raw.trim().removePrefix("http://").removePrefix("https://")
            if (trimmed.isBlank()) return null
            val host = trimmed.substringBefore('/').substringBefore(':')
            val valid = host.isNotBlank() &&
                host.all { it.isLetterOrDigit() || it == '.' || it == '-' }
            return if (valid) host else null
        }

        fun friendlyDeviceName(): String {
            val model = Build.MODEL?.trim().orEmpty()
            val brand = Build.MANUFACTURER?.trim().orEmpty()
            val name = when {
                model.isBlank() -> "Digi X TV"
                model.startsWith(brand, ignoreCase = true) -> model
                brand.isBlank() -> model
                else -> "$brand $model"
            }
            // NSD service names have a 63-byte limit and choke on some
            // punctuation, so keep it short and plain.
            return name.replace(Regex("[^A-Za-z0-9 ._-]"), " ").trim().take(40)
                .ifBlank { "Digi X TV" }
        }
    }
}
