package org.runespeak.lite

import android.app.Activity
import android.os.Bundle
import android.text.InputType
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import java.util.concurrent.Executors

/** Speech engine, resume and recap, and Live mode settings. */
class SettingsActivity : Activity() {
    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        val p = Prefs.get(this)
        val pad = Ui.dp(this, 14)
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad, pad, pad) }
        fun section(name: String) = column.addView(Ui.label(this, name, 18f, bold = true).apply { setPadding(0, pad, 0, 4) })
        fun field(hint: String, value: String, type: Int = InputType.TYPE_CLASS_TEXT) = EditText(this).apply {
            column.addView(Ui.label(this@SettingsActivity, hint, 13f, color = Ui.MUTED)); this.hint = hint; setText(value); inputType = type; setSingleLine() }.also { column.addView(it) }
        fun check(label: String, value: Boolean) = CheckBox(this).apply { text = label; isChecked = value }.also { column.addView(it) }

        section("Speech engine")
        column.addView(Ui.label(this, "On-device text to speech is the default and works offline. An optional Runespeak speech server is used when reachable; " +
            "if it drops, the same sentence continues on-device.", 14f, color = Ui.MUTED))
        val serverOn = check("Use a Runespeak speech server when reachable", p.getBoolean("server_on", false))
        val serverUrl = field("Server URL, for example http://192.168.1.20:8766", p.getString("server_url", "").orEmpty(), InputType.TYPE_TEXT_VARIATION_URI)
        val token = field(if (ServerSettings.token(this).isNotEmpty()) "Token saved (leave blank to keep)" else "Token (optional)", "",
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)
        val testResult = Ui.label(this, "", 14f, color = Ui.MUTED)
        column.addView(Ui.button(this, "Test connection") {
            testResult.text = "Testing…"
            val url = serverUrl.text.toString().trim(); val secret = token.text.toString().ifEmpty { ServerSettings.token(this) }
            Executors.newSingleThreadExecutor().submit {
                val verdict = try { val info = ServerTts(url, secret).health(); "Connected: ${info.optString("model", "speech model")} at ${info.optInt("sample_rate")} Hz." }
                    catch (e: Exception) { "Not reachable: ${e.message}" }
                runOnUiThread { testResult.text = verdict }
            }
        })
        column.addView(testResult)

        section("Resume and recap")
        val recap = check("Offer a recap before resuming", p.getBoolean("recap", true))
        val sentences = field("Recap length (sentences, 1 to 10)", p.getInt("recap_sentences", 3).toString(), InputType.TYPE_CLASS_NUMBER)
        val minutes = field("Only after away for at least (minutes)", p.getFloat("recap_after_minutes", 2f).toString(), InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL)
        val mode = RadioGroup(this).apply {
            addView(RadioButton(this@SettingsActivity).apply { text = "Replay the last sentences"; id = 1; isChecked = p.getString("recap_mode", "last") != "paragraph" })
            addView(RadioButton(this@SettingsActivity).apply { text = "Replay the paragraph opening"; id = 2; isChecked = p.getString("recap_mode", "last") == "paragraph" })
        }.also { column.addView(it) }
        val summary = check("Add a 1 to 2 sentence AI summary from Live mode (falls back to the replay)", p.getBoolean("recap_summary", false))

        section("Live mode")
        column.addView(Ui.label(this, LiveSetup.INTRO, 14f, color = Ui.MUTED))
        val liveOn = check("Turn on Live mode", p.getBoolean("live_on", false))
        val liveUrl = field("Model endpoint (OpenAI-compatible or Ollama), for example http://127.0.0.1:8080", p.getString("live_url", "").orEmpty(), InputType.TYPE_TEXT_VARIATION_URI)
        val liveModel = field("Model name as the endpoint knows it", p.getString("live_model", "").orEmpty())
        val liveContext = field("Context size in tokens (blank: read it from the runtime)", p.getInt("live_context", 0).takeIf { it > 0 }?.toString().orEmpty(), InputType.TYPE_CLASS_NUMBER)
        column.addView(Ui.button(this, "Setup guide") { LiveSetup.show(this) })

        column.addView(Ui.button(this, "Save", primary = true) {
            p.edit().putBoolean("server_on", serverOn.isChecked).putString("server_url", serverUrl.text.toString().trim())
                .putBoolean("recap", recap.isChecked).putInt("recap_sentences", sentences.text.toString().toIntOrNull()?.coerceIn(1, 10) ?: 3)
                .putFloat("recap_after_minutes", minutes.text.toString().toFloatOrNull()?.coerceIn(0f, 1440f) ?: 2f)
                .putString("recap_mode", if (mode.checkedRadioButtonId == 2) "paragraph" else "last").putBoolean("recap_summary", summary.isChecked)
                .putBoolean("live_on", liveOn.isChecked).putString("live_url", liveUrl.text.toString().trim()).putString("live_model", liveModel.text.toString().trim())
                .putInt("live_context", liveContext.text.toString().toIntOrNull() ?: 0).apply()
            if (token.text.isNotEmpty()) ServerSettings.saveToken(this, token.text.toString().trim())
            finish()
        })
        column.addView(Ui.button(this, "Forget the server token") { ServerSettings.saveToken(this, ""); token.hint = "Token (optional)" })
        setContentView(ScrollView(this).apply { setBackgroundColor(Ui.PAPER); fitsSystemWindows = true; addView(column) })
    }
}
