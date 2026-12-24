package ru.namaz.safadzhay

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.Executors

/** All UI, receiver and boot requests share this queue and read current settings at execution. */
internal object PrayerAlarmScheduler {
    val worker = Executors.newSingleThreadExecutor()
    val zone: ZoneId = ZoneId.of("Europe/Moscow")
    val keys = listOf("fajr", "zuhr", "asr", "maghrib", "isha")
    val russian = listOf("Фаджр", "Зухр", "Аср", "Магриб", "Иша")
    val tatar = listOf("Иртәнге намаз", "Өйлә намазы", "Икенде намазы", "Ахшам намазы", "Ястү намазы")
    internal var clock: () -> Instant = Instant::now

    fun time(day: PrayerDay, key: String): String? = when (key) {
        "fajr" -> day.fajr; "zuhr" -> day.zuhr; "asr" -> day.asr
        "maghrib" -> day.maghrib; "isha" -> day.isha; else -> null
    }

    fun requestCode(date: LocalDate, key: String, kind: PrayerReminderKind? = null) =
        ((date.toEpochDay() % 100000L) * 10 + keys.indexOf(key) + (kind?.idOffset ?: 0)).toInt()

    private data class ReminderId(val date: LocalDate, val key: String, val kind: PrayerReminderKind?) {
        fun encode() = "$date|$key|${kind?.value ?: "legacy"}"

        fun intent(context: Context) = Intent(context, PrayerNotificationReceiver::class.java).apply {
            kind?.let { action = "${context.packageName}.PRAYER_REMINDER.${it.value}" }
        }

        companion object {
            fun parse(line: String): ReminderId? {
                val parts = line.split('|', limit = 4)
                if (parts.size < 2 || parts[1] !in keys) return null
                val date = runCatching { LocalDate.parse(parts[0]) }.getOrNull() ?: return null
                // Earlier versions stored the date, prayer and display data, with no reminder kind.
                val kind = PrayerReminderKind.fromValue(parts.getOrNull(2))
                return ReminderId(date, parts[1], kind)
            }
        }
    }

    private data class ScheduledReminder(val id: ReminderId, val time: String, val lead: Int) {
        fun trigger(): Instant = id.date.atTime(LocalTime.parse(time)).atZone(zone).toInstant().minusSeconds(lead * 60L)
        fun details(city: String, revision: String) = "$time|$lead|$city|$revision"
    }

    @Synchronized fun rebuild(context: Context) {
        val app = context.applicationContext
        TestAlarmTrace.begin(app, clock().toEpochMilli())
        try {
            rebuildAlarms(app)
            FajrAlarm.rebuild(app)
            TestAlarmTrace.finish(app, true)
        } catch (error: Exception) {
            TestAlarmTrace.finish(app, false)
            throw error
        }
    }

    private fun rebuildAlarms(app: Context) {
        val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val timing = PrayerReminderTiming.read(prefs)
        val leads = PrayerReminderKind.entries.mapNotNull { kind -> timing.leadFor(kind)?.let { kind to it } }
        val city = prefs.getString("city", "Сафаджай") ?: "Сафаджай"
        val cityId = if (city == "Москва") "moscow" else "safadzhay"
        val repo = ScheduleRepository.get(app)
        repo.loadSavedIfNeeded()
        val revision = repo.revision()
        val now = clock()
        val today = now.atZone(zone).toLocalDate()
        val horizon = today.plusDays(14)
        val entries = if (!prefs.getBoolean("notifications_enabled", false) || leads.isEmpty()) emptyList() else {
            val selected = keys.filter { prefs.getBoolean("notify_$it", true) }
            repo.days(cityId).asSequence().mapNotNull { day ->
                val date = LocalDate.parse(day.date)
                if (date in today..horizon) date to day else null
            }.flatMap { (date, day) ->
                selected.asSequence().flatMap { key ->
                    val prayerTime = checkNotNull(time(day, key))
                    leads.asSequence().mapNotNull { (kind, lead) ->
                        val deliveredDates = prefs.getStringSet(kind.deliveredDatesKey(key), emptySet()).orEmpty()
                        if (date.toString() in deliveredDates) null
                        else ScheduledReminder(ReminderId(date, key, kind), prayerTime, lead)
                    }
                }
            }.toList()
        }
        val desired = entries.associate { it.id to it.details(city, revision) }
        val old = prefs.getString("scheduled_prayers", "").orEmpty().lineSequence().mapNotNull { line ->
            ReminderId.parse(line)?.let { it to line.split('|', limit = 4).getOrElse(3) { "" } }
        }.toMap()
        fun saveProjection(records: Map<ReminderId, String>) {
            check(prefs.edit().putString("scheduled_prayers",
                records.entries.joinToString("\n") { (id, details) -> "${id.encode()}|$details" }).commit())
        }
        // Keep identities available for cancellation if the process stops during a rebuild.
        if (old != desired) saveProjection(desired + old)
        val manager = app.getSystemService(AlarmManager::class.java)
        val stale = entries.filter { !it.trigger().isAfter(now) && old[it.id] != desired[it.id] }
            .map { it.id }.filter(old::containsKey)
        ((old.keys - desired.keys) + stale).forEach { id ->
            PendingIntent.getBroadcast(app, requestCode(id.date, id.key, id.kind), id.intent(app),
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)?.let { pending ->
                manager.cancel(pending)
                pending.cancel()
            }
        }
        entries.forEach { reminder ->
            val (id, time, lead) = reminder
            val trigger = reminder.trigger()
            if (!trigger.isAfter(now)) return@forEach
            val intent = id.intent(app).apply {
                putExtra("date", id.date.toString())
                putExtra("key", id.key)
                putExtra("time", time)
                putExtra("city", city)
                putExtra("revision", revision)
                putExtra(PrayerReminderKind.EXTRA_KIND, checkNotNull(id.kind).value)
                putExtra(PrayerReminderKind.EXTRA_LEAD, lead)
            }
            val pending = PendingIntent.getBroadcast(app, requestCode(id.date, id.key, id.kind), intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val exact = setReminderAlarm(manager, trigger, pending)
            TestAlarmTrace.scheduled(app, intent, trigger.toEpochMilli(), exact)
        }
        if (old != desired) saveProjection(desired)
    }

    private fun setReminderAlarm(manager: AlarmManager, trigger: Instant, pending: PendingIntent): Boolean {
        val millis = trigger.toEpochMilli()
        if (Build.VERSION.SDK_INT >= 31 && !manager.canScheduleExactAlarms()) {
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pending)
            return false
        }
        return try {
            manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pending)
            true
        } catch (_: SecurityException) {
            // Access can be revoked between checking permission and setting an alarm.
            manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, millis, pending)
            false
        }
    }

    /** Advance reminders expire at prayer start. Start reminders retain the existing two-minute grace period. */
    fun remainingMinutes(date: LocalDate, time: String, lead: Int, now: Instant): Long? {
        val prayer = date.atTime(LocalTime.parse(time)).atZone(zone).toInstant()
        val trigger = prayer.minusSeconds(lead * 60L)
        val expiry = if (lead == 0) prayer.plusSeconds(120) else prayer
        if (now.isBefore(trigger) || !now.isBefore(expiry)) return null
        return (Duration.between(now, prayer).toMillis().coerceAtLeast(0) + 59_999) / 60_000
    }
}
