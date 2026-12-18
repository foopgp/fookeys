package org.foopgp.fookeys

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

class FramesTest {
    private val cid = byteArrayOf(1, 2, 3, 4)

    @Test fun `version asked in one packet`() {
        val packets = Frames.split(cid, 0x61, byteArrayOf(1), 64)
        assertEquals(1, packets.size)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4, 0xE1.toByte(), 0, 1, 1), packets[0].copyOf(8))
    }

    @Test fun `long message split and read back`() {
        val data = ByteArray(200) { it.toByte() }
        val packets = Frames.split(cid, 0x72, data, 64)
        assertEquals(4, packets.size) // 57 + 59 + 59 + 25
        // The same packets, as a reply: the command echoed in the first one.
        val reading = Frames.Reading(cid, 0x72)
        packets.forEach { reading.take(it) }
        assertArrayEquals(data, reading.message())
    }

    @Test fun `keepalive skipped, error thrown`() {
        val reading = Frames.Reading(cid, 0x51)
        reading.take(cid + byteArrayOf(0xBB.toByte(), 0, 1, 2))
        try {
            reading.take(cid + byteArrayOf(0xBF.toByte(), 0, 1, 3))
            throw AssertionError("no error")
        } catch (e: Frames.Error) {
            assertEquals(3, e.code)
        }
    }

    @Test fun `packed and text versions`() {
        val v = (1L shl 22) or (8L shl 6) or 2L
        assertEquals("1.8.2", Frames.version(byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())))
        assertEquals("2.0.0", Frames.version("2.0.0".toByteArray()))
    }
}

class ReleaseTest {
    @org.junit.Test fun `a descriptor's release reads as major and minor`() {
        org.junit.Assert.assertEquals(2 to 0, Update.release("2.00"))
        org.junit.Assert.assertEquals(1 to 7, Update.release("1.07"))
        org.junit.Assert.assertEquals(null, Update.release("2.0"))
        org.junit.Assert.assertEquals(null, Update.release(null))
    }
}
