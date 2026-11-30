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
        if (prefs.mapNorthUp) map.rotMode = MapView.Rot.NORTH
        root.addView(map, FrameLayout.LayoutParams(-1, -1).apply { setMargins(px(6), px(6), px(6), px(6)) })

        // Верхня смуга.
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(12), px(10), px(12), px(10))
            background = GradientDrawable().apply { setColor(0xCC000000.toInt()); cornerRadius = px(20).toFloat() }
        }
        // «☰» — меню (поки що: легенда).
        bar.addView(circle("☰", 24f) { menu() }.apply { contentDescription = "Меню" },
            LinearLayout.LayoutParams(px(56), px(56)))
        bar.addView(View(this), LinearLayout.LayoutParams(px(10), 1))
        sign = LimitSign(this)
        bar.addView(sign, LinearLayout.LayoutParams(px(64), px(64)))
        val mid = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(12), 0, px(8), 0) }
        speed = TextView(this).apply {
            textSize = 40f; setTypeface(typeface, Typeface.BOLD); setTextColor(0xFFFFFFFF.toInt()); maxLines = 1
        }
        cam = TextView(this).apply { textSize = 16f; setTextColor(0xFFFFFFFF.toInt()) }
        mid.addView(speed); mid.addView(cam)
        bar.addView(mid, LinearLayout.LayoutParams(0, -2, 1f))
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
        info = TextView(this).apply {
            textSize = 13f; setTextColor(0xFFFFFFFF.toInt())
            isClickable = true
            setOnClickListener {
                Hints.show(this@MapActivity, "GPS і позиція",
                    Hints.EXCHANGE.filter { (k, _) -> k.startsWith("GPS") || k.startsWith("Супутники") || k.startsWith("Сигнал") || k.startsWith("Позиція") || k.startsWith("Схоже") || k.startsWith("Ліміт") })
            }
        }
        bottom.addView(info)
        root.addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply {
            setMargins(px(112), 0, px(92), px(40))
        })

        // Унизу: ліворуч «⚠» (проблема), праворуч «◎» («де я»).
        root.addView(Button(this).apply {
            text = "⚠"; isAllCaps = false; textSize = 30f
            setTextColor(0xFFFFFFFF.toInt()); stateListAnimator = null
            contentDescription = "Проблема"
            background = GradientDrawable().apply { cornerRadius = px(44).toFloat(); setColor(0xFF5A5A5A.toInt()) }
            setOnClickListener {
                Events.mark(this@MapActivity)
                Toast.makeText(this@MapActivity, "⚠ Подію зафіксовано", Toast.LENGTH_SHORT).show()
            }
        }, FrameLayout.LayoutParams(px(88), px(88), Gravity.BOTTOM or Gravity.START).apply {
            setMargins(px(14), 0, 0, px(30))
        })
        recenter = circle("◎", 30f) { map.recenter() }
        root.addView(recenter, FrameLayout.LayoutParams(px(64), px(64), Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, px(16), px(42))
        })
        // «◎» («де я») видно завжди; коли мапа не стежить за позицією — підсвічена блакитним.
        map.onFollowChanged = { f -> recenter.alpha = if (f) 0.75f else 1f; recenter.setTextColor(if (f) 0xFFFFFFFF.toInt() else 0xFF29B6F6.toInt()) }

        // Компас під верхньою смугою праворуч: стрілка показує північ;
        // натискання — «північ угорі» ↔ «за курсом» (поворот двома пальцями — вільно).
        val compass = Compass(this)
        compass.setOnClickListener {
            val m = map.cycleRotation()
            prefs.mapNorthUp = m == MapView.Rot.NORTH
            Toast.makeText(this, if (m == MapView.Rot.NORTH) "Північ угорі" else "Мапа повертається за курсом", Toast.LENGTH_SHORT).show()
        }
        root.addView(compass, FrameLayout.LayoutParams(px(56), px(56), Gravity.TOP or Gravity.END).apply {
            setMargins(0, px(110), px(22), 0)
        })
        map.onFrame = { compass.bearing = map.bearing; compass.mode = map.rotMode }

        setContentView(root)
        hideSystemBars()
    }

    /** Меню «☰». */
    private fun menu() {
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(16), px(20), px(16))
        }
        val dlg = android.app.AlertDialog.Builder(this).setView(list).create()
        fun item(text: String, color: Int, action: () -> Unit) {
            list.addView(Button(this).apply {
                this.text = text; isAllCaps = false; textSize = 16f
                gravity = Gravity.CENTER_VERTICAL or Gravity.START
                setPadding(px(18), px(10), px(18), px(10)); minHeight = px(56)
                setTextColor(0xFFFFFFFF.toInt()); stateListAnimator = null
                background = GradientDrawable().apply { cornerRadius = px(20).toFloat(); setColor(color) }
                setOnClickListener { dlg.dismiss(); action() }
            }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8); bottomMargin = px(2) })
        }
        item("Легенда", 0xFF5A5A5A.toInt()) { legend() }
        item("Тест: позиція телефона без авто — " + if (TestGps.on) "увімк." else "вимк.",
            if (TestGps.on) 0xFF2E7D32.toInt() else 0xFF5A5A5A.toInt()) { toggleTestGps() }
        item("Скинути GPS (якщо позиція не відновилась після глушіння / підміни)", 0xFF5A5A5A.toInt()) {
            val g = Gps.current
            if (g != null) g.resetAgps("вручну") else Gps.resetAgpsNow(this)
            Toast.makeText(this, "GPS скинуто: приймач шукає супутники заново (1–3 хв просто неба; з інтернетом швидше)", Toast.LENGTH_LONG).show()
        }
        dlg.show()
    }

    private fun toggleTestGps() {
        if (TestGps.on) { TestGps.stop(); Toast.makeText(this, "Тест GPS вимкнено", Toast.LENGTH_SHORT).show(); return }
        if (LoggerState.gpsOn) { Toast.makeText(this, "GPS уже працює (сесія з авто)", Toast.LENGTH_SHORT).show(); return }
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION,
                android.Manifest.permission.ACCESS_COARSE_LOCATION), 7)
            return
        }
        TestGps.start(this)
        Toast.makeText(this, "Тест GPS: позиція телефона без авто (до виходу з мапи)", Toast.LENGTH_LONG).show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 7 && grantResults.isNotEmpty() && grantResults[0] == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            TestGps.start(this)
        }
    }

    override fun onDestroy() { TestGps.stop(); super.onDestroy() }

    private fun legend() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(24), px(12), px(24), px(12))
            setBackgroundColor(0xFF101418.toInt())
        }
        fun row(color: Int, sym: String, label: String) = box.addView(TextView(this).apply {
            text = "$sym  $label"; textSize = 16f; setPadding(0, px(4), 0, px(4))
            setTextColor(color)
        })
        for ((label, ci) in MapView.LEGEND) {
            val l = if (ci == 0) "ліміту на карті немає — діє правило ПДР (місто 50 / поза 90)" else "ліміт $label км/год"
            row(MapView.legendColor(ci), "▬▬", l)
        }
        row(0xFF29B6F6.toInt(), "▬▬", "пройдений шлях (GPS)")
        row(0xFF9E9E9E.toInt(), "▬▬", "пройдений шлях (розрахунок без GPS)")
        row(0xFFD32F2F.toInt(), "◉", "камера")
        row(0xFF757575.toInt(), "▲", "ваша позиція; сіра — без GPS (коло — похибка)")
        row(0xFFFF5252.toInt(), "✕", "відкинутий GPS (схоже на підміну)")
        android.app.AlertDialog.Builder(this)
            .setTitle("Легенда")
            .setView(android.widget.ScrollView(this).apply { addView(box) })
            .setPositiveButton("Закрити", null)
            .show()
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
        if (prefs.speedHighlight) {
            val c = StateColors.overLimit(shown, lim, prefs.warnYellow, prefs.warnRed)
            if (c != 0) bg = c
        }
        root.setBackgroundColor(bg)

        info.text = when {
            Sim.on -> LoggerState.gpsStatus +
                (if (LoggerState.posSrc == "dr") String.format(Locale.US, " · розрахунок ±%.0f м", LoggerState.posErr) else "") +
                (if (LoggerState.gpsSpoof) " · ⚠ схоже на підміну GPS (✕ червоний)" else "")
            TestGps.on -> "Тест (без авто): " + LoggerState.gpsStatus +
                (if (LoggerState.posSrc == "net") String.format(Locale.US, " · позиція з мережі ±%.0f м", LoggerState.posErr) else "")
            !prefs.gpsEnabled -> "GPS вимкнено (коліщатко → GPS; або ☰ → Тест)"
            !LoggerState.gpsOn -> "GPS увімкнеться разом зі зв'язком з авто (або ☰ → Тест)"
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
        if (Sim.on) info.text = "🧪 ${Sim.phaseName}\n" + info.text
        info.append("   ⓘ")
        map.invalidate()
    }

    override fun onResume() { super.onResume(); handler.post(tick) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(tick) }
}

/** Компас: кружечок зі стрілкою (червоний кінець — північ); підпис режиму. */
class Compass(ctx: android.content.Context) : View(ctx) {
    var bearing = 0.0
        set(v) { if (field != v) { field = v; invalidate() } }
    var mode = MapView.Rot.HEADING
        set(v) { if (field != v) { field = v; invalidate() } }
    private val d = resources.displayMetrics.density
    private val bg = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xE0303030.toInt() }
    private val ring = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        style = android.graphics.Paint.Style.STROKE; color = 0xFFBBBBBB.toInt()
    }
    private val red = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE53935.toInt() }
    private val white = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFEEEEEE.toInt() }
    private val txt = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); textAlign = android.graphics.Paint.Align.CENTER; isFakeBoldText = true
    }
    private val p = android.graphics.Path()
    init { isClickable = true; contentDescription = "Компас" }

    override fun onDraw(c: android.graphics.Canvas) {
        val cx = width / 2f; val cy = height / 2f; val r = minOf(cx, cy)
        ring.strokeWidth = 2 * d
        ring.color = if (mode == MapView.Rot.HEADING) 0xFF29B6F6.toInt() else 0xFFBBBBBB.toInt()
        c.drawCircle(cx, cy, r - d, bg); c.drawCircle(cx, cy, r - 2 * d, ring)
        c.save(); c.rotate(-bearing.toFloat(), cx, cy)
        val L = r * 0.62f; val W = r * 0.22f
        p.reset(); p.moveTo(cx, cy - L); p.lineTo(cx + W, cy); p.lineTo(cx - W, cy); p.close(); c.drawPath(p, red)
        p.reset(); p.moveTo(cx, cy + L); p.lineTo(cx + W, cy); p.lineTo(cx - W, cy); p.close(); c.drawPath(p, white)
        txt.textSize = r * 0.38f
        c.drawText("N", cx, cy - L - r * 0.02f + txt.textSize * 0.1f - r * 0.08f, txt)
        c.restore()
    }
}
