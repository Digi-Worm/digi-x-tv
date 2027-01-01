package dev.digi.digix.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackSelectorTest {

    private fun stream(
        title: String,
        hash: String,
        name: String = "Torrentio",
    ) = Stream(
        name = name,
        title = title,
        infoHash = hash,
    )

    @Test
    fun deadOrTenBitStreamsAreHiddenFromAudioListWhenHealthyExist() {
        val streams = listOf(
            stream("Movie.2025.1080p.WEB-DL.x264.English.DDP5.1\n👤 85 💾 2.5 GB", "h1"),
            stream("Movie.2025.1080p.10bit.HEVC.Hindi\n👤 30 💾 2.2 GB", "h2"),
            stream("Movie.2025.720p.x264.Tamil\n👤 0 💾 1.2 GB", "h3"),
        )
        val audioOpts = PlaybackSelector.buildAudioOptions(streams, QualityTier.FHD_1080P, 20_000)
        assertEquals(listOf("English"), audioOpts.map { it.language })
    }

    @Test
    fun crossFiltersQualityAndAudioHonestlyWhenLanguageOnlyInLowerTier() {
        val streams = listOf(
            stream("Film.2026.2160p.WEB-DL.x264.English.DDP5.1\n👤 90 💾 8.0 GB", "uhd_en"),
            stream("Film.2026.1080p.WEB-DL.x264.English.DDP5.1\n👤 120 💾 2.8 GB", "fhd_en"),
            stream("Film.2026.720p.WEB-DL.x264.Hindi.AAC\n👤 40 💾 1.2 GB", "hd_hi"),
        )

        val qualityOpts = PlaybackSelector.buildQualityOptions(streams, "Hindi", 40_000)
        // Strict filtering: ONLY Auto + tiers that genuinely carry Hindi!
        assertEquals(listOf(QualityTier.AUTO, QualityTier.HD_720P), qualityOpts.map { it.tier })
        val hd = qualityOpts.first { it.tier == QualityTier.HD_720P }
        assertTrue(hd.audioAvailable)
        assertEquals("hd_hi", hd.stream?.infoHash)

        val audioOpts = PlaybackSelector.buildAudioOptions(streams, QualityTier.FHD_1080P, 40_000)
        // Strict filtering: ONLY languages genuinely available inside 1080p!
        assertEquals(listOf("English"), audioOpts.map { it.language })
        assertTrue(audioOpts.first().matchesSelectedTier)

        val nonStrictAudio = PlaybackSelector.buildAudioOptions(streams, QualityTier.FHD_1080P, 40_000, strictFilter = false)
        val hindi = nonStrictAudio.first { it.language == "Hindi" }
        assertFalse(hindi.matchesSelectedTier)
        assertEquals("720p", hindi.qualityLabel)
        assertEquals(listOf(QualityTier.HD_720P), hindi.availableTiers)

        val resolved = PlaybackSelector.selectBest(streams, QualityTier.FHD_1080P, "Hindi", 40_000)
        assertEquals("hd_hi", resolved.stream?.infoHash)
        assertTrue(resolved.exactAudioMatch)
        assertFalse(resolved.exactTierMatch)
    }

    @Test
    fun qualitySwitchPreservesSelectedLanguageWhenAvailableInTargetTier() {
        val streams = listOf(
            stream("Film.2026.2160p.WEB-DL.x264.English\n👤 200 💾 7.5 GB", "uhd_en"),
            stream("Film.2026.2160p.WEB-DL.x264.Hindi.DDP5.1\n👤 60 💾 7.8 GB", "uhd_hi"),
            stream("Film.2026.1080p.WEB-DL.x264.Hindi.AAC\n👤 90 💾 2.5 GB", "fhd_hi"),
        )
        val resolved = PlaybackSelector.selectBest(streams, QualityTier.UHD_4K, "Hindi", 50_000)
        assertEquals("uhd_hi", resolved.stream?.infoHash)
        assertTrue(resolved.exactAudioMatch)
        assertTrue(resolved.exactTierMatch)
    }

    @Test
    fun untaggedReleaseDoesNotStealEnglishFromExplicitEnglish() {
        val streams = listOf(
            stream("Film.2026.1080p.WEB-DL.x264\n👤 250 💾 2.5 GB", "untagged"),
            stream("Film.2026.1080p.WEB-DL.x264.English\n👤 40 💾 2.6 GB", "explicit_en"),
        )
        val resolved = PlaybackSelector.selectBest(streams, QualityTier.FHD_1080P, "English", 30_000)
        assertEquals("explicit_en", resolved.stream?.infoHash)
        assertFalse(resolved.usedUntaggedEnglishFallback)
    }

    @Test
    fun marchDateDoesNotTriggerMarathiAndEmojiFlagsDetectLanguages() {
        val marchStream = stream("Show.Mar.2026.1080p.WEB-DL.x264\n👤 50 💾 1.5 GB", "m1")
        assertFalse(marchStream.hasExplicitAudio("Marathi"))

        val explicitMarathi = stream("Show.2026.1080p.Marathi.WEB-DL.x264\n👤 50 💾 1.5 GB", "m2")
        assertTrue(explicitMarathi.hasExplicitAudio("Marathi"))

        val flagStream = stream("Anime.2026.1080p.x264 🇯🇵 / 🇺🇸\n👤 80 💾 1.4 GB", "f1")
        assertTrue(flagStream.hasExplicitAudio("Japanese"))
        assertTrue(flagStream.hasExplicitAudio("English"))
    }

    @Test
    fun missingLanguageReturnsHonestMissInsteadOfPretending() {
        val streams = listOf(
            stream("Film.2026.1080p.WEB-DL.x264.Telugu\n👤 75 💾 2.4 GB", "te1"),
        )
        val resolved = PlaybackSelector.selectBest(streams, QualityTier.FHD_1080P, "Hindi", 30_000)
        assertNotNull(resolved.stream)
        assertFalse(resolved.exactAudioMatch)
        assertNull(PlaybackSelector.buildAudioOptions(streams, QualityTier.FHD_1080P).firstOrNull { it.language == "Hindi" })
    }
}
