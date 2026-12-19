package org.foopgp.fookeys

import android.app.Activity
import android.app.ActivityOptions
import android.content.Intent
import android.view.Gravity
import android.view.View
import android.widget.PopupMenu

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

    /** The menu ⋮, hung under [from]. */
    fun show(activity: Activity, from: View) {
        val popup = PopupMenu(activity, from, Gravity.END)
        PAGES.forEachIndexed { at, page ->
            popup.menu.add(0, at, at, "${page.mark}  ${activity.getString(page.label)}").isEnabled = page.target != activity.javaClass
        }
        popup.setOnMenuItemClickListener {
            open(activity, PAGES[it.itemId].target)
            true
        }
        popup.show()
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
}
