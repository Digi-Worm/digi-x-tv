package dev.digi.digix.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * What the player knows about the connection right now.
 *
 * [downloadKbps] is a real internet measurement; [linkKbps] is Android's
 * Wi-Fi/link estimate, which is only a fallback because a 400 Mbps Wi-Fi link
 * on a 10 Mbps WAN would otherwise pick a 4K remux that can never play.
 */
data class NetworkProfile(
    val downloadKbps: Int = 0,
    val linkKbps: Int = 0,
    val measuredAtMs: Long = 0L,
    val metered: Boolean = false,
) {
    /** Estimated usable internet bandwidth. Conservative, never zero. */
    val effectiveKbps: Int
        get() = when {
            downloadKbps > 0 -> downloadKbps
            // Android's link estimate is the Wi-Fi PHY rate, not the internet:
            // a 433 Mbps link on a 10 Mbps WAN must not start with a 4K remux.
            // Keep the unmeasured fallback conservative; the real probe replaces
            // it within a second or two.
            linkKbps > 0 -> (linkKbps * 0.25f).toInt().coerceIn(2_000, 20_000)
            else -> DEFAULT_KBPS
        }

    val isMeasured: Boolean get() = downloadKbps > 0

    /** "18 Mbps" for the quality panel / debug logs. */
    fun label(): String {
        val kbps = effectiveKbps
        return if (kbps >= 1_000) "%.0f Mbps".format(kbps / 1000f) else "$kbps Kbps"
    }

    fun isFresh(maxAgeMs: Long): Boolean =
        measuredAtMs > 0L && System.currentTimeMillis() - measuredAtMs <= maxAgeMs

    companion object {
        const val DEFAULT_KBPS = 18_000
    }
}

/**
 * Measures real internet throughput once at launch and periodically afterwards.
 *
 * A 2 MB Cloudflare speed probe takes 0.3-4 s and runs on IO while the app is
 * still fetching catalogs, so by the time the viewer presses Play the player
 * can pick a source whose bitrate fits the actual line instead of guessing
 * from the resolution/seed count alone. The synchronous [initial] profile uses
 * the Android link estimate so callers always have a sane number immediately.
 */
class NetworkMonitor(context: Context) {
    private val appContext = context.applicationContext
    private val connectivity =
        appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val _profile = MutableStateFlow(readLinkProfile())
    val profile: StateFlow<NetworkProfile> = _profile.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val probeMutex = Mutex()
    private var loopJob: Job? = null
    @Volatile private var lastAttemptAt: Long = 0L

    /** Start the periodic probe loop. Safe to call multiple times. */
    fun start() {
        if (loopJob?.isActive == true) return
        lastAttemptAt = System.currentTimeMillis()
        loopJob = scope.launch {
            // First measurement immediately at launch. Subsequent ones are
            // conservative: internet conditions can change during a long
            // session, but probing every few minutes is enough.
            measureNow()
            while (isActive) {
                delay(PROBE_INTERVAL_MS)
                measureNow()
            }
        }
    }

    /** Launch a probe only if the cached measurement is stale. */
    fun refreshIfStale(maxAgeMs: Long = STALE_AFTER_MS) {
        if (_profile.value.isFresh(maxAgeMs)) return
        // A launch probe is already in flight; do not queue a second 2 MB
        // download just because the detail screen opened a moment later.
        if (System.currentTimeMillis() - lastAttemptAt < IN_FLIGHT_GRACE_MS) return
        scope.launch { measureNow() }
    }

    /** Ask for a fresh measurement right now (e.g. when opening a detail page). */
    fun refreshNow() {
        scope.launch { measureNow() }
    }

    private fun readLinkProfile(): NetworkProfile {
        val caps = runCatching {
            connectivity?.getNetworkCapabilities(connectivity.activeNetwork)
        }.getOrNull()
        val link = caps?.linkDownstreamBandwidthKbps ?: 0
        val metered = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) == false
        return NetworkProfile(linkKbps = link.coerceAtLeast(0), metered = metered)
    }

    private suspend fun measureNow() {
        lastAttemptAt = System.currentTimeMillis()
        probeMutex.withLock {
            val link = readLinkProfile()
            val kbps = probeDownloadKbps()
            val now = System.currentTimeMillis()
            _profile.value = if (kbps > 0) {
                NetworkProfile(
                    downloadKbps = kbps,
                    linkKbps = link.linkKbps,
                    measuredAtMs = now,
                    metered = link.metered,
                )
            } else {
                // Probe failed (captive portal, blocked CDN, offline). Keep the
                // link estimate so ranking degrades gracefully.
                link.copy(measuredAtMs = _profile.value.measuredAtMs)
            }
            Log.i(
                "NetworkMonitor",
                "speed=${_profile.value.label()} measured=${_profile.value.isMeasured} " +
                    "link=${link.linkKbps}kbps metered=${link.metered}",
            )
        }
    }

    /**
     * Download a 2 MB payload and return the sustained kbit/s. Partial reads
     * still count, so a slow 2 Mbps line gives a usable number before the
     * 4.5 s deadline instead of reporting "unknown".
     */
    private fun probeDownloadKbps(): Int {
        var bytes = 0L
        val started = System.nanoTime()
        try {
            client.newCall(
                Request.Builder()
                    .url(PROBE_URL)
                    .header("Accept-Encoding", "identity")
                    .header("Cache-Control", "no-cache")
                    .build()
            ).execute().use { response ->
                if (!response.isSuccessful) return 0
                val source = response.body?.source() ?: return 0
                val buffer = ByteArray(64 * 1024)
                val deadline = started + PROBE_BUDGET_NS
                while (System.nanoTime() < deadline) {
                    val read = source.read(buffer)
                    if (read == -1) break
                    bytes += read
                    if (bytes >= PROBE_BYTES) break
                }
            }
        } catch (t: Throwable) {
            // Timeouts are expected on slow connections; bytes read before the
            // timeout are still a valid throughput sample.
            Log.d("NetworkMonitor", "probe interrupted after ${bytes}B: ${t.message}")
        }
        if (bytes < MIN_SAMPLE_BYTES) return 0
        val elapsedMs = ((System.nanoTime() - started) / 1_000_000L).coerceAtLeast(50L)
        return ((bytes * 8L) / elapsedMs).toInt().coerceIn(200, 1_000_000)
    }

    companion object {
        private const val PROBE_URL = "https://speed.cloudflare.com/__down?bytes=2000000"
        private const val PROBE_BYTES = 2_000_000L
        private const val MIN_SAMPLE_BYTES = 96_000L
        private const val PROBE_BUDGET_NS = 4_500_000_000L
        private const val PROBE_INTERVAL_MS = 10 * 60 * 1000L
        private const val STALE_AFTER_MS = 5 * 60 * 1000L
        private const val IN_FLIGHT_GRACE_MS = 30_000L

        private val client: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(2, TimeUnit.SECONDS)
                .callTimeout(5, TimeUnit.SECONDS)
                .followRedirects(true)
                .retryOnConnectionFailure(false)
                .build()
        }
    }
}
