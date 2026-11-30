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
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { tiles.update(); handler.postDelayed(this, 1000) }
    }

    private fun px(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Екран не гасне, поки відкрита панель.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0xFF000000.toInt())
            setPadding(px(12), px(12), px(12), px(12))
        }
        tiles = Tiles(this, big = true)
        root.addView(tiles.root, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(24), 0, 0)
        }
        // «ПРОБЛЕМА» — заокруглена кнопка.
        row.addView(Button(this).apply {
            text = "⚠  ПРОБЛЕМА"; isAllCaps = false; textSize = 24f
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
        row.addView(View(this), LinearLayout.LayoutParams(px(32), 1))
        // «Згорнути» — хрестик у кружечку.
        row.addView(TextView(this).apply {
            text = "✕"; textSize = 34f; gravity = Gravity.CENTER
            setTextColor(0xFFFFFFFF.toInt())
            contentDescription = "Згорнути"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF5A5A5A.toInt())
                setStroke(px(2), 0xFFBBBBBB.toInt())
            }
            isClickable = true
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(px(80), px(80)))
        root.addView(row)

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

    override fun onResume() { super.onResume(); handler.post(tick) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(tick) }
}
