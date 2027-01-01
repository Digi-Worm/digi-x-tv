package dev.digi.digix.ui.player

import android.net.Uri
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.Icons.Default
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.HighQuality
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Speed

import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.consumeAllChanges
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.compose.material3.Text
import dev.digi.digix.R
import dev.digi.digix.DigiXApp
import dev.digi.digix.data.LanguageNames
import dev.digi.digix.data.Stream
import dev.digi.digix.data.TorrentEngine
import dev.digi.digix.data.PlaybackSelector
import dev.digi.digix.data.QualityTier
import dev.digi.digix.data.audioCandidates
import dev.digi.digix.data.availableAudioLanguages
import dev.digi.digix.data.findBestForAudio
import dev.digi.digix.data.rankForPlayback
import dev.digi.digix.ui.theme.Accent
import dev.digi.digix.ui.theme.Bg
import dev.digi.digix.ui.theme.Muted
import dev.digi.digix.ui.theme.OnBg
import dev.digi.digix.ui.theme.OnAccent
import dev.digi.digix.ui.theme.BrandAccent
import dev.digi.digix.ui.theme.SurfaceFocused
import dev.digi.digix.ui.theme.ResponsiveScope
import dev.digi.digix.ui.theme.uiMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val PREFETCH_BYTES = 256L * 1024
/** Hard ceiling on automatic source hops in one playback session. */
private const val MAX_AUTO_SWITCHES = 6
/**
 * How long the play button may block before ExoPlayer is handed the local URL.
 * The torrent server waits per piece on demand, so a short head start beats a
 * long "fully buffered" wait: decoding starts while the swarm still delivers.
 */
private const val PREFETCH_HEAD_START_MS = 4_000L
private const val SEEK_STEP_MS = 10_000L
private val SPEEDS = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)

/** Stable identity for a stream, including the file index so episodes of one pack
 *  are tracked independently. */
private fun Stream.failKey(): String =
    "${infoHash ?: url ?: externalUrl ?: "stream"}#${fileIdx ?: 0}"

/**
 * Order candidate sources for automatic failover.
 *
 * Decodability comes first, then the network-aware score, and — when the viewer
 * chose an audio language — only sources that actually advertise that language.
 * A 10-bit x265 file cannot be played on this TV no matter how healthy its
 * swarm is, so every failover path must rank it below any 8-bit alternative;
 * otherwise the player hops from one undecodable file to the next and the
 * viewer sees it as endless source switching.
 */
private fun List<Stream>.bestFallbacks(
    failed: Collection<String>,
    torrentEngine: TorrentEngine,
    preferFallback: Boolean,
    networkKbps: Int = 0,
    language: String? = null,
): Stream? = audioCandidates(language, networkKbps, preferFallback)
    .asSequence()
    .filter { it.failKey() !in failed }
    .filter { s -> s.infoHash.isNullOrBlank() || !torrentEngine.isKnownDead(s.infoHash!!) }
    .firstOrNull()

private fun Stream.sameSource(other: Stream): Boolean = failKey() == other.failKey()

/** The audio tracks Media3 actually exposes for the loaded file, in order. */
private fun Tracks.audioTrackRefs(): List<Pair<Tracks.Group, Int>> {
    val out = mutableListOf<Pair<Tracks.Group, Int>>()
    groups.filter { it.type == C.TRACK_TYPE_AUDIO }.forEach { group ->
        for (i in 0 until group.length) {
            if (runCatching { group.isTrackSupported(i) }.getOrDefault(true)) {
                out += group to i
            }
        }
    }
    return out
}

/** First embedded track matching [language], or null when the file has none. */
private fun Tracks.findAudioTrack(language: String): Pair<Tracks.Group, Int>? {
    for ((group, i) in audioTrackRefs()) {
        val format = group.getTrackFormat(i)
        if (LanguageNames.matches(language, format.language, format.label)) return group to i
    }
    return null
}

private fun Tracks.selectedAudioRef(): Pair<Tracks.Group, Int>? {
    for ((group, i) in audioTrackRefs()) {
        if (runCatching { group.isTrackSelected(i) }.getOrDefault(false)) return group to i
    }
    return null
}

/** Canonical language of the track that is actually playing right now. */
private fun Tracks.selectedAudioLanguage(): String? {
    val (group, i) = selectedAudioRef() ?: return null
    val format = group.getTrackFormat(i)
    return LanguageNames.canonical(format.language)
        ?: LanguageNames.fromLabel(format.label)
}

private fun trackLanguage(group: Tracks.Group, index: Int): String? {
    val format = group.getTrackFormat(index)
    return LanguageNames.canonical(format.language) ?: LanguageNames.fromLabel(format.label)
}

private fun trackLabel(group: Tracks.Group, index: Int): String {
    val format = group.getTrackFormat(index)
    return format.label?.takeIf { it.isNotBlank() }
        ?: LanguageNames.displayName(format.language)
        ?: "Audio ${index + 1}"
}

/** Stable key describing the container's audio layout, for auto-selection effects. */
private fun Tracks.audioSignature(): String = buildString {
    groups.forEachIndexed { gi, group ->
        if (group.type != C.TRACK_TYPE_AUDIO) return@forEachIndexed
        append(gi).append(':')
        for (i in 0 until group.length) {
            val f = group.getTrackFormat(i)
            append(f.language.orEmpty()).append('/')
                .append(f.label.orEmpty()).append('/')
                .append(f.channelCount).append(',')
        }
        append(';')
    }
}

/**
 * Errors worth retrying on the same torrent before giving up: peer/network
 * hiccups. Decoder and container failures will never heal, so those switch
 * source immediately instead of burning three retries over ~5 seconds.
 */
private fun PlaybackException.isTransientSourceError(): Boolean = when (errorCode) {
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
    PlaybackException.ERROR_CODE_TIMEOUT -> true
    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS -> {
        val http = cause as? androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException
        http?.responseCode == 503 || http?.responseCode == 429
    }
    else -> false
}

private const val NEXT_EPISODE_COUNTDOWN_SECONDS = 8

private enum class Control(val label: String) {
    Rewind("10s back"),
    PlayPause("Play"),
    Forward("10s ahead"),
    Next("Next"),
    Audio("Audio"),
    Subtitles("Subtitles"),
    Quality("Quality"),
    Speed("Speed"),
    Screen("Screen"),
}

/** Raise/keep the picture filled — TV panels are 16:9 but plenty of releases aren't. */
private val ASPECT_MODES = listOf(
    AspectRatioFrameLayout.RESIZE_MODE_FIT to "Fit",
    AspectRatioFrameLayout.RESIZE_MODE_ZOOM to "Zoom",
    AspectRatioFrameLayout.RESIZE_MODE_FILL to "Stretch",
)

private enum class Panel { None, Audio, Subtitles, Quality, Speed }

private data class TrackChoice(
    val label: String,
    val detail: String?,
    val group: TrackGroup?,
    val index: Int,
    val selected: Boolean,
    val targetStream: Stream? = null,
    val targetLanguage: String? = null,
    val targetTier: QualityTier? = null,
)

/**
 * Full-screen player for direct addon URLs and torrents (via the local server).
 *
 * Controls are drawn in Compose rather than by the Media3 controller so the
 * remote never fights for focus: the whole screen is one focus target and the
 * D-pad drives a small seek/controls/panel state machine.
 */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
fun PlayerScreen(
    stream: Stream,
    allStreams: List<Stream> = emptyList(),
    torrentEngine: TorrentEngine,
    title: String? = null,
    startPositionMs: Long = 0L,
    nextEpisodeLabel: String? = null,
    autoPlayNextEnabled: Boolean = true,
    loadingNextEpisode: Boolean = false,
    initialAudioLanguage: String? = null,
    onAudioLanguageChanged: ((String?) -> Unit)? = null,
    initialQualityTier: QualityTier = QualityTier.AUTO,
    onQualityTierChanged: ((QualityTier) -> Unit)? = null,
    onNextEpisode: (() -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    onProgress: (Long) -> Unit,
    onEnded: () -> Unit,
) {
    val context = LocalContext.current
    val app = DigiXApp.instance
    val engineState by torrentEngine.state.collectAsState()
    // Measured internet speed drives both the initial Auto pick and failover.
    val networkProfile by app.networkMonitor.profile.collectAsState()
    val networkKbps = networkProfile.effectiveKbps
    val networkKbpsState = rememberUpdatedState(networkKbps)

    var currentStream by remember(stream) { mutableStateOf(stream) }
    var preferredQualityTier by remember { mutableStateOf(initialQualityTier) }
    var isAutoAdaptive by remember { mutableStateOf(initialQualityTier == QualityTier.AUTO) }
    LaunchedEffect(preferredQualityTier) {
        onQualityTierChanged?.invoke(preferredQualityTier)
    }
    var savedPositionMs by remember { mutableStateOf(startPositionMs) }
    val failedStreamKeys = remember { mutableStateListOf<String>() }
    var hudNotification by remember { mutableStateOf<String?>(null) }
    var hasStartedPlaying by remember { mutableStateOf(false) }
    var autoDowngraded by remember { mutableStateOf(false) }
    // Audio language the viewer asked for. Kept across source/quality switches and episodes.
    var preferredAudioLanguage by remember { mutableStateOf(initialAudioLanguage) }
    LaunchedEffect(preferredAudioLanguage) {
        onAudioLanguageChanged?.invoke(preferredAudioLanguage)
    }
    // "streamKey|language" for which the embedded-track auto-selection already
    // ran. Without this the 500 ms tracks ticker kept re-applying the old
    // preferred language and reverted an explicit internal-track choice.
    var audioAppliedFor by remember { mutableStateOf<String?>(null) }
    // Automatic source hops in this session; prevents an endless switch loop.
    var autoSwitches by remember { mutableIntStateOf(0) }

    var resolvedUrl by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var retries by remember { mutableIntStateOf(0) }
    var isPlaying by remember { mutableStateOf(false) }
    var isBuffering by remember { mutableStateOf(true) }
    var positionMs by remember { mutableStateOf(0L) }
    var maxPositionMs by remember { mutableStateOf(0L) }  // only ever increases — safe to use in STATE_ENDED
    var durationMs by remember { mutableStateOf(0L) }
    var bufferedMs by remember { mutableStateOf(0L) }
    // Bumped whenever the URL is handed to ExoPlayer so the prepare effect re-runs even
    // if two different torrents resolve to the same "127.0.0.1:<port>/<fileIdx>" string.
    var prepareNonce by remember { mutableIntStateOf(0) }
    // Invalidates any delayed retry Runnable whenever the active stream changes, so a
    // retry queued for an old URL can never prepare over the new one.
    var retryGeneration by remember { mutableIntStateOf(0) }
    // Stream key of the media item currently handed to ExoPlayer. A late error
    // from the previous source must not mark the newly selected source failed.
    var preparedStreamKey by remember { mutableStateOf<String?>(null) }

    // Overlay state machine
    var overlayVisible by remember { mutableStateOf(true) }
    var seekFocused by remember { mutableStateOf(true) }
    var focusedControl by remember { mutableStateOf(Control.PlayPause) }
    val controlIndex = focusedControl.ordinal
    var panel by remember { mutableStateOf(Panel.None) }
    var panelIndex by remember { mutableIntStateOf(0) }
    var tracks by remember { mutableStateOf(Tracks.EMPTY) }
    var speed by remember { mutableFloatStateOf(1f) }
    var aspectIndex by remember { mutableIntStateOf(0) }
    val hasNextEpisode = nextEpisodeLabel != null && onNextEpisode != null
    val visibleControls = remember(hasNextEpisode) {
        Control.entries.filter { it != Control.Next || hasNextEpisode }
    }
    var nextCountdownSec by remember { mutableStateOf<Int?>(null) }
    var nextCancelled by remember { mutableStateOf(false) }
    var upNextFocusIndex by remember { mutableIntStateOf(0) }
    val hasNextEpisodeState = rememberUpdatedState(hasNextEpisode)
    val autoPlayNextState = rememberUpdatedState(autoPlayNextEnabled)
    val loadingNextState = rememberUpdatedState(loadingNextEpisode)
    val onNextEpisodeState = rememberUpdatedState(onNextEpisode)
    val onEndedState = rememberUpdatedState(onEnded)
    val onBackState = rememberUpdatedState(onBack ?: onEnded)
    val onProgressState = rememberUpdatedState(onProgress)
    LaunchedEffect(hasNextEpisode) {
        if (!hasNextEpisode && focusedControl == Control.Next) {
            focusedControl = Control.PlayPause
        }
    }

    val focusRequester = remember { FocusRequester() }
    val isTorrent = !currentStream.infoHash.isNullOrBlank()
    val preparing = resolvedUrl == null && error == null

    /**
     * Pick the next source for automatic failover, respecting the selected
     * audio language and the speed budget, and count the hop. Returns null when
     * auto-switching is off, the budget is exhausted, or no suitable source is
     * left — callers then surface an error instead of hopping forever.
     */
    fun nextFallback(preferFallback: Boolean): Stream? {
        if (!isAutoAdaptive || autoSwitches >= MAX_AUTO_SWITCHES) return null
        val fallback = allStreams.bestFallbacks(
            failed = failedStreamKeys,
            torrentEngine = torrentEngine,
            preferFallback = preferFallback,
            networkKbps = networkKbpsState.value,
            language = preferredAudioLanguage,
        ) ?: return null
        autoSwitches++
        return fallback
    }

    // Resolve the active stream into a playable URL.
    LaunchedEffect(currentStream) {
        resolvedUrl = null
        error = null
        isBuffering = true
        retries = 0
        retryGeneration++
        maxPositionMs = 0L
        hasStartedPlaying = false
        // A new source reloads tracks; let the preferred audio language be
        // applied to the new container once those tracks arrive. Clearing the
        // old Tracks here prevents the auto-select effect from matching the
        // previous file's tracks against the new stream key.
        audioAppliedFor = null
        tracks = Tracks.EMPTY
        // Force the prepare effect to re-run even when two sources resolve to
        // the same local URL string (same port + same file index).
        prepareNonce++
        try {
            // Prefer a torrent that is already serving data. The detail screen
            // prewarms the top candidates, so picking a warm one means Play starts
            // in well under a second instead of waiting on a cold peer handshake.
            //
            // Only do this in Auto mode, never for a manual quality/audio pick,
            // and never for a stream this session already failed: the old code
            // could bounce from a failed source to the warm copy of the same
            // failed source and back, which looked like endless stream switching.
            if (isAutoAdaptive && currentStream.url.isNullOrBlank() && isTorrent &&
                !torrentEngine.isReady(currentStream.infoHash!!)
            ) {
                val warm = allStreams
                    .audioCandidates(preferredAudioLanguage, networkKbpsState.value)
                    .filter { !it.infoHash.isNullOrBlank() }
                    .filter { !torrentEngine.isKnownDead(it.infoHash!!) }
                    .filter { it.failKey() !in failedStreamKeys }
                    .filter { torrentEngine.isReady(it.infoHash!!) }
                    .firstOrNull()
                if (warm != null && !warm.sameSource(currentStream)) {
                    currentStream = warm
                    return@LaunchedEffect
                }
            }
            val direct = currentStream.url
            if (direct != null && direct.startsWith("http", true)) {
                resolvedUrl = direct
            } else if (!currentStream.infoHash.isNullOrBlank()) {
                val fileIdx = currentStream.fileIdx ?: 0
                val ok = runCatching {
                    torrentEngine.open(
                        infoHash = currentStream.infoHash!!,
                        trackers = currentStream.trackers,
                        saveDir = java.io.File(context.filesDir, "torrents").apply { mkdirs() },
                        fileIdx = fileIdx,
                    )
                }.getOrDefault(false)
                if (!ok) {
                    val key = currentStream.failKey()
                    failedStreamKeys.add(key)
                    val fallback = nextFallback(preferFallback = false)
                    if (fallback != null) {
                        hudNotification = "Source unavailable · Finding next best source…"
                        currentStream = fallback
                        return@LaunchedEffect
                    }
                    error = torrentEngine.state.value.error ?: "Could not load this torrent"
                    return@LaunchedEffect
                }
                // Only block for a short head-start. The local server streams pieces
                // on demand (it waits per piece), so ExoPlayer can begin its HTTP
                // handshake and decoder setup while the swarm is still delivering.
                // Previously this awaited the full prefetch budget, adding seconds of
                // black screen on every play.
                withContext(Dispatchers.IO) {
                    torrentEngine.awaitPrefetch(fileIdx, PREFETCH_BYTES, timeoutMs = PREFETCH_HEAD_START_MS)
                }
                // Hand the URL over even if the head pieces are still arriving: the
                // server blocks per piece, and ExoPlayer's own buffer covers the gap.
                // Bailing out here made a slightly slow swarm look like a dead source.
                val readyUrl = torrentEngine.urlFor(fileIdx)
                if (readyUrl == null && torrentEngine.metadataReady()) {
                    // Metadata exists, so the handle is valid and the server path is
                    // correct - give ExoPlayer the URL rather than failing the source.
                    hudNotification = "Buffering from the swarm…"
                }
                // Hand the URL to ExoPlayer even if prefetch is still filling, as long as server is ready.
                // Do NOT failover and hop streams when swarm is alive and downloading!
                val url = torrentEngine.urlFor(fileIdx) ?: run {
                    failedStreamKeys.add(currentStream.failKey())
                    null
                }
                if (url != null) {
                    resolvedUrl = url
                } else {
                    val key = currentStream.failKey()
                    failedStreamKeys.add(key)
                    val fallback = nextFallback(preferFallback = false)
                    if (fallback != null) {
                        hudNotification = "Connecting to alternative source…"
                        currentStream = fallback
                        return@LaunchedEffect
                    }
                    error = "Torrent file could not be served"
                }
            } else if (!currentStream.externalUrl.isNullOrBlank()) {
                runCatching {
                    val intent = android.content.Intent(
                        android.content.Intent.ACTION_VIEW,
                        Uri.parse(currentStream.externalUrl),
                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    context.startActivity(intent)
                }
                onEnded()
            } else {
                error = "Unsupported stream"
            }
        } catch (e: Exception) {
            if (e !is kotlinx.coroutines.CancellationException) {
                val key = currentStream.failKey()
                failedStreamKeys.add(key)
                val fallback = nextFallback(preferFallback = false)
                if (fallback != null) {
                    hudNotification = "Connecting to alternative source…"
                    currentStream = fallback
                    return@LaunchedEffect
                }
                error = "Failed to resolve stream: ${e.message?.take(100)}"
                Log.e("PlayerScreen", "Stream resolution failed", e)
            }
        }
    }

    val httpFactory = remember {
        DefaultHttpDataSource.Factory()
            .setConnectTimeoutMs(5_000)
            .setReadTimeoutMs(30_000)
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent("XTV/1.2 (Android TV)")
    }
    val dataSourceFactory = remember { DefaultDataSource.Factory(context, httpFactory) }
    // Pick the highest video bitrate the panel can decode and keep the movie's
    // original audio instead of downmixing it. Multichannel passthrough is left
    // to the audio sink so soundbars still get DD+/Atmos bitstreams.
    val trackSelector = remember {
        DefaultTrackSelector(context).apply {
            setParameters(
                buildUponParameters()
                    .setPreferredAudioLanguage(null)
                    .setPreferredTextLanguage(null)
                    .setConstrainAudioChannelCountToDeviceCapabilities(false)
                    .setAllowVideoMixedMimeTypeAdaptiveness(true)
                    .setAllowVideoNonSeamlessAdaptiveness(true)
                    .setForceHighestSupportedBitrate(true)
            )
        }
    }
    val loadControl = remember {
        DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                /* minBufferMs = */ 8_000,
                /* maxBufferMs = */ 60_000,
                /* bufferForPlaybackMs = */ 500,   // first frame as soon as ~0.5s is ready
                /* bufferForPlaybackAfterRebufferMs = */ 1_200, // resume quickly but not thrash
            )
            // Allocation-based control starts playback sooner on constrained TV
            // hardware than waiting for a time target to fill.
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
    }
    val exoPlayer: ExoPlayer = remember {
        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
            // Keep 32-bit float audio and per-track playback params so 5.1/7.1
            // soundtracks downmix cleanly and speed changes don't chipmunk.
            .setEnableAudioFloatOutput(true)
            .setEnableAudioTrackPlaybackParams(true)
        val player = try {
            ExoPlayer.Builder(context, renderersFactory)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
                .setTrackSelector(trackSelector)
                .setLoadControl(loadControl)
                .setSeekBackIncrementMs(SEEK_STEP_MS)
                .setSeekForwardIncrementMs(SEEK_STEP_MS)
                .build()
                .apply {
                    playWhenReady = true
                    setAudioAttributes(
                        androidx.media3.common.AudioAttributes.Builder()
                            .setUsage(C.USAGE_MEDIA)
                            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                            .build(),
                        /* handleAudioFocus = */ true,
                    )
                    setHandleAudioBecomingNoisy(true)
                }
        } catch (e: Exception) {
            Log.e("PlayerScreen", "ExoPlayer creation failed", e)
            error = "Player initialization failed: ${e.message?.take(100)}"
            // Return a dummy player that won't crash - error will be shown in UI
            ExoPlayer.Builder(context, renderersFactory)
                .setMediaSourceFactory(DefaultMediaSourceFactory(dataSourceFactory))
                .setTrackSelector(trackSelector)
                .build()
                .also { it.playWhenReady = false }
        }
        player
    }

    /** Apply an embedded audio track override immediately. */
    fun applyAudioChoice(group: TrackGroup, index: Int) {
        exoPlayer.trackSelectionParameters = exoPlayer.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_AUDIO, false)
            .setOverrideForType(TrackSelectionOverride(group, index))
            .build()
    }

    // Pause when the TV/phone leaves the foreground. Without this, pressing
    // Home on the TV kept ExoPlayer playing audio (and advancing the time
    // counter) in the background while the screen showed the launcher, which
    // reads as "the timer plays but there is no video". Resume only if this
    // screen paused playback itself; a manual pause stays paused.
    val playerLifecycleOwner = LocalLifecycleOwner.current
    var resumeAfterBackground by remember { mutableStateOf(false) }
    DisposableEffect(playerLifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    if (exoPlayer.isPlaying) {
                        resumeAfterBackground = true
                        exoPlayer.pause()
                    }
                }
                Lifecycle.Event.ON_RESUME -> {
                    if (resumeAfterBackground) {
                        resumeAfterBackground = false
                        exoPlayer.play()
                    }
                }
                else -> Unit
            }
        }
        playerLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { playerLifecycleOwner.lifecycle.removeObserver(observer) }
    }

    DisposableEffect(Unit) {
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                isBuffering = state == Player.STATE_BUFFERING
                isPlaying = exoPlayer.isPlaying
                if (state == Player.STATE_ENDED) {
                    // Use maxPositionMs (not positionMs) because ExoPlayer resets currentPosition
                    // to 0 when state=ENDED, which would defeat the "already played" guard.
                    if (hasStartedPlaying && maxPositionMs > 5_000L) {
                        if (hasNextEpisodeState.value && autoPlayNextState.value && !nextCancelled && !loadingNextState.value) {
                            upNextFocusIndex = 0
                            nextCountdownSec = NEXT_EPISODE_COUNTDOWN_SECONDS
                        } else if (!loadingNextState.value) {
                            onEndedState.value()
                        }
                    } else if (isAutoAdaptive) {
                        // Delay 3s before switching — ExoPlayer sometimes fires ENDED then
                        // immediately transitions to READY on its own (HTTP reconnect).
                        // Capture the source+generation: a delayed runnable must never
                        // mark a newer stream failed or switch away from the viewer's
                        // manual pick.
                        val endedGen = retryGeneration
                        val endedKey = currentStream.failKey()
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            if (endedGen != retryGeneration) return@postDelayed
                            if (currentStream.failKey() != endedKey) return@postDelayed
                            if (exoPlayer.playbackState != Player.STATE_ENDED) return@postDelayed
                            failedStreamKeys.add(endedKey)
                            val fallback = nextFallback(preferFallback = true)
                            if (fallback != null) {
                                val targetLabel = fallback.qualityLabel.ifEmpty { "alternative source" }
                                hudNotification = "Source stalled · Switching to $targetLabel…"
                                currentStream = fallback
                                retries = 0
                                error = null
                            } else {
                                error = "Could not stream this video · Please try another quality option"
                                isBuffering = false
                            }
                        }, 3_000L)
                    } else {
                        error = "Playback ended unexpectedly"
                        isBuffering = false
                    }
                }
            }

            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlayerError(e: PlaybackException) {
                // Ignore an error raised by the media item that was already
                // replaced; acting on it would penalise the new source.
                val activeKey = currentStream.failKey()
                val handedKey = preparedStreamKey
                if (handedKey != null && handedKey != activeKey) {
                    Log.d("PlayerScreen", "ignoring stale player error from $handedKey (active $activeKey)")
                    return
                }
                // Retry only transient peer/network hiccups on the same source.
                // Decoder/container failures are fatal and used to burn three
                // retries (~5 s of black screen) before finally switching.
                val isTorrentSource = !currentStream.infoHash.isNullOrBlank()
                val maxRetries = if (isTorrentSource) 2 else 1
                if (e.isTransientSourceError() && retries < maxRetries && resolvedUrl != null) {
                    retries++
                    isBuffering = true
                    resolvedUrl?.let { url ->
                        // Capture the stream+retry identity so a late Runnable from an
                        // earlier stream can never prepare over the new one.
                        val gen = retryGeneration
                        val attempt = retries
                        val retryKey = currentStream.failKey()
                        val safePosition = maxPositionMs.coerceAtLeast(0)
                        val delayMs = when (attempt) { 1 -> 500L; 2 -> 1_500L; else -> 2_500L }
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            if (gen != retryGeneration) return@postDelayed
                            if (currentStream.failKey() != retryKey) return@postDelayed
                            runCatching {
                                prepareNonce++
                                exoPlayer.setMediaItem(MediaItem.fromUri(Uri.parse(url)), safePosition)
                                exoPlayer.prepare()
                                exoPlayer.playWhenReady = true
                            }
                        }, delayMs)
                    }
                } else {
                    val key = currentStream.failKey()
                    failedStreamKeys.add(key)
                    if (isAutoAdaptive) {
                        val fallback = nextFallback(preferFallback = true)
                        if (fallback != null) {
                            savedPositionMs = exoPlayer.currentPosition.coerceAtLeast(maxPositionMs)
                            val targetLabel = fallback.qualityLabel.ifEmpty { "alternative source" }
                            hudNotification = "Source unavailable · Switching to $targetLabel"
                            currentStream = fallback
                            retries = 0
                            error = null
                        } else {
                            error = when {
                                autoSwitches >= MAX_AUTO_SWITCHES ->
                                    "Tried $MAX_AUTO_SWITCHES sources without playback · Try another title"
                                preferredAudioLanguage != null ->
                                    "No other ${preferredAudioLanguage} source available · Pick another audio option"
                                else -> e.message?.take(180) ?: "Playback failed"
                            }
                            isBuffering = false
                        }
                    } else {
                        error = e.message?.take(180) ?: "Playback failed"
                        isBuffering = false
                    }
                }
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            onProgress(exoPlayer.currentPosition.coerceAtLeast(0))
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    // Track list + position ticker
    LaunchedEffect(Unit) {
        while (true) {
            tracks = exoPlayer.currentTracks
            val cur = exoPlayer.currentPosition.coerceAtLeast(0)
            positionMs = cur
            if (cur > maxPositionMs) maxPositionMs = cur
            val d = exoPlayer.duration
            durationMs = if (d > 0) d else 0L
            bufferedMs = exoPlayer.bufferedPosition.coerceAtLeast(0)
            speed = exoPlayer.playbackParameters.speed
            delay(500)
        }
    }

    // Persist progress on a slow cadence; DataStore writes are not free.
    LaunchedEffect(Unit) {
        while (true) {
            delay(10_000)
            if (exoPlayer.isPlaying) onProgress(exoPlayer.currentPosition)
        }
    }

    // Keyed on prepareNonce too: two torrents can resolve to the identical
    // "127.0.0.1:<port>/<fileIdx>" string, and a plain URL key would skip the
    // re-prepare, leaving the player stuck on the old stream.
    LaunchedEffect(resolvedUrl, prepareNonce) {
        resolvedUrl?.let {
            try {
                val targetPos = if (savedPositionMs > 0) savedPositionMs else startPositionMs
                preparedStreamKey = currentStream.failKey()
                exoPlayer.setMediaItem(MediaItem.fromUri(Uri.parse(it)), targetPos)
                exoPlayer.prepare()
                exoPlayer.playWhenReady = true
                if (!playerLifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
                    // Prepared while backgrounded: hold the first frame until
                    // the next ON_RESUME instead of playing audio invisibly.
                    resumeAfterBackground = true
                    exoPlayer.pause()
                }
            } catch (e: Exception) {
                Log.e("PlayerScreen", "Media preparation failed", e)
                error = "Playback failed: ${e.message?.take(100)}"
            }
        }
    }

    // Mark playback successfully active once position advances beyond 2.5s
    LaunchedEffect(isPlaying, positionMs) {
        if (isPlaying && positionMs > 2_500L && !hasStartedPlaying) {
            hasStartedPlaying = true
        }
    }

    val audioSignature = remember(tracks) { tracks.audioSignature() }
    val selectedAudioLang = remember(tracks) { tracks.selectedAudioLanguage() }

    // Apply the viewer's preferred audio language to the embedded tracks of the
    // active file. Runs when the stream or container layout changes, and only
    // once per (stream, language): explicit internal-track choices are recorded
    // in audioAppliedFor so the 500 ms tracks ticker can never revert them.
    LaunchedEffect(currentStream.failKey(), preferredAudioLanguage, audioSignature) {
        val lang = preferredAudioLanguage ?: return@LaunchedEffect
        val marker = "${currentStream.failKey()}|$lang"
        if (audioAppliedFor == marker) return@LaunchedEffect
        if (tracks.audioTrackRefs().isEmpty()) return@LaunchedEffect

        // "Dual Audio"/"Multi Audio" describe a source, not a single embedded
        // track; there is nothing specific to match.
        if (lang.equals("Dual Audio", true) || lang.equals("Multi Audio", true)) {
            audioAppliedFor = marker
            return@LaunchedEffect
        }

        val match = tracks.findAudioTrack(lang)
        if (match != null) {
            val (group, index) = match
            if (!runCatching { group.isTrackSelected(index) }.getOrDefault(false)) {
                applyAudioChoice(group.mediaTrackGroup, index)
            }
            audioAppliedFor = marker
            return@LaunchedEffect
        }

        // No embedded track matches the language we asked for.
        audioAppliedFor = marker
        val actual = tracks.selectedAudioLanguage()
        val multipleTracks = tracks.audioTrackRefs().size > 1
        val targetCanonical = LanguageNames.canonical(lang)
        // Only call the source "wrong language" when the file clearly exposes
        // several tracks and the active one has a different known language.
        // Untagged single-track files are accepted as advertised; old MKVs
        // often carry no language metadata at all.
        val clearlyDifferent = multipleTracks && actual != null && targetCanonical != null &&
            !actual.equals(targetCanonical, ignoreCase = true)

        if (clearlyDifferent && isAutoAdaptive) {
            // The source advertised Hindi but its tracks are Telugu/etc. Move
            // to the next source that actually advertises the language.
            val next = allStreams.audioCandidates(lang, networkKbpsState.value)
                .firstOrNull {
                    !it.sameSource(currentStream) &&
                        it.failKey() !in failedStreamKeys &&
                        (it.infoHash.isNullOrBlank() || !torrentEngine.isKnownDead(it.infoHash!!))
                }
            if (next != null && autoSwitches < MAX_AUTO_SWITCHES) {
                failedStreamKeys.add(currentStream.failKey())
                autoSwitches++
                savedPositionMs = maxOf(savedPositionMs, positionMs, maxPositionMs)
                hasStartedPlaying = false
                audioAppliedFor = null
                hudNotification = "Switching to another $lang source…"
                currentStream = next
                return@LaunchedEffect
            }
        }

        if (clearlyDifferent) {
            // No matching source left: stop claiming the wrong language is
            // selected, and tell the viewer instead of silently staying on it.
            preferredAudioLanguage = null
            hudNotification = "$lang audio is not available in this source"
        }
    }

    // Dynamic network downgrade:
    // ONLY runs if playback was ACTIVE for 10+ seconds and then hit a continuous stall >= 20s.
    // NEVER runs during initial startup. At most ONCE per title session (no thrashing!).
    LaunchedEffect(isBuffering, isAutoAdaptive, hasStartedPlaying, autoDowngraded, currentStream, resolvedUrl) {
        if (isBuffering && isAutoAdaptive && hasStartedPlaying && !autoDowngraded && resolvedUrl != null && maxPositionMs > 10_000L) {
            delay(20_000)  // wait 20s before giving up — torrent needs time to buffer more pieces
            if (isBuffering && isAutoAdaptive && hasStartedPlaying && !autoDowngraded && resolvedUrl != null && maxPositionMs > 10_000L) {
                val key = currentStream.failKey()
                failedStreamKeys.add(key)
                val fallback = nextFallback(preferFallback = true)
                if (fallback != null) {
                    autoDowngraded = true
                    hasStartedPlaying = false
                    savedPositionMs = exoPlayer.currentPosition.coerceAtLeast(positionMs)
                    val targetLabel = fallback.qualityLabel.ifEmpty { "smoother stream" }
                    hudNotification = "Adapting quality for smooth playback · $targetLabel"
                    currentStream = fallback
                }
            }
        }
    }

    // Cold-start watchdog.
    //
    // The downgrade effect above can't help a title that never starts: it needs
    // hasStartedPlaying and 10s of elapsed position. But the worst case on this
    // TV is precisely that - a thin swarm leaves ExoPlayer in STATE_BUFFERING
    // forever without ever raising an error (it has a URL, it just gets no
    // bytes), so nothing failed and nothing switched. Measured: 1 seed, 0%,
    // ~40s of black screen before the swarm happened to recover.
    //
    // If a torrent hasn't produced meaningful download progress in 15s, treat
    // it as dead and move to the next best source instead of waiting. 15s (not
    // 12) avoids abandoning a healthy swarm that is still ramping after a
    // network-speed-aware pick, while still rescuing a dead one quickly.
    LaunchedEffect(currentStream, resolvedUrl, hasStartedPlaying, isAutoAdaptive) {
        if (resolvedUrl == null || hasStartedPlaying || !isAutoAdaptive) return@LaunchedEffect
        if (currentStream.infoHash.isNullOrBlank()) return@LaunchedEffect
        val startedOn = currentStream.failKey()
        // Quick bail only when the swarm is completely empty (0 peers & 0 B/s)
        delay(12_000)
        if (currentStream.failKey() != startedOn || hasStartedPlaying) return@LaunchedEffect
        val earlyEngine = torrentEngine.state.value
        val earlyDead = earlyEngine.peers == 0 && earlyEngine.downloadRate == 0 &&
            !torrentEngine.hasHeadPiece() && durationMs == 0L && isBuffering
        if (!earlyDead) {
            // Swarm has peers or bytes moving — give it up to 25s total to ramp
            // on slower TV Wi-Fi lines instead of hopping back to a cold swarm.
            delay(13_000)
            if (currentStream.failKey() != startedOn || hasStartedPlaying) return@LaunchedEffect
            val rate = torrentEngine.state.value.downloadRate
            val peers = torrentEngine.state.value.peers
            val alive = rate > 40_000 ||
                (peers >= 2 && torrentEngine.hasHeadPiece()) ||
                durationMs > 0L ||
                torrentEngine.state.value.progress > 0.02f
            if (alive || !isBuffering) return@LaunchedEffect
        }

        failedStreamKeys.add(startedOn)
        val fallback = nextFallback(preferFallback = true)
        if (fallback != null) {
            val targetLabel = fallback.qualityLabel.ifEmpty { "another source" }
            hudNotification = "This source is too slow · Switching to $targetLabel"
            currentStream = fallback
            retries = 0
            error = null
        } else if (isAutoAdaptive) {
            error = when {
                autoSwitches >= MAX_AUTO_SWITCHES ->
                    "Tried $MAX_AUTO_SWITCHES sources without playback · Try another title"
                preferredAudioLanguage != null ->
                    "No other ${preferredAudioLanguage} source is responding · Pick another audio option"
                else -> "This source is too slow and no alternative was found"
            }
            isBuffering = false
        }
    }

    // Undecodable-file watchdog.
    //
    // Distinct from the cold-start watchdog above, which only fires when the swarm
    // is starved. This one covers the opposite failure: the container head arrived
    // and bytes are pouring in, yet no duration or video frame is ever produced
    // (for example an unsupported 10-bit x265 file). Gating on hasHeadPiece()
    // prevents falsely abandoning a healthy torrent whose piece 0 is still arriving.
    LaunchedEffect(currentStream, resolvedUrl, prepareNonce, hasStartedPlaying, isAutoAdaptive) {
        if (resolvedUrl == null || hasStartedPlaying || !isAutoAdaptive) return@LaunchedEffect
        if (currentStream.infoHash.isNullOrBlank()) return@LaunchedEffect
        val watched = currentStream.failKey()
        delay(18_000)
        // Only act if we are still on the same source and it still has not begun.
        if (currentStream.failKey() != watched || hasStartedPlaying) return@LaunchedEffect
        if (maxPositionMs > 1_000L || durationMs > 0L) return@LaunchedEffect
        if (!isBuffering) return@LaunchedEffect

        // The head piece must actually be on disk and the swarm healthy; otherwise
        // the file hasn't even had a chance to be parsed by ExoPlayer yet.
        val engine = torrentEngine.state.value
        val swarmHealthy = torrentEngine.hasHeadPiece() && engine.downloadRate > 200_000
        if (!swarmHealthy) return@LaunchedEffect

        Log.w(
            "PlayerScreen",
            "undecodable source: no duration/frames after 18s despite head piece + ${engine.downloadRate / 1024}KB/s " +
                "and ${engine.peers} peers - switching",
        )
        failedStreamKeys.add(watched)
        val fallback = nextFallback(preferFallback = true)
        if (fallback != null) {
            val targetLabel = fallback.qualityLabel.ifEmpty { "another source" }
            hudNotification = "This file will not decode on this TV · Switching to $targetLabel"
            currentStream = fallback
            retries = 0
            error = null
        } else {
            error = if (autoSwitches >= MAX_AUTO_SWITCHES) {
                "Tried $MAX_AUTO_SWITCHES sources without playback · Try another title"
            } else {
                "No source on this TV can decode · Try another title"
            }
            isBuffering = false
        }
    }

    LaunchedEffect(hudNotification) {
        if (hudNotification != null) {
            delay(4_000)
            hudNotification = null
        }
    }

    // Auto-play countdown between series episodes.
    LaunchedEffect(nextCountdownSec, loadingNextEpisode) {
        if (loadingNextEpisode) {
            nextCountdownSec = null
            return@LaunchedEffect
        }
        val sec = nextCountdownSec ?: return@LaunchedEffect
        if (sec <= 0) {
            nextCountdownSec = null
            onProgressState.value(exoPlayer.currentPosition.coerceAtLeast(maxPositionMs))
            exoPlayer.pause()
            onNextEpisodeState.value?.invoke()
        } else {
            delay(1_000L)
            if (nextCountdownSec == sec) {
                nextCountdownSec = sec - 1
            }
        }
    }

    // Silence current audio immediately while streams for the next episode load.
    LaunchedEffect(loadingNextEpisode) {
        if (loadingNextEpisode) {
            nextCountdownSec = null
            runCatching { exoPlayer.pause() }
        }
    }

    // Auto-hide overlay after 5s when playing with no panel open.
    // The LaunchedEffect restarts whenever overlayVisible changes (key press sets it true → resets timer).
    LaunchedEffect(overlayVisible, panel, isPlaying, isBuffering, seekFocused, nextCountdownSec, loadingNextEpisode) {
        if (overlayVisible && panel == Panel.None && isPlaying && !isBuffering && !seekFocused && nextCountdownSec == null && !loadingNextEpisode) {
            delay(5_000)
            // Re-check: only hide if still in the same state
            if (isPlaying && !isBuffering && panel == Panel.None && nextCountdownSec == null && !loadingNextEpisode) {
                overlayVisible = false
                seekFocused = true  // reset to seekbar row when overlay hides
            }
        }
    }

    LaunchedEffect(Unit) { runCatching { focusRequester.requestFocus() } }

    BackHandler(enabled = nextCountdownSec != null || panel != Panel.None || overlayVisible) {
        when {
            nextCountdownSec != null -> {
                nextCancelled = true
                nextCountdownSec = null
                onEndedState.value()
            }
            panel != Panel.None -> panel = Panel.None
            overlayVisible -> overlayVisible = false
        }
    }
    // Progressive hold-to-scrub state: holding Left/Right on a TV remote ramps
    // from 10s -> 20s -> 30s -> 60s so jumping across a 3-hour film is effortless.
    var lastSeekKeyAt by remember { mutableStateOf(0L) }
    var lastSeekDir by remember { mutableIntStateOf(0) }
    var seekStreak by remember { mutableIntStateOf(0) }
    fun smartSeek(direction: Int) {
        val now = android.os.SystemClock.uptimeMillis()
        if (direction == lastSeekDir && now - lastSeekKeyAt < 450L) {
            seekStreak = (seekStreak + 1).coerceAtMost(20)
        } else {
            seekStreak = 0
        }
        lastSeekDir = direction
        lastSeekKeyAt = now
        val stepMs = when {
            seekStreak >= 10 -> 60_000L
            seekStreak >= 5 -> 30_000L
            seekStreak >= 2 -> 20_000L
            else -> SEEK_STEP_MS
        }
        seekBy(exoPlayer, direction * stepMs)
        val label = "${stepMs / 1000L}s"
        hudNotification = if (direction < 0) "Rewind -$label" else "Forward +$label"
    }

    val internalAudioTracks = remember(tracks) { trackChoices(tracks, C.TRACK_TYPE_AUDIO, "Audio") }
    val audioOptions = remember(allStreams, preferredQualityTier, networkKbps) {
        PlaybackSelector.buildAudioOptions(allStreams, preferredQualityTier, networkKbps, strictFilter = true)
    }

    val audioChoices = remember(
        internalAudioTracks,
        audioOptions,
        currentStream,
        preferredAudioLanguage,
        selectedAudioLang,
        preferredQualityTier,
    ) {
        val list = mutableListOf<TrackChoice>()

        // 1. Embedded tracks from the currently playing container first:
        // instant, zero-rebuffering switching and 100% verified by Media3.
        internalAudioTracks.forEach { t ->
            list += t.copy(
                detail = listOfNotNull(
                    if (t.selected) "Playing now" else "Embedded track · instant switch",
                    t.detail,
                ).joinToString(" · "),
            )
        }

        // 2. Cross-filtered source-level languages from healthy, playable
        // streams only. Shows truthfully whether each language exists inside
        // the active quality tier or requires switching tiers.
        audioOptions.forEachIndexed { idx, opt ->
            val lang = opt.language
            val best = opt.stream
            val isCurrentStream = best.sameSource(currentStream)
            val targetCanonical = LanguageNames.canonical(lang) ?: lang
            val actualMatches = selectedAudioLang?.equals(targetCanonical, ignoreCase = true) == true
            // Skip duplicate source row if an embedded track with this exact
            // language is already playing or selectable instantaneously.
            val coveredByEmbedded = internalAudioTracks.any {
                it.targetLanguage?.equals(targetCanonical, ignoreCase = true) == true
            }
            if (coveredByEmbedded && (isCurrentStream || !opt.matchesSelectedTier)) {
                return@forEachIndexed
            }

            val isSelected = if (selectedAudioLang != null) {
                actualMatches && !coveredByEmbedded
            } else {
                preferredAudioLanguage?.equals(lang, ignoreCase = true) == true ||
                    (preferredAudioLanguage == null && isCurrentStream)
            }
            val tierNote = when {
                actualMatches -> "Playing now"
                !opt.matchesSelectedTier -> opt.note ?: "Switches to ${opt.qualityLabel}"
                preferredQualityTier == QualityTier.AUTO -> "Auto · ${opt.qualityLabel}"
                else -> "Available in ${opt.qualityLabel}"
            }
            val detailParts = listOfNotNull(
                tierNote,
                best.audioLabel?.let { lbl -> best.channelLabel?.let { "$lbl $it" } ?: lbl },
                best.sizeLabel,
                if (best.isHttpStream || best.isCached) "Instant"
                else if (best.seeders > 0) "${best.seeders} seeds" else null,
            )
            list += TrackChoice(
                label = lang,
                detail = detailParts.joinToString(" · "),
                group = null,
                index = idx,
                selected = isSelected,
                targetStream = best,
                targetLanguage = lang,
            )
        }
        list
    }
    val subtitleChoices = remember(tracks) {
        val hasSelected = tracks.groups.any { group ->
            group.type == C.TRACK_TYPE_TEXT &&
                (0 until group.length).any { i -> runCatching { group.isTrackSelected(i) }.getOrDefault(false) }
        }
        listOf(
            TrackChoice(
                label = "Off",
                detail = "Hide subtitles",
                group = null,
                index = 0,
                selected = !hasSelected,
            )
        ) + trackChoices(tracks, C.TRACK_TYPE_TEXT, "Subtitle")
    }

    // Strictly filtered Netflix-style quality tiers (only tiers carrying the active audio language),
    // plus a small set of specific releases inside the active tier for power users.
    val qualityOptions = remember(allStreams, currentStream, networkKbps, preferredAudioLanguage) {
        if (allStreams.isNotEmpty()) {
            PlaybackSelector.buildQualityOptions(allStreams, preferredAudioLanguage, networkKbps, strictFilter = true)
        } else {
            emptyList()
        }
    }
    val specificSources = remember(allStreams, currentStream, preferredQualityTier, preferredAudioLanguage, networkKbps) {
        if (allStreams.isNotEmpty()) {
            PlaybackSelector.candidatesFor(
                allStreams = allStreams,
                tier = preferredQualityTier,
                audioLanguage = preferredAudioLanguage,
                networkKbps = networkKbps,
                limit = 6,
            )
        } else {
            listOf(currentStream)
        }
    }
    val autoBest = remember(qualityOptions, specificSources) {
        qualityOptions.firstOrNull { it.tier == QualityTier.AUTO }?.stream ?: specificSources.firstOrNull()
    }

    val qualityChoices = remember(
        qualityOptions,
        specificSources,
        currentStream,
        preferredQualityTier,
        isAutoAdaptive,
        networkProfile,
        preferredAudioLanguage,
    ) {
        val list = mutableListOf<TrackChoice>()
        qualityOptions.forEachIndexed { idx, opt ->
            val s = opt.stream
            val isTierSelected = if (opt.tier == QualityTier.AUTO) isAutoAdaptive
            else !isAutoAdaptive && preferredQualityTier == opt.tier
            val label = when {
                opt.tier == QualityTier.AUTO -> "Auto (Adaptive)"
                !opt.audioAvailable && !preferredAudioLanguage.isNullOrBlank() ->
                    "${opt.tier.label} · No $preferredAudioLanguage"
                else -> opt.tier.label
            }
            val need = s?.let { "${"%.0f".format(it.estimatedBitrateKbps / 1000f)} Mbps" }
            val audioBadge = s?.audioLabel?.let { lbl -> s.channelLabel?.let { "$lbl $it" } ?: lbl }
            val seedBadge = s?.let {
                if (it.isHttpStream || it.isCached) "Instant"
                else if (it.seeders > 0) "${it.seeders} seeds" else null
            }
            val detailParts = if (opt.tier == QualityTier.AUTO) {
                listOfNotNull(
                    "Recommended · ${s?.qualityLabel?.ifEmpty { "HD" } ?: "best"} for ${networkProfile.label()}",
                    if (!opt.audioAvailable && !preferredAudioLanguage.isNullOrBlank()) "No $preferredAudioLanguage" else audioBadge,
                    seedBadge,
                )
            } else {
                listOfNotNull(
                    if (!opt.audioAvailable && !preferredAudioLanguage.isNullOrBlank()) "Other audio only" else opt.note,
                    need,
                    audioBadge,
                    s?.sizeLabel,
                    seedBadge,
                )
            }
            list += TrackChoice(
                label = label,
                detail = detailParts.joinToString(" · "),
                group = null,
                index = idx,
                selected = isTierSelected,
                targetStream = s,
                targetTier = opt.tier,
            )
        }

        // Power-user section: individual distinct releases in the current tier
        if (specificSources.size > 1) {
            specificSources.forEachIndexed { idx, s ->
                val q = s.qualityLabel.ifEmpty { "HD" }
                val need = s.estimatedBitrateKbps / 1000f
                val detailParts = listOfNotNull(
                    "${"%.0f".format(need)} Mbps",
                    s.audioLabel,
                    s.sizeLabel,
                    if (s.isHttpStream || s.isCached) "Instant"
                    else if (s.seeders > 0) "${s.seeders} seeds" else null,
                    s.name?.take(28) ?: s.title?.substringBefore("\n")?.take(28),
                )
                list += TrackChoice(
                    label = "Source ${idx + 1} · $q",
                    detail = detailParts.joinToString(" · ").takeIf { it.isNotBlank() },
                    group = null,
                    index = list.size,
                    selected = !isAutoAdaptive && s.sameSource(currentStream),
                    targetStream = s,
                    targetTier = QualityTier.fromResolution(s.resolution),
                )
            }
        }
        list
    }

    fun chooseAudio(index: Int) {
        val choice = audioChoices.getOrNull(index) ?: return

        // Case 1: An embedded track in the active container. Apply it straight
        // away, remember its language for future source switches, and mark it
        // as applied so the auto-select effect cannot undo this explicit pick
        // on the next tracks tick.
        if (choice.group != null) {
            applyAudioChoice(choice.group, choice.index)
            val lang = choice.targetLanguage
            preferredAudioLanguage = lang
            audioAppliedFor = "${currentStream.failKey()}|${lang.orEmpty()}"
            val name = choice.label.ifBlank { LanguageNames.displayName(lang) ?: "Audio" }
            hudNotification = "Audio: $name"
            return
        }

        // Case 2: A language chosen from source metadata.
        val target = choice.targetStream ?: return
        val lang = choice.targetLanguage ?: return
        val pseudo = lang.equals("Dual Audio", true) || lang.equals("Multi Audio", true)
        val pretty = LanguageNames.displayName(lang) ?: lang
        preferredAudioLanguage = lang
        autoDowngraded = false
        audioAppliedFor = null

        val actual = tracks.selectedAudioLanguage()
        val targetCanonical = LanguageNames.canonical(lang) ?: lang

        // 2a. The container already has a matching embedded track. Select it
        // immediately; do not switch source just because another source has a
        // nicer poster/score. This is the common "file is Telugu+Hindi" case.
        val embedded = if (pseudo) null else tracks.findAudioTrack(lang)
        if (embedded != null) {
            applyAudioChoice(embedded.first.mediaTrackGroup, embedded.second)
            audioAppliedFor = "${currentStream.failKey()}|$lang"
            hudNotification = "Audio: $pretty"
            return
        }

        // 2b. The active track is already that language (e.g. only one track
        // and it already matches), so there is nothing to change.
        if (!pseudo && actual != null && actual.equals(targetCanonical, true)) {
            audioAppliedFor = "${currentStream.failKey()}|$lang"
            hudNotification = "Audio: $pretty"
            return
        }

        val tracksLoaded = tracks.audioTrackRefs().isNotEmpty()
        val currentIsTarget = target.sameSource(currentStream)

        // 2c. The best source for the language is the one already playing, but
        // its embedded tracks are clearly another language. The source tag was
        // wrong; try the next source that advertises this language instead of
        // staying on the wrong audio or hopping to a random lower-scored file.
        if (currentIsTarget) {
            val multipleTracks = tracks.audioTrackRefs().size > 1
            val clearlyDifferent = multipleTracks && actual != null && !actual.equals(targetCanonical, true)
            if (!pseudo && clearlyDifferent) {
                val next = allStreams.audioCandidates(lang, networkKbps)
                    .firstOrNull {
                        !it.sameSource(currentStream) &&
                            it.failKey() !in failedStreamKeys &&
                            (it.infoHash.isNullOrBlank() || !torrentEngine.isKnownDead(it.infoHash!!))
                    }
                if (next != null) {
                    failedStreamKeys.add(currentStream.failKey())
                    autoSwitches = 0
                    savedPositionMs = exoPlayer.currentPosition.coerceAtLeast(positionMs)
                    hasStartedPlaying = false
                    hudNotification = "Switching to another $pretty source…"
                    currentStream = next
                    return
                }
                preferredAudioLanguage = null
                hudNotification = "$pretty audio is not available in this source"
                return
            }
            if (!tracksLoaded) {
                // Tracks have not arrived yet; the auto-select effect runs as
                // soon as they do.
                return
            }
            // Single/untagged track: accept it as the source's audio, which is
            // all the information available. Do not pretend anything changed.
            audioAppliedFor = "${currentStream.failKey()}|$lang"
            hudNotification = "Audio: $pretty"
            return
        }

        // 2d. Switch to the best source that genuinely advertises the language.
        // Auto/failover stays enabled so a dead source can recover to another
        // source of the same language.
        autoSwitches = 0
        savedPositionMs = exoPlayer.currentPosition.coerceAtLeast(positionMs)
        hasStartedPlaying = false
        val q = target.qualityLabel.ifEmpty { "HD" }
        val targetTier = QualityTier.fromResolution(target.resolution)
        val switchedTier = preferredQualityTier != QualityTier.AUTO && targetTier != preferredQualityTier
        val seeds = if (target.isHttpStream || target.isCached) " · Instant"
        else if (target.seeders > 0) " · ${target.seeders} seeds" else ""
        hudNotification = if (switchedTier) {
            "Switched to ${targetTier.shortLabel} for $pretty audio$seeds"
        } else {
            "Switching to $pretty audio · $q$seeds"
        }
        currentStream = target
    }

    fun chooseSubtitle(index: Int) {
        val choice = subtitleChoices.getOrNull(index) ?: return
        val builder = exoPlayer.trackSelectionParameters.buildUpon()
        if (choice.group == null) {
            exoPlayer.trackSelectionParameters = builder
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
            return
        }
        exoPlayer.trackSelectionParameters = builder
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(choice.group, choice.index))
            .build()
    }

    fun chooseQuality(index: Int) {
        val choice = qualityChoices.getOrNull(index) ?: return
        val tier = choice.targetTier ?: QualityTier.AUTO
        val chosen = choice.targetStream

        if (tier == QualityTier.AUTO) {
            preferredQualityTier = QualityTier.AUTO
            isAutoAdaptive = true
            autoDowngraded = false
            autoSwitches = 0
            val best = autoBest
            if (best != null && !best.sameSource(currentStream)) {
                savedPositionMs = exoPlayer.currentPosition.coerceAtLeast(positionMs)
                hasStartedPlaying = false
                hudNotification = "Quality: Auto · ${best.qualityLabel.ifEmpty { "best" }} for ${networkProfile.label()}"
                currentStream = best
            } else {
                hudNotification = "Quality: Auto (Adaptive)"
            }
            return
        }

        if (chosen == null) return
        preferredQualityTier = tier
        isAutoAdaptive = false
        autoDowngraded = true
        autoSwitches = 0

        // Check honestly whether the chosen tier preserves the viewer's audio language.
        val lang = preferredAudioLanguage
        val lostAudio = !lang.isNullOrBlank() && !lang.equals("Auto", true) && !chosen.hasAudio(lang)
        if (lostAudio) {
            preferredAudioLanguage = null
        }

        if (chosen.sameSource(currentStream)) {
            hudNotification = if (lostAudio) {
                "${tier.label} · $lang not available in this quality"
            } else {
                "Quality locked to ${tier.label}"
            }
            return
        }

        savedPositionMs = exoPlayer.currentPosition.coerceAtLeast(positionMs)
        hasStartedPlaying = false
        val seeds = if (chosen.isHttpStream || chosen.isCached) " · Instant"
        else if (chosen.seeders > 0) " · ${chosen.seeders} seeds" else ""
        hudNotification = if (lostAudio) {
            "${tier.label} · $lang unavailable in this quality$seeds"
        } else {
            "Switching to ${tier.label}$seeds"
        }
        currentStream = chosen
    }

    fun activateControl(control: Control) {
        when (control) {
            Control.Rewind -> seekBy(exoPlayer, -SEEK_STEP_MS)
            Control.Forward -> seekBy(exoPlayer, SEEK_STEP_MS)
            Control.Next -> {
                val callback = onNextEpisodeState.value ?: return
                nextCountdownSec = null
                onProgressState.value(exoPlayer.currentPosition.coerceAtLeast(maxPositionMs))
                exoPlayer.pause()
                callback()
                return
            }
            Control.PlayPause -> {
                if (exoPlayer.isPlaying) exoPlayer.pause() else {
                    if (exoPlayer.playbackState == Player.STATE_IDLE) exoPlayer.prepare()
                    exoPlayer.play()
                }
            }
            Control.Audio -> {
                panel = Panel.Audio
                // Prefer the embedded track that is actually playing; the
                // source-level language chip can also be selected.
                panelIndex = audioChoices.indexOfFirst { it.group != null && it.selected }
                    .takeIf { it >= 0 }
                    ?: audioChoices.indexOfFirst { it.selected }
                if (panelIndex < 0) panelIndex = 0
            }
            Control.Subtitles -> { panel = Panel.Subtitles; panelIndex = subtitleChoices.indexOfFirst { it.selected }.coerceAtLeast(0) }
            Control.Quality -> { panel = Panel.Quality; panelIndex = qualityChoices.indexOfFirst { it.selected }.coerceAtLeast(0) }
            Control.Speed -> { panel = Panel.Speed; panelIndex = SPEEDS.indexOfFirst { it == speed }.coerceAtLeast(0) }
            Control.Screen -> aspectIndex = (aspectIndex + 1) % ASPECT_MODES.size
        }
        overlayVisible = true
    }

    fun panelItems(): List<TrackChoice> = when (panel) {
        Panel.Audio -> audioChoices
        Panel.Subtitles -> subtitleChoices
        Panel.Quality -> qualityChoices
        Panel.Speed -> SPEEDS.mapIndexed { i, s ->
            TrackChoice("${s}×", if (s == 1f) "Normal" else null, null, i, s == speed)
        }
        Panel.None -> emptyList()
    }

    val loadingProgress: Float = remember(
        preparing,
        isBuffering,
        engineState.ready,
        engineState.peers,
        engineState.bufferProgress,
        resolvedUrl,
        bufferedMs,
        positionMs,
    ) {
        if (!preparing && !isBuffering) {
            1.0f
        } else if (isTorrent && !engineState.ready) {
            // Peer discovery & metadata phase: 6% to 40% based on connected peers
            (0.06f + (engineState.peers.toFloat() / 15f).coerceAtMost(1f) * 0.34f)
        } else if (isTorrent && resolvedUrl == null) {
            // Piece 0 / prefetch buffer phase: 40% to 80%
            0.40f + (engineState.bufferProgress * 0.40f)
        } else {
            // Initial media decode / rebuffering phase: 80% to 98%
            if (bufferedMs > positionMs) {
                val delta = bufferedMs - positionMs
                val pct = (delta.toFloat() / 2000f).coerceIn(0f, 1f)
                0.80f + (pct * 0.18f)
            } else {
                0.82f
            }
        }
    }

    val animatedProgress by animateFloatAsState(
        targetValue = loadingProgress.coerceIn(0.06f, 1f),
        animationSpec = tween(280, easing = LinearOutSlowInEasing),
        label = "loadingProgress",
    )

    ResponsiveScope {
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .focusRequester(focusRequester)
            .focusable()
            .onKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onKeyEvent false
                if (loadingNextEpisode) {
                    return@onKeyEvent ev.key != Key.Back && ev.key != Key.Escape
                }
                if (nextCountdownSec != null) {
                    return@onKeyEvent when (ev.key) {
                        Key.DirectionLeft -> { upNextFocusIndex = 0; true }
                        Key.DirectionRight -> { upNextFocusIndex = 1; true }
                        Key.DirectionCenter, Key.Enter -> {
                            if (upNextFocusIndex == 0) {
                                activateControl(Control.Next)
                            } else {
                                nextCancelled = true
                                nextCountdownSec = null
                                onEndedState.value()
                            }
                            true
                        }
                        Key.Back, Key.Escape -> {
                            nextCancelled = true
                            nextCountdownSec = null
                            onEndedState.value()
                            true
                        }
                        Key.MediaNext -> { activateControl(Control.Next); true }
                        else -> true
                    }
                }
                // Every key press resets the auto-hide timer
                // Back/Escape is handled specially below and does NOT set overlayVisible = true
                val isBackKey = ev.key == Key.Back || ev.key == Key.Escape
                if (!isBackKey) overlayVisible = true
                val items = panelItems()
                if (panel != Panel.None) {
                    // ── Panel is open: Up/Down navigate, OK selects, Back/Left closes ──
                    when (ev.key) {
                        Key.DirectionUp -> {
                            panelIndex = (panelIndex - 1).coerceAtLeast(0); true
                        }
                        Key.DirectionDown -> {
                            panelIndex = (panelIndex + 1).coerceAtMost(items.lastIndex.coerceAtLeast(0)); true
                        }
                        Key.DirectionCenter, Key.Enter -> {
                            when (panel) {
                                Panel.Audio -> chooseAudio(panelIndex)
                                Panel.Subtitles -> chooseSubtitle(panelIndex)
                                Panel.Quality -> chooseQuality(panelIndex)
                                Panel.Speed -> {
                                    val s = SPEEDS.getOrNull(panelIndex) ?: 1f
                                    exoPlayer.setPlaybackSpeed(s)
                                    speed = s
                                }
                                Panel.None -> Unit
                            }
                            panel = Panel.None
                            true
                        }
                        Key.DirectionLeft, Key.Back, Key.Escape -> {
                            panel = Panel.None; true
                        }
                        else -> true  // consume all keys while panel open
                    }
                } else {
                    // ── Normal playback mode ──
                    // seekFocused=true  → bottom seek bar row
                    // seekFocused=false → control button row
                    when (ev.key) {
                        Key.DirectionUp -> {
                            // Move focus from seekbar UP to control row
                            if (seekFocused) seekFocused = false
                            true
                        }
                        Key.DirectionDown -> {
                            // Move focus from control row DOWN to seekbar
                            if (!seekFocused) seekFocused = true
                            true
                        }
                        Key.DirectionLeft -> {
                            if (!seekFocused) {
                                // Navigate left through control buttons
                                val pos = visibleControls.indexOf(focusedControl).coerceAtLeast(0)
                                focusedControl = visibleControls[(pos - 1).coerceAtLeast(0)]
                            } else {
                                smartSeek(-1)
                            }
                            true
                        }
                        Key.DirectionRight -> {
                            if (!seekFocused) {
                                // Navigate right through control buttons
                                val pos = visibleControls.indexOf(focusedControl).coerceAtLeast(0)
                                focusedControl = visibleControls[(pos + 1).coerceAtMost(visibleControls.lastIndex)]
                            } else {
                                smartSeek(1)
                            }
                            true
                        }
                        Key.DirectionCenter, Key.Enter -> {
                            if (!seekFocused) {
                                // Activate the highlighted control button
                                activateControl(focusedControl)
                            } else {
                                // OK on seekbar = toggle play/pause
                                activateControl(Control.PlayPause)
                            }
                            true
                        }
                        Key.MediaPlayPause, Key.Spacebar -> { activateControl(Control.PlayPause); true }
                        Key.MediaPlay -> {
                            if (exoPlayer.playbackState == Player.STATE_IDLE) exoPlayer.prepare()
                            exoPlayer.play()
                            true
                        }
                        Key.MediaPause -> { exoPlayer.pause(); true }
                        Key.MediaStop -> {
                            onProgressState.value(exoPlayer.currentPosition.coerceAtLeast(maxPositionMs))
                            onBackState.value?.invoke()
                            true
                        }
                        Key.MediaRewind, Key.MediaStepBackward -> { smartSeek(-1); true }
                        Key.MediaFastForward, Key.MediaStepForward -> { smartSeek(1); true }
                        Key.MediaNext -> {
                            if (hasNextEpisode) {
                                activateControl(Control.Next)
                                true
                            } else {
                                false
                            }
                        }
                        Key.Back, Key.Escape -> {
                            // overlayVisible was NOT set to true for Back key (see above)
                            // If overlay is currently visible, hide it and consume; else let BackHandler exit
                            if (overlayVisible) {
                                overlayVisible = false
                                true
                            } else {
                                false  // let BackHandler handle exit
                            }
                        }
                        else -> false
                    }
                }
            }
    ) {
        AndroidView(
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exoPlayer
                    useController = false
                    keepScreenOn = true
                    // The controller is off, but PlayerView still installs a touch
                    // listener that swallows taps, which is why tapping the picture
                    // on a phone never revealed the deck. The transparent overlay
                    // below handles touch instead.
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    resizeMode = ASPECT_MODES[aspectIndex].first
                }
            },
            update = { view ->
                view.resizeMode = ASPECT_MODES[aspectIndex].first
            },
            modifier = Modifier.fillMaxSize(),
        )

        // Touch target for phones.
        //
        // This must be a sibling drawn *over* the AndroidView, not a modifier on
        // it: PlayerView is a real Android view that consumes touch events, so a
        // `pointerInput` attached to the AndroidView's Compose modifier never saw
        // the tap. Sitting on top of it, this layer receives the tap first.
        //
        // Deliberately transparent and without semantics, so it costs nothing on
        // a TV where only the remote is used.
        Box(
            Modifier
                .fillMaxSize()
                .pointerInput(Unit) {
                    detectTapGestures(
                        onTap = {
                            if (panel != Panel.None) {
                                panel = Panel.None
                            } else if (!overlayVisible) {
                                overlayVisible = true
                            } else {
                                // Second tap on the picture toggles playback, which
                                // is the convention on every mobile player.
                                activateControl(Control.PlayPause)
                            }
                        },
                    )
                },
        )

        // Title + status + Back button, top left (stays visible while preparing so
        // touch/mouse users can always leave a loading screen).
        AnimatedVisibility(
            visible = (overlayVisible || preparing) && error == null,
            enter = fadeIn(animationSpec = tween(300, easing = FastOutSlowInEasing)),
            exit = fadeOut(animationSpec = tween(300, easing = FastOutSlowInEasing)),
            modifier = Modifier.align(Alignment.TopStart),
        ) {
            val m = uiMetrics()
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(listOf(Color(0xCC000000), Color.Transparent))
                    )
                    .padding(horizontal = m.d(20.dp), vertical = m.d(11.dp)),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    Modifier
                        .size(m.d(34.dp))
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.14f))
                        .border(m.d(1.dp), Color.White.copy(alpha = 0.25f), CircleShape)
                        .clickable { onBackState.value() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = Color.White,
                        modifier = Modifier.size(m.d(18.dp)),
                    )
                }
                Spacer(Modifier.width(m.d(12.dp)))
                Column(Modifier.weight(1f)) {
                    Text(
                        title ?: currentStream.displayName,
                        color = OnBg,
                        fontSize = m.f(15f),
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val format = tracks.videoFormat()
                    val audio = tracks.selectedAudioFormat()
                    if (format != null || audio != null || isTorrent) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            videoBadge(format, audio)?.let { label ->
                                Text(
                                    label,
                                    color = Accent,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(Accent.copy(alpha = 0.14f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(
                                // Download throughput is the meaningful health figure
                                // here. Torrent "progress" is completion of the whole
                                // file, so a feature that is streaming perfectly still
                                // reads 0% - which looked like a fault on screen.
                                if (isTorrent) {
                                    val mbps = engineState.downloadRate / 1024f / 1024f
                                    "%.1f MB/s  /  %d peers".format(mbps, engineState.peers)
                                } else {
                                    "Screen: ${ASPECT_MODES[aspectIndex].second}"
                                },
                                color = Muted,
                                fontSize = 12.sp,
                            )
                        }
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = (preparing || isBuffering) && error == null,
            enter = fadeIn(animationSpec = tween(250, easing = FastOutSlowInEasing)),
            exit = fadeOut(animationSpec = tween(250, easing = FastOutSlowInEasing)),
            modifier = Modifier.align(Alignment.Center),
        ) {
            DigiXProgressLogo(progress = animatedProgress)
        }

        AnimatedVisibility(
            visible = !isPlaying && !isBuffering && error == null && !preparing,
            enter = fadeIn(animationSpec = tween(300, easing = FastOutSlowInEasing)),
            exit = fadeOut(animationSpec = tween(300, easing = FastOutSlowInEasing)),
            modifier = Modifier.align(Alignment.Center),
        ) {
            Box(
                Modifier
                    .size(88.dp)
                    .clip(RoundedCornerShape(50))
                    .background(Color.Black.copy(alpha = 0.55f))
                    .clickable { exoPlayer.play() },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = "Play", tint = Color.White, modifier = Modifier.size(44.dp))
            }
        }

        // Bottom control deck - fully transparent, viewport-adaptive.
        AnimatedVisibility(
            visible = overlayVisible && !preparing && error == null,
            enter = fadeIn(animationSpec = tween(300, easing = FastOutSlowInEasing)),
            exit = fadeOut(animationSpec = tween(300, easing = FastOutSlowInEasing)),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            val m = uiMetrics()
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            listOf(Color.Transparent, Color(0x59000000), Color(0x8C000000))
                        )
                    )
                    .padding(
                        start = m.d(20.dp),
                        end = m.d(20.dp),
                        top = m.d(9.dp),
                        bottom = m.d(7.dp),
                    ),
            ) {
                // Timeline row: elapsed on the left, remaining on the right, and
                // the scrubber taking whatever space is left. Previously the
                // clock was appended after eight fixed-width buttons, which is
                // why it was clipped off the edge on narrower panels.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        clock(positionMs),
                        color = OnBg,
                        fontSize = m.f(10.5f),
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                    Box(Modifier.weight(1f).padding(horizontal = m.d(9.dp))) {
                        SeekBar(
                            positionMs = positionMs,
                            durationMs = durationMs,
                            bufferedMs = bufferedMs,
                            focused = seekFocused,
                            onSeek = { targetMs ->
                                exoPlayer.seekTo(targetMs)
                                positionMs = targetMs
                            },
                            onSeekStart = { seekFocused = true; overlayVisible = true },
                            onSeekEnd = { seekFocused = false },
                        )
                    }
                    Text(
                        if (durationMs > 0) clock(durationMs) else "--:--",
                        color = OnBg.copy(alpha = 0.62f),
                        fontSize = m.f(10.5f),
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                    )
                }

                Spacer(Modifier.height(m.d(6.dp)))
                //
                // Two clusters, pushed to opposite ends: transport on the left
                // (where the eye starts), settings on the right.
                //
                // The settings used to be a FlowRow, which wrapped onto a second
                // and third line once the panel narrowed — the deck then covered
                // a large slice of the picture, which is the opposite of the
                // point. They are one horizontally scrollable line instead, so the
                // deck keeps a fixed, short height on every device.
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Transport cluster: rewind, play, forward. Icon-only circles
                    // read instantly and cost a fraction of the old three-line cards.
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(m.d(6.dp)),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TransportButton(
                            icon = Icons.Filled.Replay10,
                            label = "Back 10 seconds",
                            selected = overlayVisible && !seekFocused && focusedControl == Control.Rewind,
                            onClick = {
                                seekFocused = false
                                focusedControl = Control.Rewind
                                activateControl(Control.Rewind)
                            },
                        )
                        TransportButton(
                            icon = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                            label = if (isPlaying) "Pause" else "Play",
                            primary = true,
                            selected = overlayVisible && !seekFocused && focusedControl == Control.PlayPause,
                            onClick = {
                                seekFocused = false
                                focusedControl = Control.PlayPause
                                activateControl(Control.PlayPause)
                            },
                        )
                        TransportButton(
                            icon = Icons.Filled.Forward10,
                            label = "Forward 10 seconds",
                            selected = overlayVisible && !seekFocused && focusedControl == Control.Forward,
                            onClick = {
                                seekFocused = false
                                focusedControl = Control.Forward
                                activateControl(Control.Forward)
                            },
                        )
                        if (hasNextEpisode) {
                            DeckPill(
                                icon = Icons.Filled.SkipNext,
                                label = "Next episode",
                                value = "Next $nextEpisodeLabel",
                                index = Control.Next.ordinal,
                                controlIndex = controlIndex,
                                active = overlayVisible && !seekFocused,
                                onClick = {
                                    seekFocused = false
                                    focusedControl = Control.Next
                                    activateControl(Control.Next)
                                },
                            )
                        }
                    }

                    Spacer(Modifier.weight(1f))

                    // Settings cluster: one pill per setting, showing its current
                    // value in plain words ("Audio English", "Quality 1080p").
                    // Single scrollable line, so it can never grow the deck's height.
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(m.d(6.dp)),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .horizontalScroll(rememberScrollState()),
                    ) {
                        DeckPill(
                            icon = Icons.Filled.VolumeUp,
                            label = "Audio",
                            value = shortAudio(audioChoices, preferredAudioLanguage),
                            index = Control.Audio.ordinal,
                            controlIndex = controlIndex,
                            active = overlayVisible && !seekFocused,
                            onClick = {
                                seekFocused = false
                                focusedControl = Control.Audio
                                activateControl(Control.Audio)
                            },
                        )
                        DeckPill(
                            icon = Icons.Filled.Subtitles,
                            label = "Subtitles",
                            value = shortSubtitle(subtitleChoices),
                            index = Control.Subtitles.ordinal,
                            controlIndex = controlIndex,
                            active = overlayVisible && !seekFocused,
                            onClick = {
                                seekFocused = false
                                focusedControl = Control.Subtitles
                                activateControl(Control.Subtitles)
                            },
                        )
                        DeckPill(
                            icon = Icons.Filled.HighQuality,
                            label = "Quality",
                            value = shortQuality(currentStream, tracks),
                            index = Control.Quality.ordinal,
                            controlIndex = controlIndex,
                            active = overlayVisible && !seekFocused,
                            onClick = {
                                seekFocused = false
                                focusedControl = Control.Quality
                                activateControl(Control.Quality)
                            },
                        )
                        DeckPill(
                            icon = androidx.compose.material.icons.Icons.Filled.Speed,
                            label = "Speed",
                            value = "${trimSpeed(speed)}x",
                            index = Control.Speed.ordinal,
                            controlIndex = controlIndex,
                            active = overlayVisible && !seekFocused,
                            onClick = {
                                seekFocused = false
                                focusedControl = Control.Speed
                                activateControl(Control.Speed)
                            },
                        )
                        DeckPill(
                            icon = Icons.Filled.AspectRatio,
                            label = "Screen",
                            value = ASPECT_MODES[aspectIndex].second,
                            index = Control.Screen.ordinal,
                            controlIndex = controlIndex,
                            active = overlayVisible && !seekFocused,
                            onClick = {
                                seekFocused = false
                                focusedControl = Control.Screen
                                activateControl(Control.Screen)
                            },
                        )
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = panel != Panel.None,
            enter = fadeIn(animationSpec = tween(300, easing = FastOutSlowInEasing)),
            exit = fadeOut(animationSpec = tween(300, easing = FastOutSlowInEasing)),
            modifier = Modifier.align(Alignment.CenterEnd).padding(end = uiMetrics().d(24.dp)),
        ) {
            OptionsPanel(
                title = when (panel) {
                    Panel.Audio -> "Audio Languages & Tracks"
                    Panel.Subtitles -> "Subtitles"
                    Panel.Quality -> "Stream Quality"
                    Panel.Speed -> "Playback speed"
                    Panel.None -> ""
                },
                items = panelItems(),
                selectedIndex = panelIndex,
                onSelect = { idx ->
                    panelIndex = idx
                    when (panel) {
                        Panel.Audio -> chooseAudio(idx)
                        Panel.Subtitles -> chooseSubtitle(idx)
                        Panel.Quality -> chooseQuality(idx)
                        Panel.Speed -> {
                            val s = SPEEDS.getOrNull(idx) ?: 1f
                            exoPlayer.setPlaybackSpeed(s)
                            speed = s
                        }
                        Panel.None -> Unit
                    }
                    panel = Panel.None
                },
            )
        }

        // Floating HUD Notification Banner (Top Center)
        AnimatedVisibility(
            visible = hudNotification != null,
            enter = fadeIn(animationSpec = tween(200)),
            exit = fadeOut(animationSpec = tween(400)),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 26.dp),
        ) {
            hudNotification?.let { msg ->
                val hm = uiMetrics()
                Box(
                    Modifier
                        .clip(RoundedCornerShape(hm.d(20.dp)))
                        .background(Color(0xEE141414))
                        .padding(horizontal = hm.d(18.dp), vertical = hm.d(9.dp)),
                ) {
                    Text(
                        msg,
                        color = Color.White,
                        fontSize = hm.f(12f),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = nextCountdownSec != null && !loadingNextEpisode && hasNextEpisode,
            enter = fadeIn(animationSpec = tween(250, easing = FastOutSlowInEasing)),
            exit = fadeOut(animationSpec = tween(200, easing = FastOutSlowInEasing)),
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = uiMetrics().d(24.dp), bottom = uiMetrics().d(84.dp)),
        ) {
            val sec = nextCountdownSec ?: 0
            val um = uiMetrics()
            Column(
                Modifier
                    .widthIn(min = um.d(240.dp), max = um.d(320.dp))
                    .clip(RoundedCornerShape(um.d(14.dp)))
                    .background(Color(0xF0141414))
                    .border(um.d(1.dp), Color.White.copy(alpha = 0.16f), RoundedCornerShape(um.d(14.dp)))
                    .padding(horizontal = um.d(16.dp), vertical = um.d(14.dp)),
            ) {
                Text(
                    "Up next · ${nextEpisodeLabel.orEmpty()}",
                    color = Color.White,
                    fontSize = um.f(14f),
                    fontWeight = FontWeight.Bold,
                )
                Spacer(Modifier.height(um.d(3.dp)))
                Text(
                    "Playing in ${sec}s",
                    color = Muted,
                    fontSize = um.f(11.5f),
                )
                Spacer(Modifier.height(um.d(11.dp)))
                Row(horizontalArrangement = Arrangement.spacedBy(um.d(8.dp))) {
                    ControlChip(
                        label = "Play now",
                        selected = upNextFocusIndex == 0,
                        onClick = {
                            upNextFocusIndex = 0
                            activateControl(Control.Next)
                        },
                    )
                    ControlChip(
                        label = "Cancel",
                        selected = upNextFocusIndex == 1,
                        onClick = {
                            nextCancelled = true
                            nextCountdownSec = null
                            onEndedState.value()
                        },
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = loadingNextEpisode,
            enter = fadeIn(animationSpec = tween(200)),
            exit = fadeOut(animationSpec = tween(200)),
        ) {
            val lm = uiMetrics()
            Box(
                Modifier.fillMaxSize().background(Color(0xD9000000)),
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    DigiXProgressLogo(progress = 0.35f)
                    Spacer(Modifier.height(lm.d(12.dp)))
                    Text(
                        "Loading ${nextEpisodeLabel ?: "next episode"}…",
                        color = Color.White,
                        fontSize = lm.f(13.5f),
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }

        AnimatedVisibility(
            visible = error != null,
            enter = fadeIn(animationSpec = tween(300, easing = FastOutSlowInEasing)),
            exit = fadeOut(animationSpec = tween(300, easing = FastOutSlowInEasing)),
        ) {
            error?.let {
                val em = uiMetrics()
                Box(
                    Modifier.fillMaxSize().background(Color(0xF2000000)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(
                        Modifier
                            .widthIn(max = em.d(400.dp))
                            .fillMaxWidth(0.86f)
                            .padding(horizontal = em.d(22.dp), vertical = em.d(18.dp)),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(it, color = OnBg, fontSize = em.f(15f), maxLines = 3, overflow = TextOverflow.Ellipsis)
                        Spacer(Modifier.height(em.d(16.dp)))
                        Row(horizontalArrangement = Arrangement.spacedBy(em.d(10.dp))) {
                            val hasAlt = allStreams.any { s ->
                                !s.sameSource(currentStream) && s.failKey() !in failedStreamKeys
                            }
                            if (hasAlt) {
                                ControlChip(
                                    label = "Try next source",
                                    selected = true,
                                    onClick = {
                                        failedStreamKeys.add(currentStream.failKey())
                                        autoSwitches = 0
                                        val alt = nextFallback(preferFallback = true)
                                            ?: allStreams.firstOrNull { s -> s.failKey() !in failedStreamKeys }
                                        if (alt != null) {
                                            error = null
                                            isBuffering = true
                                            retries = 0
                                            currentStream = alt
                                        } else {
                                            onBackState.value()
                                        }
                                    },
                                )
                            }
                            ControlChip(
                                label = "Back",
                                selected = !hasAlt,
                                onClick = { onBackState.value() },
                            )
                        }
                    }
                }
            }
        }
    }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SeekBar(
    positionMs: Long,
    durationMs: Long,
    bufferedMs: Long,
    focused: Boolean,
    onSeek: (Long) -> Unit,
    onSeekStart: () -> Unit,
    onSeekEnd: () -> Unit,
) {
    val progress = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    val buffered = if (durationMs > 0) (bufferedMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    var dragging by remember { mutableStateOf(false) }
    val dragProgress = remember { mutableStateOf(progress) }
    var widthPx by remember { mutableStateOf(0f) }
    val density = LocalDensity.current

    Box(
        Modifier
            .fillMaxWidth()
            .height(if (focused || dragging) 10.dp else 5.dp)
            .clip(RoundedCornerShape(7.dp))
            .background(Color.White.copy(alpha = if (focused || dragging) 0.32f else 0.20f))
            .onGloballyPositioned { coords ->
                widthPx = coords.size.width.toFloat()
            }
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = {
                        dragging = true
                        dragProgress.value = progress
                        onSeekStart()
                    },
                    onDrag = { change, _ ->
                        change.consumeAllChanges()
                        val dx = change.positionChange().x
                        val newProgress = (dragProgress.value + dx / widthPx).coerceIn(0f, 1f)
                        dragProgress.value = newProgress
                    },
                    onDragEnd = {
                        dragging = false
                        val targetMs = (dragProgress.value * durationMs).toLong()
                        onSeek(targetMs)
                        onSeekEnd()
                    },
                )
            }
            .pointerInput(Unit) {
                detectTapGestures(
                    onTap = { offset ->
                        val tapProgress = (offset.x / widthPx).coerceIn(0f, 1f)
                        val targetMs = (tapProgress * durationMs).toLong()
                        onSeek(targetMs)
                    }
                )
            }
    ) {
        Box(
            Modifier
                .fillMaxWidth(buffered)
                .fillMaxHeight()
                .background(Color.White.copy(alpha = 0.30f)),
        )
        Box(
            Modifier
                .fillMaxWidth(if (dragging) dragProgress.value else progress)
                .fillMaxHeight()
                .clip(RoundedCornerShape(7.dp))
                .background(Accent),
        )
        // Thumb indicator when dragging
        if (dragging) {
            val thumbOffset = with(density) { (dragProgress.value * widthPx - 7.dp.toPx()) }
            Box(
                Modifier
                    .fillMaxWidth()
                    .align(androidx.compose.ui.Alignment.CenterStart)
                    .graphicsLayer { translationX = thumbOffset },
            ) {
                Box(
                    Modifier
                        .size(14.dp)
                        .clip(RoundedCornerShape(50))
                        .background(Accent)
                )
            }
        }
    }
}

/**
 * Digi X brand loading indicator:
 * - Liquid vertical fill: the DX mark fills from bottom to top as percent progress.
 * - Clean percentage progress only (no technical clutter, peers, or speed info).
 */
@Composable
private fun DigiXProgressLogo(
    progress: Float,
    modifier: Modifier = Modifier,
) {
    val fillFraction = progress.coerceIn(0f, 1f)
    val pct = (fillFraction * 100).toInt().coerceIn(1, 100)

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier.size(108.dp),
            contentAlignment = Alignment.Center,
        ) {
            // 1. Dim translucent base silhouette of the X logo
            Icon(
                painter = painterResource(R.drawable.ic_launcher_foreground),
                contentDescription = "Loading",
                tint = Color(0x35FFFFFF),
                modifier = Modifier.fillMaxSize(),
            )

            // 2. Liquid vertical fill: clips the mark from bottom to top
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .drawWithContent {
                        clipRect(
                            left = 0f,
                            top = size.height * (1f - fillFraction),
                            right = size.width,
                            bottom = size.height,
                        ) {
                            this@drawWithContent.drawContent()
                        }
                    }
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_launcher_foreground),
                    contentDescription = null,
                    tint = Color.Unspecified, // Keeps the DX mark's own tones
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        Spacer(Modifier.height(14.dp))

        // Clean percentage progress - no detailed technical clutter
        Text(
            text = "$pct%",
            color = Color.White,
            fontSize = 18.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 1.sp,
        )
    }
}

@Composable
private fun ControlChip(label: String, selected: Boolean, onClick: () -> Unit) {
    // Accent-filled surfaces draw black glyphs when the accent is light.
    val m = uiMetrics()
    val bg = if (selected) {
        Accent
    } else {
        Color(0x44FFFFFF)
    }
    Box(
        Modifier
            .clip(RoundedCornerShape(m.d(18.dp)))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = m.d(11.dp), vertical = m.d(5.dp)),
    ) {
        Text(
            label,
            color = if (selected) OnAccent else Color.White,
            fontSize = m.f(11f),
            fontWeight = if (selected) FontWeight.Bold else FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun OptionsPanel(
    title: String,
    items: List<TrackChoice>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val listState = rememberLazyListState()

    LaunchedEffect(selectedIndex) {
        if (selectedIndex in 0..items.lastIndex) {
            listState.animateScrollToItem(selectedIndex)
        }
    }

    val m = uiMetrics()
    Column(
        modifier
            // A fixed 380dp panel hangs off the edge of a phone in portrait.
            .widthIn(max = m.d(380.dp))
            .fillMaxWidth(0.92f)
            .clip(RoundedCornerShape(m.d(18.dp)))
            .background(Color(0xF5141414))
            .border(m.d(1.dp), Color.White.copy(alpha = 0.12f), RoundedCornerShape(m.d(18.dp)))
            .padding(vertical = m.d(16.dp)),
    ) {
        Text(
            title,
            color = Color.White,
            fontSize = m.f(15f),
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(horizontal = m.d(18.dp), vertical = m.d(6.dp)),
        )
        Spacer(Modifier.height(m.d(5.dp)))
        if (items.isEmpty()) {
            Text(
                "Nothing available for this source",
                color = Muted,
                fontSize = m.f(12f),
                modifier = Modifier.padding(horizontal = m.d(18.dp), vertical = m.d(9.dp)),
            )
        }
        LazyColumn(
            state = listState,
            modifier = Modifier.heightIn(max = m.d(420.dp)),
        ) {
            itemsIndexed(items, key = { idx, item -> "$idx-${item.label}" }) { index, item ->
                val cursorHere = index == selectedIndex
                val rowModifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = m.d(11.dp), vertical = m.d(3.dp))
                    .clip(RoundedCornerShape(m.d(11.dp)))
                    .then(
                        if (cursorHere) {
                            Modifier
                                .background(Brush.horizontalGradient(listOf(Color(0x38FFFFFF), Color(0x1CFFFFFF))))
                                .border(m.d(1.dp), Color.White.copy(alpha = 0.55f), RoundedCornerShape(m.d(11.dp)))
                        } else {
                            Modifier
                        }
                    )
                    .clickable { onSelect(index) }
                    .padding(horizontal = m.d(13.dp), vertical = m.d(9.dp))

                Row(
                    modifier = rowModifier,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            item.label,
                            color = if (cursorHere || item.selected) Color.White else Color(0xFFCCCCCC),
                            fontSize = m.f(13f),
                            fontWeight = if (cursorHere || item.selected) FontWeight.Bold else FontWeight.Normal,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        item.detail?.let {
                            Text(
                                it,
                                color = if (cursorHere) Color(0xFFDADADA) else Muted,
                                fontSize = m.f(10.5f),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    // Checkmark shows strictly on the active selection, not the cursor row.
                    if (item.selected) {
                        Spacer(Modifier.width(m.d(8.dp)))
                        Icon(
                            Icons.Filled.Check,
                            contentDescription = "Active",
                            tint = BrandAccent,
                            modifier = Modifier.size(m.d(15.dp)),
                        )
                    }
                }
            }
        }
    }
}

private fun seekBy(player: Player, deltaMs: Long) {
    val target = (player.currentPosition + deltaMs).coerceIn(0, (player.duration.takeIf { it > 0 } ?: Long.MAX_VALUE))
    player.seekTo(target)
}

private fun trackChoices(tracks: Tracks, type: Int, fallback: String): List<TrackChoice> {
    val out = mutableListOf<TrackChoice>()
    tracks.groups.filter { it.type == type }.forEach { group ->
        for (i in 0 until group.length) {
            if (!runCatching { group.isTrackSupported(i) }.getOrDefault(true)) continue
            val format = group.getTrackFormat(i)
            val label = format.label?.takeIf { it.isNotBlank() }
                ?: LanguageNames.displayName(format.language)
                ?: "$fallback ${out.size + 1}"
            val detail = listOfNotNull(
                format.language?.let { LanguageNames.displayName(it) ?: it.uppercase() },
                format.channelCount.takeIf { type == C.TRACK_TYPE_AUDIO && it > 0 }?.let { "${it} ch" },
                format.codecs?.split('.')?.firstOrNull()?.uppercase(),
            ).distinct().joinToString(" · ").takeIf { it.isNotBlank() }
            out += TrackChoice(
                label = label,
                detail = detail,
                group = group.mediaTrackGroup,
                index = i,
                selected = runCatching { group.isTrackSelected(i) }.getOrDefault(false),
                targetLanguage = LanguageNames.canonical(format.language)
                    ?: LanguageNames.fromLabel(format.label),
            )
        }
    }
    return out
}

/**
 * Round transport control: rewind / play / forward.
 *
 * Icon only by design. These three actions are universally understood as vectors,
 * so a text label underneath only added height. A circular hit area also reads
 * more like a premium player than a rectangular card.
 */
@Composable
private fun TransportButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    onClick: () -> Unit,
    primary: Boolean = false,
    selected: Boolean = false,
) {
    val m = uiMetrics()
    var focused by remember { mutableStateOf(false) }
    val diameter = m.d(if (primary) 37.dp else 30.dp)
    val lit = focused || selected
    val scale by animateFloatAsState(
        targetValue = if (lit) 1.08f else 1f,
        animationSpec = tween(150, easing = FastOutSlowInEasing),
        label = "transportScale$label",
    )
    val wash by animateFloatAsState(
        targetValue = if (lit) 0.24f else if (primary) 0.13f else 0.07f,
        animationSpec = tween(150, easing = FastOutSlowInEasing),
        label = "transportWash$label",
    )
    val ring by animateFloatAsState(
        targetValue = if (lit) 0.5f else 0f,
        animationSpec = tween(150, easing = FastOutSlowInEasing),
        label = "transportRing$label",
    )

    Box(
        modifier = Modifier
            .graphicsLayer(scaleX = scale, scaleY = scale)
            .size(diameter)
            .clip(CircleShape)
            .background(Color.White.copy(alpha = wash))
            .border(m.d(1.dp), Color.White.copy(alpha = ring), CircleShape)
            .onFocusChanged { focused = it.isFocused }
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = Color.White,
            modifier = Modifier.size(m.d(if (primary) 19.dp else 16.dp)),
        )
    }
}

/**
 * One-line settings pill: an icon followed by the current value in plain words.
 *
 * "Audio English", "Quality 1080p", "Speed 1.0x" - the value is what the viewer
 * actually wants to know, so the setting's name is carried by the icon and the
 * accessible description rather than by a third line of text.
 */
@Composable
private fun DeckPill(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    value: String?,
    index: Int?,
    controlIndex: Int,
    active: Boolean,
    onClick: () -> Unit,
) {
    val m = uiMetrics()
    val selected = active && index != null && controlIndex == index
    val scale by animateFloatAsState(
        targetValue = if (selected) 1.05f else 1f,
        animationSpec = tween(150, easing = FastOutSlowInEasing),
        label = "pillScale$label",
    )
    val wash by animateFloatAsState(
        targetValue = if (selected) 0.18f else 0f,
        animationSpec = tween(150, easing = FastOutSlowInEasing),
        label = "pillWash$label",
    )
    val fg by animateColorAsState(
        targetValue = if (selected) Color.White else Color.White.copy(alpha = 0.78f),
        animationSpec = tween(150, easing = FastOutSlowInEasing),
        label = "pillFg$label",
    )

    Row(
        modifier = Modifier
            .graphicsLayer(scaleX = scale, scaleY = scale)
            .clip(RoundedCornerShape(50))
            .background(Color.White.copy(alpha = wash))
            .border(
                m.d(1.dp),
                Color.White.copy(alpha = if (selected) 0.45f else 0f),
                RoundedCornerShape(50),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = m.d(8.dp), vertical = m.d(4.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = fg.copy(alpha = 0.75f),
            modifier = Modifier.size(m.d(13.dp)),
        )
        if (!value.isNullOrBlank()) {
            Spacer(Modifier.width(m.d(4.dp)))
            Text(
                text = value,
                color = fg,
                fontSize = m.f(10f),
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Compact current-audio name for the control deck ("English", "Hindi", "Default"). */
private fun shortAudio(choices: List<TrackChoice>, preferred: String?): String {
    // Prefer the embedded track that is actually selected; a source-level chip
    // can be highlighted in parallel, but the container is the ground truth.
    val picked = choices.firstOrNull { it.group != null && it.selected }?.label
        ?: choices.firstOrNull { it.selected }?.label
        ?: preferred?.let { LanguageNames.displayName(it) }
        ?: "Default"
    return picked.take(12)
}

private fun subtitleLabel(choices: List<TrackChoice>): String =
    choices.firstOrNull { it.selected }?.label ?: "Off"

/** Compact subtitle state ("Off", "English"). */
private fun shortSubtitle(choices: List<TrackChoice>): String {
    val picked = choices.firstOrNull { it.selected }?.label ?: return "Off"
    return picked.take(12)
}

/** Live resolution from the decoder when available, else the stream's own label. */
private fun shortQuality(stream: Stream, tracks: Tracks): String {
    val height = tracks.videoFormat()?.height ?: 0
    return when {
        height >= 2000 -> "4K"
        height >= 1000 -> "1080p"
        height >= 700 -> "720p"
        height > 0 -> "${height}p"
        else -> stream.qualityLabel.ifEmpty { "Auto" }.take(10)
    }
}

private fun Tracks.videoFormat(): androidx.media3.common.Format? {
    val group = groups.firstOrNull { it.type == C.TRACK_TYPE_VIDEO && it.isSelected } ?: return null
    for (i in 0 until group.length) {
        if (runCatching { group.isTrackSelected(i) }.getOrDefault(false)) {
            return group.getTrackFormat(i)
        }
    }
    return null
}

private fun Tracks.selectedAudioFormat(): androidx.media3.common.Format? {
    val group = groups.firstOrNull { it.type == C.TRACK_TYPE_AUDIO && it.isSelected } ?: return null
    for (i in 0 until group.length) {
        if (runCatching { group.isTrackSelected(i) }.getOrDefault(false)) {
            return group.getTrackFormat(i)
        }
    }
    return null
}

/** "4K · DD+ · 5.1" — the badge that tells you the panel is getting the good stuff. */
private fun videoBadge(
    video: androidx.media3.common.Format?,
    audio: androidx.media3.common.Format?,
): String? {
    val height = video?.height ?: 0
    val res = when {
        height >= 2000 -> "4K"
        height >= 1000 -> "1080p"
        height >= 700 -> "720p"
        height > 0 -> "${height}p"
        else -> null
    }
    val codecName = audio?.codecs?.uppercase()?.let { codec ->
        when {
            codec.contains("EAC3") || codec.contains("EC-3") -> "DD+"
            codec.contains("AC3") || codec.contains("AC-3") -> "DD"
            codec.contains("TRUEHD") -> "TrueHD"
            codec.contains("DTS") -> "DTS"
            codec.contains("FLAC") -> "FLAC"
            codec.contains("OPUS") -> "Opus"
            codec.contains("AAC") -> "AAC"
            else -> null
        }
    }
    val channels = audio?.channelCount?.takeIf { it > 2 }?.let { n ->
        when (n) {
            6 -> "5.1"
            8 -> "7.1"
            else -> "${n}ch"
        }
    }
    return listOfNotNull(res, codecName, channels).joinToString(" · ").takeIf { it.isNotBlank() }
}

private fun trimSpeed(value: Float): String =
    if (value == value.toInt().toFloat()) "${value.toInt()}.0" else value.toString()


/**
 * Format a media position/duration as `H:MM:SS` or `MM:SS`.
 *
 * The hours component must be included: the old version computed minutes as
 * `total % 3600`, which silently dropped whole hours and rendered a 2h07m film
 * as "06:07" - a runtime that looked plainly wrong.
 */
private fun clock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
}

/**
 * Minimal transparent text button — iPhone camera style.
 * No background chip, just the text label with subtle focus scaling.
 */
@Composable
private fun IconButton(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val scale by animateFloatAsState(
        targetValue = if (selected) 1.12f else 1f,
        animationSpec = tween(150, easing = FastOutSlowInEasing),
        label = "iconScale$label",
    )
    val tint by animateColorAsState(
        targetValue = if (selected) Color.White else Color(0xFF888888),
        animationSpec = tween(150, easing = FastOutSlowInEasing),
        label = "iconTint$label",
    )

    Column(
        modifier = Modifier
            .graphicsLayer(scaleX = scale, scaleY = scale)
            .clickable(onClick = onClick),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            color = tint,
            fontSize = 16.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            maxLines = 1,
        )
    }
}
