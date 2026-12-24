package ru.namaz.safadzhay

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

class FajrRingActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private var ring: FajrRingingService.Ring? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val request = FajrRingingService.Ring.read(intent) ?: FajrRingingService.active
        if (request == null) {
            finish()
            return
        }
        ring = request
        if (Build.VERSION.SDK_INT >= 27) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        } else {
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val colors = ThemeSettings.colors(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(colors.background)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left + dp(24), bars.top + dp(24), bars.right + dp(24), bars.bottom + dp(24))
            insets
        }
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !colors.isDark
            isAppearanceLightNavigationBars = !colors.isDark
        }
        val title = if (request.test) "Пробный звонок" else "Будильник на Фаджр"
        root.addView(centered(title, 23f, colors.onSurface))
        root.addView(centered(request.timeLabel(), 58f, colors.onSurface))
        root.addView(centered(FajrAlarm.leadLabel(request.lead), 17f, colors.onSurface))
        root.addView(centered("Проведите для выключения →", 17f, colors.onSurface),
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(38) })
        val swipe = SeekBar(this).apply {
            max = 100
            progressTintList = ColorStateList.valueOf(colors.primary)
            thumbTintList = ColorStateList.valueOf(colors.primary)
            contentDescription = "Проведите вправо, чтобы выключить будильник"
        }
        swipe.setOnTouchListener { view, event ->
            val x = ((event.x - swipe.paddingLeft) /
                (swipe.width - swipe.paddingLeft - swipe.paddingRight).coerceAtLeast(1)).coerceIn(0f, 1f)
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    swipe.progress = 0
                    swipe.tag = x <= 0.20f
                    view.parent.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> if (swipe.tag == true) swipe.progress = (x * 100).roundToInt()
                MotionEvent.ACTION_UP -> {
                    view.performClick()
                    if (swipe.tag == true && x >= 0.90f) dismissRing()
                    swipe.progress = 0
                }
                MotionEvent.ACTION_CANCEL -> swipe.progress = 0
            }
            true
        }
        ViewCompat.addAccessibilityAction(swipe, "Выключить будильник") { _, _ ->
            dismissRing()
            true
        }
        root.addView(swipe, LinearLayout.LayoutParams(-1, dp(58)))
        setContentView(root)
        ViewCompat.requestApplyInsets(root)
    }

    override fun onResume() {
        super.onResume()
        handler.postDelayed(checkRing, 1500)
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
        if (FajrRingingService.active == ring) stopService(Intent(this, FajrRingingService::class.java))
        finish()
    }

    private fun centered(value: String, size: Float, color: Int) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        gravity = Gravity.CENTER
    }

    private fun dp(value: Int) = (resources.displayMetrics.density * value).roundToInt()

    companion object {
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
