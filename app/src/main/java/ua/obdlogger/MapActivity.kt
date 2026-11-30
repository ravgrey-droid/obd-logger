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
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

/**
 * Повноекранна мапа (з повноекранної панелі, кнопка «🗺»): схематична мапа з карти лімітів,
 * угорі — знак ліміту, швидкість, камера, «ПРОБЛЕМА», «✕» (назад до панелі).
 * Підсвітка відносно ліміту (якщо ввімкнена) — рамкою довкола мапи.
 */
class MapActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var root: FrameLayout
    private lateinit var map: MapView
    private lateinit var sign: LimitSign
    private lateinit var speed: TextView
    private lateinit var cam: TextView
    private lateinit var info: TextView
    private lateinit var recenter: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { refresh(); handler.postDelayed(this, 1000) }
    }

    private fun px(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun circle(t: String, size: Float, onClick: () -> Unit) = TextView(this).apply {
        text = t; textSize = size; gravity = Gravity.CENTER
        setTextColor(0xFFFFFFFF.toInt())
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(0xFF5A5A5A.toInt())
            setStroke(px(2), 0xFFBBBBBB.toInt())
        }
        isClickable = true
        setOnClickListener { onClick() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)

        root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        map = MapView(this)
        root.addView(map, FrameLayout.LayoutParams(-1, -1).apply { setMargins(px(6), px(6), px(6), px(6)) })

        // Верхня смуга.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(12), px(10), px(12), px(10))
            background = GradientDrawable().apply { setColor(0xCC000000.toInt()); cornerRadius = px(20).toFloat() }
        }
        sign = LimitSign(this)
        bar.addView(sign, LinearLayout.LayoutParams(px(64), px(64)))
        val mid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(12), 0, px(8), 0) }
        speed = TextView(this).apply {
            textSize = 40f; setTypeface(typeface, Typeface.BOLD); setTextColor(0xFFFFFFFF.toInt()); maxLines = 1
        }
        cam = TextView(this).apply { textSize = 16f; setTextColor(0xFFFFFFFF.toInt()) }
        mid.addView(speed); mid.addView(cam)
        bar.addView(mid, LinearLayout.LayoutParams(0, -2, 1f))
        bar.addView(Button(this).apply {
            text = "⚠"; isAllCaps = false; textSize = 26f
            setTextColor(0xFFFFFFFF.toInt()); stateListAnimator = null
            contentDescription = "Проблема"
            background = GradientDrawable().apply { cornerRadius = px(32).toFloat(); setColor(0xFF5A5A5A.toInt()) }
            setOnClickListener {
                Events.mark(this@MapActivity)
                Toast.makeText(this@MapActivity, "⚠ Подію зафіксовано", Toast.LENGTH_SHORT).show()
            }
        }, LinearLayout.LayoutParams(px(96), px(64)))
        bar.addView(View(this), LinearLayout.LayoutParams(px(12), 1))
        bar.addView(circle("✕", 28f) { finish() }.apply { contentDescription = "До панелі" },
            LinearLayout.LayoutParams(px(64), px(64)))
        root.addView(bar, FrameLayout.LayoutParams(-1, -2, Gravity.TOP).apply { setMargins(px(12), px(12), px(12), 0) })

        // Знизу: стан позиції і легенда.
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(10), px(6), px(10), px(6))
            background = GradientDrawable().apply { setColor(0xAA000000.toInt()); cornerRadius = px(12).toFloat() }
        }
        info = TextView(this).apply { textSize = 13f; setTextColor(0xFFFFFFFF.toInt()) }
        bottom.addView(info)
        val legend = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        for ((label, ci) in MapView.LEGEND) {
            legend.addView(TextView(this).apply {
                text = "▬ $label  "; textSize = 11f; setTextColor(MapView.legendColor(ci))
            })
        }
        bottom.addView(android.widget.HorizontalScrollView(this).apply { addView(legend) })
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            setMargins(px(12), 0, px(84), px(40))
        })

        // «◎» — повернутися до стеження за позицією.
        recenter = circle("◎", 30f) { map.follow = true }
        recenter.visibility = View.GONE
        root.addView(recenter, FrameLayout.LayoutParams(px(64), px(64), Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, px(12), px(40))
        })
        map.onFollowChanged = { f -> recenter.visibility = if (f) View.GONE else View.VISIBLE }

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

    private fun refresh() {
        val v = LoggerState.values
        val sp = if (LoggerState.connected && v != null) Fuel.speed(v) else Double.NaN
        val shown = if (!sp.isNaN()) sp else LoggerState.gpsSpeed
        speed.text = if (shown.isNaN()) "— км/год" else String.format(Locale.US, "%.0f км/год", shown)

        val lim = if (LoggerState.gpsOn) LoggerState.limit else 0
        sign.limit = lim
        sign.approx = LoggerState.posSrc != "gps"
        val cd = LoggerState.camDist
        cam.text = if (LoggerState.gpsOn && cd >= 0)
            "📷 " + (if (cd >= 1000) String.format(Locale.US, "%.1f км", cd / 1000.0) else "$cd м") +
                (if (LoggerState.camLimit > 0) " · ${LoggerState.camLimit}" else "")
        else ""
        cam.visibility = if (cam.text.isEmpty()) View.GONE else View.VISIBLE

        // Рамка — підсвітка відносно ліміту.
        var bg = 0xFF000000.toInt()
        if (prefs.speedHighlight && !sp.isNaN() && lim > 0) {
            val over = sp - lim
            bg = when { over > 20 -> 0xFFE53935.toInt(); over > 10 -> 0xFFFF9800.toInt(); over > 0 -> 0xFFFFCC80.toInt(); else -> bg }
        }
        root.setBackgroundColor(bg)

        info.text = when {
            !prefs.gpsEnabled -> "GPS вимкнено (коліщатко → GPS)"
            !LoggerState.gpsOn -> "GPS увімкнеться разом зі зв'язком з авто"
            else -> buildString {
                append(when (LoggerState.posSrc) {
                    "gps" -> LoggerState.gpsStatus
                    "dr" -> String.format(Locale.US, "Без GPS: розрахунок ±%.0f м", LoggerState.posErr)
                    "net" -> String.format(Locale.US, "Позиція з мережі ±%.0f м", LoggerState.posErr)
                    else -> LoggerState.gpsStatus
                })
                if (LoggerState.gpsSpoof) append(" · ⚠ схоже на підміну GPS (✕ червоний)")
            }
        }
        map.invalidate()
    }

    override fun onResume() { super.onResume(); handler.post(tick) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(tick) }
}
