package org.runespeak.lite

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Offline downloads: pre-render a whole document (speech server when reachable,
 * otherwise on-device) into the chosen preset with its text and passage timings.
 * Passages are kept as they finish, so a cancelled download resumes where it stopped.
 */
object Downloads {
    data class State(val done: Int, val total: Int, val running: Boolean, val message: String = "")

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private val states = ConcurrentHashMap<String, State>()
    private val cancelled = ConcurrentHashMap.newKeySet<String>()
    private val listeners = ArrayList<() -> Unit>()
    @Volatile private var local: LocalTts? = null

    fun state(key: String): State? = states[key]
    fun addListener(listener: () -> Unit) { listeners += listener }
    fun removeListener(listener: () -> Unit) { listeners -= listener }
    private fun changed() = main.post { listeners.toList().forEach { it() } }

    fun start(context: Context, key: String) {
        val app = context.applicationContext
        val library = Library.get(app)
        val row = library.document(key) ?: return
        val text = library.documentText(key) ?: return
        if (states[key]?.running == true) return
        cancelled.remove(key)
        val doc = OpenDocument(row.name, row.uri, text)
        val pages = library.documentPages(key) ?: doc.pages
        states[key] = State(library.partialCount(key), doc.passages.size, true)
        changed()
        executor.submit {
            try {
                val tts = local ?: LocalTts(app).also { local = it }
                val engine = ServerSettings.engine(app, tts) {}
                val folder = library.partialDir(key).apply { mkdirs() }
                for ((i, passage) in doc.passages.withIndex()) {
                    if (key in cancelled) { states[key] = State(i, doc.passages.size, false, "Paused"); changed(); return@submit }
                    val file = File(folder, "%05d.wav".format(i))
                    if (!Library.completeWav(file)) engine.synthesize(passage, file)
                    states[key] = State(i + 1, doc.passages.size, true); changed()
                }
                val preset = Prefs.get(app).getString("format", AudioFormats.DEFAULT)!!
                library.finishDownload(key, row.name, row.uri, doc.passages, pages, preset)
                states.remove(key); changed()
            } catch (e: Exception) {
                states[key] = State(states[key]?.done ?: 0, doc.passages.size, false, e.message ?: "Download failed"); changed()
            }
        }
    }

    fun cancel(key: String) { cancelled += key }

    fun remove(context: Context, key: String): Long {
        cancel(key); states.remove(key)
        return Library.get(context).removeDownload(key).also { changed() }
    }
}
