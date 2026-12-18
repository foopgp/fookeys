package org.foopgp.fookeys

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException

class DfuTest {
    private val firmware = Firmware.of(File("src/main/assets/" + Firmware.ASSET).readBytes())

    /**
     * A Nordic serial DFU bootloader as docs/PROTOCOLS.md §5 has it: objects
     * created, written, checked by CRC, executed. What it keeps executed is
     * what the device would run. Frames go through SLIP both ways.
     */
    private class Bootloader(val mtu: Int = 131, val objectSize: Int = 4096) : Dfu.Line {
        val command = ByteArrayOutputStream()
        val data = ByteArrayOutputStream()
        private var current = ByteArrayOutputStream()
        private var kind = 0
        private var executedData = 0
        private val replies = ArrayDeque<ByteArray>()
        private val decoder = Dfu.Slip.Decoder()

        override fun send(frame: ByteArray) {
            // Through the wire: SLIP encoded, decoded on the other side.
            var got: ByteArray? = null
            for (x in Dfu.Slip.encode(frame)) decoder.take(x.toInt() and 0xFF)?.let { got = it }
            handle(got!!)
        }

        override fun receive(timeout: Int): ByteArray? = replies.removeFirstOrNull()

        private fun ok(op: Int, vararg payload: ByteArray) {
            replies.addLast(byteArrayOf(0x60, op.toByte(), 1) + payload.fold(ByteArray(0)) { a, b -> a + b })
        }

        private fun all(): ByteArray = if (kind == 1) command.toByteArray() + current.toByteArray() else data.toByteArray() + current.toByteArray()

        private fun handle(f: ByteArray) {
            val op = f[0].toInt() and 0xFF
            when (op) {
                0x09 -> ok(op, byteArrayOf(f[1]))
                0x02 -> ok(op)
                0x07 -> ok(op, byteArrayOf(mtu.toByte(), (mtu shr 8).toByte()))
                0x06 -> {
                    kind = f[1].toInt()
                    val done = if (kind == 1) command.toByteArray() else data.toByteArray()
                    ok(op, Dfu.le32(if (kind == 1) 512 else objectSize.toLong()), Dfu.le32(done.size.toLong()), Dfu.le32(Dfu.crc32(done, 0, done.size)))
                }
                0x01 -> {
                    kind = f[1].toInt()
                    current = ByteArrayOutputStream()
                    if (kind == 1) command.reset()
                    ok(op)
                }
                0x08 -> {
                    // The escaped frame must fit the MTU, as the real one requires.
                    if (Dfu.Slip.encode(f).size > mtu + 1 && f.size * 2 + 1 > mtu) throw AssertionError("frame beyond MTU")
                    current.write(f, 1, f.size - 1)
                }
                0x03 -> {
                    val sofar = all()
                    ok(op, Dfu.le32(sofar.size.toLong()), Dfu.le32(Dfu.crc32(sofar, 0, sofar.size)))
                }
                0x04 -> {
                    if (kind == 1) command.write(current.toByteArray()) else { data.write(current.toByteArray()) ; executedData++ }
                    current = ByteArrayOutputStream()
                    ok(op)
                }
                else -> throw AssertionError("unexpected opcode $op")
            }
        }
    }

    @Test fun `the carried nRF52 image passes every check`() {
        assertEquals(Version(2, 0, 0), firmware.nrf52.version)
        assertEquals(209, firmware.nrf52.init.size)
        assertEquals(510720, firmware.nrf52.bin.size)
    }

    @Test fun `the whole image reaches a bootloader, as it was`() {
        val bootloader = Bootloader()
        var last = 0
        Dfu.write(bootloader, firmware.nrf52) { done, _ -> last = done }
        assertArrayEquals(firmware.nrf52.init, bootloader.command.toByteArray())
        assertArrayEquals(firmware.nrf52.bin, bootloader.data.toByteArray())
        assertEquals(firmware.nrf52.bin.size, last)
    }

    @Test fun `slip escapes and restores C0 and DB`() {
        val frame = byteArrayOf(0x08, 0xC0.toByte(), 0xDB.toByte(), 1)
        assertArrayEquals(byteArrayOf(0x08, 0xDB.toByte(), 0xDC.toByte(), 0xDB.toByte(), 0xDD.toByte(), 1, 0xC0.toByte()), Dfu.Slip.encode(frame))
        val decoder = Dfu.Slip.Decoder()
        var out: ByteArray? = null
        for (x in Dfu.Slip.encode(frame)) decoder.take(x.toInt() and 0xFF)?.let { out = it }
        assertArrayEquals(frame, out)
    }

    @Test(expected = IOException::class) fun `a changed application is refused`() {
        val pack = ByteArrayOutputStream()
        // The real package, its application one byte off.
        java.util.zip.ZipInputStream(firmwarePack().inputStream()).use { zin ->
            java.util.zip.ZipOutputStream(pack).use { zout ->
                while (true) {
                    val e = zin.nextEntry ?: break
                    val bytes = zin.readBytes()
                    if (e.name.endsWith(".bin")) bytes[1000] = (bytes[1000] + 1).toByte()
                    zout.putNextEntry(java.util.zip.ZipEntry(e.name)) ; zout.write(bytes) ; zout.closeEntry()
                }
            }
        }
        Dfu.image(pack.toByteArray(), Version(2, 0, 0))
    }

    private fun firmwarePack(): ByteArray {
        java.util.zip.ZipInputStream(File("src/main/assets/" + Firmware.ASSET).inputStream()).use { zip ->
            while (true) {
                val e = zip.nextEntry ?: break
                if (e.name.startsWith("firmware-nk3am-nrf52")) return zip.readBytes()
            }
        }
        throw AssertionError("no nRF52 package")
    }
}
