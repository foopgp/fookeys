package org.foopgp.fookeys

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The LPC55's ROM bootloader, NXP's "mboot", over USB HID: what a Nitrokey 3
 * NFC shows itself as once rebooted for an update. It takes an SB2 file and
 * writes it only if Nitrokey's keys sign it. The frames and the sequence are
 * nitropy's (nitrokey/trussed/_bootloader/lpc55_upload/mboot), the reports
 * written unpadded as hidapi writes them on Linux.
 */
class Mboot private constructor(
    private val connection: UsbDeviceConnection,
    private val face: UsbInterface,
    private val output: UsbEndpoint?,
    private val input: UsbEndpoint,
) : AutoCloseable {

    class Failed(val status: Long) : IOException("LPC55 bootloader: status $status" + (STATUS[status]?.let { " ($it)" } ?: ""))

    /**
     * The SB2 file sent and written: [sent] told of each part gone, out of
     * the whole. Then the chip reset, to start the new firmware.
     */
    fun write(sb2: ByteArray, sent: (Int, Int) -> Unit) {
        // What the ROM says it takes, within one HID report: its header and the data, in one USB packet.
        val packet = minOf(maxPacketSize() ?: 32, (output?.maxPacketSize ?: input.maxPacketSize) - 4)
        command(Frames.receiveSbFile(sb2.size))
        val pause = Firmware.Sb2.firstBootTagBlock(sb2).toLong() * 16
        var paused = false
        var at = 0
        while (at < sb2.size) {
            val n = minOf(packet, sb2.size - at)
            send(Frames.report(DATA_OUT, sb2.copyOfRange(at, at + n)))
            at += n
            // The ROM given a moment as the boot commands begin, as nitropy gives it.
            if (!paused && at > pause) { Thread.sleep(100) ; paused = true }
            sent(at, sb2.size)
        }
        val done = Frames.response(receive(TIMEOUT)) ?: throw Failed(10004)
        if (done.status != 0L) throw Failed(done.status)
        // The reset: its answer, or none, the chip gone to its new firmware.
        send(Frames.report(CMD_OUT, Frames.command(RESET)))
        runCatching { receive(TIMEOUT) }
    }

    /** MAX_PACKET_SIZE, or null if the ROM does not say: nitropy then sends 32 bytes at a time. */
    private fun maxPacketSize(): Int? {
        send(Frames.report(CMD_OUT, Frames.command(GET_PROPERTY, PROPERTY_MAX_PACKET_SIZE.toLong(), 0)))
        val reply = runCatching { Frames.response(receive(TIMEOUT)) }.getOrNull() ?: return null
        return if (reply.tag == 0xA7 && reply.status == 0L && reply.params.size > 1) reply.params[1].toInt() else null
    }

    private fun command(payload: ByteArray) {
        send(Frames.report(CMD_OUT, payload))
        val reply = Frames.response(receive(TIMEOUT)) ?: throw Failed(10004)
        if (reply.status != 0L) throw Failed(reply.status)
    }

    /** A report out: on the interrupt endpoint, else as a SET_REPORT, the way HID allows both. */
    private fun send(report: ByteArray) {
        val written = if (output != null) connection.bulkTransfer(output, report, report.size, TIMEOUT)
        else connection.controlTransfer(0x21, 0x09, 0x0200 or (report[0].toInt() and 0xFF), face.id, report, report.size, TIMEOUT)
        if (written != report.size) throw IOException("LPC55 bootloader: write failed")
    }

    /** One report in: one USB packet, as hidraw gives one report per read -- a full packet would leave a larger read waiting for more. */
    private fun receive(timeout: Int): ByteArray {
        val buffer = ByteArray(input.maxPacketSize)
        val got = connection.bulkTransfer(input, buffer, buffer.size, timeout)
        if (got <= 0) throw IOException("LPC55 bootloader: no answer")
        return buffer.copyOf(got)
    }

    override fun close() {
        connection.releaseInterface(face)
        connection.close()
    }

    /** mboot frames, apart from USB: what the tests reach. */
    object Frames {
        class Response(val tag: Int, val status: Long, val params: List<Long>)

        /** A HID report: its id, a zero, the length (u16 LE), the payload. */
        fun report(id: Int, payload: ByteArray): ByteArray =
            ByteBuffer.allocate(4 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
                .put(id.toByte()).put(0).putShort(payload.size.toShort()).put(payload).array()

        /** A command: tag, flags, reserved, count, then each parameter (u32 LE). */
        fun command(tag: Int, vararg params: Long, data: Boolean = false): ByteArray =
            ByteBuffer.allocate(4 + 4 * params.size).order(ByteOrder.LITTLE_ENDIAN).apply {
                put(tag.toByte()) ; put(if (data) 1 else 0) ; put(0) ; put(params.size.toByte())
                params.forEach { putInt(it.toInt()) }
            }.array()

        fun receiveSbFile(length: Int): ByteArray = command(RECEIVE_SB_FILE, length.toLong(), data = true)

        /** A command's answer, from a CMD_IN report: null if it is anything else. */
        fun response(report: ByteArray): Response? {
            if (report.size < 12 || report[0].toInt() != CMD_IN) return null
            val at = ByteBuffer.wrap(report).order(ByteOrder.LITTLE_ENDIAN)
            val length = at.getShort(2).toInt() and 0xFFFF
            if (length < 8 || 4 + length > report.size) return null
            val count = report[7].toInt() and 0xFF
            val params = (0 until count).filter { 8 + 4 * it + 4 <= 4 + length }.map { at.getInt(8 + 4 * it).toLong() and 0xFFFFFFFFL }
            return Response(report[4].toInt() and 0xFF, params.firstOrNull() ?: -1, params)
        }
    }

    companion object {
        const val CMD_OUT = 0x01
        const val DATA_OUT = 0x02
        const val CMD_IN = 0x03
        const val GET_PROPERTY = 0x07
        const val RECEIVE_SB_FILE = 0x08
        const val RESET = 0x0B
        const val PROPERTY_MAX_PACKET_SIZE = 0x0B
        const val TIMEOUT = 2000

        /** The statuses worth a name (lpc55_upload/mboot/error_codes.py). */
        val STATUS = mapOf(
            1L to "fail", 4L to "invalid argument", 5L to "timeout", 10000L to "unknown command",
            10001L to "security violation", 10002L to "data phase aborted", 10004L to "no response",
            10101L to "signature error", 10105L to "checksum", 10106L to "CRC32 error",
            10115L to "rollback blocked", 10118L to "bad SB key",
            10201L to "memory read failed", 10202L to "memory write failed", 10207L to "memory verify failed",
            10208L to "memory write protected", 149L to "CFPA version rollback disallowed",
        )

        fun open(usb: UsbManager, device: UsbDevice): Mboot? {
            val face = (0 until device.interfaceCount).map(device::getInterface)
                .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_HID } ?: return null
            val ends = (0 until face.endpointCount).map(face::getEndpoint).filter { it.type == UsbConstants.USB_ENDPOINT_XFER_INT }
            val input = ends.firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: return null
            val output = ends.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT }
            val connection = usb.openDevice(device) ?: return null
            if (!connection.claimInterface(face, true)) {
                connection.close()
                return null
            }
            return Mboot(connection, face, output, input)
        }
    }
}
