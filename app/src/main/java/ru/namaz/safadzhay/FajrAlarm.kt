package ru.namaz.safadzhay

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

internal enum class FajrSound(val title: String, val systemType: Int) {
    ALARM("Системный будильник", RingtoneManager.TYPE_ALARM),
    SOFT("Мягкий сигнал", RingtoneManager.TYPE_NOTIFICATION),
    RING("Звонок", RingtoneManager.TYPE_RINGTONE),
    CUSTOM("Мелодия телефона", RingtoneManager.TYPE_ALARM)
}

internal data class FajrAlarmSettings(
    val enabled: Boolean,
    val minutesBefore: Int,
    val sound: FajrSound,
    val customSound: Uri?
) {
    fun soundUri(): Uri = customSound.takeIf { sound == FajrSound.CUSTOM }
        ?: RingtoneManager.getDefaultUri(sound.systemType)

    fun save(context: Context) {
        context.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putBoolean("fajr_alarm_enabled", enabled)
            .putInt("fajr_alarm_lead", minutesBefore)
            .putString("fajr_alarm_sound", sound.name)
            .putString("fajr_alarm_uri", customSound?.toString())
            .apply()
    }

    companion object {
        const val MAX_LEAD = 60

        fun read(context: Context): FajrAlarmSettings {
            val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
            return FajrAlarmSettings(
                prefs.getBoolean("fajr_alarm_enabled", false),
                prefs.getInt("fajr_alarm_lead", 60).coerceIn(0, MAX_LEAD),
                FajrSound.entries.firstOrNull { it.name == prefs.getString("fajr_alarm_sound", null) }
                    ?: FajrSound.ALARM,
                prefs.getString("fajr_alarm_uri", null)?.let(Uri::parse)
            )
        }
    }
}

internal object FajrAlarm {
    private const val REQUEST_CODE = 8301
    private const val SCHEDULED_AT = "fajr_scheduled_at"
    private const val PRAYER_DATE = "fajr_prayer_date"
    private const val LAST_RING = "fajr_last_ring_date"
    private val zone = PrayerAlarmScheduler.zone

    data class Time(val date: LocalDate, val prayer: ZonedDateTime, val ring: ZonedDateTime)

    fun leadLabel(minutes: Int) = when {
        minutes == 0 -> "В момент Фаджра"
        minutes == 60 -> "За 1 час до Фаджра"
        minutes % 100 in 11..14 -> "За $minutes минут до Фаджра"
        minutes % 10 == 1 -> "За $minutes минуту до Фаджра"
        minutes % 10 in 2..4 -> "За $minutes минуты до Фаджра"
        else -> "За $minutes минут до Фаджра"
    }

    fun next(context: Context, minutes: Int, now: Instant = Instant.now()): Time? {
        val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
        val cityId = if (prefs.getString("city", null) == "Москва") "moscow" else "safadzhay"
        return nextTime(
            ScheduleRepository.get(context).days(cityId),
            minutes, now, prefs.getString(LAST_RING, null)
        )
    }

    internal fun nextTime(days: List<PrayerDay>, minutes: Int, now: Instant, lastDate: String?): Time? =
        days.asSequence()
            .filter { it.date != lastDate }
            .map { day ->
                val date = LocalDate.parse(day.date)
                val prayer = date.atTime(LocalTime.parse(day.fajr)).atZone(zone)
                Time(date, prayer, prayer.minusMinutes(minutes.toLong()))
            }
            .filter { it.ring.toInstant().isAfter(now) }
            .minByOrNull { it.ring }

    fun canSchedule(context: Context): Boolean =
        Build.VERSION.SDK_INT < 31 || context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()

    @SuppressLint("ScheduleExactAlarm")
    fun rebuild(context: Context) {
        val settings = FajrAlarmSettings.read(context)
        val manager = context.getSystemService(AlarmManager::class.java)
        val intent = Intent(context, FajrAlarmReceiver::class.java)
        val next = if (settings.enabled && canSchedule(context)) next(context, settings.minutesBefore) else null
        if (next == null) {
            PendingIntent.getBroadcast(context, REQUEST_CODE, intent,
                PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE)?.let {
                manager.cancel(it)
                it.cancel()
            }
            return
        }
        val millis = next.ring.toInstant().toEpochMilli()
        intent.putExtra(SCHEDULED_AT, millis).putExtra(PRAYER_DATE, next.date.toString())
        val pending = PendingIntent.getBroadcast(context, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val show = PendingIntent.getActivity(context, REQUEST_CODE, Intent(context, MainActivity::class.java)
            .setAction(MainActivity.OPEN_FAJR_SETTINGS)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE)
        // The user can revoke exact-alarm access between the check and registering the alarm.
        runCatching { manager.setAlarmClock(AlarmManager.AlarmClockInfo(millis, show), pending) }
            .onFailure { android.util.Log.w("FajrAlarm", "Could not schedule alarm", it) }
    }

    fun deliver(context: Context, intent: Intent) {
        val settings = FajrAlarmSettings.read(context)
        val millis = intent.getLongExtra(SCHEDULED_AT, 0)
        val date = intent.getStringExtra(PRAYER_DATE) ?: return
        val now = Instant.now()
        val trigger = Instant.ofEpochMilli(millis)
        val repo = ScheduleRepository.get(context)
        repo.loadSavedIfNeeded()
        // Check the actual prayer date and minute against current settings before sounding.
        val expected = next(context, settings.minutesBefore, trigger.minusMillis(1))
        if (settings.enabled && expected != null && expected.date.toString() == date &&
            expected.ring.toInstant() == trigger && !now.isBefore(trigger) &&
            Duration.between(trigger, now).toMinutes() < 5
        ) {
            val service = FajrRingingService.intent(context, millis, settings.minutesBefore, false)
            runCatching { ContextCompat.startForegroundService(context, service) }
                .onSuccess {
                    context.getSharedPreferences("settings", Context.MODE_PRIVATE)
                        .edit().putString(LAST_RING, date).apply()
                }
                .onFailure { android.util.Log.w("FajrAlarm", "Could not start alarm", it) }
        }
        rebuild(context)
    }
}

class FajrAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        PrayerAlarmScheduler.worker.execute {
            try {
                FajrAlarm.deliver(context.applicationContext, intent)
            } catch (error: Exception) {
                android.util.Log.w("FajrAlarm", "Could not deliver alarm", error)
            } finally {
                pending?.finish()
            }
        }
    }
}
