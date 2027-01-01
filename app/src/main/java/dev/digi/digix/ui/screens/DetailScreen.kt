package dev.digi.digix.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import coil.compose.AsyncImage
import androidx.compose.ui.draw.scale
import dev.digi.digix.data.PlaybackSelector
import dev.digi.digix.data.QualityTier
import dev.digi.digix.data.rankForPlayback
import dev.digi.digix.data.Stream
import dev.digi.digix.ui.DetailState
import androidx.compose.ui.platform.LocalContext
import dev.digi.digix.DigiXApp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.withContext
import dev.digi.digix.ui.components.focusScale
import dev.digi.digix.ui.components.focusScaleLayer
import dev.digi.digix.ui.components.*
import dev.digi.digix.ui.cast.CastIconButton
import dev.digi.digix.ui.theme.*

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun DetailScreen(
    state: DetailState,
    onPlay: (Stream) -> Unit,
    onEpisodeSelect: (dev.digi.digix.data.Video) -> Unit = {},
    resumeMs: Long = 0L,
    onToggleLibrary: (dev.digi.digix.data.Meta) -> Unit = {},
    /** Keeps the shell's episode auto-play in sync with the chosen audio language. */
    onAudioLanguageChange: (String) -> Unit = {},
    /** Default video quality preference (Netflix-style tier). */
    initialQualityTier: QualityTier = QualityTier.AUTO,
    /** Default audio language preference ("Auto" or canonical language name). */
    initialAudioLanguage: String = "Auto",
    /** Keeps the shell and player in sync with the chosen quality tier. */
    onQualityTierChange: (QualityTier) -> Unit = {},
    /** Present only on touch devices: hands the title to a TV instead of playing here. */
    onCastRequest: ((dev.digi.digix.data.CastRequest) -> Unit)? = null,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val meta = state.meta
    if (state.loading || meta == null) {
        LoadingState("Loading details…")
        return
    }

    val playFocus = remember { FocusRequester() }
    val listState = rememberLazyListState()
    var focusRequestedFor by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(meta.id) {
        if (focusRequestedFor != meta.id) {
            focusRequestedFor = meta.id
            withFrameNanos { }
            withFrameNanos { }
            kotlinx.coroutines.delay(220)
            // Do not yank focus back to the top if the viewer already began scrolling.
            if (listState.firstVisibleItemIndex == 0 && !listState.isScrollInProgress) {
                runCatching { playFocus.requestFocus() }
                withFrameNanos { }
                runCatching { listState.scrollToItem(0) }
            }
        }
    }

    var autoPlayPending by remember { mutableStateOf(false) }
    var selectedAudioLanguage by remember(meta.id, initialAudioLanguage) { mutableStateOf(initialAudioLanguage) }
    var selectedQualityTier by remember(meta.id, initialQualityTier) { mutableStateOf(initialQualityTier) }

    val app = DigiXApp.instance
    val context = LocalContext.current
    // The measured internet speed decides which source/quality fits. It is
    // measured in parallel with catalog/stream fetches at launch, so by the
    // time this screen is visible the profile is normally already real.
    val networkProfile by app.networkMonitor.profile.collectAsState()
    val networkKbps = networkProfile.effectiveKbps

    LaunchedEffect(Unit) {
        // A stale probe from a previous network (Wi-Fi changed, hotspot) should
        // not choose the quality for this playback.
        app.networkMonitor.refreshIfStale()
    }

    val qualityOptions = remember(state.streams, selectedAudioLanguage, networkKbps) {
        PlaybackSelector.buildQualityOptions(state.streams, selectedAudioLanguage, networkKbps, strictFilter = true)
    }
    val audioOptions = remember(state.streams, selectedQualityTier, networkKbps) {
        PlaybackSelector.buildAudioOptions(state.streams, selectedQualityTier, networkKbps, strictFilter = true)
    }
    // Keep selections strictly valid once streams finish loading or change.
    LaunchedEffect(state.streamsLoading, qualityOptions, audioOptions) {
        if (state.streamsLoading) return@LaunchedEffect
        if (selectedQualityTier != QualityTier.AUTO && qualityOptions.none { it.tier == selectedQualityTier }) {
            selectedQualityTier = QualityTier.AUTO
            onQualityTierChange(QualityTier.AUTO)
        }
        if (!selectedAudioLanguage.equals("Auto", true) &&
            audioOptions.none { it.language.equals(selectedAudioLanguage, true) }
        ) {
            selectedAudioLanguage = "Auto"
            onAudioLanguageChange("Auto")
        }
    }
    val selection = remember(state.streams, selectedQualityTier, selectedAudioLanguage, networkKbps) {
        PlaybackSelector.selectBest(state.streams, selectedQualityTier, selectedAudioLanguage, networkKbps)
    }
    val effectiveStream = selection.stream

    // Warm every plausible first choice in parallel so pressing Play only has to
    // wait for the swarm, not for magnets to be queued one after another.
    LaunchedEffect(state.streams, effectiveStream, networkKbps) {
        val targets = listOfNotNull(effectiveStream) + state.streams
            .rankForPlayback(networkKbps)
            .filter { !it.infoHash.isNullOrBlank() }
        // On slower lines (<15 Mbps), prewarm only the #1 source so it gets full
        // bandwidth instead of splitting throughput across two competing torrents.
        val prewarmCount = if (networkKbps in 1..14_999) 1 else 2
        val topToPrewarm = targets.distinctBy { it.infoHash }.take(prewarmCount)
        withContext(Dispatchers.IO) {
            topToPrewarm.map { s ->
                async {
                    if (!s.infoHash.isNullOrBlank() && !app.torrentEngine.isKnownDead(s.infoHash!!)) {
                        app.torrentEngine.prewarm(
                            infoHash = s.infoHash!!,
                            trackers = s.trackers,
                            saveDir = java.io.File(context.filesDir, "torrents"),
                            fileIdx = s.fileIdx ?: 0,
                        )
                    }
                }
            }.awaitAll()
        }
    }

    LaunchedEffect(state.streams, autoPlayPending, effectiveStream) {
        if (autoPlayPending && effectiveStream != null) {
            autoPlayPending = false
            onPlay(effectiveStream)
        }
    }

    LazyColumn(
        state = listState,
        modifier = modifier.fillMaxSize().background(Bg),
        contentPadding = PaddingValues(bottom = 64.dp),
    ) {
        item(key = "backdrop-${meta.id}") {
            Backdrop(
                meta = meta,
                playFocus = playFocus,
                streamsLoading = state.streamsLoading,
                isAutoPlayPending = autoPlayPending,
                resumeMs = resumeMs,
                onPlay = {
                    if (effectiveStream != null) {
                        onPlay(effectiveStream)
                    } else {
                        autoPlayPending = true
                    }
                },
                onCast = onCastRequest?.let { request ->
                    {
                        val target = effectiveStream
                        if (target != null) {
                            request(
                                dev.digi.digix.data.CastRequest(
                                    title = listOfNotNull(
                                        meta.name,
                                        state.selectedVideo?.let { ep ->
                                            listOfNotNull(ep.season, ep.episode)
                                                .takeIf { it.size == 2 }
                                                ?.let { "S${it[0]}E${it[1]}" }
                                        },
                                    ).joinToString(" · "),
                                    infoHash = target.infoHash,
                                    fileIdx = target.fileIdx ?: 0,
                                    url = target.url,
                                    trackers = target.trackers,
                                    poster = meta.poster,
                                    positionMs = resumeMs,
                                )
                            )
                        } else {
                            autoPlayPending = true
                        }
                    }
                },
                onToggleLibrary = onToggleLibrary,
                onBack = onBack,
            )
        }

        val episodes = meta.videos?.filter { (it.season ?: 0) >= 1 } ?: emptyList()
        if (episodes.isNotEmpty()) {
            item(key = "episodes-${meta.id}") {
                EpisodeSection(
                    videos = episodes,
                    selected = state.selectedVideo,
                    onSelect = onEpisodeSelect,
                )
            }
        }

        // Netflix-style Video Quality Selector (cross-filtered with chosen audio)
        if (!state.streamsLoading && qualityOptions.size > 1) {
            item(key = "quality-selector-${meta.id}") {
                val m = uiMetrics()
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(
                            start = m.d(TvDimens.contentStart),
                            end = m.d(TvDimens.contentStart),
                            top = m.d(8.dp),
                            bottom = m.d(2.dp),
                        )
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(m.d(8.dp)),
                        verticalArrangement = Arrangement.spacedBy(m.d(2.dp)),
                    ) {
                        Text(
                            "VIDEO QUALITY",
                            color = MutedDim,
                            fontSize = m.f(10.5f),
                            fontWeight = FontWeight.Bold,
                            letterSpacing = m.f(1f),
                        )
                        val audioScope = if (selectedAudioLanguage.equals("Auto", true)) "all audio" else selectedAudioLanguage
                        Text(
                            "(Only qualities available for $audioScope)",
                            color = Muted,
                            fontSize = m.f(10.5f),
                        )
                    }
                    Spacer(Modifier.height(m.d(8.dp)))
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(m.d(8.dp)),
                        contentPadding = PaddingValues(vertical = m.d(4.dp)),
                    ) {
                        items(qualityOptions, key = { "quality-${it.tier.id}" }) { opt ->
                            val chipLabel = if (opt.tier == QualityTier.AUTO) {
                                opt.note?.let { "Auto ($it)" } ?: "Auto"
                            } else {
                                opt.tier.label
                            }
                            AudioFilterChip(
                                label = chipLabel,
                                isSelected = selectedQualityTier == opt.tier,
                                onClick = {
                                    selectedQualityTier = opt.tier
                                    onQualityTierChange(opt.tier)
                                },
                            )
                        }
                    }
                }
            }
        }

        // Cross-filtered Available Audio Languages Selector
        if (!state.streamsLoading && audioOptions.isNotEmpty()) {
            item(key = "audio-selector-${meta.id}") {
                val m = uiMetrics()
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(
                            start = m.d(TvDimens.contentStart),
                            end = m.d(TvDimens.contentStart),
                            top = m.d(8.dp),
                            bottom = m.d(4.dp),
                        )
                ) {
                    // FlowRow: on a phone the count/hint string is longer than
                    // the space left beside the label, so it drops to its own
                    // line instead of being squeezed to a few characters.
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(m.d(8.dp)),
                        verticalArrangement = Arrangement.spacedBy(m.d(2.dp)),
                    ) {
                        Text(
                            "AVAILABLE AUDIO",
                            color = MutedDim,
                            fontSize = m.f(10.5f),
                            fontWeight = FontWeight.Bold,
                            letterSpacing = m.f(1f),
                        )
                        val tierSuffix = if (selectedQualityTier == QualityTier.AUTO) "Auto" else selectedQualityTier.shortLabel
                        Text(
                            "(${audioOptions.size} verified · Showing availability for $tierSuffix)",
                            color = Muted,
                            fontSize = m.f(10.5f),
                        )
                    }
                    Spacer(Modifier.height(m.d(8.dp)))
                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(m.d(8.dp)),
                        contentPadding = PaddingValues(vertical = m.d(4.dp)),
                    ) {
                        item(key = "audio-auto") {
                            AudioFilterChip(
                                label = "Auto",
                                isSelected = selectedAudioLanguage == "Auto",
                                onClick = {
                                    selectedAudioLanguage = "Auto"
                                    onAudioLanguageChange("Auto")
                                },
                            )
                        }
                        items(audioOptions, key = { "audio-${it.language}" }) { opt ->
                            val chipLabel = if (selectedQualityTier == QualityTier.AUTO) {
                                "${opt.language} (${opt.qualityLabel})"
                            } else {
                                opt.language
                            }
                            AudioFilterChip(
                                label = chipLabel,
                                isSelected = selectedAudioLanguage.equals(opt.language, ignoreCase = true),
                                onClick = {
                                    selectedAudioLanguage = opt.language
                                    onAudioLanguageChange(opt.language)
                                },
                            )
                        }
                    }
                }
            }
        }

        // Clean stream status badge (truthful about exact quality + audio match)
        item(key = "stream-status-${meta.id}") {
            val m = uiMetrics()
            FlowRow(
                Modifier
                    .fillMaxWidth()
                    .padding(
                        start = m.d(TvDimens.contentStart),
                        end = m.d(TvDimens.contentStart),
                        top = m.d(12.dp),
                        bottom = m.d(24.dp),
                    ),
                horizontalArrangement = Arrangement.spacedBy(m.d(10.dp)),
                verticalArrangement = Arrangement.spacedBy(m.d(5.dp)),
            ) {
                if (state.streamsLoading) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.CircularProgressIndicator(
                            color = BrandAccent,
                            modifier = Modifier.size(m.d(15.dp)),
                            strokeWidth = m.d(2.dp),
                        )
                        Spacer(Modifier.width(m.d(9.dp)))
                        Text(
                            "Selecting optimal quality for your TV & network…",
                            color = MutedDim,
                            fontSize = m.f(12f),
                        )
                    }
                } else if (effectiveStream != null) {
                    val isCustomAudio = !selectedAudioLanguage.equals("Auto", true)
                    val missAudio = isCustomAudio && !selection.exactAudioMatch
                    val missTier = selectedQualityTier != QualityTier.AUTO && !selection.exactTierMatch
                    val badgeColor = if (missAudio || missTier) BrandAccent else BrandSuccess
                    val badgeText = when {
                        missAudio -> "${selectedAudioLanguage.uppercase()} NOT AVAILABLE · FALLBACK SELECTED"
                        missTier -> "SWITCHED TO ${QualityTier.fromResolution(effectiveStream.resolution).shortLabel.uppercase()} FOR ${selectedAudioLanguage.uppercase()}"
                        isCustomAudio -> "${QualityTier.fromResolution(effectiveStream.resolution).shortLabel.uppercase()} · ${selectedAudioLanguage.uppercase()} READY"
                        else -> "BEST SOURCE AUTO-SELECTED"
                    }
                    Box(
                        modifier = Modifier
                            .background(badgeColor.copy(alpha = 0.15f), RoundedCornerShape(m.d(4.dp)))
                            .padding(horizontal = m.d(8.dp), vertical = m.d(4.dp)),
                    ) {
                        Text(
                            badgeText,
                            color = badgeColor,
                            fontSize = m.f(10.5f),
                            fontWeight = FontWeight.Bold,
                        )
                    }
                    val qualityBadge = effectiveStream.qualityLabel.ifEmpty { "HD" }
                    val audioBadge = effectiveStream.audioLabel?.let { " · $it" } ?: ""
                    val chanBadge = effectiveStream.channelLabel?.let { " $it" } ?: ""
                    val sizeText = effectiveStream.sizeLabel?.let { " · $it" } ?: ""
                    val seedText = if (effectiveStream.isHttpStream || effectiveStream.isCached) "Instant"
                    else "${effectiveStream.seeders} seeds"
                    Text(
                        "$qualityBadge$audioBadge$chanBadge$sizeText · $seedText",
                        color = MutedDim,
                        fontSize = m.f(12f),
                    )
                } else {
                    Text(
                        "No playable sources found for this title.",
                        color = Muted,
                        fontSize = m.f(12f),
                    )
                }
            }
        }
    }
}

@Composable
private fun AudioFilterChip(
    label: String,
    isSelected: Boolean,
    onClick: () -> Unit,
) {
    var isFocused by remember { mutableStateOf(false) }
    val m = uiMetrics()

    // Read scale inside graphicsLayer so focus animation runs strictly on GPU
    // with zero relayout/recomposition on TV hardware.
    val scale = animateFloatAsState(
        targetValue = if (isFocused) 1.07f else 1f,
        animationSpec = tween(130, easing = FastOutSlowInEasing),
        label = "chipScale",
    )
    // Clearly distinct states from 10 feet away:
    //  - Focused (D-pad cursor): solid pure white pill, black bold text
    //  - Selected (active, unfocused): translucent glass pill + crisp white border + dot
    //  - Unselected: quiet dark glass pill
    val bgColor = when {
        isFocused -> Color.White
        isSelected -> Color.White.copy(alpha = 0.22f)
        else -> Color.White.copy(alpha = 0.10f)
    }
    val borderColor = when {
        isFocused -> Color.White
        isSelected -> Color.White.copy(alpha = 0.85f)
        else -> Color.White.copy(alpha = 0.14f)
    }
    val textColor = if (isFocused) Color.Black else Color.White

    Box(
        modifier = Modifier
            .zIndex(if (isFocused) 8f else 1f)
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
            }
            .clip(RoundedCornerShape(m.d(20.dp)))
            .background(bgColor)
            .border(m.d(if (isSelected || isFocused) 1.5.dp else 1.dp), borderColor, RoundedCornerShape(m.d(20.dp)))
            .onFocusChanged { isFocused = it.hasFocus }
            .clickable(onClick = onClick)
            .padding(horizontal = m.d(15.dp), vertical = m.d(7.dp)),
        contentAlignment = Alignment.Center,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (isSelected) {
                Box(
                    modifier = Modifier
                        .size(m.d(6.dp))
                        .clip(CircleShape)
                        .background(if (isFocused) Color.Black else Color.White)
                )
                Spacer(Modifier.width(m.d(6.dp)))
            }
            Text(
                text = label,
                color = textColor,
                fontSize = m.f(12.5f),
                fontWeight = if (isSelected || isFocused) FontWeight.Bold else FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Backdrop(
    meta: dev.digi.digix.data.Meta,
    playFocus: FocusRequester,
    streamsLoading: Boolean,
    isAutoPlayPending: Boolean = false,
    resumeMs: Long,
    onPlay: () -> Unit,
    onCast: (() -> Unit)? = null,
    onToggleLibrary: (dev.digi.digix.data.Meta) -> Unit = {},
    onBack: (() -> Unit)? = null,
) {
    // Hero height is a share of the *screen*, not of the parent.
    //
    // This used to read `maxHeight` from BoxWithConstraints, but this composable
    // is the content of a LazyColumn item, where the incoming max height is
    // infinite. `maxHeight * 0.5f` was therefore Infinity, and `coerceIn` pinned
    // it at the ceiling every time - 420dp on a phone regardless of the panel.
    // The configuration's screen height is the real viewport, so the hero keeps
    // its cinematic crop and still leaves room for the action row.
    val m = uiMetrics()
    val screenHeightDp = LocalConfiguration.current.screenHeightDp.dp
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val available = minOf(maxHeight, screenHeightDp)
        val backdropHeight = if (m.isPortrait) {
            (available * 0.5f).coerceIn(260.dp, 420.dp)
        } else {
            (available * 0.66f).coerceIn(300.dp, 460.dp)
        }
        val showPoster = maxWidth >= m.d(520.dp)
    // heightIn(min = …), not height(…).
    //
    // The title, wrapped chips, four-line synopsis and the action row together
    // are taller than the cinematic crop on a portrait phone. With a fixed
    // height the row - which is `align(BottomStart)` - grew upward *out of* the
    // Box, and a parent does not hit-test children drawn outside its bounds, so
    // the Play button was visible but unclickable. A minimum height keeps the
    // crop while letting the hero grow to fit whatever it holds.
    Box(Modifier.fillMaxWidth().heightIn(min = backdropHeight)) {
        AsyncImage(
            model = meta.background ?: meta.poster,
            contentDescription = meta.name,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
        // Vertical gradient
        Box(
            Modifier.fillMaxSize().background(
                Brush.verticalGradient(
                    0f to Color(0x33000000),
                    0.5f to Color(0xB3141414),
                    1f to Bg,
                )
            )
        )
        // Horizontal vignette
        Box(
            Modifier.fillMaxSize().background(
                Brush.horizontalGradient(listOf(Color(0xEE141414), Color(0x88141414), Color.Transparent))
            )
        )
        // Visible Back button for touch, mouse, and remote navigation.
        onBack?.let { back ->
            var backFocused by remember { mutableStateOf(false) }
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(start = m.d(TvDimens.contentStart), top = m.d(14.dp))
                    .size(m.d(36.dp))
                    .clip(CircleShape)
                    .background(if (backFocused) Color(0xCCFFFFFF) else Color(0x80000000))
                    .border(m.d(1.dp), Color.White.copy(alpha = if (backFocused) 0.9f else 0.28f), CircleShape)
                    .onFocusChanged { backFocused = it.isFocused }
                    .clickable(onClick = back),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                    contentDescription = "Back",
                    tint = if (backFocused) Color.Black else Color.White,
                    modifier = Modifier.size(m.d(19.dp)),
                )
            }
        }
        Row(
            Modifier
                .align(Alignment.BottomStart)
                .padding(horizontal = m.d(TvDimens.contentStart), vertical = m.d(20.dp)),
            verticalAlignment = Alignment.Bottom,
        ) {
            if (showPoster && !meta.poster.isNullOrBlank()) {
                AsyncImage(
                    model = meta.poster,
                    contentDescription = meta.name,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .width(m.d(110.dp))
                        .height(m.d(165.dp))
                        .clip(RoundedCornerShape(m.d(TvDimens.corner))),
                )
                Spacer(Modifier.width(m.d(20.dp)))
            }
            Column(Modifier.weight(1f)) {
                // Digi X brand tag: "DX" monogram followed by FILM / SERIES
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(m.d(6.dp)),
                ) {
                    Text(
                        "DX",
                        color = BrandAccent,
                        fontSize = m.f(18f),
                        fontWeight = FontWeight.Black,
                        letterSpacing = m.f(-1f),
                    )
                    val categoryTag = if (!meta.videos.isNullOrEmpty()) "SERIES" else "FILM"
                    Text(
                        categoryTag,
                        color = Color.White.copy(alpha = 0.9f),
                        fontSize = m.f(11f),
                        fontWeight = FontWeight.Bold,
                        letterSpacing = m.f(2.2f),
                    )
                }

                Spacer(Modifier.height(m.d(4.dp)))
                Text(meta.name, color = OnBg, fontSize = m.f(30f), fontWeight = FontWeight.ExtraBold)
                Spacer(Modifier.height(m.d(7.dp)))

                // Was a plain Row of six chips, which ran off the right edge of a
                // portrait phone. FlowRow wraps them onto a second line instead.
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(m.d(8.dp)),
                    verticalArrangement = Arrangement.spacedBy(m.d(6.dp)),
                ) {
                    Text("98% Match", color = BrandSuccess, fontSize = m.f(13f), fontWeight = FontWeight.Bold)
                    meta.releaseInfo?.year?.let { Chip("$it") }
                    meta.runtime?.let { Chip("${it} min") }
                    Chip("Ultra HD 4K")
                    Chip("5.1 Audio")
                    meta.genre.take(2).forEach { Chip(it) }
                }

                meta.description?.let {
                    Spacer(Modifier.height(m.d(9.dp)))
                    Text(
                        it,
                        color = Color(0xFFD0D0D6),
                        fontSize = m.f(12f),
                        lineHeight = m.f(17f),
                        maxLines = if (m.isPortrait) 4 else 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(if (m.isPortrait) 1f else 0.85f),
                    )
                }

                Spacer(Modifier.height(m.d(14.dp)))

                // Action buttons.
                //
                // These were `androidx.tv.material3.Button`, which activates on a
                // D-pad centre key and has no touch handling - so on a phone the
                // Play button looked right and did nothing. ActionPill handles
                // both input models. See its doc for the full reasoning.
                Row(verticalAlignment = Alignment.CenterVertically) {
                    ActionPill(
                        onClick = onPlay,
                        modifier = Modifier.focusRequester(playFocus),
                        containerColor = Color.White,
                        contentColor = Color.Black,
                        shape = RoundedCornerShape(m.d(6.dp)),
                        contentPadding = PaddingValues(horizontal = m.d(22.dp), vertical = m.d(10.dp)),
                    ) {
                        if (isAutoPlayPending) {
                            androidx.compose.material3.CircularProgressIndicator(
                                color = Color.Black,
                                modifier = Modifier.size(m.d(18.dp)),
                                strokeWidth = m.d(2.dp),
                            )
                            Spacer(Modifier.width(m.d(7.dp)))
                            Text(
                                "Starting…",
                                color = Color.Black,
                                fontSize = m.f(14f),
                                fontWeight = FontWeight.Bold,
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = null,
                                tint = Color.Black,
                                modifier = Modifier.size(m.d(21.dp)),
                            )
                            Spacer(Modifier.width(m.d(5.dp)))
                            Text(
                                if (resumeMs > 60_000) "Resume ${shortClock(resumeMs)}" else "Play",
                                color = Color.Black,
                                fontSize = m.f(14f),
                                fontWeight = FontWeight.Bold,
                            )
                        }
                    }
                    Spacer(Modifier.width(m.d(11.dp)))
                    ActionPill(
                        onClick = { meta?.let(onToggleLibrary) },
                        containerColor = Color(0x66FFFFFF),
                        contentColor = Color.White,
                        shape = RoundedCornerShape(m.d(6.dp)),
                        contentPadding = PaddingValues(horizontal = m.d(17.dp), vertical = m.d(10.dp)),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Add,
                            contentDescription = null,
                            tint = Color.White,
                            modifier = Modifier.size(m.d(18.dp)),
                        )
                        Spacer(Modifier.width(m.d(5.dp)))
                        Text(
                            "My List",
                            color = Color.White,
                            fontSize = m.f(13f),
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    // Casting is a phone affordance: on a TV there is nothing to
                    // cast to, so the callback is simply absent there.
                    onCast?.let { cast ->
                        Spacer(Modifier.width(m.d(11.dp)))
                        CastIconButton(
                            active = false,
                            onClick = cast,
                        )
                    }
                    if (streamsLoading) {
                        Spacer(Modifier.width(m.d(13.dp)))
                        Text("Finding sources…", color = Muted, fontSize = m.f(12f))
                    }
                }
            }
        }
    }
    }
}

@Composable
private fun Chip(text: String) {
    var focused by remember { mutableStateOf(false) }
    val m = uiMetrics()
    val scale = animateFloatAsState(
        targetValue = if (focused) 1.04f else 1f,
        animationSpec = tween(160, easing = FastOutSlowInEasing),
        label = "chipScale",
    )
    val bgColor by animateColorAsState(
        targetValue = if (focused) BrandAccent else Color.White.copy(alpha = 0.10f),
        animationSpec = tween(160, easing = FastOutSlowInEasing),
        label = "chipBg",
    )
    val textColor by animateColorAsState(
        targetValue = if (focused) OnAccent else Color(0xFFE6E6EA),
        animationSpec = tween(160, easing = FastOutSlowInEasing),
        label = "chipText",
    )

    Box(
        Modifier
            .clip(RoundedCornerShape(m.d(4.dp)))
            .background(bgColor)
            .padding(horizontal = m.d(8.dp), vertical = m.d(4.dp))
            .focusScaleLayer(scale)
            .onFocusChanged { focused = it.isFocused }
            .graphicsLayer { shadowElevation = if (focused) 4f else 0f },
    ) {
        Text(text, color = textColor, fontSize = m.f(10.5f), fontWeight = if (focused) FontWeight.Bold else FontWeight.Medium)
    }
}

@Composable
private fun EpisodeSection(
    videos: List<dev.digi.digix.data.Video>,
    selected: dev.digi.digix.data.Video?,
    onSelect: (dev.digi.digix.data.Video) -> Unit,
) {
    val seasons = remember(videos) { videos.mapNotNull { it.season }.distinct().sorted() }
    var season by remember(videos) {
        mutableIntStateOf(selected?.season ?: seasons.firstOrNull() ?: 1)
    }
    val episodes = remember(videos, season) {
        videos.filter { it.season == season }.sortedBy { it.episode ?: 0 }
    }

    Column(Modifier.padding(top = 6.dp, bottom = 10.dp)) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(start = TvDimens.contentStart, end = TvDimens.contentStart, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Episodes", color = OnBg, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(16.dp))
            seasons.forEach { s ->
                SeasonChip(
                    label = "Season $s",
                    selected = s == season,
                    onClick = { season = s },
                )
                Spacer(Modifier.width(8.dp))
            }
        }

        LazyRow(
            contentPadding = PaddingValues(horizontal = TvDimens.contentStart),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(episodes, key = { it.id }) { video ->
                EpisodeCard(
                    video = video,
                    active = selected?.id == video.id,
                    onClick = { onSelect(video) },
                )
            }
        }
    }
}

@Composable
private fun SeasonChip(label: String, selected: Boolean, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val scale = animateFloatAsState(
        targetValue = if (focused) 1.05f else 1f,
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "seasonChipScale",
    )
    val elevation = animateFloatAsState(
        targetValue = if (focused) 8f else (if (selected) 4f else 0f),
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "seasonChipElevation",
    )

    Box(
        Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(
                when {
                    focused -> BrandAccent
                    selected -> BrandAccent
                    else -> Color.White.copy(alpha = 0.08f)
                }
            )
            .focusScaleLayer(scale)
            .graphicsLayer { shadowElevation = elevation.value }
            .onFocusChanged { focused = it.isFocused }
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    ) {
        Text(
            label,
            color = Color.White,
            fontSize = 12.sp,
            fontWeight = if (focused || selected) FontWeight.Bold else FontWeight.Medium,
            letterSpacing = 0.2.sp,
        )
    }
}

@Composable
private fun EpisodeCard(
    video: dev.digi.digix.data.Video,
    active: Boolean,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scale = animateFloatAsState(
        targetValue = if (focused) 1.03f else 1f,
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "episodeScale",
    )
    val elevation = animateFloatAsState(
        targetValue = if (focused) 12f else 2f,
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "episodeElevation",
    )
    val borderColor by animateColorAsState(
        targetValue = if (focused) Color.White else (if (active) BrandAccent else Color.Transparent),
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "episodeBorder",
    )
    val epColor by animateColorAsState(
        targetValue = if (focused || active) BrandAccent else Muted,
        animationSpec = tween(180, easing = FastOutSlowInEasing),
        label = "episodeNumColor",
    )
    val title = video.name?.takeIf { it.isNotBlank() } ?: video.title ?: "Episode ${video.episode ?: "?"}"
    val m = uiMetrics()

    Column(
        Modifier
            .width(m.d(240.dp))
            .height(m.d(92.dp))
            .graphicsLayer {
                scaleX = scale.value
                scaleY = scale.value
                shadowElevation = elevation.value
            }
            .clip(RoundedCornerShape(TvDimens.corner))
            .background(if (focused) SurfaceFocused else (if (active) BrandAccent.copy(alpha = 0.25f) else Surface))
            .onFocusChanged { focused = it.isFocused }
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Text(
            "E${video.episode ?: "?"}",
            color = epColor,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            letterSpacing = 0.5.sp,
        )
        Text(
            title,
            color = OnBg,
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

private fun shortClock(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    val m = total / 60
    val s = total % 60
    return if (m >= 60) "%d:%02d:%02d".format(m / 60, m % 60, s) else "%d:%02d".format(m, s)
}

@Composable
private fun StreamRow(
    stream: Stream,
    best: Boolean,
    focusRequester: FocusRequester?,
    onPlay: (Stream) -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scale = animateFloatAsState(
        targetValue = if (focused) 1.012f else 1f,
        animationSpec = tween(200, easing = FastOutSlowInEasing),
        label = "streamScale",
    )
    val elevation = animateFloatAsState(
        targetValue = if (focused) 8f else 0f,
        animationSpec = tween(200, easing = FastOutSlowInEasing),
        label = "streamElevation",
    )
    val borderColor by animateColorAsState(
        targetValue = if (focused) Color.White else (if (best) BrandAccent.copy(alpha = 0.4f) else Color.Transparent),
        animationSpec = tween(200, easing = FastOutSlowInEasing),
        label = "streamBorder",
    )
    val nameColor by animateColorAsState(
        targetValue = if (focused) Color.White else OnBg,
        animationSpec = tween(200, easing = FastOutSlowInEasing),
        label = "streamNameColor",
    )

    val modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = TvDimens.contentStart, vertical = 5.dp)
        .graphicsLayer {
            scaleX = scale.value
            scaleY = scale.value
            shadowElevation = elevation.value
        }
        .then(if (focusRequester != null) Modifier.focusRequester(focusRequester) else Modifier)
        .onFocusChanged { focused = it.isFocused }

    // A tv.material3.Card only activates from the D-pad, so a tap on a phone did
    // nothing. A clickable Surface behaves identically for a remote and also
    // takes touch input.
    androidx.compose.material3.Surface(
        onClick = { onPlay(stream) },
        modifier = modifier,
        shape = RoundedCornerShape(TvDimens.corner),
        color = if (focused) SurfaceFocused else Surface,
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                Modifier
                    .width(74.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(if (best) BrandAccent.copy(alpha = 0.18f) else Color.White.copy(alpha = 0.05f))
                    .padding(vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    stream.qualityLabel.ifEmpty { "HD" },
                    color = if (best) BrandAccent else OnBg,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    if (best) "BEST" else if (stream.isCached) "CACHED" else "SOURCE",
                    color = if (best) BrandAccent else MutedDim,
                    fontSize = 9.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.8.sp,
                )
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    stream.name?.replace("\n", " · ") ?: "Stream",
                    color = nameColor,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    stream.title?.lines()?.firstOrNull()?.take(110) ?: stream.infoHash.orEmpty(),
                    color = Muted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val stats = buildList {
                    stream.seeders.takeIf { it > 0 }?.let { add("$it seeders") }
                    stream.sizeLabel?.let { add(it) }
                    stream.audioLabel?.let { label ->
                        add(if (stream.channelLabel != null) "$label ${stream.channelLabel}" else label)
                    }
                    if (stream.audioLabel == null) stream.channelLabel?.let { add(it) }
                    if (stream.isCached) add("instant")
                    if (stream.url != null) add("direct link")
                }
                if (stats.isNotEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stats.joinToString("  ·  "),
                        color = if (stream.audioLabel == "Atmos") BrandAccent else MutedDim,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.width(12.dp))
            Box(
                Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(50))
                    .background(if (focused) BrandAccent else Color.White.copy(alpha = 0.08f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Filled.PlayArrow, contentDescription = null, tint = if (focused) Color.White else OnBg, modifier = Modifier.size(18.dp))
            }
        }
    }
}
