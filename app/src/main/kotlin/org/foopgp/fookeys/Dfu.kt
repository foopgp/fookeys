package org.foopgp.fookeys

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.zip.CRC32
import java.util.zip.ZipInputStream

/**
 * The nRF52's bootloader, Nordic's Secure DFU over a serial line: what a
 * Nitrokey 3A mini shows itself as once rebooted for an update -- a CDC-ACM
 * serial port over USB. The package, its checks and the sequence are
 * nitropy's (nitrokey/trussed/_bootloader/nrf52.py, nrf52_upload/dfu);
 * docs/PROTOCOLS.md, section 5.
 */
object Dfu {

    /** The application image and its init packet, out of the DFU package, checked. */
    class Image(val init: ByteArray, val bin: ByteArray, val version: Version)

    /**
     * Nitrokey's key for its nRF52 images (nitrokey/nk3/__init__.py): the
     * bootloader checks the init packet against it again.
     */
    private const val NITROKEY_KEY =
        "3059301306072a8648ce3d020106082a8648ce3d03010703420004a0849b19007ccd4661c01c533804b7fd0c4d8c0e7583653f1f36a8331afff298b542bd00a3dc47c16bf428ac4d2864137d63f702d89e5b42674e0549b4232618"

    fun image(pack: ByteArray, version: Version): Image {
        val files = mutableMapOf<String, ByteArray>()
        ZipInputStream(pack.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory) files[entry.name] = zip.readBytes()
            }
        }
        val manifest = String(files["manifest.json"] ?: throw IOException("nRF52 image: no manifest"), Charsets.UTF_8)
        fun named(field: String) = Regex("\"$field\"\\s*:\\s*\"([^\"]*)\"").find(manifest)?.groupValues?.get(1)
            ?: throw IOException("nRF52 image: no $field")
        val dat = files[named("dat_file")] ?: throw IOException("nRF52 image: no init packet")
        val bin = files[named("bin_file")] ?: throw IOException("nRF52 image: no application")
        // dfu.Packet: signed_command (2) = { command (1) = { init (2) }, signature (3) }.
        val signed = Proto.field(dat, 2) ?: throw IOException("nRF52 image: init packet not signed")
        val command = Proto.field(signed, 1) ?: throw IOException("nRF52 image: no command")
        val init = Proto.field(command, 2) ?: throw IOException("nRF52 image: no init command")
        val signature = Proto.field(signed, 3) ?: throw IOException("nRF52 image: no signature")
        val appSize = Proto.varint(init, 7) ?: throw IOException("nRF52 image: no size")
        if (appSize != bin.size.toLong()) throw IOException("nRF52 image: size ${bin.size}, not $appSize")
        val hash = Proto.field(Proto.field(init, 8) ?: throw IOException("nRF52 image: no hash"), 2)
        if (hash == null || !hash.contentEquals(Firmware.sha256(bin).reversedArray())) throw IOException("nRF52 image: hash does not match")
        val packed = Proto.varint(init, 1) ?: throw IOException("nRF52 image: no version")
        val said = Version((packed shr 22).toInt(), ((packed shr 6) and 0xFFFF).toInt(), (packed and 0x3F).toInt())
        if (said != version.core()) throw IOException("nRF52 image: version $said, not $version")
        if (!signedByNitrokey(init, signature)) throw IOException("nRF52 image: not signed by Nitrokey")
        return Image(dat, bin, said)
    }

    /** ECDSA P-256 over the init command; r and s each little-endian, as Nordic writes them. */
    private fun signedByNitrokey(init: ByteArray, signature: ByteArray): Boolean {
        if (signature.size != 64) return false
        val r = BigInteger(1, signature.copyOfRange(0, 32).reversedArray())
        val s = BigInteger(1, signature.copyOfRange(32, 64).reversedArray())
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(hexBytes(NITROKEY_KEY)))
        return Signature.getInstance("SHA256withECDSA").run {
            initVerify(key)
            update(init)
            verify(der(r, s))
        }
    }

    private fun der(r: BigInteger, s: BigInteger): ByteArray {
        fun integer(v: BigInteger) = v.toByteArray().let { byteArrayOf(0x02, it.size.toByte()) + it }
        val body = integer(r) + integer(s)
        return byteArrayOf(0x30, body.size.toByte()) + body
    }

    private fun hexBytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(2 * it, 2 * it + 2).toInt(16).toByte() }

    /** The few protobuf readings the init packet needs: a field's bytes, or its varint. */
    object Proto {
        private class Reader(val b: ByteArray) {
            var at = 0
            fun varint(): Long {
                var out = 0L
                var shift = 0
                while (true) {
                    if (at >= b.size) throw IOException("protobuf: cut short")
                    val x = b[at++].toInt() and 0xFF
                    out = out or ((x and 0x7F).toLong() shl shift)
                    if (x and 0x80 == 0) return out
                    shift += 7
                }
            }
        }

        /** Each field as (number, varint value or bytes). */
        private fun fields(b: ByteArray): List<Pair<Int, Any>> {
            val r = Reader(b)
            val out = mutableListOf<Pair<Int, Any>>()
            while (r.at < b.size) {
                val key = r.varint()
                val number = (key shr 3).toInt()
                when ((key and 7).toInt()) {
                    0 -> out += number to r.varint()
                    2 -> {
                        val n = r.varint().toInt()
                        if (n < 0 || r.at + n > b.size) throw IOException("protobuf: cut short")
                        out += number to b.copyOfRange(r.at, r.at + n)
                        r.at += n
                    }
                    5 -> r.at += 4
                    1 -> r.at += 8
                    else -> throw IOException("protobuf: unknown wire type")
                }
            }
            return out
        }

        fun field(b: ByteArray, number: Int): ByteArray? = fields(b).firstOrNull { it.first == number && it.second is ByteArray }?.second as ByteArray?
        fun varint(b: ByteArray, number: Int): Long? = fields(b).firstOrNull { it.first == number && it.second is Long }?.second as Long?
    }

    /** SLIP framing: C0 ends a frame, C0 and DB inside escaped as DB DC and DB DD. */
    object Slip {
        fun encode(frame: ByteArray): ByteArray = ByteArrayOutputStream().apply {
            for (x in frame) when (x.toInt() and 0xFF) {
                0xC0 -> { write(0xDB) ; write(0xDC) }
                0xDB -> { write(0xDB) ; write(0xDD) }
                else -> write(x.toInt())
            }
            write(0xC0)
        }.toByteArray()

        /** Bytes as they come, frames out when whole. */
        class Decoder {
            private val out = ByteArrayOutputStream()
            private var escaped = false
            private var broken = false

            /** A whole frame, when [x] ends one; a damaged one is dropped. */
            fun take(x: Int): ByteArray? {
                if (x == 0xC0) {
                    val frame = out.toByteArray().takeUnless { broken }
                    out.reset() ; escaped = false ; broken = false
                    return frame
                }
                if (escaped) {
                    escaped = false
                    when (x) { 0xDC -> out.write(0xC0) ; 0xDD -> out.write(0xDB) ; else -> broken = true }
                } else if (x == 0xDB) escaped = true else out.write(x)
                return null
            }
        }
    }

    /** What the DFU speaks over: frames out, frames in (null after [timeout] ms of nothing). */
    interface Line {
        fun send(frame: ByteArray)
        fun receive(timeout: Int): ByteArray?
    }

    class Failed(val opcode: Int, val result: Int, val extended: Int?) :
        IOException("nRF52 bootloader: opcode $opcode, result $result" + (extended?.let { " (${EXTENDED.getOrNull(it) ?: it})" } ?: ""))

    /** The extended errors (dfu_transport.py): the fifth, a downgrade refused. */
    private val EXTENDED = listOf(
        "none", "invalid code", "wrong command format", "unknown command", "init command invalid",
        "firmware version too low", "hardware version mismatch", "SoftDevice version mismatch", "signature missing",
        "wrong hash type", "hash failed", "wrong signature type", "verification failed", "insufficient space", "firmware already present",
    )

    private const val CREATE = 0x01
    private const val SET_PRN = 0x02
    private const val CHECKSUM = 0x03
    private const val EXECUTE = 0x04
    private const val SELECT = 0x06
    private const val MTU = 0x07
    private const val WRITE = 0x08
    private const val PING = 0x09
    private const val COMMAND_OBJECT = 0x01
    private const val DATA_OBJECT = 0x02

    /**
     * The image sent and written, as nitropy sends it (dfu_transport_serial.py):
     * ping, no receipts, the MTU; the init packet as a command object, then
     * the application in data objects, each checked by CRC before it is
     * executed. The bootloader starts the new firmware by itself after.
     */
    fun write(line: Line, image: Image, sent: (Int, Int) -> Unit) {
        ping(line)
        request(line, byteArrayOf(SET_PRN.toByte(), 0, 0))
        val mtu = u16(request(line, byteArrayOf(MTU.toByte())), 0)
        // Each byte may be escaped, and the opcode goes with the data.
        val chunk = (mtu - 1) / 2 - 1
        if (chunk <= 0) throw IOException("nRF52 bootloader: MTU $mtu")

        // The init packet: resumed if it is all there already, else sent whole.
        val selected = request(line, byteArrayOf(SELECT.toByte(), COMMAND_OBJECT.toByte()))
        val most = u32(selected, 0)
        if (image.init.size > most) throw IOException("nRF52 bootloader: init packet too large")
        val offset = u32(selected, 4).toInt()
        val crc = u32(selected, 8)
        if (offset > 0 && offset <= image.init.size && crc == crc32(image.init, 0, offset)) {
            stream(line, image.init, offset, image.init.size, chunk)
        } else {
            request(line, byteArrayOf(CREATE.toByte(), COMMAND_OBJECT.toByte()) + le32(image.init.size.toLong()))
            stream(line, image.init, 0, image.init.size, chunk)
        }
        request(line, byteArrayOf(EXECUTE.toByte()))

        // The application, object after object, from wherever a broken update left it.
        val data = request(line, byteArrayOf(SELECT.toByte(), DATA_OBJECT.toByte()))
        val size = u32(data, 0).toInt()
        var from = u32(data, 4).toInt()
        if (from > 0) {
            if (from > image.bin.size || crc32(image.bin, 0, from) != u32(data, 8)) {
                from -= if (from % size == 0) size else from % size
                if (from < 0) from = 0
            }
            if (from % size != 0) {
                val end = minOf(from - from % size + size, image.bin.size)
                stream(line, image.bin, from, end, chunk)
                request(line, byteArrayOf(EXECUTE.toByte()))
                from = end
            }
        }
        var at = from
        while (at < image.bin.size) {
            val end = minOf(at + size, image.bin.size)
            request(line, byteArrayOf(CREATE.toByte(), DATA_OBJECT.toByte()) + le32((end - at).toLong()))
            stream(line, image.bin, at, end, chunk)
            request(line, byteArrayOf(EXECUTE.toByte()))
            at = end
            sent(at, image.bin.size)
        }
    }

    /** [from, end) of [data] written, then the bootloader's offset and CRC checked against ours. */
    private fun stream(line: Line, data: ByteArray, from: Int, end: Int, chunk: Int) {
        var at = from
        while (at < end) {
            val n = minOf(chunk, end - at)
            line.send(byteArrayOf(WRITE.toByte()) + data.copyOfRange(at, at + n))
            at += n
        }
        val said = request(line, byteArrayOf(CHECKSUM.toByte()))
        if (u32(said, 0).toInt() != end || u32(said, 4) != crc32(data, 0, end)) throw IOException("nRF52 bootloader: CRC or offset mismatch")
    }

    /** Pings until the bootloader answers, 30 seconds at most. */
    private fun ping(line: Line) {
        var id = 1
        val until = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < until) {
            line.send(byteArrayOf(PING.toByte(), id.toByte()))
            val reply = line.receive(1000)
            if (reply != null && reply.size >= 3 && reply[0].toInt() and 0xFF == 0x60 && reply[1].toInt() == PING) return
            id = (id + 1) and 0xFF
        }
        throw IOException("nRF52 bootloader: no answer to ping")
    }

    /** A request and its answer's payload: what follows 60, the opcode and the result. */
    private fun request(line: Line, frame: ByteArray): ByteArray {
        line.send(frame)
        val reply = line.receive(30_000) ?: throw IOException("nRF52 bootloader: no answer")
        if (reply.size < 3 || reply[0].toInt() and 0xFF != 0x60 || reply[1] != frame[0]) throw IOException("nRF52 bootloader: unexpected answer")
        val result = reply[2].toInt() and 0xFF
        if (result != 0x01) throw Failed(frame[0].toInt(), result, if (result == 0x0B && reply.size > 3) reply[3].toInt() and 0xFF else null)
        return reply.copyOfRange(3, reply.size)
    }

    fun crc32(data: ByteArray, from: Int, end: Int): Long = CRC32().apply { update(data, from, end - from) }.value

    private fun u16(b: ByteArray, at: Int): Int {
        if (b.size < at + 2) throw IOException("nRF52 bootloader: answer cut short")
        return (b[at].toInt() and 0xFF) or ((b[at + 1].toInt() and 0xFF) shl 8)
    }

    private fun u32(b: ByteArray, at: Int): Long {
        if (b.size < at + 4) throw IOException("nRF52 bootloader: answer cut short")
        return (0..3).fold(0L) { v, i -> v or ((b[at + i].toLong() and 0xFF) shl (8 * i)) }
    }

    fun le32(v: Long) = ByteArray(4) { (v shr (8 * it)).toByte() }

    /**
     * The serial line over USB, CDC-ACM: line coding and DTR/RTS set on the
     * control interface (CDC 1.2, as Linux's cdc-acm does on open), the
     * frames on the data interface's bulk endpoints.
     */
    class Serial private constructor(
        private val connection: UsbDeviceConnection,
        private val faces: List<UsbInterface>,
        private val output: UsbEndpoint,
        private val input: UsbEndpoint,
    ) : Line, AutoCloseable {
        private val decoder = Slip.Decoder()
        private val pending = ArrayDeque<Int>()
        private val buffer = ByteArray(input.maxPacketSize.coerceAtLeast(64))

        override fun send(frame: ByteArray) {
            val bytes = Slip.encode(frame)
            var at = 0
            while (at < bytes.size) {
                val n = connection.bulkTransfer(output, bytes, at, bytes.size - at, 2000)
                if (n <= 0) throw IOException("nRF52 bootloader: write failed")
                at += n
            }
        }

        override fun receive(timeout: Int): ByteArray? {
            val until = System.currentTimeMillis() + timeout
            while (true) {
                while (pending.isNotEmpty()) decoder.take(pending.removeFirst())?.let { return it }
                val left = (until - System.currentTimeMillis()).toInt()
                if (left <= 0) return null
                val n = connection.bulkTransfer(input, buffer, buffer.size, minOf(left, 1000))
                for (i in 0 until n) pending.addLast(buffer[i].toInt() and 0xFF)
            }
        }

        override fun close() {
            faces.forEach { connection.releaseInterface(it) }
            connection.close()
        }

        companion object {
            fun open(usb: UsbManager, device: UsbDevice): Serial? {
                val all = (0 until device.interfaceCount).map(device::getInterface)
                val control = all.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_COMM }
                val data = all.firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA } ?: return null
                val ends = (0 until data.endpointCount).map(data::getEndpoint).filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
                val output = ends.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: return null
                val input = ends.firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: return null
                val connection = usb.openDevice(device) ?: return null
                val faces = listOfNotNull(control, data)
                if (!faces.all { connection.claimInterface(it, true) }) {
                    connection.close()
                    return null
                }
                if (control != null) {
                    // 115200 baud, one stop bit, no parity, 8 bits; then DTR and RTS.
                    val coding = byteArrayOf(0x00, 0xC2.toByte(), 0x01, 0x00, 0, 0, 8)
                    connection.controlTransfer(0x21, 0x20, 0, control.id, coding, coding.size, 1000)
                    connection.controlTransfer(0x21, 0x22, 0x0003, control.id, null, 0, 1000)
                }
                return Serial(connection, faces, output, input)
            }
        }
    }
}
