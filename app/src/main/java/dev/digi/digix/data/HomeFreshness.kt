package dev.digi.digix.data

import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone

/**
 * Release-date helpers for the dashboard's "Recently Added" shelves.
 *
 * Addons disagree on where the date lives: Cinemeta sends `released` on
 * catalog items, TMDB sends `releaseInfo` (a year, or "2025–" for series) and
 * some addons send `releaseDate`. [Meta.effectiveReleaseDate] normalises the
 * two raw fields; this file turns whatever is present into a sortable epoch.
 */
fun Meta.releaseTimestamp(): Long {
    val raw = effectiveReleaseDate?.trim()?.takeIf { it.isNotEmpty() }
    if (raw != null) {
        // ISO-8601 ("2026-12-16T00:00:00.000Z"), plain date ("2026-12-16") and
        // year-only ("2026") are all common. Parse with java.text so this works
        // on API 24+ without core-library desugaring.
        parseDate(raw)?.let { return it }
    }
    val year = releaseInfo?.year
        ?: Regex("""\b(19|20)\d{2}\b""").find(raw.orEmpty())?.value?.toIntOrNull()
        ?: Regex("""\b(19|20)\d{2}\b""").find(releaseInfo?.title.orEmpty())?.value?.toIntOrNull()
    if (year != null && year > 0) {
        return GregorianCalendar(year, Calendar.JANUARY, 1).timeInMillis
    }
    return 0L
}

private fun parseDate(raw: String): Long? {
    val formats = listOf(
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss",
        "yyyy-MM-dd",
        "yyyy-MM",
        "yyyy",
    )
    val cleaned = raw.trim()
    for (pattern in formats) {
        val parsed = runCatching {
            SimpleDateFormat(pattern, Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
                isLenient = true
            }.parse(cleaned)?.time
        }.getOrNull()
        if (parsed != null && parsed > 0L) return parsed
    }
    return null
}

/** Order a shelf by actual release date, newest first; stable for equal/missing dates. */
fun List<Meta>.sortByReleaseDateDesc(): List<Meta> =
    sortedWith(
        compareByDescending<Meta> { it.releaseTimestamp() }
            .thenByDescending { it.releaseInfo?.year ?: 0 }
    )
