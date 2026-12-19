package org.foopgp.fookeys

import android.app.Activity
import android.os.Bundle
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.widget.LinearLayout
import android.widget.ScrollView

/** What the application does, and over what; a button to each of the other pages, under what one goes there for. */
class HomeActivity : Activity() {

    private var darkWhenBuilt = false
    private val swipes by lazy { Swipes.watch(this) }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean = swipes.feed(event) || super.dispatchTouchEvent(event)
    override fun onCreateOptionsMenu(menu: Menu): Boolean { Menus.build(this, menu) ; return true }
    override fun onOptionsItemSelected(item: MenuItem): Boolean = Menus.select(this, item) || super.onOptionsItemSelected(item)

    override fun onCreate(savedInstanceState: Bundle?) {
        Look.dress(this)
        darkWhenBuilt = Look.dark
        super.onCreate(savedInstanceState)
        Look.bar(this, Menus.title(this), back = false)
        val column = Look.column(this)
        setContentView(ScrollView(this).apply { addView(column) })
        Edges.fit(this)

        column.addView(Look.words(this, getString(R.string.home_what), size = 17f))
        column.addView(Look.words(this, getString(R.string.home_usb), size = 15f).apply { setPadding(0, Look.dp(context, 10), 0, 0) })
        val does = mapOf(
            CardActivity::class.java to R.string.home_card,
            NitrokeyActivity::class.java to R.string.home_nitrokey,
            ConfActivity::class.java to R.string.home_conf,
        )
        for ((page, words) in does) {
            column.addView(Look.words(this, getString(words), size = 14f, muted = true).apply { setPadding(0, Look.dp(context, 22), 0, Look.dp(context, 2)) })
            column.addView(
                Look.button(this, Menus.label(this, page)) { Menus.open(this, page) }.apply {
                    val side = Look.dp(context, 16)
                    setPadding(side, paddingTop, side, paddingBottom)
                },
                LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT),
            )
        }
    }

    override fun onResume() {
        super.onResume()
        // The theme changed in the configuration: this page built again in it.
        if (Look.wantsDark(this) != darkWhenBuilt) recreate()
    }
}
