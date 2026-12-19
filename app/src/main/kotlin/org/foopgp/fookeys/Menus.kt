package org.foopgp.fookeys

import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.Menu
import android.view.MenuItem

/**
 * The three pages, in the menu ⋮ of every page, as foodjis has its own: in
 * the order one walks them with a finger, the one already shown greyed
 * rather than left out, each behind the mark its title wears.
 */
object Menus {

    private class Page(val target: Class<out Activity>, val mark: String, val label: Int)

    private val PAGES = listOf(
        Page(MainActivity::class.java, "🔑", R.string.page_nitrokey),
        Page(CardActivity::class.java, "💳", R.string.page_card),
        Page(ConfActivity::class.java, "⚙️", R.string.page_conf),
    )

    /** The row, a ring walked both ways. */
    val ROW: List<Class<out Activity>> = PAGES.map { it.target }

    /** The title of one of the three, behind its mark. */
    fun title(activity: Activity): String = PAGES.first { it.target == activity.javaClass }.let { "${it.mark} ${activity.getString(it.label)}" }

    fun build(activity: Activity, menu: Menu) {
        PAGES.forEachIndexed { at, page ->
            val here = page.target == activity.javaClass
            val words = SpannableString("${page.mark}  ${activity.getString(page.label)}")
            if (!here) words.setSpan(ForegroundColorSpan(Look.ORANGE), 0, page.mark.length, 0)
            menu.add(0, FIRST + at, at, words).apply {
                setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER)
                isEnabled = !here
            }
        }
    }

    /** True when the item was one of ours. */
    fun select(activity: Activity, item: MenuItem): Boolean {
        val page = PAGES.getOrNull(item.itemId - FIRST) ?: return false
        go(activity, page.target, forward = ROW.indexOf(page.target) > ROW.indexOf(activity.javaClass))
        return true
    }

    /** The page [by] places along the ring. */
    fun step(activity: Activity, by: Int): Boolean {
        val here = ROW.indexOf(activity.javaClass)
        if (here < 0) return false
        return go(activity, ROW[Math.floorMod(here + by, ROW.size)], forward = by > 0)
    }

    /** False when the page stays: an update under way is not left. */
    private fun go(activity: Activity, target: Class<out Activity>, forward: Boolean): Boolean {
        if (target == activity.javaClass || (activity as? MainActivity)?.updating == true) return false
        val options = ActivityOptions.makeCustomAnimation(
            activity,
            if (forward) R.anim.slide_in_right else R.anim.slide_in_left,
            if (forward) R.anim.slide_out_left else R.anim.slide_out_right,
        )
        activity.startActivity(
            Intent(activity, target).addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            options.toBundle(),
        )
        return true
    }

    private const val FIRST = 0x7011
}
