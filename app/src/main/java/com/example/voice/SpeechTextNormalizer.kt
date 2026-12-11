package com.example.voice

import com.example.i18n.AppLanguage

/**
 * V7: Pure-Kotlin speech text normalizer for natural offline Persian & English TTS.
 * Normalizes Persian digits, units, ordinals, exit numbers, US highway/interstate codes,
 * compass prefixes, and street abbreviations ("St." before name -> "Saint", suffix -> "Street").
 */
object SpeechTextNormalizer {

    private val STATE_NAMES = mapOf(
        "OR" to ("Oregon" to "اورگان"),
        "CA" to ("California" to "کالیفرنیا"),
        "WA" to ("Washington" to "واشنگتن"),
        "NV" to ("Nevada" to "نوادا"),
        "ID" to ("Idaho" to "آیداهو"),
        "AZ" to ("Arizona" to "آریزونا"),
        "TX" to ("Texas" to "تگزاس"),
        "NY" to ("New York" to "نیویورک")
    )

    private val DIRECTION_EN = mapOf(
        "NW" to "Northwest", "NE" to "Northeast", "SW" to "Southwest", "SE" to "Southeast"
    )
    private val DIRECTION_SUFFIX_EN = mapOf("N" to "North", "S" to "South", "E" to "East", "W" to "West")
    private val DIRECTION_SUFFIX_FA = mapOf("N" to "شمال", "S" to "جنوب", "E" to "شرق", "W" to "غرب")

    private val LETTER_FA = mapOf(
        'A' to "اِی", 'B' to "بی", 'C' to "سی", 'D' to "دی", 'E' to "ای", 'F' to "اف",
        'N' to "ان", 'S' to "اس", 'W' to "دبلیو"
    )

    private val PERSIAN_ONES = arrayOf("", "یک", "دو", "سه", "چهار", "پنج", "شش", "هفت", "هشت", "نه")
    private val PERSIAN_TEENS = arrayOf("ده", "یازده", "دوازده", "سیزده", "چهارده", "پانزده", "شانزده", "هفده", "هجده", "نوزده")
    private val PERSIAN_TENS = arrayOf("", "ده", "بیست", "سی", "چهل", "پنجاه", "شصت", "هفتاد", "هشتاد", "نود")
    private val PERSIAN_HUNDREDS = arrayOf("", "صد", "دویست", "سیصد", "چهارصد", "پانصد", "ششصد", "هفتصد", "هشتصد", "نهصد")

    private val EN_ONES = arrayOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")
    private val EN_TEENS = arrayOf("ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen")
    private val EN_TENS = arrayOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")

    fun normalize(
        text: String,
        language: AppLanguage,
        hasBilingualOrEnglishVoice: Boolean = true,
        transliterateLatinToPersian: Boolean = false,
        translitDictionary: TranslitDictionary? = TranslitDictionaryHolder.currentOrNull()
    ): String {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return ""
        return if (language == AppLanguage.PERSIAN) normalizePersian(trimmed, hasBilingualOrEnglishVoice, transliterateLatinToPersian, translitDictionary)
        else normalizeEnglish(trimmed)
    }

    fun normalizeEnglish(raw: String): String {
        var s = raw
        // Interstates: I-5, I-105, I-84, I-205
        s = Regex("""\bI[-\s]?(\d{1,3})([NSEW])?\b""").replace(s) { m ->
            val num = englishHighwayNumber(m.groupValues[1].toInt())
            val dir = DIRECTION_SUFFIX_EN[m.groupValues[2]]?.let { " $it" }.orEmpty()
            "I $num$dir"
        }
        // US Highways: US-101, US 26
        s = Regex("""\bUS[-\s]?(\d{1,3})([NSEW])?\b""").replace(s) { m ->
            val num = englishHighwayNumber(m.groupValues[1].toInt())
            val dir = DIRECTION_SUFFIX_EN[m.groupValues[2]]?.let { " $it" }.orEmpty()
            "U S $num$dir"
        }
        // State highways: OR-126, OR-99W, CA-1
        s = Regex("""\b(OR|CA|WA|NV|ID|AZ|TX|NY)[-\s]?(\d{1,3})([NSEW])?\b""").replace(s) { m ->
            val state = STATE_NAMES[m.groupValues[1]]?.first ?: m.groupValues[1]
            val num = englishHighwayNumber(m.groupValues[2].toInt())
            val dir = DIRECTION_SUFFIX_EN[m.groupValues[3]]?.let { " $it" }.orEmpty()
            "$state $num$dir"
        }
        // Exit numbers: Exit 194B -> Exit one ninety-four B
        s = Regex("""\b([Ee]xit)\s+(\d{1,3})([A-Za-z])?\b""").replace(s) { m ->
            val num = englishHighwayNumber(m.groupValues[2].toInt())
            val suffix = m.groupValues[3].uppercase().takeIf { it.isNotEmpty() }?.let { " $it" }.orEmpty()
            "${m.groupValues[1]} $num$suffix"
        }
        // "St." or "St" before a capitalized name -> "Saint"
        s = Regex("""\bSt\.?\s+(?=[A-Z][a-z])""").replace(s, "Saint ")
        // Compass quadrants NW, NE, SW, SE
        s = Regex("""\b(NW|NE|SW|SE)\b""").replace(s) { DIRECTION_EN[it.value] ?: it.value }
        // Single-letter street prefix N/S/E/W before a street name/number
        s = Regex("""\b([NSEW])\.?\s+(?=(?:\d|[A-Z][a-z]))""").replace(s) { m ->
            "${DIRECTION_SUFFIX_EN[m.groupValues[1]] ?: m.groupValues[1]} "
        }
        // Street suffixes
        s = replaceWordSuffix(s, "St", "Street")
        s = replaceWordSuffix(s, "Ave", "Avenue")
        s = replaceWordSuffix(s, "Blvd", "Boulevard")
        s = replaceWordSuffix(s, "Hwy", "Highway")
        s = replaceWordSuffix(s, "Pkwy", "Parkway")
        s = replaceWordSuffix(s, "Dr", "Drive")
        s = replaceWordSuffix(s, "Rd", "Road")
        s = replaceWordSuffix(s, "Ln", "Lane")
        s = replaceWordSuffix(s, "Ct", "Court")
        s = replaceWordSuffix(s, "Pl", "Place")
        s = replaceWordSuffix(s, "Cir", "Circle")
        return s.replace(Regex("""\s{2,}"""), " ").trim()
    }

    fun normalizePersian(
        raw: String, hasBilingualOrEnglishVoice: Boolean,
        transliterateLatinToPersian: Boolean = false,
        translitDictionary: TranslitDictionary? = TranslitDictionaryHolder.currentOrNull()
    ): String {
        if (transliterateLatinToPersian) return EnglishToPersianTransliterator.normalizePersianSentenceWithTransliteration(raw, translitDictionary)
        var s = persianDigitsToAscii(raw)
        // Road codes inside Persian sentences
        s = Regex("""\bI[-\s]?(\d{1,3})([NSEW])?\b""").replace(s) { m ->
            val n = m.groupValues[1].toInt()
            val d = m.groupValues[2]
            if (hasBilingualOrEnglishVoice) {
                val dir = DIRECTION_SUFFIX_EN[d]?.let { " $it" }.orEmpty()
                "I ${englishHighwayNumber(n)}$dir"
            } else {
                val dir = DIRECTION_SUFFIX_FA[d]?.let { " $it" }.orEmpty()
                if (n == 5) "آی فایو$dir" else "آی ${intToPersianWords(n)}$dir"
            }
        }
        s = Regex("""\bUS[-\s]?(\d{1,3})([NSEW])?\b""").replace(s) { m ->
            val n = m.groupValues[1].toInt()
            val d = m.groupValues[2]
            if (hasBilingualOrEnglishVoice) {
                val dir = DIRECTION_SUFFIX_EN[d]?.let { " $it" }.orEmpty()
                "U S ${englishHighwayNumber(n)}$dir"
            } else {
                val dir = DIRECTION_SUFFIX_FA[d]?.let { " $it" }.orEmpty()
                "یو اس ${intToPersianWords(n)}$dir"
            }
        }
        s = Regex("""\b(OR|CA|WA|NV|ID|AZ|TX|NY)[-\s]?(\d{1,3})([NSEW])?\b""").replace(s) { m ->
            val code = m.groupValues[1]
            val n = m.groupValues[2].toInt()
            val d = m.groupValues[3]
            if (hasBilingualOrEnglishVoice) {
                val stateEn = STATE_NAMES[code]?.first ?: code
                val dir = DIRECTION_SUFFIX_EN[d]?.let { " $it" }.orEmpty()
                "$stateEn ${englishHighwayNumber(n)}$dir"
            } else {
                val stateFa = STATE_NAMES[code]?.second ?: code
                val dir = DIRECTION_SUFFIX_FA[d]?.let { " $it" }.orEmpty()
                "$stateFa ${intToPersianWords(n)}$dir"
            }
        }
        // Exit numbers in Persian: "خروجی 194B" -> "خروجی صد و نود و چهار بی"
        s = Regex("""خروجی\s+(\d{1,4})([A-Za-z])?""").replace(s) { m ->
            val n = m.groupValues[1].toInt()
            val letter = m.groupValues[2].uppercase().firstOrNull()?.let { ch -> " ${LETTER_FA[ch] ?: ch}" }.orEmpty()
            "خروجی ${intToPersianWords(n)}$letter"
        }
        // Ordinals like "1st" / "2nd" / "3rd" or "۱م" / "۲م" / "۳م"
        s = s.replace("1st", "اول").replace("2nd", "دوم").replace("3rd", "سوم")
            .replace("1م", "اول").replace("2م", "دوم").replace("3م", "سوم")
        // Half / decimal distances
        s = Regex("""\b0[.,]5\s*(مایل|کیلومتر)(?=\s|$|[,.;:!?،])""").replace(s) { "نیم ${it.groupValues[1]}" }
        // Units abbreviations
        s = Regex("""(\d+)\s*ft\b""", RegexOption.IGNORE_CASE).replace(s) { "${it.groupValues[1]} فوت" }
        s = Regex("""(\d+)\s*mi\b""", RegexOption.IGNORE_CASE).replace(s) { "${it.groupValues[1]} مایل" }
        s = Regex("""(\d+)\s*km\b""", RegexOption.IGNORE_CASE).replace(s) { "${it.groupValues[1]} کیلومتر" }
        s = Regex("""(\d+)\s*m\b""", RegexOption.IGNORE_CASE).replace(s) { "${it.groupValues[1]} متر" }
        // Expand street abbreviations on Latin segments when bilingual/English voice reads them
        if (hasBilingualOrEnglishVoice) {
            s = Regex("""\bSt\.?\s+(?=[A-Z][a-z])""").replace(s, "Saint ")
            s = Regex("""\b(NW|NE|SW|SE)\b""").replace(s) { DIRECTION_EN[it.value] ?: it.value }
            s = replaceWordSuffix(s, "St", "Street")
            s = replaceWordSuffix(s, "Ave", "Avenue")
            s = replaceWordSuffix(s, "Blvd", "Boulevard")
            s = replaceWordSuffix(s, "Hwy", "Highway")
            s = replaceWordSuffix(s, "Pkwy", "Parkway")
            s = replaceWordSuffix(s, "Dr", "Drive")
            s = replaceWordSuffix(s, "Rd", "Road")
        }
        // Standalone numbers -> Persian words (handles "300 متری", "500 فوتی", etc.)
        s = Regex("""\b(\d{1,5})\b""").replace(s) { m -> m.groupValues[1].toIntOrNull()?.let { intToPersianWords(it) } ?: m.value }
        return s.replace(Regex("""\s{2,}"""), " ").trim()
    }

    fun intToPersianWords(n: Int): String {
        if (n == 0) return "صفر"
        if (n < 0) return "منفی ${intToPersianWords(-n)}"
        val parts = mutableListOf<String>()
        val thousands = n / 1000
        var rem = n % 1000
        if (thousands > 0) {
            parts.add(if (thousands == 1) "هزار" else "${intToPersianWords(thousands)} هزار")
        }
        val h = rem / 100
        rem %= 100
        if (h > 0) parts.add(PERSIAN_HUNDREDS[h])
        if (rem in 10..19) {
            parts.add(PERSIAN_TEENS[rem - 10])
        } else {
            val t = rem / 10
            val o = rem % 10
            if (t > 0) parts.add(PERSIAN_TENS[t])
            if (o > 0) parts.add(PERSIAN_ONES[o])
        }
        return parts.joinToString(" و ")
    }

    fun englishHighwayNumber(n: Int): String {
        if (n in 0..9) return EN_ONES[n]
        if (n in 10..19) return EN_TEENS[n - 10]
        if (n in 20..99) {
            val t = n / 10
            val o = n % 10
            return if (o == 0) EN_TENS[t] else "${EN_TENS[t]}-${EN_ONES[o]}"
        }
        if (n in 100..999) {
            val h = n / 100
            val rem = n % 100
            return when {
                rem == 0 -> "${EN_ONES[h]} hundred"
                rem < 10 -> "${EN_ONES[h]} oh ${EN_ONES[rem]}"
                else -> "${EN_ONES[h]} ${englishHighwayNumber(rem)}"
            }
        }
        return n.toString()
    }

    fun persianDigitsToAscii(input: String): String = buildString(input.length) {
        for (ch in input) when (ch) {
            in '۰'..'۹' -> append(('0'.code + (ch.code - '۰'.code)).toChar())
            in '٠'..'٩' -> append(('0'.code + (ch.code - '٠'.code)).toChar())
            else -> append(ch)
        }
    }

    private fun replaceWordSuffix(input: String, abbr: String, full: String): String =
        Regex("""\b$abbr\.?(?=\s|$|[,.;:!?])""").replace(input, full)
}
