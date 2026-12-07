package org.runespeak.lite

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper

/** An opened document: its text, passages and the PDF page each passage starts on. */
class OpenDocument(val name: String, val uri: String, val text: String, pageStarts: List<Int> = emptyList()) {
    val key: String = Text.documentKey(text) ?: ""
    val passages: List<String> = Text.chunks(text)
    val pages: List<Int> = pagesFor(text, passages, pageStarts)

    companion object {
        /** 1-based page for each passage, located in order in the page-joined text (0 if unknown). */
        fun pagesFor(text: String, passages: List<String>, pageStarts: List<Int>): List<Int> {
            if (pageStarts.isEmpty()) return List(passages.size) { 0 }
            var cursor = 0
            return passages.map { passage ->
                val words = passage.split(' ').filter { it.isNotEmpty() }
                val match = if (words.isEmpty()) null else Regex(words.joinToString("\\s+") { Regex.escape(it) }).find(text, cursor)
                val at = match?.range?.first ?: cursor
                if (match != null) cursor = match.range.last + 1
                pageStarts.indexOfLast { it <= at } + 1
            }
        }
    }
}

object Documents {
    fun displayName(context: Context, uri: Uri): String =
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: uri.lastPathSegment ?: "Document"

    fun load(context: Context, uri: Uri): OpenDocument {
        val name = displayName(context, uri)
        val type = context.contentResolver.getType(uri).orEmpty()
        if (type == "application/pdf" || name.endsWith(".pdf", true)) {
            PDFBoxResourceLoader.init(context.applicationContext)
            context.contentResolver.openInputStream(uri)!!.use { input ->
                PDDocument.load(input).use { pdf ->
                    val stripper = PDFTextStripper()
                    val builder = StringBuilder(); val starts = ArrayList<Int>()
                    for (page in 1..pdf.numberOfPages) {
                        stripper.startPage = page; stripper.endPage = page
                        if (builder.isNotEmpty()) builder.append("\n\n")
                        starts += builder.length
                        builder.append(stripper.getText(pdf).trim())
                    }
                    val text = builder.toString()
                    require(text.isNotBlank()) { "This PDF has no text layer (it may be a scan). Scanned PDFs need the desktop app's OCR." }
                    return OpenDocument(name, uri.toString(), text, starts)
                }
            }
        }
        val text = context.contentResolver.openInputStream(uri)!!.use { it.readBytes().toString(Charsets.UTF_8) }
        require(text.isNotBlank()) { "This file has no readable text." }
        return OpenDocument(name, uri.toString(), text)
    }
}
