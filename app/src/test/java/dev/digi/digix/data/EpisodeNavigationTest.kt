package dev.digi.digix.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EpisodeNavigationTest {
    private fun ep(season: Int?, episode: Int?, id: String = "tt1:$season:$episode", title: String? = null) =
        Video(id = id, season = season, episode = episode, title = title)

    @Test
    fun ordersFiltersAndDeduplicatesEpisodes() {
        val list = listOf(
            ep(0, 1, id = "special"),
            ep(2, 1),
            ep(1, 2, id = "s1e2-a"),
            ep(1, 2, id = "s1e2-b"),
            ep(1, 1),
            ep(null, 3, id = "no-season"),
            ep(1, 0, id = "ep-zero"),
        )
        assertEquals(listOf("tt1:1:1", "s1e2-a", "tt1:2:1"), orderedEpisodes(list).map { it.id })
    }

    @Test
    fun findsNextEpisodeAcrossSeasonsAndStopsAtFinale() {
        val list = listOf(ep(1, 1), ep(1, 2), ep(2, 1))
        assertEquals("tt1:1:2", findNextEpisode(list, ep(1, 1))?.id)
        assertEquals("tt1:2:1", findNextEpisode(list, ep(1, 2))?.id)
        assertNull(findNextEpisode(list, ep(2, 1)))
        assertNull(findNextEpisode(list, null))
        assertNull(findNextEpisode(list, ep(9, 9)))
    }

    @Test
    fun matchesCurrentEpisodeBySeasonAndNumberWhenIdDiffers() {
        val list = listOf(ep(1, 1, id = "meta:1:1"), ep(1, 2, id = "meta:1:2"))
        assertEquals("meta:1:2", findNextEpisode(list, ep(1, 1, id = "other-id"))?.id)
    }

    @Test
    fun isolatesProgressKeyPerEpisode() {
        assertEquals("tt123", episodeProgressKey("tt123", null))
        assertEquals("tt123:S1E1", episodeProgressKey("tt123", ep(1, 1)))
        assertEquals("tt123:S1E2", episodeProgressKey("tt123", ep(1, 2)))
        assertEquals("tt123:custom", episodeProgressKey("tt123", ep(null, null, id = "custom")))
    }

    @Test
    fun formatsEpisodeLabels() {
        assertEquals("S2E5", formatEpisodeLabel(ep(2, 5)))
        assertEquals("Pilot", formatEpisodeLabel(ep(null, null, title = "Pilot")))
        assertNull(formatEpisodeLabel(null))
    }
}
