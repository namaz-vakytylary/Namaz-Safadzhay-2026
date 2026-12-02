package ru.namaz.safadzhay

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.View
import android.widget.RemoteViews
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.concurrent.Executors

class CompactPrayerWidget : AppWidgetProvider() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == PrayerWidgets.refreshAction(context)) refresh(context)
        else super.onReceive(context, intent)
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = refresh(context)
    override fun onDisabled(context: Context) = refresh(context)
    override fun onDeleted(context: Context, ids: IntArray) = PrayerWidgetSettings.remove(context, ids)

    private fun refresh(context: Context) {
        val pending = goAsync()
        PrayerWidgets.refresh(context) { pending?.finish() }
    }
}

class SchedulePrayerWidget : AppWidgetProvider() {
    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) = refresh(context)
    override fun onDisabled(context: Context) = refresh(context)
    override fun onDeleted(context: Context, ids: IntArray) = PrayerWidgetSettings.remove(context, ids)

    private fun refresh(context: Context) {
        val pending = goAsync()
        PrayerWidgets.refresh(context) { pending?.finish() }
    }
}

internal enum class PrayerWidgetKind(val provider: Class<out AppWidgetProvider>, val layout: Int) {
    COMPACT(CompactPrayerWidget::class.java, R.layout.prayer_widget_compact),
    SCHEDULE(SchedulePrayerWidget::class.java, R.layout.prayer_widget_schedule);

    companion object {
        fun find(context: Context, component: ComponentName?) =
            entries.firstOrNull { ComponentName(context, it.provider) == component }
    }
}

internal object PrayerWidgets {
    private val worker = Executors.newSingleThreadExecutor()
    private val zone = PrayerAlarmScheduler.zone
    private val timeIds = intArrayOf(R.id.widget_fajr, R.id.widget_zuhr, R.id.widget_asr, R.id.widget_maghrib, R.id.widget_isha)
    private val nameIds = intArrayOf(R.id.widget_fajr_name, R.id.widget_zuhr_name, R.id.widget_asr_name,
        R.id.widget_maghrib_name, R.id.widget_isha_name)

    internal data class Upcoming(val index: Int, val time: String, val date: LocalDate, val instant: Instant)
    internal data class Snapshot(val city: String, val today: LocalDate, val day: PrayerDay?, val next: Upcoming?)

    fun refreshAction(context: Context) = "${context.packageName}.REFRESH_PRAYER_WIDGETS"

    fun refresh(context: Context, onComplete: ((Boolean) -> Unit)? = null) {
        val app = context.applicationContext
        worker.execute {
            val result = runCatching { updateAll(app) }
            result.onFailure { Log.w("PrayerWidgets", "Widget update failed", it) }
            onComplete?.invoke(result.isSuccess)
        }
    }

    internal fun snapshot(city: String, now: Instant, readDay: (LocalDate) -> PrayerDay?): Snapshot {
        val today = now.atZone(zone).toLocalDate()
        val todaySchedule = readDay(today)
        fun nextOn(date: LocalDate, schedule: PrayerDay?) = schedule?.let {
            PrayerAlarmScheduler.keys.mapIndexedNotNull { index, key ->
                val time = checkNotNull(PrayerAlarmScheduler.time(it, key))
                val at = date.atTime(LocalTime.parse(time)).atZone(zone).toInstant()
                if (at.isAfter(now)) Upcoming(index, time, date, at) else null
            }.minByOrNull(Upcoming::instant)
        }
        val todayNext = nextOn(today, todaySchedule)
        if (todayNext != null) return Snapshot(city, today, todaySchedule, todayNext)
        val tomorrow = today.plusDays(1)
        val tomorrowSchedule = readDay(tomorrow)
        return Snapshot(city, today, todaySchedule ?: tomorrowSchedule, nextOn(tomorrow, tomorrowSchedule))
    }

    private fun updateAll(context: Context) {
        val manager = AppWidgetManager.getInstance(context)
        val instances = PrayerWidgetKind.entries.flatMap { kind ->
            manager.getAppWidgetIds(ComponentName(context, kind.provider)).map { id -> id to kind }
        }
        if (instances.isEmpty()) {
            cancelRefresh(context)
            return
        }
        val settings = context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
        val city = settings.getString("city", "Сафаджай") ?: "Сафаджай"
        val cityId = if (city == "Москва") "moscow" else "safadzhay"
        val repo = ScheduleRepository.get(context)
        repo.loadSavedIfNeeded()
        val now = Instant.now()
        val snapshot = snapshot(city, now) { repo.day(cityId, it) }
        instances.forEach { (id, kind) ->
            manager.updateAppWidget(id, render(context, id, kind, snapshot, now, PrayerWidgetSettings.read(context, id)))
        }
        val midnight = snapshot.today.plusDays(1).atStartOfDay(zone).toInstant()
        val refreshTime = snapshot.next?.instant?.let { minOf(it, midnight) } ?: midnight
        scheduleRefresh(context, refreshTime)
    }

    internal fun render(
        context: Context, id: Int, kind: PrayerWidgetKind, data: Snapshot, now: Instant, options: PrayerWidgetOptions
    ): RemoteViews {
        val colors = AppColors(options.isDark(context))
        val next = data.next
        val name = next?.let { upcoming ->
            val russian = PrayerAlarmScheduler.russian[upcoming.index]
            val tatar = PrayerAlarmScheduler.tatar[upcoming.index].removeSuffix(" намазы").removeSuffix(" намаз")
            val fullName = if (options.showTatar(context)) "$russian ($tatar)" else russian
            if (upcoming.date == data.today || kind == PrayerWidgetKind.COMPACT) fullName
            else context.getString(R.string.prayer_widget_tomorrow_name, fullName)
        } ?: context.getString(R.string.prayer_widget_no_schedule)
        val open = Intent(context, MainActivity::class.java).apply {
            action = OPEN_PRAYER_ACTION
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val configure = Intent(context, PrayerWidgetSettingsActivity::class.java)
            .putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        return RemoteViews(context.packageName, kind.layout).apply {
            setInt(R.id.prayer_widget_root, "setBackgroundResource",
                if (colors.isDark) R.drawable.prayer_widget_dark else R.drawable.prayer_widget_light)
            setOnClickPendingIntent(R.id.prayer_widget_root,
                PendingIntent.getActivity(context, 8110, open, PendingIntent.FLAG_IMMUTABLE))
            setOnClickPendingIntent(R.id.widget_configure,
                PendingIntent.getActivity(context, id, configure, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE))
            setInt(R.id.widget_configure, "setColorFilter", colors.secondaryText)
            setTextColor(R.id.widget_next_name, colors.onSurface)
            setTextColor(R.id.widget_prayer_time, colors.secondaryText)
            setTextColor(R.id.widget_countdown, colors.primary)
            setTextViewText(R.id.widget_next_name, name)
            val time = next?.let {
                if (it.date != data.today && kind == PrayerWidgetKind.COMPACT)
                    context.getString(R.string.prayer_widget_tomorrow_time, it.time) else it.time
            }
            setTextViewText(R.id.widget_prayer_time, time)
            val countDown = next != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N
            setViewVisibility(R.id.widget_prayer_time, if (countDown) View.VISIBLE else View.GONE)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) setChronometerCountDown(R.id.widget_countdown, countDown)
            val remaining = next?.let { Duration.between(now, it.instant).toMillis().coerceAtLeast(0) } ?: 0L
            setChronometer(R.id.widget_countdown, SystemClock.elapsedRealtime() + remaining, null, countDown)
            if (!countDown) setTextViewText(R.id.widget_countdown, time)
            setViewVisibility(R.id.widget_countdown, if (next == null) View.GONE else View.VISIBLE)
            if (kind == PrayerWidgetKind.SCHEDULE) renderSchedule(data, colors)
        }
    }

    private fun RemoteViews.renderSchedule(data: Snapshot, colors: AppColors) {
        setTextViewText(R.id.widget_city, data.city)
        setTextColor(R.id.widget_city, colors.secondaryText)
        setViewVisibility(R.id.widget_prayer_list, if (data.day == null) View.GONE else View.VISIBLE)
        val schedule = data.day ?: return
        val next = data.next
        val displayedDate = LocalDate.parse(schedule.date)
        PrayerAlarmScheduler.keys.forEachIndexed { index, key ->
            val color = if (next?.index == index && next.date == displayedDate) colors.primary else colors.onSurface
            setTextViewText(nameIds[index], PrayerAlarmScheduler.russian[index])
            setTextViewText(timeIds[index], PrayerAlarmScheduler.time(schedule, key))
            setTextColor(nameIds[index], color)
            setTextColor(timeIds[index], color)
        }
    }

    private fun refreshIntent(context: Context) = Intent(context, CompactPrayerWidget::class.java)
        .setAction(refreshAction(context))

    private fun scheduleRefresh(context: Context, time: Instant) {
        val manager = context.getSystemService(AlarmManager::class.java)
        val pending = PendingIntent.getBroadcast(context, 8111, refreshIntent(context),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val millis = time.toEpochMilli().coerceAtLeast(System.currentTimeMillis() + 1)
        if (Build.VERSION.SDK_INT >= 31 && !manager.canScheduleExactAlarms()) {
            manager.set(AlarmManager.RTC, millis, pending)
            return
        }
        try {
            manager.setExact(AlarmManager.RTC, millis, pending)
        } catch (_: SecurityException) {
            manager.set(AlarmManager.RTC, millis, pending)
        }
    }

    private fun cancelRefresh(context: Context) {
        val pending = PendingIntent.getBroadcast(context, 8111, refreshIntent(context),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE) ?: return
        context.getSystemService(AlarmManager::class.java).cancel(pending)
        pending.cancel()
    }
}
