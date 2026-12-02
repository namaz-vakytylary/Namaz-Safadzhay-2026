package ru.namaz.safadzhay

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import kotlin.math.roundToInt

class PrayerWidgetSettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = intent.getIntExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, AppWidgetManager.INVALID_APPWIDGET_ID)
        val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
        setResult(RESULT_CANCELED, result)
        val owner = AppWidgetManager.getInstance(this).getAppWidgetInfo(id)?.provider
        if (id == AppWidgetManager.INVALID_APPWIDGET_ID || PrayerWidgetKind.find(this, owner) == null) {
            finish()
            return
        }

        val options = PrayerWidgetSettings.read(this, id)
        var background = PrayerWidgetBackground.entries[savedInstanceState?.getInt("background", options.background.ordinal)
            ?: options.background.ordinal]
        var tatar = PrayerWidgetTatar.entries[savedInstanceState?.getInt("tatar", options.tatar.ordinal)
            ?: options.tatar.ordinal]
        val colors = ThemeSettings.colors(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        fun styleWindow() {
            window.statusBarColor = Color.TRANSPARENT
            window.navigationBarColor = Color.TRANSPARENT
        }
        styleWindow()
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !colors.isDark
            isAppearanceLightNavigationBars = !colors.isDark
        }
        val scroll = ScrollView(this).apply {
            isFillViewport = true
            setBackgroundColor(colors.background)
        }
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(18), dp(18), dp(18))
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(dp(18) + bars.left, dp(18) + bars.top, dp(18) + bars.right, dp(18) + bars.bottom)
            insets
        }
        scroll.addView(root)
        root.addView(title(R.string.prayer_widget_configure, colors, 24f))
        root.addView(title(R.string.prayer_widget_background, colors, 16f))
        val backgrounds = choices(colors, PrayerWidgetBackground.entries.map { it.label }, background.ordinal) {
            background = PrayerWidgetBackground.entries[it]
        }.apply { this.id = R.id.widget_background_choices }
        root.addView(backgrounds)
        root.addView(title(R.string.prayer_widget_tatar, colors, 16f))
        val names = choices(colors, PrayerWidgetTatar.entries.map { it.label }, tatar.ordinal) {
            tatar = PrayerWidgetTatar.entries[it]
        }.apply { this.id = R.id.widget_tatar_choices }
        root.addView(names)
        root.addView(Button(this).apply {
            setText(R.string.prayer_widget_save)
            isAllCaps = false
            minimumHeight = dp(48)
            setTextColor(colors.onPrimary)
            backgroundTintList = ColorStateList.valueOf(colors.tabSelected)
            setOnClickListener {
                isEnabled = false
                PrayerWidgetSettings.save(this@PrayerWidgetSettingsActivity, id, PrayerWidgetOptions(background, tatar))
                PrayerWidgets.refresh(applicationContext) { success ->
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            if (success) {
                                setResult(RESULT_OK, result)
                                finish()
                            } else {
                                isEnabled = true
                                Toast.makeText(this@PrayerWidgetSettingsActivity, R.string.prayer_widget_save_failed, Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                }
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
        setContentView(scroll)
        ViewCompat.requestApplyInsets(root)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        for ((key, groupId) in listOf("background" to R.id.widget_background_choices, "tatar" to R.id.widget_tatar_choices)) {
            val group = findViewById<RadioGroup>(groupId) ?: continue
            val selected = group.indexOfChild(group.findViewById<View>(group.checkedRadioButtonId))
            if (selected >= 0) outState.putInt(key, selected)
        }
    }

    private fun title(resource: Int, colors: AppColors, size: Float) = TextView(this).apply {
        setText(resource)
        textSize = size
        setTextColor(colors.onBackground)
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, dp(10), 0, dp(8))
    }

    private fun choices(colors: AppColors, labels: List<Int>, selected: Int, onChoice: (Int) -> Unit) =
        RadioGroup(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(colors.surface)
                cornerRadius = dp(16).toFloat()
                setStroke(dp(1), colors.outline)
            }
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            val tint = ColorStateList(states, intArrayOf(colors.primary, colors.secondaryText))
            labels.forEachIndexed { index, label ->
                val button = RadioButton(this@PrayerWidgetSettingsActivity).apply {
                    id = View.generateViewId()
                    isSaveEnabled = false
                    setText(label)
                    textSize = 16f
                    setTextColor(colors.onSurface)
                    buttonTintList = tint
                    minHeight = dp(48)
                    setPadding(dp(12), dp(4), dp(12), dp(4))
                }
                addView(button, RadioGroup.LayoutParams(-1, -2))
                if (index == selected) check(button.id)
            }
            setOnCheckedChangeListener { group, checked ->
                val index = group.indexOfChild(group.findViewById<View>(checked))
                if (index >= 0) onChoice(index)
            }
        }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).roundToInt()
}
