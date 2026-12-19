package org.foopgp.fookeys

import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.Menu
import android.view.MenuItem

/**
 * The four pages, in the menu ⋮ of every page, as foodjis has its own: in
 * the order one walks them with a finger, the one already shown greyed
 * rather than left out, each behind the mark its title wears.
 */
object Menus {

    private class Page(val target: Class<out Activity>, val mark: String, val label: Int)

    private val PAGES = listOf(
        Page(HomeActivity::class.java, "🏠", R.string.page_home),
        Page(CardActivity::class.java, "💳", R.string.page_card),
        Page(NitrokeyActivity::class.java, "🔑", R.string.page_nitrokey),
        Page(ConfActivity::class.java, "⚙️", R.string.page_conf),
    )

    /** The row, a ring walked both ways. */
    val ROW: List<Class<out Activity>> = PAGES.map { it.target }

    /** The name of one of the four, behind its mark. */
    fun label(activity: Activity, target: Class<out Activity>): String =
        PAGES.first { it.target == target }.let { "${it.mark} ${activity.getString(it.label)}" }

    fun title(activity: Activity): String = label(activity, activity.javaClass)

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
        open(activity, page.target)
        return true
    }

    /** One of the four, from the menu or from a button: it slides the way the row lies. */
    fun open(activity: Activity, target: Class<out Activity>) {
        go(activity, target, forward = ROW.indexOf(target) > ROW.indexOf(activity.javaClass))
    }

    /** The page [by] places along the ring. */
    fun step(activity: Activity, by: Int): Boolean {
        val here = ROW.indexOf(activity.javaClass)
        if (here < 0) return false
        return go(activity, ROW[Math.floorMod(here + by, ROW.size)], forward = by > 0)
    }

    /** False when the page stays: an update under way is not left. */
    private fun go(activity: Activity, target: Class<out Activity>, forward: Boolean): Boolean {
        if (target == activity.javaClass || (activity as? NitrokeyActivity)?.updating == true) return false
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
