package org.foopgp.fookeys

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager

/** Anything that exchanges an APDU with a card: what the tests replace. */
fun interface CardChannel {
    fun transceive(apdu: ByteArray): ByteArray
}

/** The smart-card interface of a key plugged in over USB, claimed and powered (as foodjis' UsbChannel). */
class UsbChannel private constructor(
    private val link: UsbDeviceConnection,
    private val face: UsbInterface,
    private val ccid: Ccid,
) : CardChannel, AutoCloseable {

    override fun transceive(apdu: ByteArray): ByteArray = ccid.transceive(apdu)

    override fun close() {
        link.releaseInterface(face)
        link.close()
    }

    companion object {
        /** The smart-card (CCID) interface of a device, if it has one. */
        private fun smartCard(device: UsbDevice): UsbInterface? =
            (0 until device.interfaceCount).map(device::getInterface).firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_CSCID }

        /** Every key or reader plugged in that speaks CCID, whoever made it. */
        fun all(usb: UsbManager): List<UsbDevice> = usb.deviceList.values.filter { smartCard(it) != null }

        fun open(usb: UsbManager, device: UsbDevice): UsbChannel {
            val face = smartCard(device) ?: throw CcidException("no smart-card interface")
            val ends = (0 until face.endpointCount).map(face::getEndpoint).filter { it.type == UsbConstants.USB_ENDPOINT_XFER_BULK }
            val input = ends.firstOrNull { it.direction == UsbConstants.USB_DIR_IN } ?: throw CcidException("no bulk pipe in")
            val output = ends.firstOrNull { it.direction == UsbConstants.USB_DIR_OUT } ?: throw CcidException("no bulk pipe out")
            val link = usb.openDevice(device) ?: throw CcidException("the key could not be opened")
            try {
                if (!link.claimInterface(face, true)) throw CcidException("the key is held by another application")
                val descriptor = CcidDescriptor.find(link.rawDescriptors ?: ByteArray(0)) ?: throw CcidException("no CCID descriptor")
                val bulk = object : Bulk {
                    override fun send(data: ByteArray, offset: Int, length: Int, timeout: Int) = link.bulkTransfer(output, data, offset, length, timeout)
                    override fun receive(into: ByteArray, timeout: Int) = link.bulkTransfer(input, into, into.size, timeout)
                    override val outPacket = output.maxPacketSize
                    override val inPacket = input.maxPacketSize
                }
                return UsbChannel(link, face, Ccid(bulk, descriptor).apply { powerOn() })
            } catch (e: Exception) {
                link.close()
                throw e
            }
        }
    }
}
