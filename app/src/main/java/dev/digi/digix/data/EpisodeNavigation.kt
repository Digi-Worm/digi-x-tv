package dev.digi.digix.data

/**
 * Pure episode-ordering, next-episode lookup, and per-episode progress keying
 * helpers shared by the player shell and unit tests.
 */
fun orderedEpisodes(videos: List<Video>?): List<Video> {
    if (videos.isNullOrEmpty()) return emptyList()
    return videos
        .filter { (it.season ?: 0) >= 1 && (it.episode ?: 0) >= 1 }
        .sortedWith(compareBy<Video> { it.season ?: 0 }.thenBy { it.episode ?: 0 })
        .distinctBy { (it.season ?: 0) to (it.episode ?: 0) }
}

/**
 * Returns the next episode after [current] in season/episode order (crossing
 * season boundaries), or `null` when [current] is the last episode or unknown.
 */
fun findNextEpisode(videos: List<Video>?, current: Video?): Video? {
    if (current == null) return null
    val ordered = orderedEpisodes(videos)
    if (ordered.isEmpty()) return null
    val idx = ordered.indexOfFirst { ep ->
        ep.id == current.id ||
            (ep.season != null && ep.episode != null &&
                ep.season == current.season && ep.episode == current.episode)
    }
    if (idx < 0 || idx + 1 >= ordered.size) return null
    return ordered[idx + 1]
}

/** Human-readable label such as `S2E5`, falling back to the episode title. */
fun formatEpisodeLabel(video: Video?): String? {
    if (video == null) return null
    val s = video.season
    val e = video.episode
    return when {
        s != null && e != null -> "S${s}E${e}"
        !video.title.isNullOrBlank() -> video.title
        !video.name.isNullOrBlank() -> video.name
        else -> null
    }
}

/**
 * Key under which playback position is stored. Series episodes get their own
 * key so finishing S1E1 does not cause S1E2 to resume at S1E1's end timestamp.
 */
fun episodeProgressKey(metaId: String, video: Video?): String {
    if (video == null) return metaId
    val s = video.season
    val e = video.episode
    return when {
        s != null && e != null -> "$metaId:S${s}E${e}"
        video.id.isNotBlank() -> "$metaId:${video.id}"
        else -> metaId
    }
}
