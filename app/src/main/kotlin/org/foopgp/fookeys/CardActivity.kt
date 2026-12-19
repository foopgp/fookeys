package org.foopgp.fookeys

import android.app.Activity
import android.app.AlertDialog
import android.hardware.usb.UsbDevice
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.widget.LinearLayout
import android.widget.ScrollView

/**
 * The OpenPGP application of the key plugged in, whoever made the key: its
 * Admin PIN, and its User Interaction Flags. Over USB only.
 */
class CardActivity : Activity() {

    private lateinit var column: LinearLayout
    private var darkWhenBuilt = false
    private val main = Handler(Looper.getMainLooper())
    private val access by lazy { UsbAccess(this, ::look, ::answered) }
    private val swipes by lazy { Swipes.watch(this) }

    /** The card shown, by its USB name; null until it is read, or once it is gone. */
    private var name: String? = null
    private var state: OpenPgpCard.State? = null
    private var trouble: CharSequence? = null

    /** What the last thing asked of the card gave, under the section it was asked from. */
    private class Said(val section: Section, val words: CharSequence, val good: Boolean)
    private enum class Section { ADMIN, FLAGS }
    private var said: Said? = null

    /** The flags as the person set them, until they are applied. */
    private val wanted = mutableMapOf<OpenPgpCard.Flag, OpenPgpCard.Touch>()

    /** The card is being spoken to. */
    private var busy = false

    override fun dispatchTouchEvent(event: MotionEvent): Boolean = swipes.feed(event) || super.dispatchTouchEvent(event)
    override fun onCreateOptionsMenu(menu: Menu): Boolean { Menus.build(this, menu) ; return true }
    override fun onOptionsItemSelected(item: MenuItem): Boolean = Menus.select(this, item) || super.onOptionsItemSelected(item)

    override fun onCreate(savedInstanceState: Bundle?) {
        Look.dress(this)
        darkWhenBuilt = Look.dark
        super.onCreate(savedInstanceState)
        Look.bar(this, Menus.title(this), back = false)
        column = Look.column(this)
        setContentView(ScrollView(this).apply { addView(column) })
        Edges.fit(this)
        access.listen()
    }

    override fun onDestroy() {
        access.stop()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        if (Look.wantsDark(this) != darkWhenBuilt) return recreate()
        look()
    }

    /** What is plugged in now: a card already allowed is read without a button. */
    private fun look() {
        val cards = UsbChannel.all(access.usb)
        val one = cards.singleOrNull()
        if (one?.deviceName != name) {
            name = one?.deviceName
            forget()
            if (one != null && access.usb.hasPermission(one)) return read(one)
        }
        draw()
    }

    private fun forget() {
        state = null
        trouble = null
        said = null
        wanted.clear()
    }

    private fun answered(device: UsbDevice, granted: Boolean) {
        if (device.deviceName != name) return
        if (granted) return read(device)
        trouble = getString(R.string.access_refused)
        draw()
    }

    private fun draw() {
        column.removeAllViews()
        val cards = UsbChannel.all(access.usb)
        val one = cards.singleOrNull()
        val known = state
        when {
            cards.isEmpty() -> {
                column.addView(Look.words(this, getString(R.string.card_none), size = 17f))
                column.addView(note(R.string.card_none_note))
            }
            one == null -> column.addView(Look.words(this, getString(R.string.card_several), size = 17f))
            else -> {
                column.addView(Look.heading(this, one.productName ?: getString(R.string.page_card), above = 6))
                if (known != null) {
                    column.addView(Look.words(this, getString(R.string.card_said, known.version, known.serial), size = 14f, muted = true))
                } else if (busy) {
                    column.addView(Look.words(this, getString(R.string.reading)))
                } else {
                    trouble?.let { column.addView(Look.words(this, it)) }
                    column.addView(Look.button(this, getString(R.string.card_read)) { access.ask(one) })
                }
            }
        }
        drawAdmin(one, known)
        drawFlags(one, known)
    }

    private fun drawAdmin(device: UsbDevice?, known: OpenPgpCard.State?) {
        column.addView(Look.heading(this, getString(R.string.admin_heading)))
        column.addView(note(R.string.admin_note))
        if (device == null || known == null) return
        when {
            known.adminAttempts == 0 -> column.addView(red(R.string.admin_blocked))
            known.derived -> column.addView(red(R.string.admin_kdf))
            else -> {
                column.addView(Look.words(this, getString(R.string.admin_left, known.adminAttempts), size = 15f).apply { if (known.adminAttempts < 3) setTextColor(Look.RED) })
                column.addView(press(R.string.admin_verify) {
                    PinDialog.current(this, getString(R.string.admin_verify), warning(known)) { pin ->
                        work(device, Section.ADMIN, R.string.admin_right) { card -> card.verifyAdmin(pin) ; card.forgetAdmin() }
                    }
                })
                column.addView(press(R.string.admin_change) {
                    PinDialog.change(this, getString(R.string.admin_change), warning(known)) { old, new ->
                        work(device, Section.ADMIN, R.string.admin_changed) { card -> card.changeAdmin(old, new) ; card.forgetAdmin() }
                    }
                })
            }
        }
        drawSaid(Section.ADMIN)
    }

    private fun drawFlags(device: UsbDevice?, known: OpenPgpCard.State?) {
        column.addView(Look.heading(this, getString(R.string.uif_heading)))
        for (words in listOf(R.string.uif_what, R.string.uif_why, R.string.uif_nfc, R.string.uif_limits)) column.addView(note(words))
        if (device == null || known == null) return
        if (known.flags.isEmpty()) {
            column.addView(Look.words(this, getString(R.string.uif_none), size = 15f))
            return
        }
        // A blocked or derived Admin PIN leaves the flags to be read, not changed.
        val open = known.adminAttempts > 0 && !known.derived && !busy
        val changes = wanted.filter { (flag, touch) -> known.flags[flag]?.touch != touch }
        for ((flag, uif) in known.flags) {
            val label = getString(
                when (flag) {
                    OpenPgpCard.Flag.SIGNATURE -> R.string.uif_signature
                    OpenPgpCard.Flag.DECRYPTION -> R.string.uif_decryption
                    OpenPgpCard.Flag.AUTHENTICATION -> R.string.uif_authentication
                },
            )
            column.addView(Look.words(this, label, size = 17f).apply { setPadding(0, Look.dp(context, 8), 0, 0) })
            val fixed = uif.touch == OpenPgpCard.Touch.PERMANENT
            column.addView(
                Look.choice(this, OpenPgpCard.Touch.entries.associateWith { getString(touchName(it)) }, wanted[flag] ?: uif.touch, open && !fixed) {
                    wanted[flag] = it
                    said = null
                    draw()
                },
            )
            if (fixed) column.addView(note(R.string.uif_permanent))
        }
        column.addView(
            press(R.string.uif_apply) { confirm(device, known, changes) }.apply {
                isEnabled = open && changes.isNotEmpty()
                alpha = if (isEnabled) 1f else 0.45f
            },
        )
        drawSaid(Section.FLAGS)
    }

    private fun touchName(touch: OpenPgpCard.Touch) = when (touch) {
        OpenPgpCard.Touch.OFF -> R.string.uif_off
        OpenPgpCard.Touch.ON -> R.string.uif_on
        OpenPgpCard.Touch.PERMANENT -> R.string.uif_forever
    }

    /** What cannot be taken back is asked for by itself, before the PIN. */
    private fun confirm(device: UsbDevice, known: OpenPgpCard.State, changes: Map<OpenPgpCard.Flag, OpenPgpCard.Touch>) {
        val go = {
            PinDialog.current(this, getString(R.string.uif_heading), listOf(getString(R.string.uif_ask), warning(known)).filter { it.isNotEmpty() }.joinToString("\n\n")) { pin ->
                work(device, Section.FLAGS, R.string.uif_applied) { it.setFlags(pin, changes) }
            }
        }
        if (OpenPgpCard.Touch.PERMANENT !in changes.values) return go()
        AlertDialog.Builder(this)
            .setMessage(R.string.uif_forever_confirm)
            .setPositiveButton(R.string.go) { _, _ -> go() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun drawSaid(section: Section) {
        val one = said?.takeIf { it.section == section } ?: return
        column.addView(Look.words(this, one.words).apply { setTextColor(if (one.good) Look.GREEN else Look.RED) ; setPadding(0, Look.dp(context, 6), 0, 0) })
    }

    private fun note(words: Int) = Look.words(this, getString(words), size = 14f, muted = true).apply { setPadding(0, 0, 0, Look.dp(context, 8)) }

    private fun red(words: Int) = Look.words(this, getString(words), size = 15f).apply { setTextColor(Look.RED) }

    private fun press(label: Int, then: () -> Unit) = Look.button(this, getString(label)) { then() }.apply { isEnabled = !busy ; if (busy) alpha = 0.45f }

    private fun warning(known: OpenPgpCard.State) = if (known.adminAttempts == 1) getString(R.string.admin_last) else ""

    private fun read(device: UsbDevice) = speak(device, null)

    /** Something asked of the card, then the card read again: the page shows what it holds, not what was sent. */
    private fun work(device: UsbDevice, section: Section, done: Int, act: (OpenPgpCard) -> Unit) = speak(device, Triple(section, done, act))

    private fun speak(device: UsbDevice, asked: Triple<Section, Int, (OpenPgpCard) -> Unit>?) {
        if (busy) return
        busy = true
        said = null
        draw()
        Thread {
            var failure: Exception? = null
            var absent = false
            val got = runCatching {
                synchronized(LOCK) {
                    UsbChannel.open(access.usb, device).use { channel ->
                        val card = OpenPgpCard(channel)
                        if (!card.select()) { absent = true ; return@use null }
                        if (asked != null) try { asked.third(card) } catch (e: Exception) { failure = e }
                        card.state()
                    }
                }
            }
            main.post {
                busy = false
                // Unplugged meanwhile, or another in its place: nothing to say of this one.
                if (device.deviceName != name) { name = null ; return@post look() }
                state = got.getOrNull()
                trouble = if (absent) getString(R.string.card_no_application) else got.exceptionOrNull()?.let(::explain)
                if (asked != null && state != null) {
                    said = Said(asked.first, failure?.let(::explain) ?: getString(asked.second), failure == null)
                    // Set again only where they were applied, or the card refused for another reason than the PIN.
                    if (asked.first == Section.FLAGS && failure == null) wanted.clear()
                }
                draw()
            }
        }.start()
    }

    private fun explain(wrong: Throwable): CharSequence = when (wrong) {
        is OpenPgpCard.WrongPin -> getString(R.string.admin_wrong)
        is OpenPgpCard.Blocked -> getString(R.string.admin_blocked)
        is OpenPgpCard.Refused -> getString(R.string.card_refused, wrong.message)
        else -> getString(R.string.read_failed, wrong.message ?: wrong.javaClass.simpleName)
    }

    companion object {
        /** One conversation at a time: the page may be built again during one. */
        private val LOCK = Any()
    }
}
