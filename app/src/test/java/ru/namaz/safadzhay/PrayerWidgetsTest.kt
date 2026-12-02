package ru.namaz.safadzhay

import android.app.Activity
import android.app.AlarmManager
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProviderInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.GradientDrawable
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.Chronometer
import android.widget.FrameLayout
import android.widget.RadioGroup
import android.widget.TextView
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h800dp-mdpi")
class PrayerWidgetsTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val settings get() = app.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
    private val today = LocalDate.of(2026, 12, 31)
    private val tomorrow = today.plusDays(1)
    private val zone = PrayerAlarmScheduler.zone
    private fun at(hour: Int, minute: Int) = today.atTime(hour, minute).atZone(zone).toInstant()
    private fun day(date: LocalDate) = PrayerDay(date.toString(), "06:00", "12:00", "14:00", "16:21", "18:10")

    @Before fun clearSettings() {
        settings.edit().clear().commit()
        app.getSharedPreferences("prayer_widgets", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun widgetOverridesAreIndependentAndAppSettingsRemainTheDefault() {
        val white = PrayerWidgetOptions(PrayerWidgetBackground.WHITE, PrayerWidgetTatar.HIDE)
        val dark = PrayerWidgetOptions(PrayerWidgetBackground.DARK, PrayerWidgetTatar.SHOW)
        PrayerWidgetSettings.save(app, 41, white)
        PrayerWidgetSettings.save(app, 42, dark)
        ThemeSettings.save(app, ThemeMode.DARK)
        settings.edit().putBoolean("show_tatar_names", false).commit()
        assertTrue(PrayerWidgetSettings.read(app, 43).isDark(app))
        assertFalse(PrayerWidgetSettings.read(app, 43).showTatar(app))
        assertEquals(white, PrayerWidgetSettings.read(app, 41))
        assertEquals(dark, PrayerWidgetSettings.read(app, 42))
        assertFalse(white.isDark(app))
        assertFalse(white.showTatar(app))
        assertTrue(dark.isDark(app))
        assertTrue(dark.showTatar(app))
        PrayerWidgetSettings.remove(app, intArrayOf(41))
        assertEquals(PrayerWidgetOptions(), PrayerWidgetSettings.read(app, 41))
        assertEquals(dark, PrayerWidgetSettings.read(app, 42))
    }

    @Test fun widgetUsesNextPrayerAndNeverInventsATimeForMissingDays() {
        val schedules = mapOf(today to day(today), tomorrow to day(tomorrow))
        val before = PrayerWidgets.snapshot("Москва", at(15, 59), schedules::get)
        assertEquals("16:21", before.next!!.time)
        val atStart = PrayerWidgets.snapshot("Москва", at(16, 21), schedules::get)
        assertEquals("18:10", atStart.next!!.time)
        val evening = PrayerWidgets.snapshot("Сафаджай", at(20, 0), schedules::get)
        assertEquals(tomorrow, evening.next!!.date)
        assertEquals(today.toString(), evening.day!!.date)
        val missing = PrayerWidgets.snapshot("Сафаджай", at(20, 0)) { null }
        assertNull(missing.next)
        assertNull(missing.day)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun bothLayoutsKeepTheTimerLargerAndUseTheRequestedBackgroundAndNames() {
        val now = at(15, 59)
        val snapshot = PrayerWidgets.snapshot("Москва", now) { day(it) }
        val white = PrayerWidgetOptions(PrayerWidgetBackground.WHITE, PrayerWidgetTatar.HIDE)
        val dark = PrayerWidgetOptions(PrayerWidgetBackground.DARK, PrayerWidgetTatar.SHOW)
        for (kind in PrayerWidgetKind.entries) {
            for ((options, expectedName, color) in listOf(
                Triple(white, "Магриб", Color.WHITE),
                Triple(dark, "Магриб (Ахшам)", AppColors(true).surface)
            )) {
                val root = PrayerWidgets.render(app, 41, kind, snapshot, now, options).apply(app, FrameLayout(app))
                assertEquals(expectedName, root.findViewById<TextView>(R.id.widget_next_name).text.toString())
                assertEquals(color, (root.background as GradientDrawable).color!!.defaultColor)
                val timer = root.findViewById<Chronometer>(R.id.widget_countdown)
                val time = root.findViewById<TextView>(R.id.widget_prayer_time)
                assertEquals(View.VISIBLE, timer.visibility)
                assertTrue(timer.isCountDown)
                assertTrue(timer.textSize > time.textSize)
                assertEquals("16:21", time.text.toString())
                val width = if (kind == PrayerWidgetKind.COMPACT) 140 else 280
                val height = if (kind == PrayerWidgetKind.COMPACT) 58 else 120
                root.measure(View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
                root.layout(0, 0, width, height)
                assertTrue(timer.textSize > time.textSize)
                val rootGroup = root as ViewGroup
                fun assertVisible(view: View) {
                    val bounds = Rect(0, 0, view.width, view.height)
                    rootGroup.offsetDescendantRectToMyCoords(view, bounds)
                    assertTrue("Child clipped: $bounds within ${width}x$height", !bounds.isEmpty &&
                        bounds.left >= 0 && bounds.top >= 0 && bounds.right <= width && bounds.bottom <= height)
                }
                listOf(timer, time, root.findViewById<View>(R.id.widget_configure)).forEach(::assertVisible)
                assertTrue(root.findViewById<View>(R.id.widget_configure).isClickable)
                if (kind == PrayerWidgetKind.SCHEDULE) {
                    assertEquals("Москва", root.findViewById<TextView>(R.id.widget_city).text.toString())
                    val labels = listOf(R.id.widget_fajr, R.id.widget_zuhr, R.id.widget_asr, R.id.widget_maghrib, R.id.widget_isha)
                    assertEquals(listOf("06:00", "12:00", "14:00", "16:21", "18:10"),
                        labels.map { root.findViewById<TextView>(it).text.toString() })
                    labels.forEach { assertVisible(root.findViewById(it)) }
                    assertEquals(AppColors(options.isDark(app)).primary,
                        root.findViewById<TextView>(R.id.widget_maghrib).currentTextColor)
                }
            }
        }
    }

    @Test
    @Config(sdk = [23])
    fun androidSixDisplaysThePrayerTimeInTheTimerPosition() {
        val now = at(15, 59)
        val snapshot = PrayerWidgets.snapshot("Москва", now) { day(it) }
        val root = PrayerWidgets.render(app, 41, PrayerWidgetKind.COMPACT, snapshot, now,
            PrayerWidgetOptions()).apply(app, FrameLayout(app))
        assertEquals("16:21", root.findViewById<Chronometer>(R.id.widget_countdown).text.toString())
        assertEquals(View.GONE, root.findViewById<View>(R.id.widget_prayer_time).visibility)
    }

    @Test fun emptyCacheProvidesAnHonestStateWithNoCountdown() {
        val now = at(15, 59)
        val snapshot = PrayerWidgets.snapshot("Москва", now) { null }
        for (kind in PrayerWidgetKind.entries) {
            val root = PrayerWidgets.render(app, 2, kind, snapshot, now, PrayerWidgetOptions()).apply(app, FrameLayout(app))
            assertEquals("Нет данных о намазе", root.findViewById<TextView>(R.id.widget_next_name).text.toString())
            assertEquals(View.GONE, root.findViewById<View>(R.id.widget_countdown).visibility)
            assertEquals(View.GONE, root.findViewById<View>(R.id.widget_prayer_time).visibility)
        }
    }

    @Test fun configurationValidatesTheOwnerAndStoresChoicesForOneWidget() {
        TestNetwork.offline(app)
        val owner = ComponentName(app, CompactPrayerWidget::class.java)
        val widgetManager = shadowOf(AppWidgetManager.getInstance(app))
        val id = widgetManager.createWidget(CompactPrayerWidget::class.java, R.layout.prayer_widget_compact)
        widgetManager.putWidgetInfo(id, AppWidgetProviderInfo().apply { provider = owner })
        val intent = Intent(app, PrayerWidgetSettingsActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        val activity = Robolectric.buildActivity(PrayerWidgetSettingsActivity::class.java, intent).setup().get()
        for ((group, choice) in listOf(
            R.id.widget_background_choices to PrayerWidgetBackground.WHITE.ordinal,
            R.id.widget_tatar_choices to PrayerWidgetTatar.HIDE.ordinal
        )) {
            activity.findViewById<RadioGroup>(group).getChildAt(choice).performClick()
        }
        fun save(view: View): Button? {
            if (view is Button && view.text == app.getString(R.string.prayer_widget_save)) return view
            if (view is ViewGroup) {
                for (i in 0 until view.childCount) save(view.getChildAt(i))?.let { return it }
            }
            return null
        }
        checkNotNull(save(activity.findViewById(android.R.id.content))).performClick()
        val finished = CountDownLatch(1)
        PrayerWidgets.refresh(app) { finished.countDown() }
        assertTrue(finished.await(15, TimeUnit.SECONDS))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
        assertEquals(PrayerWidgetOptions(PrayerWidgetBackground.WHITE, PrayerWidgetTatar.HIDE),
            PrayerWidgetSettings.read(app, id))
        assertTrue(shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.isNotEmpty())
        val invalid = Robolectric.buildActivity(PrayerWidgetSettingsActivity::class.java,
            Intent(app, PrayerWidgetSettingsActivity::class.java).putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id + 20))
            .create().get()
        assertTrue(invalid.isFinishing)
        assertEquals(Activity.RESULT_CANCELED, shadowOf(invalid).resultCode)
    }
}
