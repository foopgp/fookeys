package org.foopgp.fookeys

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView

/** The Nitrokey page: which Nitrokey 3 is plugged in, and in what state. */
class MainActivity : Activity() {

    private lateinit var column: LinearLayout
    private var darkWhenBuilt = false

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
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(unplugged, filter, RECEIVER_NOT_EXPORTED) else registerReceiver(unplugged, filter)
    }

    override fun onDestroy() {
        unregisterReceiver(unplugged)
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
        val plugged = Plugged.all(getSystemService(UsbManager::class.java))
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
            column.addView(
                Look.words(
                    this,
                    getString(if (one is Plugged.Key) R.string.plugged_key_note else R.string.plugged_bootloader_note),
                    size = 14f, muted = true,
                ),
            )
        }
    }
}
