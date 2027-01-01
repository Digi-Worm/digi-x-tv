package dev.digi.digix.ui

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.Icons.Default
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInParent
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import dev.digi.digix.DigiXApp
import dev.digi.digix.cast.CastController
import dev.digi.digix.cast.CastReceiverHub
import dev.digi.digix.data.CastRequest
import dev.digi.digix.data.Stream
import dev.digi.digix.data.Video
import dev.digi.digix.data.episodeProgressKey
import dev.digi.digix.data.findNextEpisode
import dev.digi.digix.data.formatEpisodeLabel
import dev.digi.digix.ui.cast.CastSheet
import dev.digi.digix.ui.player.PlayerScreen
import dev.digi.digix.ui.screens.AddonsScreen
import dev.digi.digix.ui.screens.DetailScreen
import dev.digi.digix.ui.screens.HomeScreen
import dev.digi.digix.ui.screens.LibraryScreen
import dev.digi.digix.ui.screens.SearchScreen
import dev.digi.digix.ui.screens.SettingsScreen
import dev.digi.digix.ui.theme.*
import dev.digi.digix.ui.theme.ResponsiveScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private enum class Tab(val label: String, val icon: androidx.compose.ui.graphics.vector.ImageVector) {
    Search("Search", Icons.Default.Search),
    Home("Home", Icons.Default.Home),
    Library("My List", Icons.Default.Bookmark),
    Addons("Addons", Icons.Default.Apps),
    Settings("Settings", Icons.Default.Settings),
}

/**
 * Soft vertical scrim behind the floating chrome.
 *
 * Kept deliberately faint: the tab row should read as a translucent layer over
 * the page, not as a dark band. Content scrolls underneath and stays visible.
 */
private val HeaderScrim = Brush.verticalGradient(
    0f to Color(0x8C0E0E0E),
    0.5f to Color(0x3D0E0E0E),
    1f to Color.Transparent,
)

/** tvOS top bar: wordmark on the left, quiet clock on the right, no heavy chrome. */
@Composable
private fun AppleTopBar() {
    val m = uiMetrics()
    // Tick once a minute. The previous `remember { LocalDateTime.now() }` evaluated
    // exactly once at composition, so the clock froze at whatever time the app was
    // opened and showed a stale time for the whole session.
    var time by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        val fmt = java.time.format.DateTimeFormatter.ofPattern("HH:mm")
        while (true) {
            time = java.time.LocalTime.now().format(fmt)
            // Sleep until the top of the next minute so the display never lags
            // behind the wall clock by more than a few milliseconds.
            val now = java.time.LocalTime.now()
            delay(((60 - now.second) * 1000L - now.nano / 1_000_000L + 50L).coerceAtLeast(500L))
        }
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = m.d(TvDimens.contentStart), end = m.d(TvDimens.contentStart), top = m.d(18.dp), bottom = m.d(6.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = "DIGI X TV",
            color = Color.White,
            fontSize = m.f(15f),
            fontWeight = FontWeight.Black,
            letterSpacing = m.f(2.5f),
        )
        Spacer(Modifier.weight(1f))
        Text(
            text = time,
            color = Color.White.copy(alpha = 0.42f),
            fontSize = m.f(12f),
            fontWeight = FontWeight.Medium,
            letterSpacing = m.f(0.8f),
        )
    }
}

/**
 * One tvOS tab: a plain text label on a barely-there translucent pill.
 *
 * Focus lifts it a hair (1.04x) and brightens the label; selection keeps the
 * pill but only at 10% white so the bar stays see-through. Reports its bounds
 * so the shared indicator can glide to it.
 */
@Composable
private fun AppleTabItem(
    tab: Tab,
    selected: Boolean,
    onClick: () -> Unit,
    onBounds: (Rect) -> Unit,
) {
    val m = uiMetrics()
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (focused) 1.04f else 1f,
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "appleTabScale${tab.label}",
    )
    val textColor by animateColorAsState(
        targetValue = when {
            focused -> Color.White
            selected -> Color.White.copy(alpha = 0.95f)
            else -> Color.White.copy(alpha = 0.45f)
        },
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "appleTabText${tab.label}",
    )
    val pillAlpha by animateFloatAsState(
        targetValue = when {
            focused -> 0.10f
            selected -> 0.06f
            else -> 0f
        },
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "appleTabPill${tab.label}",
    )

    Box(
        modifier = Modifier
            .onGloballyPositioned { coords -> onBounds(coords.boundsInParent()) }
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(RoundedCornerShape(50))
            .background(Color.White.copy(alpha = pillAlpha))
            .onFocusChanged { focused = it.isFocused }
            .clickable(onClick = onClick)
            .padding(horizontal = m.d(18.dp), vertical = m.d(9.dp)),
    ) {
        Text(
            text = tab.label,
            color = textColor,
            fontSize = m.f(14f),
            fontWeight = if (focused || selected) FontWeight.SemiBold else FontWeight.Medium,
            letterSpacing = 0.2.sp,
            maxLines = 1,
        )
    }
}

/**
 * tvOS-style tab row: labels only, evenly spread from the left edge, with a
 * single slim capsule underneath that glides between the selected tabs.
 */
@Composable
private fun AppleTabBar(
    current: Tab,
    onSelect: (Tab) -> Unit,
    modifier: Modifier = Modifier,
) {
    // Layout bounds of each tab, in row coordinates. Written from the layout
    // phase only, and only when they actually change.
    val tabBounds = remember { mutableStateMapOf<Tab, Rect>() }
    val indicatorX = remember { Animatable(0f) }
    val indicatorW = remember { Animatable(0f) }
    var indicatorPlaced by remember { mutableStateOf(false) }
    val density = LocalDensity.current

    val target = tabBounds[current]

    LaunchedEffect(target) {
        val bounds = target ?: return@LaunchedEffect
        if (!indicatorPlaced) {
            // First layout: appear in place rather than sliding in from zero.
            indicatorX.snapTo(bounds.left)
            indicatorW.snapTo(bounds.width)
            indicatorPlaced = true
        } else {
            coroutineScope {
                launch {
                    indicatorX.animateTo(
                        targetValue = bounds.left,
                        animationSpec = tween(320, easing = FastOutSlowInEasing),
                    )
                }
                launch {
                    indicatorW.animateTo(
                        targetValue = bounds.width,
                        animationSpec = tween(320, easing = FastOutSlowInEasing),
                    )
                }
            }
        }
    }

    Box(modifier = modifier.fillMaxWidth()) {
        val m = uiMetrics()
        val scrollState = rememberScrollState()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // Five tabs at TV padding total ~370dp, which is wider than a
                // 360dp phone. The row scrolls there instead of clipping the
                // last tab off the edge.
                .then(
                    if (m.isCompact) Modifier.horizontalScroll(scrollState)
                    else Modifier
                )
                .padding(start = m.d(TvDimens.contentStart - 14.dp), end = m.d(TvDimens.contentStart), bottom = m.d(12.dp)),
            horizontalArrangement = Arrangement.spacedBy(m.d(2.dp)),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Tab.entries.forEach { tab ->
                AppleTabItem(
                    tab = tab,
                    selected = current == tab,
                    onClick = { onSelect(tab) },
                    onBounds = { bounds ->
                        if (tabBounds[tab] != bounds) tabBounds[tab] = bounds
                    },
                )
            }
        }

        // Shared selection indicator — one 2dp capsule for the whole row. It is
        // drawn outside the scroll container, so the scroll offset has to be
        // subtracted or it would sit under the wrong tab once the row moves.
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(bottom = 3.dp)
                .offset {
                    IntOffset(
                        (indicatorX.value - if (m.isCompact) scrollState.value.toFloat() else 0f).roundToInt(),
                        0,
                    )
                }
                .width(with(density) { indicatorW.value.toDp() })
                .height(2.dp)
                .clip(RoundedCornerShape(50))
                .background(Color.White.copy(alpha = 0.55f)),
        )
    }
}

/** Top bar + tab row, drawn as one translucent chrome layer. */
@Composable
private fun AppleHeader(
    current: Tab,
    onSelect: (Tab) -> Unit,
    onHeightChanged: (Dp) -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    Column(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { size ->
                val height = with(density) { size.height.toDp() }
                if (height != 0.dp) onHeightChanged(height)
            },
    ) {
        AppleTopBar()
        AppleTabBar(
            current = current,
            onSelect = onSelect,
            modifier = Modifier.zIndex(60f),
        )
    }
}

/**
 * Runtime permissions cast discovery needs on modern Android.
 *
 * Android 17 (API 37) gates all LAN traffic behind ACCESS_LOCAL_NETWORK, and
 * Android 13+ gates the nearby Wi-Fi/multicast APIs behind NEARBY_WIFI_DEVICES.
 * Both were declared in the manifest but never requested, so on a stock phone
 * every probe failed and the picker sat on "Scanning…" forever. Requesting them
 * right before the cast sheet opens is the least intrusive point: the user has
 * just expressed intent to cast.
 */
private fun missingCastPermissions(context: Context): List<String> {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return emptyList()
    val out = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= 37 &&
        ContextCompat.checkSelfPermission(context, "android.permission.ACCESS_LOCAL_NETWORK") !=
        PackageManager.PERMISSION_GRANTED
    ) {
        out += "android.permission.ACCESS_LOCAL_NETWORK"
    }
    if (ContextCompat.checkSelfPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) !=
        PackageManager.PERMISSION_GRANTED
    ) {
        out += Manifest.permission.NEARBY_WIFI_DEVICES
    }
    return out
}

@Composable
fun AppRoot(vm: MainViewModel = viewModel()) {
    val app = DigiXApp.instance
    val home by vm.home.collectAsStateWithLifecycle()
    val detail by vm.detail.collectAsStateWithLifecycle()
    val installed by vm.installed.collectAsStateWithLifecycle()
    val selectedStream by vm.selectedStream.collectAsStateWithLifecycle()

    var tab by remember { mutableStateOf(Tab.Home) }
    var inDetail by remember { mutableStateOf(false) }
    var playing by remember { mutableStateOf<Stream?>(null) }
    var playingVideo by remember { mutableStateOf<Video?>(null) }
    var loadingNextEpisode by remember { mutableStateOf(false) }
    var lastPlayerAudioLanguage by remember { mutableStateOf<String?>(null) }
    // Audio language & quality tier chosen on the detail page; persisted defaults feed in.
    val prefQualityTier by app.libraryStore.preferredQuality()
        .collectAsStateWithLifecycle(initialValue = dev.digi.digix.data.QualityTier.AUTO)
    val prefAudioLanguage by app.libraryStore.preferredAudioLanguage()
        .collectAsStateWithLifecycle(initialValue = "Auto")
    var detailAudioLanguage by remember { mutableStateOf("Auto") }
    var detailQualityTier by remember { mutableStateOf(dev.digi.digix.data.QualityTier.AUTO) }

    // Height of the floating chrome; the page is inset by exactly this much so
    // nothing important is ever hidden underneath it. Starts at a close
    // estimate to avoid a first-frame jump, then tracks the real measurement.
    var headerHeight by remember { mutableStateOf(92.dp) }

    val library by app.libraryStore.library()
        .collectAsStateWithLifecycle(initialValue = emptyList())
    val progressMap by app.libraryStore.progress()
        .collectAsStateWithLifecycle(initialValue = emptyMap())
    val autoPlayNext by app.libraryStore.autoPlayNext()
        .collectAsStateWithLifecycle(initialValue = true)
    val deepLinkDetail by app.deepLinkDetail.collectAsStateWithLifecycle()

    // ── Casting ───────────────────────────────────────────────────────────────
    // A cast is just a remote "play this": it takes over the screen from
    // whatever the TV was showing, because the viewer pressed play on the phone
    // and is now looking at this panel.
    val incomingCast by vm.incomingCast.collectAsStateWithLifecycle()
    val castStop by vm.castStop.collectAsStateWithLifecycle()
    val castInfo by vm.castInfo.collectAsStateWithLifecycle()

    // The received cast is remembered locally: the stream itself is handed to
    // the player, but the phone's resume point and title only exist on the
    // request, and the request is consumed as soon as it is acted on.
    var activeCast by remember { mutableStateOf<dev.digi.digix.ui.IncomingCast?>(null) }

    LaunchedEffect(deepLinkDetail) {
        val dl = deepLinkDetail ?: return@LaunchedEffect
        app.deepLinkDetail.value = null
        activeCast = null
        playingVideo = null
        loadingNextEpisode = false
        vm.clearStream()
        playing = null
        tab = Tab.Home
        inDetail = true
        vm.openDetail(dl.meta, dl.addonUrl)
    }

    // A cast received while the TV app is not on screen must NOT start playback
    // in the background: ExoPlayer would play audio and advance the timer while
    // the TV is still showing the launcher, which is exactly "timer plays but no
    // video". Hold it until the Activity is RESUMED; the cast notification
    // opens the app, and the pending request starts with a visible surface.
    val lifecycleOwner = LocalLifecycleOwner.current
    var isResumed by remember {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(Unit) {
        // ON_RESUME may have fired before this composition attached.
        CastReceiverHub.setAppVisible(isResumed)
        onDispose { CastReceiverHub.setAppVisible(false) }
    }

    // The phone-side controller only exists where there is a touchscreen. On a
    // TV it stays null and every cast affordance disappears from the UI.
    val context = LocalContext.current
    val isTouchDevice = remember {
        !context.packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_LEANBACK)
    }
    val castController = remember(isTouchDevice) {
        if (isTouchDevice) CastController(context.applicationContext) else null
    }
    DisposableEffect(castController) {
        onDispose { castController?.let { if (!it.sheetVisible) it.discovery.stop() } }
    }

    // Permission gate for LAN discovery. A pending request is held until the
    // system dialog answers, then scanning starts (or the sheet opens with a
    // clear explanation instead of spinning forever).
    var pendingCastRequest by remember { mutableStateOf<CastRequest?>(null) }
    val castPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        val request = pendingCastRequest
        pendingCastRequest = null
        val controller = castController ?: return@rememberLauncherForActivityResult
        if (request == null) return@rememberLauncherForActivityResult
        if (missingCastPermissions(context).isEmpty()) {
            controller.begin(request)
        } else {
            controller.showError(
                "Cast needs Nearby devices and Local network access. Allow them for " +
                    "Digi X TV in Android settings, then tap Cast again."
            )
        }
    }
    val launchCast: (CastRequest) -> Unit = { request ->
        val controller = castController
        if (controller != null) {
            val missing = missingCastPermissions(context)
            if (missing.isEmpty()) {
                controller.begin(request)
            } else {
                pendingCastRequest = request
                runCatching { castPermissionLauncher.launch(missing.toTypedArray()) }
                    .onFailure {
                        pendingCastRequest = null
                        controller.showError(
                            "Couldn't request Nearby devices / Local network access. " +
                                "Allow them for Digi X TV in Android settings, then tap Cast again."
                        )
                    }
            }
        }
    }

    // A phone cast becomes a first-class playback session. Remember the full
    // IncomingCast (title, resume point, stream) so the TV shows the phone's
    // title instead of whatever detail page happened to be open, starts at the
    // cast resume point, and never falls back to the old title's streams if the
    // cast source fails.
    LaunchedEffect(incomingCast, isResumed) {
        val cast = incomingCast ?: return@LaunchedEffect
        if (!isResumed) {
            // Leave the request queued in CastReceiverHub; the notification /
            // opening the app brings us back here with the Activity visible.
            android.util.Log.i("DigiXTV", "cast pending until app is foreground: ${cast.title}")
            return@LaunchedEffect
        }
        android.util.Log.i("DigiXTV", "incoming cast: ${cast.title}")
        activeCast = cast
        playingVideo = null
        loadingNextEpisode = false
        vm.selectStream(cast.stream)
        playing = cast.stream
        vm.consumeIncomingCast()
    }
    // Phone pressed Stop in the cast sheet: leave the player. Clearing
    // incomingCast alone did nothing because it had already been consumed.
    LaunchedEffect(castStop) {
        if (castStop > 0 && activeCast != null) {
            activeCast = null
            playingVideo = null
            loadingNextEpisode = false
            vm.clearStream()
            playing = null
        }
    }
    BackHandler(enabled = playing != null || inDetail) {
        when {
            playing != null -> {
                activeCast = null
                playingVideo = null
                loadingNextEpisode = false
                vm.clearStream()
                playing = null
            }
            inDetail -> inDetail = false
        }
    }

    // Keep the catalogue feeling alive while the TV sits on the home screen.
    // Every shelf (new releases, categories, addons) is re-fetched and merged
    // per-row, so the page never blanks or jumps; the viewer just sees newer
    // titles drift in.
    LaunchedEffect(Unit) {
        while (true) {
            kotlinx.coroutines.delay(HOME_REFRESH_INTERVAL_MS)
            if (playing == null && !inDetail) vm.refreshHomeInBackground()
        }
    }

    // Returning from Detail/playback, switching back to Home, or resuming the
    // app after the TV was asleep should not leave yesterday's dashboard on
    // screen until the next 5-minute tick. refreshHomeIfStale is throttled
    // (2 min) and runs inside the ViewModel's refresh lock, so these triggers
    // are cheap and cannot stack.
    LaunchedEffect(tab, inDetail, playing) {
        if (tab == Tab.Home && !inDetail && playing == null) vm.refreshHomeIfStale()
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> {
                    isResumed = true
                    CastReceiverHub.setAppVisible(true)
                    // Never re-fetch thirty shelves while a video is playing;
                    // the return-to-Home trigger catches up when playback ends.
                    if (playing == null) vm.refreshHomeIfStale()
                }
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> {
                    isResumed = false
                    CastReceiverHub.setAppVisible(false)
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(detail.meta?.id, prefQualityTier, prefAudioLanguage) {
        detailAudioLanguage = prefAudioLanguage
        detailQualityTier = prefQualityTier
    }

    // Player takes full screen
    playing?.let { stream ->
        val cast = activeCast
        val meta = detail.meta
        // A cast owns its own title, resume point and stream list. Using the
        // old detail meta here made the TV show the previously open film's
        // title, and left its streams as failover candidates for a cast source.
        val activeEp = if (cast != null) null else playingVideo
        val activeProgressKey = meta?.let { episodeProgressKey(it.id, activeEp) }
        val localStart = activeProgressKey?.let { progressMap[it] } ?: 0L
        val activeEpLabel = formatEpisodeLabel(activeEp) ?: detail.episodeLabel
        val playerTitle = cast?.title
            ?: listOfNotNull(meta?.name, activeEpLabel).joinToString(" · ")
        val playerStream = cast?.stream ?: stream
        val startMs = cast?.startPositionMs ?: localStart
        val nextEpisode = if (cast != null) null else findNextEpisode(meta?.videos, activeEp)
        val nextEpLabel = nextEpisode?.let { formatEpisodeLabel(it) }
        val initialLang = lastPlayerAudioLanguage
            ?: detailAudioLanguage.takeUnless { it.equals("Auto", true) }
        // A fresh key per cast or episode resets player state (position, retries,
        // failed sources) cleanly when switching from one episode to the next.
        key(cast, activeEp?.id ?: "movie") {
            PlayerScreen(
                stream = playerStream,
                allStreams = if (cast != null) emptyList() else detail.streams,
                torrentEngine = app.torrentEngine,
                title = playerTitle,
                startPositionMs = startMs,
                nextEpisodeLabel = nextEpLabel,
                autoPlayNextEnabled = autoPlayNext,
                loadingNextEpisode = loadingNextEpisode,
                initialAudioLanguage = initialLang,
                onAudioLanguageChanged = { lastPlayerAudioLanguage = it },
                initialQualityTier = detailQualityTier,
                onQualityTierChanged = { detailQualityTier = it },
                onNextEpisode = if (nextEpisode != null) {
                    {
                        if (!loadingNextEpisode) {
                            loadingNextEpisode = true
                            val audioPref = lastPlayerAudioLanguage ?: detailAudioLanguage
                            vm.selectEpisode(
                                video = nextEpisode,
                                audioLanguage = audioPref,
                                qualityTier = detailQualityTier,
                                onReadyToPlay = { nextStream ->
                                    playingVideo = nextEpisode
                                    vm.selectStream(nextStream)
                                    playing = nextStream
                                    loadingNextEpisode = false
                                },
                                onNotFound = {
                                    loadingNextEpisode = false
                                    playingVideo = null
                                    vm.clearStream()
                                    vm.publishCastStatus(null, 0L, 0L, false)
                                    playing = null
                                    android.widget.Toast.makeText(
                                        context,
                                        "No sources found for ${nextEpLabel ?: "next episode"}",
                                        android.widget.Toast.LENGTH_SHORT,
                                    ).show()
                                },
                            )
                        }
                    }
                } else null,
                onProgress = { pos ->
                    if (cast == null && activeProgressKey != null && !loadingNextEpisode) {
                        vm.saveProgress(activeProgressKey, pos)
                    }
                    vm.publishCastStatus(
                        title = playerTitle,
                        positionMs = pos,
                        durationMs = 0L,
                        playing = true,
                    )
                },
                onEnded = {
                    activeCast = null
                    playingVideo = null
                    loadingNextEpisode = false
                    vm.clearStream()
                    vm.syncWatchNextNow()
                    vm.publishCastStatus(null, 0L, 0L, false)
                    playing = null
                },
                onBack = {
                    activeCast = null
                    playingVideo = null
                    loadingNextEpisode = false
                    vm.clearStream()
                    vm.syncWatchNextNow()
                    vm.publishCastStatus(null, 0L, 0L, false)
                    playing = null
                },
            )
        }
        return
    }

    Box(Modifier.fillMaxSize().background(Bg)) {
      ResponsiveScope {
        // Phones and tablets have a notch and a gesture bar; the TV has neither.
        // Applying the display cutout as padding keeps the chrome and the bottom
        // tab row clear of both without changing anything on a TV panel.
        val safe = WindowInsets.displayCutout
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(safe)
        ) {
            // Space owned by the floating chrome above us.
            Spacer(Modifier.height(headerHeight))

            // ============ CONTENT AREA (edge-to-edge; screens own their padding) ============
            Box(Modifier.weight(1f)) {
                if (inDetail) {
                    DetailScreen(
                        state = detail,
                        onPlay = { stream ->
                            activeCast = null
                            playingVideo = detail.selectedVideo
                            loadingNextEpisode = false
                            lastPlayerAudioLanguage = detailAudioLanguage.takeUnless { it.equals("Auto", true) }
                            vm.rememberPlayed(detail.meta)
                            vm.selectStream(stream)
                            playing = stream
                        },
                        onEpisodeSelect = { video ->
                            activeCast = null
                            loadingNextEpisode = false
                            lastPlayerAudioLanguage = detailAudioLanguage.takeUnless { it.equals("Auto", true) }
                            vm.rememberPlayed(detail.meta)
                            vm.selectEpisode(
                                video = video,
                                audioLanguage = detailAudioLanguage,
                                qualityTier = detailQualityTier,
                                onReadyToPlay = { stream ->
                                    playingVideo = video
                                    vm.selectStream(stream)
                                    playing = stream
                                },
                            )
                        },
                        onToggleLibrary = { vm.toggleLibrary(it) },
                        onAudioLanguageChange = { detailAudioLanguage = it },
                        initialQualityTier = prefQualityTier,
                        initialAudioLanguage = prefAudioLanguage,
                        onQualityTierChange = { detailQualityTier = it },
                        onBack = { inDetail = false },
                        // Only touch devices get a cast affordance: a TV casting
                        // to itself is meaningless.
                        onCastRequest = if (castController != null) {
                            { request -> launchCast(request) }
                        } else null,
                    )
                } else {
                    AnimatedContent(
                        targetState = tab,
                        modifier = Modifier.fillMaxSize(),
                        transitionSpec = {
                            // Only a whisper of movement: fade through, drift a
                            // few pixels in the direction the viewer travelled.
                            val fromIndex = Tab.entries.indexOf(initialState)
                            val toIndex = Tab.entries.indexOf(targetState)
                            val direction = if (toIndex >= fromIndex) 1 else -1

                            val enter = fadeIn(
                                animationSpec = tween(durationMillis = 380, easing = FastOutSlowInEasing),
                            ) + slideInHorizontally(
                                animationSpec = tween(durationMillis = 380, easing = FastOutSlowInEasing),
                            ) { direction * 28 }

                            val exit = fadeOut(
                                animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
                            ) + slideOutHorizontally(
                                animationSpec = tween(durationMillis = 260, easing = FastOutSlowInEasing),
                            ) { -direction * 18 }

                            (enter togetherWith exit).using(SizeTransform(clip = false))
                        },
                        label = "tabContent",
                    ) {
                        when (it) {
                            Tab.Search -> SearchScreen(
                                vm = vm,
                                onMetaClick = { meta, addonUrl ->
                                    inDetail = true
                                    vm.openDetail(meta, addonUrl)
                                },
                            )
                            Tab.Home -> HomeScreen(
                                state = home,
                                onMetaClick = { meta, addonUrl ->
                                    inDetail = true
                                    vm.openDetail(meta, addonUrl)
                                },
                                onSearchClick = {
                                    tab = Tab.Search
                                },
                            )
                            Tab.Library -> LibraryScreen(
                                items = library,
                                onMetaClick = { meta ->
                                    inDetail = true
                                    vm.openDetail(meta, meta.addonId ?: installed.firstOrNull().orEmpty())
                                },
                            )
                            Tab.Addons -> AddonsScreen(
                                installed = installed,
                                onInstall = { url, cb -> vm.installAddon(url, cb) },
                                onRemove = { vm.removeAddon(it) },
                            )
                            Tab.Settings -> SettingsScreen(castInfo = castInfo)
                        }
                    }
                }
            }
        }

        // Scrim: sits above the page but under the chrome, so the chrome fades
        // into whatever the viewer is looking at — and bleeds a few dp past the
        // bar so there is no hard seam.
        Box(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.displayCutout)
                .height(headerHeight + 22.dp)
                .background(HeaderScrim)
                .zIndex(65f)
        )

        AppleHeader(
            current = tab,
            onSelect = { tab = it; inDetail = false },
            onHeightChanged = { measured ->
                if (measured != headerHeight) headerHeight = measured
            },
            modifier = Modifier
                .zIndex(70f)
                .windowInsetsPadding(WindowInsets.displayCutout),
        )
      }
    }

    // The cast sheet floats above every screen (and above the player), because a
    // cast can be started from anywhere.
    castController?.let { controller ->
        val targets by controller.discovery.targets().collectAsStateWithLifecycle()
        CastSheet(
            visible = controller.sheetVisible,
            deviceName = controller.deviceName,
            castingTo = controller.castingTo,
            busy = controller.busy,
            error = controller.error,
            targets = targets,
            onDismiss = { controller.dismiss() },
            onPick = { controller.castTo(it) },
            onManualConnect = { controller.castToAddress(it) },
            onStopCasting = { controller.stopCasting() },
        )
    }
}
