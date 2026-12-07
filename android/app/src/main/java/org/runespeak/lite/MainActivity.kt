package org.runespeak.lite

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import java.io.File
import java.util.concurrent.Executors

class MainActivity : Activity(), Narrator.Listener {
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var local: LocalTts
    private lateinit var narrator: Narrator
    private lateinit var store: ResumeStore
    private lateinit var library: Library

    private var doc: OpenDocument? = null
    private var offlineItem: LibraryItem? = null
    private var passages: List<String> = emptyList()
    private var pages: List<Int> = emptyList()
    private var current = -1
    private var clipStart: Int? = null
    private var pausedAt: Long? = null
    private var lastSave = 0L

    private lateinit var title: TextView
    private lateinit var status: TextView
    private lateinit var notice: TextView
    private lateinit var offer: LinearLayout
    private lateinit var offerText: TextView
    private lateinit var offerButtons: LinearLayout
    private lateinit var list: ListView
    private lateinit var playButton: android.widget.Button
    private lateinit var speedLabel: TextView
    private val adapter = PassageAdapter()

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        local = LocalTts(this)
        library = Library.get(this)
        store = ResumeStore(File(filesDir, "resume.json"))
        narrator = Narrator({ ServerSettings.engine(this, local) { message -> main.post { notice.text = message } } }, File(cacheDir, "narration"), this)
        narrator.speed = Prefs.get(this).getFloat("speed", 1f)
        buildUi()
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleIntent(intent) }

    private fun handleIntent(intent: Intent?) {
        intent ?: return
        when {
            intent.hasExtra(EXTRA_ITEM) -> library.get(intent.getLongExtra(EXTRA_ITEM, -1))?.let { openItem(it, intent.getIntExtra(EXTRA_POSITION, 0)) }
            intent.hasExtra(EXTRA_DOC) -> openStored(intent.getStringExtra(EXTRA_DOC)!!, intent.getIntExtra(EXTRA_POSITION, -1))
            intent.action == Intent.ACTION_VIEW && intent.data != null -> openUri(intent.data!!)
        }
    }

    // Layout ----------------------------------------------------------------------

    private fun buildUi() {
        val pad = Ui.dp(this, 10)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.PAPER); setPadding(pad, pad, pad, pad) }
        root.fitsSystemWindows = true
        title = Ui.label(this, "Runespeak Lite", 20f, bold = true).apply { maxLines = 2; ellipsize = android.text.TextUtils.TruncateAt.END }
        root.addView(Ui.row(this, title, Ui.button(this, "Open", "Open a PDF or text file") { pickDocument() },
            Ui.button(this, "Library", "Open the Library") { startActivity(Intent(this, LibraryActivity::class.java)) },
            Ui.button(this, "⚙", "Settings") { startActivity(Intent(this, SettingsActivity::class.java)) }, weights = false).apply {
            (getChildAt(0).layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f }
        })
        offerText = Ui.label(this, "", 15f)
        offerButtons = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        offer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(Color.parseColor("#e8d3ab")); setPadding(pad, pad, pad, pad); visibility = View.GONE
            addView(offerText); addView(offerButtons)
        }
        root.addView(offer)
        list = ListView(this).apply {
            adapter = this@MainActivity.adapter; dividerHeight = 0; isFastScrollEnabled = true
            onItemClickListener = AdapterView.OnItemClickListener { _, _, position, _ -> hideOffer(); playFrom(position) }
            onItemLongClickListener = AdapterView.OnItemLongClickListener { _, _, position, _ -> passageMenu(position); true }
        }
        root.addView(list, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        notice = Ui.label(this, "", 13f, color = Color.parseColor("#8a3b12"))
        status = Ui.label(this, "Open a PDF to begin. Tap a sentence to read from there; long-press for bookmarks and favorites.", 14f, color = Ui.MUTED)
        root.addView(notice); root.addView(status)
        playButton = Ui.button(this, "▶", "Play", primary = true) { togglePlay() }
        root.addView(Ui.row(this,
            Ui.button(this, "⏮", "Previous sentence") { if (current > 0) playFrom(current - 1) },
            playButton,
            Ui.button(this, "⏭", "Next sentence") { if (current + 1 < passages.size) playFrom(current + 1) },
            Ui.button(this, "🔖", "Bookmarks") { bookmarksDialog() },
            Ui.button(this, "★", "Save to Library") { saveClipDialog() },
            Ui.button(this, "💾", "Save audio") { saveAudio() }))
        speedLabel = Ui.label(this, speedText(narrator.speed), 14f)
        val speed = SeekBar(this).apply {
            max = 30; progress = ((narrator.speed - 0.5f) / 0.05f).toInt()
            contentDescription = "Speed"
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(bar: SeekBar, value: Int, user: Boolean) {
                    narrator.speed = 0.5f + value * 0.05f; speedLabel.text = speedText(narrator.speed)
                    Prefs.get(this@MainActivity).edit().putFloat("speed", narrator.speed).apply()
                }
                override fun onStartTrackingTouch(bar: SeekBar) {}
                override fun onStopTrackingTouch(bar: SeekBar) {}
            })
        }
        val format = Spinner(this).apply {
            adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_dropdown_item, AudioFormats.PRESETS.map { it.menuLabel() })
            setSelection(AudioFormats.PRESETS.indexOf(AudioFormats.preset(Prefs.get(this@MainActivity).getString("format", null))))
            contentDescription = "Save format"
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    Prefs.get(this@MainActivity).edit().putString("format", AudioFormats.PRESETS[position].key).apply()
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        root.addView(Ui.row(this, speedLabel, speed, weights = false).apply {
            (getChildAt(1).layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f }
        })
        root.addView(Ui.row(this, Ui.label(this, "Save as", 14f), format, weights = false).apply {
            (getChildAt(1).layoutParams as LinearLayout.LayoutParams).apply { width = 0; weight = 1f }
        })
        setContentView(root)
    }

    private fun speedText(speed: Float) = String.format(java.util.Locale.US, "Speed %.2fx", speed)

    inner class PassageAdapter : BaseAdapter() {
        override fun getCount() = passages.size
        override fun getItem(position: Int) = passages[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convert: View?, parent: ViewGroup?): View {
            val view = (convert as? TextView) ?: Ui.label(this@MainActivity, "", 17f).apply {
                setPadding(Ui.dp(context, 8), Ui.dp(context, 6), Ui.dp(context, 8), Ui.dp(context, 6)); setLineSpacing(0f, 1.15f)
            }
            view.text = passages[position]
            val inClip = clipStart?.let { position in minOf(it, current.coerceAtLeast(it))..maxOf(it, current) } == true
            view.setBackgroundColor(when { position == current -> Ui.HIGHLIGHT; inClip -> Color.parseColor("#eadbb5"); else -> Color.TRANSPARENT })
            return view
        }
    }

    // Opening ------------------------------------------------------------------------

    private fun pickDocument() {
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "text/plain", "text/markdown"))
        }, REQUEST_OPEN)
    }

    private fun openUri(uri: Uri) {
        try { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) } catch (e: SecurityException) {}
        status.text = "Opening…"
        io.submit {
            try {
                val loaded = Documents.load(this, uri)
                library.rememberDocument(loaded.key, loaded.name, loaded.uri, loaded.text, loaded.passages.size)
                library.saveDocumentPages(loaded.key, loaded.pages)
                main.post { showDocument(loaded) }
            } catch (e: Throwable) { android.util.Log.w("Runespeak", "background task failed", e); main.post { status.text = "Could not open this file: ${e.message}" } }
        }
    }

    private fun openStored(key: String, position: Int) {
        val row = library.document(key) ?: return
        val text = library.documentText(key) ?: return
        val loaded = OpenDocument(row.name, row.uri, text)
        val download = library.downloadFor(key)
        if (download != null) { openItem(download, if (position >= 0) position else -1) } else {
            showDocument(loaded, position)
        }
    }

    private fun showDocument(loaded: OpenDocument, jump: Int = -1) {
        narrator.stop(); offlineItem = null; doc = loaded
        passages = loaded.passages; pages = library.documentPages(loaded.key) ?: loaded.pages
        current = -1; clipStart = null
        narrator.load(passages)
        title.text = loaded.name.substringBeforeLast(".", loaded.name)
        adapter.notifyDataSetChanged()
        status.text = "${passages.size} sentences. Tap a sentence to start there, or press Play."
        if (jump >= 0) { playFrom(jump); return }
        offerContinue(loaded.key)
    }

    private fun openItem(item: LibraryItem, position: Int) {
        val file = library.audioFile(item)
        if (!file.isFile) { status.text = "This item's audio is missing."; return }
        narrator.stop(); offlineItem = item
        doc = if (item.kind == Library.DOWNLOAD) library.documentText(item.docKey)?.let { OpenDocument(item.docName, item.source, it) } else null
        passages = item.passages.map { it.text }; pages = item.passages.map { it.page }
        current = -1; clipStart = null
        narrator.loadOffline(file, item.passages)
        title.text = item.title
        adapter.notifyDataSetChanged()
        status.text = if (item.kind == Library.DOWNLOAD) "Offline copy: plays with no network and no speech engine." else "Favorite from ${item.docName}"
        if (position >= 0) playFrom(position) else if (item.kind == Library.DOWNLOAD) offerContinue(item.docKey) else playFrom(0)
    }

    // Playback ---------------------------------------------------------------------------

    private fun togglePlay() {
        if (passages.isEmpty()) { pickDocument(); return }
        if (narrator.playing) { narrator.pause(); remember(away = true); pausedAt = System.currentTimeMillis(); return }
        if (offer.visibility == View.VISIBLE) hideOffer() else if (maybeOfferRecap()) return
        if (narrator.paused) narrator.resume() else playFrom(maxOf(0, current))
    }

    private fun playFrom(index: Int) {
        if (index !in passages.indices) return
        pausedAt = null
        narrator.play(index)
    }

    override fun onPassage(index: Int) {
        current = index
        adapter.notifyDataSetChanged()
        val first = list.firstVisiblePosition; val last = list.lastVisiblePosition
        if (index < first || index > last - 1) list.setSelectionFromTop(index, Ui.dp(this, 80))
        if (System.currentTimeMillis() - lastSave > 15_000) remember()
    }

    override fun onState(playing: Boolean) { playButton.text = if (playing) "⏸" else "▶"; playButton.contentDescription = if (playing) "Pause" else "Play" }

    override fun onFinished() {
        status.text = "Finished."
        key()?.let { library.recordProgress(it, passages.size, passages.size); store.savePosition(it, 0, passages.firstOrNull().orEmpty(), docName()) }
    }

    override fun onError(message: String) { status.text = message }

    private fun key(): String? = doc?.key ?: offlineItem?.docKey?.takeIf { offlineItem?.kind == Library.DOWNLOAD }
    private fun docName() = doc?.name ?: offlineItem?.docName.orEmpty()

    private fun remember(away: Boolean = false) {
        val key = key() ?: return
        if (current !in passages.indices) return
        store.savePosition(key, current, passages[current], docName(), away)
        library.recordProgress(key, current, passages.size)
        lastSave = System.currentTimeMillis()
    }

    override fun onPause() {
        super.onPause()
        if (narrator.playing || narrator.paused) { remember(away = true); if (pausedAt == null) pausedAt = System.currentTimeMillis() }
    }

    override fun onResume() {
        super.onResume()
        if (!narrator.playing && narrator.paused) maybeOfferRecap()
    }

    override fun onDestroy() { remember(away = true); narrator.release(); local.shutdown(); super.onDestroy() }

    // Offers: continue and recap -------------------------------------------------------------

    private fun showOffer(message: String, vararg actions: Pair<String, () -> Unit>) {
        offerText.text = message
        offerButtons.removeAllViews()
        for ((label, action) in actions) offerButtons.addView(Ui.button(this, label) { hideOffer(); action() })
        offer.visibility = View.VISIBLE
    }

    private fun hideOffer() { offer.visibility = View.GONE }

    private fun offerContinue(key: String) {
        val entry = store.entry(key) ?: return
        val passage = entry.optInt("passage", 0)
        if (passage <= 0) return
        val at = Recap.locate(passages, passage, entry.optString("text"))
        val settings = Prefs.recap(this)
        val recap = Recap.shouldRecap(store.awaySeconds(key), settings)
        val quote = passages[at].let { if (it.length > 90) it.take(87) + "…" else it }
        showOffer("Continue where you left off: “$quote”",
            "Continue" to { store.markBack(key); startWithRecap(at, recap) }, "Start over" to { playFrom(0) })
    }

    private fun startWithRecap(at: Int, recap: Boolean) {
        val settings = Prefs.recap(this)
        val range = if (recap) Recap.range(passages, at, settings, doc?.text.orEmpty()) else at until at
        if (!range.isEmpty()) announceRecap(at)
        playFrom(if (range.isEmpty()) at else range.first)
    }

    private fun maybeOfferRecap(): Boolean {
        val since = pausedAt ?: return false
        val settings = Prefs.recap(this)
        if (current <= 0 || !Recap.shouldRecap((System.currentTimeMillis() - since) / 1000.0, settings)) return false
        val range = Recap.range(passages, current, settings, doc?.text.orEmpty())
        if (range.isEmpty()) return false
        pausedAt = null
        showOffer("Recap before you resume: " + range.joinToString(" ") { passages[it] },
            "Replay recap" to { playFrom(range.first) }, "Resume" to { narrator.resume() })
        announceRecap(current)
        return true
    }

    /** Extractive recap now; a grounded Live mode summary replaces it if one arrives. */
    private fun announceRecap(at: Int) {
        val settings = Prefs.recap(this)
        notice.text = "Recap: " + Recap.extractive(passages, at, settings, doc?.text.orEmpty())
        if (!settings.summary) return
        val read = passages.take(at).joinToString(" ")
        io.submit { LiveMode.summary(this, read)?.let { text -> main.post { notice.text = "Recap: $text" } } }
    }

    // Bookmarks and Library ------------------------------------------------------------------

    private fun passageMenu(position: Int) {
        val options = arrayListOf("Bookmark this sentence", "Save this sentence to Library",
            if (clipStart == null) "Start a range here" else "End the range here and save", "Save this page to Library", "Save whole document to Library")
        if (LiveMode.configured(this)) options += listOf("Explain this passage", "Define a term…", "Ask about the text…")
        AlertDialog.Builder(this).setTitle(passages[position].take(80)).setItems(options.toTypedArray()) { _, which ->
            when (options[which]) {
                "Bookmark this sentence" -> addBookmark(position)
                "Save this sentence to Library" -> saveClip(position..position)
                "Start a range here" -> { clipStart = position; current = position; adapter.notifyDataSetChanged(); status.text = "Long-press the last sentence of the range." }
                "End the range here and save" -> { val start = clipStart!!; clipStart = null; saveClip(minOf(start, position)..maxOf(start, position)) }
                "Save this page to Library" -> pages.getOrNull(position)?.takeIf { it > 0 }?.let { page ->
                    saveClip(pages.indexOfFirst { it == page }..pages.indexOfLast { it == page }) } ?: saveClip(position..position)
                "Save whole document to Library" -> saveClip(passages.indices)
                "Explain this passage" -> LiveUi.explain(this, passages, position, doc?.text.orEmpty())
                "Define a term…" -> Ui.ask(this, "Define a term", "Term") { LiveUi.define(this, it, passages, position, doc?.text.orEmpty()) }
                "Ask about the text…" -> Ui.ask(this, "Ask about the text", "Question") { LiveUi.ask(this, it, passages, position, doc?.text.orEmpty()) }
            }
        }.show()
    }

    private fun addBookmark(position: Int) {
        val key = key() ?: run { status.text = "Bookmarks need a document."; return }
        Ui.ask(this, "Add bookmark", "Label (optional)") { label ->
            store.addBookmark(key, position, passages[position], label, docName())
            status.text = "Bookmarked: " + Bookmark(position, passages[position], label).title()
        }
    }

    private fun bookmarksDialog() {
        val key = key() ?: run { status.text = "Open a document to use bookmarks."; return }
        val marks = store.bookmarks(key)
        val labels = listOf("Add bookmark at the current sentence") + marks.map { "${it.passage + 1}. ${it.title()}" }
        AlertDialog.Builder(this).setTitle("Bookmarks").setItems(labels.toTypedArray()) { _, which ->
            if (which == 0) { if (current >= 0) addBookmark(current) else status.text = "Play or tap a sentence first." }
            else { val mark = marks[which - 1]; playFrom(Recap.locate(passages, mark.passage, mark.text)) }
        }.setNeutralButton("Remove…") { _, _ ->
            AlertDialog.Builder(this).setTitle("Remove bookmark").setItems(marks.map { it.title() }.toTypedArray()) { _, which ->
                store.removeBookmark(key, marks[which].passage)
            }.show()
        }.show()
    }

    private fun saveClipDialog() {
        if (current < 0) { status.text = "Play or tap a sentence first, then save it."; return }
        saveClip(current..current)
    }

    private fun saveClip(range: IntRange) {
        if (range.isEmpty()) return
        Ui.ask(this, "Save to Library", "Label (optional), tags with #, e.g. Key quote #exam") { answer ->
            val (label, tags) = Ui.splitTags(answer)
            status.text = "Saving ${range.count()} sentence(s)…"
            val item = offlineItem
            io.submit {
                try {
                    val wav = File(cacheDir, "clip-${System.nanoTime()}.wav")
                    val durations: List<Double>
                    if (item != null) {
                        val full = File(cacheDir, "item-${item.id}.wav")
                        durations = item.passages.slice(range).map { it.duration }
                        val (start, end) = Library.span(item.passages.map { it.duration }, range.first, range.last + 1)
                        if (item.format.startsWith("wav")) Wav.cut(library.audioFile(item), wav, start, end)
                        else { Decoder.toWav(library.audioFile(item), full); Wav.cut(full, wav, start, end); full.delete() }
                    } else {
                        val parts = range.map { i -> narrator.partFile(i) ?: File(cacheDir, "part-$i.wav").also { f ->
                            if (!f.isFile) ServerSettings.engine(this, local) {}.synthesize(passages[i], f) } }
                        durations = Wav.combine(parts, wav)
                    }
                    val key = key().orEmpty()
                    val saved = library.add(Library.CLIP, wav, range.mapIndexed { n, i -> Passage(passages[i], durations[n], pages.getOrElse(i) { 0 }) },
                        Prefs.get(this).getString("format", AudioFormats.DEFAULT)!!, key, docName(), doc?.uri ?: item?.source.orEmpty(),
                        range.first, pages.getOrNull(range.first)?.takeIf { it > 0 }, label, tags)
                    wav.delete()
                    main.post { status.text = "Saved to Library: ${saved.title} (${AudioFormats.formatSize(saved.bytes)})" }
                } catch (e: Throwable) { android.util.Log.w("Runespeak", "background task failed", e); main.post { status.text = "Could not save: ${e.message}" } }
            }
        }
    }

    // Save audio ---------------------------------------------------------------------------------

    private fun saveAudio() {
        if (passages.isEmpty()) { status.text = "Open a document first."; return }
        val preset = AudioFormats.preset(Prefs.get(this).getString("format", null))
        val name = Library.slug(docName().substringBeforeLast('.')).ifEmpty { "narration" } + preset.suffix
        startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = preset.mime; putExtra(Intent.EXTRA_TITLE, name)
        }, REQUEST_SAVE)
    }

    private fun writeAudio(target: Uri) {
        val preset = AudioFormats.preset(Prefs.get(this).getString("format", null))
        val item = offlineItem
        if (item != null) {
            io.submit {
                try {
                    val wav = File(cacheDir, "save.wav")
                    if (item.format.startsWith("wav")) library.audioFile(item).copyTo(wav, true) else Decoder.toWav(library.audioFile(item), wav)
                    val size = contentResolver.openOutputStream(target)!!.use { AudioFormats.export(wav, it, preset) }
                    wav.delete()
                    main.post { status.text = "Saved ${preset.short} (${AudioFormats.formatSize(size)})" }
                } catch (e: Throwable) { android.util.Log.w("Runespeak", "background task failed", e); main.post { status.text = "Save failed: ${e.message}" } }
            }
            return
        }
        status.text = "Preparing every sentence for saving…"
        narrator.renderAll({ done, total -> status.text = "Preparing audio: $done of $total" }) { files ->
            if (files == null) return@renderAll
            io.submit {
                try {
                    val wav = File(cacheDir, "save.wav")
                    Wav.combine(files, wav)
                    val size = contentResolver.openOutputStream(target)!!.use { AudioFormats.export(wav, it, preset) }
                    wav.delete()
                    main.post { status.text = "Saved ${preset.short} (${AudioFormats.formatSize(size)})" }
                } catch (e: Throwable) { android.util.Log.w("Runespeak", "background task failed", e); main.post { status.text = "Save failed: ${e.message}" } }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        val uri = data?.data ?: return
        if (result != RESULT_OK) return
        when (request) { REQUEST_OPEN -> openUri(uri); REQUEST_SAVE -> writeAudio(uri) }
    }

    companion object {
        const val EXTRA_ITEM = "item"
        const val EXTRA_DOC = "doc"
        const val EXTRA_POSITION = "position"
        private const val REQUEST_OPEN = 1
        private const val REQUEST_SAVE = 2
    }
}
