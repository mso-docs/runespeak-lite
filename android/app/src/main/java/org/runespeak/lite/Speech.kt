package org.runespeak.lite

import android.content.Context
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

interface SpeechEngine {
    val name: String
    /** Writes 16-bit PCM WAV for [text] to [file]; throws when it cannot. */
    fun synthesize(text: String, file: File)
}

/** Android's built-in text to speech (offline once the system voice is installed). */
class LocalTts(context: Context) : SpeechEngine {
    override val name = "on-device"
    private val ready = CountDownLatch(1)
    @Volatile private var status = TextToSpeech.ERROR
    private val waits = java.util.concurrent.ConcurrentHashMap<String, Pair<CountDownLatch, BooleanArray>>()
    private val tts = TextToSpeech(context.applicationContext) { code -> status = code; ready.countDown() }

    init {
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String) {}
            override fun onDone(id: String) { waits.remove(id)?.let { it.second[0] = true; it.first.countDown() } }
            @Deprecated("Deprecated in Java") override fun onError(id: String) { waits.remove(id)?.first?.countDown() }
            override fun onError(id: String, errorCode: Int) { waits.remove(id)?.first?.countDown() }
        })
    }

    fun available(): Boolean { ready.await(10, TimeUnit.SECONDS); return status == TextToSpeech.SUCCESS }

    override fun synthesize(text: String, file: File) {
        check(available()) { "No on-device voice. Install one in Android Settings > Text-to-speech." }
        val id = "rs-" + System.nanoTime()
        val latch = CountDownLatch(1); val ok = BooleanArray(1)
        waits[id] = latch to ok
        val partial = File(file.path + ".part")
        val code = tts.synthesizeToFile(text, Bundle(), partial, id)
        check(code == TextToSpeech.SUCCESS) { "The on-device voice could not start." }
        check(latch.await(120, TimeUnit.SECONDS) && ok[0] && partial.length() > 44) { "The on-device voice failed on a passage." }
        check(partial.renameTo(file)) { "Could not store audio." }
    }

    fun shutdown() = tts.shutdown()
}

/** The optional Runespeak speech server (docs/SPEECH-SERVER.md), with a bearer token. */
class ServerTts(private val url: String, private val token: String, private val timeoutMs: Int = 20000) : SpeechEngine {
    override val name = "speech server"

    private fun open(path: String, connectMs: Int = 2500): HttpURLConnection =
        (URL(url.trimEnd('/') + path).openConnection() as HttpURLConnection).apply {
            connectTimeout = connectMs; readTimeout = timeoutMs
            setRequestProperty("User-Agent", "runespeak-lite-android")
            if (token.isNotEmpty()) setRequestProperty("Authorization", "Bearer $token")
        }

    fun health(): JSONObject {
        val connection = open("/v1/health")
        try {
            check(connection.responseCode == 200) { reason(connection.responseCode) }
            return JSONObject(connection.inputStream.bufferedReader().readText()).also { check(it.has("sample_rate")) { "Not a Runespeak speech server" } }
        } finally { connection.disconnect() }
    }

    override fun synthesize(text: String, file: File) {
        val connection = open("/v1/tts")
        try {
            connection.requestMethod = "POST"; connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(JSONObject().put("text", text).toString().toByteArray()) }
            check(connection.responseCode == 200) { reason(connection.responseCode) }
            val partial = File(file.path + ".part")
            connection.inputStream.use { input -> partial.outputStream().use { input.copyTo(it) } }
            Wav.info(partial)  // throws if it is not 16-bit PCM WAV
            check(partial.renameTo(file))
        } finally { connection.disconnect() }
    }

    private fun reason(code: Int) = when (code) {
        401, 403 -> "the server refused the token"
        404 -> "this address is not a Runespeak speech server"
        else -> "HTTP $code"
    }
}

/**
 * Server first when configured and reachable, otherwise on-device. A server failure
 * mid-document makes the same passage on-device, so nothing is skipped or repeated.
 */
class FallbackSpeech(private val local: SpeechEngine, private val server: ServerTts?, private val notice: (String) -> Unit) : SpeechEngine {
    @Volatile private var useServer = server != null
    private var probed = false
    override val name get() = if (useServer) "speech server" else "on-device"

    override fun synthesize(text: String, file: File) {
        if (server != null && !probed) {
            probed = true
            useServer = try { server.health(); true } catch (e: Exception) { notice(FALLBACK); false }
        }
        if (useServer && server != null) {
            try { server.synthesize(text, file); return } catch (e: Exception) { useServer = false; notice(FALLBACK) }
        }
        local.synthesize(text, file)
    }

    companion object { const val FALLBACK = "Speech server unreachable. Using the on-device voice." }
}

/** Server settings; the token lives in a private no-backup file readable only by this app. */
object ServerSettings {
    fun tokenFile(context: Context) = File(context.noBackupFilesDir, "speech-server-token")

    fun saveToken(context: Context, token: String) {
        val file = tokenFile(context)
        if (token.isEmpty()) { file.delete(); return }
        file.writeText(token)
        file.setReadable(false, false); file.setReadable(true, true)
        file.setWritable(false, false); file.setWritable(true, true)
    }

    fun token(context: Context) = tokenFile(context).takeIf { it.isFile }?.readText()?.trim().orEmpty()

    fun engine(context: Context, local: SpeechEngine, notice: (String) -> Unit): SpeechEngine {
        val url = Prefs.get(context).getString("server_url", "").orEmpty().trim()
        val server = if (Prefs.get(context).getBoolean("server_on", false) && url.startsWith("http")) ServerTts(url, token(context)) else null
        return FallbackSpeech(local, server, notice)
    }
}

object Prefs {
    fun get(context: Context) = context.getSharedPreferences("runespeak", Context.MODE_PRIVATE)!!
    fun recap(context: Context): RecapSettings {
        val p = get(context)
        return RecapSettings(p.getBoolean("recap", true), p.getInt("recap_sentences", 3), p.getString("recap_mode", "last")!!,
            p.getFloat("recap_after_minutes", 2f).toDouble(), p.getBoolean("recap_summary", false)).clamped()
    }
}
