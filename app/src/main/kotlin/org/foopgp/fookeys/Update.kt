package org.foopgp.fookeys

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import java.io.IOException

/**
 * A Nitrokey 3 NFC brought to the firmware carried, from its normal mode or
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

    fun start(from: Plugged) = Thread {
        ended(runCatching { run(from) })
    }.start()

    private fun run(from: Plugged): Version {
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
        val bootloader = (from as? Plugged.Lpc55Bootloader)?.device ?: await(Plugged.PID_NK3_LPC55_BOOTLOADER, 40) ?: throw NoBootloader()
        said(Step.ACCESS, 0, 0)
        access(bootloader)
        val mboot = Mboot.open(usb, bootloader) ?: throw IOException("the bootloader cannot be opened")
        mboot.use { it.write(firmware.lpc55) { done, whole -> said(Step.WRITING, done, whole) } }
        said(Step.RESTARTING, 0, 0)
        val back = await(Plugged.PID_NK3, 60) ?: throw Gone("the key")
        said(Step.ACCESS, 0, 0)
        access(back)
        said(Step.CHECKING, 0, 0)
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
        // A moment for Android to be done with the device just come, and for
        // what it offers on its own (foodjis, for a key in its normal mode):
        // asked too soon, the question never showed (seen on Android 10).
        Thread.sleep(1000)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        repeat(6) {
            if (usb.hasPermission(device)) return
            main.post { usb.requestPermission(device, PendingIntent.getBroadcast(context, 1, Intent(ACCESS).setPackage(context.packageName), flags)) }
            // Asked again every 20 seconds, two minutes in all, should the question have gone unseen.
            repeat(40) {
                if (usb.hasPermission(device)) return
                Thread.sleep(500)
            }
        }
        throw IOException("access to the key was not allowed")
    }

    companion object {
        const val ACCESS = "org.foopgp.fookeys.UPDATE_ACCESS"

        /**
         * Why the firmware carried may not be written from [current], or null:
         * an older one cannot -- the chip refuses it --, and from before 1.8.2
         * the internal filesystem needs room for its migration (nitropy's
         * ifs-migration-v2 warning, which fookeys keeps a refusal).
         */
        fun refused(current: Version, carried: Version, ifsBlocks: Int?): Refusal? = when {
            current.core() > carried.core() -> Refusal.NEWER
            current.core() < Version(1, 8, 2) && carried.core() >= Version(1, 8, 2) && ifsBlocks != null && ifsBlocks < 5 -> Refusal.NO_ROOM
            else -> null
        }
    }

    enum class Refusal { NEWER, NO_ROOM }
}
