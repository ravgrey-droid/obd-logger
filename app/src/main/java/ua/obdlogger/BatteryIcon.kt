package ua.obdlogger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** Значок акумулятора телефона, як у рядку стану: корпус, «носик», заповнення за рівнем. */
class BatteryIcon(ctx: Context) : View(ctx) {
    var level = 100
        set(v) { field = v.coerceIn(0, 100); invalidate() }
    var charging = false
        set(v) { field = v; invalidate() }
    var color = 0xFFFFFFFF.toInt()
        set(v) { field = v; invalidate() }

    private val d = ctx.resources.displayMetrics.density
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * d }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val bolt = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        val nub = 3 * d
        val body = RectF(stroke.strokeWidth, stroke.strokeWidth, w - nub - stroke.strokeWidth, h - stroke.strokeWidth)
        stroke.color = color
        c.drawRoundRect(body, 3 * d, 3 * d, stroke)
        fill.color = color
        c.drawRoundRect(RectF(body.right, h * 0.3f, w, h * 0.7f), d, d, fill)
        // Заповнення: червоне, якщо ≤ 15 %.
        val inset = 2.5f * d
        val inner = RectF(body.left + inset, body.top + inset, body.right - inset, body.bottom - inset)
        val fw = inner.width() * level / 100f
        fill.color = if (level <= 15 && !charging) 0xFFE53935.toInt() else color
        c.drawRect(RectF(inner.left, inner.top, inner.left + fw, inner.bottom), fill)
        if (charging) {
            // Блискавка поверх, контрастним кольором.
            bolt.color = if (color == 0xFF000000.toInt()) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
            val cx = body.centerX(); val cy = body.centerY(); val s = body.height() * 0.42f
            val p = android.graphics.Path().apply {
                moveTo(cx + s * 0.15f, cy - s); lineTo(cx - s * 0.45f, cy + s * 0.1f); lineTo(cx, cy + s * 0.1f)
                lineTo(cx - s * 0.15f, cy + s); lineTo(cx + s * 0.45f, cy - s * 0.1f); lineTo(cx, cy - s * 0.1f); close()
            }
            c.drawPath(p, bolt)
        }
    }
}
