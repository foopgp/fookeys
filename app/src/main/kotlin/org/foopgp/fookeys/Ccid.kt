package org.foopgp.fookeys

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/*
 * A security key plugged in over USB speaks CCID, the USB class of smart-card
 * readers (USB-IF, "Smart Card CCID", revision 1.1): APDUs travel wrapped in
 * ten-byte headers over two bulk pipes. Ported from OpenKeychain
 * (securitytoken/usb, Copyright (C) 2016-2017 Schürmann & Breitmoser GbR,
 * GPL-3.0-or-later), keeping what the keys we know need: exchanges at APDU
 * level, short or extended. Readers that exchange at TPDU level (T=1 blocks)
 * are refused by name for now.
 */

/** The two bulk pipes of a CCID interface: all that cannot run on a plain JVM. */
interface Bulk {
    /** Bytes sent, or a negative number. */
    fun send(data: ByteArray, offset: Int, length: Int, timeout: Int): Int

    /** Bytes received into [into], or a negative number when nothing came. */
    fun receive(into: ByteArray, timeout: Int): Int

    val outPacket: Int
    val inPacket: Int
}

/** What the class descriptor of the reader says it can do (CCID §5.1). */
class CcidDescriptor(val voltages: Int, val protocols: Int, val features: Int) {

    val automaticVoltage get() = features and AUTOMATIC_VOLTAGE != 0
    val apduLevel get() = features and (SHORT_APDU or EXTENDED_APDU) != 0
    val tpduLevel get() = features and TPDU != 0

    /** The voltages to try at power-on, as bPowerSelect values: 0 lets the reader choose. */
    fun powerSelects(): List<Byte> =
        if (automaticVoltage) listOf(0)
        else listOf(1 to 1, 2 to 2, 3 to 4).filter { (_, mask) -> voltages and mask != 0 }.map { it.first.toByte() }
            .ifEmpty { listOf(0) }

    companion object {
        private const val LENGTH = 0x36
        private const val TYPE = 0x21
        private const val AUTOMATIC_VOLTAGE = 0x00008
        private const val TPDU = 0x10000
        private const val SHORT_APDU = 0x20000
        private const val EXTENDED_APDU = 0x40000

        /** The CCID descriptor among a device's raw descriptors, if there is one. */
        fun find(raw: ByteArray): CcidDescriptor? {
            val buf = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            while (buf.remaining() >= 2) {
                val at = buf.position()
                val length = buf.get().toInt() and 0xFF
                val type = buf.get().toInt() and 0xFF
                if (length < 2) return null
                if (type == TYPE && length == LENGTH && raw.size >= at + LENGTH) {
                    buf.position(at + 5)
                    val voltages = buf.get().toInt() and 0xFF
                    val protocols = buf.getInt()
                    buf.position(at + 40)
                    return CcidDescriptor(voltages, protocols, buf.getInt())
                }
                buf.position(minOf(raw.size, at + length))
            }
            return null
        }
    }
}

/** The reader said no, or said nothing, or said something we do not speak. */
class CcidException(message: String) : IOException(message)

/**
 * One reader, one slot, one APDU at a time.
 *
 * [waiting] is called when the key asks for more time (a CCID time
 * extension) on a command that may want a touch: what a key does while it
 * waits for one.
 */
class Ccid(private val bulk: Bulk, private val descriptor: CcidDescriptor) {

    var waiting: (() -> Unit)? = null

    /** What happens on the wire, said without its content: commands by their INS, answers by their status word. */
    var trace: ((String) -> Unit)? = null

    private var sequence: Byte = 0
    private val buffer = ByteArray(maxOf(bulk.inPacket, HEADER))

    init {
        if (!descriptor.apduLevel) throw CcidException(
            if (descriptor.tpduLevel) "reader exchanges TPDUs, not APDUs: not supported yet" else "reader exchanges characters: not supported",
        )
    }

    /** Powers the key up; its answer to reset. */
    @Synchronized
    fun powerOn(): ByteArray {
        drain()
        var last: CcidException? = null
        for (select in descriptor.powerSelects()) {
            val seq = sequence++
            send(byteArrayOf(POWER_ON, 0, 0, 0, 0, SLOT, seq, select, 0, 0))
            try {
                return receive(seq).data.also { trace?.invoke("powered at select $select, ATR ${it.size} bytes") }
            } catch (wrong: CcidException) {
                trace?.invoke("power-on at select $select: ${wrong.message}")
                last = wrong
                val off = sequence++
                send(byteArrayOf(POWER_OFF, 0, 0, 0, 0, SLOT, off, 0, 0, 0))
                runCatching { receive(off) }
            }
        }
        throw last ?: CcidException("could not power the key")
    }

    /** An APDU, its answer -- chained answers put back together. */
    @Synchronized
    fun transceive(apdu: ByteArray): ByteArray {
        touchable = apdu.size > 1 && (apdu[1].toInt() and 0xFF) in TOUCHABLE
        val answer = chained(apdu)
        trace?.invoke("INS %02X (%d bytes) -> %d bytes, SW %s".format(
            if (apdu.size > 1) apdu[1].toInt() and 0xFF else 0, apdu.size, answer.size,
            if (answer.size >= 2) "%02X%02X".format(answer[answer.size - 2], answer[answer.size - 1]) else "-"))
        return answer
    }

    private fun chained(apdu: ByteArray): ByteArray {
        val first = xfr(apdu, LEVEL_SINGLE)
        if (first.chain != CHAIN_BEGIN) return first.data
        val all = ByteArrayOutputStream().apply { write(first.data) }
        do {
            val next = xfr(ByteArray(0), LEVEL_CONTINUE_RESPONSE)
            all.write(next.data)
        } while (next.chain == CHAIN_MORE)
        return all.toByteArray()
    }

    private class Block(val status: Int, val error: Int, val chain: Int, val data: ByteArray)

    private var sentAt = 0L

    /** Whether the command on the wire is one a touch may be asked for. */
    private var touchable = false

    private fun xfr(payload: ByteArray, level: Int): Block {
        sentAt = System.currentTimeMillis()
        val seq = sequence++
        val n = payload.size
        val header = byteArrayOf(
            XFR_BLOCK, n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte(),
            SLOT, seq, 0, (level and 0xFF).toByte(), (level shr 8).toByte(),
        )
        send(header + payload)
        return receive(seq)
    }

    private fun send(data: ByteArray) {
        var sent = 0
        while (sent < data.size) {
            val chunk = minOf(bulk.outPacket, data.size - sent)
            if (bulk.send(data, sent, chunk, TIMEOUT) != chunk) throw CcidException("could not send to the key")
            sent += chunk
        }
    }

    private fun receive(seq: Byte): Block {
        while (true) {
            val block = receiveOnce(seq)
            when (block.status shr 6 and 0x03) {
                STATUS_TIME_EXTENSION -> {
                    trace?.invoke("time extension")
                    // Keys ask for time for their own work too -- a Nitrokey 3 takes three seconds
                    // to import a P-384 key: only a long wait on a command that uses a key is one for a touch.
                    if (touchable && System.currentTimeMillis() - sentAt > TOUCH_AFTER) waiting?.invoke()
                }
                STATUS_OK -> if (block.status and 0x03 == 0) return block
                    else throw CcidException("no key in the reader (ICC status ${block.status and 0x03})")
                else -> throw CcidException("the reader failed (error ${block.error})")
            }
        }
    }

    private fun receiveOnce(seq: Byte): Block {
        var read = -1
        for (attempt in 0..3) {
            read = bulk.receive(buffer, TIMEOUT)
            if (read > 0) break
        }
        if (read < HEADER) throw CcidException("no answer from the key")
        if (buffer[0] != DATA_BLOCK) throw CcidException("unexpected message ${buffer[0]}")
        if (buffer[6] != seq) throw CcidException("answer out of sequence")
        val length = ByteBuffer.wrap(buffer, 1, 4).order(ByteOrder.LITTLE_ENDIAN).getInt()
        if (length < 0 || length > MAX_DATA) throw CcidException("answer too long")
        val status = buffer[7].toInt() and 0xFF
        val error = buffer[8].toInt() and 0xFF
        val chain = buffer[9].toInt() and 0xFF
        val data = ByteArray(length)
        var have = minOf(read - HEADER, length)
        System.arraycopy(buffer, HEADER, data, 0, have)
        while (have < length) {
            val more = bulk.receive(buffer, TIMEOUT)
            if (more < 0) throw CcidException("answer cut short")
            val take = minOf(more, length - have)
            System.arraycopy(buffer, 0, data, have, take)
            have += take
        }
        return Block(status, error, chain, data)
    }

    /** Whatever an earlier session left in the pipe. */
    private fun drain() {
        while (bulk.receive(buffer, DRAIN_TIMEOUT) > 0) Unit
    }

    companion object {
        private const val HEADER = 10
        private const val MAX_DATA = 65_544
        private const val TIMEOUT = 5_000
        private const val DRAIN_TIMEOUT = 100
        private const val TOUCH_AFTER = 1_500L

        /**
         * The commands a card may ask a touch for (OpenPGP card 3.4, DO D6-D8,
         * "user interaction flag"): PSO, which signs and decrypts, and
         * INTERNAL AUTHENTICATE.
         */
        private val TOUCHABLE = setOf(0x2A, 0x88)

        private const val POWER_ON: Byte = 0x62
        private const val POWER_OFF: Byte = 0x63
        private const val XFR_BLOCK: Byte = 0x6F
        private const val DATA_BLOCK: Byte = 0x80.toByte()
        private const val SLOT: Byte = 0

        private const val STATUS_OK = 0
        private const val STATUS_TIME_EXTENSION = 2

        private const val LEVEL_SINGLE = 0x0000
        private const val LEVEL_CONTINUE_RESPONSE = 0x0010
        private const val CHAIN_BEGIN = 1
        private const val CHAIN_MORE = 3
    }
}
