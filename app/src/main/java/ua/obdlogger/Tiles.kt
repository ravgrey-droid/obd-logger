package ua.obdlogger

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/**
 * «Приладова панель»: рядок 1 — швидкість, рядок 2 — оберти і витрата.
 * Колір за станом зв'язку (помаранчевий / navy). big = повноекранний режим.
 */
class Tiles(private val ctx: Context, private val big: Boolean) {
    private fun px(v: Int) = (v * ctx.resources.displayMetrics.density).toInt()

    val root = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    private val boxes = ArrayList<LinearLayout>()
    private val texts = ArrayList<TextView>()
    private val speed: TextView
    private val rpm: TextView
    private val fuel: TextView
    private val fuelLabel: TextView
    /** Знак ліміту в плитці швидкості (у повноекранній панелі ховається — там свій угорі). */
    val sign: LimitSign
    private val cam: TextView

    init {
        val speedSize = if (big) 110f else 44f
        val otherSize = if (big) 52f else 30f
        val labelSize = if (big) 20f else 13f
        val pad = if (big) 20 else 8

        val row1 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        speed = tile(row1, "км/год", speedSize, labelSize, pad).first
        // Плитка швидкості: знак ліміту в лівому верхньому куті + рядок про камеру.
        val speedBox = boxes.last()
        row1.removeView(speedBox)
        cam = TextView(ctx).apply { textSize = labelSize; gravity = Gravity.CENTER; visibility = android.view.View.GONE }
        speedBox.addView(cam)
        texts.add(cam)
        val frame = android.widget.FrameLayout(ctx)
        frame.addView(speedBox, android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT, android.widget.FrameLayout.LayoutParams.WRAP_CONTENT))
        val signSize = if (big) 110 else 46
        sign = LimitSign(ctx)
        frame.addView(sign, android.widget.FrameLayout.LayoutParams(px(signSize), px(signSize)).apply {
            gravity = Gravity.TOP or Gravity.START
            setMargins(px(10), px(10), 0, 0)
        })
        row1.addView(frame, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(px(4), px(4), px(4), px(4))
        })
        (speedBox.layoutParams as android.widget.FrameLayout.LayoutParams).setMargins(0, 0, 0, 0)
        root.addView(row1)

        val row2 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        rpm = tile(row2, "об/хв", otherSize, labelSize, pad).first
        tile(row2, "л/год", otherSize, labelSize, pad).also { fuel = it.first; fuelLabel = it.second }
        root.addView(row2)
    }

    private fun tile(parent: LinearLayout, label: String, valueSize: Float, labelSize: Float, pad: Int): Pair<TextView, TextView> {
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(px(4), px(pad), px(4), px(pad))
            background = GradientDrawable().apply {
                cornerRadius = px(14).toFloat()
                setColor(StateColors.ORANGE)
            }
        }
        val value = TextView(ctx).apply {
            text = "—"; textSize = valueSize; setTypeface(typeface, Typeface.BOLD); gravity = Gravity.CENTER
            maxLines = 1   // показник завжди в одному рядку
        }
        val lbl = TextView(ctx).apply { text = label; textSize = labelSize; gravity = Gravity.CENTER }
        box.addView(value); box.addView(lbl)
        boxes.add(box); texts.add(value); texts.add(lbl)
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(px(4), px(4), px(4), px(4))
        }
        parent.addView(box, lp)
        return value to lbl
    }

    /**
     * Викликати раз на секунду.
     * Звичайний режим: помаранчевий (немає зв'язку) / navy (зв'язок).
     * Повноекранний: без зв'язку — помаранчевий; зі зв'язком — без фону, текст fg (білий за замовчуванням).
     */
    /** Довге натискання на показник — його пояснення. */
    fun hints(a: android.app.Activity, onClick: () -> Unit) {
        // Плитки з довгим натисканням перехоплюють дотики — звичайне натискання теж вішаємо на них.
        fun on(v: android.view.View, title: String, text: String) {
            v.setOnLongClickListener { Hints.one(a, title, text); true }
            v.setOnClickListener { onClick() }
        }
        if (boxes.size >= 3) {
            on(boxes[0], "Швидкість, км/год", Hints.H_SPEED)
            on(boxes[1], "Оберти, об/хв", Hints.H_RPM)
            on(boxes[2], "Витрата ≈", Hints.H_FUEL)
        }
        on(sign, "Знак ліміту", Hints.H_LIMIT)
        on(cam, "Камера 📷", Hints.H_CAM)
    }

    fun update(fg: Int = 0xFFFFFFFF.toInt()) {
        val connected = LoggerState.connected
        val bg: Int
        val tc: Int
        if (big && connected) { bg = 0x00000000; tc = fg }
        else { bg = StateColors.bg(connected); tc = StateColors.fg(connected) }
        for (b in boxes) (b.background as GradientDrawable).setColor(bg)
        for (t in texts) t.setTextColor(tc)
        // Ліміт і камера (з GPS і карти).
        sign.limit = if (LoggerState.gpsOn) LoggerState.limit else 0
        sign.approx = LoggerState.posSrc != "gps"
        val cd = LoggerState.camDist
        if (LoggerState.gpsOn && cd >= 0) {
            cam.visibility = android.view.View.VISIBLE
            cam.text = "📷 " + (if (cd >= 1000) String.format(Locale.US, "%.1f км", cd / 1000.0) else "$cd м") +
                (if (LoggerState.camLimit > 0) " · ${LoggerState.camLimit}" else "")
        } else {
            cam.visibility = android.view.View.GONE
        }

        val v = LoggerState.values
        if (v == null) {
            speed.text = "—"; rpm.text = "—"; fuel.text = "—"; fuelLabel.text = "л/год"
            return
        }
        val sp = Fuel.speed(v)
        val r = Fuel.rpm(v)
        speed.text = if (sp.isNaN()) "—" else String.format(Locale.US, "%.0f", sp)
        rpm.text = if (r.isNaN()) "—" else String.format(Locale.US, "%.0f", r)
        val lph = Fuel.litersPerHour(v)
        when {
            lph == null -> { fuel.text = "—"; fuelLabel.text = "л/год" }
            !sp.isNaN() && sp >= 5 -> {
                fuel.text = String.format(Locale.US, "%.1f", lph * 100.0 / sp); fuelLabel.text = "л/100 км ≈"
            }
            else -> { fuel.text = String.format(Locale.US, "%.1f", lph); fuelLabel.text = "л/год ≈" }
        }
    }
}
