package org.foopgp.fookeys

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class CcidTest {

    /** A reader that answers each message it is sent with the next of [answers], sequence number filled in. */
    private class Reader(vararg answers: ByteArray, override val inPacket: Int = 64) : Bulk {
        val queue = ArrayDeque(answers.toList())
        val sent = mutableListOf<ByteArray>()
        private var pending = ArrayDeque<ByteArray>()
        override val outPacket = 64

        override fun send(data: ByteArray, offset: Int, length: Int, timeout: Int): Int {
            val part = data.copyOfRange(offset, offset + length)
            if (offset == 0) sent += part else sent[sent.size - 1] = sent.last() + part
            if (offset == 0) {
                val seq = part[6]
                var answer = queue.removeFirstOrNull() ?: return length
                // A time extension comes first, then the answer itself, same sequence.
                while (true) {
                    val a = answer.copyOf().also { it[6] = seq }
                    a.toList().chunked(inPacket).forEach { pending.addLast(it.toByteArray()) }
                    if (answer[7].toInt() and 0xC0 != 0x80) break
                    answer = queue.removeFirst()
                }
            }
            return length
        }

        override fun receive(into: ByteArray, timeout: Int): Int {
            val next = pending.removeFirstOrNull() ?: return -1
            next.copyInto(into)
            return next.size
        }
    }

    private fun block(data: ByteArray, status: Int = 0, chain: Int = 0): ByteArray {
        val n = data.size
        return byteArrayOf(0x80.toByte(), n.toByte(), (n shr 8).toByte(), 0, 0, 0, 0, status.toByte(), 0, chain.toByte()) + data
    }

    private val apduLevel = CcidDescriptor(voltages = 7, protocols = 2, features = 0x40000 or 0x08)

    @Test fun descriptorFoundAmongOthers() {
        val config = byteArrayOf(9, 2, 0, 0, 1, 1, 0, 0x80.toByte(), 50)
        val ccid = ByteArray(0x36).also {
            it[0] = 0x36 ; it[1] = 0x21 ; it[5] = 7 ; it[6] = 3
            it[40] = 0x08 ; it[42] = 0x04
        }
        val found = CcidDescriptor.find(config + ccid)!!
        assertEquals(3, found.protocols)
        assertEquals(0x40008, found.features)
        assertEquals(listOf<Byte>(0), found.powerSelects())
        assertNull(CcidDescriptor.find(config))
    }

    @Test fun tpduReadersAreRefused() {
        assertThrows(CcidException::class.java) { Ccid(Reader(), CcidDescriptor(7, 2, 0x10000)) }
    }

    @Test fun powerOnGivesTheAnswerToReset() {
        val atr = byteArrayOf(0x3B, 0x8F.toByte(), 0x01)
        val reader = Reader(block(atr))
        assertArrayEquals(atr, Ccid(reader, apduLevel).powerOn())
        assertEquals(0x62.toByte(), reader.sent[0][0])
    }

    @Test fun longAnswersComeInSeveralPackets() {
        val answer = ByteArray(300) { it.toByte() } + byteArrayOf(0x90.toByte(), 0)
        val reader = Reader(block(answer))
        val got = Ccid(reader, apduLevel).transceive(byteArrayOf(0, 0xCA.toByte(), 0, 0x6E, 0))
        assertArrayEquals(answer, got)
        assertEquals(0x6F.toByte(), reader.sent[0][0])
        assertEquals(5, reader.sent[0][1].toInt())
    }

    @Test fun chainedAnswersArePutBackTogether() {
        val reader = Reader(block(byteArrayOf(1, 2), chain = 1), block(byteArrayOf(3), chain = 3), block(byteArrayOf(4, 0x90.toByte(), 0), chain = 2))
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 0x90.toByte(), 0), Ccid(reader, apduLevel).transceive(byteArrayOf(0)))
        assertEquals(0x10.toByte(), reader.sent[1][8])
    }

    @Test fun aKeyAskingForTimeAtOnceIsNotWaitingForATouch() {
        var waited = 0
        val reader = Reader(block(ByteArray(0), status = 0x80), block(byteArrayOf(0x90.toByte(), 0)))
        val ccid = Ccid(reader, apduLevel).apply { waiting = { waited++ } }
        assertArrayEquals(byteArrayOf(0x90.toByte(), 0), ccid.transceive(byteArrayOf(0)))
        assertEquals(0, waited)
    }

    private fun slowly(apdu: ByteArray): Int {
        var waited = 0
        val reader = object : Bulk by Reader(block(ByteArray(0), status = 0x80), block(byteArrayOf(0x90.toByte(), 0))) {}
        val slow = object : Bulk {
            override fun send(data: ByteArray, offset: Int, length: Int, timeout: Int) = reader.send(data, offset, length, timeout)
            override fun receive(into: ByteArray, timeout: Int): Int { Thread.sleep(1_600) ; return reader.receive(into, timeout) }
            override val outPacket = reader.outPacket
            override val inPacket = reader.inPacket
        }
        val ccid = Ccid(slow, apduLevel).apply { waiting = { waited++ } }
        assertArrayEquals(byteArrayOf(0x90.toByte(), 0), ccid.transceive(apdu))
        return waited
    }

    @Test fun aKeyAskingForTimeLongToSignSaysItIsWaiting() {
        assertEquals(1, slowly(byteArrayOf(0x00, 0x2A, 0x9E.toByte(), 0x9A.toByte())))
        assertEquals(1, slowly(byteArrayOf(0x00, 0x88.toByte(), 0x00, 0x00)))
    }

    /** A Nitrokey 3 takes three seconds to import a P-384 key, and asks for time meanwhile. */
    @Test fun aKeyAskingForTimeLongToImportIsNotWaitingForATouch() {
        assertEquals(0, slowly(byteArrayOf(0x00, 0xDB.toByte(), 0x3F, 0xFF.toByte())))
        assertEquals(0, slowly(byteArrayOf(0x00, 0xE6.toByte(), 0x00, 0x00)))
    }

    @Test fun noKeyInTheSlotIsAnError() {
        assertThrows(CcidException::class.java) { Ccid(Reader(block(ByteArray(0), status = 0x02)), apduLevel).transceive(byteArrayOf(0)) }
    }
}
