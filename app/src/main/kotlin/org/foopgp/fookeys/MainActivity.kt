package org.foopgp.fookeys

import android.app.Activity
import android.app.AlertDialog
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView

/** The Nitrokey page: which Nitrokey 3 is plugged in, its firmware, and its update. */
class MainActivity : Activity() {

    private lateinit var column: LinearLayout
    private var darkWhenBuilt = false
    private val main = Handler(Looper.getMainLooper())
    private val usb by lazy { getSystemService(UsbManager::class.java) }

    /** What reading a key gave, by its USB name: kept while it stays plugged in. */
    private sealed class Read {
        object Reading : Read()
        class Known(val version: Version, val status: Ctaphid.Status?) : Read()
        class Failed(val why: CharSequence) : Read()
    }
    private val read = mutableMapOf<String, Read>()

    /** The firmware carried, read and checked once. */
    private val firmware: Result<Firmware> by lazy { runCatching { assets.open(Firmware.ASSET).use(Firmware::read) } }

    /** The update under way, and the last thing it said; or how the last one ended. */
    private var updating = false
    private var progress: CharSequence? = null
    private var done = 0
    private var whole = 0
    private var outcome: CharSequence? = null

    /** A key plugged in or out: the page again. */
    private val plugging = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = draw()
    }

    /** Android's answer to the access asked for: the key read at once when granted. */
    private val granted = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.getParcelableExtra<UsbDevice>(UsbManager.EXTRA_DEVICE) ?: return
            if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) readKey(device)
            else { read[device.deviceName] = Read.Failed(getString(R.string.access_refused)) ; draw() }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Look.dress(this)
        darkWhenBuilt = Look.dark
        super.onCreate(savedInstanceState)
        Look.bar(this, getString(R.string.page_nitrokey), back = false, glyph = "⚙️", said = getString(R.string.page_conf)) {
            if (!updating) startActivity(Intent(this, ConfActivity::class.java))
        }
        column = Look.column(this)
        setContentView(ScrollView(this).apply { addView(column) })
        Edges.fit(this)
        val usbFilter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED).apply { addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED) }
        val asked = IntentFilter(ASKED)
        listen(plugging, usbFilter)
        listen(granted, asked)
    }

    /** Before Android 13 a receiver cannot be closed to other apps: no flag to say so. */
    @android.annotation.SuppressLint("UnspecifiedRegisterReceiverFlag")
    private fun listen(receiver: BroadcastReceiver, filter: IntentFilter) {
        if (Build.VERSION.SDK_INT >= 33) registerReceiver(receiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(receiver, filter)
    }

    override fun onDestroy() {
        unregisterReceiver(plugging)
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
        if (!updating && Look.wantsDark(this) != darkWhenBuilt) {
            recreate()
            return
        }
        draw()
    }

    /**
     * Leaving the page during an update would not stop it: back is refused
     * meanwhile. From Android 13 the back gesture no longer goes through
     * onBackPressed, but through the callbacks registered while it lasts.
     */
    @Deprecated("Deprecated in Java")
    @android.annotation.SuppressLint("GestureBackNavigation")
    override fun onBackPressed() {
        if (!updating) @Suppress("DEPRECATION") super.onBackPressed()
    }

    private val backHeld: Any? = if (Build.VERSION.SDK_INT >= 33) android.window.OnBackInvokedCallback { } else null

    private fun holdBack(held: Boolean) {
        if (Build.VERSION.SDK_INT < 33) return
        val callback = backHeld as android.window.OnBackInvokedCallback
        if (held) onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback)
        else onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
    }

    private fun draw() {
        column.removeAllViews()
        if (updating || outcome != null) {
            drawUpdate()
            if (updating) return
        }
        val plugged = Plugged.all(usb)
        read.keys.retainAll(plugged.map { it.device.deviceName }.toSet())
        if (plugged.isEmpty()) {
            column.addView(Look.words(this, getString(R.string.none_plugged), size = 17f))
            column.addView(Look.words(this, getString(R.string.none_plugged_note), size = 14f, muted = true).apply { setPadding(0, Look.dp(context, 8), 0, 0) })
        }
        for (one in plugged) drawKey(one)
        drawCarried()
    }

    private fun drawKey(one: Plugged) {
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
        val carried = firmware.getOrNull()
        when (one) {
            is Plugged.Lpc55Bootloader -> {
                column.addView(Look.words(this, getString(R.string.plugged_bootloader_note), size = 14f, muted = true))
                if (carried != null) column.addView(Look.button(this, getString(R.string.repair, carried.version.toString())) { confirm(one, Update.Chip.LPC55, null, carried, R.string.confirm_repair) })
            }
            is Plugged.Nrf52Bootloader -> {
                column.addView(Look.words(this, getString(R.string.plugged_bootloader_note), size = 14f, muted = true))
                if (carried != null) offer(getString(R.string.repair, carried.version.toString()), Update.Chip.NRF52) { confirm(one, Update.Chip.NRF52, null, carried, R.string.confirm_repair) }
            }
            is Plugged.Key -> when (val known = read[one.device.deviceName]) {
                null -> {
                    column.addView(Look.words(this, getString(R.string.plugged_key_note), size = 14f, muted = true))
                    column.addView(Look.button(this, getString(R.string.read_key)) { ask(one.device) })
                }
                is Read.Reading -> column.addView(Look.words(this, getString(R.string.reading)))
                is Read.Failed -> {
                    column.addView(Look.words(this, known.why))
                    column.addView(Look.button(this, getString(R.string.read_key)) { ask(one.device) })
                }
                is Read.Known -> drawKnown(one, known, carried)
            }
        }
    }

    private fun drawKnown(one: Plugged.Key, known: Read.Known, carried: Firmware?) {
        val chip = when (known.status?.variant) {
            Ctaphid.Status.Variant.LPC55 -> getString(R.string.chip_lpc55)
            Ctaphid.Status.Variant.NRF52 -> getString(R.string.chip_nrf52)
            else -> getString(R.string.chip_unknown)
        }
        column.addView(Look.words(this, getString(R.string.key_read, known.version.toString(), chip)))
        if (carried == null) return
        val kind = when (known.status?.variant) {
            Ctaphid.Status.Variant.LPC55 -> Update.Chip.LPC55
            Ctaphid.Status.Variant.NRF52 -> Update.Chip.NRF52
            else -> return
        }
        if (Update.nrf52Migrates(known.version, kind)) column.addView(Look.words(this, getString(R.string.nrf52_migration), size = 14f).apply { setTextColor(Look.RED) })
        when (Update.refused(known.version, carried.version, known.status.ifsBlocks)) {
            Update.Refusal.NEWER -> column.addView(Look.words(this, getString(R.string.newer_than_carried, carried.version.toString()), size = 14f, muted = true))
            Update.Refusal.NO_ROOM -> column.addView(Look.words(this, getString(R.string.no_room_for_migration), size = 14f).apply { setTextColor(Look.RED) })
            null -> if (known.version.core() == carried.version.core()) {
                column.addView(Look.words(this, getString(R.string.up_to_date), size = 14f, muted = true))
                offer(getString(R.string.reinstall, carried.version.toString()), kind) { confirm(one, kind, known.version, carried, R.string.confirm_reinstall) }
            } else {
                offer(getString(R.string.update_to, carried.version.toString()), kind) { confirm(one, kind, known.version, carried, R.string.confirm_update) }
            }
        }
    }

    /** An update's button: greyed for the 3A mini until its update is tried on a key, and why, under it. */
    private fun offer(label: String, chip: Update.Chip, then: () -> Unit) {
        val open = chip == Update.Chip.LPC55 || Update.NRF52_TRIED
        column.addView(Look.button(this, label) { then() }.apply { isEnabled = open ; if (!open) alpha = 0.45f })
        if (!open) column.addView(Look.words(this, getString(R.string.nrf52_untried), size = 14f, muted = true))
    }

    /** The firmware the application carries, said at the foot of the page. */
    private fun drawCarried() {
        column.addView(Look.heading(this, getString(R.string.carried)))
        firmware.fold(
            { column.addView(Look.words(this, getString(R.string.carried_one, it.version.toString()), size = 14f, muted = true)) },
            { column.addView(Look.words(this, getString(R.string.carried_broken, it.message ?: ""), size = 14f).apply { setTextColor(Look.RED) }) },
        )
    }

    private fun drawUpdate() {
        column.addView(Look.heading(this, getString(R.string.update_heading), above = 6))
        if (updating) {
            column.addView(Look.words(this, progress ?: "", size = 17f))
            if (whole > 0) {
                column.addView(
                    ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = whole
                        this.progress = done
                        progressTintList = android.content.res.ColorStateList.valueOf(Look.ORANGE)
                    },
                )
            }
            column.addView(Look.words(this, getString(R.string.do_not_unplug), size = 14f).apply { setTextColor(Look.RED) ; setPadding(0, Look.dp(context, 12), 0, 0) })
        } else {
            column.addView(Look.words(this, outcome ?: "", size = 16f))
            column.addView(Look.button(this, getString(R.string.ok)) { outcome = null ; draw() })
        }
    }

    private fun confirm(from: Plugged, chip: Update.Chip, current: Version?, carried: Firmware, words: Int) {
        AlertDialog.Builder(this)
            .setMessage(getString(words, carried.version.toString()))
            .setPositiveButton(R.string.go) { _, _ -> update(from, chip, current, carried) }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun update(from: Plugged, chip: Update.Chip, current: Version?, carried: Firmware) {
        updating = true
        holdBack(true)
        outcome = null
        progress = null
        done = 0
        whole = 0
        // The screen kept on: a phone gone to sleep could cut the USB port's power.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        draw()
        Update(
            this, carried,
            said = { step, now, all ->
                main.post {
                    progress = getString(
                        when (step) {
                            Update.Step.TOUCH -> R.string.step_touch
                            Update.Step.BOOTLOADER -> R.string.step_bootloader
                            Update.Step.ACCESS -> R.string.step_access
                            Update.Step.WRITING -> R.string.step_writing
                            Update.Step.RESTARTING -> R.string.step_restarting
                            Update.Step.CHECKING -> R.string.step_checking
                        },
                    )
                    done = now
                    whole = all
                    draw()
                }
            },
            ended = { result ->
                main.post {
                    updating = false
                    holdBack(false)
                    window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    read.clear()
                    outcome = result.fold(
                        { getString(R.string.updated, it.toString()) },
                        {
                            when (it) {
                                is Update.NotTouched -> getString(R.string.not_touched)
                                is Update.NoBootloader -> getString(R.string.no_bootloader)
                                is Update.Still -> getString(R.string.still_old, it.version)
                                else -> getString(R.string.update_failed, it.message ?: it.javaClass.simpleName)
                            }
                        },
                    )
                    draw()
                }
            },
        ).start(from, chip, current)
    }

    /** Access to the key, asked of Android when not yet given: its answer comes to [granted]. */
    private fun ask(device: UsbDevice) {
        if (usb.hasPermission(device)) return readKey(device)
        val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
        usb.requestPermission(device, PendingIntent.getBroadcast(this, 0, Intent(ASKED).setPackage(packageName), flags))
    }

    /** The firmware's version and the key's chip, read away from the page. */
    private fun readKey(device: UsbDevice) {
        read[device.deviceName] = Read.Reading
        draw()
        Thread {
            val got: Read = try {
                Ctaphid.open(usb, device)?.use { key -> Read.Known(Version.of(key.version()), key.status()) }
                    ?: Read.Failed(getString(R.string.read_failed, "USB"))
            } catch (e: java.io.IOException) {
                Read.Failed(getString(R.string.read_failed, e.message ?: e.javaClass.simpleName))
            }
            main.post { read[device.deviceName] = got ; draw() }
        }.start()
    }

    companion object {
        private const val ASKED = "org.foopgp.fookeys.USB_ASKED"
    }
}
