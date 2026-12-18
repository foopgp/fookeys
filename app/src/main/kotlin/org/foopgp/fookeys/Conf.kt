package org.foopgp.fookeys

import android.content.Context

/** What the person sets, kept between two uses of the application. */
object Conf {

    enum class Theme { DARK, SYSTEM, LIGHT }

    fun theme(context: Context): Theme =
        Theme.entries.firstOrNull { it.name == kept(context).getString("theme", null) } ?: Theme.SYSTEM

    fun theme(context: Context, theme: Theme) = kept(context).edit().putString("theme", theme.name).apply()

    private fun kept(context: Context) = context.getSharedPreferences("configuration", Context.MODE_PRIVATE)
}
