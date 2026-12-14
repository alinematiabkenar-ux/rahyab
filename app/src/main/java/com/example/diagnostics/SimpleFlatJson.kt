package com.example.diagnostics

/**
 * Dependency-free pure-Kotlin flat JSON object array encoder/decoder so persisted diagnostics
 * stores work identically on Android and pure JVM unit tests without extra Maven dependencies.
 */
internal object SimpleFlatJson {

    fun quote(raw: String): String = buildString(raw.length + 2) {
        append('"')
        for (ch in raw) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> append(ch)
            }
        }
        append('"')
    }

    fun splitObjects(raw: String): List<String> {
        val out = mutableListOf<String>()
        var depth = 0
        var inStr = false
        var escape = false
        var start = -1
        for (i in raw.indices) {
            val c = raw[i]
            if (escape) {
                escape = false
                continue
            }
            if (c == '\\' && inStr) {
                escape = true
                continue
            }
            if (c == '"') {
                inStr = !inStr
                continue
            }
            if (inStr) continue
            if (c == '{') {
                if (depth == 0) start = i
                depth++
            } else if (c == '}') {
                depth--
                if (depth == 0 && start >= 0) {
                    out.add(raw.substring(start, i + 1))
                    start = -1
                }
            }
        }
        return out
    }

    fun parseObject(obj: String): Map<String, String?> {
        val map = LinkedHashMap<String, String?>()
        var i = obj.indexOf('{') + 1
        val end = obj.lastIndexOf('}')
        if (i <= 0 || end < i) return map

        while (i < end) {
            while (i < end && (obj[i].isWhitespace() || obj[i] == ',')) i++
            if (i >= end || obj[i] != '"') break
            val (key, afterKey) = readString(obj, i, end)
            i = afterKey
            while (i < end && (obj[i].isWhitespace() || obj[i] == ':')) i++
            if (i >= end) break
            if (obj[i] == '"') {
                val (value, afterVal) = readString(obj, i, end)
                map[key] = value
                i = afterVal
            } else {
                val startVal = i
                while (i < end && obj[i] != ',' && obj[i] != '}') i++
                val token = obj.substring(startVal, i).trim()
                map[key] = if (token == "null") null else token
            }
        }
        return map
    }

    private fun readString(src: String, startQuote: Int, limit: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var i = startQuote + 1
        while (i < limit) {
            val c = src[i]
            if (c == '\\' && i + 1 < limit) {
                when (src[i + 1]) {
                    '\\' -> sb.append('\\')
                    '"' -> sb.append('"')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    else -> sb.append(src[i + 1])
                }
                i += 2
            } else if (c == '"') {
                return sb.toString() to (i + 1)
            } else {
                sb.append(c)
                i++
            }
        }
        return sb.toString() to limit
    }
}
