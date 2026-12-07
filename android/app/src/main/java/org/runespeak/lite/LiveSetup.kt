package org.runespeak.lite

import android.app.Activity
import android.app.AlertDialog

/** Guided setup text for Live mode. */
object LiveSetup {
    const val INTRO = "Ask questions, get explanations and definitions, and AI recaps, answered only from the document and read aloud. " +
        "Live mode talks to a small language model through an OpenAI-compatible or Ollama endpoint. It stays offline when that model runs on this phone."

    private val STEPS = """
        Run a model on this phone (fully offline):
        1. Install Termux from F-Droid.
        2. In Termux: pkg install llama-cpp
        3. Download a small instruct GGUF that fits your phone (about 1 to 2 GB for 1B to 3B models at Q4), and check its SHA-256 against the publisher's.
        4. Start it: llama-server -m model.gguf --host 127.0.0.1 --port 8080
        5. Here, set the endpoint to http://127.0.0.1:8080 and the model name to any label. Runespeak reads the context size from the server.

        Or use a computer on your network running Ollama or llama.cpp:
        set the endpoint to http://<computer>:11434 (Ollama) or :8080 (llama.cpp) and the model name it lists.

        Answers use only the document. When the document does not contain the answer, Live mode says so.
        Without a model, recaps replay the last sentences instead.
    """.trimIndent()

    fun show(activity: Activity) {
        AlertDialog.Builder(activity).setTitle("Live mode setup").setMessage(STEPS).setPositiveButton("OK", null).show()
    }
}
