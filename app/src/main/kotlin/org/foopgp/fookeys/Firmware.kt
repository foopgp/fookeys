package org.foopgp.fookeys

import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.zip.ZipInputStream

/**
 * The Nitrokey 3 firmware carried in the application: the container Nitrokey
 * publishes for each release (firmware-nk3-vX.zip), one image in it per
 * chip. Checked as nitropy checks it (nitrokey/trussed/_bootloader), and
 * first against the SHA-256 GitHub gives for the release's asset: whatever
 * is carried is exactly what was published.
 */
class Firmware private constructor(val version: Version, private val images: Map<String, ByteArray>, val nrf52: Dfu.Image) {

    /** The LPC55 image, an NXP SB2.1 file: the NFC variants. */
    val lpc55: ByteArray get() = images.getValue("lpc55")

    companion object {
        /** The latest stable release, as GitHub publishes it (Nitrokey/nitrokey-3-firmware, v2.0.0, 2026-11-24). */
        const val ASSET = "nitrokey3/firmware-nk3-v2.0.0.zip"
        const val SHA256 = "3f2338c20e72ec4832ef5dedc3b12e1e3636c15aed67257d351ec34a4159b98f"

        /** The release carried, for the pages; and its licensing notice, as Nitrokey ships it. */
        const val CARRIED = "2.0.0"
        const val NOTICE = "nitrokey3/firmware-nk3-v2.0.0.license.txt"

        /**
         * The hash of the four root keys an LPC55 image of Nitrokey's is
         * signed under (nitrokey/trussed/_bootloader/lpc55.py): the chip's
         * ROM checks the image again, against the same keys, before it
         * writes anything.
         */
        const val LPC55_RKTH = "050aad3e77791a81e59c5b2ba5a158937e9460ee325d8ccba09734b8fdebb171"

        fun read(input: InputStream): Firmware = of(input.readBytes())

        fun of(container: ByteArray): Firmware {
            if (hex(sha256(container)) != SHA256) throw IOException("firmware container: not the one published")
            val files = mutableMapOf<String, ByteArray>()
            ZipInputStream(container.inputStream()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (!entry.isDirectory) files[entry.name] = zip.readBytes()
                }
            }
            // Every file read listed in sha256sums, and matching.
            val sums = String(files["sha256sums"] ?: throw IOException("firmware container: no sha256sums"), Charsets.UTF_8)
                .lines().mapNotNull { line -> line.trim().split(Regex("\\s+"), 2).takeIf { it.size == 2 }?.let { it[1].trimStart('*') to it[0].lowercase() } }
                .toMap()
            fun checked(name: String): ByteArray {
                val bytes = files[name] ?: throw IOException("firmware container: no $name")
                if (sums[name] != hex(sha256(bytes))) throw IOException("firmware container: $name does not match sha256sums")
                return bytes
            }
            val manifest = String(checked("manifest.json"), Charsets.UTF_8)
            if (field(manifest, "device") != "Nitrokey 3") throw IOException("firmware container: not for a Nitrokey 3")
            val version = Version.of(field(manifest, "version") ?: throw IOException("firmware container: no version"))
            val images = mapOf(
                "lpc55" to checked(field(manifest, "lpc55") ?: throw IOException("firmware container: no LPC55 image")),
                "nrf52" to checked(field(manifest, "nrf52") ?: throw IOException("firmware container: no nRF52 image")),
            )
            Sb2.check(images.getValue("lpc55"), version)
            // The nRF52 image: a Nordic DFU package, its init packet signed by Nitrokey.
            return Firmware(version, images, Dfu.image(images.getValue("nrf52"), version))
        }

        /** A string field of the manifest, wherever it is: its names are all distinct. */
        private fun field(json: String, name: String): String? =
            Regex("\"" + Regex.escape(name) + "\"\\s*:\\s*\"([^\"]*)\"").find(json)?.groupValues?.get(1)

        fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)
        fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    }

    /** An SB2.1 file's plain header and certificate block: the version it says, and whose keys sign it. */
    object Sb2 {
        fun check(sb2: ByteArray, version: Version) {
            val at = ByteBuffer.wrap(sb2).order(ByteOrder.LITTLE_ENDIAN)
            if (sb2.size < 96 || String(sb2, 20, 4, Charsets.US_ASCII) != "STMP" || sb2[24].toInt() != 2 || sb2[25].toInt() != 1) {
                throw IOException("LPC55 image: not an SB2.1 file")
            }
            // Product version: three BCD numbers, each big-endian.
            val said = listOf(64, 68, 72).map { bcd(((sb2[it].toInt() and 0xFF) shl 8) or (sb2[it + 1].toInt() and 0xFF)) }
            if (said != listOf(version.major, version.minor, version.patch)) throw IOException("LPC55 image: version ${said.joinToString(".")}, not $version")
            val cert = at.getInt(40)
            if (cert <= 0 || cert + 32 > sb2.size || String(sb2, cert, 4, Charsets.US_ASCII) != "cert") throw IOException("LPC55 image: no certificate block")
            val count = at.getInt(cert + 24)
            var p = cert + 32
            repeat(count) {
                if (p + 4 > sb2.size) throw IOException("LPC55 image: certificate block cut short")
                p += 4 + at.getInt(p)
            }
            if (p + 128 > sb2.size) throw IOException("LPC55 image: no root key hashes")
            if (hex(sha256(sb2.copyOfRange(p, p + 128))) != LPC55_RKTH) throw IOException("LPC55 image: not signed by Nitrokey")
        }

        /** Where the first boot command starts, in 16-byte blocks: the ROM is given a pause there. */
        fun firstBootTagBlock(sb2: ByteArray): Int = ByteBuffer.wrap(sb2).order(ByteOrder.LITTLE_ENDIAN).getInt(32)

        private fun bcd(value: Int): Int {
            var out = 0
            var scale = 1
            var v = value
            while (v > 0) {
                out += (v and 0xF) * scale
                scale *= 10
                v = v shr 4
            }
            return out
        }
    }
}

/** A firmware version: major.minor.patch, and a pre-release if any, as Nitrokey writes them (v2.0.0, 1.8.2-rc.1). */
data class Version(val major: Int, val minor: Int, val patch: Int, val pre: String? = null) : Comparable<Version> {

    fun core() = Version(major, minor, patch)

    /** Cores compared; a pre-release before its release. Enough for stable releases, all fookeys carries. */
    override fun compareTo(other: Version): Int = compareValuesBy(this, other, Version::major, Version::minor, Version::patch, { if (it.pre == null) 1 else 0 })

    override fun toString() = "$major.$minor.$patch" + (pre?.let { "-$it" } ?: "")

    companion object {
        fun of(text: String): Version {
            val m = Regex("^v?(\\d+)\\.(\\d+)\\.(\\d+)(?:-([0-9A-Za-z.-]+))?(?:\\+.*)?$").find(text.trim()) ?: throw IOException("not a version: $text")
            return Version(m.groupValues[1].toInt(), m.groupValues[2].toInt(), m.groupValues[3].toInt(), m.groupValues[4].ifEmpty { null })
        }
    }
}
