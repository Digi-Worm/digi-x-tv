package dev.digi.digix.data

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.media.tv.TvContract
import android.net.Uri
import android.os.Build
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import dev.digi.digix.DigiXApp
import dev.digi.digix.R
import dev.digi.digix.cast.CastReceiverHub
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Publishes Digi X TV catalogs and Continue Watching entries directly onto the
 * Android TV / Google TV / Projectivy home screen via the system TvProvider.
 *
 * Uses raw [TvContract] content URIs and canonical AOSP column names so zero
 * extra dependencies are required and the APK stays small. Safe no-op on
 * phones or Android < 8.0 (API 26).
 */
object TvHomeChannels {
    private const val TAG = "TvHomeChannels"

    private const val TMDB_MANIFEST = "https://tmdb.elfhosted.com/manifest.json"
    private const val CINEMETA_MANIFEST = "https://v3-cinemeta.strem.io/manifest.json"

    private const val CHANNEL_NEW_MOVIES = "digix_new_movies"
    private const val CHANNEL_TRENDING = "digix_trending"
    private const val CHANNEL_NEW_SERIES = "digix_new_series"

    private const val MAX_ITEMS_PER_CHANNEL = 24
    private const val MAX_WATCH_NEXT = 12
    private const val WATCH_NEXT_THROTTLE_MS = 15_000L

    // Canonical AOSP TvProvider column names & enum constants (API 26+).
    private val PREVIEW_PROGRAMS_URI: Uri = Uri.parse("content://android.media.tv/preview_program")
    private val WATCH_NEXT_URI: Uri = Uri.parse("content://android.media.tv/watch_next_program")

    private const val COL_CHANNEL_ID = "channel_id"
    private const val COL_TYPE = "type"
    private const val COL_TITLE = "title"
    private const val COL_SHORT_DESCRIPTION = "short_description"
    private const val COL_POSTER_ART_URI = "poster_art_uri"
    private const val COL_POSTER_ART_ASPECT_RATIO = "poster_art_aspect_ratio"
    private const val COL_THUMBNAIL_URI = "thumbnail_uri"
    private const val COL_INTENT_URI = "intent_uri"
    private const val COL_INTERNAL_PROVIDER_ID = "internal_provider_id"
    private const val COL_WEIGHT = "weight"
    private const val COL_DURATION_MILLIS = "duration_millis"
    private const val COL_RELEASE_DATE = "release_date"
    private const val COL_GENRE = "genre"
    private const val COL_WATCH_NEXT_TYPE = "watch_next_type"
    private const val COL_LAST_ENGAGEMENT = "last_engagement_time_utc_millis"
    private const val COL_LAST_PLAYBACK_POS = "last_playback_position_millis"

    private const val TYPE_MOVIE = 0
    private const val TYPE_TV_SERIES = 1
    private const val ASPECT_RATIO_16_9 = 0
    private const val ASPECT_RATIO_2_3 = 3
    private const val WATCH_NEXT_TYPE_CONTINUE = 0

    private val syncLock = Mutex()
    private val watchNextLastWrite = ConcurrentHashMap<String, Long>()
    private val artHttp = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /**
     * Download artwork via OkHttp (with a browser-like User-Agent) and expose
     * it through our FileProvider with read permission granted to installed
     * TV launchers. Prevents HTTP 403 / blank Watch Next cards in Glide.
     */
    private fun resolveLauncherArtUri(context: Context, remoteUrl: String): String {
        return runCatching {
            val dir = File(context.cacheDir, "tv_art").apply { mkdirs() }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(remoteUrl.toByteArray())
                .joinToString("") { "%02x".format(it) }
                .take(24)
            val file = File(dir, "$digest.jpg")
            if (!file.exists() || file.length() < 512L) {
                val req = Request.Builder()
                    .url(remoteUrl)
                    .header("User-Agent", "Mozilla/5.0 (Linux; Android 14; TV) AppleWebKit/537.36 Chrome/126.0 Safari/537.36")
                    .header("Accept", "image/webp,image/apng,image/*,*/*;q=0.8")
                    .build()
                artHttp.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "art download HTTP ${resp.code} for $remoteUrl")
                        return@runCatching remoteUrl
                    }
                    val body = resp.body?.bytes() ?: return@runCatching remoteUrl
                    if (body.size < 512) return@runCatching remoteUrl
                    file.writeBytes(body)
                }
            }
            val contentUri = FileProvider.getUriForFile(context, "${context.packageName}.updates", file)
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            val launchers = context.packageManager.queryIntentActivities(launcherIntent, PackageManager.MATCH_DEFAULT_ONLY)
            val targetPackages = launchers.mapNotNull { it.activityInfo?.packageName }.toMutableSet()
            targetPackages += "com.spocky.projengmenu"
            targetPackages += "com.google.android.apps.tv.launcherx"
            targetPackages.forEach { pkg ->
                runCatching {
                    context.grantUriPermission(pkg, contentUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
            }
            contentUri.toString()
        }.onFailure {
            Log.w(TAG, "resolveLauncherArtUri failed for $remoteUrl", it)
        }.getOrDefault(remoteUrl)
    }

    private fun isSupported(context: Context): Boolean =
        Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && CastReceiverHub.isTelevision(context)

    /**
     * Fetch fresh movies & series directly from installed addons and update all
     * home screen channels + Watch Next. Called by [TvChannelSyncJob] every few
     * hours so new releases appear on the home screen even if the app isn't open.
     */
    suspend fun syncFromAddons(context: Context) = withContext(Dispatchers.IO) {
        if (!isSupported(context)) return@withContext
        val app = context.applicationContext as? DigiXApp ?: return@withContext
        runCatching {
            app.addonStore.seedDefaultsIfEmpty()
            val addons = app.addonStore.snapshot()
            val tmdbUrl = addons.firstOrNull { it.contains("tmdb", ignoreCase = true) } ?: TMDB_MANIFEST
            val cinemetaUrl = addons.firstOrNull { it.contains("cinemeta", ignoreCase = true) } ?: CINEMETA_MANIFEST
            val client = app.addonClient

            val newMovies = client.catalog(tmdbUrl, "movie", "tmdb.latest")
                .ifEmpty { client.catalog(cinemetaUrl, "movie", "top") }
                .map { it.copy(sourceAddon = it.sourceAddon ?: tmdbUrl, sourceType = "movie") }

            val trending = client.catalog(tmdbUrl, "movie", "tmdb.trending", mapOf("genre" to "Week"))
                .ifEmpty { client.catalog(cinemetaUrl, "movie", "top") }
                .map { it.copy(sourceAddon = it.sourceAddon ?: tmdbUrl, sourceType = "movie") }

            val newSeries = client.catalog(tmdbUrl, "series", "tmdb.latest")
                .ifEmpty { client.catalog(cinemetaUrl, "series", "top") }
                .map { it.copy(sourceAddon = it.sourceAddon ?: tmdbUrl, sourceType = "series") }

            publishChannels(
                context = context,
                newMovies = newMovies,
                trending = trending,
                newSeries = newSeries,
            )

            val lib = app.libraryStore.library().firstOrNull().orEmpty()
            val progress = app.libraryStore.progress().firstOrNull().orEmpty()
            publishWatchNext(context, lib, progress, force = true)
            Log.i(
                TAG,
                "synced home channels: newMovies=${newMovies.size}, trending=${trending.size}, newSeries=${newSeries.size}, watchNext=${lib.size}",
            )
        }.onFailure {
            Log.w(TAG, "syncFromAddons failed", it)
        }
    }

    /** Push already-loaded in-app catalog rows to the TV home screen (no extra HTTP). */
    suspend fun publishChannels(
        context: Context,
        newMovies: List<Meta>,
        trending: List<Meta>,
        newSeries: List<Meta>,
    ) = withContext(Dispatchers.IO) {
        if (!isSupported(context)) return@withContext
        syncLock.withLock {
            runCatching {
                if (newMovies.isNotEmpty()) {
                    val chId = ensureChannel(
                        context = context,
                        providerId = CHANNEL_NEW_MOVIES,
                        displayName = "New Movies",
                        description = "Fresh movie releases from Digi X TV",
                        requestBrowsable = true,
                    )
                    if (chId > 0L) replaceChannelPrograms(context, chId, CHANNEL_NEW_MOVIES, newMovies, "movie")
                }
                if (trending.isNotEmpty()) {
                    val chId = ensureChannel(
                        context = context,
                        providerId = CHANNEL_TRENDING,
                        displayName = "Trending Movies",
                        description = "Popular movies this week on Digi X TV",
                        requestBrowsable = true,
                    )
                    if (chId > 0L) replaceChannelPrograms(context, chId, CHANNEL_TRENDING, trending, "movie")
                }
                if (newSeries.isNotEmpty()) {
                    val chId = ensureChannel(
                        context = context,
                        providerId = CHANNEL_NEW_SERIES,
                        displayName = "New Series",
                        description = "Latest shows and episodes on Digi X TV",
                        requestBrowsable = true,
                    )
                    if (chId > 0L) replaceChannelPrograms(context, chId, CHANNEL_NEW_SERIES, newSeries, "series")
                }
            }.onFailure {
                Log.w(TAG, "publishChannels failed", it)
            }
        }
    }

    /**
     * Mirror saved / in-progress titles into Android TV's Watch Next row so
     * users can resume right from the TV home screen.
     */
    suspend fun publishWatchNext(
        context: Context,
        library: List<Meta>,
        progress: Map<String, Long>,
        force: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        if (!isSupported(context)) return@withContext
        val now = System.currentTimeMillis()
        if (!force) {
            val last = watchNextLastWrite["__all__"] ?: 0L
            if (now - last < WATCH_NEXT_THROTTLE_MS) return@withContext
        }
        watchNextLastWrite["__all__"] = now

        syncLock.withLock {
            runCatching {
                val cr = context.contentResolver
                val existing = queryExistingByProviderId(context, WATCH_NEXT_URI, null)
                val items = library.asReversed().take(MAX_WATCH_NEXT)
                val keepProviderIds = mutableSetOf<String>()

                items.forEachIndexed { idx, meta ->
                    val type = inferType(meta)
                    val providerId = "digix_wn:${meta.id}"
                    keepProviderIds += providerId
                    val posMs = bestProgressMs(meta, progress)
                    val durationMs = (meta.runtime ?: 0).takeIf { it > 0 }?.times(60_000L) ?: 0L
                    val rawArt = pickArtwork(meta) ?: return@forEachIndexed
                    val artUri = resolveLauncherArtUri(context, rawArt.first)

                    val values = ContentValues().apply {
                        put(COL_TYPE, if (type == "series") TYPE_TV_SERIES else TYPE_MOVIE)
                        put(COL_WATCH_NEXT_TYPE, WATCH_NEXT_TYPE_CONTINUE)
                        put(COL_LAST_ENGAGEMENT, now - (idx * 1000L))
                        put(COL_TITLE, meta.name)
                        buildDescription(meta, posMs)?.let { put(COL_SHORT_DESCRIPTION, it) }
                        put(COL_POSTER_ART_URI, artUri)
                        put(COL_POSTER_ART_ASPECT_RATIO, rawArt.second)
                        put(COL_THUMBNAIL_URI, artUri)
                        put(COL_INTENT_URI, buildDetailIntentUri(context, meta, type, resume = true))
                        put(COL_INTERNAL_PROVIDER_ID, providerId)
                        if (durationMs > 0L) put(COL_DURATION_MILLIS, durationMs)
                        if (posMs > 0L) put(COL_LAST_PLAYBACK_POS, posMs)
                        meta.effectiveReleaseDate?.takeIf { it.isNotBlank() }?.let { put(COL_RELEASE_DATE, it) }
                    }

                    val existingId = existing[providerId]
                    if (existingId != null) {
                        cr.update(ContentUris.withAppendedId(WATCH_NEXT_URI, existingId), values, null, null)
                    } else {
                        cr.insert(WATCH_NEXT_URI, values)
                    }
                }

                // Prune Watch Next rows we previously created that fell off the list.
                existing.forEach { (pid, rowId) ->
                    if (pid.startsWith("digix_wn:") && pid !in keepProviderIds) {
                        cr.delete(ContentUris.withAppendedId(WATCH_NEXT_URI, rowId), null, null)
                    }
                }
            }.onFailure {
                Log.w(TAG, "publishWatchNext failed", it)
            }
        }
    }

    private fun ensureChannel(
        context: Context,
        providerId: String,
        displayName: String,
        description: String,
        requestBrowsable: Boolean,
    ): Long {
        val cr = context.contentResolver
        val existingId = findChannelId(context, providerId)
        val appLink = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER)
            setPackage(context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }.toUri(Intent.URI_INTENT_SCHEME)

        val values = ContentValues().apply {
            put(TvContract.Channels.COLUMN_TYPE, TvContract.Channels.TYPE_PREVIEW)
            put(TvContract.Channels.COLUMN_DISPLAY_NAME, displayName)
            put(TvContract.Channels.COLUMN_DESCRIPTION, description)
            put(TvContract.Channels.COLUMN_APP_LINK_INTENT_URI, appLink)
            put(TvContract.Channels.COLUMN_INTERNAL_PROVIDER_ID, providerId)
        }

        val channelId = if (existingId > 0L) {
            cr.update(TvContract.buildChannelUri(existingId), values, null, null)
            existingId
        } else {
            val inserted = cr.insert(TvContract.Channels.CONTENT_URI, values) ?: return -1L
            val newId = ContentUris.parseId(inserted)
            writeChannelLogo(context, newId)
            if (requestBrowsable) {
                runCatching { TvContract.requestChannelBrowsable(context, newId) }
            }
            newId
        }
        return channelId
    }

    private fun findChannelId(context: Context, providerId: String): Long {
        val projection = arrayOf(
            TvContract.Channels._ID,
            TvContract.Channels.COLUMN_INTERNAL_PROVIDER_ID,
        )
        runCatching {
            context.contentResolver.query(
                TvContract.Channels.CONTENT_URI,
                projection,
                null,
                null,
                null,
            )?.use { cursor ->
                while (cursor.moveToNext()) {
                    val pid = cursor.getString(1)
                    if (pid == providerId) return cursor.getLong(0)
                }
            }
        }
        return -1L
    }

    private fun writeChannelLogo(context: Context, channelId: Long) {
        runCatching {
            val drawable = ContextCompat.getDrawable(context, R.mipmap.ic_launcher) ?: return
            val size = 128
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            val uri = TvContract.buildChannelLogoUri(channelId)
            context.contentResolver.openOutputStream(uri)?.use { out ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            }
            bitmap.recycle()
        }.onFailure {
            Log.w(TAG, "writeChannelLogo failed for channel=$channelId", it)
        }
    }

    private fun replaceChannelPrograms(
        context: Context,
        channelId: Long,
        channelKey: String,
        items: List<Meta>,
        defaultType: String,
    ) {
        val cr = context.contentResolver
        val existing = queryExistingByProviderId(context, PREVIEW_PROGRAMS_URI, channelId)
        val filtered = items
            .distinctBy { it.id }
            .filter { !it.name.isBlank() && pickArtwork(it) != null }
            .take(MAX_ITEMS_PER_CHANNEL)

        val keepIds = mutableSetOf<String>()
        filtered.forEachIndexed { idx, meta ->
            val type = meta.sourceType?.takeIf { it.isNotBlank() } ?: defaultType
            val providerId = "$channelKey:${meta.id}"
            keepIds += providerId
            val rawArt = pickArtwork(meta) ?: return@forEachIndexed
            val artUri = resolveLauncherArtUri(context, rawArt.first)
            val durationMs = (meta.runtime ?: 0).takeIf { it > 0 }?.times(60_000L) ?: 0L

            val values = ContentValues().apply {
                put(COL_CHANNEL_ID, channelId)
                put(COL_TYPE, if (type == "series") TYPE_TV_SERIES else TYPE_MOVIE)
                put(COL_TITLE, meta.name)
                buildDescription(meta, 0L)?.let { put(COL_SHORT_DESCRIPTION, it) }
                put(COL_POSTER_ART_URI, artUri)
                put(COL_POSTER_ART_ASPECT_RATIO, rawArt.second)
                put(COL_THUMBNAIL_URI, artUri)
                put(COL_INTENT_URI, buildDetailIntentUri(context, meta, type, resume = false))
                put(COL_INTERNAL_PROVIDER_ID, providerId)
                put(COL_WEIGHT, (MAX_ITEMS_PER_CHANNEL - idx) * 10)
                if (durationMs > 0L) put(COL_DURATION_MILLIS, durationMs)
                if (meta.genre.isNotEmpty()) put(COL_GENRE, meta.genre.take(3).joinToString(", "))
                meta.effectiveReleaseDate?.takeIf { it.isNotBlank() }?.let { put(COL_RELEASE_DATE, it) }
            }

            val existingId = existing[providerId]
            if (existingId != null) {
                cr.update(ContentUris.withAppendedId(PREVIEW_PROGRAMS_URI, existingId), values, null, null)
            } else {
                cr.insert(PREVIEW_PROGRAMS_URI, values)
            }
        }

        existing.forEach { (pid, rowId) ->
            if (pid !in keepIds) {
                cr.delete(ContentUris.withAppendedId(PREVIEW_PROGRAMS_URI, rowId), null, null)
            }
        }
    }

    private fun queryExistingByProviderId(
        context: Context,
        uri: Uri,
        channelId: Long?,
    ): Map<String, Long> {
        val out = mutableMapOf<String, Long>()
        val projection = if (channelId != null) {
            arrayOf("_id", COL_INTERNAL_PROVIDER_ID, COL_CHANNEL_ID)
        } else {
            arrayOf("_id", COL_INTERNAL_PROVIDER_ID)
        }
        runCatching {
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    if (channelId != null && cursor.getLong(2) != channelId) continue
                    val pid = cursor.getString(1) ?: continue
                    out[pid] = cursor.getLong(0)
                }
            }
        }
        return out
    }

    /** Prefer 16:9 backdrop art for crisp widescreen TV cards; fall back to 2:3 poster. */
    private fun pickArtwork(meta: Meta): Pair<String, Int>? {
        val bg = meta.background?.takeIf { it.startsWith("http", ignoreCase = true) }
        if (bg != null) return bg to ASPECT_RATIO_16_9
        val poster = meta.poster?.takeIf { it.startsWith("http", ignoreCase = true) }
        if (poster != null) return poster to ASPECT_RATIO_2_3
        return null
    }

    private fun buildDescription(meta: Meta, posMs: Long): String? {
        val parts = mutableListOf<String>()
        if (posMs > 60_000L) {
            val mins = posMs / 60_000L
            parts += "Resume at ${mins}m"
        }
        meta.releaseInfo?.year?.let { parts += it.toString() }
        if (meta.genre.isNotEmpty()) parts += meta.genre.take(2).joinToString(" · ")
        val header = parts.joinToString(" • ")
        val body = meta.description?.replace('\n', ' ')?.trim().orEmpty()
        val combined = when {
            header.isNotEmpty() && body.isNotEmpty() -> "$header — $body"
            header.isNotEmpty() -> header
            else -> body
        }
        return combined.take(240).takeIf { it.isNotBlank() }
    }

    private fun buildDetailIntentUri(
        context: Context,
        meta: Meta,
        type: String,
        resume: Boolean,
    ): String {
        val encId = URLEncoder.encode(meta.id, "UTF-8")
        val params = mutableListOf<String>()
        meta.sourceAddon?.takeIf { it.isNotBlank() }?.let { params += "addon=${URLEncoder.encode(it, "UTF-8")}" }
        meta.name.takeIf { it.isNotBlank() }?.let { params += "title=${URLEncoder.encode(it, "UTF-8")}" }
        meta.poster?.takeIf { it.isNotBlank() }?.let { params += "poster=${URLEncoder.encode(it, "UTF-8")}" }
        meta.background?.takeIf { it.isNotBlank() }?.let { params += "bg=${URLEncoder.encode(it, "UTF-8")}" }
        if (resume) params += "resume=1"
        val query = if (params.isNotEmpty()) "?${params.joinToString("&")}" else ""
        val deepUri = Uri.parse("digix://detail/$type/$encId$query")
        return Intent(Intent.ACTION_VIEW, deepUri).apply {
            setPackage(context.packageName)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }.toUri(Intent.URI_INTENT_SCHEME)
    }

    private fun inferType(meta: Meta): String {
        meta.sourceType?.takeIf { it.isNotBlank() }?.let { return it }
        if (!meta.videos.isNullOrEmpty()) return "series"
        return "movie"
    }

    private fun bestProgressMs(meta: Meta, progress: Map<String, Long>): Long {
        progress[meta.id]?.let { if (it > 0L) return it }
        val prefix = "${meta.id}:"
        return progress.entries
            .filter { it.key.startsWith(prefix) }
            .maxOfOrNull { it.value }
            ?: 0L
    }
}
