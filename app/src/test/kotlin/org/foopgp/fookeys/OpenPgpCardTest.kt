package org.foopgp.fookeys

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class OpenPgpCardTest {

    private fun hex(s: String) = s.replace(" ", "").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun ByteArray.hex() = joinToString("") { "%02X".format(it) }

    /** A card in memory, which cuts the old and new PIN where its own ends, as a Nitrokey 3 does. */
    private inner class Card(var pin: String = "12345678", val wrapped: Boolean = true, val kdf: String? = null) : CardChannel {
        val sent = mutableListOf<String>()
        var attempts = 3
        var proved = false
        val uif = mutableMapOf(0xD6 to "0020", 0xD7 to "0220", 0xD8 to "0120")

        override fun transceive(apdu: ByteArray): ByteArray {
            sent += apdu.hex()
            val p1 = apdu[2].toInt() and 0xFF
            val p2 = apdu[3].toInt() and 0xFF
            val data = if (apdu.size > 5) apdu.copyOfRange(5, apdu.size) else ByteArray(0)
            return hex(
                when (apdu[1].toInt() and 0xFF) {
                    0xA4 -> "9000"
                    0xCA -> when (p2) {
                        0x6E -> {
                            val inside = "4F10D276000124010304000F12345678 0000" + "7309C407007F7F7F0300%02X".format(attempts)
                            (if (wrapped) "6E1D$inside" else inside) + "9000"
                        }
                        0xF9 -> kdf?.plus("9000") ?: "6A88"
                        else -> uif[p2]?.plus("9000") ?: "6A88"
                    }
                    0x20 -> if (p1 == 0xFF) { proved = false ; "9000" } else check(String(data))
                    0x24 -> {
                        val all = String(data)
                        check(all.take(pin.length)).also { if (it == "9000") pin = all.drop(pin.length) }
                    }
                    0xDA -> if (proved) { uif[p2] = data.hex() ; "9000" } else "6982"
                    else -> "6D00"
                },
            )
        }

        private fun check(typed: String): String = when {
            attempts == 0 -> "6983"
            typed == pin -> { attempts = 3 ; proved = true ; "9000" }
            else -> { attempts-- ; "6300" }
        }
    }

    @Test fun readsTheStateWrappedOrNot() {
        for (wrapped in listOf(true, false)) {
            val state = OpenPgpCard(Card(wrapped = wrapped)).state()
            assertEquals("3.4", state.version)
            assertEquals("12345678", state.serial)
            assertEquals(3, state.adminAttempts)
            assertFalse(state.derived)
            assertEquals(OpenPgpCard.Touch.OFF, state.flags.getValue(OpenPgpCard.Flag.SIGNATURE).touch)
            assertEquals(OpenPgpCard.Touch.PERMANENT, state.flags.getValue(OpenPgpCard.Flag.DECRYPTION).touch)
            assertEquals(OpenPgpCard.Touch.ON, state.flags.getValue(OpenPgpCard.Flag.AUTHENTICATION).touch)
        }
    }

    @Test fun aCardWithoutFlagsHasNone() {
        assertTrue(OpenPgpCard(Card().apply { uif.clear() }).state().flags.isEmpty())
    }

    @Test fun derivedPinsAreSeen() {
        assertFalse(OpenPgpCard(Card(kdf = "F903810100")).state().derived)
        assertFalse(OpenPgpCard(Card(kdf = "810100")).state().derived)
        assertTrue(OpenPgpCard(Card(kdf = "810103820108")).state().derived)
    }

    @Test fun aWrongPinThenABlockedOne() {
        val card = OpenPgpCard(Card())
        repeat(3) { assertThrows(OpenPgpCard.WrongPin::class.java) { card.verifyAdmin("87654321") } }
        assertThrows(OpenPgpCard.Blocked::class.java) { card.verifyAdmin("12345678") }
    }

    @Test fun changesTheAdminPin() {
        val held = Card(pin = "old admin pin")
        OpenPgpCard(held).changeAdmin("old admin pin", "24681357")
        assertEquals("24681357", held.pin)
    }

    /** Sent straight, "123456789" + "24681357" would pass and leave "924681357" as the PIN. */
    @Test fun anOldPinTooLongChangesNothing() {
        val held = Card()
        assertThrows(OpenPgpCard.WrongPin::class.java) { OpenPgpCard(held).changeAdmin("123456789", "24681357") }
        assertEquals("12345678", held.pin)
        assertEquals(2, held.attempts)
    }

    @Test fun aNewPinIsEightDigits() {
        val held = Card()
        for (bad in listOf("1234567", "123456789", "1234567a", "١٢٣٤٥٦٧٨")) {
            assertThrows(IllegalArgumentException::class.java) { OpenPgpCard(held).changeAdmin("12345678", bad) }
        }
        assertTrue(held.sent.isEmpty())
    }

    @Test fun writesOnlyTheFlagsThatChange() {
        val held = Card()
        OpenPgpCard(held).setFlags("12345678", OpenPgpCard.Flag.entries.associateWith { if (it == OpenPgpCard.Flag.SIGNATURE) OpenPgpCard.Touch.ON else OpenPgpCard.Touch.OFF })
        assertEquals(listOf("00DA00D6020120", "00DA00D8020020"), held.sent.filter { it.startsWith("00DA") })
        assertEquals(mapOf(0xD6 to "0120", 0xD7 to "0220", 0xD8 to "0020"), held.uif)
        assertFalse(held.proved)
    }

    @Test fun aWrongPinWritesNoFlag() {
        val held = Card()
        assertThrows(OpenPgpCard.WrongPin::class.java) { OpenPgpCard(held).setFlags("87654321", mapOf(OpenPgpCard.Flag.SIGNATURE to OpenPgpCard.Touch.ON)) }
        assertTrue(held.sent.none { it.startsWith("00DA") })
    }

    @Test fun aFlagSetForGoodStays() {
        val held = Card()
        val card = OpenPgpCard(held)
        card.setFlags("12345678", mapOf(OpenPgpCard.Flag.SIGNATURE to OpenPgpCard.Touch.PERMANENT))
        assertEquals("0220", held.uif[0xD6])
        card.setFlags("12345678", mapOf(OpenPgpCard.Flag.SIGNATURE to OpenPgpCard.Touch.OFF))
        assertEquals("0220", held.uif[0xD6])
    }

    /** A YubiKey's 03 and 04: on and permanent, the touch good for a while. */
    @Test fun cachedTouchesAreReadAsTheirOwn() {
        assertEquals(OpenPgpCard.Touch.ON, OpenPgpCard.Uif(3, 0x20).touch)
        assertEquals(OpenPgpCard.Touch.PERMANENT, OpenPgpCard.Uif(4, 0x20).touch)
    }
}
