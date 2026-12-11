package com.example.voice

/**
 * T1: Transliterates English/Latin street names and highway codes into vocalized Persian text
 * so Persian-only voices (Amir, Gyro, etc.) speak US street names naturally in a single pass.
 */
object EnglishToPersianTransliterator {

    private val STATE_NAMES_FA = mapOf(
        "OR" to "اورگان", "CA" to "کالیفرنیا", "WA" to "واشنگتن", "NV" to "نوادا",
        "ID" to "آیداهو", "AZ" to "آریزونا", "TX" to "تگزاس", "NY" to "نیویورک"
    )
    private val DIRECTION_SUFFIX_FA = mapOf("N" to "شمال", "S" to "جنوب", "E" to "شرق", "W" to "غرب")
    private val DIRECTION_PREFIX_EN = mapOf("N" to "North", "S" to "South", "E" to "East", "W" to "West")
    private val DIRECTION_QUAD_EN = mapOf(
        "NW" to "Northwest", "NE" to "Northeast", "SW" to "Southwest", "SE" to "Southeast"
    )

    private val REGEX_INTERSTATE = Regex("""\bI[-\s]?(\d{1,3})([NSEW])?\b""")
    private val REGEX_US_HWY = Regex("""\bUS[-\s]?(\d{1,3})([NSEW])?\b""")
    private val REGEX_STATE_HWY = Regex("""\b(OR|CA|WA|NV|ID|AZ|TX|NY)[-\s]?(\d{1,3})([NSEW])?\b""")
    private val REGEX_ORDINAL = Regex("""^(\d{1,4})(st|nd|rd|th)$""", RegexOption.IGNORE_CASE)
    private val REGEX_DIGITS = Regex("""^(\d{1,4})$""")
    private val REGEX_ALL_CAPS_SHORT = Regex("""^[A-Z]{1,3}$""")
    private val REGEX_HAS_LATIN = Regex("""[A-Za-z]""")
    private val REGEX_LATIN_SPAN = Regex(
        """(?:\b\d{1,4}(?:st|nd|rd|th)?\s+)?[A-Za-z](?:[A-Za-z0-9'\u2019.\-]*|\s+(?=[A-Za-z]|\d{1,4}(?:st|nd|rd|th)?\b))*"""
    )

    fun transliterateHighwayCodes(
        input: String,
        dictionary: TranslitDictionary?,
        recordDiagnostics: Boolean = true
    ): String {
        var s = input
        s = REGEX_INTERSTATE.replace(s) { m ->
            val n = m.groupValues[1].toInt()
            val dir = DIRECTION_SUFFIX_FA[m.groupValues[2]]?.let { " $it" }.orEmpty()
            val out = "آی ${transliterateHighwayNumber(n, dictionary, recordDiagnostics)}$dir"
            if (recordDiagnostics) VoiceTranslitDiagnosticsStore.recordTransliteration(m.value, out)
            out
        }
        s = REGEX_US_HWY.replace(s) { m ->
            val n = m.groupValues[1].toInt()
            val dir = DIRECTION_SUFFIX_FA[m.groupValues[2]]?.let { " $it" }.orEmpty()
            val out = "یو اِس ${transliterateHighwayNumber(n, dictionary, recordDiagnostics)}$dir"
            if (recordDiagnostics) VoiceTranslitDiagnosticsStore.recordTransliteration(m.value, out)
            out
        }
        s = REGEX_STATE_HWY.replace(s) { m ->
            val code = m.groupValues[1]
            val n = m.groupValues[2].toInt()
            val stateFa = STATE_NAMES_FA[code] ?: code
            val dir = DIRECTION_SUFFIX_FA[m.groupValues[3]]?.let { " $it" }.orEmpty()
            val out = "$stateFa ${transliterateHighwayNumber(n, dictionary, recordDiagnostics)}$dir"
            if (recordDiagnostics) VoiceTranslitDiagnosticsStore.recordTransliteration(m.value, out)
            out
        }
        return s
    }

    fun transliterateAllLatinSegmentsInPersian(
        input: String,
        dictionary: TranslitDictionary?,
        recordDiagnostics: Boolean = true
    ): String {
        val withHighways = transliterateHighwayCodes(input, dictionary, recordDiagnostics)
        if (!REGEX_HAS_LATIN.containsMatchIn(withHighways)) return withHighways
        return REGEX_LATIN_SPAN.replace(withHighways) { match ->
            transliterateSegment(match.value, dictionary, recordDiagnostics)
        }
    }

    /**
     * Full Persian-sentence normalization when street names are spoken by the Persian voice:
     * preserves exit numbers in Persian words, converts units/decimals, transliterates every
     * Latin segment & highway code BEFORE standalone Persian number conversion -> zero Latin letters.
     */
    fun normalizePersianSentenceWithTransliteration(
        raw: String,
        dictionary: TranslitDictionary?,
        recordDiagnostics: Boolean = true
    ): String {
        var s = SpeechTextNormalizer.persianDigitsToAscii(raw)
        // Exit numbers stay in Persian words as today: "خروجی 194B" -> "خروجی صد و نود و چهار بی"
        s = Regex("""خروجی\s+(\d{1,4})([A-Za-z])?""").replace(s) { m ->
            val n = m.groupValues[1].toInt()
            val ch = m.groupValues[2].uppercase().firstOrNull()
            val letter = ch?.let { " ${TranslitFallbackRules.LETTER_SPELLINGS_FA[it] ?: it}" }.orEmpty()
            "خروجی ${SpeechTextNormalizer.intToPersianWords(n)}$letter"
        }
        // Persian ordinals, decimals, and unit abbreviations before Latin transliteration
        s = s.replace("1م", "اول").replace("2م", "دوم").replace("3م", "سوم")
        s = Regex("""\b0[.,]5\s*(مایل|کیلومتر)(?=\s|$|[,.;:!?،])""").replace(s) { "نیم ${it.groupValues[1]}" }
        s = Regex("""(\d+)\s*ft\b""", RegexOption.IGNORE_CASE).replace(s) { "${it.groupValues[1]} فوت" }
        s = Regex("""(\d+)\s*mi\b""", RegexOption.IGNORE_CASE).replace(s) { "${it.groupValues[1]} مایل" }
        s = Regex("""(\d+)\s*km\b""", RegexOption.IGNORE_CASE).replace(s) { "${it.groupValues[1]} کیلومتر" }
        s = Regex("""(\d+)\s*m\b""", RegexOption.IGNORE_CASE).replace(s) { "${it.groupValues[1]} متر" }
        // Transliterate all highway codes and Latin street-name segments BEFORE Persian number conversion
        s = transliterateAllLatinSegmentsInPersian(s, dictionary, recordDiagnostics)
        // Standalone remaining numbers (e.g. "300 متری", "500 فوتی") -> Persian words
        s = Regex("""\b(\d{1,5})\b""").replace(s) { m ->
            val n = m.groupValues[1].toIntOrNull() ?: return@replace m.value
            SpeechTextNormalizer.intToPersianWords(n)
        }
        return s.replace(Regex("""\s{2,}"""), " ").trim()
    }

    fun transliterateSegment(
        rawLatinSegment: String,
        dictionary: TranslitDictionary?,
        recordDiagnostics: Boolean = true
    ): String {
        val trimmed = rawLatinSegment.trim()
        if (trimmed.isEmpty()) return ""
        val hadLatin = REGEX_HAS_LATIN.containsMatchIn(trimmed)
        val afterHighways = transliterateHighwayCodes(trimmed, dictionary, recordDiagnostics = false)
        if (!REGEX_HAS_LATIN.containsMatchIn(afterHighways)) {
            if (recordDiagnostics && hadLatin) {
                VoiceTranslitDiagnosticsStore.recordTransliteration(trimmed, afterHighways)
            }
            return afterHighways
        }

        val expanded = expandEnglishStreetAbbreviations(afterHighways)
        val tokens = expanded.split(Regex("""[\s\-]+""")).filter { it.isNotBlank() }
        val outWords = ArrayList<String>(tokens.size + 2)

        for (rawTok in tokens) {
            if (!REGEX_HAS_LATIN.containsMatchIn(rawTok) && !rawTok.any { it.isDigit() }) {
                outWords.add(rawTok)
                continue
            }
            val clean = rawTok.trim('.', ',', ';', ':', '!', '?', '(', ')', '"')
            if (clean.isEmpty()) continue

            val ordMatch = REGEX_ORDINAL.matchEntire(clean)
            if (ordMatch != null) {
                val n = ordMatch.groupValues[1].toIntOrNull()
                if (n != null) {
                    val words = TranslitFallbackRules.ordinalToEnglishWords(n)
                    for (w in words) outWords.add(lookupOrFallback(w, dictionary, recordDiagnostics))
                    continue
                }
            }
            val digMatch = REGEX_DIGITS.matchEntire(clean)
            if (digMatch != null) {
                val n = digMatch.groupValues[1].toIntOrNull()
                if (n != null) {
                    val words = TranslitFallbackRules.cardinalToEnglishWords(n)
                    for (w in words) outWords.add(lookupOrFallback(w, dictionary, recordDiagnostics))
                    continue
                }
            }

            outWords.add(transliterateWordToken(clean, dictionary, recordDiagnostics))
        }

        val result = outWords.filter { it.isNotBlank() }.joinToString(" ")
        if (recordDiagnostics && hadLatin && result.isNotBlank()) {
            VoiceTranslitDiagnosticsStore.recordTransliteration(trimmed, result)
        }
        return result
    }

    private fun transliterateHighwayNumber(
        n: Int,
        dictionary: TranslitDictionary?,
        recordDiagnostics: Boolean
    ): String {
        val words = TranslitFallbackRules.highwayNumberToEnglishWords(n)
        val out = ArrayList<String>(words.size)
        for (w in words) {
            if (w == "oh" && out.isNotEmpty()) {
                val prev = out[out.lastIndex]
                out[out.lastIndex] = if (prev.endsWith(TranslitFallbackRules.DAMMA)) prev else "$prev${TranslitFallbackRules.DAMMA}"
            } else {
                out.add(lookupOrFallback(w, dictionary, recordDiagnostics))
            }
        }
        return out.joinToString(" ")
    }

    private fun transliterateWordToken(
        token: String,
        dictionary: TranslitDictionary?,
        recordDiagnostics: Boolean
    ): String {
        val normalizedApos = token.replace('\u2019', '\'')
        val lower = normalizedApos.lowercase()

        // 1. Direct exact dictionary lookup (never edit/strip vowel marks!)
        dictionary?.lookup(lower)?.let { return it }

        // 2. Strip final "'s" and append "ز"
        if (lower.endsWith("'s") && lower.length > 2) {
            val baseToken = normalizedApos.substring(0, normalizedApos.length - 2)
            val baseFa = transliterateWordToken(baseToken, dictionary, recordDiagnostics)
            return "${baseFa}ز"
        }

        // 3. All-caps token of 1-3 letters not in dictionary -> spell letter by letter
        val lettersOnly = normalizedApos.replace(".", "")
        if (REGEX_ALL_CAPS_SHORT.matches(lettersOnly)) {
            return TranslitFallbackRules.spellAllCaps(lettersOnly)
        }

        // 4. Rule-based fallback + record unknown word
        val alphaLower = lower.filter { it in 'a'..'z' }
        if (alphaLower.isEmpty()) return ""
        dictionary?.lookup(alphaLower)?.let { return it }
        if (recordDiagnostics) VoiceTranslitDiagnosticsStore.recordUnknownWord(alphaLower)
        return TranslitFallbackRules.transliterateUnknownWord(alphaLower)
    }

    private fun lookupOrFallback(
        lowerWord: String,
        dictionary: TranslitDictionary?,
        recordDiagnostics: Boolean
    ): String {
        dictionary?.lookup(lowerWord)?.let { return it }
        if (recordDiagnostics) VoiceTranslitDiagnosticsStore.recordUnknownWord(lowerWord)
        return TranslitFallbackRules.transliterateUnknownWord(lowerWord)
    }

    private fun expandEnglishStreetAbbreviations(segment: String): String {
        var s = segment
        // "St." or "St" before a capitalized name -> "Saint"
        s = Regex("""\bSt\.?\s+(?=[A-Z][a-z])""").replace(s, "Saint ")
        // Compass quadrants NW/NE/SW/SE ONLY when part of a multi-word street name
        val hasMultipleWords = s.trim().contains(' ')
        if (hasMultipleWords) {
            s = Regex("""\b(NW|NE|SW|SE)\b""").replace(s) { DIRECTION_QUAD_EN[it.value] ?: it.value }
            s = Regex("""\b([NSEW])\.?\s+(?=(?:\d|[A-Z][a-z]))""").replace(s) { m ->
                "${DIRECTION_PREFIX_EN[m.groupValues[1]] ?: m.groupValues[1]} "
            }
            s = Regex("""(?<=[A-Za-z0-9])\s+([NSEW])\.?$""").replace(s) { m ->
                " ${DIRECTION_PREFIX_EN[m.groupValues[1]] ?: m.groupValues[1]}"
            }
        }
        // Street suffixes
        s = replaceSuffix(s, "St", "Street")
        s = replaceSuffix(s, "Ave", "Avenue")
        s = replaceSuffix(s, "Blvd", "Boulevard")
        s = replaceSuffix(s, "Hwy", "Highway")
        s = replaceSuffix(s, "Pkwy", "Parkway")
        s = replaceSuffix(s, "Dr", "Drive")
        s = replaceSuffix(s, "Rd", "Road")
        s = replaceSuffix(s, "Ln", "Lane")
        s = replaceSuffix(s, "Ct", "Court")
        s = replaceSuffix(s, "Pl", "Place")
        s = replaceSuffix(s, "Cir", "Circle")
        return s.replace(Regex("""\s{2,}"""), " ").trim()
    }

    private fun replaceSuffix(input: String, abbr: String, full: String): String =
        Regex("""\b$abbr\.?(?=\s|$|[,.;:!?])""").replace(input, full)
}
