package org.foopgp.fookeys

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.SecureRandom

/**
 * CTAPHID, the FIDO HID transport (CTAP 2.1 §11.2.4), on a Nitrokey 3 in its
 * normal mode: what the admin app of its firmware answers to. Commands and
 * replies as nitropy has them (nitrokey/trussed/admin_app.py).
 */
class Ctaphid private constructor(
    private val connection: UsbDeviceConnection,
    private val face: UsbInterface,
    private val output: UsbEndpoint,
    private val input: UsbEndpoint,
) : AutoCloseable {

    private var channel = BROADCAST

    /** A command and its reply; KEEPALIVE skipped, ERROR thrown. Waits [patience] ms at most for each packet. */
    fun call(command: Int, data: ByteArray = ByteArray(0), patience: Int = 5000): ByteArray {
        for (packet in Frames.split(channel, command, data, output.maxPacketSize)) {
            if (connection.bulkTransfer(output, packet, packet.size, 2000) != packet.size) throw IOException("CTAPHID: write failed")
        }
        val reading = Frames.Reading(channel, command)
        val packet = ByteArray(input.maxPacketSize)
        while (!reading.done) {
            val got = connection.bulkTransfer(input, packet, packet.size, patience)
            if (got <= 0) throw IOException("CTAPHID: no reply")
            reading.take(packet.copyOf(got))
        }
        return reading.message()
    }

    private fun init() {
        val nonce = ByteArray(8).also { SecureRandom().nextBytes(it) }
        val reply = call(INIT, nonce)
        if (reply.size < 17 || !reply.copyOf(8).contentEquals(nonce)) throw IOException("CTAPHID: bad INIT reply")
        channel = reply.copyOfRange(8, 12)
    }

    /** The firmware's version: a string, or packed in four bytes by older ones. */
    fun version(): String {
        val reply = call(VERSION, byteArrayOf(1))
        return Frames.version(reply)
    }

    /** STATUS, or null from a firmware too old to have it (CTAPHID error 1). */
    fun status(): Status? = try {
        Status.of(call(ADMIN, byteArrayOf(STATUS.toByte())))
    } catch (e: Frames.Error) {
        if (e.code == 1) null else throw e
    }

    override fun close() {
        connection.releaseInterface(face)
        connection.close()
    }

    /** What STATUS says (admin_app.py): flags, room left, the chip. */
    class Status(val initStatus: Int, val ifsBlocks: Int?, val variant: Variant?) {
        enum class Variant { USBIP, LPC55, NRF52 }
        companion object {
            fun of(reply: ByteArray): Status? {
                if (reply.isEmpty()) return null
                val variant = if (reply.size >= 5) Variant.entries.getOrNull(reply[4].toInt() and 0xFF) else null
                val ifs = if (reply.size >= 4) reply[1].toInt() and 0xFF else null
                return Status(reply[0].toInt() and 0xFF, ifs, variant)
            }
        }
    }

    companion object {
        private val BROADCAST = byteArrayOf(-1, -1, -1, -1)
        const val INIT = 0x06
        const val VERSION = 0x61
        const val UPDATE = 0x51
        const val ADMIN = 0x72
        const val STATUS = 0x80

        /** The key's FIDO interface, claimed, with a channel of its own: or null if it has none. */
        fun open(usb: UsbManager, device: UsbDevice): Ctaphid? {
            val face = (0 until device.interfaceCount).map(device::getInterface)
                .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_HID } ?: return null
            val ends = (0 until face.endpointCount).map(face::getEndpoint).filter { it.type == UsbConstants.USB_ENDPOINT_XFER_INT }
            val output = ends.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: return null
            val input = ends.firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: return null
            val connection = usb.openDevice(device) ?: return null
            if (!connection.claimInterface(face, true)) {
                connection.close()
                return null
            }
            return Ctaphid(connection, face, output, input).apply {
                try { init() } catch (e: IOException) { close() ; throw e }
            }
        }
    }
}

/** CTAPHID packets, apart from USB: what the tests reach. */
object Frames {

    class Error(val code: Int) : IOException("CTAPHID error $code")

    /** A message in packets of [size] bytes, zero-padded: the first with command and length, the others numbered. */
    fun split(channel: ByteArray, command: Int, data: ByteArray, size: Int): List<ByteArray> {
        val packets = mutableListOf<ByteArray>()
        val first = ByteArray(size)
        channel.copyInto(first)
        first[4] = (command or 0x80).toByte()
        first[5] = (data.size shr 8).toByte()
        first[6] = data.size.toByte()
        var at = minOf(data.size, size - 7)
        data.copyInto(first, 7, 0, at)
        packets += first
        var sequence = 0
        while (at < data.size) {
            val next = ByteArray(size)
            channel.copyInto(next)
            next[4] = sequence++.toByte()
            val n = minOf(data.size - at, size - 5)
            data.copyInto(next, 5, at, at + n)
            at += n
            packets += next
        }
        return packets
    }

    /** A reply as it comes, packet after packet. */
    class Reading(private val channel: ByteArray, private val command: Int) {
        private val out = ByteArrayOutputStream()
        private var length = -1
        private var sequence = 0
        val done get() = length >= 0 && out.size() >= length

        fun take(packet: ByteArray) {
            if (packet.size < 5 || !packet.copyOf(4).contentEquals(channel)) return
            val kind = packet[4].toInt() and 0xFF
            if (length < 0) {
                when (kind) {
                    0xBB -> return
                    0xBF -> throw Error(packet[7].toInt() and 0xFF)
                    command or 0x80 -> {
                        length = ((packet[5].toInt() and 0xFF) shl 8) or (packet[6].toInt() and 0xFF)
                        out.write(packet, 7, minOf(length, packet.size - 7))
                    }
                    else -> throw IOException("CTAPHID: unexpected reply 0x%02x".format(kind))
                }
            } else {
                if (kind != sequence++) throw IOException("CTAPHID: packet out of sequence")
                out.write(packet, 5, minOf(length - out.size(), packet.size - 5))
            }
        }

        fun message(): ByteArray = out.toByteArray().copyOf(length)
    }

    /** VERSION's reply: four bytes packed (major 10 bits, minor 16, patch 6), or the version as text. */
    fun version(reply: ByteArray): String =
        if (reply.size == 4) {
            val v = ((reply[0].toLong() and 0xFF) shl 24) or ((reply[1].toLong() and 0xFF) shl 16) or
                ((reply[2].toLong() and 0xFF) shl 8) or (reply[3].toLong() and 0xFF)
            "${v shr 22}.${(v shr 6) and 0xFFFF}.${v and 0x3F}"
        } else {
            String(reply, Charsets.UTF_8).trim()
        }
}
