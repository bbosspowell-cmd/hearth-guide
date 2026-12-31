package com.hearth.files

import android.app.Activity
import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.StateListDrawable
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

object C {
    val bg = Color.parseColor("#14171C"); val rail = Color.parseColor("#1B2027"); val raised = Color.parseColor("#262C35")
    val ink = Color.parseColor("#F4EFE6"); val dim = Color.parseColor("#A3ABB6"); val focus = Color.parseColor("#F4EFE6")
    val onFocus = Color.parseColor("#14171C"); val onFocusDim = Color.parseColor("#4A515B"); val ember = Color.parseColor("#F0A04B"); val emberDark = Color.parseColor("#8A4708")
}
private val FOCUSED = intArrayOf(android.R.attr.state_focused)
private val ANY = intArrayOf()
fun Context.dp(v: Int) = (v * resources.displayMetrics.density + .5f).toInt()
fun tint(normal: Int, focused: Int) = ColorStateList(arrayOf(FOCUSED, ANY), intArrayOf(focused, normal))
fun Context.round(color: Int, r: Int = 8) = GradientDrawable().apply { setColor(color); cornerRadius = dp(r).toFloat() }
fun Context.focusBg(normal: Int = Color.TRANSPARENT, r: Int = 8) = StateListDrawable().apply { addState(FOCUSED, round(C.focus, r)); addState(ANY, round(normal, r)) }

fun Context.text(s: CharSequence, sp: Float = 16f, color: Int = C.ink, bold: Boolean = false, lines: Int = 0) = TextView(this).apply {
    text = s; textSize = sp; setTextColor(color); if (bold) setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL))
    if (lines > 0) { maxLines = lines; ellipsize = TextUtils.TruncateAt.END }
}
fun Context.icon(res: Int, size: Int = 22, tint: ColorStateList? = null) = ImageView(this).apply {
    setImageResource(res); imageTintList = tint; layoutParams = LinearLayout.LayoutParams(dp(size), dp(size))
}
fun lp(w: Int, h: Int, weight: Float = 0f, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) = LinearLayout.LayoutParams(w, h, weight).apply { setMargins(l, t, r, b) }
const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

/** A focusable row with an icon and label, used in the side menu, toolbar and panels. */
fun Context.pill(ic: Int, label: String, sub: String? = null, normal: Int = Color.TRANSPARENT, click: () -> Unit) = LinearLayout(this).apply {
    gravity = Gravity.CENTER_VERTICAL; isFocusable = true; isClickable = true; background = focusBg(normal)
    setPadding(dp(12), dp(8), dp(14), dp(8))
    if (ic != 0) addView(icon(ic, 20, tint(C.ember, C.emberDark)).apply { isDuplicateParentStateEnabled = true })
    addView(LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL; isDuplicateParentStateEnabled = true
        addView(text(label, 15f, lines = if (sub == null) 1 else 2).apply { setTextColor(tint(C.ink, C.onFocus)); isDuplicateParentStateEnabled = true; tag = "label" })
        if (sub != null) addView(text(sub, 12f, lines = 2).apply { setTextColor(tint(C.dim, C.onFocusDim)); isDuplicateParentStateEnabled = true; tag = "sub" })
    }, lp(WRAP, WRAP, l = if (ic != 0) dp(12) else 0))
    setOnClickListener { click() }
}

/** [stay] keeps the panel open after choosing it. */
class Action(val icon: Int, val label: String, val sub: String? = null, val stay: Boolean = false, val run: () -> Unit)

object Sheets {
    private fun panel(a: Activity, title: String, message: String?, fill: LinearLayout.(Dialog) -> Unit): Dialog {
        val d = Dialog(a, R.style.Sheet)
        val col = LinearLayout(a).apply {
            orientation = LinearLayout.VERTICAL; setPadding(a.dp(if (Dev.isTv) 24 else 12), a.dp(30), a.dp(if (Dev.isTv) 36 else 12), a.dp(30))
            addView(a.text(title, 20f, bold = true, lines = 3), lp(MATCH, WRAP, b = a.dp(if (message == null) 14 else 6), l = a.dp(12)))
            if (message != null) addView(a.text(message, 14f, C.dim), lp(MATCH, WRAP, b = a.dp(16), l = a.dp(12)))
            fill(d)
        }
        d.setContentView(FrameLayout(a).apply {
            setOnClickListener { d.dismiss() }; isFocusable = false
            addView(ScrollView(a).apply { setBackgroundColor(C.rail); isFillViewport = true; isFocusable = false; addView(col) }, FrameLayout.LayoutParams(minOf(a.dp(380), a.resources.displayMetrics.widthPixels * 9 / 10), MATCH, Gravity.END))
        })
        d.window?.setLayout(MATCH, MATCH)
        if (!a.isFinishing) d.show()
        return d
    }

    fun actions(a: Activity, title: String, message: String? = null, items: List<Action>) = panel(a, title, message) { d ->
        items.forEach { x -> addView(a.pill(x.icon, x.label, x.sub) { if (!x.stay) d.dismiss(); x.run() }, lp(MATCH, WRAP, b = a.dp(2))) }
        post { items.indices.firstOrNull()?.let { getChildAt(childCount - items.size)?.requestFocus() } }
    }

    fun message(a: Activity, title: String, message: String) = actions(a, title, message, listOf(Action(R.drawable.ic_check, "OK") {}))

    class Field(val label: String, val value: String = "", val password: Boolean = false, val optional: Boolean = false)

    /** Shows text boxes. [done] returns a problem to show, or null to close. */
    fun form(a: Activity, title: String, message: String?, button: String, fields: List<Field>, done: (List<String>) -> String?) = panel(a, title, message) { d ->
        val err = a.text("", 14f, C.ember).apply { visibility = View.GONE }
        val boxes = mutableListOf<EditText>()
        fun submit() { done(boxes.map { if (it.inputType and InputType.TYPE_TEXT_VARIATION_PASSWORD != 0) it.text.toString() else it.text.toString().trim() }).let { p -> if (p == null) d.dismiss() else { err.text = p; err.visibility = View.VISIBLE } } }
        fields.forEachIndexed { i, f ->
            addView(a.text(f.label + if (f.optional) " (optional)" else "", 13f, C.dim), lp(MATCH, WRAP, l = a.dp(12), b = a.dp(4)))
            val e = EditText(a).apply {
                setText(f.value); setSingleLine(); textSize = 16f; setTextColor(tint(C.ink, C.onFocus)); background = a.focusBg(C.raised); setPadding(a.dp(12), a.dp(10), a.dp(12), a.dp(10))
                contentDescription = f.label
                inputType = InputType.TYPE_CLASS_TEXT or if (f.password) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
                imeOptions = if (i == fields.lastIndex) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT
                val dot = f.value.lastIndexOf('.'); if (dot > 0) setSelection(dot) else setSelection(f.value.length)
                setOnEditorActionListener { _, id, _ -> if (id == EditorInfo.IME_ACTION_DONE) { submit(); true } else false }
            }
            boxes += e; addView(e, lp(MATCH, WRAP, b = a.dp(12)))
        }
        addView(err, lp(MATCH, WRAP, b = a.dp(12), l = a.dp(12)))
        addView(a.pill(R.drawable.ic_check, button, normal = C.raised) { submit() }, lp(MATCH, WRAP))
        addView(a.pill(R.drawable.ic_close, "Cancel") { d.dismiss() }, lp(MATCH, WRAP, t = a.dp(4)))
        post { boxes.first().requestFocus() }
    }
}

fun isOk(k: Int) = k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER || k == KeyEvent.KEYCODE_NUMPAD_ENTER || k == KeyEvent.KEYCODE_BUTTON_A
