package org.runespeak.lite

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * Live mode: questions, explanations, definitions and recap summaries grounded only in
 * the document. Model-agnostic: any OpenAI-compatible or Ollama endpoint (a llama.cpp
 * server on this phone or your network counts). The context size comes from the runtime
 * when it reports one, otherwise from the user's setting; nothing is assumed.
 */
object LiveMode {
    const val NOT_IN_TEXT = "The document does not say."
    private const val CHARS_PER_TOKEN = 3   // conservative for budgeting excerpt length

    fun configured(context: Context): Boolean {
        val p = Prefs.get(context)
        return p.getBoolean("live_on", false) && p.getString("live_url", "").orEmpty().startsWith("http") && p.getString("live_model", "").orEmpty().isNotBlank()
    }

    private fun endpoint(context: Context) = Prefs.get(context).getString("live_url", "").orEmpty().trim().trimEnd('/')
    private fun model(context: Context) = Prefs.get(context).getString("live_model", "").orEmpty().trim()

    /** Context size: user setting if given, else what the runtime reports, else null. */
    fun contextTokens(context: Context): Int? {
        Prefs.get(context).getInt("live_context", 0).takeIf { it > 0 }?.let { return it }
        val base = endpoint(context).removeSuffix("/v1")
        // Ollama: POST /api/show reports "<arch>.context_length" in model_info.
        try {
            val reply = post("$base/api/show", JSONObject().put("model", model(context)), 4000)
            val info = reply.optJSONObject("model_info")
            info?.keys()?.asSequence()?.firstOrNull { it.endsWith(".context_length") }?.let { return info.getInt(it) }
        } catch (e: Exception) {}
        // llama.cpp server: GET /props reports default_generation_settings.n_ctx.
        try {
            val connection = URL("$base/props").openConnection() as HttpURLConnection
            connection.connectTimeout = 3000; connection.readTimeout = 4000
            val json = JSONObject(connection.inputStream.bufferedReader().readText())
            json.optJSONObject("default_generation_settings")?.optInt("n_ctx", 0)?.takeIf { it > 0 }?.let { return it }
        } catch (e: Exception) {}
        return null
    }

    fun excerpt(passages: List<String>, position: Int, budgetChars: Int, readOnly: Boolean = false): String {
        // Grow outward from the passage (or backward only, for "read so far"), within the budget.
        val chosen = sortedSetOf(position.coerceIn(0, maxOf(0, passages.size - 1)))
        var used = passages.getOrNull(chosen.first())?.length ?: 0
        var back = chosen.first() - 1; var ahead = chosen.first() + 1
        while (used < budgetChars && (back >= 0 || (!readOnly && ahead < passages.size))) {
            if (back >= 0) { used += passages[back].length + 1; chosen += back; back-- }
            if (!readOnly && ahead < passages.size && used < budgetChars) { used += passages[ahead].length + 1; chosen += ahead; ahead++ }
        }
        return chosen.joinToString(" ") { passages[it] }
    }

    fun groundedPrompt(task: String, excerpt: String) = listOf(
        "system" to ("You help a listener understand a document. Use ONLY the DOCUMENT text below. " +
            "If the answer is not in the DOCUMENT, reply exactly: \"$NOT_IN_TEXT\" Do not use outside knowledge, " +
            "do not guess, and keep answers under 80 words.\n\nDOCUMENT:\n$excerpt"),
        "user" to task)

    fun complete(context: Context, messages: List<Pair<String, String>>, maxTokens: Int = 200): String {
        val body = JSONObject().put("model", model(context)).put("temperature", 0).put("max_tokens", maxTokens)
            .put("messages", JSONArray().apply { messages.forEach { (role, content) -> put(JSONObject().put("role", role).put("content", content)) } })
        val url = endpoint(context).let { if (it.endsWith("/v1")) "$it/chat/completions" else "$it/v1/chat/completions" }
        val reply = post(url, body, 120_000)
        val text = reply.getJSONArray("choices").getJSONObject(0).getJSONObject("message").getString("content")
        return Text.normalize(text.replace(Regex("(?s)<think>.*?</think>"), ""))
    }

    fun ask(context: Context, task: String, passages: List<String>, position: Int): String {
        val tokens = contextTokens(context) ?: error("Set the model's context size in Settings > Live mode (the runtime did not report it).")
        val budget = maxOf(1000, (tokens - 600) * CHARS_PER_TOKEN)
        return complete(context, groundedPrompt(task, excerpt(passages, position, budget)))
    }

    /** 1 to 2 sentence summary of text already read, or null (caller keeps the extractive recap). */
    fun summary(context: Context, readText: String): String? {
        if (!configured(context) || readText.isBlank()) return null
        return try {
            val tokens = contextTokens(context) ?: return null
            val text = readText.takeLast(maxOf(1000, (tokens - 400) * CHARS_PER_TOKEN))
            complete(context, listOf("system" to "Summarize ONLY the passage you are given in one or two short sentences. " +
                "Do not add names, numbers, events or conclusions that are not in it. Do not guess what happens next.", "user" to text), 120)
                .takeIf { Recap.faithful(it, text) }
        } catch (e: Exception) { null }
    }

    private fun post(url: String, body: JSONObject, timeout: Int): JSONObject {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 3000; connection.readTimeout = timeout
            connection.requestMethod = "POST"; connection.doOutput = true
            connection.setRequestProperty("Content-Type", "application/json")
            connection.outputStream.use { it.write(body.toString().toByteArray()) }
            check(connection.responseCode == 200) { "Model endpoint returned HTTP ${connection.responseCode}" }
            return JSONObject(connection.inputStream.bufferedReader().readText())
        } finally { connection.disconnect() }
    }
}

/** Dialogs for Live mode answers, read aloud with the on-device voice. */
object LiveUi {
    private val io = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private var voice: TextToSpeech? = null

    fun explain(activity: Activity, passages: List<String>, position: Int, text: String) =
        run(activity, "Explain", "Explain this passage in plain words: \"${passages[position]}\"", passages, position)

    fun define(activity: Activity, term: String, passages: List<String>, position: Int, text: String) =
        run(activity, "Define “$term”", "What does \"$term\" mean in this document? Use only how the document uses it.", passages, position)

    fun ask(activity: Activity, question: String, passages: List<String>, position: Int, text: String) =
        run(activity, "Answer", question, passages, position)

    private fun run(activity: Activity, title: String, task: String, passages: List<String>, position: Int) {
        val dialog = AlertDialog.Builder(activity).setTitle(title).setMessage("Thinking (on your model, using only this document)…")
            .setNegativeButton("Close") { _, _ -> voice?.stop() }.show()
        io.submit {
            val answer = try { LiveMode.ask(activity, task, passages, position) } catch (e: Exception) { "Live mode is unavailable: ${e.message}" }
            main.post {
                dialog.setMessage(answer)
                speak(activity, answer)
            }
        }
    }

    private fun speak(context: Context, text: String) {
        val existing = voice
        if (existing != null) { existing.speak(text, TextToSpeech.QUEUE_FLUSH, null, "live"); return }
        voice = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) voice?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "live")
        }
    }
}
