package dev.digi.digix.data

/**
 * Netflix-style video quality tiers.
 *
 * Users pick a *tier* ("Auto", "4K Ultra HD", "1080p HD", "720p", "Data Saver")
 * instead of hunting through dozens of raw torrent filenames. [PlaybackSelector]
 * maps each tier to the healthiest, decodable source that preserves the user's
 * selected audio language whenever possible.
 */
enum class QualityTier(
    val id: String,
    val label: String,
    val shortLabel: String,
    val description: String,
    val targetResolution: Int,
) {
    AUTO("auto", "Auto", "Auto", "Best quality for your TV & network", 0),
    UHD_4K("4k", "4K Ultra HD", "4K", "2160p · Sharpest detail", 2160),
    FHD_1080P("1080p", "1080p HD", "1080p", "Full HD · Crisp & balanced", 1080),
    HD_720P("720p", "720p HD", "720p", "Fast start · Smoother on Wi-Fi", 720),
    SD_480P("480p", "Data Saver", "SD", "480p · Lowest bandwidth", 480);

    companion object {
        val concreteTiers: List<QualityTier> = listOf(UHD_4K, FHD_1080P, HD_720P, SD_480P)

        fun fromResolution(resolution: Int): QualityTier = when {
            resolution >= 2160 -> UHD_4K
            resolution >= 1080 -> FHD_1080P
            resolution >= 720 -> HD_720P
            else -> SD_480P
        }

        fun fromPref(raw: String?): QualityTier =
            entries.firstOrNull { it.id.equals(raw?.trim(), ignoreCase = true) } ?: AUTO
    }
}

/** One selectable row in a Netflix-style Quality selector. */
data class QualityOption(
    val tier: QualityTier,
    /** Best source in this tier (matching audio if available, else best fallback in tier). */
    val stream: Stream?,
    /** Total usable sources in this tier. */
    val streamCount: Int,
    /** True when [stream] genuinely supports the user's chosen audio language (or Auto). */
    val audioAvailable: Boolean,
    /** Distinct explicit languages available within this tier. */
    val languages: List<String>,
    /** Optional short honesty note (e.g. "No Hindi · switches to English"). */
    val note: String? = null,
)

/** One selectable row in a cross-filtered Audio selector. */
data class AudioOption(
    val language: String,
    /** Best source carrying this language (in the active tier when possible). */
    val stream: Stream,
    /** Total usable sources advertising this language. */
    val streamCount: Int,
    /** True when this language exists inside the user's chosen quality tier (or tier is Auto). */
    val matchesSelectedTier: Boolean,
    /** Quality label of [stream] (e.g. "1080p", "4K", "720p"). */
    val qualityLabel: String,
    /** Distinct concrete tiers where this language is genuinely available. */
    val availableTiers: List<QualityTier>,
    /** Optional short honesty note (e.g. "Switches to 720p"). */
    val note: String? = null,
)

/** Result of resolving the exact stream to play for `(tier, audio)`. */
data class SelectionResult(
    val stream: Stream?,
    val exactAudioMatch: Boolean,
    val exactTierMatch: Boolean,
    val usedUntaggedEnglishFallback: Boolean = false,
)

/**
 * Shared Netflix-style selection engine for DetailScreen and PlayerScreen.
 *
 * Guarantees that:
 * 1. Quality and Audio options never lie about dead (0–1 seed uncached) or
 *    unplayable 10-bit HEVC streams when healthy alternatives exist.
 * 2. Audio lists show the *exact* quality tier each language will actually play
 *    in, and flag when picking a language has to change quality.
 * 3. Quality lists preserve the user's selected audio language whenever that
 *    tier carries it, and honestly warn when a tier lacks that language.
 * 4. Changing audio keeps the chosen quality tier whenever possible, and
 *    changing quality keeps the chosen audio language whenever possible.
 */
object PlaybackSelector {

    private val LANGUAGE_PRIORITY = listOf(
        "English", "Hindi", "Tamil", "Telugu", "Dual Audio", "Multi Audio",
        "Malayalam", "Kannada", "Marathi", "Bengali", "Punjabi", "Gujarati",
        "Urdu", "Japanese", "Korean", "Spanish", "French", "German",
        "Italian", "Portuguese", "Russian", "Turkish", "Arabic", "Chinese",
        "Polish", "Dutch", "Thai", "Indonesian", "Vietnamese",
    )

    private fun isAutoAudio(language: String?): Boolean =
        language.isNullOrBlank() ||
            language.equals("Auto", ignoreCase = true) ||
            language.equals("All", ignoreCase = true)

    /**
     * Filter to healthy, decodable sources first. Falls back to the broader
     * playable list only when no healthy candidate exists, so rare regional
     * titles never vanish while mainstream titles stop advertising dead files.
     */
    fun usablePool(streams: List<Stream>): List<Stream> {
        val playable = streams.filter {
            (!it.url.isNullOrBlank() && it.url.startsWith("http", ignoreCase = true)) ||
                !it.infoHash.isNullOrBlank()
        }
        if (playable.isEmpty()) return emptyList()
        val healthyDecodable = playable.filter { !it.isTenBit && it.isHealthy }
        if (healthyDecodable.isNotEmpty()) return healthyDecodable
        val decodable = playable.filter { !it.isTenBit }
        if (decodable.isNotEmpty()) return decodable
        return playable
    }

    /** True when a stream belongs to [tier]. */
    fun Stream.inTier(tier: QualityTier): Boolean =
        tier == QualityTier.AUTO || QualityTier.fromResolution(resolution) == tier

    /** Rank a stream list for playback inside the current network budget. */
    private fun List<Stream>.rank(
        networkKbps: Int,
        preferFallback: Boolean = false,
    ): List<Stream> = sortedWith(
        compareByDescending<Stream> { !it.isTenBit }
            .thenByDescending { it.isHealthy }
            .thenByDescending { it.score(preferFallback = preferFallback, networkKbps = networkKbps) }
    )

    /**
     * Resolve the single best stream for `(tier, audioLanguage)`.
     * Never silently pretends an untagged file is English if explicit English
     * sources exist; only falls back to untagged when explicitly needed.
     */
    fun selectBest(
        allStreams: List<Stream>,
        tier: QualityTier = QualityTier.AUTO,
        audioLanguage: String? = "Auto",
        networkKbps: Int = 0,
        preferFallback: Boolean = false,
        excludeKeys: Set<String> = emptySet(),
    ): SelectionResult {
        val rawPlayable = allStreams.filter {
            val playable = (!it.url.isNullOrBlank() && it.url.startsWith("http", ignoreCase = true)) ||
                !it.infoHash.isNullOrBlank()
            playable && it.selectionKey() !in excludeKeys
        }
        if (rawPlayable.isEmpty()) {
            return SelectionResult(null, exactAudioMatch = false, exactTierMatch = false)
        }
        val pool = usablePool(rawPlayable).ifEmpty { rawPlayable }
        val rankedAll = pool.rank(networkKbps, preferFallback)
        val tierRanked = if (tier == QualityTier.AUTO) rankedAll else rankedAll.filter { it.inTier(tier) }

        if (isAutoAudio(audioLanguage)) {
            val chosen = tierRanked.firstOrNull() ?: rankedAll.firstOrNull()
            return SelectionResult(
                stream = chosen,
                exactAudioMatch = true,
                exactTierMatch = chosen != null && chosen.inTier(tier),
            )
        }

        val target = audioLanguage!!.trim()
        val isEnglish = LanguageNames.canonical(target)?.equals("English", ignoreCase = true) == true

        // 1. Best: exact tier + explicitly advertised language
        val exactMatch = tierRanked.firstOrNull { it.hasExplicitAudio(target) }
        if (exactMatch != null) {
            return SelectionResult(exactMatch, exactAudioMatch = true, exactTierMatch = true)
        }

        // 2. Exact tier + untagged (for English only, when no explicit English exists in this tier)
        if (isEnglish) {
            val untaggedInTier = tierRanked.firstOrNull { it.audioLanguages.isEmpty() }
            if (untaggedInTier != null) {
                return SelectionResult(
                    untaggedInTier,
                    exactAudioMatch = true,
                    exactTierMatch = true,
                    usedUntaggedEnglishFallback = true,
                )
            }
        }

        // 3. Another tier + explicitly advertised language (keep audio promise before dropping language!)
        if (tier != QualityTier.AUTO) {
            val anyTierMatch = rankedAll.firstOrNull { it.hasExplicitAudio(target) }
            if (anyTierMatch != null) {
                return SelectionResult(anyTierMatch, exactAudioMatch = true, exactTierMatch = false)
            }
        }

        // 4. Last resort for English: untagged in any tier
        if (isEnglish) {
            val untaggedAny = rankedAll.firstOrNull { it.audioLanguages.isEmpty() }
            if (untaggedAny != null) {
                return SelectionResult(
                    untaggedAny,
                    exactAudioMatch = true,
                    exactTierMatch = untaggedAny.inTier(tier),
                    usedUntaggedEnglishFallback = true,
                )
            }
        }

        // 5. Language is truly absent from all usable streams; return best in requested tier (honest miss).
        val fallback = tierRanked.firstOrNull() ?: rankedAll.firstOrNull()
        return SelectionResult(
            stream = fallback,
            exactAudioMatch = false,
            exactTierMatch = fallback != null && fallback.inTier(tier),
        )
    }

    /**
     * Build Netflix-style quality options strictly cross-filtered against
     * [selectedAudio].
     *
     * When a specific audio language is selected, ONLY quality tiers that
     * genuinely carry that language are returned (no unavailable "No Hindi"
     * ghost options). "Auto" always remains available first so the user can
     * widen back to all qualities in one click.
     */
    fun buildQualityOptions(
        allStreams: List<Stream>,
        selectedAudio: String? = "Auto",
        networkKbps: Int = 0,
        strictFilter: Boolean = true,
    ): List<QualityOption> {
        val pool = usablePool(allStreams)
        if (pool.isEmpty()) return emptyList()
        val autoAudio = isAutoAudio(selectedAudio)
        val out = mutableListOf<QualityOption>()

        val autoResult = selectBest(pool, QualityTier.AUTO, selectedAudio, networkKbps)
        out += QualityOption(
            tier = QualityTier.AUTO,
            stream = autoResult.stream,
            streamCount = pool.size,
            audioAvailable = autoResult.exactAudioMatch,
            languages = collectLanguages(pool),
            note = autoResult.stream?.let { s ->
                val q = QualityTier.fromResolution(s.resolution).shortLabel
                if (!autoAudio && !autoResult.exactAudioMatch) "No $selectedAudio · $q"
                else "Picks $q"
            },
        )

        for (tier in QualityTier.concreteTiers) {
            val inTier = pool.filter { it.inTier(tier) }
            if (inTier.isEmpty()) continue
            val rankedTier = inTier.rank(networkKbps)
            val langs = collectLanguages(rankedTier)
            val isEnglish = !autoAudio && LanguageNames.canonical(selectedAudio)?.equals("English", true) == true
            val matchingInTier = if (autoAudio) {
                rankedTier
            } else {
                val target = selectedAudio!!.trim()
                val explicit = rankedTier.filter { it.hasExplicitAudio(target) }
                when {
                    explicit.isNotEmpty() -> explicit
                    isEnglish -> rankedTier.filter { it.audioLanguages.isEmpty() }
                    else -> emptyList()
                }
            }
            val audioAvailable = matchingInTier.isNotEmpty()
            if (strictFilter && !autoAudio && !audioAvailable) continue

            val chosen = (if (audioAvailable) matchingInTier else rankedTier).first()
            val count = if (audioAvailable) matchingInTier.size else rankedTier.size
            val note = when {
                !audioAvailable -> "No $selectedAudio"
                count == 1 -> "1 source"
                else -> "$count sources"
            }

            out += QualityOption(
                tier = tier,
                stream = chosen,
                streamCount = count,
                audioAvailable = audioAvailable,
                languages = langs,
                note = note,
            )
        }
        return out
    }

    /**
     * Build truthful Audio language options strictly cross-filtered against
     * [selectedTier].
     *
     * When a concrete quality tier is selected (e.g. 4K, 1080p, 720p), ONLY
     * languages genuinely available inside *that exact tier* are returned.
     * Every language comes from usable (healthy, decodable) streams only.
     */
    fun buildAudioOptions(
        allStreams: List<Stream>,
        selectedTier: QualityTier = QualityTier.AUTO,
        networkKbps: Int = 0,
        strictFilter: Boolean = true,
    ): List<AudioOption> {
        val pool = usablePool(allStreams)
        if (pool.isEmpty()) return emptyList()
        val scopedPool = if (selectedTier == QualityTier.AUTO) pool
        else pool.filter { it.inTier(selectedTier) }.ifEmpty { return emptyList() }
        val languages = collectLanguages(if (strictFilter) scopedPool else pool)
        val out = mutableListOf<AudioOption>()

        for (lang in languages) {
            val matchingAll = pool.filter { it.hasExplicitAudio(lang) }.rank(networkKbps)
            if (matchingAll.isEmpty()) continue

            val tiersAvailable = QualityTier.concreteTiers.filter { t -> matchingAll.any { it.inTier(t) } }
            val inSelectedTier = if (selectedTier == QualityTier.AUTO) matchingAll
            else matchingAll.filter { it.inTier(selectedTier) }
            val matchesTier = selectedTier == QualityTier.AUTO || inSelectedTier.isNotEmpty()
            if (strictFilter && !matchesTier) continue

            val chosen = inSelectedTier.firstOrNull() ?: matchingAll.first()
            val chosenTier = QualityTier.fromResolution(chosen.resolution)
            val note = if (!matchesTier) "Only in ${chosenTier.shortLabel}" else null

            out += AudioOption(
                language = lang,
                stream = chosen,
                streamCount = if (matchesTier) inSelectedTier.size else matchingAll.size,
                matchesSelectedTier = matchesTier,
                qualityLabel = chosenTier.shortLabel,
                availableTiers = tiersAvailable,
                note = note,
            )
        }
        return out
    }

    /**
     * All playable sources inside [tier] (and matching [audioLanguage] when set
     * and available in that tier), ordered best-first for the optional "Specific
     * Releases" list inside the player's Quality panel.
     */
    fun candidatesFor(
        allStreams: List<Stream>,
        tier: QualityTier,
        audioLanguage: String? = "Auto",
        networkKbps: Int = 0,
        limit: Int = 12,
    ): List<Stream> {
        val pool = usablePool(allStreams).ifEmpty { allStreams }
        val inTier = if (tier == QualityTier.AUTO) pool else pool.filter { it.inTier(tier) }
        val scoped = inTier.ifEmpty { pool }
        val ordered = if (isAutoAudio(audioLanguage)) {
            scoped.rank(networkKbps)
        } else {
            val exact = scoped.filter { it.hasExplicitAudio(audioLanguage!!) }.rank(networkKbps)
            if (exact.isNotEmpty()) exact else scoped.rank(networkKbps)
        }
        return ordered.distinctBy { it.selectionKey() }.take(limit)
    }

    private fun collectLanguages(streams: List<Stream>): List<String> {
        val detected = mutableSetOf<String>()
        streams.forEach { s -> detected.addAll(s.audioLanguages) }
        return detected.sortedWith(
            compareBy({ val idx = LANGUAGE_PRIORITY.indexOf(it); if (idx >= 0) idx else 99 }, { it })
        )
    }

    private fun Stream.selectionKey(): String =
        url?.takeIf { it.isNotBlank() } ?: "${infoHash.orEmpty().lowercase()}:${fileIdx ?: 0}"
}
