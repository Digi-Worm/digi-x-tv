package dev.digi.digix.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class UpdateManagerTest {
    @Test
    fun parsesReleaseTagsAndApkNames() {
        assertEquals("2.2.0" to 10, UpdateManager.parseVersionTag("v2.2.0-b10"))
        assertEquals("2.2.0" to 10, UpdateManager.parseVersionTag("DigiX-TV-v2.2.0-b10.apk"))
        assertEquals("2.2.0" to 10, UpdateManager.parseVersionTag("v2.2.0-build10"))
        // Without a build number we refuse to guess whether it is newer.
        assertNull(UpdateManager.parseVersionTag("v2.2.0"))
    }

    @Test
    fun normalisesSha256() {
        val hex = "a".repeat(64)
        assertEquals(hex, UpdateManager.normalizeSha256(hex))
        assertEquals(hex, UpdateManager.normalizeSha256("sha256:" + hex.uppercase()))
        assertNull(UpdateManager.normalizeSha256("not-a-hash"))
        assertNull(UpdateManager.normalizeSha256(null))
    }

    @Test
    fun networkProfileUsesMeasuredSpeedAndConservativeLinkFallback() {
        assertEquals(18_000, NetworkProfile().effectiveKbps)
        // A measured download wins over a fast-looking Wi-Fi link estimate.
        assertEquals(10_000, NetworkProfile(downloadKbps = 10_000, linkKbps = 433_000).effectiveKbps)
        // Before the probe finishes, the link estimate is kept conservative.
        assertEquals(5_000, NetworkProfile(linkKbps = 20_000).effectiveKbps)
        assertEquals(20_000, NetworkProfile(linkKbps = 433_000).effectiveKbps)
    }
}
