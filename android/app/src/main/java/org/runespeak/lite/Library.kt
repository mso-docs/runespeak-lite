package org.runespeak.lite

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class Passage(val text: String, val duration: Double, val page: Int = 0)

data class LibraryItem(
    val id: Long, val kind: String, val created: Long, val label: String, val tags: List<String>, val text: String,
    val passages: List<Passage>, val docKey: String, val docName: String, val source: String, val position: Int,
    val page: Int?, val audio: String, val format: String, val bytes: Long,
) {
    val title get() = label.ifEmpty { docName.ifEmpty { text.take(60) } }
    val seconds get() = passages.sumOf { it.duration }
}

data class DocumentRow(
    val key: String, val name: String, val uri: String, val passages: Int, val read: Int, val finished: Boolean, val updated: Long,
) {
    val fraction get() = if (finished) 1.0 else if (passages > 0) minOf(1.0, read.toDouble() / passages) else 0.0
}

/**
 * The Library index (SQLite in the app's private storage, kept across updates) plus
 * audio files in files/library/audio. Documents keep their extracted text in
 * files/library/text so offline downloads and "go to source" work without the PDF.
 */
class Library private constructor(context: Context) : SQLiteOpenHelper(context, "library.sqlite3", null, 1) {
    val root = File(context.filesDir, "library")
    val audioDir = File(root, "audio").apply { mkdirs() }
    private val textDir = File(root, "text").apply { mkdirs() }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE items (id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, created INTEGER NOT NULL,
            label TEXT NOT NULL DEFAULT '', tags TEXT NOT NULL DEFAULT '', text TEXT NOT NULL, passages TEXT NOT NULL,
            doc_key TEXT NOT NULL DEFAULT '', doc_name TEXT NOT NULL DEFAULT '', source TEXT NOT NULL DEFAULT '',
            position INTEGER NOT NULL DEFAULT 0, page INTEGER, audio TEXT NOT NULL, format TEXT NOT NULL, bytes INTEGER NOT NULL DEFAULT 0)""")
        db.execSQL("""CREATE TABLE documents (doc_key TEXT PRIMARY KEY, name TEXT NOT NULL, uri TEXT NOT NULL DEFAULT '',
            passages INTEGER NOT NULL DEFAULT 0, read INTEGER NOT NULL DEFAULT 0, finished INTEGER NOT NULL DEFAULT 0, updated INTEGER NOT NULL DEFAULT 0)""")
    }

    override fun onUpgrade(db: SQLiteDatabase, old: Int, new: Int) {}

    // Items ------------------------------------------------------------------------

    fun add(kind: String, wav: File, passages: List<Passage>, presetKey: String, docKey: String, docName: String, source: String,
            position: Int, page: Int?, label: String = "", tags: List<String> = emptyList()): LibraryItem {
        require(passages.isNotEmpty()) { "Nothing to save: no passages were selected." }
        val preset = AudioFormats.preset(presetKey)
        val stem = slug(label.ifEmpty { docName.ifEmpty { passages[0].text.take(40) } }).take(60).ifEmpty { "clip" }
        val name = "$kind-${System.currentTimeMillis()}-$stem${preset.suffix}"
        val target = File(audioDir, name)
        val partial = File(audioDir, "$name.part")
        try {
            partial.outputStream().buffered().use { AudioFormats.export(wav, it, preset) }
            check(partial.renameTo(target))
        } finally { partial.delete() }
        val values = ContentValues().apply {
            put("kind", kind); put("created", System.currentTimeMillis()); put("label", label.trim())
            put("tags", tags.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSortedSet().joinToString(","))
            put("text", passages.joinToString(" ") { it.text }); put("passages", passagesJson(passages).toString())
            put("doc_key", docKey); put("doc_name", docName); put("source", source); put("position", position)
            if (page != null) put("page", page)
            put("audio", name); put("format", preset.key); put("bytes", target.length())
        }
        return get(writableDatabase.insertOrThrow("items", null, values))!!
    }

    fun get(id: Long): LibraryItem? = readableDatabase.rawQuery("SELECT * FROM items WHERE id = ?", arrayOf(id.toString())).use {
        if (it.moveToFirst()) item(it) else null
    }

    fun items(query: String = "", kind: String? = null): List<LibraryItem> {
        val where = StringBuilder("1=1"); val args = ArrayList<String>()
        if (kind != null) { where.append(" AND kind = ?"); args += kind }
        for (word in query.split(' ').filter { it.isNotBlank() }) {
            where.append(" AND (text LIKE ? OR label LIKE ? OR tags LIKE ? OR doc_name LIKE ?)"); repeat(4) { args += "%$word%" }
        }
        return readableDatabase.rawQuery("SELECT * FROM items WHERE $where ORDER BY created DESC, id DESC", args.toTypedArray()).use { c ->
            generateSequence { if (c.moveToNext()) item(c) else null }.toList()
        }
    }

    fun audioFile(item: LibraryItem) = File(audioDir, item.audio)

    fun rename(id: Long, label: String, tags: List<String>) {
        writableDatabase.update("items", ContentValues().apply {
            put("label", label.trim()); put("tags", tags.map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSortedSet().joinToString(","))
        }, "id = ?", arrayOf(id.toString()))
    }

    fun delete(id: Long) {
        get(id)?.let { audioFile(it).delete() }
        writableDatabase.delete("items", "id = ?", arrayOf(id.toString()))
    }

    fun storageBytes(kind: String? = null): Long =
        readableDatabase.rawQuery("SELECT COALESCE(SUM(bytes), 0) FROM items" + if (kind != null) " WHERE kind = ?" else "",
            if (kind != null) arrayOf(kind) else null).use { it.moveToFirst(); it.getLong(0) }

    fun markdown(item: LibraryItem, audioName: String): String = buildString {
        append("# ${item.title}\n\n")
        if (item.docName.isNotEmpty()) append("Source: ${item.docName}" + (item.page?.let { ", page $it" } ?: ", passage ${item.position + 1}") + "\n")
        append("Saved: " + java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US).format(java.util.Date(item.created)) + "\n")
        if (item.tags.isNotEmpty()) append("Tags: ${item.tags.joinToString(", ")}\n")
        append("Audio: $audioName\n\n${item.text}\n")
    }

    // Offline downloads -----------------------------------------------------------

    fun downloadFor(key: String): LibraryItem? = readableDatabase.rawQuery(
        "SELECT * FROM items WHERE kind = 'download' AND doc_key = ? ORDER BY id DESC", arrayOf(key)).use { if (it.moveToFirst()) item(it) else null }

    fun partialDir(key: String) = File(root, "partial/$key")

    fun partialCount(key: String): Int {
        var count = 0
        while (completeWav(File(partialDir(key), "%05d.wav".format(count)))) count++
        return count
    }

    fun finishDownload(key: String, name: String, source: String, passages: List<String>, pages: List<Int>, presetKey: String): LibraryItem {
        val folder = partialDir(key)
        val parts = passages.indices.map { File(folder, "%05d.wav".format(it)) }
        val combined = File(folder, "combined.wav")
        val durations = Wav.combine(parts, combined)
        val old = downloadFor(key)
        val item = add(DOWNLOAD, combined, passages.mapIndexed { i, t -> Passage(t, durations[i], pages.getOrElse(i) { 0 }) },
            presetKey, key, name, source, 0, null)
        old?.let { delete(it.id) }
        folder.deleteRecursively()
        return item
    }

    fun removeDownload(key: String): Long {
        val item = downloadFor(key)
        item?.let { delete(it.id) }
        partialDir(key).deleteRecursively()
        return item?.bytes ?: 0
    }

    // Documents and read state ----------------------------------------------------------

    fun rememberDocument(key: String, name: String, uri: String, text: String, passages: Int) {
        File(textDir, "$key.txt").takeIf { !it.exists() }?.writeText(text)
        val current = document(key)
        writableDatabase.insertWithOnConflict("documents", null, ContentValues().apply {
            put("doc_key", key); put("name", name); put("uri", uri); put("passages", passages)
            put("read", current?.read ?: 0); put("finished", if (current?.finished == true) 1 else 0); put("updated", System.currentTimeMillis())
        }, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun documentText(key: String): String? = File(textDir, "$key.txt").takeIf { it.isFile }?.readText()

    fun saveDocumentPages(key: String, pages: List<Int>) = File(textDir, "$key.pages").writeText(pages.joinToString(","))

    fun documentPages(key: String): List<Int>? =
        File(textDir, "$key.pages").takeIf { it.isFile }?.readText()?.split(',')?.mapNotNull { it.toIntOrNull() }

    fun document(key: String): DocumentRow? = readableDatabase.rawQuery("SELECT * FROM documents WHERE doc_key = ?", arrayOf(key)).use {
        if (it.moveToFirst()) doc(it) else null
    }

    fun documents(): List<DocumentRow> = readableDatabase.rawQuery("SELECT * FROM documents ORDER BY updated DESC", null).use { c ->
        generateSequence { if (c.moveToNext()) doc(c) else null }.toList()
    }

    fun recordProgress(key: String, read: Int, passages: Int) {
        val current = document(key) ?: return
        val furthest = maxOf(current.read, minOf(read, passages))
        val finished = current.finished || (passages > 0 && furthest >= passages)
        writableDatabase.update("documents", ContentValues().apply {
            put("read", furthest); put("passages", passages); put("finished", if (finished) 1 else 0); put("updated", System.currentTimeMillis())
        }, "doc_key = ?", arrayOf(key))
    }

    fun setFinished(key: String, finished: Boolean) {
        val current = document(key) ?: return
        writableDatabase.update("documents", ContentValues().apply {
            put("finished", if (finished) 1 else 0)
            put("read", if (finished) current.passages else minOf(current.read, maxOf(0, current.passages - 1)))
        }, "doc_key = ?", arrayOf(key))
    }

    fun forgetDocument(key: String) {
        removeDownload(key)
        File(textDir, "$key.txt").delete(); File(textDir, "$key.pages").delete()
        writableDatabase.delete("documents", "doc_key = ?", arrayOf(key))
    }

    private fun item(c: Cursor) = LibraryItem(
        c.getLong(c.getColumnIndexOrThrow("id")), c.getString(c.getColumnIndexOrThrow("kind")), c.getLong(c.getColumnIndexOrThrow("created")),
        c.getString(c.getColumnIndexOrThrow("label")), c.getString(c.getColumnIndexOrThrow("tags")).split(',').filter { it.isNotEmpty() },
        c.getString(c.getColumnIndexOrThrow("text")), parsePassages(c.getString(c.getColumnIndexOrThrow("passages"))),
        c.getString(c.getColumnIndexOrThrow("doc_key")), c.getString(c.getColumnIndexOrThrow("doc_name")), c.getString(c.getColumnIndexOrThrow("source")),
        c.getInt(c.getColumnIndexOrThrow("position")), c.getColumnIndexOrThrow("page").let { if (c.isNull(it)) null else c.getInt(it) },
        c.getString(c.getColumnIndexOrThrow("audio")), c.getString(c.getColumnIndexOrThrow("format")), c.getLong(c.getColumnIndexOrThrow("bytes")))

    private fun doc(c: Cursor) = DocumentRow(c.getString(0), c.getString(1), c.getString(2), c.getInt(3), c.getInt(4), c.getInt(5) == 1, c.getLong(6))

    companion object {
        const val CLIP = "clip"
        const val DOWNLOAD = "download"
        @Volatile private var instance: Library? = null
        fun get(context: Context) = instance ?: synchronized(this) { instance ?: Library(context.applicationContext).also { instance = it } }

        fun slug(value: String) = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFKC).lowercase()
            .replace(Regex("[^\\p{L}\\p{N}]+"), "-").trim('-')

        fun passagesJson(passages: List<Passage>) = JSONArray().apply {
            passages.forEach { put(JSONObject().put("text", it.text).put("duration", it.duration).put("page", it.page)) }
        }

        fun parsePassages(json: String) = JSONArray(json).let { a ->
            (0 until a.length()).map { a.getJSONObject(it).let { o -> Passage(o.getString("text"), o.optDouble("duration", 0.0), o.optInt("page", 0)) } }
        }

        fun completeWav(file: File): Boolean = try { Wav.open(file).use { it.frames in 1 until Long.MAX_VALUE / 4 } } catch (e: Exception) { false }

        fun span(durations: List<Double>, start: Int, end: Int): Pair<Double, Double> {
            val begin = durations.take(start).sumOf { maxOf(0.0, it) }
            return begin to begin + durations.subList(start, end).sumOf { maxOf(0.0, it) }
        }
    }
}
