package org.foopgp.fookeys

/**
 * The OpenPGP application of a card, as much of it as this application needs:
 * its Admin PIN (PW3) and its User Interaction Flags. Section numbers are
 * those of "Functional Specification of the OpenPGP application on ISO Smart
 * Card Operating Systems", version 3.4. Cut down from foodjis' own.
 */
class OpenPgpCard(private val channel: CardChannel) {

    open class Refused(val statusWord: Int) : Exception("%04X".format(statusWord))

    /** The Admin PIN presented was not the right one. */
    class WrongPin(statusWord: Int) : Refused(statusWord)

    /** No attempt left on the Admin PIN. */
    class Blocked(statusWord: Int) : Refused(statusWord)

    /** The three keys a touch may be asked for, and the data object that says so (§4.4.3.6). */
    enum class Flag(val tag: Int) { SIGNATURE(0xD6), DECRYPTION(0xD7), AUTHENTICATION(0xD8) }

    /** What a flag may be set to. PERMANENT is not taken back by a write: only a reset of the application does. */
    enum class Touch(val state: Int) { OFF(0), ON(1), PERMANENT(2) }

    /**
     * One flag as the card keeps it: its state, and the byte that names the
     * means of interaction, which is written back as it was read.
     * 00 off, 01 on, 02 on for good; a YubiKey adds 03 and 04, the same two
     * with a touch that stays good for 15 seconds.
     */
    data class Uif(val state: Int, val means: Int) {
        val touch get() = when (state) {
            0 -> Touch.OFF
            2, 4 -> Touch.PERMANENT
            else -> Touch.ON
        }
    }

    /** What the page shows of a card. */
    data class State(
        val version: String,
        val serial: String,
        val adminAttempts: Int,
        /** The card wants its PINs derived first (DO F9): sent as typed, a right one would cost an attempt. */
        val derived: Boolean,
        /** Empty when the card has none. */
        val flags: Map<Flag, Uif>,
    )

    /** The application chosen by its name. False when there is none on this card. */
    fun select(): Boolean = try {
        exchange(0xA4, 0x04, 0x00, AID)
        true
    } catch (refused: Refused) {
        if (refused.statusWord != NOT_FOUND) throw refused
        false
    }

    fun state(): State {
        // A Nitrokey 3 answers with what is inside DO 6E, a YubiKey with the tag around it.
        val raw = read(APPLICATION_DATA)
        val all = Tlv.find(raw, APPLICATION_DATA) ?: raw
        val id = Tlv.find(all, IDENTIFIER) ?: read(IDENTIFIER)
        val status = Tlv.find(all, DISCRETIONARY)?.let { Tlv.find(it, PW_STATUS) } ?: read(PW_STATUS)
        if (id.size < 14 || status.size < 7) throw CcidException("unexpected application data")
        return State(
            version = "${id[6]}.${id[7]}",
            serial = id.copyOfRange(10, 14).joinToString("") { "%02X".format(it) },
            adminAttempts = status[6].toInt() and 0xFF,
            derived = derived(),
            flags = flags(),
        )
    }

    /** The flags the card has; a card without them refuses the read. */
    private fun flags(): Map<Flag, Uif> = Flag.entries.mapNotNull { flag ->
        optional(flag.tag)?.takeIf { it.size == 2 }?.let { flag to Uif(it[0].toInt() and 0xFF, it[1].toInt() and 0xFF) }
    }.toMap()

    /** DO F9 (§4.3.2): 81 says the function, 00 for none. */
    private fun derived(): Boolean {
        val raw = optional(KDF) ?: return false
        val function = Tlv.find(Tlv.find(raw, KDF) ?: raw, 0x81) ?: return false
        return function.any { it.toInt() != 0 }
    }

    /** VERIFY PW3 (§7.2.2). */
    fun verifyAdmin(pin: String) {
        val data = pin.toByteArray()
        try { withPin(VERIFY, data) } finally { data.fill(0) }
    }

    /**
     * CHANGE REFERENCE DATA for PW3 (§7.2.3), the old one verified first.
     *
     * The command carries both end to end, and it is the card that cuts, at
     * the length of the PIN it holds: an old one typed with a character too
     * many would pass, and that character would begin the new one.
     */
    fun changeAdmin(old: String, new: String) {
        require(NEW_PIN.matches(new)) { "new Admin PIN" }
        verifyAdmin(old)
        val data = (old + new).toByteArray()
        try { withPin(CHANGE, data) } finally { data.fill(0) }
    }

    /** PUT DATA for the flags (§7.2.8), PW3 presented first; what is on for good is left alone. */
    fun setFlags(pin: String, wanted: Map<Flag, Touch>) {
        val now = flags()
        verifyAdmin(pin)
        try {
            for ((flag, touch) in wanted) {
                val uif = now[flag] ?: continue
                if (uif.touch == Touch.PERMANENT || uif.touch == touch) continue
                exchange(0xDA, 0x00, flag.tag, byteArrayOf(touch.state.toByte(), uif.means.toByte()))
            }
        } finally {
            forgetAdmin()
        }
    }

    /** PW3 no longer presented (VERIFY with P1 FF, §7.2.2): whoever speaks to the card next has to present it. */
    fun forgetAdmin() {
        runCatching { exchange(VERIFY, 0xFF, PW3, ByteArray(0)) }
    }

    private fun withPin(ins: Int, data: ByteArray) {
        try {
            exchange(ins, 0x00, PW3, data)
        } catch (refused: Refused) {
            val sw = refused.statusWord
            throw when {
                sw == 0x6983 || sw == 0x63C0 -> Blocked(sw)
                // Counted out loud, or not: a Nitrokey 3 says 6300, a YubiKey 6982.
                sw and 0xFF00 == 0x6300 || sw == 0x6982 -> WrongPin(sw)
                else -> refused
            }
        }
    }

    private fun read(tag: Int): ByteArray = exchange(0xCA, tag shr 8, tag and 0xFF, null)

    private fun optional(tag: Int): ByteArray? = try { read(tag) } catch (_: Refused) { null }

    /** A command, with its data or, when null, with the length it expects; the answer put back together. */
    private fun exchange(ins: Int, p1: Int, p2: Int, data: ByteArray?): ByteArray {
        val head = byteArrayOf(0, ins.toByte(), p1.toByte(), p2.toByte())
        val apdu = when {
            data == null -> head + 0
            data.isEmpty() -> head
            else -> head + data.size.toByte() + data
        }
        var answer = try { channel.transceive(apdu) } finally { apdu.fill(0) }
        var sw = statusWord(answer)
        if (sw and 0xFF00 == 0x6C00 && data == null) {
            answer = channel.transceive(head + (sw and 0xFF).toByte())
            sw = statusWord(answer)
        }
        var body = answer.copyOf(answer.size - 2)
        var rounds = 0
        while (sw and 0xFF00 == 0x6100) {
            if (++rounds > 64) throw Refused(sw)
            answer = channel.transceive(byteArrayOf(0, 0xC0.toByte(), 0, 0, sw.toByte()))
            sw = statusWord(answer)
            body += answer.copyOf(answer.size - 2)
        }
        if (sw != 0x9000) throw Refused(sw)
        return body
    }

    private fun statusWord(answer: ByteArray): Int {
        if (answer.size < 2) throw CcidException("answer without a status word")
        return ((answer[answer.size - 2].toInt() and 0xFF) shl 8) or (answer[answer.size - 1].toInt() and 0xFF)
    }

    companion object {
        /** What this application accepts as a new Admin PIN: the card would take any characters, eight or more. */
        val NEW_PIN = Regex("[0-9]{8}")

        /** The card's own minimum, and what one command can carry of it with a new one behind (§4.2). */
        const val ADMIN_MIN = 8
        const val ADMIN_MAX = 127

        private val AID = byteArrayOf(0xD2.toByte(), 0x76, 0x00, 0x01, 0x24, 0x01)
        private const val NOT_FOUND = 0x6A82
        private const val APPLICATION_DATA = 0x6E
        private const val DISCRETIONARY = 0x73
        private const val IDENTIFIER = 0x4F
        private const val PW_STATUS = 0xC4
        private const val KDF = 0xF9
        private const val VERIFY = 0x20
        private const val CHANGE = 0x24
        private const val PW3 = 0x83
    }
}

/** BER-TLV, as much of it as the card's answers use. */
object Tlv {
    /** The value of the first [tag] directly inside [data], or null. */
    fun find(data: ByteArray, tag: Int): ByteArray? {
        var p = 0
        fun next() = data[p++].toInt() and 0xFF
        while (p < data.size) {
            var t = next()
            if (t and 0x1F == 0x1F) {
                if (p >= data.size) return null
                t = (t shl 8) or next()
            }
            if (p >= data.size) return null
            var length = next()
            if (length and 0x80 != 0) {
                val bytes = length and 0x7F
                if (bytes !in 1..3 || p + bytes > data.size) return null
                length = 0
                repeat(bytes) { length = (length shl 8) or next() }
            }
            if (p + length > data.size) return null
            if (t == tag) return data.copyOfRange(p, p + length)
            p += length
        }
        return null
    }
}
