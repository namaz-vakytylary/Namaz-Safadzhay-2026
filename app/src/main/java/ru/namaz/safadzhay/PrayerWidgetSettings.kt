package ru.namaz.safadzhay

import android.content.Context

internal enum class PrayerWidgetBackground(val label: Int) {
    APP(R.string.prayer_widget_follow_app),
    WHITE(R.string.prayer_widget_white),
    DARK(R.string.prayer_widget_dark)
}

internal enum class PrayerWidgetTatar(val label: Int) {
    APP(R.string.prayer_widget_follow_app),
    SHOW(R.string.prayer_widget_show),
    HIDE(R.string.prayer_widget_hide)
}

internal data class PrayerWidgetOptions(
    val background: PrayerWidgetBackground = PrayerWidgetBackground.APP,
    val tatar: PrayerWidgetTatar = PrayerWidgetTatar.APP
) {
    fun isDark(context: Context) = when (background) {
        PrayerWidgetBackground.APP -> ThemeSettings.isDark(context)
        PrayerWidgetBackground.WHITE -> false
        PrayerWidgetBackground.DARK -> true
    }

    fun showTatar(context: Context) = when (tatar) {
        PrayerWidgetTatar.APP -> showTatarNames(context)
        PrayerWidgetTatar.SHOW -> true
        PrayerWidgetTatar.HIDE -> false
    }
}

internal object PrayerWidgetSettings {
    private fun prefs(context: Context) = context.getSharedPreferences("prayer_widgets", Context.MODE_PRIVATE)

    fun read(context: Context, id: Int): PrayerWidgetOptions {
        val prefs = prefs(context)
        val background = prefs.getString("background_$id", null)
        val tatar = prefs.getString("tatar_$id", null)
        return PrayerWidgetOptions(
            PrayerWidgetBackground.entries.firstOrNull { it.name == background } ?: PrayerWidgetBackground.APP,
            PrayerWidgetTatar.entries.firstOrNull { it.name == tatar } ?: PrayerWidgetTatar.APP
        )
    }

    fun save(context: Context, id: Int, options: PrayerWidgetOptions) {
        prefs(context).edit().putString("background_$id", options.background.name)
            .putString("tatar_$id", options.tatar.name).apply()
    }

    fun remove(context: Context, ids: IntArray) {
        val editor = prefs(context).edit()
        ids.forEach { editor.remove("background_$it").remove("tatar_$it") }
        editor.apply()
    }
}
