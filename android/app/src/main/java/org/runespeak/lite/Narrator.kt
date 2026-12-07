package org.runespeak.lite

import android.media.MediaPlayer
import android.media.PlaybackParams
import android.os.Handler
import android.os.Looper
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Plays a document passage by passage. Live: passages are synthesized ahead into WAV
 * files and played one after another. Offline: a downloaded or saved file plays with
 * its stored passage timings, so highlighting works with no speech engine at all.
 */
class Narrator(private val engine: () -> SpeechEngine, private val workDir: File, private val listener: Listener) {
    interface Listener {
        fun onPassage(index: Int)
        fun onState(playing: Boolean)
        fun onFinished()
        fun onError(message: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor()
    private var player: MediaPlayer? = null
    private var passages: List<String> = emptyList()
    private var parts = HashMap<Int, File>()
    private var pending = HashMap<Int, Future<*>>()
    private var offline: Pair<File, List<Double>>? = null
    private var generation = 0
    var index = 0; private set
    var speed = 1.0f
        set(value) { field = value; player?.let { p -> if (p.isPlaying) p.playbackParams = PlaybackParams().setSpeed(value) } }
    val playing get() = player?.isPlaying == true
    var paused = false; private set

    fun load(passages: List<String>, start: Int = 0) {
        stop(); this.passages = passages; offline = null; index = start.coerceIn(0, maxOf(0, passages.size - 1))
        parts.clear(); generation++
        workDir.deleteRecursively(); workDir.mkdirs()
    }

    fun loadOffline(file: File, passages: List<Passage>, start: Int = 0) {
        stop(); this.passages = passages.map { it.text }; offline = file to passages.map { it.duration }
        index = start.coerceIn(0, maxOf(0, passages.size - 1)); generation++
    }

    /** The synthesized WAV for a passage, if ready (used for clips and saving). */
    fun partFile(i: Int): File? = parts[i]?.takeIf { it.isFile }

    fun play(from: Int = index) {
        index = from.coerceIn(0, maxOf(0, passages.size - 1))
        paused = false
        val off = offline
        if (off != null) playOffline(off) else playLive(index)
    }

    fun pause() {
        player?.let { if (it.isPlaying) it.pause() }
        paused = true
        listener.onState(false)
    }

    fun resume() {
        val p = player
        if (p != null && paused) { p.playbackParams = PlaybackParams().setSpeed(speed); p.start(); paused = false; listener.onState(true); if (offline != null) tick() }
        else play(index)
    }

    fun stop() {
        main.removeCallbacksAndMessages(null)
        player?.release(); player = null
        paused = false
        listener.onState(false)
    }

    fun release() { stop(); executor.shutdownNow() }

    private fun prepare(i: Int): Future<*>? {
        if (i !in passages.indices || parts.containsKey(i) || pending.containsKey(i)) return pending[i]
        val gen = generation
        val file = File(workDir, "%05d.wav".format(i))
        val job = executor.submit {
            try {
                if (!file.isFile) engine().synthesize(passages[i], file)
                main.post { if (gen == generation) { parts[i] = file; pending.remove(i); if (index == i && player == null && !paused) playLive(i) } }
            } catch (e: Exception) {
                main.post { if (gen == generation) { pending.remove(i); listener.onError(e.message ?: "Speech failed") } }
            }
        }
        pending[i] = job
        return job
    }

    private fun playLive(i: Int) {
        if (i !in passages.indices) { player?.release(); player = null; paused = false; listener.onState(false); listener.onFinished(); return }
        index = i
        listener.onPassage(i)
        for (ahead in i..minOf(passages.size - 1, i + 2)) prepare(ahead)
        val file = parts[i] ?: return   // starts when synthesis posts back
        player?.release()
        player = MediaPlayer().apply {
            setDataSource(file.path); prepare()
            playbackParams = PlaybackParams().setSpeed(speed)
            setOnCompletionListener { if (!paused) { player?.release(); player = null; playLive(i + 1) } }
            start()
        }
        listener.onState(true)
    }

    private fun playOffline(off: Pair<File, List<Double>>) {
        player?.release()
        player = MediaPlayer().apply {
            setDataSource(off.first.path); prepare()
            seekTo((Library.span(off.second, 0, index).second * 1000).toInt())
            playbackParams = PlaybackParams().setSpeed(speed)
            // this@Narrator: a bare stop() here would be MediaPlayer.stop() and leave the UI showing Pause.
            setOnCompletionListener { this@Narrator.stop(); listener.onPassage(passages.size - 1); listener.onFinished() }
            start()
        }
        listener.onState(true)
        listener.onPassage(index)
        tick()
    }

    private fun tick() {
        val p = player ?: return
        val off = offline ?: return
        if (!p.isPlaying) return
        val seconds = p.currentPosition / 1000.0
        var elapsed = 0.0; var at = off.second.size - 1
        for ((n, d) in off.second.withIndex()) { if (seconds < elapsed + d) { at = n; break }; elapsed += d }
        if (at != index) { index = at; listener.onPassage(at) }
        main.postDelayed({ tick() }, 150)
    }

    /** Synthesizes every passage (for Save); progress on the main thread. */
    fun renderAll(onProgress: (Int, Int) -> Unit, onDone: (List<File>?) -> Unit) {
        val gen = generation
        executor.submit {
            try {
                val files = passages.indices.map { i ->
                    val file = File(workDir, "%05d.wav".format(i))
                    if (!file.isFile) engine().synthesize(passages[i], file)
                    main.post { if (gen == generation) parts[i] = file; onProgress(i + 1, passages.size) }
                    file
                }
                main.post { onDone(files) }
            } catch (e: Throwable) { android.util.Log.w("Runespeak", "background task failed", e); main.post { listener.onError(e.message ?: "Speech failed"); onDone(null) } }
        }
    }
}
