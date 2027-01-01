package dev.digi.digix.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.digi.digix.DigiXApp
import dev.digi.digix.data.QualityTier
import dev.digi.digix.data.StorageJanitor
import dev.digi.digix.data.TvHomeChannels
import dev.digi.digix.data.UpdateState
import dev.digi.digix.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun SettingsScreen(
    castInfo: dev.digi.digix.ui.CastInfo? = null,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var cacheLabel by remember { mutableStateOf("measuring…") }
    var torrentLabel by remember { mutableStateOf("measuring…") }
    var busy by remember { mutableStateOf(false) }
    var lastClean by remember { mutableStateOf<String?>(null) }

    val checker = remember { DigiXApp.instance.updateChecker }
    val updateState by checker.state.collectAsState()
    val available by checker.available.collectAsState()
    val autoPlayNext by remember { DigiXApp.instance.libraryStore.autoPlayNext() }
        .collectAsState(initial = true)
    val preferredQuality by remember { DigiXApp.instance.libraryStore.preferredQuality() }
        .collectAsState(initial = QualityTier.AUTO)
    val preferredAudio by remember { DigiXApp.instance.libraryStore.preferredAudioLanguage() }
        .collectAsState(initial = "Auto")
    var syncingHome by remember { mutableStateOf(false) }
    var homeSyncNote by remember { mutableStateOf<String?>(null) }
    val audioPresets = remember {
        listOf(
            "Auto", "English", "Hindi", "Tamil", "Telugu", "Malayalam",
            "Kannada", "Punjabi", "Bengali", "Marathi", "Japanese", "Korean", "Spanish",
        )
    }

    fun refresh() {
        scope.launch {
            val (cache, torrents) = withContext(Dispatchers.IO) {
                StorageJanitor.dirSize(context.cacheDir) to
                    StorageJanitor.dirSize(File(context.filesDir, "torrents"))
            }
            cacheLabel = StorageJanitor.formatBytes(cache)
            torrentLabel = StorageJanitor.formatBytes(torrents)
        }
    }

    LaunchedEffect(Unit) { refresh() }

    val m = uiMetrics()
    Column(
        modifier
            .fillMaxSize()
            .background(Bg)
            // Six setting lines plus the storage row do not fit a phone in
            // portrait; without a scroll the last row was unreachable.
            .verticalScroll(rememberScrollState())
            .padding(bottom = m.d(28.dp)),
    ) {
        Row(
            modifier = Modifier.padding(
                start = m.d(TvDimens.contentStart),
                end = m.d(TvDimens.contentStart),
                top = m.d(24.dp),
                bottom = m.d(14.dp),
            ),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                "DX",
                color = BrandAccent,
                fontSize = m.f(25f),
                fontWeight = FontWeight.Black,
                letterSpacing = m.f(-1.4f),
            )
            Spacer(Modifier.width(m.d(9.dp)))
            Column {
                Text(
                    "Digi X TV",
                    color = OnBg,
                    fontSize = m.f(21f),
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    "Settings & Preferences",
                    color = Muted,
                    fontSize = m.f(12f),
                )
            }
        }

        SettingLine("App Name", "Digi X TV")
        // Show the exact build. versionName now encodes it (e.g. 2.2.0-b21) and
        // the raw versionCode is included so two builds can always be told apart,
        // which is what "is my TV actually updated?" depends on.
        SettingLine(
            "Version",
            "${dev.digi.digix.BuildConfig.VERSION_NAME} " +
                "(build ${dev.digi.digix.BuildConfig.VERSION_CODE} · TV / Mobile)"
        )

        // Manual update check. Automatic checks run at most once a day, so this is
        // the path a user takes when they know a release just shipped.
        //
        // Copy is deliberately generic: it states the verdict, not the transport.
        // The old "Could not reach GitHub" wording was both unhelpful and often
        // wrong - the failure was a main-thread network call, not a dead network.
        val updateValue = when (updateState) {
            is UpdateState.Checking -> "Checking for a new version…"
            is UpdateState.Available -> {
                // Name the build you are moving to. "A new version" alone left no
                // way to tell what would actually be installed.
                val target = available?.versionCode ?: 0
                val name = available?.tagName?.takeIf { it.isNotBlank() }
                buildString {
                    append("Version ")
                    append(name ?: "newer")
                    if (target > 0) {
                        append(" (build ")
                        append(target)
                        append(")")
                    }
                    append(" is available. Tap to download and install.")
                }
            }
            is UpdateState.UpToDate ->
                "You have the latest version (build ${dev.digi.digix.BuildConfig.VERSION_CODE})."
            is UpdateState.Failed ->
                "Couldn't check for updates right now. Tap to try again."
            is UpdateState.Idle -> "Tap to check for a new version."
        }
        ActionLine(
            title = "Check for updates",
            value = updateValue,
            action = when (updateState) {
                is UpdateState.Checking -> "Checking…"
                is UpdateState.Available -> "Update now"
                else -> "Check now"
            },
            enabled = updateState !is UpdateState.Checking,
            onClick = {
                if (updateState is UpdateState.Available) {
                    checker.openDownloadActivity()
                } else {
                    scope.launch { checker.checkNow() }
                }
            },
        )
        ActionLine(
            title = "Auto-play next episode",
            value = if (autoPlayNext) {
                "On · Plays the next episode automatically when one ends (with an 8s countdown)"
            } else {
                "Off · Stops at the end of an episode; use Next in the player to advance"
            },
            action = if (autoPlayNext) "Turn off" else "Turn on",
            enabled = true,
            onClick = {
                scope.launch { DigiXApp.instance.libraryStore.setAutoPlayNext(!autoPlayNext) }
            },
        )
        ActionLine(
            title = "Default Video Quality",
            value = "${preferredQuality.label} · ${preferredQuality.description}",
            action = "Change",
            enabled = true,
            onClick = {
                val tiers = QualityTier.entries
                val next = tiers[(tiers.indexOf(preferredQuality) + 1) % tiers.size]
                scope.launch { DigiXApp.instance.libraryStore.setPreferredQuality(next) }
            },
        )
        ActionLine(
            title = "Default Audio Language",
            value = if (preferredAudio == "Auto") {
                "Auto · Plays each title's best available language"
            } else {
                "$preferredAudio · Auto-selects $preferredAudio track or source whenever available"
            },
            action = "Change",
            enabled = true,
            onClick = {
                val idx = audioPresets.indexOfFirst { it.equals(preferredAudio, ignoreCase = true) }
                val next = audioPresets[(idx + 1) % audioPresets.size]
                scope.launch { DigiXApp.instance.libraryStore.setPreferredAudioLanguage(next) }
            },
        )
        ActionLine(
            title = "TV Home Screen Channels",
            value = homeSyncNote ?: "Keep New Movies, Trending & Watch Next updated on your TV home screen",
            action = if (syncingHome) "Syncing…" else "Refresh now",
            enabled = !syncingHome,
            onClick = {
                syncingHome = true
                scope.launch {
                    TvHomeChannels.syncFromAddons(context)
                    syncingHome = false
                    homeSyncNote = "Home screen channels refreshed just now"
                }
            },
        )
        SettingLine("UI Theme", "Cinema Dark (4K HDR)")
        SettingLine("Addons & Catalogs", "Managed dynamically via Addons tab")
        SettingLine("Playback Engine", "ExoPlayer Hardware Decoding & High-Performance Torrent Engine")
        SettingLine("Account", "Not required — fully local, zero tracking")
        // Shown so a phone on a network where multicast is blocked can still
        // connect by typing the address.
        castInfo?.let { info ->
            val where = info.host?.let { "$it : ${info.port}" } ?: "Unavailable — no LAN address"
            SettingLine("Cast to this TV", info.name + " · " + where)
        }

        Spacer(Modifier.height(m.d(9.dp)))

        ActionLine(
            title = "Storage & Memory",
            value = "Cache $cacheLabel  •  Streams $torrentLabel  •  auto-cleans every 15 min",
            action = if (busy) "Cleaning…" else "Clean now",
            enabled = !busy,
            onClick = {
                busy = true
                scope.launch {
                    StorageJanitor.sweep(context, aggressive = true)
                    busy = false
                    lastClean = "Freed cache and stream residue"
                    refresh()
                }
            },
        )
        lastClean?.let {
            Text(
                it,
                color = BrandSuccess,
                fontSize = m.f(11.5f),
                modifier = Modifier.padding(start = m.d(TvDimens.contentStart), top = m.d(6.dp)),
            )
        }
    }
}

@Composable
private fun SettingLine(title: String, value: String) {
    val m = uiMetrics()
    Column(
        Modifier
            .padding(horizontal = m.d(TvDimens.contentStart), vertical = m.d(4.dp))
            .fillMaxWidth()
            .clip(RoundedCornerShape(m.d(TvDimens.corner)))
            .background(Surface)
            .padding(horizontal = m.d(18.dp), vertical = m.d(12.dp)),
    ) {
        Text(title, color = OnBg, fontSize = m.f(14f), fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(m.d(3.dp)))
        Text(value, color = Muted, fontSize = m.f(12f))
    }
}

/** Focusable row so the remote can trigger a manual sweep. */
@Composable
private fun ActionLine(
    title: String,
    value: String,
    action: String,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val m = uiMetrics()
    Row(
        Modifier
            .padding(horizontal = m.d(TvDimens.contentStart), vertical = m.d(4.dp))
            .fillMaxWidth()
            .onFocusChanged { focused = it.isFocused }
            .clip(RoundedCornerShape(m.d(TvDimens.corner)))
            .background(if (focused) SurfaceFocused else Surface)
            .border(m.d(1.dp), if (focused) BrandAccent else SurfaceHigh, RoundedCornerShape(m.d(TvDimens.corner)))
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = m.d(18.dp), vertical = m.d(12.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = OnBg, fontSize = m.f(14f), fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(m.d(3.dp)))
            Text(value, color = Muted, fontSize = m.f(12f))
        }
        Spacer(Modifier.width(m.d(14.dp)))
        Text(
            action,
            color = if (enabled) BrandAccent else MutedDim,
            fontSize = m.f(12f),
            fontWeight = FontWeight.Bold,
        )
    }
}
