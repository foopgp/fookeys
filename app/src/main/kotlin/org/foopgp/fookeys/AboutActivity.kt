package org.foopgp.fookeys

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.view.MenuItem
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * What this application is, who wrote it, and under what terms -- in the
 * order foodjis and foomms give them. The copyright lines are written here
 * and not in strings.xml: a copyright line is not translated, and an
 * identifier mistyped in one catalogue is a broken claim about a person.
 */
class AboutActivity : Activity() {

    private class Holder(val years: String, val name: String, val eid: String, val mail: String)

    private val copyrights = listOf(
        Holder("2026", "Jean-Jacques Brucker", "u4sRyUhEbNU5OwyLEjfSwaXAe_42.17-002.76", "jjbrucker@foopgp.org"),
        Holder("2026", "Mnêmê", "u5001777236237.945e_43.30_005.38 claude-opus-5-5", "mneme@foopgp.org"),
    )

    /** Where the firmware carried presents itself. */
    private val firmwareHome = "https://github.com/Nitrokey/nitrokey-3-firmware"

    private val swipes by lazy { Swipes.watch(this) }

    override fun dispatchTouchEvent(event: android.view.MotionEvent): Boolean = swipes.feed(event) || super.dispatchTouchEvent(event)

    override fun onCreate(state: Bundle?) {
        Look.dress(this)
        super.onCreate(state)
        Look.bar(this, getString(R.string.about_title), back = true)
        val column = Look.column(this)
        setContentView(Swipes.under(this, ScrollView(this).apply { addView(column) }, getString(R.string.about_news)))
        Edges.fit(this)

        val version = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull().orEmpty()
        column.addView(Look.words(this, "${getString(R.string.app_name)} $version", size = 26f).apply { setTypeface(typeface, Typeface.BOLD) })
        column.addView(paragraph(getString(R.string.about_what)))

        column.addView(heading(R.string.about_copyright))
        for (holder in copyrights) {
            column.addView(
                Look.words(this, "Copyright ${holder.years} ${holder.name} (${holder.eid}) <${holder.mail}>", size = 12f)
                    .apply { typeface = Typeface.MONOSPACE },
            )
        }

        column.addView(heading(R.string.about_licence))
        column.addView(paragraph(getString(R.string.about_licence_body)))
        // Whoever holds the binary may ask for the source that made it: the licence says so, so the page says where to ask.
        column.addView(paragraph(getString(R.string.about_source)))
        column.addView(Look.button(this, getString(R.string.about_licence_gnu)) { open("https://www.gnu.org/licenses/gpl-3.0.html#license-text") })

        // The store asks for a privacy policy reachable from the application: it is the application's own page, in its language.
        column.addView(heading(R.string.about_privacy))
        column.addView(paragraph(getString(R.string.about_privacy_body)))
        column.addView(Look.button(this, getString(R.string.about_privacy_open)) { open(privacyPage()) })

        // The firmware is Nitrokey's, passed on as published: its notice travels with it, and shows here.
        column.addView(heading(R.string.about_third_party))
        column.addView(paragraph(getString(R.string.about_firmware, Firmware.CARRIED)))
        column.addView(Look.button(this, getString(R.string.about_firmware_licences)) { notice() })
        column.addView(Look.button(this, getString(R.string.about_firmware_home)) { open(firmwareHome) })
    }

    /** The site serves English at its root and every other language under its own tag. */
    private fun privacyPage(): String {
        val tag = getString(R.string.language_tag)
        return "https://foodjis.foopgp.org" + (if (tag == "en") "" else "/$tag") + "/fookeys/"
    }

    /** The firmware's licensing notice, as Nitrokey ships it beside the firmware. */
    private fun notice() {
        val text = runCatching { assets.open(Firmware.NOTICE).bufferedReader().use { it.readText() } }.getOrDefault("")
        val words = Look.words(this, text, size = 11f).apply {
            typeface = Typeface.MONOSPACE
            setTextIsSelectable(true)
            val pad = Look.dp(context, 16)
            setPadding(pad, pad, pad, pad)
        }
        AlertDialog.Builder(this).setView(ScrollView(this).apply { addView(words) }).setPositiveButton(R.string.ok, null).show()
    }

    private fun open(address: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(address))) }
    }

    private fun heading(words: Int) = Look.heading(this, getString(words))

    private fun paragraph(words: String) = Look.words(this, words, size = 15f).apply {
        setPadding(0, Look.dp(context, 6), 0, Look.dp(context, 6))
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
    }

    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean { Menus.build(this, menu) ; return true }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            Swipes.leave(this)
            return true
        }
        return Menus.select(this, item) || super.onOptionsItemSelected(item)
    }
}
