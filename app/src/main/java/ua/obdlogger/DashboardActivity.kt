package ua.obdlogger

import android.app.Activity
import android.graphics.Typeface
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
            setPadding(0, px(24), 0, 0)
        }
        row.addView(Button(this).apply {
            text = "⚠  ПРОБЛЕМА"; isAllCaps = false; textSize = 24f
            setTypeface(typeface, Typeface.BOLD); minHeight = px(80)
            setOnClickListener {
                Events.mark(this@DashboardActivity)
                Toast.makeText(this@DashboardActivity, "⚠ Подію зафіксовано", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2.2f))
        row.addView(View(this), LinearLayout.LayoutParams(px(32), 1))
        row.addView(Button(this).apply {
            text = "Згорнути"; isAllCaps = false; textSize = 18f; minHeight = px(80)
            setOnClickListener { finish() }
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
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
