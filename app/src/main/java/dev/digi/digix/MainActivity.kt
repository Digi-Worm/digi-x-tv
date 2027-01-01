package dev.digi.digix

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import dev.digi.digix.cast.CastReceiverHub
import dev.digi.digix.cast.CastReceiverService
import dev.digi.digix.ui.AppRoot
import dev.digi.digix.ui.theme.DigiXTheme

class MainActivity : ComponentActivity() {
    /**
     * Android 13+ drops notifications unless this is granted at runtime. The
     * update checker can only *detect* without it, so the request has to happen
     * somewhere reachable; asking once at first launch is the least intrusive
     * place. A denial is fine - the Settings row remains the manual path.
     */
    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            android.util.Log.i("MainActivity", "POST_NOTIFICATIONS granted=$granted")
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleDeepLink(intent)
        requestNotificationPermissionIfNeeded()
        // On a TV keep the cast receiver alive in a foreground service so phones
        // can find and cast to this TV even after the viewer presses Home or
        // closes the app. On phones the receiver stays in-process only.
        if (CastReceiverHub.isTelevision(this)) CastReceiverService.start(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
        setContent {
            DigiXTheme {
                AppRoot()
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleDeepLink(intent)
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.TIRAMISU) return
        val granted = androidx.core.content.ContextCompat.checkSelfPermission(
            this,
            android.Manifest.permission.POST_NOTIFICATIONS,
        ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) return
        runCatching {
            notificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }.onFailure {
            android.util.Log.w("MainActivity", "notification permission request failed", it)
        }
    }

    /**
     * Accepts digix://detail/<type>/<id> and digix://stream/<infoHash>[/<fileIdx>].
     * Detail links open the title straight from Android TV home screen channels
     * and Watch Next rows; stream links hand a torrent straight to the player.
     */
    private fun handleDeepLink(intent: android.content.Intent?) {
        val uri = intent?.data ?: return
        val data = uri.toString()
        val path = data.removePrefix("digix://").removePrefix("https://")
            .substringBefore('?')
        val parts = path.split('/').filter { it.isNotBlank() }
        if (parts.size >= 2 && parts[0] == "stream") {
            val hash = parts[1]
            val idx = parts.getOrNull(2)?.toIntOrNull() ?: 0
            DigiXApp.instance.deepLinkStream = dev.digi.digix.data.Stream(
                name = "Deep link",
                infoHash = hash,
                fileIdx = idx,
            )
        } else if (parts.size >= 3 && parts[0] == "detail") {
            val type = parts[1]
            val id = runCatching { java.net.URLDecoder.decode(parts[2], "UTF-8") }.getOrDefault(parts[2])
            val addonUrl = uri.getQueryParameter("addon").orEmpty()
            val title = uri.getQueryParameter("title")?.takeIf { it.isNotBlank() } ?: id
            val poster = uri.getQueryParameter("poster")?.takeIf { it.isNotBlank() }
            val bg = uri.getQueryParameter("bg")?.takeIf { it.isNotBlank() }
            DigiXApp.instance.deepLinkDetail.value = DigiXApp.DeepLinkDetail(
                meta = dev.digi.digix.data.Meta(
                    id = id,
                    name = title,
                    poster = poster,
                    background = bg,
                    sourceAddon = addonUrl.takeIf { it.isNotBlank() },
                    sourceType = type,
                ),
                addonUrl = addonUrl,
            )
        }
    }
}