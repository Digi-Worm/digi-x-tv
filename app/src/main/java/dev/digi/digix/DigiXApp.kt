package dev.digi.digix

import android.app.Application
import android.content.res.Configuration
import android.graphics.Bitmap
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import dev.digi.digix.cast.CastReceiverHub
import dev.digi.digix.data.AddonClient
import dev.digi.digix.data.AddonStore
import dev.digi.digix.data.LibraryStore
import dev.digi.digix.data.Meta
import dev.digi.digix.data.NetworkMonitor
import dev.digi.digix.data.StorageJanitor
import dev.digi.digix.data.TorrentEngine
import dev.digi.digix.data.TvChannelSyncJob
import dev.digi.digix.data.UpdateChecker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class DigiXApp : Application(), ImageLoaderFactory {

    lateinit var addonClient: AddonClient
        private set
    lateinit var torrentEngine: TorrentEngine
        private set
    lateinit var addonStore: AddonStore
        private set
    lateinit var libraryStore: LibraryStore
        private set
    /** Live connection profile measured at launch; read by the player/quality picker. */
    lateinit var networkMonitor: NetworkMonitor
        private set

    /**
     * Update channel. From build 29 onward it reads the digi-x-tv repo's
     * version.json (with the GitHub Releases API as a fallback).
     */
    lateinit var updateChecker: UpdateChecker
        private set

    /** Stream requested from outside (digix:// or a launch intent). */
    var deepLinkStream: dev.digi.digix.data.Stream? = null

    /** Movie or series requested from an Android TV home screen card (digix://detail/...). */
    val deepLinkDetail = MutableStateFlow<DeepLinkDetail?>(null)

    data class DeepLinkDetail(val meta: Meta, val addonUrl: String)

    override fun onCreate() {
        super.onCreate()
        instance = this
        addonClient = AddonClient()
        torrentEngine = TorrentEngine()
        addonStore = AddonStore(this)
        libraryStore = LibraryStore(this)
        networkMonitor = NetworkMonitor(this)

        // Measure real internet throughput once at launch (and periodically
        // after) so playback picks a bitrate the line can actually sustain.
        // start() launches its own IO coroutine and returns immediately.
        networkMonitor.start()

        // Kick off the digi-x-tv update check in the background. It notifies the
        // user once a day at most and never blocks startup.
        getSharedPreferences("update_prefs", MODE_PRIVATE)
            .edit()
            .putInt("installed_version_code", BuildConfig.VERSION_CODE)
            .apply()
        updateChecker = UpdateChecker(this)

        // First sweep after start: clears residue from the previous session, then
        // settles into a slow periodic pass so a long binge never fills the box.
        // Runs almost immediately because the leftover self-update installers are
        // a correctness problem, not just wasted space: a stale APK is what the
        // installer used to pick up, which produced a downgrade and the system's
        // "package appears to be invalid" dialog.
        appScope.launch {
            delay(1_200)
            StorageJanitor.sweep(this@DigiXApp)
        }
        appScope.launch {
            while (isActive) {
                delay(15L * 60 * 1000)
                StorageJanitor.sweep(this@DigiXApp)
            }
        }

        // Bring up libtorrent and its DHT/tracker bootstrap at launch instead of on
        // the first Play tap. Session startup plus DHT bootstrap is several seconds
        // of pure latency that used to sit between the tap and the first frame.
        appScope.launch {
            runCatching { torrentEngine.start() }
        }

        // Keep Android TV home screen channels ("New Movies", "Trending", "New Series")
        // and Watch Next refreshed in the background every few hours.
        if (CastReceiverHub.isTelevision(this)) {
            TvChannelSyncJob.schedule(this)
        }
    }

    /**
     * The OS tells us when the box is short on memory. Trimming Coil's bitmap
     * cache here is what keeps the player from being killed mid-stream on the
     * 1 GB TCL models.
     */
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        StorageJanitor.onTrim(level)
    }

    override fun onLowMemory() {
        super.onLowMemory()
        StorageJanitor.onTrim(android.content.ComponentCallbacks2.TRIM_MEMORY_COMPLETE)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // A density/locale change invalidates every decoded bitmap; drop them.
        StorageJanitor.trimMemory(this)
    }

    override fun onTerminate() {
        torrentEngine.stop()
        super.onTerminate()
    }

    /**
     * TV boxes have little memory and slow decoders. Coil already sizes requests
     * to the layout, so the win here is bounded caches and no crossfade (which
     * repaints large bitmaps every frame while scrolling).
     */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .crossfade(false)
        .respectCacheHeaders(false)
        .bitmapConfig(Bitmap.Config.ARGB_8888)
        .memoryCache {
            MemoryCache.Builder(this).maxSizePercent(0.20).build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(cacheDir.resolve("images"))
                .maxSizeBytes(192L * 1024 * 1024)
                .build()
        }
        .build()

    companion object {
        lateinit var instance: DigiXApp
            private set

        private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }
}
