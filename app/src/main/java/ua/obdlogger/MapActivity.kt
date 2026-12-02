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
 * Повноекранна мапа (з повноекранної панелі, кнопка «🗺») — за затвердженим макетом «6. Мапа» (зб. 19).
 * Угорі: «☰», знак ліміту, швидкість, «✕». Під смугою ліворуч — «⚠» і дрібно заряд телефона;
 * праворуч — компас, «◎» («де я»), три кнопки масштабу (200 м / 500 м / 2 км).
 * Унизу: плашка камери (лише коли камера ближче 800 м) і рядок стану GPS (лише показ).
 * Рамка 12 dp — лише коли спрацювало попередження про перевищення.
 */
class MapActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var root: FrameLayout
    private lateinit var map: MapView
    private lateinit var sign: LimitSign
    private lateinit var speed: TextView
    private lateinit var camBox: LinearLayout
    private lateinit var camText: TextView
    private lateinit var camSign: LimitSign
    private lateinit var info: TextView
    private lateinit var recenter: TextView
    private lateinit var pauseBtn: TextView
    private lateinit var battText: TextView
    private lateinit var battIcon: BatteryIcon
    private val zoomBtns = ArrayList<TextView>()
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

    private fun lp(w: Int, h: Int, gravity: Int, l: Int = 0, t: Int = 0, r: Int = 0, b: Int = 0) =
        FrameLayout.LayoutParams(w, h, gravity).apply { setMargins(l, t, r, b) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = Prefs(this)

        root = FrameLayout(this).apply { setBackgroundColor(0xFF000000.toInt()) }
        map = MapView(this)
        if (prefs.mapNorthUp) map.rotMode = MapView.Rot.NORTH
        root.addView(map, FrameLayout.LayoutParams(-1, -1))

        // Верхня смуга: «☰», знак ліміту, швидкість, «✕».
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(px(10), px(10), px(10), px(10))
            background = GradientDrawable().apply { setColor(0xCC000000.toInt()); cornerRadius = px(20).toFloat() }
        }
        bar.addView(circle("☰", 22f) { menu() }.apply { contentDescription = "Меню" }, LinearLayout.LayoutParams(px(52), px(52)))
        bar.addView(View(this), LinearLayout.LayoutParams(px(10), 1))
        sign = LimitSign(this)
        bar.addView(sign, LinearLayout.LayoutParams(px(56), px(56)))
        speed = StrokeText(this).apply {
            textSize = 34f; setTypeface(typeface, Typeface.BOLD); setTextColor(0xFFFFFFFF.toInt()); maxLines = 1
            stroke = px(3).toFloat()
            setPadding(px(10), 0, px(10), 0)
        }
        bar.addView(View(this), LinearLayout.LayoutParams(px(8), 1))
        bar.addView(speed, LinearLayout.LayoutParams(-2, -2))
        bar.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        bar.addView(circle("✕", 24f) { finish() }.apply { contentDescription = "До панелі" }, LinearLayout.LayoutParams(px(52), px(52)))
        root.addView(bar, lp(-1, -2, Gravity.TOP, px(8), px(8), px(8)))

        // Під смугою ліворуч: «⚠» і дрібно заряд телефона.
        root.addView(circle("⚠", 24f) {
            Events.mark(this)
            Toast.makeText(this, "⚠ Подію зафіксовано", Toast.LENGTH_SHORT).show()
        }.apply { contentDescription = "Проблема" }, lp(px(60), px(60), Gravity.TOP or Gravity.START, px(14), px(96)))
        val batt = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(px(8), px(4), px(8), px(4))
            background = GradientDrawable().apply { setColor(0x99000000.toInt()); cornerRadius = px(10).toFloat() }
        }
        // Годинник перед зарядом (зб. 25, макет 6).
        batt.addView(android.widget.TextClock(this).apply {
            format24Hour = "HH:mm"; format12Hour = "HH:mm"
            textSize = 12f; setTypeface(typeface, android.graphics.Typeface.BOLD); setTextColor(0xFFFFFFFF.toInt())
            setPadding(0, 0, px(6), 0)
        })
        battText = TextView(this).apply { textSize = 12f; setTextColor(0xFFDDDDDD.toInt()); setPadding(0, 0, px(5), 0) }
        battIcon = BatteryIcon(this)
        batt.addView(battText); batt.addView(battIcon, LinearLayout.LayoutParams(px(22), px(11)))
        root.addView(batt, lp(-2, -2, Gravity.TOP or Gravity.START, px(84), px(114)))

        // Тестовий режим (імітація): під «⚠» — пауза / продовжити.
        pauseBtn = circle("⏸", 22f) {
            Sim.togglePause()
            refresh()
        }.apply { contentDescription = "Пауза імітації" }
        root.addView(pauseBtn, lp(px(60), px(60), Gravity.TOP or Gravity.START, px(14), px(168)))

        // Праворуч: компас, «◎», масштаб.
        val compass = Compass(this)
        compass.setOnClickListener {
            val m = map.cycleRotation()
            prefs.mapNorthUp = m == MapView.Rot.NORTH
            Toast.makeText(this, if (m == MapView.Rot.NORTH) "Північ угорі" else "Мапа повертається за курсом", Toast.LENGTH_SHORT).show()
        }
        root.addView(compass, lp(px(52), px(52), Gravity.TOP or Gravity.END, 0, px(96), px(16)))
        map.onFrame = { compass.bearing = map.bearing; compass.mode = map.rotMode }

        // «Де я» — значок-приціл як на макеті 6 (зб. 24): коло, точка в центрі, 4 риски назовні.
        val aim = AimDrawable(resources.displayMetrics.density)
        recenter = circle("", 26f) { map.recenter() }.apply { contentDescription = "Де я"; foreground = aim }
        root.addView(recenter, lp(px(52), px(52), Gravity.TOP or Gravity.END, 0, px(158), px(16)))
        // Видно завжди; коли мапа не стежить за позицією — блакитний.
        map.onFollowChanged = { f -> aim.color = if (f) 0xFFFFFFFF.toInt() else 0xFF29B6F6.toInt(); recenter.invalidate() }

        val zoom = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        for ((i, z) in MapView.ZOOMS.withIndex()) {
            val b = TextView(this).apply {
                text = if (z >= 1000) "${z / 1000} км" else "$z м"
                textSize = 13f; gravity = Gravity.CENTER; setTextColor(0xFFFFFFFF.toInt())
                contentDescription = "Масштаб $text"
                isClickable = true
                setOnClickListener { map.setZoomPreset(i) }
            }
            zoomBtns.add(b)
            zoom.addView(b, LinearLayout.LayoutParams(px(52), px(44)).apply { topMargin = if (i > 0) px(8) else 0 })
        }
        root.addView(zoom, lp(-2, -2, Gravity.TOP or Gravity.END, 0, px(220), px(16)))
        map.onZoomPresetChanged = { paintZoom() }
        paintZoom()

        // Унизу: плашка камери (над рядком GPS) і рядок стану GPS.
        info = TextView(this).apply {
            textSize = 12f; setTextColor(0xFFFFFFFF.toInt())
            setPadding(px(10), px(8), px(10), px(8))
            background = GradientDrawable().apply { setColor(0xB3000000.toInt()); cornerRadius = px(12).toFloat() }
        }
        root.addView(info, lp(-1, -2, Gravity.BOTTOM, px(12), 0, px(12), px(34)))

        camBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(px(12), px(8), px(12), px(8))
            background = GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt()); cornerRadius = px(14).toFloat(); setStroke(px(3), 0xFFD32F2F.toInt())
            }
            visibility = View.GONE
        }
        camText = TextView(this).apply {
            textSize = 22f; setTypeface(typeface, Typeface.BOLD); setTextColor(0xFF111111.toInt())
        }
        camSign = LimitSign(this)
        camBox.addView(camText, LinearLayout.LayoutParams(0, -2, 1f))
        camBox.addView(camSign, LinearLayout.LayoutParams(px(44), px(44)))
        root.addView(camBox, lp(-1, -2, Gravity.BOTTOM, px(12), 0, px(12), px(90)))

        setContentView(root)
        hideSystemBars()
    }

    private fun paintZoom() {
        for ((i, b) in zoomBtns.withIndex()) {
            val on = i == map.zoomPreset
            b.background = GradientDrawable().apply {
                setColor(0xE6303030.toInt()); cornerRadius = px(14).toFloat()
                setStroke(px(if (on) 3 else 2), if (on) 0xFF29B6F6.toInt() else 0xFFBBBBBB.toInt())
            }
        }
    }

    /** Меню «☰»: Легенда, Інформація, Скинути GPS. */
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
        item("Інформація: GPS, позиція, ліміт\n(поточні значення і пояснення)", 0xFF1565C0.toInt()) { infoDialog() }
        item("Скинути GPS\n(якщо позиція не відновилась після глушіння / підміни)", 0xFF5A5A5A.toInt()) {
            val g = Gps.current
            if (g != null) g.resetAgps("вручну") else Gps.resetAgpsNow(this)
            Toast.makeText(this, "GPS скинуто: приймач шукає супутники заново (1–3 хв просто неба; з інтернетом швидше)", Toast.LENGTH_LONG).show()
        }
        dlg.show()
    }

    /** «Інформація»: поточні GPS, позиція, ліміт — і пояснення до них. */
    private fun infoDialog() {
        val now = buildString {
            append(LoggerState.gpsStatus.ifEmpty { "GPS вимкнено" })
            append("\nПозиція: ").append(when (LoggerState.posSrc) {
                "gps" -> "GPS"
                "dr" -> String.format(Locale.US, "розрахунок без GPS, ±%.0f м", LoggerState.posErr)
                "net" -> String.format(Locale.US, "мережа, ±%.0f м", LoggerState.posErr)
                else -> "невідома"
            })
            if (LoggerState.gpsSpoof) append(" · ⚠ схоже на підміну GPS")
            append("\nЛіміт: ").append(if (LoggerState.limit > 0) "${LoggerState.limit} км/год" else "—")
            append(when (LoggerState.limitSrc) {
                1 -> " (знак на карті)"; 2 -> " (зона на карті)"; 3 -> " (правило ПДР)"; 4 -> " (приблизно, мережа)"; else -> ""
            })
            if (LoggerState.camDist >= 0) append("\nКамера: ${LoggerState.camDist} м" + if (LoggerState.camLimit > 0) " · ${LoggerState.camLimit}" else "")
            append("\nГолос: ").append(Voice.note.ifEmpty { "готується…" })
        }
        Hints.show(this, "GPS, позиція, ліміт",
            listOf("Зараз" to now) +
                Hints.EXCHANGE.filter { (k, _) -> k.startsWith("GPS") || k.startsWith("Супутники") || k.startsWith("Сигнал") || k.startsWith("Позиція") || k.startsWith("Схоже") || k.startsWith("Ліміт") })
    }

    /** Легенда: 4 градації ліміту + слід, камера, позиція, відкинутий GPS. */
    private fun legend() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(px(24), px(12), px(24), px(12))
            setBackgroundColor(0xFF101418.toInt())
        }
        fun row(color: Int, sym: String, label: String, size: Float = 16f) = box.addView(TextView(this).apply {
            text = "$sym  $label"; textSize = size; setPadding(0, px(5), 0, px(5))
            setTextColor(color)
        })
        for ((label, ci) in MapView.LEGEND) row(MapView.legendColor(ci), "▬▬", label, 17f)
        box.addView(View(this).apply { setBackgroundColor(0xFF3A3F47.toInt()) },
            LinearLayout.LayoutParams(-1, px(1)).apply { topMargin = px(6); bottomMargin = px(6) })
        row(0xFF29B6F6.toInt(), "▬▬", "пройдений шлях (GPS)", 15f)
        row(0xFF9E9E9E.toInt(), "▬▬", "пройдений шлях (розрахунок без GPS)", 15f)
        row(0xFFFFFFFF.toInt(), "◉", "камера контролю швидкості", 15f)
        row(0xFFFFFFFF.toInt(), "▲", "ваша позиція (GPS)", 15f)
        row(0xFFBDBDBD.toInt(), "▲", "позиція без GPS (коло — похибка)", 15f)
        row(0xFFFF5252.toInt(), "✕", "відкинутий GPS (схоже на підміну)", 15f)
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
        speed.text = if (shown.isNaN()) "—" else String.format(Locale.US, "%.0f", shown)

        val lim = if (LoggerState.gpsOn) LoggerState.limit else 0
        sign.limit = lim
        sign.approx = LoggerState.posSrc != "gps"

        // Плашка камери — лише коли камера попереду ближче 800 м.
        val cd = LoggerState.camDist
        if (LoggerState.gpsOn && cd in 0..800) {
            camText.text = "📷 Камера $cd м"
            camSign.limit = LoggerState.camLimit
            camSign.visibility = if (LoggerState.camLimit > 0) View.VISIBLE else View.GONE
            camBox.visibility = View.VISIBLE
        } else camBox.visibility = View.GONE

        // Рамка 12 dp — лише коли спрацювало попередження про перевищення.
        var bg = 0
        if (prefs.speedHighlight) bg = StateColors.overLimit(shown, lim, prefs.warnYellow, prefs.warnRed)
        val m = if (bg != 0) px(12) else 0
        (map.layoutParams as FrameLayout.LayoutParams).let {
            if (it.leftMargin != m) { it.setMargins(m, m, m, m); map.layoutParams = it }
        }
        root.setBackgroundColor(if (bg != 0) bg else 0xFF000000.toInt())
        // Фон поточної швидкості — колір перевищення (текст білий з чорною межею).
        speed.background = if (bg != 0) GradientDrawable().apply { setColor(bg); cornerRadius = px(10).toFloat() } else null

        pauseBtn.visibility = if (Sim.on) View.VISIBLE else View.GONE
        pauseBtn.text = if (Sim.paused) "▶" else "⏸"
        pauseBtn.contentDescription = if (Sim.paused) "Продовжити імітацію" else "Пауза імітації"
        (pauseBtn.background as? GradientDrawable)?.setColor(if (Sim.paused) 0xFFF57C00.toInt() else 0xFF5A5A5A.toInt())

        // Заряд телефона.
        val bi = registerReceiver(null, android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED))
        if (bi != null) {
            val lvl = bi.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1)
            val sc = bi.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100)
            val st = bi.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1)
            if (lvl >= 0 && sc > 0) {
                val pct = lvl * 100 / sc
                battText.text = "$pct%"
                battIcon.color = 0xFFDDDDDD.toInt(); battIcon.level = pct; battIcon.charging = st == android.os.BatteryManager.BATTERY_STATUS_CHARGING || st == android.os.BatteryManager.BATTERY_STATUS_FULL
            }
        }

        // Рядок стану GPS — лише показ.
        info.text = when {
            Sim.on -> "🧪 ${if (Sim.paused) "ПАУЗА · " else ""}${Sim.phaseName}\n" + LoggerState.gpsStatus +
                (if (LoggerState.posSrc == "dr") String.format(Locale.US, " · розрахунок ±%.0f м", LoggerState.posErr) else "") +
                (if (LoggerState.gpsSpoof) " · ⚠ схоже на підміну GPS" else "")
            TestGps.on -> "🧪 Тест без авто: " + LoggerState.gpsStatus +
                (if (LoggerState.posSrc == "net") String.format(Locale.US, " · позиція з мережі ±%.0f м", LoggerState.posErr) else "")
            !prefs.gpsEnabled -> "GPS вимкнено (Налаштування → GPS)"
            !LoggerState.gpsOn -> "GPS увімкнеться разом зі зв'язком з авто"
            else -> buildString {
                append(when (LoggerState.posSrc) {
                    "gps" -> LoggerState.gpsStatus
                    "dr" -> String.format(Locale.US, "Без GPS: розрахунок ±%.0f м", LoggerState.posErr)
                    "net" -> String.format(Locale.US, "Позиція з мережі ±%.0f м", LoggerState.posErr)
                    else -> LoggerState.gpsStatus
                })
                if (LoggerState.gpsSpoof) append(" · ⚠ схоже на підміну GPS")
            }
        }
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


/** Текст з чорною межею — читається на будь-якому фоні (жовтому, червоному, мапі). */
class StrokeText(ctx: android.content.Context) : TextView(ctx) {
    var stroke = 6f
    override fun onDraw(canvas: android.graphics.Canvas) {
        val l = layout
        if (l != null && stroke > 0f) {
            // Спершу контур чорним (той самий Layout), потім звичайний текст поверх.
            val p = paint
            val c = p.color
            p.style = android.graphics.Paint.Style.STROKE
            p.strokeWidth = stroke
            p.strokeJoin = android.graphics.Paint.Join.ROUND
            p.color = 0xFF000000.toInt()
            canvas.save()
            canvas.translate(compoundPaddingLeft.toFloat(), extendedPaddingTop.toFloat())
            l.draw(canvas)
            canvas.restore()
            p.style = android.graphics.Paint.Style.FILL
            p.color = c
        }
        super.onDraw(canvas)
    }
}


/** Значок «де я» (макет 6): у полі 24×24 — коло r 7, точка r 2.5, риски 1–5 і 19–23; розмір 28 dp по центру. */
class AimDrawable(private val dens: Float) : android.graphics.drawable.Drawable() {
    var color = 0xFFFFFFFF.toInt()
    private val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
    override fun draw(c: android.graphics.Canvas) {
        val b = bounds
        val s = 28 * dens / 24f
        val cx = b.exactCenterX(); val cy = b.exactCenterY()
        p.color = color
        p.style = android.graphics.Paint.Style.STROKE; p.strokeWidth = 2 * s; p.strokeCap = android.graphics.Paint.Cap.BUTT
        c.drawCircle(cx, cy, 7 * s, p)
        c.drawLine(cx, cy - 11 * s, cx, cy - 7 * s, p); c.drawLine(cx, cy + 7 * s, cx, cy + 11 * s, p)
        c.drawLine(cx - 11 * s, cy, cx - 7 * s, cy, p); c.drawLine(cx + 7 * s, cy, cx + 11 * s, cy, p)
        p.style = android.graphics.Paint.Style.FILL
        c.drawCircle(cx, cy, 2.5f * s + s, p)
    }
    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java")
    override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
