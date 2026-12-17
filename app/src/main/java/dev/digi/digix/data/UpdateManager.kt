package dev.digi.digix.data

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.Signature
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.core.content.FileProvider
import dev.digi.digix.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A newer release advertised by the project's public GitHub repo.
 *
 * [versionCode] is what gates installation: it must be strictly greater than
 * the running build's `BuildConfig.VERSION_CODE`, so a stale or hand-edited
 * manifest can never downgrade an installed app.
 */
data class UpdateInfo(
    val versionName: String,
    val versionCode: Int,
    val apkUrl: String,
    val notes: String = "",
    val sha256: String? = null,
    val sizeBytes: Long? = null,
    /** "version.json" or "github-release" — only used for logs/diagnostics. */
    val source: String = "version.json",
)

/**
 * Observable state of the in-app update channel.
 *
 * Only these states are ever published; the UI (Settings row and the optional
 * [dev.digi.digix.ui.components.UpdateBanner]) renders each one directly.
 */
sealed interface UpdateState {
    /** Nothing to report. Also the state after a manual check that found no newer build. */
    data object Idle : UpdateState

    /** A manifest fetch is in flight. */
    data object Checking : UpdateState

    /** A newer build exists on GitHub and is ready to be downloaded. */
    data class Available(val info: UpdateInfo) : UpdateState

    /**
     * Downloading the APK. [progress] is 0f..1f, or negative when the server
     * did not report a content length (indeterminate).
     */
    data class Downloading(val progress: Float, val info: UpdateInfo? = null) : UpdateState

    /** The APK is on disk and the system installer has been (or can be) opened. */
    data class ReadyToInstall(val apkFile: File, val info: UpdateInfo? = null) : UpdateState

    /**
     * Something went wrong. [info] is kept when an update was already known so
     * the UI can offer a retry. [needsInstallPermission] means the user must
     * allow "install unknown apps" for Digi X TV and then retry.
     */
    data class Failed(
        val message: String,
        val info: UpdateInfo? = null,
        val needsInstallPermission: Boolean = false,
        /** The downloaded APK is signed with a different key than this install. */
        val signingConflict: Boolean = false,
    ) : UpdateState
}

/**
 * In-app update channel backed by the public GitHub repo.
 *
 * Sources, in order:
 *  1. `version.json` on the `main` branch (the release manager commits it
 *     alongside the GitHub release),
 *  2. the GitHub Releases API's latest release, as a fallback if raw
 *     GitHub is unreachable or the file is missing.
 *
 * Update checks are cheap and quiet:
 *  - an automatic check runs at most once per [AUTO_CHECK_INTERVAL_MS] (6 h),
 *    and a failed automatic check is retried no sooner than
 *    [FAILED_RETRY_BACKOFF_MS] (15 min) after the previous attempt;
 *  - an automatic failure never changes the visible state;
 *  - checks never overlap, and a check never clobbers an in-flight download;
 *  - only `https://` manifest/APK URLs are accepted;
 *  - optional `sha256` / `sizeBytes` from the manifest are verified when present.
 *
 * Installation:
 *  - the APK is staged at `cacheDir/updates/update.apk` and shared with the
 *    system package installer through `FileProvider` (authority
 *    `${applicationId}.fileprovider`, configured in `res/xml/file_paths.xml`);
 *  - on Android 8+ the app must be allowed to install unknown apps. When it is
 *    not, the manager opens the per-app setting and publishes [UpdateState.Failed]
 *    with [UpdateState.Failed.needsInstallPermission] = true; calling
 *    [retry] / [downloadAndInstall] again after returning reuses the downloaded
 *    APK and opens the installer without downloading twice;
 *  - every step is wrapped so a missing installer activity, a blocked
 *    download, or a full cache can never crash the app.
 *
 * All blocking network and disk work runs on the manager's own IO scope; the
 * public methods are non-blocking and safe to call from the main thread.
 */
class UpdateManager(
    context: Context,
    private val http: OkHttpClient = defaultHttpClient(),
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
) {
    private val context: Context = context.applicationContext
    private val prefs = this.context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _state = MutableStateFlow<UpdateState>(UpdateState.Idle)
    /** Current update state. Collected by the Settings row and the optional UpdateBanner. */
    val state: StateFlow<UpdateState> = _state.asStateFlow()

    private val _lastCheckAt = MutableStateFlow(
        prefs.getLong(KEY_LAST_SUCCESS_MS, 0L).takeIf { it > 0L },
    )
    /** Epoch millis of the last *successful* manifest fetch (persisted), or null if never. */
    val lastCheckAt: StateFlow<Long?> = _lastCheckAt.asStateFlow()

    /** Version currently installed; shown in Settings. */
    val currentVersionName: String get() = BuildConfig.VERSION_NAME
    val currentVersionCode: Int get() = BuildConfig.VERSION_CODE

    private val checking = AtomicBoolean(false)
    private val downloading = AtomicBoolean(false)

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * Check GitHub for a newer build.
     *
     * @param force `false` (auto-check) honours the 6 h throttle and stays quiet
     *   if the network or manifest fails. `true` (manual "Check" in Settings)
     *   bypasses the throttle and reports failures through [UpdateState.Failed].
     */
    fun checkForUpdate(force: Boolean = false) {
        if (downloading.get()) return
        if (!checking.compareAndSet(false, true)) return
        scope.launch {
            try {
                val now = System.currentTimeMillis()
                if (!force && !autoCheckAllowed(now)) return@launch
                val prior = _state.value
                // An automatic check must not reset an update that was already
                // found or downloaded earlier in this process.
                if (!force && (prior is UpdateState.Available || prior is UpdateState.ReadyToInstall)) {
                    return@launch
                }
                prefs.edit().putLong(KEY_LAST_ATTEMPT_MS, now).apply()
                _state.value = UpdateState.Checking

                val latest = fetchLatest()

                if (downloading.get()) {
                    // A download started while the manifest was in flight; do
                    // not overwrite its state with the check result.
                    if (latest != null) prefs.edit().putLong(KEY_LAST_SUCCESS_MS, now).apply()
                    return@launch
                }

                if (latest == null) {
                    if (force) {
                        _state.value = UpdateState.Failed(
                            message = "Couldn't check for updates. Check the connection and try again.",
                            info = prior.infoOrNull(),
                        )
                    } else {
                        // Automatic checks fail silently: leave the UI untouched.
                        _state.value = prior
                    }
                    return@launch
                }

                prefs.edit().putLong(KEY_LAST_SUCCESS_MS, now).apply()
                _lastCheckAt.value = now
                // Never downgrade: equal or older builds mean "up to date".
                _state.value = if (latest.versionCode > BuildConfig.VERSION_CODE) {
                    UpdateState.Available(latest)
                } else {
                    UpdateState.Idle
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "update check failed", t)
                if (force) {
                    _state.value = UpdateState.Failed(
                        message = "Couldn't check for updates. Check the connection and try again.",
                    )
                }
            } finally {
                checking.set(false)
            }
        }
    }

    /**
     * Download [info]'s APK (or reuse an already-verified copy) and hand it to
     * the Android package installer. Non-blocking; progress shows up in [state].
     */
    fun downloadAndInstall(info: UpdateInfo) {
        if (!downloading.compareAndSet(false, true)) return
        scope.launch {
            try {
                val apk = apkFile()
                if (isCachedApkUsable(info, apk)) {
                    // Already downloaded in a previous attempt (e.g. the user
                    // just came back from granting "install unknown apps").
                    launchInstaller(info, apk)
                } else {
                    _state.value = UpdateState.Downloading(progress = -1f, info = info)
                    if (downloadApk(info, apk)) {
                        launchInstaller(info, apk)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Log.w(TAG, "update download/install failed", t)
                _state.value = UpdateState.Failed(
                    message = "Update failed: ${t.message ?: "unknown error"}",
                    info = info,
                )
            } finally {
                downloading.set(false)
            }
        }
    }

    /**
     * Retry whatever the last failed step was:
     *  - a known update (download failed, or install permission was missing)
     *    is downloaded/reused and the installer is opened again;
     *  - a failed manifest check runs a fresh forced check.
     */
    fun retry() {
        when (val s = _state.value) {
            is UpdateState.Failed -> {
                if (s.signingConflict) {
                    openReleasePage()
                    return
                }
                val info = s.info
                if (info != null) downloadAndInstall(info) else checkForUpdate(force = true)
            }
            is UpdateState.Available -> downloadAndInstall(s.info)
            is UpdateState.ReadyToInstall -> installReady()
            else -> checkForUpdate(force = true)
        }
    }

    /** Re-open the installer for an APK that is already staged on disk. */
    fun installReady() {
        val s = _state.value as? UpdateState.ReadyToInstall ?: return
        if (downloading.get()) return
        val apk = s.apkFile
        if (!apk.isFile || apk.length() <= 0L) {
            // The cache was cleared (or the file never finished writing):
            // fall back to a normal download rather than opening a dead URI.
            val info = s.info
            if (info != null) downloadAndInstall(info) else checkForUpdate(force = true)
            return
        }
        launchInstaller(s.info, apk)
    }

    /**
     * Hide a finished/failed update prompt. Ignored while a check or download
     * is running, and never deletes a downloaded APK.
     */
    fun dismiss() {
        if (downloading.get() || checking.get()) return
        when (_state.value) {
            is UpdateState.Available,
            is UpdateState.ReadyToInstall,
            is UpdateState.Failed -> _state.value = UpdateState.Idle
            else -> Unit
        }
    }

    // ── Manifest fetch + parsing ─────────────────────────────────────────────

    private fun fetchLatest(): UpdateInfo? {
        // Primary: the small version.json committed to main by the release step.
        getJson(VERSION_MANIFEST_URL)?.let { body ->
            parseVersionManifest(body)?.let { return it }
        }
        // Fallback: GitHub Releases API. Its tag/asset names carry the build
        // number ("v2.2.0-b10" / "DigiX-TV-v2.2.0-b10.apk").
        getJson(RELEASES_API_URL)?.let { body ->
            parseGithubRelease(body)?.let { return it }
        }
        return null
    }

    private fun getJson(url: String): String? = try {
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .header("User-Agent", userAgent())
            .header("Cache-Control", "no-cache")
            .build()
        http.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                Log.d(TAG, "GET $url -> HTTP ${response.code}")
                null
            } else {
                response.body?.string()
            }
        }
    } catch (ce: CancellationException) {
        throw ce
    } catch (t: Throwable) {
        Log.d(TAG, "GET $url failed: ${t.message}")
        null
    }

    /** Parses `version.json`: {"versionName","versionCode","apkUrl","notes","sha256"?,"sizeBytes"?}. */
    private fun parseVersionManifest(body: String): UpdateInfo? = runCatching {
        val obj = json.parseToJsonElement(body).jsonObject
        val versionName = obj.string("versionName")?.trim().orEmpty()
        val versionCode = obj.int("versionCode") ?: 0
        val apkUrl = obj.string("apkUrl")?.trim().orEmpty()
        if (versionName.isEmpty() || versionCode <= 0 || !isHttps(apkUrl)) return@runCatching null
        UpdateInfo(
            versionName = versionName,
            versionCode = versionCode,
            apkUrl = apkUrl,
            notes = obj.string("notes")?.trim().orEmpty(),
            sha256 = normalizeSha256(obj.string("sha256")),
            sizeBytes = obj.long("sizeBytes")?.takeIf { it > 0L },
            source = "version.json",
        )
    }.getOrNull()

    /**
     * Parses `GET /repos/Digi-Worm/digi-x-tv/releases/latest`.
     * Requires the tag (or APK asset name) to carry a build number, e.g.
     * `v2.2.0-b10` / `DigiX-TV-v2.2.0-b10.apk`, because without a comparable
     * versionCode we refuse to guess whether an update is newer.
     */
    private fun parseGithubRelease(body: String): UpdateInfo? = runCatching {
        val obj = json.parseToJsonElement(body).jsonObject
        val tag = obj.string("tag_name")?.trim().orEmpty()
        val assets = (obj["assets"] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()
        val asset = assets.firstOrNull { a ->
            val name = a.string("name").orEmpty()
            name.endsWith(".apk", ignoreCase = true) && name.contains("digix", ignoreCase = true)
        } ?: assets.firstOrNull { a ->
            a.string("name").orEmpty().endsWith(".apk", ignoreCase = true)
        } ?: return@runCatching null
        val apkUrl = asset.string("browser_download_url")?.trim().orEmpty()
        if (!isHttps(apkUrl)) return@runCatching null
        val parsed = parseVersionTag(tag) ?: parseVersionTag(asset.string("name").orEmpty())
            ?: return@runCatching null
        UpdateInfo(
            versionName = parsed.first,
            versionCode = parsed.second,
            apkUrl = apkUrl,
            notes = obj.string("body")?.trim().orEmpty(),
            sha256 = normalizeSha256(asset.string("digest")),
            sizeBytes = asset.long("size")?.takeIf { it > 0L },
            source = "github-release",
        )
    }.getOrNull()

    // ── Download ─────────────────────────────────────────────────────────────

    private fun apkFile(): File = File(File(context.cacheDir, UPDATES_DIR), APK_FILE_NAME)

    private fun isCachedApkUsable(info: UpdateInfo, apk: File): Boolean {
        if (!apk.isFile || apk.length() <= 0L) return false
        if (prefs.getInt(KEY_APK_VERSION_CODE, 0) != info.versionCode) return false
        if (info.sizeBytes != null && apk.length() != info.sizeBytes) return false
        val expected = info.sha256
        if (expected != null) {
            val actual = sha256Of(apk) ?: return false
            if (!actual.equals(expected, ignoreCase = true)) return false
        }
        return true
    }

    /**
     * Streams the APK to a `.part` file, checking size/checksum when known,
     * then atomically-ish renames it onto `update.apk`. Returns true only when
     * the final file is complete and verified.
     */
    private fun downloadApk(info: UpdateInfo, target: File): Boolean {
        val dir = target.parentFile
        if (dir == null || (!dir.exists() && !dir.mkdirs())) {
            _state.value = UpdateState.Failed(
                message = "Couldn't prepare storage for the update. Free some space and try again.",
                info = info,
            )
            return false
        }
        val part = File(dir, "$APK_FILE_NAME.part")
        var total = info.sizeBytes?.takeIf { it > 0L } ?: -1L
        try {
            val request = Request.Builder()
                .url(info.apkUrl)
                .header("Accept", "application/octet-stream")
                .header("User-Agent", userAgent())
                .header("Cache-Control", "no-cache")
                .build()
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    _state.value = UpdateState.Failed(
                        message = "Update download failed (HTTP ${response.code}). Please try again later.",
                        info = info,
                    )
                    return false
                }
                val body = response.body ?: run {
                    _state.value = UpdateState.Failed(
                        message = "Update download returned an empty body. Please try again.",
                        info = info,
                    )
                    return false
                }
                val declared = body.contentLength()
                if (declared > 0L) total = declared
                if (total > 0L) {
                    // Leave a little slack so filling the data partition during
                    // the download (a 1 GB TV box!) cannot fail the install.
                    val free = runCatching { dir.usableSpace }.getOrDefault(0L)
                    if (free > 0L && free < total + FREE_SPACE_HEADROOM_BYTES) {
                        _state.value = UpdateState.Failed(
                            message = "Not enough free storage for the update. Free some space and try again.",
                            info = info,
                        )
                        return false
                    }
                }

                _state.value = UpdateState.Downloading(
                    progress = if (total > 0L) 0f else -1f,
                    info = info,
                )
                var done = 0L
                var lastPct = -1
                var lastEmitMs = 0L
                body.byteStream().use { input ->
                    FileOutputStream(part).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val read = input.read(buffer)
                            if (read < 0) break
                            if (read == 0) continue
                            output.write(buffer, 0, read)
                            done += read
                            if (total > 0L) {
                                val pct = ((done * 100L) / total).toInt().coerceIn(0, 100)
                                val now = System.currentTimeMillis()
                                // Cap state updates at ~8/s so a fast Wi-Fi link
                                // does not recompose the banner for every chunk.
                                if (pct != lastPct && (pct == 100 || now - lastEmitMs >= 120L)) {
                                    lastPct = pct
                                    lastEmitMs = now
                                    _state.value = UpdateState.Downloading(
                                        progress = (done.toFloat() / total.toFloat()).coerceIn(0f, 1f),
                                        info = info,
                                    )
                                }
                            }
                        }
                        output.flush()
                    }
                }

                if (total > 0L && done != total) {
                    _state.value = UpdateState.Failed(
                        message = "Update download was incomplete. Please try again.",
                        info = info,
                    )
                    return false
                }
                if (info.sizeBytes != null && done != info.sizeBytes) {
                    _state.value = UpdateState.Failed(
                        message = "Update download was incomplete. Please try again.",
                        info = info,
                    )
                    return false
                }
                if (info.sha256 != null) {
                    val actual = sha256Of(part)
                    if (actual == null || !actual.equals(info.sha256, ignoreCase = true)) {
                        _state.value = UpdateState.Failed(
                            message = "Update download was corrupted (checksum mismatch). Please try again.",
                            info = info,
                        )
                        return false
                    }
                }

                if (target.exists()) target.delete()
                if (!part.renameTo(target)) {
                    part.copyTo(target, overwrite = true)
                    part.delete()
                }
            }
            prefs.edit().putInt(KEY_APK_VERSION_CODE, info.versionCode).apply()
            return true
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Log.w(TAG, "update download failed", t)
            _state.value = UpdateState.Failed(
                message = "Update download failed. Check the connection and try again.",
                info = info,
            )
            return false
        } finally {
            runCatching { if (part.exists()) part.delete() }
        }
    }

    // ── Install hand-off ─────────────────────────────────────────────────────

    /**
     * Hands the verified APK to Android's package installer. Never throws:
     * every failure becomes [UpdateState.Failed] with an actionable message.
     */
    private fun launchInstaller(info: UpdateInfo?, apk: File) {
        if (needsInstallPermission()) {
            val opened = openUnknownSourcesSettings()
            _state.value = UpdateState.Failed(
                message = if (opened) {
                    "Allow installs from Digi X TV in the screen that just opened, then come back and tap Retry."
                } else {
                    "Allow installs from Digi X TV in system settings, then come back and tap Retry."
                },
                info = info,
                needsInstallPermission = true,
            )
            return
        }
        if (signingMismatch(apk)) {
            // Android refuses to replace an app whose signing key differs. This
            // is a one-time migration when moving from a build signed on another
            // machine: the viewer has to uninstall the old app once, then install
            // the new APK. Opening the release page gives them a way to get it.
            _state.value = UpdateState.Failed(
                message = "This update is signed with a new key, so Android can't install it over the old Digi X TV. " +
                    "Uninstall the old app once, then install the update from the GitHub release page.",
                info = info,
                signingConflict = true,
            )
            return
        }
        try {
            val uri: Uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apk,
            )
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, APK_MIME)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                // Some TV package installers only persist the read grant from
                // ClipData, not from the data URI; include both.
                clipData = ClipData.newRawUri(APK_FILE_NAME, uri)
            }
            context.startActivity(intent)
            _state.value = UpdateState.ReadyToInstall(apkFile = apk, info = info)
        } catch (t: Throwable) {
            Log.w(TAG, "could not launch package installer", t)
            _state.value = UpdateState.Failed(
                message = "Couldn't open the Android package installer. You can download the update manually from the GitHub releases page.",
                info = info,
            )
        }
    }

    private fun needsInstallPermission(): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !runCatching { context.packageManager.canRequestPackageInstalls() }.getOrDefault(false)

    /**
     * True only when both this install and the downloaded APK expose signing
     * certificates and they do not overlap. Unknown/unreadable archives are
     * treated as compatible and handed to the system installer as before.
     */
    private fun signingMismatch(apk: File): Boolean {
        val current = currentSignerDigests() ?: return false
        val incoming = archiveSignerDigests(apk) ?: return false
        if (current.isEmpty() || incoming.isEmpty()) return false
        return current.intersect(incoming).isEmpty()
    }

    private fun currentSignerDigests(): Set<String>? = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageInfo(context.packageName, PackageManager.GET_SIGNATURES)
        }
        signerDigests(info)
    }.getOrNull()

    private fun archiveSignerDigests(apk: File): Set<String>? = runCatching {
        val pm = context.packageManager
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNING_CERTIFICATES)
        } else {
            @Suppress("DEPRECATION")
            pm.getPackageArchiveInfo(apk.absolutePath, PackageManager.GET_SIGNATURES)
        } ?: return null
        signerDigests(info)
    }.getOrNull()

    private fun signerDigests(info: android.content.pm.PackageInfo): Set<String>? {
        @Suppress("DEPRECATION")
        val legacySignatures = info.signatures
        val signatures: Array<Signature>? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
                ?: info.signingInfo?.signingCertificateHistory
                ?: legacySignatures
        } else {
            legacySignatures
        }
        if (signatures.isNullOrEmpty()) return null
        val md = MessageDigest.getInstance("SHA-256")
        return signatures.map { sig ->
            md.reset()
            md.digest(sig.toByteArray()).joinToString("") { b ->
                (b.toInt() and 0xFF).toString(16).padStart(2, '0')
            }
        }.toSet()
    }

    private fun openReleasePage() {
        runCatching {
            context.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse(RELEASES_PAGE_URL))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure { Log.w(TAG, "could not open release page", it) }
    }

    /**
     * Opens this app's "Install unknown apps" screen. Falls back to the app's
     * details page when the per-app screen is not available (some TV ROMs).
     */
    private fun openUnknownSourcesSettings(): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return false
        val packageUri = Uri.parse("package:${context.packageName}")
        val candidates = listOf(
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, packageUri),
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, packageUri),
        )
        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
                return true
            } catch (t: Throwable) {
                Log.w(TAG, "settings screen unavailable: ${intent.action}", t)
            }
        }
        return false
    }

    // ── Throttle + small helpers ─────────────────────────────────────────────

    /**
     * Automatic checks: at most once per 6 h after a successful check, and no
     * sooner than 15 min after a failed attempt (so one offline launch does not
     * suppress the auto-check for the whole 6 h window). Manual checks pass
     * `force = true` and skip this entirely.
     */
    private fun autoCheckAllowed(now: Long): Boolean {
        val lastSuccess = prefs.getLong(KEY_LAST_SUCCESS_MS, 0L)
        if (lastSuccess > 0L) {
            val sinceSuccess = now - lastSuccess
            if (sinceSuccess >= 0L && sinceSuccess < AUTO_CHECK_INTERVAL_MS) return false
        }
        val lastAttempt = prefs.getLong(KEY_LAST_ATTEMPT_MS, 0L)
        if (lastAttempt > 0L) {
            val sinceAttempt = now - lastAttempt
            if (sinceAttempt >= 0L && sinceAttempt < FAILED_RETRY_BACKOFF_MS) return false
        }
        return true
    }

    private fun UpdateState.infoOrNull(): UpdateInfo? = when (this) {
        is UpdateState.Available -> info
        is UpdateState.Downloading -> info
        is UpdateState.ReadyToInstall -> info
        is UpdateState.Failed -> info
        else -> null
    }

    private fun userAgent(): String {
        val raw = "DigiX-TV/${BuildConfig.VERSION_NAME} (Android ${Build.VERSION.RELEASE}; " +
            "${Build.MANUFACTURER} ${Build.MODEL})"
        // HTTP header values must be printable ASCII; some OEM model strings
        // contain non-ASCII characters and would otherwise make OkHttp throw.
        return raw.filter { it.code in 0x20..0x7E }.ifBlank { "DigiX-TV/${BuildConfig.VERSION_NAME}" }
    }

    companion object {
        private const val TAG = "UpdateManager"

        /** Public repo the update channel points at. */
        const val GITHUB_REPO = "Digi-Worm/digi-x-tv"
        const val VERSION_MANIFEST_URL =
            "https://raw.githubusercontent.com/Digi-Worm/digi-x-tv/main/version.json"
        const val RELEASES_API_URL =
            "https://api.github.com/repos/Digi-Worm/digi-x-tv/releases/latest"
        const val RELEASES_PAGE_URL =
            "https://github.com/Digi-Worm/digi-x-tv/releases/latest"

        /** Must match the FileProvider authority in AndroidManifest.xml. */
        const val FILE_PROVIDER_AUTHORITY_SUFFIX = ".fileprovider"
        const val APK_MIME = "application/vnd.android.package-archive"

        /** Auto-check throttle, persisted across launches. */
        const val AUTO_CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
        /** After a failed automatic check, allow another auto attempt sooner than 6 h. */
        const val FAILED_RETRY_BACKOFF_MS = 15L * 60L * 1000L

        /** Staging directory under cacheDir, exposed by res/xml/file_paths.xml. */
        const val UPDATES_DIR = "updates"
        const val APK_FILE_NAME = "update.apk"

        private const val PREFS_NAME = "digix_updates"
        private const val KEY_LAST_SUCCESS_MS = "last_success_ms"
        private const val KEY_LAST_ATTEMPT_MS = "last_attempt_ms"
        private const val KEY_APK_VERSION_CODE = "apk_version_code"

        /** Keep enough room for the installer's own work after the download. */
        private const val FREE_SPACE_HEADROOM_BYTES = 16L * 1024L * 1024L

        private val VERSION_TAG_REGEX = Regex(
            """v?(\d+(?:\.\d+){0,3})(?:[-_ ]?b(?:uild)?[-_ ]?(\d+))?""",
            RegexOption.IGNORE_CASE,
        )

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .callTimeout(45, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        /**
         * Extracts `(versionName, versionCode)` from a release tag or APK file
         * name such as `v2.2.0-b10` or `DigiX-TV-v2.2.0-b10.apk`. Returns null
         * when no build number is present: without one we cannot compare
         * versions safely, so the fallback source simply declines.
         */
        fun parseVersionTag(text: String): Pair<String, Int>? {
            if (text.isBlank()) return null
            val match = VERSION_TAG_REGEX.find(text) ?: return null
            val name = match.groupValues[1]
            val code = match.groupValues.getOrNull(2)?.toIntOrNull() ?: return null
            if (name.isBlank() || code <= 0) return null
            return name to code
        }

        /** Accepts exactly 64 hex chars, optionally prefixed with "sha256:". */
        fun normalizeSha256(raw: String?): String? {
            val value = raw?.trim()?.lowercase()?.removePrefix("sha256:") ?: return null
            if (value.length != 64) return null
            if (value.any { it !in '0'..'9' && it !in 'a'..'f' }) return null
            return value
        }

        private fun isHttps(url: String): Boolean =
            url.length > 8 && url.startsWith("https://", ignoreCase = true)

        private fun sha256Of(file: File): String? = runCatching {
            val md = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read > 0) md.update(buffer, 0, read)
                }
            }
            md.digest().joinToString("") { b ->
                (b.toInt() and 0xFF).toString(16).padStart(2, '0')
            }
        }.getOrNull()
    }
}

// ── JSON helpers (tolerant of missing / wrongly typed fields) ───────────────

private fun JsonObject.string(key: String): String? =
    (this[key] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.int(key: String): Int? =
    (this[key] as? JsonPrimitive)?.intOrNull

private fun JsonObject.long(key: String): Long? =
    (this[key] as? JsonPrimitive)?.longOrNull
