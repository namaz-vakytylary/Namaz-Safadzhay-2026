package ru.namaz.safadzhay

import android.content.SharedPreferences

internal enum class PrayerReminderKind(val value: String, val idOffset: Int) {
    ADVANCE("advance", 0),
    AT_START("at_start", 5);

    fun deliveredDatesKey(prayer: String) = "delivered_dates_${value}_$prayer"

    companion object {
        const val EXTRA_KIND = "reminder_kind"
        const val EXTRA_LEAD = "reminder_lead"
        fun fromValue(value: String?) = entries.firstOrNull { it.value == value }
    }
}

internal data class PrayerReminderTiming(val advanceMinutes: Int, val atStart: Boolean) {
    fun leadFor(kind: PrayerReminderKind): Int? = when (kind) {
        PrayerReminderKind.ADVANCE -> advanceMinutes.takeIf { it > 0 }
        PrayerReminderKind.AT_START -> 0.takeIf { atStart }
    }

    companion object {
        const val ADVANCE_KEY = "notify_before_min"
        const val AT_START_KEY = "notify_at_prayer_start"

        @Synchronized fun read(prefs: SharedPreferences): PrayerReminderTiming {
            val advance = prefs.getInt(ADVANCE_KEY, 5).coerceIn(0, 180)
            if (!prefs.contains(AT_START_KEY)) {
                val previousKind = if (advance == 0) PrayerReminderKind.AT_START else PrayerReminderKind.ADVANCE
                val editor = prefs.edit().putBoolean(AT_START_KEY, advance == 0)
                PrayerAlarmScheduler.keys.forEach { prayer ->
                    val dates = prefs.getStringSet("delivered_dates_$prayer", emptySet()).orEmpty() +
                        listOfNotNull(prefs.getString("delivered_$prayer", null))
                    if (dates.isNotEmpty()) {
                        editor.putStringSet(previousKind.deliveredDatesKey(prayer), dates.sortedDescending().take(64).toSet())
                    }
                }
                editor.apply()
            }
            return PrayerReminderTiming(advance, prefs.getBoolean(AT_START_KEY, false))
        }
    }
}
