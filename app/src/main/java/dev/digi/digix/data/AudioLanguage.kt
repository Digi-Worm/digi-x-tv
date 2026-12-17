package dev.digi.digix.data

/**
 * Language matching shared by the player's audio panel and source selection.
 *
 * Stream titles and container tracks disagree constantly: addons advertise
 * "Hindi", media three-letter codes are "hin", TV extractors emit "hi" or
 * "hin", and labels look like "Telugu 5.1" or "HINDI (AAC)". Comparing the raw
 * strings only worked for the exact spelling, so choosing Hindi silently left
 * the Telugu track playing. Everything funnels through one canonical table
 * here instead.
 */
object LanguageNames {
    private data class Lang(val name: String, val aliases: Set<String>)

    private val LANGUAGES = listOf(
        Lang("English", setOf("en", "eng", "english")),
        Lang("Hindi", setOf("hi", "hin", "hindi", "bollywood")),
        Lang("Telugu", setOf("te", "tel", "telugu", "tollywood")),
        Lang("Tamil", setOf("ta", "tam", "tamil", "kollywood")),
        Lang("Malayalam", setOf("ml", "mal", "malayalam", "mollywood")),
        Lang("Kannada", setOf("kn", "kan", "kannada", "sandalwood")),
        Lang("Bengali", setOf("bn", "ben", "bengali", "bangla")),
        Lang("Marathi", setOf("mr", "mar", "marathi")),
        Lang("Punjabi", setOf("pa", "pan", "punjabi")),
        Lang("Gujarati", setOf("gu", "guj", "gujarati")),
        Lang("Urdu", setOf("ur", "urd", "urdu")),
        Lang("Spanish", setOf("es", "spa", "spanish", "latino", "castellano")),
        Lang("French", setOf("fr", "fre", "fra", "french", "vff", "vfq")),
        Lang("German", setOf("de", "ger", "deu", "german", "deutsch")),
        Lang("Italian", setOf("it", "ita", "italian")),
        Lang("Japanese", setOf("ja", "jpn", "japanese", "anime")),
        Lang("Korean", setOf("ko", "kor", "korean", "kdrama")),
        Lang("Chinese", setOf("zh", "chi", "zho", "chinese", "mandarin", "cantonese")),
        Lang("Russian", setOf("ru", "rus", "russian")),
        Lang("Arabic", setOf("ar", "ara", "arabic")),
        Lang("Portuguese", setOf("pt", "por", "portuguese", "pt-br", "ptbr")),
        Lang("Turkish", setOf("tr", "tur", "turkish")),
        Lang("Dutch", setOf("nl", "dut", "nld", "dutch")),
        Lang("Polish", setOf("pl", "pol", "polish")),
        Lang("Swedish", setOf("sv", "swe", "swedish")),
        Lang("Norwegian", setOf("no", "nor", "norwegian")),
        Lang("Danish", setOf("da", "dan", "danish")),
        Lang("Greek", setOf("el", "gre", "ell", "greek")),
        Lang("Hebrew", setOf("he", "heb", "hebrew")),
        Lang("Indonesian", setOf("id", "ind", "indonesian")),
        Lang("Thai", setOf("th", "tha", "thai")),
        Lang("Vietnamese", setOf("vi", "vie", "vietnamese")),
        Lang("Czech", setOf("cs", "cze", "ces", "czech")),
        Lang("Hungarian", setOf("hu", "hun", "hungarian")),
        Lang("Romanian", setOf("ro", "rum", "ron", "romanian")),
        Lang("Ukrainian", setOf("uk", "ukr", "ukrainian")),
    )

    private val aliasToName: Map<String, String> = buildMap {
        for (lang in LANGUAGES) {
            for (alias in lang.aliases) put(alias.lowercase(), lang.name)
        }
    }

    private val nameToAliases: Map<String, Set<String>> =
        LANGUAGES.associate { it.name.lowercase() to it.aliases + it.name.lowercase() }

    /** Canonical display name for a language code or name, or null if unknown. */
    fun canonical(raw: String?): String? {
        val cleaned = raw?.trim()?.lowercase() ?: return null
        if (cleaned.isEmpty()) return null
        // Media3 sometimes emits BCP-47 tags: "hi-IN", "pt_BR", "en-US".
        val base = cleaned.substringBefore('-').substringBefore('_')
        aliasToName[cleaned]?.let { return it }
        aliasToName[base]?.let { return it }
        return null
    }

    /** Recognise a language mentioned inside a free-form track label. */
    fun fromLabel(label: String?): String? {
        val raw = label?.trim()?.lowercase() ?: return null
        if (raw.isEmpty()) return null
        canonical(raw)?.let { return it }
        for (lang in LANGUAGES) {
            // Match whole words so "hin" in "behind" or "tel" in "hotel" never
            // masquerade as a language. Multi-word aliases also match as words.
            for (alias in lang.aliases) {
                if (alias.length <= 3) {
                    if (Regex("""(^|[^a-z])${Regex.escape(alias)}([^a-z]|$)""").containsMatchIn(raw)) return lang.name
                } else if (Regex("""(^|[^a-z])${Regex.escape(alias)}([^a-z]|$)""").containsMatchIn(raw)) {
                    return lang.name
                }
            }
        }
        return null
    }

    /** All spellings accepted for a canonical language name. */
    fun aliases(language: String): Set<String> {
        val canonical = canonical(language) ?: language.trim()
        return nameToAliases[canonical.lowercase()] ?: setOf(canonical.lowercase())
    }

    /** Human-readable name for a raw code or label ("hin" -> "Hindi", "te" -> "Telugu"). */
    fun displayName(raw: String?): String? {
        val value = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        canonical(value)?.let { return it }
        fromLabel(value)?.let { return it }
        return value.uppercase()
    }

    /**
     * True when a container audio track belongs to [language].
     *
     * [formatLanguage] is Media3's parsed tag; [formatLabel] is the container
     * label (which may be "Hindi 5.1" or "HINDI"). Either matching is enough.
     */
    fun matches(language: String, formatLanguage: String?, formatLabel: String?): Boolean {
        val target = canonical(language) ?: language.trim()
        if (target.equals("Dual Audio", true) || target.equals("Multi Audio", true) || target.equals("Auto", true)) {
            return false
        }
        if (!formatLanguage.isNullOrBlank() && canonical(formatLanguage)?.equals(target, true) == true) {
            return true
        }
        if (!formatLabel.isNullOrBlank()) {
            val fromLabel = fromLabel(formatLabel)
            if (fromLabel?.equals(target, true) == true) return true
            // Some files label the track with a code only ("hi", "te").
            for (alias in aliases(target)) {
                if (alias.length <= 3) {
                    if (Regex("""(^|[^a-z])${Regex.escape(alias)}([^a-z]|$)""").containsMatchIn(formatLabel.lowercase())) {
                        return true
                    }
                } else if (formatLabel.contains(alias, ignoreCase = true)) {
                    return true
                }
            }
        }
        return false
    }
}
