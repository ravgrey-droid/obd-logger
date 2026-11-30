package ua.obdlogger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Typeface
import android.view.View

/** Дорожній знак «Обмеження швидкості»: біле коло, червоне кільце, чорне число. */
class LimitSign(ctx: Context) : View(ctx) {
    var limit = 0
        set(v) { if (field != v) { field = v; invalidate() } }
    /** Позиція розрахункова (без GPS) — сіре кільце. */
    var approx = false
        set(v) { if (field != v) { field = v; invalidate() } }

    private val white = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFFFFFF.toInt(); style = Paint.Style.FILL }
    private val red = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFD32F2F.toInt(); style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFF000000.toInt()
        textAlign = Paint.Align.CENTER
        typeface = Typeface.DEFAULT_BOLD
    }

    override fun onDraw(c: Canvas) {
        if (limit <= 0) return
        val s = minOf(width, height).toFloat()
        val cx = width / 2f; val cy = height / 2f
        val ring = s * 0.12f
        red.strokeWidth = ring
        red.color = if (approx) 0xFF9E9E9E.toInt() else 0xFFD32F2F.toInt()
        c.drawCircle(cx, cy, s / 2f - ring / 2f, white)
        c.drawCircle(cx, cy, s / 2f - ring / 2f, red)
        val t = limit.toString()
        text.textSize = s * (if (t.length >= 3) 0.36f else 0.46f)
        val y = cy - (text.descent() + text.ascent()) / 2f
        c.drawText(t, cx, y, text)
    }
}
