package org.runespeak.lite

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class RecapSettings(
    val recap: Boolean = true,
    val sentences: Int = 3,
    val mode: String = "last",          // "last" sentences or "paragraph" opening
    val afterMinutes: Double = 2.0,
    val summary: Boolean = false,       // AI summary via Live mode or an endpoint
) {
    fun clamped() = copy(sentences = sentences.coerceIn(1, 10), afterMinutes = afterMinutes.coerceIn(0.0, 1440.0),
        mode = if (mode == "paragraph") "paragraph" else "last")
}

/** Extractive recaps and the grounding check for model summaries (desktop resume.py). */
object Recap {
    fun shouldRecap(awaySeconds: Double?, settings: RecapSettings) =
        settings.recap && awaySeconds != null && awaySeconds >= settings.afterMinutes * 60

    fun locate(passages: List<String>, index: Int, text: String): Int {
        if (index in passages.indices && Text.normalize(passages[index]) == Text.normalize(text)) return index
        val wanted = Text.normalize(text)
        if (wanted.isNotEmpty()) {
            val matches = passages.indices.filter { Text.normalize(passages[it]) == wanted }
            if (matches.isNotEmpty()) return matches.minBy { kotlin.math.abs(it - index) }
        }
        return if (passages.isEmpty()) 0 else index.coerceIn(0, passages.size - 1)
    }

    /** First passage of the paragraph (blank-line block of [source]) holding passage [index]. */
    fun paragraphStart(source: String, passages: List<String>, index: Int): Int {
        val flat = ArrayList<String>(); val starts = ArrayList<Int>()
        for (block in source.split(Regex("\\n\\s*\\n"))) {
            val normalized = Text.normalize(block)
            if (normalized.isEmpty()) continue
            starts += flat.joinToString(" ").length + if (flat.isEmpty()) 0 else 1
            flat += normalized
        }
        val joined = flat.joinToString(" ")
        var cursor = 0
        val offsets = ArrayList<Int>()
        for (passage in passages.take(index + 1)) {
            val found = joined.indexOf(Text.normalize(passage), cursor)
            offsets += found
            if (found >= 0) cursor = found + Text.normalize(passage).length
        }
        if (offsets.isEmpty() || offsets.last() < 0) return index
        val paragraph = starts.filter { it <= offsets.last() }.maxOrNull() ?: 0
        return offsets.indexOfFirst { it >= paragraph }.takeIf { it >= 0 } ?: index
    }

    fun range(passages: List<String>, index: Int, settings: RecapSettings, source: String = ""): IntRange {
        if (passages.isEmpty() || index <= 0) return index until index
        val at = minOf(index, passages.size)
        if (settings.mode == "paragraph") {
            val start = paragraphStart(source, passages, minOf(at, passages.size - 1))
            if (start < at) return start until minOf(at, start + settings.sentences)
        }
        return maxOf(0, at - settings.sentences) until at
    }

    fun extractive(passages: List<String>, index: Int, settings: RecapSettings, source: String = ""): String =
        range(passages, index, settings, source).joinToString(" ") { passages[it] }.trim()

    /** Rejects long summaries and any number or name that is not in the text already read. */
    fun faithful(summary: String, source: String): Boolean {
        val text = Text.normalize(summary)
        if (text.isEmpty() || text.split(Regex("(?<=[.!?])\\s+")).filter { it.isNotEmpty() }.size > 2 || text.split(" ").size > 60) return false
        for (number in Regex("\\d+(?:[.,]\\d+)?").findAll(text)) if (!source.contains(number.value)) return false
        val lowered = source.lowercase()
        val words = text.split(" ")
        for ((position, word) in words.withIndex()) {
            val name = word.trim('.', ',', ';', ':', '!', '?', '"', '\'', '(', ')', '[', ']', '“', '”', '‘', '’')
            val startsSentence = position == 0 || words[position - 1].let { it.endsWith('.') || it.endsWith('!') || it.endsWith('?') }
            if (name.isNotEmpty() && name[0].isUpperCase() && !startsSentence && name != "I" && !lowered.contains(name.lowercase())) return false
        }
        return true
    }

    /** The reading text from passage [index] on, locating passages in order. */
    fun textFromPassage(reading: String, passages: List<String>, index: Int): String? {
        var cursor = 0; var start: Int? = null
        for (passage in passages.take(index + 1)) {
            val words = passage.split(" ").filter { it.isNotEmpty() }
            if (words.isEmpty()) continue
            val match = Regex(words.joinToString("\\s+") { Regex.escape(it) }).find(reading, cursor) ?: return null
            start = match.range.first; cursor = match.range.last + 1
        }
        return start?.let { reading.substring(it) }
    }
}

data class Bookmark(val passage: Int, val text: String, val label: String = "", val created: Long = 0) {
    fun title() = label.ifEmpty { if (text.length > 60) text.take(60) + "…" else text }
}

/** resume.json: per-document position, time away and bookmarks, keyed by content hash. */
class ResumeStore(private val file: File, private val clock: () -> Long = System::currentTimeMillis) {
    private val data: JSONObject = try { JSONObject(file.readText()) } catch (e: Exception) { JSONObject() }

    private fun flush() {
        if (data.length() > MAX) {
            val keys = data.keys().asSequence().toList().sortedByDescending { data.getJSONObject(it).optLong("saved") }
            for (key in keys.drop(MAX)) data.remove(key)
        }
        file.parentFile?.mkdirs()
        val temporary = File(file.path + ".tmp")
        temporary.writeText(data.toString(1))
        temporary.renameTo(file)
    }

    fun entry(key: String?): JSONObject? = key?.let { data.optJSONObject(it) }

    fun savePosition(key: String?, passage: Int, text: String, title: String = "", away: Boolean = false) {
        if (key == null) return
        val entry = data.optJSONObject(key) ?: JSONObject().also { data.put(key, it) }
        entry.put("passage", passage).put("text", text).put("saved", clock())
        if (title.isNotEmpty()) entry.put("title", title)
        if (away) entry.put("away", clock())
        flush()
    }

    fun markBack(key: String?) { entry(key)?.let { if (it.has("away")) { it.remove("away"); flush() } } }

    fun awaySeconds(key: String?): Double? {
        val entry = entry(key) ?: return null
        val since = if (entry.has("away")) entry.getLong("away") else entry.optLong("saved", -1)
        return if (since < 0) null else maxOf(0L, clock() - since) / 1000.0
    }

    fun bookmarks(key: String?): List<Bookmark> {
        val list = entry(key)?.optJSONArray("bookmarks") ?: return emptyList()
        return (0 until list.length()).mapNotNull { i ->
            list.optJSONObject(i)?.let { Bookmark(it.optInt("passage"), it.optString("text"), it.optString("label"), it.optLong("created")) }
        }.sortedBy { it.passage }
    }

    fun addBookmark(key: String?, passage: Int, text: String, label: String = "", title: String = ""): Bookmark {
        requireNotNull(key) { "Open a document before adding a bookmark." }
        val entry = data.optJSONObject(key) ?: JSONObject().also { data.put(key, it) }
        if (title.isNotEmpty() && !entry.has("title")) entry.put("title", title)
        val mark = Bookmark(passage, text, label.trim(), clock())
        val kept = JSONArray()
        bookmarks(key).filter { it.passage != passage }.forEach { kept.put(toJson(it)) }
        kept.put(toJson(mark))
        entry.put("bookmarks", kept)
        flush()
        return mark
    }

    fun removeBookmark(key: String?, passage: Int) {
        val entry = entry(key) ?: return
        val kept = JSONArray()
        bookmarks(key).filter { it.passage != passage }.forEach { kept.put(toJson(it)) }
        entry.put("bookmarks", kept)
        flush()
    }

    private fun toJson(mark: Bookmark) = JSONObject().put("passage", mark.passage).put("text", mark.text).put("label", mark.label).put("created", mark.created)

    companion object { const val MAX = 300 }
}
