package org.runespeak.lite

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/** Shared look: the desktop tome's parchment, ink and brass. */
object Ui {
    val PAPER = Color.parseColor("#f2e3c3")
    val INK = Color.parseColor("#392c22")
    val BRASS = Color.parseColor("#a2804b")
    val GREEN = Color.parseColor("#354b3e")
    val HIGHLIGHT = Color.parseColor("#dcc57c")
    val MUTED = Color.parseColor("#795333")

    fun dp(context: Context, value: Int) = (value * context.resources.displayMetrics.density).toInt()

    fun button(context: Context, label: String, description: String = label, primary: Boolean = false, onClick: () -> Unit) =
        Button(context).apply {
            text = label; contentDescription = description; isAllCaps = false; textSize = 16f
            setTextColor(if (primary) Color.parseColor("#fff1cd") else INK)
            background = GradientDrawable().apply {
                cornerRadius = dp(context, 10).toFloat()
                setColor(if (primary) GREEN else Color.parseColor("#dcc395")); setStroke(dp(context, 1), BRASS)
            }
            minHeight = dp(context, 48); minimumHeight = dp(context, 48)
            setPadding(dp(context, 12), 0, dp(context, 12), 0)
            setOnClickListener { onClick() }
        }

    fun label(context: Context, value: String = "", size: Float = 15f, bold: Boolean = false, color: Int = INK) = TextView(context).apply {
        text = value; textSize = size; setTextColor(color); typeface = Typeface.create(Typeface.SERIF, if (bold) Typeface.BOLD else Typeface.NORMAL)
    }

    fun row(context: Context, vararg views: View, weights: Boolean = true) = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        for (view in views) addView(view, LinearLayout.LayoutParams(if (weights) 0 else ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT, if (weights) 1f else 0f).apply { setMargins(dp(context, 3), dp(context, 3), dp(context, 3), dp(context, 3)) })
    }

    fun ask(activity: Activity, title: String, hint: String, initial: String = "", onOk: (String) -> Unit) {
        val input = EditText(activity).apply { setText(initial); this.hint = hint; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES }
        AlertDialog.Builder(activity).setTitle(title).setView(input)
            .setPositiveButton("OK") { _, _ -> onOk(input.text.toString()) }.setNegativeButton("Cancel", null).show()
    }

    /** "Key quote #exam #ch2" -> ("Key quote", [exam, ch2]) */
    fun splitTags(value: String): Pair<String, List<String>> {
        val tags = Regex("#([\\p{L}\\p{N}_-]+)").findAll(value).map { it.groupValues[1] }.toList()
        return value.replace(Regex("\\s*#[\\p{L}\\p{N}_-]+"), "").trim() to tags
    }
}
