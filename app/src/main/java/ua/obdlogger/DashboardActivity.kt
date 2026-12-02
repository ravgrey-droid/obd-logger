package ua.obdlogger

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/** Повноекранна «Приладова панель»: темний фон, 3 плитки, «Проблема», «Згорнути». */
class DashboardActivity : Activity() {

    private lateinit var tiles: Tiles
    private lateinit var root: LinearLayout
    private lateinit var battIcon: BatteryIcon
    private lateinit var battText: TextView
    private lateinit var clock: android.widget.TextClock
    private lateinit var topSign: LimitSign
    private lateinit var prefs: Prefs
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 1000) }
    }

    private fun px(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Екран не гасне, поки відкрита панель.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        prefs = Prefs(this)
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF000000.toInt())
            setPadding(px(12), px(12), px(12), px(12))
        }

        // Угорі: ліворуч — знак ліміту; праворуч — заряд телефона, під ним «✕» (згорнути).
        val top = android.widget.FrameLayout(this)
        topSign = LimitSign(this)
        top.addView(topSign, android.widget.FrameLayout.LayoutParams(px(96), px(96), Gravity.TOP or Gravity.START))
        val right = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.END }
        val batt = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        // Годинник перед зарядом (зб. 25, макет 5).
        clock = android.widget.TextClock(this).apply {
            format24Hour = "HH:mm"; format12Hour = "HH:mm"
            textSize = 18f; setTypeface(typeface, android.graphics.Typeface.BOLD); isSingleLine = true
            setPadding(0, 0, px(12), 0)
        }
        battText = TextView(this).apply { textSize = 18f; setPadding(0, 0, px(8), 0); isSingleLine = true; minEms = 3; gravity = Gravity.END }
        battIcon = BatteryIcon(this)
        batt.addView(clock)
        batt.addView(battText)
        batt.addView(battIcon, LinearLayout.LayoutParams(px(36), px(18)))
        right.addView(batt, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        right.addView(TextView(this).apply {
            text = "✕"; textSize = 30f; gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            contentDescription = "Згорнути"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF5A5A5A.toInt())
                setStroke(px(2), 0xFFBBBBBB.toInt())
            }
            isClickable = true
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(px(68), px(68)).apply { topMargin = px(10) })
        top.addView(right, android.widget.FrameLayout.LayoutParams(px(220), -2, Gravity.TOP or Gravity.END))
        root.addView(top, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        tiles = Tiles(this, big = true)
        tiles.sign.visibility = View.GONE
        root.addView(tiles.root, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(24), 0, 0)
        }
        // «ПРОБЛЕМА» — заокруглена кнопка.
        row.addView(Button(this).apply {
            text = "⚠"; isAllCaps = false; textSize = 34f
            contentDescription = "Проблема"
            setTypeface(typeface, Typeface.BOLD); minHeight = px(80)
            setTextColor(0xFFFFFFFF.toInt())
            stateListAnimator = null
            background = GradientDrawable().apply {
                cornerRadius = px(40).toFloat()
                setColor(0xFF5A5A5A.toInt())
            }
            setOnClickListener {
                Events.mark(this@DashboardActivity)
                Toast.makeText(this@DashboardActivity, "⚠ Подію зафіксовано", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(0, px(80), 1f))
        row.addView(View(this), LinearLayout.LayoutParams(px(16), 1))
        // «🗺» — мапа.
        row.addView(TextView(this).apply {
            text = "🗺"; textSize = 30f; gravity = Gravity.CENTER
            contentDescription = "Мапа"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF5A5A5A.toInt())
                setStroke(px(2), 0xFFBBBBBB.toInt())
            }
            isClickable = true
            setOnClickListener { startActivity(android.content.Intent(this@DashboardActivity, MapActivity::class.java)) }
        }, LinearLayout.LayoutParams(px(80), px(80)))
        root.addView(row)
        root.addView(View(this), LinearLayout.LayoutParams(1, 0, 1f))

        setContentView(root)
        hideSystemBars()
    }

    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY)
        }
    }

    /**
     * Фон: чорний; експериментально (налаштування) — відносно ліміту з карти:
     * до +10 світло-помаранчевий, +10…+20 яскраво-помаранчевий, більш як +20 червоний.
     */
    private fun refresh() {
        var bg = 0xFF000000.toInt()
        val v = LoggerState.values
        val lim = if (LoggerState.gpsOn) LoggerState.limit else 0
        if (prefs.speedHighlight && LoggerState.connected && v != null && lim > 0) {
            val sp = Fuel.speed(v)
            val c = StateColors.overLimit(sp, lim, prefs.warnYellow, prefs.warnRed)
            if (c != 0) bg = c
        }
        root.setBackgroundColor(bg)
        // На жовтому фоні — чорний текст, на чорному і червоному — білий.
        val fg = if (bg == StateColors.YELLOW) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        tiles.update(fg)
        topSign.limit = lim
        topSign.approx = LoggerState.posSrc != "gps"

        val bi = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        if (bi != null) {
            val lvl = bi.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
            val scale = bi.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
            val st = bi.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
            val pct = if (lvl >= 0 && scale > 0) lvl * 100 / scale else 0
            battIcon.level = pct
            battIcon.charging = st == android.os.BatteryManager.BATTERY_STATUS_CHARGING ||
                st == android.os.BatteryManager.BATTERY_STATUS_FULL
            battText.text = "$pct%"
        }
        battIcon.color = fg
        battText.setTextColor(fg)
        clock.setTextColor(fg)
    }

    override fun onResume() { super.onResume(); handler.post(tick) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(tick) }
}
