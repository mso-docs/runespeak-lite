package org.runespeak.lite

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.media.MediaPlayer
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView

/** Favorites, offline downloads and documents with read checkmarks and storage used. */
class LibraryActivity : Activity() {
    private lateinit var library: Library
    private lateinit var query: EditText
    private lateinit var storage: TextView
    private var view = "all"
    private var rows: List<Any> = emptyList()
    private val adapter = RowAdapter()
    private var exporting: LibraryItem? = null
    private val refreshListener = { refresh() }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        library = Library.get(this)
        val pad = Ui.dp(this, 10)
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Ui.PAPER); setPadding(pad, pad, pad, pad); fitsSystemWindows = true }
        root.addView(Ui.label(this, "Library", 22f, bold = true))
        query = EditText(this).apply {
            hint = "Search text, labels and #tags"; setSingleLine()
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) = refresh()
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        root.addView(query)
        val tabs = RadioGroup(this).apply { orientation = RadioGroup.HORIZONTAL }
        for ((label, value) in listOf("All" to "all", "Favorites" to Library.CLIP, "Offline" to Library.DOWNLOAD, "Documents" to "documents")) {
            tabs.addView(RadioButton(this).apply { text = label; id = View.generateViewId(); isChecked = value == view; setOnClickListener { view = value; refresh() } })
        }
        root.addView(tabs)
        storage = Ui.label(this, "", 13f, color = Ui.MUTED)
        root.addView(storage)
        root.addView(ListView(this).apply {
            adapter = this@LibraryActivity.adapter
            setOnItemClickListener { _, _, position, _ -> open(rows[position]) }
            setOnItemLongClickListener { _, _, position, _ -> menu(rows[position]); true }
        }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    override fun onResume() { super.onResume(); Downloads.addListener(refreshListener); refresh() }
    override fun onPause() { Downloads.removeListener(refreshListener); super.onPause() }

    private fun refresh() {
        rows = when (view) {
            "documents" -> library.documents().filter { query.text.isBlank() || it.name.contains(query.text, true) }
            "all" -> library.items(query.text.toString())
            else -> library.items(query.text.toString(), view)
        }
        val total = library.storageBytes(); val offline = library.storageBytes(Library.DOWNLOAD)
        storage.text = "Storage used: ${if (total > 0) AudioFormats.formatSize(total) else "0 KB"} (offline downloads ${if (offline > 0) AudioFormats.formatSize(offline) else "0 KB"})"
        adapter.notifyDataSetChanged()
    }

    private fun open(row: Any) {
        when (row) {
            is LibraryItem -> startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_ITEM, row.id)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            is DocumentRow -> startActivity(Intent(this, MainActivity::class.java).putExtra(MainActivity.EXTRA_DOC, row.key)
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
        }
    }

    private fun menu(row: Any) {
        if (row is DocumentRow) {
            val options = listOf(if (row.finished) "Mark as unread" else "Mark as finished", "Remove from list")
            AlertDialog.Builder(this).setTitle(row.name).setItems(options.toTypedArray()) { _, which ->
                if (which == 0) library.setFinished(row.key, !row.finished) else library.forgetDocument(row.key)
                refresh()
            }.show()
            return
        }
        val item = row as LibraryItem
        val options = listOf("Play", "Go to source", "Rename…", "Export audio and text…", "Delete")
        AlertDialog.Builder(this).setTitle(item.title).setItems(options.toTypedArray()) { _, which ->
            when (which) {
                0 -> open(item)
                1 -> if (library.document(item.docKey) != null) startActivity(Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_DOC, item.docKey).putExtra(MainActivity.EXTRA_POSITION, item.position)
                    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)) else toast("The source document is not on this device.")
                2 -> Ui.ask(this, "Rename", "Label and #tags", item.label + item.tags.joinToString("") { " #$it" }) {
                    val (label, tags) = Ui.splitTags(it); library.rename(item.id, label, tags); refresh() }
                3 -> { exporting = item; startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQUEST_EXPORT) }
                4 -> AlertDialog.Builder(this).setMessage("Delete “${item.title}” and its audio?")
                    .setPositiveButton("Delete") { _, _ -> library.delete(item.id); refresh() }.setNegativeButton("Cancel", null).show()
            }
        }.show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(request: Int, result: Int, data: Intent?) {
        super.onActivityResult(request, result, data)
        val tree = data?.data ?: return
        val item = exporting ?: return
        if (request != REQUEST_EXPORT || result != RESULT_OK) return
        try {
            val folder = DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree))
            val stem = Library.slug(item.title).take(80).ifEmpty { "item-${item.id}" }
            val audioName = stem + "." + library.audioFile(item).extension
            val audio = DocumentsContract.createDocument(contentResolver, folder, if (audioName.endsWith("mp3")) "audio/mpeg" else "audio/wav", audioName)!!
            contentResolver.openOutputStream(audio)!!.use { out -> library.audioFile(item).inputStream().use { it.copyTo(out) } }
            val notes = DocumentsContract.createDocument(contentResolver, folder, "text/markdown", "$stem.md")!!
            contentResolver.openOutputStream(notes)!!.use { it.write(library.markdown(item, audioName).toByteArray()) }
            toast("Exported $audioName and $stem.md")
        } catch (e: Exception) { toast("Export failed: ${e.message}") }
    }

    private fun toast(message: String) = android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()

    inner class RowAdapter : BaseAdapter() {
        override fun getCount() = rows.size
        override fun getItem(position: Int) = rows[position]
        override fun getItemId(position: Int) = position.toLong()
        override fun getView(position: Int, convert: View?, parent: ViewGroup?): View {
            val row = rows[position]
            val context = this@LibraryActivity
            val titleView = Ui.label(context, "", 16f, bold = true)
            val detail = Ui.label(context, "", 13f, color = Ui.MUTED)
            val text = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; addView(titleView); addView(detail) }
            val layout = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, Ui.dp(context, 6), 0, Ui.dp(context, 6)) }
            val check = Ui.label(context, "", 20f, color = Ui.GREEN).apply { minWidth = Ui.dp(context, 28) }
            layout.addView(check)
            layout.addView(text, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            when (row) {
                is LibraryItem -> {
                    titleView.text = (if (row.kind == Library.DOWNLOAD) "⬇ " else "★ ") + row.title + row.tags.joinToString("") { " #$it" }
                    val seconds = row.seconds.toInt()
                    detail.text = listOfNotNull(row.docName.takeIf { it.isNotEmpty() }, row.page?.let { "p. $it" },
                        "%d:%02d".format(seconds / 60, seconds % 60), AudioFormats.formatSize(row.bytes), AudioFormats.preset(row.format).short).joinToString(" · ")
                    if (row.kind == Library.DOWNLOAD) check.text = if (library.document(row.docKey)?.finished == true) "✓" else ""
                }
                is DocumentRow -> {
                    titleView.text = row.name
                    check.text = if (row.finished) "✓" else ""
                    val download = library.downloadFor(row.key)
                    val state = Downloads.state(row.key)
                    detail.text = buildString {
                        append(if (row.finished) "Finished" else "${(row.fraction * 100).toInt()}% read")
                        when {
                            download != null -> append(" · offline, ${AudioFormats.formatSize(download.bytes)}")
                            state?.running == true -> append(if (state.done >= state.total) " · encoding audio…" else " · downloading ${state.done} of ${state.total}")
                            state != null -> append(" · ${state.message} at ${state.done} of ${state.total}")
                        }
                    }
                    if (state?.running == true) {
                        text.addView(ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply { max = state.total; progress = state.done })
                    }
                    val action = when {
                        download != null -> Ui.button(context, "🗑", "Remove offline copy, ${AudioFormats.formatSize(download.bytes)}") {
                            val freed = Downloads.remove(context, row.key); toast("Freed ${AudioFormats.formatSize(freed)}"); refresh() }
                        state?.running == true -> Ui.button(context, "✕", "Cancel download") { Downloads.cancel(row.key) }
                        else -> Ui.button(context, "⬇", if (state != null) "Resume download" else "Download for offline") { Downloads.start(context, row.key) }
                    }
                    layout.addView(action)
                }
            }
            return layout
        }
    }

    companion object { private const val REQUEST_EXPORT = 3 }
}
