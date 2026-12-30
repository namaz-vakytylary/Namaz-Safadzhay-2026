package ru.namaz.safadzhay

import android.app.Activity
import android.app.DatePickerDialog
import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Intent
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.hardware.GeomagneticField
import android.hardware.Sensor

import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.SeekBar
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import java.time.Duration
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.PI

private data class Prayer(val name: String, val tatar: String, val time: String)

private const val SOUND_PICKER_REQUEST = 8102
private const val FAJR_SOUND_PICKER_REQUEST = 8103
private const val FAJR_NOTIFICATION_REQUEST = 8104
private const val OPEN_PRAYER_ACTION = "ru.namaz.safadzhay.test.OPEN_PRAYER"
private const val SETTINGS_PREFS = "settings"
private const val SOUND_URI_KEY = "notification_sound_uri"
private const val NOTIFICATIONS_ENABLED_KEY = "notifications_enabled"
private const val EXACT_ALARM_PROMPTED_KEY = "exact_alarm_prompted"
private const val SHOW_TATAR_NAMES_KEY = "show_tatar_names"

private fun showTatarNames(context: Context): Boolean =
    context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE).getBoolean(SHOW_TATAR_NAMES_KEY, true)

private fun prayerDisplayName(context: Context, russian: String, tatar: String): String =
    if (showTatarNames(context) && tatar.isNotBlank()) "$russian ($tatar)" else russian

private fun selectedNotificationSound(context: Context): Uri {
    val prefs = context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
    val saved = prefs.getString(SOUND_URI_KEY, null)
    return saved?.let { runCatching { Uri.parse(it) }.getOrNull() }
        ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
}

internal fun notificationChannelId(context: Context): String {
    val sound = selectedNotificationSound(context).toString()
    return "prayer_times_v3_${sound.hashCode().toUInt().toString(16)}"
}

private fun ensurePrayerNotificationChannel(context: Context): String {
    val channelId = notificationChannelId(context)
    if (Build.VERSION.SDK_INT >= 26) {
        val sound = selectedNotificationSound(context)
        val audioAttributes = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_NOTIFICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build()
        val channel = NotificationChannel(
            channelId,
            "Время намаза",
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Напоминания о времени намаза"
            setSound(sound, audioAttributes)
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 500, 250, 500)
            setShowBadge(true)
        }
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(channel)
    }
    return channelId
}


// Process-wide queues let a completed download rebuild alarms even if its screen was closed.
private val prayerAlarmWorker = PrayerAlarmScheduler.worker
private val calendarUpdateWorker = java.util.concurrent.Executors.newSingleThreadExecutor()

class MainActivity : Activity() {
    companion object {
        internal const val OPEN_FAJR_SETTINGS = "ru.namaz.safadzhay.test.OPEN_FAJR_SETTINGS"
    }

    private var fajrDraft: FajrAlarmSettings? = null
    private var fajrFromNotifications = false

    private val zone = ZoneId.of("Europe/Moscow")
    private val handler = Handler(Looper.getMainLooper())
    private var nextNetworkCheck = 0L
    private val ticker = object : Runnable {
        override fun run() {
            update()
            val elapsed = android.os.SystemClock.elapsedRealtime()
            if (elapsed >= nextNetworkCheck && !notificationPermissionPending) {
                nextNetworkCheck = elapsed + 300_000L
                scheduleUpdateChecker.allowRetryIfDue(); startScheduleUpdateCheck()
            }
            handler.postDelayed(this, 1000L)
        }
    }
    private val alarmExecutor = prayerAlarmWorker
    private lateinit var scheduleRepository: ScheduleRepository
    private lateinit var scheduleUpdateChecker: ScheduleUpdateChecker
    private lateinit var holidayRepository: HolidayRepository
    private lateinit var hijriRepository: HijriRepository
    private var calendarCheckAt = Long.MIN_VALUE
    private var calendarCheckRunning = false
    private var panelRoute = ""
    private var appUpdateController: AppUpdateController? = null
    private var appUpdateSuccessBanner: AppUpdateSuccessBanner? = null
    private var activeCompass: QiblaCompassView? = null
    private var activeQiblaLocation: QiblaLocationController? = null
    private var lastPrayerRender = ""
    private var lastCalendarRender = ""
    private var lastAlarmSignature = ""
    private var lastDay: LocalDate? = null
    private lateinit var countdownStart: TextView
    private lateinit var headerBox: LinearLayout
    private lateinit var ramadanCard: LinearLayout
    private lateinit var heroCopy: LinearLayout
    private lateinit var palette: AppColors
    private val mint get() = palette.primary
    private val muted get() = palette.secondaryText
    private val ink get() = palette.onBackground
    private var settingsPanel: android.app.Dialog? = null
    private var aboutDialog: android.app.Dialog? = null
    private var scheduleUpdateDialog: android.app.Dialog? = null
    private var scheduleUpdateBar: android.widget.ProgressBar? = null
    private var scheduleUpdatePercent: TextView? = null
    private var scheduleUpdateStatus: TextView? = null
    private var scheduleUpdateShownAt = 0L
    private var scheduleUpdateCompletionPending = false
    private var settingsPanelBack: () -> Unit = {}

    private lateinit var scheduleRetry: TextView
    private var scheduleProgressRequested = false
    private lateinit var countdown: TextView
    private lateinit var countdownLabel: TextView
    private lateinit var nextName: TextView
    private lateinit var dateText: TextView
    private lateinit var currentTimeText: TextView
    private lateinit var prayerList: LinearLayout
    private lateinit var progress: CardProgressIndicator
    private lateinit var eventBanner: TextView
    private lateinit var countdownCard: android.widget.FrameLayout
    private lateinit var ramadanCountdownBackground: ImageView
    private lateinit var modeRow: LinearLayout
    private lateinit var todayButtonView: TextView
    private lateinit var scheduleButtonView: TextView
    private var scheduleTabSelected: Boolean = false
    private lateinit var mainScroll: ScrollView
    private lateinit var calendarPanel: LinearLayout
    private lateinit var calendarTitle: TextView
    private lateinit var calendarStatus: TextView
    private lateinit var calendarGrid: android.widget.GridLayout
    private lateinit var holidayCard: LinearLayout
    private var calendarMonth = YearMonth.now(zone)
    private val prayerKeys = listOf("fajr", "zuhr", "asr", "maghrib", "isha")
    private val prayerRussian = listOf("Фаджр", "Зухр", "Аср", "Магриб", "Иша")
    private val prayerTatar = listOf("Иртәнге намаз", "Өйлә намазы", "Икенде намазы", "Ахшам намазы", "Ястү намазы")

    private var selectedDate: LocalDate? = null
    private var selectedCity: String = "Сафаджай"
    private lateinit var citySelection: CitySelectionSettings
    private lateinit var cityLocation: CityLocationController
    private var citySettingsSummary: TextView? = null
    private val cityButtons = mutableListOf<RadioButton>()
    private var notificationPermissionPending = false
    private lateinit var placeText: TextView





    private val names = listOf(
        Triple("Фаджр", "Иртәнге намаз", 0),
        Triple("Зухр", "Өйлә намазы", 1),
        Triple("Аср", "Икенде намазы", 2),
        Triple("Магриб", "Ахшам намазы", 3),
        Triple("Иша", "Ястү намазы", 4)
    )

    private val hijriMonthNames = listOf(
        "Мухаррам", "Сафар", "Раби аль-авваль", "Раби ас-сани",
        "Джумада аль-уля", "Джумада ас-сания", "Раджаб", "Шаабан",
        "Рамадан", "Шавваль", "Зуль-каада", "Зуль-хиджа"
    )


    // Даты для августа–декабря 2026 взяты из календаря IslamicFinder.
    // Начало месяцев: 14.08 — 1 Раби аль-авваль; 12.09 — 1 Раби ас-сани;
    // 12.10 — 1 Джумада аль-уля; 11.11 — 1 Джумада ас-сания; 11.12 — 1 Раджаб.
    private val hijriAnchors = listOf(
        Triple(LocalDate.of(2026, 8, 1), 2, 18),
        Triple(LocalDate.of(2026, 8, 14), 3, 1),
        Triple(LocalDate.of(2026, 9, 12), 4, 1),
        Triple(LocalDate.of(2026, 10, 12), 5, 1),
        Triple(LocalDate.of(2026, 11, 11), 6, 1),
        Triple(LocalDate.of(2026, 12, 11), 7, 1)
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        palette = ThemeSettings.colors(this)
        setTheme(if (palette.isDark) R.style.AppTheme else R.style.AppThemeLight)
        super.onCreate(savedInstanceState)
        scheduleRepository = ScheduleRepository.get(applicationContext)
        scheduleUpdateChecker = (lastNonConfigurationInstance as? ScheduleUpdateChecker)
            ?: ScheduleUpdateChecker(applicationContext)
        holidayRepository = HolidayRepository(applicationContext)
        hijriRepository = HijriRepository(applicationContext)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val openedFromReminder = intent?.action == OPEN_PRAYER_ACTION
        selectedDate = savedInstanceState?.getString("selected_date")?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: uiNow().toLocalDate()
        val prefs = getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
        val sameProcess = savedInstanceState?.getString("city_session_process") == CitySelectionSession.processToken
        val citySession = CitySelectionSession(
            manualOverride = sameProcess && savedInstanceState?.getBoolean("city_session_manual_override") == true,
            startupChecked = sameProcess && savedInstanceState?.getBoolean("city_session_startup_checked") == true,
            latestFixNanos = if (sameProcess) savedInstanceState?.getLong("city_session_latest_fix_nanos") ?: 0L else 0L
        )
        if (sameProcess) TestGeoTrace.restore(citySession, savedInstanceState)
        citySelection = CitySelectionSettings(this, citySession)
        selectedCity = citySelection.savedCity()?.name ?: "Сафаджай"
        cityLocation = CityLocationController(this, citySelection,
            { availableCitySchedules() }, { onScheduleCitySelected(it) }, { /* No location status in UI. */ })
        scheduleTabSelected = savedInstanceState?.getBoolean("schedule_tab") ?: false
        if (openedFromReminder) { selectedDate = LocalDate.now(zone); scheduleTabSelected = false }
        calendarMonth = savedInstanceState?.getString("calendar_month")?.let {
            runCatching { YearMonth.parse(it) }.getOrNull()
        } ?: YearMonth.from(selectedDate)
        createNotificationChannel()
        buildUi()
        update()
        schedulePrayerNotifications()
        val firstNotificationSetup = !prefs.contains(NOTIFICATIONS_ENABLED_KEY)
val needsNotificationPermission = firstNotificationSetup &&
    Build.VERSION.SDK_INT >= 33 &&
    ContextCompat.checkSelfPermission(this@MainActivity, "android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED

notificationPermissionPending = savedInstanceState?.getBoolean("notification_permission_pending") == true
if (needsNotificationPermission) {
    if (!notificationPermissionPending) {
        notificationPermissionPending = true
        requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 7001)
    }
} else {
    notificationPermissionPending = false
    maybeRequestExactAlarmPermission()
    startScheduleUpdateCheck()
}
        when {
            intent?.action == OPEN_FAJR_SETTINGS -> openFajrFromSystem()
            !openedFromReminder -> restorePanel(savedInstanceState)
        }

        if (savedInstanceState?.getBoolean("show_about") == true) showAboutDialog()
        
                
    
        appUpdateController = runCatching {
            AppUpdateController(this, RuStoreAppUpdateSource.create(this), {
                !isFinishing && !isDestroyed && hasWindowFocus() && mainScroll.isLaidOut &&
                    panelRoute.isEmpty() && settingsPanel?.isShowing != true &&
                    aboutDialog?.isShowing != true && scheduleUpdateDialog?.isShowing != true &&
                    !notificationPermissionPending
            }, savedState = savedInstanceState, showReadyNotice = { install ->
                appUpdateSuccessBanner?.close()
                appUpdateSuccessBanner = AppUpdateSuccessBanner(this, "Обновление готово к установке · Установить", install)
            }, showSuccess = { version ->
                appUpdateSuccessBanner?.close()
                appUpdateSuccessBanner = AppUpdateSuccessBanner(this, "Обновлено до версии $version")
            })
        }.getOrNull()
        if (openedFromReminder) intent.action = Intent.ACTION_MAIN

    }
    private fun refreshCalendars(force: Boolean) {
        val elapsed = android.os.SystemClock.elapsedRealtime()
        if (calendarCheckRunning || (!force && calendarCheckAt != Long.MIN_VALUE &&
                elapsed - calendarCheckAt < 300_000L)) return
        calendarCheckAt = elapsed
        calendarCheckRunning = true
        val year = LocalDate.now(zone).year
        val holidayYears = (year..year + 1).filter { it in 2026..2100 }.toSet()
        val hijriYears = (year - 1..year + 1).toSet().plus(selectedDate?.year ?: year)
        calendarUpdateWorker.execute {
            try {
                hijriRepository.loadSaved()
                holidayYears.forEach { targetYear ->
                    holidayRepository.loadSaved(targetYear)?.let { HolidayCalendar.setRemote(targetYear, it) }
                }
                if (ScheduleUpdateChecker.isOnline(applicationContext)) {
                    holidayRepository.loadManifest()?.let { manifest ->
                        hijriRepository.sync(manifest, hijriYears)
                        holidayRepository.downloadYears(holidayYears, manifest).forEach { (loadedYear, holidays) ->
                            HolidayCalendar.setRemote(loadedYear, holidays)
                        }
                    }
                }
            } catch (error: Exception) {
                android.util.Log.w("CalendarUpdate", "Background check failed: ${error.javaClass.simpleName}")
            } finally {
                handler.post {
                    calendarCheckRunning = false
                    if (!isDestroyed) {
                        lastCalendarRender = ""
                        update()
                    }
                }
            }
        }
    }

    private fun startScheduleUpdateCheck(forceCalendars: Boolean = false) {
        refreshCalendars(forceCalendars)
        scheduleUpdateChecker.checkOnce(
            onProgress = { year, value -> showScheduleUpdateDialog(year, value) },
            onFinished = {
                handler.post {
                    scheduleProgressRequested = false
                    if (!scheduleUpdateCompletionPending) dismissScheduleUpdateDialog()
                }
            },
            onChanged = { onScheduleUpdated() }
        )
    }

    private fun text(value: String, size: Float, color: Int, bold: Boolean = false): TextView = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        typeface = Typeface.create("sans", if (bold) Typeface.BOLD else Typeface.NORMAL)
        includeFontPadding = true
        maxLines = 3
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun surface(selected: Boolean = false, radius: Int = 18): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(if (selected) palette.activePrayer else palette.surface)
        setStroke(dp(1), if (selected) mint else palette.outline)
    }
    private fun showScheduleUpdateDialog(year: Int, value: Int) {
    handler.post {
        if (isFinishing || isDestroyed) return@post
        // This decision reads Activity/session state only on the UI thread.
        if (!scheduleProgressRequested && scheduleUpdateDialog == null &&
            scheduleRepository.day(selectedCityId(), LocalDate.now(zone)) != null) return@post

        val safeValue = value.coerceIn(0, 100)

        if (scheduleUpdateDialog == null) {
            val gold = palette.gold
            val brightGreen = palette.brightProgress
            val progressTrack = palette.progressTrack

            val root = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(
                    dp(24),
                    dp(22),
                    dp(24),
                    dp(22)
                )

                background = GradientDrawable(
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(
                        palette.updateTop,
                        palette.updateBottom
                    )
                ).apply {
                    cornerRadius = dp(26).toFloat()
                    setStroke(dp(2), gold)
                }
            }

            root.addView(
                label(
                    "☪",
                    34f,
                    gold,
                    true
                ).apply {
                    gravity = Gravity.CENTER
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            root.addView(
                label(
                    "Обновление расписания",
                    22f,
                    ink,
                    true
                ).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, dp(6), 0, 0)
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            root.addView(
                label(
                    "Загружаем актуальные времена намаза...",
                    15f,
                    muted
                ).apply {
                    gravity = Gravity.CENTER
                    setPadding(0, dp(8), 0, dp(18))
                },
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val progressRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }

            val bar = android.widget.ProgressBar(
                this,
                null,
                android.R.attr.progressBarStyleHorizontal
            ).apply {
                max = 100
                progress = 0

                progressTintList =
                    android.content.res.ColorStateList.valueOf(brightGreen)

                progressBackgroundTintList =
                    android.content.res.ColorStateList.valueOf(progressTrack)
            }

            progressRow.addView(
                bar,
                LinearLayout.LayoutParams(
                    0,
                    dp(18),
                    1f
                )
            )

            val percent = label(
                "0%",
                20f,
                ink,
                true
            ).apply {
                gravity = Gravity.CENTER
            }

            progressRow.addView(
                percent,
                LinearLayout.LayoutParams(
                    dp(64),
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    leftMargin = dp(12)
                }
            )

            root.addView(
                progressRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val status = label(
                "Загружаем данные на $year год...",
                14f,
                muted
            ).apply {
                gravity = Gravity.CENTER
                setPadding(0, dp(12), 0, dp(18))
            }

            root.addView(
                status,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val notice = label(
                "ⓘ   Пожалуйста, не закрывайте приложение",
                14f,
                ink
            ).apply {
                gravity = Gravity.CENTER

                setPadding(
                    dp(14),
                    dp(12),
                    dp(14),
                    dp(12)
                )

                background = GradientDrawable().apply {
                    cornerRadius = dp(24).toFloat()
                    setColor(palette.noticeSurface)
                    setStroke(
                        dp(1),
                        palette.noticeOutline
                    )
                }
            }

            root.addView(
                notice,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            )

            val dialog = android.app.Dialog(this)

            dialog.requestWindowFeature(
                android.view.Window.FEATURE_NO_TITLE
            )

            dialog.setCancelable(true)
            dialog.setOnCancelListener { scheduleUpdateChecker.cancel() }
            dialog.setCanceledOnTouchOutside(false)
            dialog.setContentView(root)

            dialog.show()
            dialog.window?.let { prepareThemedWindow(it) }

            val dialogWidth = minOf(
                resources.displayMetrics.widthPixels - dp(32),
                dp(520)
            ).coerceAtLeast(dp(280))

            dialog.window?.apply {
                setBackgroundDrawable(
                    android.graphics.drawable.ColorDrawable(
                        Color.TRANSPARENT
                    )
                )

                addFlags(
                    android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND
                )

                setDimAmount(0.55f)

                setLayout(
                    dialogWidth,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
            }

            scheduleUpdateDialog = dialog
            scheduleUpdateBar = bar
            scheduleUpdatePercent = percent
            scheduleUpdateStatus = status
            scheduleUpdateShownAt = android.os.SystemClock.uptimeMillis()
scheduleUpdateCompletionPending = false

        }
        scheduleUpdateBar?.progress = safeValue
        scheduleUpdatePercent?.text = "$safeValue%"
        scheduleUpdateStatus?.text = when {
            safeValue >= 100 -> "Проверка завершена"
            safeValue >= 68 -> "Проверка данных"
            safeValue >= 12 -> "Загрузка расписания"
            else -> "Проверка обновлений"
        }
        if (safeValue >= 100) {
            scheduleUpdateCompletionPending = true
            handler.postDelayed({ dismissScheduleUpdateDialog() }, 600L)
        }
    }
}

private fun dismissScheduleUpdateDialog() {
    handler.post {
        scheduleUpdateDialog?.dismiss()

        scheduleUpdateDialog = null
        scheduleUpdateBar = null
        scheduleUpdatePercent = null
        scheduleUpdateStatus = null
    }
}
    private fun cardBackground(next: Boolean, passed: Boolean): GradientDrawable = surface(next)

    private fun iftarPrayerBackground(): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(18).toFloat()
        setColor(palette.iftarSurface)
        setStroke(dp(2), palette.ramadanAccent)
    }
    private fun label(value: String, size: Float = 15f, color: Int = ink, bold: Boolean = false): TextView = text(value, size, color, bold).apply {
        includeFontPadding = false
    }
    private fun button(value: String, action: () -> Unit): TextView = label(value, 16f, palette.onAction, true).apply {
        gravity = Gravity.CENTER
        minHeight = dp(48)
        setPadding(dp(12), dp(10), dp(12), dp(10))
        background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(mint) }
        isFocusable = true
        setOnClickListener { action() }
    }

    private fun tabBackground(selected: Boolean): GradientDrawable = GradientDrawable().apply {
        cornerRadius = dp(24).toFloat()
        setColor(if (selected) palette.tabSelected else Color.TRANSPARENT)
    }

    private fun updateTabStyles() {
        if (!::todayButtonView.isInitialized || !::scheduleButtonView.isInitialized) return
        todayButtonView.background = tabBackground(!scheduleTabSelected)
        scheduleButtonView.background = tabBackground(scheduleTabSelected)
        todayButtonView.setTextColor(if (!scheduleTabSelected) palette.onPrimary else palette.tabInactiveText)
        scheduleButtonView.setTextColor(if (scheduleTabSelected) palette.onPrimary else palette.tabInactiveText)
    }

    private fun buildUi() {
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        prepareThemedWindow(window)
        val scroll = TodayLayoutScrollView(this).apply {
            setBackgroundColor(palette.background); isFillViewport = true
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(8), dp(16), dp(12))
        }
        scroll.addView(root, ViewGroup.LayoutParams(-1, -2))
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { _, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val gestures = insets.getInsets(WindowInsetsCompat.Type.mandatorySystemGestures())
            scroll.contentInsets = androidx.core.graphics.Insets.of(
                bars.left, bars.top, bars.right, maxOf(bars.bottom, gestures.bottom)
            )
            insets
        }
        headerBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(headerBox, LinearLayout.LayoutParams(-1, -2))
        val top = android.widget.FrameLayout(this)
        top.addView(label("Намаз", 28f, ink, true).apply { gravity = Gravity.CENTER; minHeight = dp(44) }, android.widget.FrameLayout.LayoutParams(-1, -2))
        fun shortcut(res: Int, desc: String, side: Int, action: () -> Unit) {
            top.addView(ImageView(this).apply {
                setImageResource(res); if (!palette.isDark) setColorFilter(mint); setPadding(dp(11), dp(11), dp(11), dp(11))
                contentDescription = desc; isFocusable = true; setOnClickListener { action() }; TouchTargets.expand(this)
            }, android.widget.FrameLayout.LayoutParams(dp(48), dp(44), side))
        }
        shortcut(R.drawable.ic_qibla, "Кибла", Gravity.START) { showQiblaCompass() }
        shortcut(R.drawable.ic_settings, "Настройки", Gravity.END) { showSettingsDialog() }
        headerBox.addView(top)
        placeText = label(selectedCity, 19f, mint, true).apply { gravity = Gravity.CENTER }
        headerBox.addView(placeText.apply { minHeight = dp(29) }, LinearLayout.LayoutParams(-1, -2))
        dateText = label("", 15f, muted).apply {
            gravity = Gravity.CENTER; maxLines = Int.MAX_VALUE; setPadding(0, dp(3), 0, dp(3))
            contentDescription = "Дата и календарь"; isFocusable = true
            setOnClickListener { scheduleTabSelected = true; update() }
        }
        headerBox.addView(dateText, LinearLayout.LayoutParams(-1, -2))
        currentTimeText = label("", 17f, muted, true).apply { gravity = Gravity.CENTER }
        headerBox.addView(currentTimeText.apply { minHeight = dp(29) }, LinearLayout.LayoutParams(-1, -2))
        eventBanner = label("", 13f, mint, true).apply {
            gravity = Gravity.CENTER; maxLines = Int.MAX_VALUE
            setPadding(dp(12), dp(7), dp(12), dp(7)); background = surface(); visibility = View.GONE
        }
        headerBox.addView(eventBanner, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
        ramadanCard = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    gravity = Gravity.CENTER
    visibility = View.GONE

    val backgroundImage = ImageView(this@MainActivity).apply {
    setImageResource(R.drawable.ramadan_header)
    scaleType = ImageView.ScaleType.CENTER_CROP

    clipToOutline = true
    outlineProvider = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) {
            outline.setRoundRect(
                0,
                0,
                view.width,
                view.height,
                dp(16).toFloat()
            )
        }
    }
}

    val textLayer = LinearLayout(this@MainActivity).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        translationX = dp(20).toFloat()
        setPadding(dp(16), dp(10), dp(16), dp(10))

        addView(
            label("Рамадан", 18f, palette.ramadanImageAccent, true).apply {
                gravity = Gravity.CENTER
            },
            LinearLayout.LayoutParams(-1, -2)
        )

        addView(
            label("", 14f, palette.ramadanHeaderText, true).apply {
                gravity = Gravity.CENTER
                tag = "ramadan_day"
            },
            LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(3)
            }
        )
    }

    addView(
        android.widget.FrameLayout(this@MainActivity).apply {
            addView(
                backgroundImage,
                android.widget.FrameLayout.LayoutParams(-1, -1)
            )
            addView(
                textLayer,
                android.widget.FrameLayout.LayoutParams(-1, -1)
            )
        },
        LinearLayout.LayoutParams(-1, -1)
    )
}

headerBox.addView(
    ramadanCard,
    LinearLayout.LayoutParams(-1, dp(64)).apply {
        topMargin = dp(7)
    }
)
        modeRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; background = surface(false, 24); setPadding(dp(2), dp(2), dp(2), dp(2)) }
        todayButtonView = label("Сегодня", 13f, ink, true).apply {
            gravity = Gravity.CENTER; isFocusable = true
            setOnClickListener { scheduleTabSelected = false; selectedDate = uiNow().toLocalDate(); update() }
        }
        scheduleButtonView = label("Расписание", 13f, muted, true).apply {
            gravity = Gravity.CENTER; isFocusable = true
            setOnClickListener { scheduleTabSelected = true; calendarMonth = YearMonth.from(selectedDate); update() }
        }
        modeRow.addView(todayButtonView, LinearLayout.LayoutParams(0, dp(38), 1f))
        modeRow.addView(scheduleButtonView, LinearLayout.LayoutParams(0, dp(38), 1f))
        headerBox.addView(modeRow, LinearLayout.LayoutParams(-1, dp(42)).apply { topMargin = dp(8); bottomMargin = dp(7) })
        calendarPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; background = surface(); setPadding(dp(8), dp(5), dp(8), dp(7)); visibility = View.GONE
        }
        val months = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val prev = label("‹", 27f).apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 27f)
            gravity = Gravity.CENTER
            contentDescription = "Предыдущий месяц"
            setOnClickListener { shiftCalendarMonth(-1) }
        }
        val next = label("›", 27f).apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 27f)
            gravity = Gravity.CENTER
            contentDescription = "Следующий месяц"
            setOnClickListener { shiftCalendarMonth(1) }
        }
        months.addView(prev, LinearLayout.LayoutParams(dp(44), dp(40))); TouchTargets.expand(prev)
        calendarTitle = label("", 16f, ink, true).apply { gravity = Gravity.CENTER }
        months.addView(calendarTitle, LinearLayout.LayoutParams(0, dp(40), 1f))
        months.addView(next, LinearLayout.LayoutParams(dp(44), dp(40))); TouchTargets.expand(next)
        calendarPanel.addView(months)
        calendarGrid = android.widget.GridLayout(this).apply { columnCount = 7; alignmentMode = android.widget.GridLayout.ALIGN_BOUNDS }
        calendarPanel.addView(calendarGrid, LinearLayout.LayoutParams(-1, -2))
        calendarStatus = label("", 14f, muted).apply {
            gravity = Gravity.CENTER
            setPadding(dp(6), dp(6), dp(6), dp(4))
            visibility = View.GONE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        calendarPanel.addView(calendarStatus, LinearLayout.LayoutParams(-1, -2))
        headerBox.addView(calendarPanel, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
        holidayCard = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    visibility = View.GONE
    setPadding(dp(16), dp(12), dp(16), dp(12))

    background = GradientDrawable().apply {
        cornerRadius = dp(16).toFloat()
        setColor(palette.surface)
        setStroke(dp(1), palette.gold)
    }

    val holidayHeader = LinearLayout(this@MainActivity).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL

    addView(
        ImageView(this@MainActivity).apply {
            setImageResource(R.drawable.ic_holiday_crescent)
            if (!palette.isDark) setColorFilter(palette.gold)
            scaleType = ImageView.ScaleType.FIT_CENTER
        },
        LinearLayout.LayoutParams(dp(22), dp(22)).apply {
            marginEnd = dp(7)
        }
    )

    addView(
        text("Мусульманский праздник", 13f, palette.gold, true)
    )
}
addView(holidayHeader)

    addView(
        text("", 18f, palette.onSurface, true).apply {
            tag = "holiday_title"
        },
        LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(5)
        }
    )

    addView(
        text("", 13f, palette.holidaySecondaryText).apply {
            tag = "holiday_hijri"
        },
        LinearLayout.LayoutParams(-1, -2).apply {
            topMargin = dp(2)
        }
    )

    

        

}
headerBox.addView(
    holidayCard,
    LinearLayout.LayoutParams(-1, -2).apply {
        bottomMargin = dp(7)
    }
)
        countdownCard = android.widget.FrameLayout(this).apply {
            background = surface()
            clipToOutline = true
            outlineProvider = object : android.view.ViewOutlineProvider() {
                override fun getOutline(view: View, outline: android.graphics.Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(18).toFloat())
                }
            }
        }
        ramadanCountdownBackground = RamadanCountdownImageView(this).apply {
            scaleType = ImageView.ScaleType.FIT_CENTER
            visibility = View.GONE
        }
        countdownCard.addView(
            ramadanCountdownBackground,
            android.widget.FrameLayout.LayoutParams(-1, -1)
        )
        progress = CardProgressIndicator(this).apply { importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }
        countdownCard.addView(progress, android.widget.FrameLayout.LayoutParams(-1, -1))
        heroCopy = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER }
        countdownLabel = label("", 13f, muted).apply { gravity = Gravity.CENTER; visibility = View.GONE; maxLines = Int.MAX_VALUE }
        nextName = label("", 18f, ink, true).apply { gravity = Gravity.CENTER; maxLines = Int.MAX_VALUE }
        countdown = label("00:00:00", 48f, mint).apply {
            gravity = Gravity.CENTER; typeface = Typeface.create("sans-serif-light", Typeface.NORMAL); maxLines = 1
            fontFeatureSettings = "tnum"; includeFontPadding = false
            androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 24, 48, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }
        countdownStart = label("", 14f, muted).apply { gravity = Gravity.CENTER; maxLines = Int.MAX_VALUE }
        heroCopy.addView(countdownLabel, LinearLayout.LayoutParams(-1, -2))
        heroCopy.addView(nextName, LinearLayout.LayoutParams(-1, -2))
        val timerHeight = maxOf(dp(60), (58 * resources.displayMetrics.scaledDensity).toInt())
        heroCopy.addView(countdown, LinearLayout.LayoutParams(-1, timerHeight).apply { topMargin = dp(6); bottomMargin = dp(6) })
        heroCopy.addView(countdownStart, LinearLayout.LayoutParams(-1, -2))
        countdownCard.addView(heroCopy, android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.CENTER).apply {
            leftMargin = dp(20); rightMargin = dp(20)
        })
        headerBox.addView(countdownCard, LinearLayout.LayoutParams(-1, dp(174)).apply { bottomMargin = dp(7) })
        scheduleRetry = button("Повторить") { retryScheduleDownload() }.apply {
            tag = "schedule_retry"; visibility = View.GONE
            contentDescription = "Повторить загрузку расписания"
        }
        headerBox.addView(scheduleRetry, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(7) })
        prayerList = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(prayerList, LinearLayout.LayoutParams(-1, -2))
        scroll.bind(root, modeRow, ramadanCard, countdownCard, ramadanCountdownBackground,
            heroCopy, prayerList, placeText, dateText, currentTimeText) { !scheduleTabSelected }
        mainScroll = scroll
        setContentView(scroll)
        ViewCompat.requestApplyInsets(scroll)
    }

    private fun prepareThemedWindow(target: android.view.Window) {
        if (Build.VERSION.SDK_INT >= 29) target.decorView.isForceDarkAllowed = false
        WindowCompat.getInsetsController(target, target.decorView).apply {
            isAppearanceLightStatusBars = !palette.isDark
            isAppearanceLightNavigationBars = !palette.isDark
        }
        // Android 6/7 cannot draw dark navigation icons on a light background.
        if (!palette.isDark && Build.VERSION.SDK_INT < 26) target.navigationBarColor = palette.onBackground
    }

    private fun notifyBeforeLabel(minutes: Int): String = when (minutes) {
        0 -> "Выключено"
        60 -> "За 1 час"
        1 -> "За 1 минуту"
        else -> "За $minutes минут"
    }

    private fun selectedPrayerSummary(prefs: android.content.SharedPreferences): String {
        val count = prayerKeys.count { prefs.getBoolean("notify_$it", true) }
        return when (count) {
            5 -> "Все 5"
            0 -> "Не выбраны"
            else -> "Выбрано: $count"
        }
    }

    private fun screenRow(icon: String, title: String, value: String = "", onClick: () -> Unit): LinearLayout = makeScreenRow(label(icon, 22f, muted).apply { setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 22f); gravity = Gravity.CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, title, value, onClick)
    private fun screenRow(iconRes: Int, title: String, value: String = "", onClick: () -> Unit): LinearLayout = makeScreenRow(ImageView(this).apply { setImageResource(iconRes); if (!palette.isDark) setColorFilter(mint); setPadding(dp(7), dp(7), dp(7), dp(7)) }, title, value, onClick)
    private fun makeScreenRow(icon: View, title: String, value: String, onClick: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL; background = surface(); minimumHeight = dp(64); setPadding(dp(10), dp(5), dp(9), dp(5))
            isFocusable = true; setOnClickListener { onClick() }
            addView(icon, LinearLayout.LayoutParams(dp(34), dp(40)))
            val copy = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL }
            copy.addView(label(title, 15f, ink).apply { maxLines = 2 })
            if (value.isNotBlank()) copy.addView(label(value, 12f, muted).apply { maxLines = 2 })
            addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
            addView(label("›", 25f, muted).apply { setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 25f); gravity = Gravity.CENTER; importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO }, LinearLayout.LayoutParams(dp(22), -1))
        }
    }

    // Notification cards have their own sizing so other settings screens stay unchanged.
    private fun notificationIcon(iconRes: Int): ImageView = ImageView(this).apply {
        setImageResource(iconRes)
        imageTintList = android.content.res.ColorStateList.valueOf(mint)
        scaleType = ImageView.ScaleType.FIT_CENTER
        setPadding(dp(7), dp(7), dp(7), dp(7))
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        tag = "notification_icon"
    }

    private fun notificationRow(iconRes: Int, title: String, value: String, onClick: () -> Unit): LinearLayout =
        LinearLayout(this).apply {
            tag = "notification_card"
            gravity = Gravity.CENTER_VERTICAL
            background = surface()
            // Match the theme selector proportions; wrap content for larger fonts.
            minimumHeight = dp(76)
            setPadding(dp(15), dp(12), dp(15), dp(12))
            isFocusable = true
            setOnClickListener { onClick() }
            addView(notificationIcon(iconRes), LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(10) })
            val copy = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                addView(label(title, 17f, ink).apply { maxLines = Int.MAX_VALUE }, LinearLayout.LayoutParams(-1, -2))
                addView(label(value, 14f, muted).apply { maxLines = Int.MAX_VALUE }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(4) })
            }
            addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
            addView(label("›", 25f, muted).apply {
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 25f)
                gravity = Gravity.CENTER
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }, LinearLayout.LayoutParams(dp(20), dp(40)).apply { marginStart = dp(6) })
        }

    private fun fullScreenPanel(titleText: String, onBack: () -> Unit) =
        fullScreenPanel(titleText, null, onBack)

    private fun fullScreenPanel(
        titleText: String,
        eyebrow: String?,
        onBack: () -> Unit
    ): Pair<android.app.Dialog, LinearLayout> {
        citySettingsSummary = null; cityButtons.clear()
        // Keep one window throughout settings navigation so the home screen is never exposed.
        val dialog = settingsPanel ?: object : android.app.Dialog(this, if (palette.isDark) R.style.AppPanelTheme else R.style.AppPanelThemeLight) {
            override fun cancel() {
                // System Back navigates inside the panel instead of dismissing its window.
                settingsPanelBack()
            }
        }.also { panel ->
            settingsPanel = panel
            panel.setOnDismissListener {
                if (settingsPanel === panel) {
                    settingsPanel = null
                    settingsPanelBack = {}
                    panelRoute = ""
                    activeQiblaLocation?.stop(); activeQiblaLocation = null
                    activeCompass?.stop(); activeCompass = null
                }
            }
        }
        activeQiblaLocation?.stop(); activeQiblaLocation = null
        activeCompass?.stop(); activeCompass = null
        settingsPanelBack = onBack
        val scroll = ScrollView(this).apply { setBackgroundColor(palette.background); isFillViewport = true }
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(10), dp(18), dp(24)) }
        scroll.addView(root, ViewGroup.LayoutParams(-1, -1))
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            root.setPadding(dp(18), bars.top + dp(10), dp(18), bars.bottom + dp(24)); insets
        }
        val bar = android.widget.FrameLayout(this)
        val back = text("‹", 38f, palette.onSurface, false).apply { setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 38f); contentDescription = "Назад"; isFocusable = true; gravity = Gravity.CENTER; setOnClickListener { onBack() } }
        if (eyebrow == null) {
            bar.addView(label(titleText, 20f, ink, true).apply { gravity = Gravity.CENTER; minHeight = dp(58); maxLines = Int.MAX_VALUE; setPadding(dp(46), 0, dp(46), 0) }, android.widget.FrameLayout.LayoutParams(-1, -2, Gravity.CENTER))
        } else {
            val heading = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(48), dp(10), 0, dp(18))
                addView(label(eyebrow, 14f, mint, true))
                addView(label(titleText, 24f, ink, true), LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(6)
                })
            }
            bar.addView(heading, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        bar.addView(back, android.widget.FrameLayout.LayoutParams(dp(48), dp(52), Gravity.START or Gravity.CENTER_VERTICAL))
        root.addView(bar, LinearLayout.LayoutParams(-1, -2))
        dialog.setContentView(scroll)
        dialog.window?.let { prepareThemedWindow(it) }
        ViewCompat.requestApplyInsets(scroll)
        return dialog to root
    }

    private fun restorePanel(savedInstanceState: Bundle?) {
        when (savedInstanceState?.getString("panel_route")) {
            "notifications" -> showNotificationsScreen { showSettingsDialog() }
            "settings" -> showSettingsDialog()
            "qibla" -> showQiblaCompass()
            "theme" -> showThemeSelector()
            "city" -> showCityChoice()
            "lead" -> showNotifyBeforeDialog { showNotificationsScreen { showSettingsDialog() } }
            "prayers" -> showPrayerSelectionDialog { showNotificationsScreen { showSettingsDialog() } }
            "sound" -> showSoundScreen()
            "calibration" -> showCalibration()
            "ramadan_preview" -> showRamadanPreviewSelector()
            "fajr_alarm" -> {
                fajrFromNotifications = savedInstanceState!!.getBoolean("fajr_from_notifications")
                val stored = FajrAlarmSettings.read(this)
                fajrDraft = stored.copy(
                    enabled = savedInstanceState.getBoolean("fajr_enabled", stored.enabled),
                    minutesBefore = savedInstanceState.getInt("fajr_minutes", stored.minutesBefore),
                    sound = FajrSound.entries.getOrElse(savedInstanceState.getInt("fajr_sound", stored.sound.ordinal)) { stored.sound },
                    customSound = savedInstanceState.getString("fajr_custom")?.let(Uri::parse) ?: stored.customSound
                )
                showFajrAlarmScreen()
            }
            "test_diagnostics", "test_data", "test_alarms", "test_geo", "test_ringing" ->
                showTestDiagnostics(savedInstanceState!!.getString("panel_route")!!)
        }
    }

    private fun showNotifyBeforeDialog(onBack: () -> Unit = {}) {
        panelRoute = "lead"
        val prefs = getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
        val current = PrayerReminderTiming.read(prefs)
        var minutes = current.advanceMinutes.takeIf { it > 0 } ?: prefs.getInt("preferred_advance_min", 5)
        val (dialog, root) = fullScreenPanel("Когда напоминать", onBack)
        val choices = RadioGroup(this).apply {
            orientation = RadioGroup.VERTICAL
            background = surface()
        }
        for (interval in listOf(5, 10, 15, 20, 30)) {
            choices.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = notifyBeforeLabel(interval)
                textSize = 16f
                setTextColor(palette.onSurface)
                minimumHeight = dp(48)
                isChecked = interval == minutes
                setOnClickListener { minutes = interval }
            })
        }
        choices.visibility = if (current.advanceMinutes > 0) View.VISIBLE else View.GONE
        var advance = current.advanceMinutes > 0
        var atStart = current.atStart
        root.addView(notificationSwitchRow(R.drawable.ic_schedule, "Напоминать заранее", "notification_advance", advance) {
            advance = it
            choices.visibility = if (it) View.VISIBLE else View.GONE
        })
        root.addView(choices)
        root.addView(notificationSwitchRow(R.drawable.ic_alarm_on, "В момент намаза", "notification_at_start", atStart) {
            atStart = it
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        root.addView(button("Готово") {
            if (!advance && !atStart) {
                Toast.makeText(this, "Выберите хотя бы одно напоминание", Toast.LENGTH_SHORT).show()
            } else {
                prefs.edit().putInt(PrayerReminderTiming.ADVANCE_KEY, if (advance) minutes else 0)
                    .putInt("preferred_advance_min", minutes)
                    .putBoolean(PrayerReminderTiming.AT_START_KEY, atStart).apply()
                schedulePrayerNotifications()
                onBack()
            }
        }, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(20) })
        dialog.show()
    }

    private fun showPrayerSelectionDialog(onBack: () -> Unit = {}) {
        panelRoute = "prayers"
        val prefs = getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
        lateinit var dialog: android.app.Dialog
        val pair = fullScreenPanel("Намазы для уведомлений", onBack)
        dialog = pair.first
        val root = pair.second
        val checked = BooleanArray(prayerKeys.size) { prefs.getBoolean("notify_${prayerKeys[it]}", true) }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply { cornerRadius = dp(16).toFloat(); setColor(palette.surface) }
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        prayerKeys.indices.forEach { i ->
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            row.addView(text(prayerDisplayName(this, prayerRussian[i], prayerTatar[i]), 16f, palette.onSurface, false).apply { gravity = Gravity.CENTER_VERTICAL }, LinearLayout.LayoutParams(0, dp(58), 1f))
            val sw = Switch(this).apply { isChecked = checked[i]; setOnCheckedChangeListener { _, v -> checked[i] = v } }
            row.setOnClickListener { sw.isChecked = !sw.isChecked }
            row.addView(sw, LinearLayout.LayoutParams(dp(58), dp(58)))
            list.addView(row, LinearLayout.LayoutParams(-1, dp(58)))
        }
        root.addView(list, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(16) })
        val save = text("Сохранить", 16f, palette.onSaveAction, true).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply { cornerRadius = dp(24).toFloat(); setColor(palette.primary) }
            setOnClickListener {
                val editor = prefs.edit(); prayerKeys.indices.forEach { editor.putBoolean("notify_${prayerKeys[it]}", checked[it]) }; editor.apply()
                schedulePrayerNotifications()
                onBack()
            }
        }
        root.addView(save, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(24) })
        dialog.show()
    }

    private fun openExactAlarmSettings() {
        if (Build.VERSION.SDK_INT < 31) return
        val intent = Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM).apply { data = Uri.parse("package:$packageName") }
        runCatching { startActivity(intent) }.onFailure {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply { data = Uri.parse("package:$packageName") })
        }
    }

    private fun maybeRequestExactAlarmPermission(force: Boolean = false) {
    if (Build.VERSION.SDK_INT < 31) return
    val prefs = getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
    if (prefs.contains(NOTIFICATIONS_ENABLED_KEY) && !prefs.getBoolean(NOTIFICATIONS_ENABLED_KEY, false)) return
    val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
    if (am.canScheduleExactAlarms()) return
    if (!force && prefs.getBoolean(EXACT_ALARM_PROMPTED_KEY, false)) return
    prefs.edit().putBoolean(EXACT_ALARM_PROMPTED_KEY, true).apply()
    showThemedMessage(
        "Точные уведомления",
        "Чтобы напоминания о намазе приходили точно в выбранное время, разрешите точные будильники в настройках телефона.",
        "Открыть настройки",
        "Позже"
    ) { openExactAlarmSettings() }
}

    private fun scheduleCities(): List<ScheduleCity> =
        CityCatalog.all.filter { it.id in ScheduleRepository.supportedCityIds() }

    private fun availableCitySchedules(): List<ScheduleCity> {
        // Eligibility uses real verified downloaded timetable coverage, not the UI preview clock.
        val today = LocalDate.now(zone).toString()
        return scheduleCities().filter { city -> dataForCity(city.name).any { it.date == today } }
    }

    private fun onScheduleCitySelected(city: ScheduleCity) {
        if (selectedCity != city.name) {
            selectedCity = city.name
            lastPrayerRender = ""; lastCalendarRender = ""; lastAlarmSignature = ""
            val minMonth = calendarMinMonth()
        val maxMonth = calendarMaxMonth()
        calendarMonth = calendarMonth.coerceIn(minMonth, maxMonth)
            update(); schedulePrayerNotifications()
        }
        refreshCitySelectionUi()
    }

    private fun refreshCitySelectionUi() {
        citySettingsSummary?.text = selectedCity
        cityButtons.forEach { button ->
            val checked = button.text.toString() == selectedCity
            button.isChecked = checked
            button.background = surface(checked)
        }
    }

    private fun cityInformationCard(): LinearLayout {
        val row = screenRow(R.drawable.ic_location, "Город", selectedCity) { showCityChoice() }
        row.tag = "city_information"
        citySettingsSummary = ((row.getChildAt(1) as LinearLayout).getChildAt(1) as TextView).apply {
            tag = "city_selection_summary"
            maxLines = Int.MAX_VALUE
            accessibilityLiveRegion = View.ACCESSIBILITY_LIVE_REGION_POLITE
        }
        return row
    }

    private fun showCityChoice() {
        panelRoute = "city"
        val pair = fullScreenPanel("Город") { cityButtons.clear(); showSettingsDialog() }
        val cities = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        cityButtons.clear()
        scheduleCities().forEach { city ->
            val choice = RadioButton(this).apply {
                id = View.generateViewId(); tag = "city_choice_${city.id}"
                text = city.name; textSize = 17f; setTextColor(ink)
                isChecked = selectedCity == city.name
                buttonTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(mint, muted)
                )
                background = surface(isChecked)
                setPadding(dp(15), dp(12), dp(15), dp(12)); minHeight = dp(64)
                setOnClickListener {
                    citySelection.selectManual(city)
                    cityLocation.selectionChanged()
                    onScheduleCitySelected(city)
                }
            }
            cityButtons.add(choice)
            cities.addView(choice, RadioGroup.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }
        pair.second.addView(cities, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        pair.first.show()
    }

    private fun notificationSwitchRow(
        icon: Int, title: String, tagName: String, checked: Boolean, onChange: (Boolean) -> Unit
    ) = LinearLayout(this).apply {
        tag = tagName
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(76)
        setPadding(dp(15), dp(12), dp(15), dp(12))
        background = surface()
        addView(notificationIcon(icon), LinearLayout.LayoutParams(dp(40), dp(40)).apply { marginEnd = dp(10) })
        addView(text(title, 17f, palette.onSurface, true).apply {
            gravity = Gravity.CENTER_VERTICAL
            maxLines = Int.MAX_VALUE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val toggle = Switch(this@MainActivity).apply {
            contentDescription = title
            isChecked = checked
            setOnCheckedChangeListener { _, enabled -> onChange(enabled) }
        }
        addView(toggle, LinearLayout.LayoutParams(dp(60), dp(52)))
        setOnClickListener { toggle.performClick() }
        importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    private fun showNotificationsScreen(onBack: () -> Unit = {}) {
        panelRoute = "notifications"
        val prefs = getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
        val timing = PrayerReminderTiming.read(prefs)
        val (dialog, root) = fullScreenPanel("Уведомления", onBack)
        val master = notificationSwitchRow(R.drawable.ic_notification, "Уведомления", "notification_master",
            prefs.getBoolean(NOTIFICATIONS_ENABLED_KEY, false)) { checked ->
            prefs.edit().putBoolean(NOTIFICATIONS_ENABLED_KEY, checked).apply()
            schedulePrayerNotifications()
            if (checked) {
                if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(this,
                        "android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                    notificationPermissionPending = true
                    requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), 7001)
                } else maybeRequestExactAlarmPermission(true)
            }
        }
        root.addView(master, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        root.addView(text("Приложение будет напоминать о выбранных намазах в указанное вами время.", 14f, palette.notificationText, false).apply { maxLines = Int.MAX_VALUE; setPadding(dp(8), dp(12), dp(8), dp(12)) })
        val timingLabel = listOfNotNull(
            notifyBeforeLabel(timing.advanceMinutes).takeIf { timing.advanceMinutes > 0 },
            "В момент намаза".takeIf { timing.atStart }
        ).joinToString(" · ").ifEmpty { "Выключено" }
        root.addView(notificationRow(R.drawable.ic_schedule, "Когда напоминать", timingLabel) {
            showNotifyBeforeDialog { showNotificationsScreen(onBack) }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        root.addView(notificationRow(R.drawable.ic_checklist, "Намазы для уведомлений", selectedPrayerSummary(prefs)) { showPrayerSelectionDialog { showNotificationsScreen(onBack) } }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        val sound = runCatching { RingtoneManager.getRingtone(this, selectedNotificationSound(this))?.getTitle(this) }.getOrNull() ?: "Системный звук"
        root.addView(notificationRow(R.drawable.ic_music_note, "Звук уведомления", sound) { showSoundScreen() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        if (Build.VERSION.SDK_INT >= 31) {
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            root.addView(notificationRow(R.drawable.ic_alarm_on, "Точные уведомления", if (am.canScheduleExactAlarms()) "Разрешены" else "Нужно разрешить") { maybeRequestExactAlarmPermission(true) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
        val alarm = FajrAlarmSettings.read(this)
        root.addView(notificationRow(R.drawable.ic_alarm_on, "Будильник на Фаджр",
            if (alarm.enabled) FajrAlarm.leadLabel(alarm.minutesBefore) else "Выключен") {
            openFajrAlarm(fromNotifications = true)
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        root.addView(label("Со звуком и вибрацией", 14f, muted).apply { gravity = Gravity.CENTER; background = surface(); maxLines = Int.MAX_VALUE; minimumHeight = dp(56); setPadding(dp(15), dp(12), dp(15), dp(12)) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        dialog.show()
    }

    private fun openFajrFromSystem() {
        intent.action = Intent.ACTION_MAIN
        openFajrAlarm(fromNotifications = false)
    }

    private fun openFajrAlarm(fromNotifications: Boolean) {
        // The Fajr row also gives access to a ringing alarm if Android hid its notification.
        FajrRingingService.active?.let {
            startActivity(it.screenIntent(this))
            return
        }
        fajrDraft = FajrAlarmSettings.read(this)
        fajrFromNotifications = fromNotifications
        showFajrAlarmScreen()
    }

    private fun closeFajrAlarm() {
        fajrDraft = null
        if (fajrFromNotifications) showNotificationsScreen { showSettingsDialog() }
        else {
            settingsPanel?.dismiss()
            panelRoute = ""
        }
    }

    private fun showFajrAlarmScreen() {
        panelRoute = "fajr_alarm"
        val draft = fajrDraft ?: FajrAlarmSettings.read(this)
        fajrDraft = draft
        val (dialog, root) = fullScreenPanel("Будильник на Фаджр", "Намаз Вакытлары", ::closeFajrAlarm)
        val cardText = Color.rgb(209, 237, 224)
        val day = label("", 16f, cardText)
        val next = label("", 58f, Color.WHITE, true).apply { maxLines = 1 }
        val prayer = label("", 14f, cardText).apply { maxLines = Int.MAX_VALUE }
        val timing = label("", 14f, mint, true).apply { gravity = Gravity.END }
        val toggle = Switch(this).apply {
            tag = "fajr_alarm_enable"
            contentDescription = "Включить будильник"
            isChecked = draft.enabled
            thumbTintList = ColorStateList.valueOf(Color.rgb(205, 244, 224))
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(Color.rgb(110, 211, 165), Color.rgb(124, 156, 143))
            )
            setOnCheckedChangeListener { _, enabled -> fajrDraft = fajrDraft?.copy(enabled = enabled) }
        }
        val nextCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(20), dp(20), dp(20))
            background = GradientDrawable().apply {
                cornerRadius = dp(26).toFloat()
                setColor(Color.rgb(20, 81, 64))
            }
            addView(day)
            addView(LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(next, LinearLayout.LayoutParams(0, -2, 1f))
                addView(toggle, LinearLayout.LayoutParams(dp(54), dp(48)))
            }, LinearLayout.LayoutParams(-1, -2).apply {
                topMargin = dp(7)
                bottomMargin = dp(9)
            })
            addView(prayer)
        }
        root.addView(nextCard)
        val clock = DateTimeFormatter.ofPattern("HH:mm")
        val date = DateTimeFormatter.ofPattern("dd.MM")
        fun display(minutes: Int) {
            timing.text = FajrAlarm.leadLabel(minutes).removeSuffix(" до Фаджра")
            val upcoming = FajrAlarm.next(this, minutes)
            val today = LocalDate.now(zone)
            day.text = when (upcoming?.ring?.toLocalDate()) {
                today -> "Сегодня"
                today.plusDays(1) -> "Завтра"
                else -> upcoming?.ring?.format(date) ?: "Ближайший звонок"
            }
            next.text = upcoming?.ring?.format(clock) ?: "—:—"
            prayer.text = upcoming?.prayer?.format(clock)?.let { "Фаджр в $it · МСК" }
                ?: "В расписании пока нет следующего Фаджра"
        }
        display(draft.minutesBefore)

        val timingCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
            background = surface(radius = 22)
            addView(LinearLayout(this@MainActivity).apply {
                gravity = Gravity.CENTER_VERTICAL
                addView(label("Когда звонить", 16f, ink, true), LinearLayout.LayoutParams(0, -2, 1f))
                addView(timing)
            })
            addView(SeekBar(this@MainActivity).apply {
                max = FajrAlarmSettings.MAX_LEAD
                progress = max - draft.minutesBefore
                layoutDirection = View.LAYOUT_DIRECTION_LTR
                contentDescription = "Время звонка"
                ViewCompat.setStateDescription(this, FajrAlarm.leadLabel(draft.minutesBefore))
                setPadding(dp(11), 0, dp(11), 0)
                progressTintList = ColorStateList.valueOf(mint)
                progressBackgroundTintList = ColorStateList.valueOf(palette.outline)
                splitTrack = false
                thumb = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setSize(dp(24), dp(24))
                    setColor(palette.surface)
                    setStroke(dp(2), mint)
                }
                thumbOffset = dp(12)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onStartTrackingTouch(bar: SeekBar) = Unit
                    override fun onStopTrackingTouch(bar: SeekBar) = Unit
                    override fun onProgressChanged(bar: SeekBar, value: Int, fromUser: Boolean) {
                        val minutes = bar.max - value
                        ViewCompat.setStateDescription(bar, FajrAlarm.leadLabel(minutes))
                        fajrDraft = fajrDraft?.copy(minutesBefore = minutes)
                        display(minutes)
                    }
                })
            }, LinearLayout.LayoutParams(-1, dp(48)))
            addView(LinearLayout(this@MainActivity).apply {
                addView(label("За 60 минут", 13f, muted), LinearLayout.LayoutParams(0, -2, 1f))
                addView(label("В момент Фаджра", 13f, muted))
            })
        }
        root.addView(timingCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        val toneCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(10))
            background = surface(radius = 22)
            addView(label("Мелодия будильника", 16f, ink, true))
        }
        fun toneTitle(sound: FajrSound): String = if (sound == FajrSound.CUSTOM) {
            runCatching { RingtoneManager.getRingtone(this, draft.customSound)?.getTitle(this) }
                .getOrNull() ?: sound.title
        } else sound.title
        val toneMenu = label(toneTitle(draft.sound) + "  ▾", 16f, ink).apply {
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(palette.background)
                setStroke(dp(1), palette.outline)
            }
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(48)
            setPadding(dp(12), dp(8), dp(12), dp(8))
            isFocusable = true
            setOnClickListener {
                PopupMenu(this@MainActivity, this).apply {
                    for (sound in FajrSound.entries.filter { it != FajrSound.CUSTOM || draft.customSound != null }) {
                        menu.add(toneTitle(sound)).setOnMenuItemClickListener {
                            fajrDraft = fajrDraft?.copy(sound = sound)
                            text = toneTitle(sound) + "  ▾"
                            true
                        }
                    }
                    show()
                }
            }
        }
        toneCard.addView(toneMenu, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        toneCard.addView(label("Выбрать на телефоне   ›", 16f, mint, true).apply {
            minimumHeight = dp(48)
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(8), dp(10), dp(8))
            isFocusable = true
            setOnClickListener {
                val picker = Intent(RingtoneManager.ACTION_RINGTONE_PICKER)
                    .putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_ALARM)
                    .putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, fajrDraft?.soundUri())
                    .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                    .putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                runCatching { startActivityForResult(picker, FAJR_SOUND_PICKER_REQUEST) }.onFailure {
                    Toast.makeText(this@MainActivity, "На телефоне недоступен выбор звука", Toast.LENGTH_LONG).show()
                }
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6) })
        root.addView(toneCard, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })

        root.addView(label("Попробовать выключить", 16f, mint, true).apply {
            background = surface(selected = true, radius = 16)
            gravity = Gravity.CENTER
            minimumHeight = dp(48)
            isFocusable = true
            setOnClickListener {
                val minutes = (fajrDraft ?: draft).minutesBefore
                val millis = FajrAlarm.next(this@MainActivity, minutes)?.ring?.toInstant()?.toEpochMilli()
                    ?: System.currentTimeMillis()
                FajrRingActivity.preview(this@MainActivity, millis, minutes)
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(14) })
        root.addView(label("Макет экрана звонка без звука", 13f, muted).apply {
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(10))
        })
        if (!FajrAlarm.canSchedule(this)) {
            root.addView(notificationRow(R.drawable.ic_alarm_on, "Разрешить точные будильники",
                "Требуется для звонка по расписанию", ::openExactAlarmSettings))
        }
        if (!NotificationManagerCompat.from(this).areNotificationsEnabled()) {
            root.addView(notificationRow(R.drawable.ic_notification, "Разрешить уведомления Android",
                "Чтобы открыть экран звонка с экрана блокировки") {
                val prefs = getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
                if (Build.VERSION.SDK_INT >= 33 && (!prefs.getBoolean("fajr_asked_notifications", false) ||
                        shouldShowRequestPermissionRationale("android.permission.POST_NOTIFICATIONS"))) {
                    prefs.edit().putBoolean("fajr_asked_notifications", true).apply()
                    requestPermissions(arrayOf("android.permission.POST_NOTIFICATIONS"), FAJR_NOTIFICATION_REQUEST)
                } else if (Build.VERSION.SDK_INT >= 26) {
                    startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
                } else {
                    startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                }
            })
        }
        if (Build.VERSION.SDK_INT >= 34 && !getSystemService(NotificationManager::class.java).canUseFullScreenIntent()) {
            root.addView(notificationRow(R.drawable.ic_alarm_on, "Разрешить полноэкранный звонок",
                "Чтобы будильник показывался поверх экрана блокировки") {
                runCatching { startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    Uri.parse("package:$packageName"))) }
            })
        }
        root.addView(button("Сохранить") {
            val saved = fajrDraft ?: draft
            saved.save(this)
            val app = applicationContext
            alarmExecutor.execute {
                ScheduleRepository.get(app).loadSavedIfNeeded()
                FajrAlarm.rebuild(app)
            }
            lastPrayerRender = ""
            update()
            closeFajrAlarm()
            if (saved.enabled && !FajrAlarm.canSchedule(this)) {
                showThemedMessage("Будильник на Фаджр", "Разрешите точные будильники в настройках телефона.",
                    "Открыть настройки", "Позже", ::openExactAlarmSettings)
            }
        }, LinearLayout.LayoutParams(-1, dp(52)).apply { topMargin = dp(18) })
        dialog.show()
    }

    private fun showSettingsDialog() {
        panelRoute = "settings"
        val prefs = getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
        lateinit var dialog: android.app.Dialog
        fun create(): Pair<android.app.Dialog, LinearLayout> = fullScreenPanel("Настройки") { dialog.dismiss() }
        val pair = create(); dialog = pair.first; val root = pair.second

        root.addView(screenRow(R.drawable.ic_notification, "Уведомления", if (prefs.getBoolean(NOTIFICATIONS_ENABLED_KEY, false)) "Включены" else "Выключены") { showNotificationsScreen { showSettingsDialog() } }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        root.addView(cityInformationCard(), LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        root.addView(screenRow("◐", "Тема приложения", ThemeSettings.read(this).title) {
            showThemeSelector()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        if (TestDiagnosticsUi.available) TestDiagnosticsUi.addSettings(testDiagnosticsHost(), root)
        if (RamadanUiPreview.available) {
            root.addView(screenRow("☪", "Проверка Рамадана", "Только тестовый интерфейс") {
                showRamadanPreviewSelector()
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }

        val languageRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(16), dp(12), dp(12), dp(12)); background = surface()
        }
        val languageLabels = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        languageLabels.addView(label("Названия намазов на татарском", 16f, ink))
        languageLabels.addView(label("Показывать рядом с русскими", 13f, muted).apply { setPadding(0, dp(4), 0, 0) })
        languageRow.addView(languageLabels, LinearLayout.LayoutParams(0, -2, 1f))
        val languageSwitch = Switch(this).apply {
            contentDescription = "Названия намазов на татарском"
            isChecked = prefs.getBoolean(SHOW_TATAR_NAMES_KEY, true)
            setOnCheckedChangeListener { _, checked ->
                prefs.edit().putBoolean(SHOW_TATAR_NAMES_KEY, checked).apply()
                update()
            }
        }
        languageRow.addView(languageSwitch, LinearLayout.LayoutParams(dp(56), dp(52)))
        languageRow.setOnClickListener { languageSwitch.isChecked = !languageSwitch.isChecked }
        root.addView(languageRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })

        root.addView(screenRow("ⓘ", "О приложении", "Версия ${packageManager.getPackageInfo(packageName, 0).versionName}") {
            showAboutDialog()
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        dialog.show()
    }

    private fun testDiagnosticsHost() = TestDiagnosticsHost(this, scheduleRepository, citySelection, cityLocation,
        panel = { title, route, back -> panelRoute = route; fullScreenPanel(title, back) },
        row = { icon, title, detail, click -> screenRow(icon, title, detail, click) },
        isCurrent = { root -> settingsPanel?.window?.decorView?.findViewWithTag<View>(root.tag) === root },
        open = { route -> showTestDiagnostics(route) }, settings = { showSettingsDialog() },
        ramadan = { showRamadanPreviewSelector() })

    private fun showTestDiagnostics(route: String = "test_diagnostics") {
        if (TestDiagnosticsUi.available) TestDiagnosticsUi.show(testDiagnosticsHost(), route)
    }

    private fun showThemeSelector() {
        panelRoute = "theme"
        val pair = fullScreenPanel("Тема приложения") { showSettingsDialog() }
        val current = ThemeSettings.read(this)
        val group = RadioGroup(this).apply { orientation = RadioGroup.VERTICAL }
        ThemeMode.entries.forEach { mode ->
            val copy = android.text.SpannableString("${mode.title}\n${mode.subtitle}").apply {
                val start = mode.title.length + 1
                setSpan(android.text.style.RelativeSizeSpan(0.8f), start, length, 0)
                setSpan(android.text.style.ForegroundColorSpan(muted), start, length, 0)
            }
            group.addView(RadioButton(this).apply {
                id = View.generateViewId()
                text = copy; textSize = 17f; setTextColor(ink)
                contentDescription = "${mode.title}. ${mode.subtitle}"
                isChecked = mode == current
                val iconRes = when (mode) {
                    ThemeMode.SYSTEM -> R.drawable.ic_theme_system
                    ThemeMode.LIGHT -> R.drawable.ic_theme_light
                    ThemeMode.DARK -> R.drawable.ic_theme_dark
                }
                val icon = getDrawable(iconRes)!!.mutate().apply {
                    setTint(if (isChecked) mint else muted)
                    setBounds(0, 0, dp(22), dp(22))
                }
                setCompoundDrawablesRelative(icon, null, null, null)
                compoundDrawablePadding = dp(10)
                buttonTintList = android.content.res.ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()), intArrayOf(mint, muted)
                )
                background = surface(isChecked)
                setPadding(dp(15), dp(12), dp(15), dp(12))
                minHeight = dp(76)
                setOnClickListener {
                    if (mode != current) {
                        ThemeSettings.save(this@MainActivity, mode)
                        recreate()
                    }
                }
            }, RadioGroup.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }
        pair.second.addView(group, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(16) })
        pair.first.show()
    }

    private fun showRamadanPreviewSelector() {
        if (!RamadanUiPreview.available) return
        panelRoute = "ramadan_preview"
        val pair = fullScreenPanel("Проверка Рамадана") { showSettingsDialog() }
        pair.second.addView(label(
            "Искусственные дата и время только для проверки интерфейса. Реальный исламский календарь и уведомления не меняются.",
            14f, muted
        ).apply { maxLines = Int.MAX_VALUE; setPadding(0, dp(16), 0, dp(16)) })
        val current = RamadanUiPreview.selected(this)
        RamadanUiPreview.scenes.forEach { scene ->
            pair.second.addView(RadioButton(this).apply {
                text = scene.title; textSize = 16f; setTextColor(ink)
                isChecked = scene.key == current.key
                background = surface(isChecked); minHeight = dp(64)
                setPadding(dp(15), dp(8), dp(15), dp(8))
                setOnClickListener {
                    RamadanUiPreview.select(this@MainActivity, scene)
                    selectedDate = uiNow().toLocalDate()
                    calendarMonth = YearMonth.from(selectedDate)
                    scheduleTabSelected = false
                    lastCalendarRender = ""; lastPrayerRender = ""
                    settingsPanel?.dismiss()
                    update()
                    mainScroll.scrollTo(0, 0)
                }
            }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(10) })
        }
        pair.first.show()
    }

    private fun uiNow(): LocalDateTime {
        val now = RamadanUiPreview.now(this, LocalDateTime.now(zone))
        return RamadanUiPreview.alignWithSchedule(this, now,
            if (::scheduleRepository.isInitialized) dayFor(now.toLocalDate()) else null)
    }

    override fun onRetainNonConfigurationInstance(): Any = scheduleUpdateChecker

    private fun onScheduleUpdated() {
        // A completed download must update alarms even if the activity has closed.
        val app = applicationContext
        alarmExecutor.execute {
            runCatching { PrayerAlarmScheduler.rebuild(app) }
                .onFailure { android.util.Log.w("ScheduleUpdate", "Alarm refresh failed: ${it.javaClass.simpleName}") }
        }
        handler.post {
            if (!isDestroyed && !isFinishing) {
                lastAlarmSignature = ""; lastCalendarRender = ""; lastPrayerRender = ""
                update()
                if (::cityLocation.isInitialized) cityLocation.schedulesChanged()
            }
        }
    }

    private fun showAboutDialog() {
        aboutDialog?.dismiss()
        val dialog = android.app.Dialog(this)
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(24), dp(24), dp(24), dp(20)); background = surface(false, 24)
        }
        root.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_launcher_source)
            scaleType = ImageView.ScaleType.FIT_CENTER
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }, LinearLayout.LayoutParams(dp(88), dp(88)))
        root.addView(label(getString(R.string.app_name), 24f, ink, true).apply {
            gravity = Gravity.CENTER; maxLines = 2
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
        val version = packageManager.getPackageInfo(packageName, 0).versionName
        root.addView(label("Версия $version", 15f, muted).apply { gravity = Gravity.CENTER },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        root.addView(button("ОК") { dialog.dismiss() },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(24) })
        if (AppUpdateUiPreview.available(this)) {
            root.addView(button("Проверка окна обновления · TEST") {
                dialog.dismiss()
                AppUpdateUiPreview.show(this)
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        }
        val scroll = ScrollView(this).apply { addView(root) }
        dialog.setContentView(scroll)
        dialog.window?.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
        dialog.setOnDismissListener { if (aboutDialog === dialog) aboutDialog = null }
        aboutDialog = dialog
        dialog.show()
        dialog.window?.let { prepareThemedWindow(it) }
        dialog.window?.setLayout(minOf(dp(360), resources.displayMetrics.widthPixels-dp(40)), ViewGroup.LayoutParams.WRAP_CONTENT)
    }

    private fun showQiblaCompass() {
        panelRoute = "qibla"
        val pair = fullScreenPanel("Кибла") { settingsPanel?.dismiss() }
        val root = pair.second
        val locationTitle = label("Ищем местоположение", 18f, mint, true).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(10)); maxLines = 2
        }
        root.addView(locationTitle)
        root.addView(label("Держите телефон плашмя", 14f, muted).apply { gravity = Gravity.CENTER })
        val compass = QiblaCompassView(this)
        activeCompass = compass
        // Begin sensor startup during screen construction, before showing the window.
        compass.start()
        val compassSize = minOf(resources.displayMetrics.widthPixels / resources.displayMetrics.density - 40,
            resources.displayMetrics.heightPixels / resources.displayMetrics.density - 360).coerceAtLeast(210f).toInt()
        root.addView(compass, LinearLayout.LayoutParams(-1, dp(compassSize)).apply { topMargin = dp(18); bottomMargin = dp(14) })
        val hint = label("Получаем координаты телефона", 15f, ink).apply {
            gravity = Gravity.CENTER; background = surface(); maxLines = Int.MAX_VALUE
            // Reserve room for the calibration hint as well as the shorter ready
            // message. Long errors and enlarged accessibility text may still expand.
            minLines = 4
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        root.addView(hint, LinearLayout.LayoutParams(-1, -2))
        val locationAction = button("Обновить местоположение") { activeQiblaLocation?.performAction() }
        root.addView(locationAction, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        var hasLocation = false
        var aligned = false
        var lowAccuracy = true
        var locationDescription = "Получаем координаты телефона"
        fun updateHint() {
            val message = when {
                !compass.hasCompass() -> "На телефоне нет поддерживаемого датчика компаса. Направление недоступно."
                !hasLocation -> locationDescription
                !compass.hasOrientation() -> "Определяем направление…\nДержите телефон плашмя"
                lowAccuracy -> "Держите телефон плашмя, вдали от металла и магнитов.\nПри необходимости выполните калибровку."
                aligned -> "Вы направлены к кибле"
                else -> "Поверните телефон\nСовместите Каабу с меткой сверху"
            }
            if (hint.text.toString() != message) hint.text = message
            hint.setTextColor(if (hasLocation && aligned && !lowAccuracy) mint else ink)
        }
        compass.onDirection = { ready, inaccurate -> aligned = ready; lowAccuracy = inaccurate; updateHint() }
        activeQiblaLocation = QiblaLocationController(this, { fix ->
            hasLocation = fix != null; compass.setLocation(fix); updateHint()
        }, { title, description, actionText ->
            locationTitle.text = title; locationDescription = description; locationAction.text = actionText; updateHint()
        })
        root.addView(button("Калибровка компаса") { showCalibration() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(10) })
        pair.first.show()
        if (compass.hasCompass()) {
            activeQiblaLocation?.start(askOnFirstUse = true)
        } else { locationTitle.text = "Компас недоступен"; locationAction.visibility = View.GONE; updateHint() }
    }

    private fun showCalibration() {
        panelRoute = "calibration"
        val pair = fullScreenPanel("Калибровка компаса") { showQiblaCompass() }
        pair.second.addView(label("∞", 110f, mint).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, dp(170)))
        pair.second.addView(label("1. Отойдите от металла и магнитов.\n\n2. Плавно опишите телефоном восьмёрку несколько раз.\n\n3. Вернитесь к компасу и проверьте направление.", 17f, ink).apply { maxLines = Int.MAX_VALUE; setPadding(dp(16), dp(16), dp(16), dp(16)); background = surface() })
        pair.second.addView(button("Вернуться к кибле") { showQiblaCompass() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(22) })
        pair.first.show()
    }

    private fun showThemedMessage(title: String, message: String, positive: String, negative: String? = null, action: () -> Unit) {
        val builder = android.app.AlertDialog.Builder(this, if (palette.isDark) R.style.AppDialogTheme else R.style.AppDialogThemeLight).setTitle(title).setMessage(message).setPositiveButton(positive) { _, _ -> action() }
        if (negative != null) builder.setNegativeButton(negative, null)
        val dialog = builder.create()
        dialog.setOnShowListener {
            dialog.window?.let { prepareThemedWindow(it) }
            dialog.window?.setBackgroundDrawable(surface(false, 22))
            dialog.findViewById<TextView>(android.R.id.message)?.setTextColor(ink)
            dialog.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setTextColor(mint)
            dialog.getButton(android.app.AlertDialog.BUTTON_NEGATIVE).setTextColor(muted)
        }
        dialog.show()
    }

    private fun createNotificationChannel() {
        ensurePrayerNotificationChannel(this)
    }

    private fun showSoundScreen() {
        panelRoute = "sound"
        val pair = fullScreenPanel("Звук уведомления") { showNotificationsScreen { showSettingsDialog() } }
        val selected = runCatching { RingtoneManager.getRingtone(this, selectedNotificationSound(this))?.getTitle(this) }.getOrNull() ?: "Системный звук"
        pair.second.addView(label("Выбранный звук\n$selected", 18f, ink).apply { gravity = Gravity.CENTER; setPadding(dp(16), dp(24), dp(16), dp(24)); background = surface() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
        pair.second.addView(button("Выбрать звук") { openNotificationSoundPicker() }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(20) })
        pair.second.addView(label("Откроется список звуков вашего телефона.", 14f, muted).apply { setPadding(0, dp(18), 0, 0) })
        pair.first.show()
    }

    private fun openNotificationSoundPicker() {
        val current = selectedNotificationSound(this)
        val intent = Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
            putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_NOTIFICATION)
            putExtra(RingtoneManager.EXTRA_RINGTONE_TITLE, "Выберите звук уведомления")
            putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, current)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
            putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
        }
        runCatching { startActivityForResult(intent, SOUND_PICKER_REQUEST) }.onFailure {
            Toast.makeText(this, "На телефоне недоступен выбор звука", Toast.LENGTH_LONG).show()
        }
    }

    @Deprecated("Deprecated in Android API, retained for broad compatibility")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (resultCode != Activity.RESULT_OK ||
            requestCode !in setOf(SOUND_PICKER_REQUEST, FAJR_SOUND_PICKER_REQUEST)) return
        val picked = if (Build.VERSION.SDK_INT >= 33) {
            data?.getParcelableExtra(RingtoneManager.EXTRA_RINGTONE_PICKED_URI, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            data?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
        }
        if (requestCode == FAJR_SOUND_PICKER_REQUEST) {
            if (picked != null && panelRoute == "fajr_alarm") {
                val draft = fajrDraft ?: FajrAlarmSettings.read(this)
                val standard = picked == RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                if (!standard && ((data?.flags ?: 0) and Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION) != 0) {
                    runCatching { contentResolver.takePersistableUriPermission(picked, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                }
                fajrDraft = draft.copy(sound = if (standard) FajrSound.ALARM else FajrSound.CUSTOM,
                    customSound = picked.takeUnless { standard })
                showFajrAlarmScreen()
            }
            return
        }
        if (picked != null) {
            getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
                .edit().putString(SOUND_URI_KEY, picked.toString()).apply()
            ensurePrayerNotificationChannel(this)
            schedulePrayerNotifications()
            if (panelRoute == "notifications") showNotificationsScreen { showSettingsDialog() }
            Toast.makeText(this, "Звук уведомления сохранён", Toast.LENGTH_SHORT).show()
        }
    }

    private fun schedulePrayerNotifications() {
        val prefs = getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
        val signature = listOf(selectedCity, LocalDate.now(zone), scheduleRepository.revision(), prefs.getBoolean(NOTIFICATIONS_ENABLED_KEY, false), PrayerReminderTiming.read(prefs), prefs.getString(SOUND_URI_KEY, ""), prayerKeys.map { prefs.getBoolean("notify_$it", true) }, if (Build.VERSION.SDK_INT >= 31) (getSystemService(Context.ALARM_SERVICE) as AlarmManager).canScheduleExactAlarms() else true).joinToString("|")
        if (signature == lastAlarmSignature) return
        lastAlarmSignature = signature
        val app = applicationContext
        val cachePending = !scheduleRepository.isLoaded
        alarmExecutor.execute {
            if (cachePending) {
                scheduleRepository.loadSavedIfNeeded()
                handler.post { if (!isDestroyed) { update(); cityLocation.schedulesChanged() } }
            }
            runCatching { PrayerAlarmScheduler.rebuild(app) }.onFailure {
            handler.post { lastAlarmSignature = ""; if (!isDestroyed) Toast.makeText(this, "Не удалось настроить уведомления. Проверьте разрешения.", Toast.LENGTH_LONG).show() }
        } }
    }

    private fun currentData(): List<PrayerDay> = dataForCity(selectedCity)

    private fun selectedCityId() = if (selectedCity == "Москва") "moscow" else "safadzhay"
    private fun dataForCity(city: String): List<PrayerDay> =
        scheduleRepository.days(if (city == "Москва") "moscow" else "safadzhay")
    private fun calendarMinMonth(): YearMonth {
        val startOfYear = YearMonth.of(uiNow().year, 1)
        val firstPublished = currentData().firstOrNull()?.let { YearMonth.from(LocalDate.parse(it.date)) }
        return minOf(startOfYear, firstPublished ?: startOfYear).minusMonths(1)
    }

    private fun calendarMaxMonth(): YearMonth {
        val endOfYear = YearMonth.of(uiNow().year, 12)
        val lastPublished = currentData().lastOrNull()?.let { YearMonth.from(LocalDate.parse(it.date)) }
        return maxOf(endOfYear, lastPublished ?: endOfYear).plusMonths(1)
    }

    private fun shiftCalendarMonth(delta: Long) {
        val target = calendarMonth.plusMonths(delta)
        if (target in calendarMinMonth()..calendarMaxMonth()) selectCalendarDate(target.atDay(1))
    }

    private fun selectCalendarDate(date: LocalDate) {
        selectedDate = date
        calendarMonth = YearMonth.from(date)
        scheduleTabSelected = true
        update()
    }

    private fun formatRussianDate(date: LocalDate): String {
        val months = listOf(
            "Января", "Февраля", "Марта", "Апреля", "Мая", "Июня",
            "Июля", "Августа", "Сентября", "Октября", "Ноября", "Декабря"
        )
        return "${date.dayOfMonth} ${months[date.monthValue - 1]} ${date.year}"
    }

    private fun dayFor(date: LocalDate): PrayerDay? = scheduleRepository.day(selectedCityId(), date)

    private fun renderInlineCalendar() {
        val minMonth = calendarMinMonth()
        val maxMonth = calendarMaxMonth()
        calendarMonth = calendarMonth.coerceIn(minMonth, maxMonth)
        if (!::calendarGrid.isInitialized) return
        val renderKey = "$calendarMonth|$selectedDate|${uiNow().toLocalDate()}"
        if (lastCalendarRender == renderKey) return
        lastCalendarRender = renderKey

        val monthNames = listOf(
            "Январь", "Февраль", "Март", "Апрель", "Май", "Июнь",
            "Июль", "Август", "Сентябрь", "Октябрь", "Ноябрь", "Декабрь"
        )
        calendarTitle.text = "${monthNames[calendarMonth.monthValue - 1]} ${calendarMonth.year}"
        calendarGrid.removeAllViews()

        val weekdays = listOf("ПН", "ВТ", "СР", "ЧТ", "ПТ", "СБ", "ВС")
        weekdays.forEach { name ->
            val dayName = text(name, 11f, palette.calendarWeekday, true).apply {
                gravity = Gravity.CENTER
                setIncludeFontPadding(false)
            }
            val lp = android.widget.GridLayout.LayoutParams().apply {
                width = 0
                height = dp(24)
                columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)
            }
            calendarGrid.addView(dayName, lp)
        }

        val first = calendarMonth.atDay(1)
        val leading = first.dayOfWeek.value - 1
        val startDate = first.minusDays(leading.toLong())
        val today = uiNow().toLocalDate()
        val selected = selectedDate ?: today

        val cells = ((leading + calendarMonth.lengthOfMonth() + 6) / 7) * 7
        for (i in 0 until cells) {
            val d = startDate.plusDays(i.toLong())
            val dayMonth = YearMonth.from(d)
            val inMonth = dayMonth == calendarMonth
            val canSelect = dayMonth in minMonth..maxMonth
            val isSelected = d == selected
            val isToday = d == today
            val hasEvent = eventsFor(d).isNotEmpty()
            val isFriday = d.dayOfWeek == java.time.DayOfWeek.FRIDAY
            val hasHoliday = HolidayCalendar.holidayFor(d) != null

            val cell = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                isClickable = canSelect
                isFocusable = isClickable
                contentDescription = formatRussianDate(d) + eventsFor(d).joinToString("; ", prefix = if (hasEvent) "; " else "")
                this.isSelected = isSelected
                if (canSelect) setOnClickListener { selectCalendarDate(d) }
            }

            val dayNumber = text(
                d.dayOfMonth.toString(),
                15f,
                if (isSelected && !hasHoliday) palette.onPrimary else if (!inMonth) palette.calendarOutsideMonth else palette.onSurface,
                isSelected
            ).apply {
                gravity = Gravity.CENTER
                setIncludeFontPadding(false)
                if (isSelected || (hasHoliday && inMonth)) {
    background = GradientDrawable().apply {
        shape = GradientDrawable.OVAL

       if (isSelected && !hasHoliday) {
    setColor(palette.tabSelected)
} else {
    setColor(Color.TRANSPARENT)
}

        
    }
}
            }
            dayNumber.maxLines = 1
            val numberHeight = maxOf(dp(27), kotlin.math.ceil(dayNumber.paint.fontSpacing).toInt())
            val numberWidth = maxOf(dp(29), kotlin.math.ceil(dayNumber.paint.measureText("31")).toInt() + dp(4))
            val dayContent = LinearLayout(this).apply {
    orientation = LinearLayout.VERTICAL
    gravity = Gravity.CENTER

    if (hasHoliday && inMonth) {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.TRANSPARENT)
            setStroke(dp(1), palette.holidayOutline)
        }
    }
}

dayContent.addView(
    dayNumber,
    LinearLayout.LayoutParams(numberWidth, numberHeight)
)



            val marker = ImageView(this).apply {
    if (hasHoliday && inMonth) {
        setImageResource(R.drawable.ic_holiday_crescent)
            if (!palette.isDark) setColorFilter(palette.gold)
        visibility = View.VISIBLE
    } else {
        visibility = View.INVISIBLE
    }

    scaleType = ImageView.ScaleType.FIT_CENTER
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
}

if (hasHoliday && inMonth) {
    dayContent.addView(
        marker,
        LinearLayout.LayoutParams(dp(15), dp(15)).apply {
            topMargin = -dp(7)
        }
    )
}
cell.addView(
    dayContent,
    if (hasHoliday && inMonth) {
        LinearLayout.LayoutParams(dp(38), dp(38))
    } else {
        LinearLayout.LayoutParams(numberWidth, numberHeight)
    }
)

val fridayDot = TextView(this).apply {
    gravity = Gravity.CENTER
    text = if (isFriday && inMonth) "•" else ""
    textSize = 12f
    setTextColor(
        if (isToday) palette.fridayToday
        else palette.friday
    )
    setIncludeFontPadding(false)
}

cell.addView(
    fridayDot,
    LinearLayout.LayoutParams(dp(34), dp(8))
)
            val lp = android.widget.GridLayout.LayoutParams().apply {
                width = 0
                height = maxOf(dp(48), numberHeight + dp(17))
                columnSpec = android.widget.GridLayout.spec(android.widget.GridLayout.UNDEFINED, 1f)
            }
            calendarGrid.addView(cell, lp)
        }
    }

    private fun updateHolidayCard(date: LocalDate) {
    val holiday = HolidayCalendar.holidayFor(date)

    if (holiday == null) {
        holidayCard.visibility = View.GONE
        return
    }

    val titleView = holidayCard.findViewWithTag<TextView>("holiday_title")
    val hijriView = holidayCard.findViewWithTag<TextView>("holiday_hijri")

    titleView.text = holiday.title
    hijriView.text = if (holiday.hijriDate.isNotBlank()) {
        holiday.hijriDate
    } else {
        hijriText(date)
    }

   holidayCard.visibility = View.VISIBLE
    }

    private fun openDatePicker() {
        val minDate = calendarMinMonth().atDay(1)
        val maxDate = calendarMaxMonth().atEndOfMonth()
        val initial = selectedDate?.coerceIn(minDate, maxDate) ?: LocalDate.now(zone).coerceIn(minDate, maxDate)
        val dialog = DatePickerDialog(this, if (palette.isDark) R.style.AppDialogTheme else R.style.AppDialogThemeLight, { _, year, month, dayOfMonth ->
            selectCalendarDate(LocalDate.of(year, month + 1, dayOfMonth))
        }, initial.year, initial.monthValue - 1, initial.dayOfMonth)
        dialog.datePicker.minDate = minDate.atStartOfDay(zone).toInstant().toEpochMilli()
        dialog.datePicker.maxDate = maxDate.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli() - 1L
        dialog.show()
        dialog.window?.let { prepareThemedWindow(it) }
    }

    private fun getPrayers(day: PrayerDay): List<Prayer> = listOf(
        Prayer(names[0].first, names[0].second, day.fajr),
        Prayer(names[1].first, names[1].second, day.zuhr),
        Prayer(names[2].first, names[2].second, day.asr),
        Prayer(names[3].first, names[3].second, day.maghrib),
        Prayer(names[4].first, names[4].second, day.isha)
    )

    private fun dateTime(date: LocalDate, time: String): LocalDateTime {
        val p = time.split(":")
        return date.atTime(p[0].toInt(), p[1].toInt())
    }

    private fun retryScheduleDownload() {
        scheduleProgressRequested = true
        scheduleUpdateChecker.allowRetry()
        startScheduleUpdateCheck(forceCalendars = true)
    }

    private fun update() {
        val now = uiNow().withNano(0)
        val todayDate = now.toLocalDate()
        countdown.visibility = View.VISIBLE
        countdownStart.visibility = View.VISIBLE

        val ramadanDate = if (scheduleTabSelected) selectedDate ?: todayDate else todayDate
        val publishedHijri = hijriRepository.day(ramadanDate)
        val ramadanDay = RamadanUiPreview.ramadanDay(this, ramadanDate) ?: if (publishedHijri != null) {
            publishedHijri.day.takeIf { publishedHijri.month == 9 }
        } else {
            HolidayCalendar.ramadanDay(ramadanDate)
        }
        val ramadanDayText = ramadanCard.findViewWithTag<TextView>("ramadan_day")
        if (ramadanDay != null) {
            ramadanCard.visibility = View.VISIBLE
            ramadanDayText.text = "Сегодня $ramadanDay-й день поста"
        } else {
            ramadanCard.visibility = View.GONE
            ramadanDayText.text = ""
        }
        
        
        if (!scheduleTabSelected) selectedDate = todayDate
        if (selectedDate == null) selectedDate = todayDate
        val realToday = LocalDate.now(zone)
        if (lastDay != realToday) {
            val previousDay = lastDay
            lastDay = realToday; schedulePrayerNotifications()
            if (previousDay != null) {
                if (!scheduleTabSelected && previousDay.year != realToday.year) {
                    calendarMonth = YearMonth.from(todayDate); lastCalendarRender = ""
                }
                scheduleUpdateChecker.allowRetry(); startScheduleUpdateCheck()
            }
        }
        val selected = selectedDate!!
        updateHolidayCard(selected)
        if (selected != todayDate && !scheduleTabSelected) scheduleTabSelected = true
        updateTabStyles()
        placeText.text = selectedCity
        dateText.text = "${formatRussianDate(selected)}\n${hijriText(selected)}"
        dateText.contentDescription = "${dateText.text}. Открыть календарь"
        currentTimeText.text = "Сейчас " +
            now.format(DateTimeFormatter.ofPattern("HH:mm"))
        updateTodayEventBanner(if (scheduleTabSelected) selected else todayDate)
        if (scheduleTabSelected) {
            countdownCard.visibility = View.GONE
            calendarPanel.visibility = View.VISIBLE
            renderInlineCalendar()
        } else {
            calendarPanel.visibility = View.GONE
            countdownCard.visibility = View.VISIBLE
        }

        val selectedDay = dayFor(selected)
        val showCalendarStatus = scheduleTabSelected && selectedDay == null
        if (showCalendarStatus) {
            val message = if (scheduleRepository.isLoaded) {
                "Расписание на ${formatRussianDate(selected)} ещё не загружено"
            } else {
                "Читаем сохранённое расписание…"
            }
            if (calendarStatus.text != message) calendarStatus.text = message
        }
        calendarStatus.visibility = if (showCalendarStatus) View.VISIBLE else View.GONE
        prayerList.visibility = if (showCalendarStatus) View.GONE else View.VISIBLE
        scheduleRetry.visibility = if (selectedDay == null && scheduleRepository.isLoaded) View.VISIBLE else View.GONE
        if (selectedDay == null) {
            ramadanCountdownBackground.visibility = View.GONE
            nextName.text = "Расписание пока недоступно"
            countdownLabel.visibility = View.VISIBLE
            countdown.text = "—"
            countdownLabel.text = if (!scheduleRepository.isLoaded) "Читаем сохранённое расписание…"
                else if (!scheduleRepository.hasDownloads())
                "Подключитесь к интернету, чтобы загрузить расписание. Нажмите здесь, чтобы повторить."
                else "Для этой даты расписание ещё не опубликовано или не загружено. Нажмите здесь, чтобы проверить."
            countdownLabel.isClickable = true
            countdownLabel.contentDescription = countdownLabel.text
            countdownLabel.setOnClickListener { retryScheduleDownload() }
            progress.progress = 0f
            countdownStart.text = ""

            val unavailablePrayers = listOf(
                Prayer("Фаджр", "Иртәнге намаз", "— —"),
                Prayer("Зухр", "Өйлә намазы", "— —"),
                Prayer("Аср", "Икенде намазы", "— —"),
                Prayer("Магриб", "Ахшам намазы", "— —"),
                Prayer("Иша", "Ястү намазы", "— —")
            )

            renderPrayers(
                unavailablePrayers,
                -1,
                now,
                selected,
                false
            )
            return
        }

        countdownLabel.isClickable = false
        countdownLabel.setOnClickListener(null)
        val prayers = getPrayers(selectedDay)
        if (selected != todayDate) {
            nextName.text = "Расписание"
            countdownLabel.visibility = View.VISIBLE
            countdown.text = "—"
            countdownLabel.text = "Намазы на ${formatRussianDate(selected)}"
            progress.progress = 0f
            renderPrayers(prayers, -1, now, selected, false)
            return
        }

        data class PrayerEvent(val prayer: Prayer, val time: LocalDateTime)

        val eventsToday = mutableListOf<PrayerEvent>()
        val basePrayers = getPrayers(selectedDay)
        basePrayers.forEach { p -> eventsToday += PrayerEvent(p, dateTime(todayDate, p.time)) }

        eventsToday.sortBy { it.time }
        val nextEvent = eventsToday.firstOrNull { it.time.isAfter(now) }
        val previousEvent = eventsToday.lastOrNull { !it.time.isAfter(now) }
        val iftarJustStarted =
            ramadanDay != null &&
            previousEvent?.prayer?.name == "Магриб" &&
            Duration.between(previousEvent.time, now).toMinutes() < 10
        ramadanCountdownBackground.scaleType = if (iftarJustStarted)
            ImageView.ScaleType.CENTER_CROP else ImageView.ScaleType.FIT_CENTER

        if (nextEvent != null) {
            val previousTime = previousEvent?.time
                ?: dayFor(todayDate.minusDays(1))?.let {
                    dateTime(todayDate.minusDays(1), it.isha)
                }
                ?: todayDate.atStartOfDay()

            val total = Duration.between(previousTime, nextEvent.time).seconds.coerceAtLeast(1)
            val left = Duration.between(now, nextEvent.time).seconds.coerceAtLeast(0)

            progress.progress =
                (1.0 - left.toDouble() / total.toDouble())
                    .coerceIn(0.0, 1.0)
                    .toFloat()

            countdown.text = String.format(
                "%02d:%02d:%02d",
                left / 3600,
                (left % 3600) / 60,
                left % 60
            )
            progress.goldMode = false
            if (iftarJustStarted) {
                progress.goldMode = true
               
                    
                ramadanCountdownBackground.setImageResource(R.drawable.ramadan_iftar_started)
                ramadanCountdownBackground.visibility = View.VISIBLE
                nextName.setTextColor(palette.onRamadanImage)
                nextName.setShadowLayer(4f, 0f, 2f, Color.BLACK)
                nextName.text = "Время ифтара наступило"
                countdownLabel.visibility = View.GONE
                countdown.text = ""
                countdownStart.text = ""
                progress.progress = 1f
            } else if (ramadanDay != null && nextEvent.prayer.name == "Фаджр") {
                ramadanCountdownBackground.setImageResource(R.drawable.ramadan_suhoor)
                ramadanCountdownBackground.visibility = View.VISIBLE
                countdown.setTextColor(palette.onRamadanImage)
                countdown.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 43f)

                nextName.setTextColor(palette.onRamadanImage)
                nextName.setShadowLayer(4f, 0f, 2f, Color.BLACK)
                nextName.text = "До окончания сухура"
                countdownLabel.visibility = View.GONE

                countdownStart.setTextColor(palette.onRamadanImage)
                countdownStart.setShadowLayer(3f, 0f, 1f, Color.BLACK)
                countdownStart.text =
                    "Сухур заканчивается с началом Фаджра · ${nextEvent.prayer.time}"
             
            } else if (ramadanDay != null && nextEvent.prayer.name == "Магриб") {
                ramadanCountdownBackground.setImageResource(R.drawable.ramadan_iftar)
                ramadanCountdownBackground.visibility = View.VISIBLE
                countdown.setTextColor(palette.onRamadanImage)
                countdown.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 43f)
                
                nextName.setTextColor(palette.onRamadanImage)
                nextName.setShadowLayer(4f, 0f, 2f, Color.BLACK)
                nextName.text = "До ифтара"
                countdownLabel.visibility = View.GONE
                
                countdownStart.setTextColor(palette.onRamadanImage)
                countdownStart.setShadowLayer(3f, 0f, 1f, Color.BLACK)
                countdownStart.text =
                    "Ифтар с наступлением Магриба · ${nextEvent.prayer.time}"
            } else {
                ramadanCountdownBackground.visibility = View.GONE

                countdown.setTextColor(mint)
                countdown.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 48f)

                nextName.setTextColor(ink)
                nextName.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)

                countdownStart.setTextColor(ink)
                countdownStart.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                nextName.text =
                    prayerDisplayName(
                        this,
                        nextEvent.prayer.name,
                        nextEvent.prayer.tatar
                    )
                countdownLabel.visibility = View.GONE
                countdownStart.text =
                    "До начала намаза · ${nextEvent.prayer.time}"
            }
        } else {

            ramadanCountdownBackground.visibility = View.GONE

            countdown.setTextColor(mint)
            countdown.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 48f)

            nextName.setTextColor(ink)
            nextName.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            countdownStart.setTextColor(ink)
            countdownStart.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            val tomorrow = todayDate.plusDays(1)
            val tomorrowDay = dayFor(tomorrow)

            if (tomorrowDay != null) {
                val nextFajr = dateTime(tomorrow, tomorrowDay.fajr)
                val previousTime = eventsToday.lastOrNull()?.time ?: now
                val total =
                    Duration.between(previousTime, nextFajr).seconds.coerceAtLeast(1)
                val left =
                    Duration.between(now, nextFajr).seconds.coerceAtLeast(0)

                progress.progress =
                    (1.0 - left.toDouble() / total.toDouble())
                        .coerceIn(0.0, 1.0)
                        .toFloat()

                countdown.text = String.format(
                    "%02d:%02d:%02d",
                    left / 3600,
                    (left % 3600) / 60,
                    left % 60
                )

                nextName.text =
                    prayerDisplayName(this, "Фаджр", "Иртәнге намаз")
                countdownLabel.visibility = View.GONE
                countdownStart.text = "Завтра · ${tomorrowDay.fajr}"
            } else {
                nextName.text = "Расписание"
                countdownLabel.visibility = View.VISIBLE
                countdown.text = "—"
                countdownLabel.text = "Период расписания завершён"
                countdownStart.text = ""
                progress.progress = 0f
            }
        }
        val nextIndex = if (iftarJustStarted) {
            prayers.indexOfFirst { it.name == "Магриб" }
        } else {
            prayers.indexOfFirst {
                it.name == nextEvent?.prayer?.name &&
                    it.time == nextEvent?.prayer?.time
            }
        }
        renderPrayers(prayers, nextIndex, now, todayDate, iftarJustStarted)
    }

    private fun hijriFor(date: LocalDate): HijriDate? {
        hijriRepository.day(date)?.let { return it }
        if (date < LocalDate.of(2026, 8, 1) || date > LocalDate.of(2026, 12, 31)) {
            return runCatching { java.time.chrono.HijrahDate.from(date).let { HijriDate(it.get(java.time.temporal.ChronoField.DAY_OF_MONTH), it.get(java.time.temporal.ChronoField.MONTH_OF_YEAR), it.get(java.time.temporal.ChronoField.YEAR)) } }.getOrNull()
        }
        val anchor = hijriAnchors.lastOrNull { !date.isBefore(it.first) } ?: return null
        var month = anchor.second
        var day = anchor.third + java.time.temporal.ChronoUnit.DAYS.between(anchor.first, date).toInt()
        var year = 1448
        while (day > 30) {
            day -= if (month % 2 == 0) 29 else 30
            month++
            if (month > 12) { month = 1; year++ }
        }
        return HijriDate(day, month, year)
    }

    private fun eventsFor(date: LocalDate): List<String> = HolidayCalendar.labels(date)

    private fun hijriText(date: LocalDate): String {
        val h = hijriFor(date) ?: return "Дата по Хиджре: —"
        return "${h.day} ${hijriMonthNames[h.month - 1]} ${h.year} г. х."
    }

    private fun updateTodayEventBanner(today: LocalDate) {
        val now = uiNow()
        val asr = dayFor(today)?.asr?.let { runCatching { java.time.LocalTime.parse(it) }.getOrNull() }
        val items = HolidayCalendar.bannerLabels(today, now, asr)
        if (items.isEmpty()) { eventBanner.text = ""; eventBanner.visibility = View.GONE; return }
        eventBanner.visibility = View.VISIBLE
        val prefix = if (today == now.toLocalDate()) "Сегодня: " else ""
        eventBanner.text = items.joinToString("\n") { prefix + it }
    }

    private fun renderPrayers(prayers: List<Prayer>, nextIndex: Int, now: LocalDateTime, displayDate: LocalDate, iftarJustStarted: Boolean) {
        val showTatar = showTatarNames(this)        
        val renderKey = "$selectedCity|$displayDate|$nextIndex|$iftarJustStarted|${now.toLocalDate()}|${now.hour}:${now.minute}|$showTatar|${prayers.joinToString()}"
        if (lastPrayerRender == renderKey) return
        lastPrayerRender = renderKey
        prayerList.removeAllViews()
        for ((index, p) in prayers.withIndex()) {
            val hasTime = p.time.matches(Regex("\\d{1,2}:\\d{2}"))
            val eventDateTime = if (hasTime) dateTime(displayDate, p.time) else null
            val isNext = hasTime && index == nextIndex
            val isIftar = isNext && iftarJustStarted && p.name == "Магриб"
            val passed = hasTime && eventDateTime != null && eventDateTime.isBefore(now) && !isNext
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(8), dp(12), dp(8))
                minimumHeight = dp(66)
                background = if (isIftar) iftarPrayerBackground() else cardBackground(isNext, passed)
                alpha = if (palette.isDark && passed && displayDate == now.toLocalDate()) 0.70f else 1f
            }

            val hasAlarm = p.name == "Фаджр" && !scheduleTabSelected
            val icon = if (hasAlarm) {
                val enabled = FajrAlarmSettings.read(this).enabled
                val open = { openFajrAlarm(fromNotifications = false) }
                row.setOnClickListener { open() }
                ImageView(this).apply {
                    setImageResource(R.drawable.ic_alarm_on)
                    setPadding(dp(6), dp(6), dp(6), dp(6))
                    imageTintList = android.content.res.ColorStateList.valueOf(if (enabled) mint else muted)
                    contentDescription = if (enabled) "Будильник на Фаджр включён" else "Будильник на Фаджр выключен"
                    isFocusable = true
                    setOnClickListener { open() }
                }
            } else {
                PrayerIconView(this, p.name, if (isIftar) palette.ramadanAccent else if (isNext) mint else muted)
            }
            icon.tag = "prayer_row_icon"
            val iconLayout = LinearLayout.LayoutParams(dp(34), dp(42))
            if (!hasAlarm) {
                iconLayout.marginEnd = dp(8)
                row.addView(icon, iconLayout)
            }

            val nameBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
            }
            val ru = text(p.name, 18f, ink, true).apply {
                gravity = Gravity.START
                setIncludeFontPadding(false)
                maxLines = 2
            }
            val tt = text("(${p.tatar})", 13f, palette.tatarText, false).apply {
                visibility = if (showTatar) View.VISIBLE else View.GONE
                gravity = Gravity.START
                setIncludeFontPadding(false)
                maxLines = Int.MAX_VALUE
            }
            nameBox.addView(ru, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            nameBox.addView(tt, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(3) })
            val time = text(p.time, 25f, if (isIftar) palette.ramadanAccent else if (isNext) palette.activeTime else palette.onSurface, true).apply {
                gravity = Gravity.CENTER
                typeface = Typeface.create("monospace", Typeface.BOLD)
                setIncludeFontPadding(false)
                maxLines = 1
                minWidth = dp(84)
            }
            row.addView(nameBox, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            val timeLp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            timeLp.marginStart = dp(8)
            row.addView(time, timeLp)
            if (hasAlarm) {
                iconLayout.marginStart = dp(8)
                row.addView(icon, iconLayout)
            }
            val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            lp.bottomMargin = dp(6)
            prayerList.addView(row, lp)
        }
    }

    override fun onNewIntent(newIntent: Intent) {
        super.onNewIntent(newIntent)
        setIntent(newIntent)
        if (newIntent.action == OPEN_FAJR_SETTINGS) {
            openFajrFromSystem()
            return
        }
        if (newIntent.action == OPEN_PRAYER_ACTION) {
            aboutDialog?.dismiss()
            settingsPanel?.dismiss()
            panelRoute = ""
            scheduleTabSelected = false
            selectedDate = LocalDate.now(zone)
            calendarMonth = YearMonth.from(selectedDate)
            update()
            mainScroll.scrollTo(0, 0)
            newIntent.action = Intent.ACTION_MAIN
        }
    }

    override fun onResume() {
    super.onResume()
    handler.removeCallbacks(ticker); handler.post(ticker)
    scheduleUpdateChecker.allowRetryIfDue()
    if (!notificationPermissionPending) startScheduleUpdateCheck()
    appUpdateController?.resume()

    if (::placeText.isInitialized) {
        schedulePrayerNotifications()
        update()

        if (panelRoute == "notifications") {
            showNotificationsScreen { showSettingsDialog() }
        } else if (panelRoute == "fajr_alarm") {
            showFajrAlarmScreen()
        }
    }

    if (::cityLocation.isInitialized) cityLocation.resume(allowPermissionRequest = !notificationPermissionPending)

    activeCompass?.start()

    if (activeCompass?.hasCompass() == true) {
        activeQiblaLocation?.start()
    }
}

override fun onRequestPermissionsResult(
    requestCode: Int,
    permissions: Array<out String>,
    grantResults: IntArray
) {
    super.onRequestPermissionsResult(requestCode, permissions, grantResults)

    if (requestCode == 7001) {
        notificationPermissionPending = false
        val granted =
            grantResults.firstOrNull() == android.content.pm.PackageManager.PERMISSION_GRANTED

        getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(NOTIFICATIONS_ENABLED_KEY, granted)
            .apply()

        schedulePrayerNotifications()

        if (granted) {
            maybeRequestExactAlarmPermission()
        }

        if (panelRoute == "notifications") {
    showNotificationsScreen { showSettingsDialog() }
}

startScheduleUpdateCheck()
        if (::cityLocation.isInitialized) cityLocation.permissionRequestsAvailable()
    }

    if (requestCode == CityLocationController.REQUEST_CODE && ::cityLocation.isInitialized) {
        cityLocation.permissionResult()
    }

    if (requestCode == QiblaLocationController.REQUEST_CODE) {
        activeQiblaLocation?.start()
    }
}

        


    override fun onSaveInstanceState(outState: Bundle) {
        appUpdateController?.saveState(outState)
        TestGeoTrace.save(citySelection.session, outState)
        outState.putString("city_session_process", CitySelectionSession.processToken)
        outState.putBoolean("city_session_manual_override", citySelection.session.manualOverride)
        outState.putBoolean("city_session_startup_checked", citySelection.session.startupChecked)
        outState.putLong("city_session_latest_fix_nanos", citySelection.session.latestFixNanos)
        outState.putString("selected_date", selectedDate?.toString())
        fajrDraft?.let {
            outState.putBoolean("fajr_from_notifications", fajrFromNotifications)
            outState.putBoolean("fajr_enabled", it.enabled)
            outState.putInt("fajr_minutes", it.minutesBefore)
            outState.putInt("fajr_sound", it.sound.ordinal)
            outState.putString("fajr_custom", it.customSound?.toString())
        }
        outState.putBoolean("schedule_tab", scheduleTabSelected)
        outState.putString("calendar_month", calendarMonth.toString())
        outState.putBoolean("show_about", aboutDialog?.isShowing == true)
        outState.putString("panel_route", panelRoute)
        outState.putBoolean("notification_permission_pending", notificationPermissionPending)
        super.onSaveInstanceState(outState)
    }
    override fun onPause() { handler.removeCallbacks(ticker); appUpdateController?.pause(); if (::cityLocation.isInitialized) cityLocation.pause(); activeQiblaLocation?.stop(); activeCompass?.stop(); super.onPause() }
    override fun onDestroy() {
        scheduleUpdateChecker.detach()
        appUpdateController?.close()
        appUpdateSuccessBanner?.close()
        if (::cityLocation.isInitialized) cityLocation.pause()
        handler.removeCallbacksAndMessages(null)
        activeQiblaLocation?.stop()
        activeCompass?.stop()
        aboutDialog?.dismiss()
        settingsPanel?.dismiss()
        scheduleUpdateDialog?.dismiss()
        scheduleUpdateDialog = null
        scheduleUpdateBar = null
        scheduleUpdatePercent = null
        scheduleUpdateStatus = null
        super.onDestroy()
    }
}

class PrayerNotificationReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pending = goAsync()
        PrayerAlarmScheduler.worker.execute {
            try { deliver(context.applicationContext, intent) }
            catch (error: Exception) { android.util.Log.w("PrayerReminder", "Delivery rejected: ${error.javaClass.simpleName}") }
            finally { runCatching { PrayerAlarmScheduler.rebuild(context.applicationContext) }; pending?.finish() }
        }
    }
    private fun deliver(context: Context, intent: Intent) {
        val key = intent.getStringExtra("key") ?: return
        val index = PrayerAlarmScheduler.keys.indexOf(key)
        if (index < 0) return
        val date = intent.getStringExtra("date")?.let { runCatching { LocalDate.parse(it) }.getOrNull() } ?: return
        val prefs = context.getSharedPreferences(SETTINGS_PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(NOTIFICATIONS_ENABLED_KEY, false) || !prefs.getBoolean("notify_$key", true)) return
        val city = prefs.getString("city", "Сафаджай") ?: "Сафаджай"
        if (intent.getStringExtra("city") != city) return
        val repo = ScheduleRepository.get(context)
        repo.loadSavedIfNeeded()
        if (intent.getStringExtra("revision") != repo.revision()) return
        val day = repo.day(if (city == "Москва") "moscow" else "safadzhay", date) ?: return
        val time = PrayerAlarmScheduler.time(day, key) ?: return
        if (time != intent.getStringExtra("time")) return
        val kind = PrayerReminderKind.fromValue(intent.getStringExtra(PrayerReminderKind.EXTRA_KIND)) ?: return
        val lead = PrayerReminderTiming.read(prefs).leadFor(kind) ?: return
        if (intent.getIntExtra(PrayerReminderKind.EXTRA_LEAD, -1) != lead) return
        val remaining = PrayerAlarmScheduler.remainingMinutes(date, time, lead, PrayerAlarmScheduler.clock()) ?: return
        if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context, "android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) return
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) return
        val deliveredDatesKey = kind.deliveredDatesKey(key)
        val deliveredDates = prefs.getStringSet(deliveredDatesKey, emptySet()).orEmpty()
        if (date.toString() in deliveredDates) return
        val prayer = PrayerAlarmScheduler.russian[index]
        val tatar = PrayerAlarmScheduler.tatar[index]
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val sound = selectedNotificationSound(context)
        val channelId = ensurePrayerNotificationChannel(context)
        if (Build.VERSION.SDK_INT >= 26 && nm.getNotificationChannel(channelId)?.importance == NotificationManager.IMPORTANCE_NONE) return
        val reminderText = when (kind) {
            PrayerReminderKind.ADVANCE -> "До намаза $remaining мин. Время намаза: $time"
            PrayerReminderKind.AT_START -> "Время намаза: $time"
        }
        val openApp = Intent(context, MainActivity::class.java).apply {
            action = OPEN_PRAYER_ACTION
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openAppPendingIntent = PendingIntent.getActivity(context, 8106, openApp,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val builder = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Напоминание: ${prayerDisplayName(context, prayer, tatar)}")
            .setContentText(reminderText)
            .setContentIntent(openAppPendingIntent)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
            .setAutoCancel(true)
            .setSound(sound)
            .setDefaults(NotificationCompat.DEFAULT_VIBRATE)
            .setVibrate(longArrayOf(0, 500, 250, 500))

        if (Build.VERSION.SDK_INT < 33 ||
            ContextCompat.checkSelfPermission(context, "android.permission.POST_NOTIFICATIONS") == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            if (!prefs.edit().putStringSet(deliveredDatesKey, (deliveredDates + date.toString()).sortedDescending().take(64).toSet()).commit()) return
            NotificationManagerCompat.from(context)
                .notify(PrayerAlarmScheduler.requestCode(date, key, kind), builder.build())
        }

    }
}

class PrayerBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action !in setOf(Intent.ACTION_BOOT_COMPLETED, Intent.ACTION_MY_PACKAGE_REPLACED,
                Intent.ACTION_TIME_CHANGED, Intent.ACTION_DATE_CHANGED, Intent.ACTION_TIMEZONE_CHANGED,
                AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED)) return
        val pending = goAsync()
        PrayerAlarmScheduler.worker.execute {
            try { PrayerAlarmScheduler.rebuild(context.applicationContext) }
            catch (error: Exception) { android.util.Log.w("PrayerRestore", "Restore failed: ${error.javaClass.simpleName}") }
            finally { pending?.finish() }
        }
    }
}
