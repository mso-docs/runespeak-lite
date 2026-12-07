package org.runespeak.lite

import org.json.JSONArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin

class CoreTest {
    @get:Rule val folder = TemporaryFolder()

    private fun tone(file: File, rate: Int = 24000, seconds: Double = 2.0) =
        Wav.write(file, rate, ShortArray((rate * seconds).toInt()) { (0.5 * sin(2 * PI * 300 * it / rate) * 32767).toInt().toShort() })

    @Test fun unicodeSpacesCollapseLikePython() {
        assertEquals("a b c d e f g", Text.normalize("a\u00a0b\u2003c\u001cd\u0085e\u3000f\u000bg"))
    }

    @Test fun sourcesAvoidRegexFlagsAndroidRejects() {
        // Android's ICU regex engine throws on the JVM-only (?U) flag, which unit tests on the JVM would not catch.
        val offenders = java.io.File("src/main/java").walk().filter { it.extension == "kt" && it.readText().contains("(?U)") }.toList()
        assertEquals(emptyList<java.io.File>(), offenders)
    }

    @Test fun passagesAndKeysMatchTheDesktopApp() {
        val cases = JSONArray(javaClass.getResource("/parity.json")!!.readText())
        for (i in 0 until cases.length()) {
            val case = cases.getJSONObject(i)
            val expected = case.getJSONArray("chunks").let { a -> (0 until a.length()).map { a.getString(it) } }
            assertEquals(expected, Text.chunks(case.getString("text")))
            assertEquals(case.getString("content_hash"), Text.documentKey(case.getString("text")))
        }
        assertNull(Text.documentKey(" \n "))
    }

    @Test fun presetsAndEstimates() {
        assertEquals(listOf(64, 96, 128, 192), AudioFormats.PRESETS.filter { it.container == "mp3" }.map { it.kbps })
        assertEquals(listOf(16000, 22050, 24000, 44100), AudioFormats.PRESETS.filter { it.container == "wav" }.map { it.sampleRate })
        assertEquals("mp3-96", AudioFormats.preset("unknown").key)
        assertEquals("MP3 96 kbps mono (about 720 KB/min)", AudioFormats.preset("mp3-96").menuLabel())
        assertEquals("about 5.3 MB/min", AudioFormats.preset("wav-44k").sizeHint())
        assertEquals(48000, AudioFormats.mp3Rate(24000, 192))
        assertEquals(24000, AudioFormats.mp3Rate(24000, 64))
        assertEquals(44100, AudioFormats.mp3Rate(22050, 192))
    }

    @Test fun wavPresetsResampleExactly() {
        val source = folder.newFile("s.wav"); tone(source)
        for (preset in AudioFormats.PRESETS.filter { it.container == "wav" }) {
            val out = ByteArrayOutputStream()
            val size = AudioFormats.export(source, out, preset)
            val file = folder.newFile("${preset.key}.wav").apply { writeBytes(out.toByteArray()) }
            assertEquals(size, file.length())
            Wav.open(file).use { wav ->
                assertEquals(preset.sampleRate, wav.rate)
                assertEquals(preset.sampleRate!! * 2L, wav.frames)
                val samples = wav.monoBlocks().flatMap { it.asSequence() }.toList()
                var worst = 0.0
                for (n in wav.rate / 10 until samples.size - wav.rate / 10) worst = maxOf(worst, abs(samples[n] - 0.5 * sin(2 * PI * 300 * n / wav.rate)))
                assertTrue("${preset.key} error $worst", worst < 0.01)
            }
        }
    }

    @Test fun mp3ExportFeedsTheEncoderAtTheMpegRate() {
        val source = folder.newFile("s.wav"); tone(source)
        var opened: Pair<Int, Int>? = null; var samples = 0
        val fake = { rate: Int, kbps: Int -> opened = rate to kbps; object : FrameEncoder {
            override fun encode(pcm: ShortArray): ByteArray { samples += pcm.size; return ByteArray(pcm.size / 10) }
            override fun flush() = ByteArray(3)
            override fun close() {}
        } }
        AudioFormats.export(source, ByteArrayOutputStream(), AudioFormats.preset("mp3-192"), fake)
        assertEquals(48000 to 192, opened)
        assertEquals(96000, samples)
    }

    @Test fun combineAndCut() {
        val a = folder.newFile("a.wav"); val b = folder.newFile("b.wav"); tone(a, seconds = 1.0); tone(b, seconds = 0.5)
        val both = folder.newFile("ab.wav")
        val durations = Wav.combine(listOf(a, b), both)
        assertEquals(listOf(1.0, 0.5), durations)
        assertEquals(36000L, Wav.open(both).use { it.frames })
        val cut = folder.newFile("cut.wav")
        Wav.cut(both, cut, 0.5, 1.25)
        assertEquals(18000L, Wav.open(cut).use { it.frames })
        assertEquals(1.0 to 1.5, Library.span(durations, 1, 2))
    }

    @Test fun recapRangesAndThreshold() {
        val passages = listOf("First one.", "Second one.", "Third one.", "Fourth one.", "Fifth one.")
        val source = "First one. Second one.\n\nThird one. Fourth one. Fifth one."
        val last = RecapSettings(sentences = 2)
        assertEquals(2 until 4, Recap.range(passages, 4, last))
        assertEquals("Third one. Fourth one.", Recap.extractive(passages, 4, last))
        assertEquals(2, Recap.paragraphStart(source, passages, 4))
        assertEquals("Third one.", Recap.extractive(passages, 4, RecapSettings(sentences = 1, mode = "paragraph"), source))
        assertFalse(Recap.shouldRecap(119.0, RecapSettings()))
        assertTrue(Recap.shouldRecap(121.0, RecapSettings()))
        assertFalse(Recap.shouldRecap(999.0, RecapSettings(recap = false)))
        assertEquals(4, Recap.locate(listOf("New.") + passages, 3, "Fourth one."))
        assertEquals("Again.\nEnd.", Recap.textFromPassage("Again.\n\nMiddle.  Again.\nEnd.", listOf("Again.", "Middle.", "Again.", "End."), 2))
    }

    @Test fun summariesMustStayGrounded() {
        val read = "Mara lit the lamps along the harbor road. The storm had taken three boats that spring."
        assertTrue(Recap.faithful("Mara lit the harbor lamps after a storm took three boats.", read))
        assertFalse(Recap.faithful("Mara met Captain Ortega by the harbor.", read))
        assertFalse(Recap.faithful("The storm took 7 boats.", read))
        assertFalse(Recap.faithful("One. Two. Three.", read))
    }

    @Test fun resumeStorePositionsAndBookmarks() {
        var now = 1_000_000L
        val file = File(folder.root, "resume.json")
        val store = ResumeStore(file) { now }
        store.savePosition("k", 7, "Seventh.", "book.pdf", away = true)
        now += 300_000
        val again = ResumeStore(file) { now }
        assertEquals(7, again.entry("k")!!.getInt("passage"))
        assertEquals(300.0, again.awaySeconds("k")!!, 0.001)
        again.addBookmark("k", 9, "Ninth.", "Big idea"); again.addBookmark("k", 2, "Second."); again.addBookmark("k", 9, "Ninth.", "Renamed")
        assertEquals(listOf(2, 9), ResumeStore(file) { now }.bookmarks("k").map { it.passage })
        assertEquals("Renamed", again.bookmarks("k")[1].title())
        again.removeBookmark("k", 2)
        assertEquals(listOf(9), again.bookmarks("k").map { it.passage })
        again.markBack("k")
        assertFalse(ResumeStore(file) { now }.entry("k")!!.has("away"))
    }

    @Test fun pagesAreMappedToPassages() {
        val text = "Page one text. More words here.\n\nPage two starts. And ends."
        val passages = Text.chunks(text)
        assertEquals(listOf(1, 2), OpenDocument.pagesFor(text, passages, listOf(0, text.indexOf("Page two"))).distinct())
    }

    @Test fun liveExcerptsStayWithinBudgetAndNearThePassage() {
        val passages = (0 until 50).map { "Sentence number $it." }
        val around = LiveMode.excerpt(passages, 25, 100)
        assertTrue(around.contains("Sentence number 25.")); assertTrue(around.length < 140)
        val readOnly = LiveMode.excerpt(passages, 25, 10_000, readOnly = true)
        assertFalse(readOnly.contains("number 26."))
        assertTrue(LiveMode.groundedPrompt("Q", "DOC")[0].second.contains(LiveMode.NOT_IN_TEXT))
    }

    @Test fun tagsSplit() {
        assertEquals("Key quote" to listOf("exam", "ch2"), Ui.splitTags("Key quote #exam #ch2"))
    }
}
