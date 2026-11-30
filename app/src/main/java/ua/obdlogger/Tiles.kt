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

    init {
        val speedSize = if (big) 110f else 44f
        val otherSize = if (big) 52f else 30f
        val labelSize = if (big) 20f else 13f
        val pad = if (big) 20 else 8

        val row1 = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        speed = tile(row1, "км/год", speedSize, labelSize, pad).first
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
    fun update(fg: Int = 0xFFFFFFFF.toInt()) {
        val connected = LoggerState.connected
        val bg: Int
        val tc: Int
        if (big && connected) { bg = 0x00000000; tc = fg }
        else { bg = StateColors.bg(connected); tc = StateColors.fg(connected) }
        for (b in boxes) (b.background as GradientDrawable).setColor(bg)
        for (t in texts) t.setTextColor(tc)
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
