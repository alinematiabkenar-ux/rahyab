package com.example.voice

/**
 * T1: Exact letter-by-letter spelling map, English cardinal/ordinal/highway number expanders,
 * and deterministic rule-based Persian phonetic fallback for words absent from the dictionary.
 */
object TranslitFallbackRules {

    const val FATHA = '\u064E'
    const val DAMMA = '\u064F'
    const val KASRA = '\u0650'
    const val SUKUN = '\u0652'

    val LETTER_SPELLINGS_FA: Map<Char, String> = mapOf(
        'A' to "اِی", 'B' to "بی", 'C' to "سی", 'D' to "دیی", 'E' to "ای", 'F' to "اِف",
        'G' to "جی", 'H' to "اِیْچ", 'I' to "آی", 'J' to "جِی", 'K' to "کِی", 'L' to "اِل",
        'M' to "اِم", 'N' to "اِن", 'O' to "اُه", 'P' to "پیی", 'Q' to "کیو", 'R' to "آر",
        'S' to "اِس", 'T' to "تی", 'U' to "یو", 'V' to "ویی", 'W' to "دابِل یو", 'X' to "اِکْس",
        'Y' to "وای", 'Z' to "زی"
    )

    private val ONES = arrayOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine")
    private val TEENS = arrayOf(
        "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen"
    )
    private val TENS = arrayOf("", "", "twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")

    private val ORD_ONES = arrayOf("zeroth", "first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth")
    private val ORD_TEENS = arrayOf(
        "tenth", "eleventh", "twelfth", "thirteenth", "fourteenth", "fifteenth", "sixteenth", "seventeenth", "eighteenth", "nineteenth"
    )
    private val ORD_TENS = arrayOf("", "", "twentieth", "thirtieth", "fortieth", "fiftieth", "sixtieth", "seventieth", "eightieth", "ninetieth")

    private val SINGLE_CONSONANT_FA = mapOf(
        'b' to "ب", 'd' to "د", 'f' to "ف", 'g' to "گ", 'h' to "ه",
        'j' to "ج", 'k' to "ک", 'l' to "ل", 'm' to "م", 'n' to "ن",
        'p' to "پ", 'q' to "ک", 'r' to "ر", 's' to "س", 't' to "ت",
        'v' to "و", 'w' to "و", 'y' to "ی", 'z' to "ز"
    )

    fun spellAllCaps(token: String): String = token.uppercase()
        .mapNotNull { LETTER_SPELLINGS_FA[it] }
        .joinToString(" ")

    fun cardinalToEnglishWords(n: Int): List<String> {
        if (n < 0) return listOf("minus") + cardinalToEnglishWords(-n)
        if (n in 0..9) return listOf(ONES[n])
        if (n in 10..19) return listOf(TEENS[n - 10])
        if (n in 20..99) {
            val t = n / 10
            val o = n % 10
            return if (o == 0) listOf(TENS[t]) else listOf(TENS[t], ONES[o])
        }
        if (n in 100..999) {
            val h = n / 100
            val rem = n % 100
            val base = listOf(ONES[h], "hundred")
            return if (rem == 0) base else base + cardinalToEnglishWords(rem)
        }
        if (n in 1000..9999) {
            val th = n / 1000
            val rem = n % 1000
            val base = listOf(ONES[th], "thousand")
            return if (rem == 0) base else base + cardinalToEnglishWords(rem)
        }
        return n.toString().map { ONES[it - '0'] }
    }

    fun ordinalToEnglishWords(n: Int): List<String> {
        if (n < 0) return cardinalToEnglishWords(n)
        if (n in 0..9) return listOf(ORD_ONES[n])
        if (n in 10..19) return listOf(ORD_TEENS[n - 10])
        if (n in 20..99) {
            val t = n / 10
            val o = n % 10
            return if (o == 0) listOf(ORD_TENS[t]) else listOf(TENS[t], ORD_ONES[o])
        }
        if (n in 100..999) {
            val h = n / 100
            val rem = n % 100
            return if (rem == 0) listOf(ONES[h], "hundredth")
            else listOf(ONES[h], "hundred") + ordinalToEnglishWords(rem)
        }
        return cardinalToEnglishWords(n)
    }

    fun highwayNumberToEnglishWords(n: Int): List<String> {
        if (n in 0..9) return listOf(ONES[n])
        if (n in 10..19) return listOf(TEENS[n - 10])
        if (n in 20..99) {
            val t = n / 10
            val o = n % 10
            return if (o == 0) listOf(TENS[t]) else listOf(TENS[t], ONES[o])
        }
        if (n in 100..999) {
            val h = n / 100
            val rem = n % 100
            return when {
                rem == 0 -> listOf(ONES[h], "hundred")
                rem < 10 -> listOf(ONES[h], "oh", ONES[rem])
                else -> listOf(ONES[h]) + highwayNumberToEnglishWords(rem)
            }
        }
        return cardinalToEnglishWords(n)
    }

    private data class SoundUnit(val text: String, val isVowel: Boolean)

    private fun isAsciiVowel(ch: Char): Boolean = ch == 'a' || ch == 'e' || ch == 'i' || ch == 'o' || ch == 'u'

    /**
     * Rule-based phonetic transliteration for English words missing from the dictionary.
     * Guarantees zero ASCII Latin letters in the returned Persian string.
     */
    fun transliterateUnknownWord(rawWord: String): String {
        var w = buildString(rawWord.length) {
            for (ch in rawWord.lowercase()) if (ch in 'a'..'z') append(ch)
        }
        if (w.isEmpty()) return ""
        if (w.length == 1) return LETTER_SPELLINGS_FA[w[0].uppercaseChar()] ?: ""

        // Drop final silent 'e' (when preceded by consonant, e.g. "lake", "stone")
        if (w.length > 2 && w.endsWith('e') && !isAsciiVowel(w[w.length - 2]) && w[w.length - 2] != 'y') {
            w = w.substring(0, w.length - 1)
        }

        val units = ArrayList<SoundUnit>(w.length + 2)
        // Initial s + consonant (other than "sh") gets "اِ" in front
        if (w.length >= 2 && w[0] == 's' && !isAsciiVowel(w[1]) && w[1] != 'h' && w[1] != 'y') {
            units.add(SoundUnit("اِ", isVowel = true))
        }

        var i = 0
        while (i < w.length) {
            val c = w[i]
            val next = if (i + 1 < w.length) w[i + 1] else '\u0000'
            val atWordStart = units.isEmpty()

            // Digraphs first
            if (c == 's' && next == 'h') { units.add(SoundUnit("ش", false)); i += 2; continue }
            if (c == 'c' && next == 'h') { units.add(SoundUnit("چ", false)); i += 2; continue }
            if (c == 't' && next == 'h') { units.add(SoundUnit("ت", false)); i += 2; continue }
            if (c == 'p' && next == 'h') { units.add(SoundUnit("ف", false)); i += 2; continue }
            if (c == 'c' && next == 'k') { units.add(SoundUnit("ک", false)); i += 2; continue }
            if (c == 'q' && next == 'u') { units.add(SoundUnit("کْو", false)); i += 2; continue }
            if (c == 'n' && next == 'g') { units.add(SoundUnit("نْگ", false)); i += 2; continue }
            if (c == 'e' && (next == 'e' || next == 'a')) {
                units.add(SoundUnit(if (atWordStart) "ای" else "ی", true)); i += 2; continue
            }
            if (c == 'o' && next == 'o') {
                units.add(SoundUnit(if (atWordStart) "او" else "و", true)); i += 2; continue
            }
            if (c == 'o' && (next == 'u' || next == 'w')) {
                units.add(SoundUnit("او", true)); i += 2; continue
            }
            if ((c == 'a' && (next == 'y' || next == 'i')) || (c == 'e' && next == 'y')) {
                units.add(SoundUnit(if (atWordStart) "اِی" else "${KASRA}ی", true)); i += 2; continue
            }
            if (c == 'x') { units.add(SoundUnit("کْس", false)); i += 1; continue }

            // Single letters
            if (c == 'c') {
                val mapped = if (next == 'e' || next == 'i' || next == 'y') "س" else "ک"
                units.add(SoundUnit(mapped, false)); i += 1; continue
            }
            if (c == 'y' && i == w.lastIndex && i > 0) {
                units.add(SoundUnit("ی", true)); i += 1; continue
            }
            if (isAsciiVowel(c)) {
                val mapped = if (atWordStart) {
                    when (c) {
                        'a' -> "اَ"
                        'e' -> "اِ"
                        'i' -> "ای"
                        'o' -> "اُ"
                        else -> "اَ"
                    }
                } else {
                    when (c) {
                        'a' -> FATHA.toString()
                        'e' -> KASRA.toString()
                        'i' -> "ی"
                        'o' -> DAMMA.toString()
                        else -> FATHA.toString()
                    }
                }
                units.add(SoundUnit(mapped, true)); i += 1; continue
            }

            // Collapse doubled identical consonants (e.g. "tt", "ll", "ss")
            val mapped = SINGLE_CONSONANT_FA[c]
            if (mapped != null) {
                units.add(SoundUnit(mapped, false))
                if (next == c) i += 2 else i += 1
            } else {
                i += 1
            }
        }

        val out = StringBuilder(units.size * 2)
        for (idx in units.indices) {
            val u = units[idx]
            out.append(u.text)
            if (!u.isVowel) {
                val nextUnit = units.getOrNull(idx + 1)
                val followedByVowel = nextUnit != null && nextUnit.isVowel
                val nextStartsDoubleVav = nextUnit != null &&
                    (nextUnit.text.startsWith("وو") || (u.text.endsWith('و') && nextUnit.text.startsWith('و')))
                if (!followedByVowel && nextUnit != null && !nextStartsDoubleVav && !u.text.endsWith(SUKUN)) {
                    out.append(SUKUN)
                }
            }
        }
        return out.toString()
    }
}
