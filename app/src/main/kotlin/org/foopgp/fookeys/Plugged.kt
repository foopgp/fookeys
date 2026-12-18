package org.foopgp.fookeys

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager

/**
 * A Nitrokey 3 on the USB port, in one of the three states it shows itself
 * in: as itself, or waiting in the bootloader of its chip -- an LPC55 for the
 * NFC and C variants, an nRF52 for the A mini. IDs from nitropy
 * (nitrokey/nk3/__init__.py).
 */
sealed class Plugged(val device: UsbDevice) {
    class Key(device: UsbDevice) : Plugged(device)
    class Lpc55Bootloader(device: UsbDevice) : Plugged(device)
    class Nrf52Bootloader(device: UsbDevice) : Plugged(device)

    companion object {
        const val VID_NITROKEY = 0x20A0
        const val PID_NK3 = 0x42B2
        const val PID_NK3_LPC55_BOOTLOADER = 0x42DD
        const val PID_NK3_NRF52_BOOTLOADER = 0x42E8

        fun of(device: UsbDevice): Plugged? =
            if (device.vendorId != VID_NITROKEY) null
            else when (device.productId) {
                PID_NK3 -> Key(device)
                PID_NK3_LPC55_BOOTLOADER -> Lpc55Bootloader(device)
                PID_NK3_NRF52_BOOTLOADER -> Nrf52Bootloader(device)
                else -> null
            }

        /** Every Nitrokey 3 plugged in now. */
        fun all(usb: UsbManager): List<Plugged> = usb.deviceList.values.mapNotNull(::of)
    }
}
