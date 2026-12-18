package org.foopgp.fookeys

import android.app.Activity
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView

/** The few views these pages are made of, built by hand, in the colours of foodjis (as foomms has them). */
object Look {

    /** Whether the pages are dark, as the person set it or as the phone is. */
    var dark = false
        private set

    fun wantsDark(context: Context): Boolean = when (Conf.theme(context)) {
        Conf.Theme.DARK -> true
        Conf.Theme.LIGHT -> false
        Conf.Theme.SYSTEM ->
            context.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
                android.content.res.Configuration.UI_MODE_NIGHT_YES
    }

    /** Called by each page before it is built. */
    fun dress(activity: Activity) {
        dark = wantsDark(activity)
        activity.setTheme(if (dark) R.style.Pages_Dark else R.style.Pages)
    }

    val INK: Int get() = if (dark) Color.rgb(0xF4, 0xF4, 0xF5) else Color.rgb(0x18, 0x18, 0x1B)
    val MUTED: Int get() = if (dark) Color.argb(0x99, 0xF4, 0xF4, 0xF5) else Color.argb(0x99, 0x18, 0x18, 0x1B)
    val INDIGO = Color.rgb(0x31, 0x26, 0x4B)
    val ORANGE = Color.rgb(0xFF, 0x80, 0x12)
    val FACE: Int get() = if (dark) Color.rgb(0x46, 0x3A, 0x63) else Color.rgb(0xD6, 0xCF, 0xEC)
    val RED: Int get() = if (dark) Color.rgb(0xF8, 0x71, 0x71) else Color.rgb(0xB9, 0x1C, 0x1C)
    val GREEN: Int get() = if (dark) Color.rgb(0x4A, 0xDE, 0x80) else Color.rgb(0x15, 0x80, 0x3D)

    fun dp(context: Context, value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), context.resources.displayMetrics).toInt()

    fun column(activity: Activity): LinearLayout = LinearLayout(activity).apply {
        orientation = LinearLayout.VERTICAL
        val pad = dp(activity, 20)
        setPadding(pad, pad, pad, pad)
    }

    fun words(context: Context, text: CharSequence, size: Float = 16f, muted: Boolean = false): TextView =
        TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
            setTextColor(if (muted) MUTED else INK)
        }

    fun heading(context: Context, text: CharSequence, above: Int = 18): TextView =
        words(context, text, size = 19f).apply {
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(context, above), 0, dp(context, 4))
        }

    fun button(context: Context, label: CharSequence, then: (View) -> Unit): Button = Button(context).apply {
        text = label
        isAllCaps = false
        background = buttonFace(context, FACE)
        setTextColor(INK)
        setOnClickListener(then)
    }

    /** A button's face, with a margin drawn in: two buttons one after the other stay apart. */
    fun buttonFace(context: Context, colour: Int): Drawable =
        InsetDrawable(GradientDrawable().apply { setColor(colour) ; cornerRadius = dp(context, 10).toFloat() }, dp(context, 2), dp(context, 3), dp(context, 2), dp(context, 3))

    /**
     * The bar of a page: its title in orange, and on its right what it
     * leads to -- a glyph, pressed. No page has a menu.
     */
    fun bar(activity: Activity, title: CharSequence, back: Boolean, glyph: String? = null, said: CharSequence? = null, then: (() -> Unit)? = null) {
        activity.title = title
        val bar = activity.actionBar ?: return
        bar.setDisplayShowTitleEnabled(false)
        bar.setDisplayShowCustomEnabled(true)
        bar.setDisplayHomeAsUpEnabled(back)
        bar.customView = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(
                words(activity, title, size = 19f).apply { setTextColor(ORANGE) ; setTypeface(typeface, Typeface.BOLD) ; maxLines = 1 },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f),
            )
            if (glyph != null && then != null) {
                addView(
                    words(activity, glyph, size = 22f).apply {
                        gravity = Gravity.CENTER
                        contentDescription = said
                        val pad = dp(activity, 10)
                        setPadding(pad, pad / 2, pad, pad / 2)
                        setOnClickListener { then() }
                    },
                )
            }
        }
        bar.customView.layoutParams = android.app.ActionBar.LayoutParams(
            android.app.ActionBar.LayoutParams.MATCH_PARENT, android.app.ActionBar.LayoutParams.WRAP_CONTENT,
        )
    }
}
