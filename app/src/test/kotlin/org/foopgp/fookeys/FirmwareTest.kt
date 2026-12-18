package org.foopgp.fookeys

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

class FirmwareTest {
    private val carried = File("src/main/assets/" + Firmware.ASSET).readBytes()

    @Test fun `the carried container passes every check`() {
        val firmware = Firmware.of(carried)
        assertEquals(Version(2, 0, 0), firmware.version)
        assertEquals(521920, firmware.lpc55.size)
        assertEquals(228, Firmware.Sb2.firstBootTagBlock(firmware.lpc55))
    }

    @Test(expected = IOException::class) fun `one byte changed and it is refused`() {
        Firmware.of(carried.copyOf().also { it[it.size / 2] = (it[it.size / 2] + 1).toByte() })
    }

    @Test fun `versions compare`() {
        assertTrue(Version.of("1.7.1") < Version.of("v2.0.0"))
        assertTrue(Version.of("2.0.0-rc.1") < Version.of("2.0.0"))
        assertEquals(Version(2, 0, 0), Version.of("2.0.0+build").core())
    }

    @Test fun `mboot frames as nitropy writes them`() {
        assertArrayEquals(
            byteArrayOf(1, 0, 12, 0, 7, 0, 0, 2, 11, 0, 0, 0, 0, 0, 0, 0),
            Mboot.Frames.report(Mboot.CMD_OUT, Mboot.Frames.command(Mboot.GET_PROPERTY, 11, 0)),
        )
        assertArrayEquals(
            byteArrayOf(1, 0, 8, 0, 8, 1, 0, 1, 0xC0.toByte(), 0xF6.toByte(), 7, 0),
            Mboot.Frames.report(Mboot.CMD_OUT, Mboot.Frames.receiveSbFile(521920)),
        )
        val reply = Mboot.Frames.response(byteArrayOf(3, 0, 12, 0, 0xA7.toByte(), 0, 0, 2, 0, 0, 0, 0, 0, 4, 0, 0))!!
        assertEquals(0xA7, reply.tag)
        assertEquals(0L, reply.status)
        assertEquals(1024L, reply.params[1])
    }
}
