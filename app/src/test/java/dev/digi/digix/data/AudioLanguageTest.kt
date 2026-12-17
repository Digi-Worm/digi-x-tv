package dev.digi.digix.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AudioLanguageTest {
    @Test
    fun canonicalMapsIsoCodesAndNames() {
        assertEquals("Hindi", LanguageNames.canonical("hi"))
        assertEquals("Hindi", LanguageNames.canonical("hin"))
        assertEquals("Hindi", LanguageNames.canonical("Hindi"))
        assertEquals("Telugu", LanguageNames.canonical("te"))
        assertEquals("Telugu", LanguageNames.canonical("tel"))
        assertEquals("Telugu", LanguageNames.canonical("TELUGU"))
        assertEquals("English", LanguageNames.canonical("en-US"))
        assertEquals("Portuguese", LanguageNames.canonical("pt-BR"))
        assertNull(LanguageNames.canonical("und"))
    }

    @Test
    fun matchesEmbeddedTrackByTagOrLabel() {
        // Media3 usually emits three-letter codes; labels often carry the name.
        assertTrue(LanguageNames.matches("Hindi", "hin", null))
        assertTrue(LanguageNames.matches("Hindi", "hi", null))
        assertTrue(LanguageNames.matches("Hindi", null, "Hindi 5.1"))
        assertTrue(LanguageNames.matches("Telugu", "tel", "Telugu [AAC]"))
        assertTrue(LanguageNames.matches("Hindi", "und", "HINDI"))
        assertFalse(LanguageNames.matches("Hindi", "tel", "Telugu 5.1"))
        // Short codes must match whole words only: "hin" inside "behind" is not Hindi.
        assertFalse(LanguageNames.matches("Hindi", "und", "Behind the Scenes"))
        assertFalse(LanguageNames.matches("Telugu", "und", "Hotel California"))
    }

    @Test
    fun displayNameHandlesCodesAndFreeFormLabels() {
        assertEquals("Hindi", LanguageNames.displayName("hin"))
        assertEquals("Telugu", LanguageNames.displayName("Telugu 5.1"))
        assertEquals("Tamil", LanguageNames.displayName("Tamil"))
        assertEquals("KLINGON", LanguageNames.displayName("klingon"))
    }
}
