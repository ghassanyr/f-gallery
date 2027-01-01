package app.fgallery

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** The building blocks of every screen, so that they share one look. */
class Ui(private val activity: Activity) {
    val surface = activity.getColor(R.color.surface)
    val raised = activity.getColor(R.color.raised)
    val ink = activity.getColor(R.color.ink)
    val muted = activity.getColor(R.color.muted)
    val accent = activity.getColor(R.color.accent)
    val onAccent = activity.getColor(R.color.on_accent)
    val danger = activity.getColor(R.color.danger)
    /** One step above [raised], for what lies on a card. */
    val high = activity.getColor(R.color.high)
    private val ripple = attribute(android.R.attr.selectableItemBackground)
    private val round = attribute(android.R.attr.selectableItemBackgroundBorderless)

    private fun attribute(id: Int) = TypedValue().also { activity.theme.resolveAttribute(id, it, true) }.resourceId
    fun dp(v: Int) = (v * activity.resources.displayMetrics.density + 0.5f).toInt()

    /** One unit of text size in pixels. */
    val scaled = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 1f, activity.resources.displayMetrics)

    fun icon(resource: Int, tint: Int): Drawable = activity.getDrawable(resource)!!.mutate().apply { setTint(tint) }

    fun box(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = dp(radius).toFloat()
    }

    fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(activity).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    fun column() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(12), dp(16), dp(24))
    }

    fun row() = LinearLayout(activity).apply { gravity = Gravity.CENTER_VERTICAL }

    /** Full width, with some room above. */
    fun spaced(top: Int) = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(top) }

    fun <T : View> T.tappable(action: () -> Unit) = apply {
        isClickable = true
        isFocusable = true
        foreground = activity.getDrawable(ripple)
        setOnClickListener { action() }
    }

    /** A picture above its name. [mark] says which one is open. */
    fun tab(label: String, action: () -> Unit) = text(label, 12f, muted, bold = true).apply {
        gravity = Gravity.CENTER_HORIZONTAL
        setPadding(0, dp(9), 0, 0)
        compoundDrawablePadding = dp(2)
        maxLines = 1
        tappable(action)
    }

    fun mark(tab: TextView, resource: Int, open: Boolean) {
        val color = if (open) accent else muted
        tab.setTextColor(color)
        tab.setCompoundDrawablesRelativeWithIntrinsicBounds(null, icon(resource, color), null, null)
        tab.isSelected = open
    }

    /** The [primary] one is what most people came for. There is one on a screen at most. */
    fun button(label: String, primary: Boolean = false, action: () -> Unit) = text(label, 15f, if (primary) onAccent else accent, bold = true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(18), 0, dp(18), 0)
        background = box(if (primary) accent else high, 12)
        clipToOutline = true
        tappable(action)
    }

    /** A button that is only its text. */
    fun flat(label: String, color: Int = accent, action: () -> Unit) = text(label, 15f, color, bold = true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(44)
        setPadding(dp(12), 0, dp(12), 0)
        tappable(action)
    }

    fun iconButton(resource: Int, description: Int, tint: Int = ink, action: () -> Unit) = ImageView(activity).apply {
        setImageDrawable(icon(resource, tint))
        scaleType = ImageView.ScaleType.CENTER
        contentDescription = activity.getString(description)
        setBackgroundResource(round)
        layoutParams = LinearLayout.LayoutParams(dp(48), dp(48))
        setOnClickListener { action() }
    }

    fun input(hint: String, value: String = "", secret: Boolean = false) = EditText(activity).apply {
        this.hint = hint
        setText(value)
        setHintTextColor(muted)
        setTextColor(ink)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
        inputType = InputType.TYPE_CLASS_TEXT or if (secret) InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        typeface = Typeface.DEFAULT     // a password field would change it
        imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI      // the last field gets "done", the others "next"
        isSaveEnabled = !secret
        setPadding(dp(14), 0, dp(14), 0)
        minHeight = dp(50)
        background = box(high, 12)
    }

    /** An input with its name above, which stays readable once the field is filled. */
    fun field(label: String, input: EditText) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        addView(text(label, 13f, muted).apply { setPadding(dp(2), 0, 0, dp(6)); labelFor = input.also { if (it.id == View.NO_ID) it.id = View.generateViewId() }.id })
        addView(input, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
    }

    /** Things that belong together. */
    fun card() = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(16), dp(16), dp(16), dp(16))
        background = box(raised, 16)
    }

    /** A question in the colours of the app. [danger] is for what cannot easily be taken back. */
    fun dialog(title: String?, message: String?, yes: String, danger: Boolean = false, content: View? = null, action: () -> Unit) {
        val dialog = AlertDialog.Builder(activity).setTitle(title).setMessage(message).setView(content)
            .setNegativeButton(R.string.cancel, null).setPositiveButton(yes) { _, _ -> action() }.show()
        dialog.window?.setBackgroundDrawable(InsetDrawable(box(raised, 24), dp(20)))
        dialog.getButton(AlertDialog.BUTTON_NEGATIVE)?.setTextColor(muted)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(if (danger) this.danger else accent)
    }

    /** Fills a page that has nothing to show. */
    fun empty(resource: Int, message: String, buttons: List<View> = emptyList()) = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(dp(40), 0, dp(40), dp(24))
        addView(ImageView(activity).apply {
            setImageDrawable(icon(resource, accent))
            background = box(high, 40)
            setPadding(dp(24), dp(24), dp(24), dp(24))
        }, LinearLayout.LayoutParams(dp(80), dp(80)))
        addView(text(message, 16f, muted).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.15f) },
            LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(20); bottomMargin = dp(12) })
        buttons.forEach { addView(it, LinearLayout.LayoutParams(dp(240), WRAP_CONTENT).apply { topMargin = dp(10) }) }
    }

    fun choice(label: String, chosen: Boolean, action: () -> Unit) = text(label, 14f, if (chosen) onAccent else ink, bold = chosen).apply {
        gravity = Gravity.CENTER
        minHeight = dp(44)
        background = box(if (chosen) accent else high, 12)
        clipToOutline = true
        isSelected = chosen
        tappable(action)
    }

    fun notice(message: String) = text(message, 14f, ink).apply {
        setPadding(dp(16), dp(12), dp(16), dp(12))
        background = box(raised, 12)
        elevation = dp(3).toFloat()
    }

    fun toast(message: String) = Toast.makeText(activity, message, Toast.LENGTH_LONG).show()

    fun size(bytes: Long) = when {
        bytes >= 1_000_000_000 -> "%.1f GB".format(bytes / 1e9)
        bytes >= 10_000_000 -> "${bytes / 1_000_000} MB"
        bytes >= 1_000_000 -> "%.1f MB".format(bytes / 1e6)
        else -> "${bytes / 1000} KB"
    }
}
