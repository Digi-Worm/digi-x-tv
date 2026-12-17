package dev.digi.digix.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamSelectionTest {
    private fun stream(
        title: String,
        hash: String = "a".repeat(40),
        url: String? = null,
        sources: List<String> = emptyList(),
    ) = Stream(
        name = title,
        title = title,
        url = url,
        infoHash = if (url == null) hash else null,
        sources = sources,
    )

    @Test
    fun untaggedReleaseDoesNotInventEnglishAudio() {
        val s = stream("Some Movie 2026 1080p WEB-DL x264")
        assertTrue(s.audioLanguages.isEmpty())
        // English remains a permissive fallback for untagged sources, but it is
        // not advertised as a detected language chip.
        assertTrue(s.hasAudio("English"))
        assertFalse(s.hasAudio("Hindi"))
    }

    @Test
    fun detectsIndianLanguagesAndPseudoLanguages() {
        val dual = stream("Movie 2025 Hindi Telugu Dual Audio 1080p x264")
        assertTrue(dual.audioLanguages.contains("Hindi"))
        assertTrue(dual.audioLanguages.contains("Telugu"))
        assertTrue(dual.audioLanguages.contains("Dual Audio"))
        assertTrue(dual.hasAudio("Hindi"))
        assertTrue(dual.hasAudio("Telugu"))
        assertTrue(dual.hasAudio("Dual Audio"))
        assertFalse(dual.hasAudio("Tamil"))

        val multi = stream("Movie 2025 Multi Audio 1080p")
        assertTrue(multi.hasAudio("Multi Audio"))
        // "multiplex" must not look like Multi Audio any more.
        val notMulti = stream("Movie 2025 Multiplex 1080p x264")
        assertFalse(notMulti.hasAudio("Multi Audio"))
    }

    @Test
    fun findBestForAudioIsStrictAboutLanguage() {
        val telugu = stream("Movie 2025 Telugu 1080p x264 WEB-DL 👤 60 💾 2GB", hash = "1".repeat(40))
        val hindi = stream("Movie 2025 Hindi 720p x264 WEB-DL 👤 20 💾 1GB", hash = "2".repeat(40))
        val streams = listOf(telugu, hindi)

        // Hindi exists: pick the Hindi source even though Telugu scores higher.
        assertEquals("Movie 2025 Hindi 720p x264 WEB-DL 👤 20 💾 1GB", streams.findBestForAudio("Hindi", 50_000)?.title)
        // Tamil does not exist: never quietly return the best Telugu source.
        assertNull(streams.findBestForAudio("Tamil", 50_000))
        // Auto still picks the best overall.
        assertEquals(telugu.title, streams.findBestForAudio("Auto", 50_000)?.title)
    }

    @Test
    fun networkSpeedSelectsQualityThatFits() {
        val fourK = stream("Movie 2025 2160p WEB-DL x265 8bit 👤 60 💾 5GB", hash = "3".repeat(40))
        val fullHd = stream("Movie 2025 1080p WEB-DL x264 👤 30 💾 2GB", hash = "4".repeat(40))
        val hd = stream("Movie 2025 720p WEB-DL x264 👤 30 💾 1GB", hash = "5".repeat(40))
        val all = listOf(fourK, fullHd, hd)

        // Fast line: highest quality that fits (4K 8-bit HEVC vs 1080p H.264).
        assertEquals(fourK.title, all.findBestForAudio("Auto", 100_000)?.title)
        // 10 Mbps: 4K needs far more than the budget; 1080p fits and wins.
        assertEquals(fullHd.title, all.findBestForAudio("Auto", 10_000)?.title)
        // 6 Mbps: 1080p no longer fits comfortably; 720p wins.
        assertEquals(hd.title, all.findBestForAudio("Auto", 6_000)?.title)
    }

    @Test
    fun tenBitSourcesAlwaysRankBelowPlayableOnes() {
        val tenBit = stream("Movie 2025 1080p WEB-DL x265 10bit 👤 100 💾 2GB", hash = "6".repeat(40))
        val eightBit = stream("Movie 2025 720p WEB-DL x264 👤 10 💾 1GB", hash = "7".repeat(40))
        val ranked = listOf(tenBit, eightBit).rankForPlayback(networkKbps = 50_000)
        assertEquals(eightBit.title, ranked.first().title)
        assertEquals(eightBit.title, listOf(tenBit, eightBit).findBestForAudio("Auto", 50_000)?.title)
    }

    @Test
    fun estimatedBitrateGrowsWithResolutionAndSize() {
        val hd = stream("Movie 720p x264 👤 10 💾 1GB")
        val fullHd = stream("Movie 1080p x264 👤 10 💾 2GB")
        val fourK = stream("Movie 2160p x264 👤 10 💾 5GB")
        assertTrue(hd.estimatedBitrateKbps < fullHd.estimatedBitrateKbps)
        assertTrue(fullHd.estimatedBitrateKbps < fourK.estimatedBitrateKbps)
    }
}
