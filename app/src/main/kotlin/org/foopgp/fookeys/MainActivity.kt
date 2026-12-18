package org.foopgp.fookeys

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.app.PendingIntent
import android.widget.LinearLayout
import android.widget.ScrollView

/** The Nitrokey page: which Nitrokey 3 is plugged in, and in what state. */
class MainActivity : Activity() {

    private lateinit var column: LinearLayout
    private var darkWhenBuilt = false

    /** What each key read said, by its USB name: kept while it stays plugged in. */
    private val read = mutableMapOf<String, CharSequence>()
    private val main = Handler(Looper.getMainLooper())
    private val usb by lazy { getSystemService(UsbManager::class.java) }

    /** Android's answer to the access asked for: the key read at once when granted. */
    private val granted = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.getParcelableExtra<android.hardware.usb.UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) readKey(device)
            else { read[device.deviceName] = getString(R.string.access_refused) ; draw() }
        }
    }

    /** A key unplugged: the page again. Plugging one comes as a new intent, the filter in the manifest. */
    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = draw()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Look.dress(this)
        darkWhenBuilt = Look.dark
        super.onCreate(savedInstanceState)
        Look.bar(this, getString(R.string.page_nitrokey), back = false, glyph = "⚙️", said = getString(R.string.page_conf)) {
            startActivity(Intent(this, ConfActivity::class.java))
        }
        column = Look.column(this)
        setContentView(ScrollView(this).apply { addView(column) })
        Edges.fit(this)
        val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED).apply { addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED) }
        val asked = IntentFilter(ASKED)
        if (Build.VERSION.SDK_INT >= 33) {
            registerReceiver(unplugged, filter, RECEIVER_NOT_EXPORTED)
            registerReceiver(granted, asked, RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(unplugged, filter)
            registerReceiver(granted, asked)
        }
    }

    override fun onDestroy() {
        unregisterReceiver(unplugged)
        unregisterReceiver(granted)
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        draw()
    }

    override fun onResume() {
        super.onResume()
        // The theme changed in the configuration: this page built again in it.
        if (Look.wantsDark(this) != darkWhenBuilt) {
            recreate()
            return
        }
        draw()
    }

    private fun draw() {
        column.removeAllViews()
        val plugged = Plugged.all(usb)
        read.keys.retainAll(plugged.map { it.device.deviceName }.toSet())
        if (plugged.isEmpty()) {
            column.addView(Look.words(this, getString(R.string.none_plugged), size = 17f))
            column.addView(Look.words(this, getString(R.string.none_plugged_note), size = 14f, muted = true).apply { setPadding(0, Look.dp(context, 8), 0, 0) })
            return
        }
        for (one in plugged) {
            column.addView(
                Look.heading(
                    this,
                    getString(
                        when (one) {
                            is Plugged.Key -> R.string.plugged_key
                            is Plugged.Lpc55Bootloader -> R.string.plugged_lpc55_bootloader
                            is Plugged.Nrf52Bootloader -> R.string.plugged_nrf52_bootloader
                        },
                    ),
                    above = 6,
                ),
            )
            if (one !is Plugged.Key) {
                column.addView(Look.words(this, getString(R.string.plugged_bootloader_note), size = 14f, muted = true))
                continue
            }
            val said = read[one.device.deviceName]
            if (said != null) {
                column.addView(Look.words(this, said, size = 16f))
            } else {
                column.addView(Look.words(this, getString(R.string.plugged_key_note), size = 14f, muted = true))
                column.addView(Look.button(this, getString(R.string.read_key)) { ask(one.device) })
            }
        }
    }

    /** Access to the key, asked of Android when not yet given: its answer comes to [granted]. */
    private fun ask(device: android.hardware.usb.UsbDevice) {
        if (usb.hasPermission(device)) return readKey(device)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        usb.requestPermission(device, PendingIntent.getBroadcast(this, 0, Intent(ASKED).setPackage(packageName), flags))
    }

    /** The firmware's version and the key's chip, read away from the page. */
    private fun readKey(device: android.hardware.usb.UsbDevice) {
        read[device.deviceName] = getString(R.string.reading)
        draw()
        Thread {
            val said: CharSequence = try {
                Ctaphid.open(usb, device)?.use { key ->
                    val version = key.version()
                    val chip = when (key.status()?.variant) {
                        Ctaphid.Status.Variant.LPC55 -> getString(R.string.chip_lpc55)
                        Ctaphid.Status.Variant.NRF52 -> getString(R.string.chip_nrf52)
                        else -> getString(R.string.chip_unknown)
                    }
                    getString(R.string.key_read, version, chip)
                } ?: getString(R.string.read_failed, "USB")
            } catch (e: java.io.IOException) {
                getString(R.string.read_failed, e.message ?: e.javaClass.simpleName)
            }
            main.post { read[device.deviceName] = said ; draw() }
        }.start()
    }

    companion object {
        private const val ASKED = "org.foopgp.fookeys.USB_ASKED"
    }
}
