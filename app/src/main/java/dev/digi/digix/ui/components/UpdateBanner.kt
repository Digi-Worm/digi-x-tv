package dev.digi.digix.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.digi.digix.DigiXApp
import dev.digi.digix.data.UpdateManager
import dev.digi.digix.data.UpdateState
import dev.digi.digix.ui.theme.BrandAccent
import dev.digi.digix.ui.theme.Muted
import dev.digi.digix.ui.theme.MutedDim
import dev.digi.digix.ui.theme.OnBg
import dev.digi.digix.ui.theme.SurfaceFocused
import dev.digi.digix.ui.theme.SurfaceHigh
import dev.digi.digix.ui.theme.TvDimens
import dev.digi.digix.ui.theme.uiMetrics

/**
 * Self-contained update banner for the shell.
 *
 * It reads [DigiXApp.instance.updateManager] itself, so the host only has to
 * place it once — no state hoisting or callbacks are required:
 *
 * ```
 * // In AppRoot, inside ResponsiveScope, between the header spacer and the
 * // content Box of the root Column:
 * UpdateBanner()
 * ```
 *
 * Because it emits nothing for [UpdateState.Idle], [UpdateState.Checking] and
 * a failed background check, it takes zero height until a newer release is
 * actually available (or a download / install retry is in progress). Tapping
 * the strip advances the flow: Update → download + install, Install → re-open
 * the installer, Retry → retry the failed step.
 *
 * For a floating overlay instead of a strip, align it at the top of the
 * content Box, e.g. `Modifier.align(Alignment.TopCenter).padding(top = 8.dp)`.
 */
@Composable
fun UpdateBanner(
    modifier: Modifier = Modifier,
    manager: UpdateManager = DigiXApp.instance.updateManager,
) {
    val state by manager.state.collectAsState()

    // Build a plain model first so the layout code below has no smart-cast
    // issues on the delegated state value and early-returns cleanly.
    val model: BannerModel = when (val s = state) {
        is UpdateState.Available -> BannerModel(
            title = "Update available · v${s.info.versionName} (build ${s.info.versionCode})",
            detail = s.info.notes
                .trim()
                .lineSequence()
                .filter { it.isNotBlank() }
                .take(2)
                .joinToString(" · ")
                .take(160)
                .ifBlank { "Tap Update to download and install." },
            action = "Update",
            enabled = true,
            onClick = { manager.downloadAndInstall(s.info) },
        )

        is UpdateState.Downloading -> {
            val percent = if (s.progress >= 0f) {
                "${(s.progress * 100f).toInt().coerceIn(0, 100)}%"
            } else {
                "…"
            }
            BannerModel(
                title = "Downloading update" + (s.info?.let { " v${it.versionName}" } ?: ""),
                detail = if (s.progress >= 0f) "$percent downloaded" else "Starting download…",
                action = percent,
                enabled = false,
                onClick = {},
            )
        }

        is UpdateState.ReadyToInstall -> BannerModel(
            title = "Update" + (s.info?.let { " v${it.versionName}" } ?: "") + " is ready to install",
            detail = "Tap Install to open the Android package installer.",
            action = "Install",
            enabled = true,
            onClick = { manager.installReady() },
        )

        is UpdateState.Failed -> {
            // A silent background-check failure (info == null) never nags on
            // the shell; Settings shows it instead.
            if (s.info == null) return
            BannerModel(
                title = when {
                    s.signingConflict -> "One-time reinstall needed for this update"
                    s.needsInstallPermission -> "Allow installs to finish updating"
                    else -> "Update didn't finish"
                },
                detail = s.message,
                action = if (s.signingConflict) "Release page" else "Retry",
                enabled = true,
                onClick = { manager.retry() },
            )
        }

        // Idle / Checking: nothing to show.
        else -> return
    }

    var focused by remember { mutableStateOf(false) }
    val m = uiMetrics()
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = m.d(TvDimens.contentStart), vertical = m.d(8.dp))
            .onFocusChanged { focused = it.isFocused }
            .clip(RoundedCornerShape(m.d(TvDimens.corner)))
            .background(if (focused) SurfaceFocused else SurfaceHigh)
            .border(
                m.d(1.dp),
                if (focused) BrandAccent else SurfaceHigh,
                RoundedCornerShape(m.d(TvDimens.corner)),
            )
            .clickable(enabled = model.enabled) { model.onClick() }
            .padding(horizontal = m.d(16.dp), vertical = m.d(10.dp)),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                text = model.title,
                color = OnBg,
                fontSize = m.f(13.5f),
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (model.detail.isNotBlank()) {
                Spacer(Modifier.height(m.d(2.dp)))
                Text(
                    text = model.detail,
                    color = Muted,
                    fontSize = m.f(11.5f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(m.d(12.dp)))
        Text(
            text = model.action,
            color = if (model.enabled) BrandAccent else MutedDim,
            fontSize = m.f(12f),
            fontWeight = FontWeight.Bold,
        )
    }
}

private data class BannerModel(
    val title: String,
    val detail: String,
    val action: String,
    val enabled: Boolean,
    val onClick: () -> Unit,
)
