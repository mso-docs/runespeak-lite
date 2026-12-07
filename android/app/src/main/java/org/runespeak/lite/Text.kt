package org.runespeak.lite

import java.security.MessageDigest
import java.text.Normalizer

/** Passage splitting and document identity, ported from the desktop app so both agree. */
object Text {
    // Same set as Python str.isspace(); written out because Android ICU rejects the JVM-only Unicode flag.
    private val SPACE = Regex("[\\t\\n\\u000b\\f\\r\\u001c-\\u001f \\u0085\\u00a0\\u1680\\u2000-\\u200a\\u2028\\u2029\\u202f\\u205f\\u3000]+")
    private val ABBREVIATIONS = setOf("mr", "mrs", "ms", "dr", "prof", "sr", "jr", "st", "vs", "fig", "eq", "e.g", "i.e", "et al")
    private val END = Regex("[.!?][\"”’']*(?=\\s|$)")

    fun normalize(text: String?): String =
        Normalizer.normalize(text ?: "", Normalizer.Form.NFKC).split(SPACE).filter { it.isNotEmpty() }.joinToString(" ")

    /** SHA-256 of the normalized text, first 32 hex digits; same value as the desktop key. */
    fun documentKey(text: String?): String? {
        val value = normalize(text)
        if (value.isEmpty()) return null
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.substring(0, 32)
    }

    /** Sentence-sized passages, capped at [limit] characters (desktop core.chunks). */
    fun chunks(input: String, limit: Int = 180): List<String> {
        val text = input.replace(SPACE, " ").trim()
        val result = ArrayList<String>()
        var offset = 0
        while (offset < text.length) {
            val window = text.substring(offset, minOf(text.length, offset + limit + 1))
            val remaining = text.length - offset
            var end: Int? = null
            for (match in END.findAll(window)) {
                val candidate = match.range.last + 1
                if (candidate > limit) break
                val prefix = window.substring(0, match.range.first)
                val words = prefix.split(" ").filter { it.isNotEmpty() }
                val word = if (words.isNotEmpty()) words.last().lowercase().trimStart('(') else ""
                if (window[match.range.first] == '.' && (word in ABBREVIATIONS || (word.length == 1 && word[0].isLetter()) ||
                        Regex("(?:[a-z]\\.)+[a-z]").matches(word))) continue
                if (candidate >= 25 || candidate == remaining) { end = candidate; break }
            }
            if (end == null) {
                end = if (remaining <= limit) remaining else {
                    var cut = ",;:".maxOf { window.lastIndexOf(it, limit - 1) + 1 }
                    if (cut < limit / 2) cut = window.lastIndexOf(' ', limit)
                    if (cut <= 0) limit else cut
                }
            }
            val part = window.substring(0, end).trim()
            if (part.isNotEmpty()) result += part
            offset += end
            while (offset < text.length && text[offset] == ' ') offset++
        }
        return result
    }
}
