package org.foopgp.fookeys

import android.app.Activity
import android.app.AlertDialog
import android.os.Build
import android.text.Editable
import android.text.InputFilter
import android.text.InputType
import android.text.TextWatcher
import android.text.method.PasswordTransformationMethod
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Asking for the Admin PIN, as foodjis asks for its codes: an eye beside
 * each field, nothing offered to a keychain, and OK waiting until what is
 * typed can be right -- a short PIN costs an attempt like a wrong one.
 *
 * The current PIN is whatever its owner made it, letters included, so its
 * field has a key to change the keyboard; a new one is eight digits.
 */
object PinDialog {

    fun current(activity: Activity, title: String, text: String, then: (String) -> Unit) = show(activity, title, text, false) { pin, _ -> then(pin) }

    fun change(activity: Activity, title: String, text: String, then: (String, String) -> Unit) = show(activity, title, text, true, then)

    private fun show(activity: Activity, title: String, text: String, changing: Boolean, then: (String, String) -> Unit) {
        val old = field(activity, OpenPgpCard.ADMIN_MAX)
        val new = field(activity, NEW_DIGITS)
        val again = field(activity, NEW_DIGITS)
        val differ = Look.words(activity, activity.getString(R.string.admin_differ), size = 14f).apply { setTextColor(Look.RED) ; visibility = View.GONE }
        val form = Look.column(activity).apply {
            if (Build.VERSION.SDK_INT >= 26) importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            addView(Look.heading(activity, title, above = 0))
            if (text.isNotEmpty()) addView(Look.words(activity, text, size = 15f, muted = true))
            // Above its field rather than inside: a hint is cut where the field ends.
            fun ask(label: Int, field: EditText, letters: Boolean = false) {
                addView(Look.words(activity, activity.getString(label), size = 14f).apply { labelFor = field.id ; setPadding(0, Look.dp(context, 10), 0, 0) })
                addView(row(activity, field, letters))
            }
            ask(R.string.admin_current, old, letters = true)
            if (changing) { ask(R.string.admin_new, new) ; ask(R.string.admin_again, again) ; addView(differ) }
        }
        val dialog = AlertDialog.Builder(activity)
            .setView(android.widget.ScrollView(activity).apply { addView(form) })
            .setPositiveButton(R.string.ok) { _, _ -> then(old.text.toString(), new.text.toString()) }
            .setNegativeButton(R.string.cancel, null)
            .create()
        dialog.setOnShowListener {
            val ok = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            fun refresh() {
                val typed = new.text.toString()
                val twice = typed == again.text.toString()
                differ.visibility = if (again.text.length == NEW_DIGITS && !twice) View.VISIBLE else View.GONE
                ok.isEnabled = old.text.length >= OpenPgpCard.ADMIN_MIN && (!changing || (twice && OpenPgpCard.NEW_PIN.matches(typed)))
            }
            val fields = if (changing) listOf(old, new, again) else listOf(old)
            for (one in fields) {
                one.addTextChangedListener(watch(::refresh))
                val last = one === fields.last()
                one.imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING or if (last) EditorInfo.IME_ACTION_DONE else EditorInfo.IME_ACTION_NEXT
                if (last) one.setOnEditorActionListener { _, action, _ ->
                    if (action == EditorInfo.IME_ACTION_DONE && ok.isEnabled) ok.performClick()
                    action == EditorInfo.IME_ACTION_DONE
                }
            }
            refresh()
        }
        dialog.show()
    }

    private fun field(activity: Activity, longest: Int) = EditText(activity).apply {
        id = View.generateViewId()
        textSize = 18f
        isSaveEnabled = false
        inputType = DIGITS
        filters = arrayOf(InputFilter.LengthFilter(longest))
    }

    /** The field, the key to letters when it may hold some, and the eye. */
    private fun row(activity: Activity, field: EditText, letters: Boolean = false) = LinearLayout(activity).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(field, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (letters) addView(
            key(activity, "abc", R.string.pin_letters) {
                // A new input type brings its own transformation: the one in force is put back.
                val shown = field.transformationMethod
                val digits = field.inputType == DIGITS
                field.inputType = if (digits) LETTERS else DIGITS
                field.transformationMethod = shown
                field.setSelection(field.text.length)
                it.text = if (digits) "123" else "abc"
                it.contentDescription = activity.getString(if (digits) R.string.pin_digits else R.string.pin_letters)
            },
        )
        addView(
            key(activity, "👁", R.string.pin_show) {
                val hidden = field.transformationMethod != null
                field.transformationMethod = if (hidden) null else PasswordTransformationMethod.getInstance()
                it.alpha = if (hidden) 1f else 0.5f
                field.setSelection(field.text.length)
            }.apply { alpha = 0.5f },
        )
    }

    private fun key(activity: Activity, face: String, said: Int, then: (TextView) -> Unit) = Look.words(activity, face).apply {
        gravity = Gravity.CENTER
        contentDescription = activity.getString(said)
        minWidth = Look.dp(activity, 48)
        minHeight = Look.dp(activity, 48)
        setOnClickListener { then(this) }
    }

    private fun watch(then: () -> Unit) = object : TextWatcher {
        override fun afterTextChanged(s: Editable?) = then()
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
    }

    private const val NEW_DIGITS = 8
    private const val DIGITS = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
    private const val LETTERS = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
}
