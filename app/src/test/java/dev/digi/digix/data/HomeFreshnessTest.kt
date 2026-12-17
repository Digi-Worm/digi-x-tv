package dev.digi.digix.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HomeFreshnessTest {
    private fun meta(id: String, released: String? = null, year: Int? = null) = Meta(
        id = id,
        name = id,
        releasedDate = released,
        releaseInfo = releaseInfo(year),
    )

    private fun releaseInfo(year: Int?) = year?.let {
        ReleaseInfo(type = "movie", year = it, title = it.toString())
    }

    @Test
    fun parsesReleasedDatesAndFallsBackToYear() {
        val dated = meta("a", released = "2026-12-16T00:00:00.000Z", year = 2026)
        val yearOnly = meta("b", year = 2025)
        val missing = meta("c")
        assertTrue(dated.releaseTimestamp() > yearOnly.releaseTimestamp())
        assertTrue(yearOnly.releaseTimestamp() > 0L)
        assertEquals(0L, missing.releaseTimestamp())
    }

    @Test
    fun sortsRecentlyAddedNewestFirst() {
        val old = meta("old", released = "2024-01-01T00:00:00.000Z", year = 2024)
        val mid = meta("mid", released = "2026-12-10", year = 2026)
        val new = meta("new", released = "2026-12-16T12:00:00.000Z", year = 2026)
        val sorted = listOf(old, mid, new).sortByReleaseDateDesc()
        assertEquals(listOf("new", "mid", "old"), sorted.map { it.id })
    }
}
