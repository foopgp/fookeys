package org.foopgp.fookeys

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import java.io.IOException

/**
 * A Nitrokey 3 brought to the firmware carried, from its normal mode or
 * from its bootloader, as nitropy does it (nitrokey/trussed/updates.py):
 * rebooted into its bootloader on a touch, the image written, the key back
 * and its version read again. Runs away from the page; [said] tells it how
 * far it got, [ended] how it ended.
 */
class Update(
    private val context: Context,
    private val firmware: Firmware,
    private val said: (Step, Int, Int) -> Unit,
    private val ended: (Result<Version>) -> Unit,
) {
    enum class Step { TOUCH, BOOTLOADER, ACCESS, WRITING, RESTARTING, CHECKING }

    class NotTouched : IOException("not confirmed by a touch")
    class Gone(what: String) : IOException("$what did not show up")

    /** Rebooted for the update, the key never came back as its bootloader: nothing written. */
    class NoBootloader : IOException("the bootloader did not show up")
    class Still(val version: String) : IOException("the key still says $version")

    private val usb = context.getSystemService(UsbManager::class.java)

    fun start(from: Plugged, chip: Chip, current: Version?) = Thread {
        ended(runCatching { run(from, chip, nrf52Migrates(current, chip)) })
    }.start()

    private fun run(from: Plugged, chip: Chip, migrates: Boolean): Version {
        if (chip == Chip.NRF52 && !NRF52_TRIED) throw IOException("nRF52: not tried yet")
        if (from is Plugged.Key) {
            said(Step.TOUCH, 0, 0)
            val key = Ctaphid.open(usb, from.device) ?: throw IOException("the key cannot be opened")
            try {
                // A minute for the touch: the key tells it is waiting meanwhile.
                key.call(Ctaphid.UPDATE, patience = 60_000)
            } catch (e: Frames.Error) {
                if (e.code == 3) throw NotTouched()
                throw e
            } catch (e: IOException) {
                // The key gone to its bootloader without a word: what a touch does.
            } finally {
                runCatching { key.close() }
            }
            Thread.sleep(1000)
        }
        said(Step.BOOTLOADER, 0, 0)
        if (chip == Chip.LPC55) {
            val bootloader = (from as? Plugged.Lpc55Bootloader)?.device ?: await(Plugged.PID_NK3_LPC55_BOOTLOADER, 40) ?: throw NoBootloader()
            said(Step.ACCESS, 0, 0)
            access(bootloader)
            val mboot = Mboot.open(usb, bootloader) ?: throw IOException("the bootloader cannot be opened")
            mboot.use { it.write(firmware.lpc55) { done, whole -> said(Step.WRITING, done, whole) } }
        } else {
            val bootloader = (from as? Plugged.Nrf52Bootloader)?.device ?: await(Plugged.PID_NK3_NRF52_BOOTLOADER, 40) ?: throw NoBootloader()
            // As nitropy: three seconds for the serial port to settle.
            Thread.sleep(3000)
            said(Step.ACCESS, 0, 0)
            access(bootloader)
            val serial = Dfu.Serial.open(usb, bootloader) ?: throw IOException("the bootloader cannot be opened")
            serial.use { Dfu.write(it, firmware.nrf52) { done, whole -> said(Step.WRITING, done, whole) } }
        }
        said(Step.RESTARTING, 0, 0)
        val back = await(Plugged.PID_NK3, if (migrates) 300 else 60) ?: throw Gone("the key")
        said(Step.CHECKING, 0, 0)
        // Read in full when the access is there already; else its USB
        // descriptor, which Android gives without asking, says the major and
        // minor of what runs -- the rest is the image the bootloader checked.
        if (!usb.hasPermission(back)) {
            val runs = release(back.version) ?: throw IOException("the key says no version")
            if (runs != firmware.version.major to firmware.version.minor) throw Still("${runs.first}.${runs.second}")
            return firmware.version
        }
        val version = Ctaphid.open(usb, back)?.use { Version.of(it.version()) } ?: throw IOException("the key cannot be opened")
        if (version.core() != firmware.version.core()) throw Still(version.toString())
        return version
    }

    /** A Nitrokey 3 with that product id, looked for every half second, [tries] times. */
    private fun await(pid: Int, tries: Int): UsbDevice? {
        repeat(tries) {
            usb.deviceList.values.firstOrNull { it.vendorId == Plugged.VID_NITROKEY && it.productId == pid }?.let { return it }
            Thread.sleep(500)
        }
        return null
    }

    /**
     * Access to the device, asked if not given: each mode is a new device to
     * Android. Waits for the answer, given here or in the dialog Android
     * shows when the plugged bootloader offers this application.
     */
    private fun access(device: UsbDevice) {
        if (usb.hasPermission(device)) return
        // fookeys asks Android for the bootloaders (res/xml/usb_nitrokey.xml):
        // Android asks on its own whether to open fookeys, and that answer
        // gives the access -- asking too would set a second question on it.
        repeat(30) {
            Thread.sleep(500)
            if (usb.hasPermission(device)) return
        }
        // A moment for Android to be done with the device just come, and for
        // what it offers on its own (foodjis, for a key in its normal mode):
        // asked too soon, the question never showed (seen on Android 10).
        Thread.sleep(1000)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        main.post { usb.requestPermission(device, PendingIntent.getBroadcast(context, 1, Intent(ACCESS).setPackage(context.packageName), flags)) }
        // Asked once: asked again, the questions pile up, one under the other.
        repeat(240) {
            if (usb.hasPermission(device)) return
            Thread.sleep(500)
        }
        throw IOException("access to the key was not allowed")
    }

    enum class Chip { LPC55, NRF52 }


    companion object {
        const val ACCESS = "org.foopgp.fookeys.UPDATE_ACCESS"

        /** The firmware's major and minor out of a USB descriptor's release, as Android writes it: "2.00", "1.07". */
        fun release(said: String?): Pair<Int, Int>? {
            val m = Regex("""(\d+)\.(\d{2})""").matchEntire(said ?: return null) ?: return null
            return m.groupValues[1].toInt() to m.groupValues[2].toInt()
        }

        /**
         * The 3A mini's update is written (Dfu) and tried against a bootloader
         * made after the specification, not yet on a key: until it is, it
         * stays off, its button greyed.
         */
        const val NRF52_TRIED = false

        /**
         * nitropy's NRF IFS migration: from 1.2.2 or before, the 3A mini's new
         * firmware moves its storage to a journal on its first start, which
         * takes up to 3 minutes and holds at most 45 resident keys.
         */
        fun nrf52Migrates(current: Version?, chip: Chip) = chip == Chip.NRF52 && (current == null || current.core() <= Version(1, 2, 2))

        /**
         * Why the firmware carried may not be written from [current], or null:
         * an older one cannot -- the chip refuses it --, and from before 1.8.2
         * the internal filesystem needs room for its migration (nitropy's
         * ifs-migration-v2 warning, which fookeys keeps a refusal).
         */
        fun refused(current: Version, carried: Version, ifsBlocks: Int?, chip: Chip = Chip.LPC55): Refusal? = when {
            current.core() > carried.core() -> Refusal.NEWER
            current.core() < Version(1, 8, 2) && carried.core() >= Version(1, 8, 2) && ifsBlocks != null && ifsBlocks < 5 -> Refusal.NO_ROOM
            else -> null
        }
    }

    enum class Refusal { NEWER, NO_ROOM }
}
