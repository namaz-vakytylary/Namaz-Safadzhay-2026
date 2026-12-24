package ru.namaz.safadzhay

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

class FajrRingActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var ring: FajrRingingService.Ring? = null
    private var previewOnly = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = FajrRingingService.Ring.read(intent) ?: FajrRingingService.active
        if (request == null) {
            finish()
            return
        }
        ring = request
        previewOnly = intent.getBooleanExtra(EXTRA_PREVIEW, false)
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val forest = Color.rgb(20, 59, 49)
        val pale = Color.rgb(193, 224, 212)
        window.statusBarColor = forest
        window.navigationBarColor = forest
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(forest)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left + dp(22), bars.top, bars.right + dp(22), bars.bottom + dp(16))
            insets
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        val headline = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            if (request.test) addView(centered("Пробный звонок", 16f, pale),
                LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
            addView(centered("Будильник на Фаджр", 25f, Color.WHITE, bold = true))
            addView(centered(request.timeLabel(), 62f, Color.WHITE, bold = true),
                LinearLayout.LayoutParams(-1, -2).apply {
                    topMargin = dp(17)
                    bottomMargin = dp(9)
                })
            val timing = if (request.lead == 60) "За 60 минут до Фаджра" else FajrAlarm.leadLabel(request.lead)
            addView(centered(timing, 16f, pale))
        }
        root.addView(headline, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(dismissSlider(), LinearLayout.LayoutParams(-1, dp(66)))
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
    }

    override fun onResume() {
        super.onResume()
        if (!previewOnly) handler.postDelayed(checkRing, 1500)
    }

    override fun onPause() {
        handler.removeCallbacks(checkRing)
        super.onPause()
    }

    private val checkRing = object : Runnable {
        override fun run() {
            if (FajrRingingService.active != ring) finish()
            else handler.postDelayed(this, 1000)
        }
    }

    private fun dismissRing() {
        if (!previewOnly && FajrRingingService.active == ring) {
            stopService(Intent(this, FajrRingingService::class.java))
        }
        finish()
    }

    // A tap must not dismiss the alarm. TalkBack uses the explicit dismissal action.
    @SuppressLint("ClickableViewAccessibility")
    private fun dismissSlider(): View {
        val thumbSize = dp(44)
        val inset = dp(10)
        val slider = FrameLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_LTR
            background = GradientDrawable().apply {
                cornerRadius = dp(33).toFloat()
                setColor(Color.rgb(34, 86, 69))
                setStroke(dp(1), Color.rgb(110, 157, 140))
            }
            contentDescription = "Проведи для выключения. Сдвиньте бегунок вправо"
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_YES
            isFocusable = true
        }
        val hint = centered("Проведи для выключения →", 15f, Color.WHITE).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            setPadding(thumbSize + inset * 2, 0, inset, 0)
        }
        slider.addView(hint, FrameLayout.LayoutParams(-1, -1))
        val thumb = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.rgb(191, 235, 212))
            }
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        slider.addView(thumb, FrameLayout.LayoutParams(thumbSize, thumbSize,
            Gravity.LEFT or Gravity.CENTER_VERTICAL).apply { leftMargin = inset })
        var dragging = false
        var touchStart = 0f
        slider.setOnTouchListener { view, event ->
            val travel = (view.width - thumbSize - inset * 2).coerceAtLeast(1)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    touchStart = event.x
                    dragging = touchStart <= thumbSize + inset * 2
                    if (dragging) view.parent.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> if (dragging) {
                    thumb.translationX = (event.x - touchStart).coerceIn(0f, travel.toFloat())
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val complete = dragging && event.actionMasked == MotionEvent.ACTION_UP &&
                        event.x - touchStart >= travel * 0.9f
                    dragging = false
                    thumb.translationX = 0f
                    if (complete) dismissRing()
                }
            }
            true
        }
        ViewCompat.addAccessibilityAction(slider, "Выключить будильник") { _, _ ->
            dismissRing()
            true
        }
        return slider
    }

    private fun centered(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
        includeFontPadding = false
        if (bold) setTypeface(typeface, Typeface.BOLD)
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()

    companion object {
        private const val EXTRA_PREVIEW = "fajr_preview"

        internal fun preview(context: Context, millis: Long, minutes: Int) {
            val sample = FajrRingingService.Ring(millis, minutes, true)
            context.startActivity(sample.screenIntent(context).putExtra(EXTRA_PREVIEW, true))
        }

        internal fun test(context: Context) {
            val active = FajrRingingService.active
            if (active != null) {
                context.startActivity(active.screenIntent(context))
                return
            }
            val ring = FajrRingingService.Ring(System.currentTimeMillis(),
                FajrAlarmSettings.read(context).minutesBefore, true)
            ContextCompat.startForegroundService(context,
                FajrRingingService.intent(context, ring.millis, ring.lead, ring.test))
            context.startActivity(ring.screenIntent(context))
        }
    }
}
