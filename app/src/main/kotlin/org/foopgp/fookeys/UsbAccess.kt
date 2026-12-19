package org.foopgp.fookeys

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build

/**
 * What a page needs to know of the USB port: a key plugged in or out
 * ([changed]), and Android's answer to the access asked for ([answered]).
 */
class UsbAccess(
    private val activity: Activity,
    private val changed: () -> Unit,
    private val answered: (UsbDevice, Boolean) -> Unit,
) {
    val usb: UsbManager = activity.getSystemService(UsbManager::class.java)

    /** Of this page alone: the answer to one is not read by the other. */
    private val asked = "org.foopgp.fookeys.USB_ASKED.${activity.javaClass.simpleName}"

    private val plugging = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = changed()
    }

    private val granted = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            @Suppress("DEPRECATION")
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
            answered(device, intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false))
        }
    }

    fun listen() {
        register(plugging, IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED).apply { addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED) })
        register(granted, IntentFilter(asked))
    }

    /** Before Android 13 a receiver cannot be closed to other apps: no flag to say so. */
    @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun register(receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= 33) activity.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else activity.registerReceiver(receiver, filter)
    }

    fun stop() {
        activity.unregisterReceiver(plugging)
        activity.unregisterReceiver(granted)
    }

    /** Access to the key, asked of Android when not yet given: the answer comes to [answered]. */
    fun ask(device: UsbDevice) {
        if (usb.hasPermission(device)) return answered(device, true)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        usb.requestPermission(device, PendingIntent.getBroadcast(activity, 0, Intent(asked).setPackage(activity.packageName), flags))
    }
}
