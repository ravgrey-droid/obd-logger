package ua.obdlogger

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.hypot
import kotlin.math.sqrt

/** Слід за останні 10 хв (позиції з GPS і розрахунку). */
object Track {
    private const val N = 600
    private val la = DoubleArray(N); private val lo = DoubleArray(N); private val gps = BooleanArray(N)
    private var head = 0; private var size = 0

    @Synchronized fun add(lat: Double, lon: Double, fromGps: Boolean) {
        la[head] = lat; lo[head] = lon; gps[head] = fromGps
        head = (head + 1) % N; if (size < N) size++
    }
    @Synchronized fun clear() { size = 0; head = 0 }
    /** Від найстарішої до найновішої. */
    @Synchronized fun forEach(f: (Double, Double, Boolean) -> Unit) {
        for (k in 0 until size) { val i = (head - size + k + N) % N; f(la[i], lo[i], gps[i]) }
    }
}

/**
 * Схематична мапа з карти лімітів: дороги кольором за лімітом (тег/зона з карти),
 * сірі — ліміту на карті немає (діє правило ПДР); камери; слід; позиція — стрілка.
 * Режим «стежити»: позиція в центрі трохи нижче середини, мапа повернута за курсом.
 * Перетягування — вільний огляд (північ угорі); кнопка «◎» в активності повертає стеження.
 */
class MapView(ctx: Context) : View(ctx) {

    private val dens = resources.displayMetrics.density
    /** Метрів на піксель. */
    var mpp = 2.5
    var follow = true
        set(v) { field = v; onFollowChanged?.invoke(v); invalidate() }
    var onFollowChanged: ((Boolean) -> Unit)? = null

    /** Орієнтація: за курсом (як у навігаторі), північ угорі, вільна (повернута двома пальцями). */
    enum class Rot { HEADING, NORTH, FREE }
    var rotMode = Rot.HEADING
        set(v) { field = v; if (v == Rot.NORTH) bearing = 0.0; invalidate() }
    /** Куди дивиться верх мапи, градуси (0 — північ). */
    var bearing = 0.0
        private set
    private var prePanMode: Rot? = null

    /** «◎»: знову стежити за позицією; орієнтація — як була до перетягування. */
    fun recenter() {
        prePanMode?.let { rotMode = it }; prePanMode = null
        follow = true
    }

    /** Кнопка компаса: за курсом → північ угорі → за курсом; з вільної — північ. */
    fun cycleRotation(): Rot {
        prePanMode = null
        rotMode = if (rotMode == Rot.NORTH) Rot.HEADING else Rot.NORTH
        return rotMode
    }

    /** Викликається на кожному кадрі (для компаса). */
    var onFrame: (() -> Unit)? = null
    private var cLat = Double.NaN; private var cLon = Double.NaN

    // Плавний рух: між оновленнями (раз на секунду) позиція прогнозується за швидкістю і курсом,
    // а показана позиція м'яко підтягується до прогнозу (без ривків при новій точці).
    private var sLat = Double.NaN; private var sLon = Double.NaN; private var sHead = Double.NaN
    private var lastHead = Double.NaN
    private var lastFrame = 0L
    private var lastPosT = 0L

    private fun smooth() {
        val now = System.currentTimeMillis()
        val dtF = if (lastFrame == 0L) 1.0 else ((now - lastFrame) / 1000.0).coerceIn(0.0, 1.0)
        lastFrame = now
        val pLat = LoggerState.posLat; val pLon = LoggerState.posLon
        if (pLat.isNaN()) { sLat = Double.NaN; sLon = Double.NaN; return }
        val h = LoggerState.posHeading
        if (!h.isNaN()) lastHead = h
        // Швидкість: OBD (якщо є зв'язок), інакше GPS.
        val v = LoggerState.values?.takeIf { LoggerState.connected }?.let { Fuel.speed(it) }
            ?.takeIf { !it.isNaN() } ?: LoggerState.gpsSpeed
        var tLat = pLat; var tLon = pLon
        if (!v.isNaN() && v > 2 && !lastHead.isNaN()) {
            val dt = ((now - LoggerState.posT) / 1000.0).coerceIn(0.0, 1.5)
            val m = v / 3.6 * dt
            val r = Math.toRadians(lastHead)
            tLat += m * cos(r) / 110540.0
            tLon += m * kotlin.math.sin(r) / (111320.0 * cos(Math.toRadians(pLat)))
        }
        val k = 1 - kotlin.math.exp(-dtF / 0.35)
        if (sLat.isNaN() || Nav.dist(sLat, sLon, tLat, tLon) > 300) { sLat = tLat; sLon = tLon }
        else { sLat += (tLat - sLat) * k; sLon += (tLon - sLon) * k }
        if (!lastHead.isNaN()) {
            sHead = if (sHead.isNaN()) lastHead
            else (sHead + Nav.signedDiff(sHead, lastHead) * (1 - kotlin.math.exp(-dtF / 0.4)) + 360) % 360
        }
        lastPosT = LoggerState.posT
    }

    private val anim = object : Runnable {
        override fun run() { invalidate(); if (isAttachedToWindow) postDelayed(this, 50) }
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); post(anim) }
    override fun onDetachedFromWindow() { removeCallbacks(anim); super.onDetachedFromWindow() }

    private val road = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; style = Paint.Style.STROKE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFDDDDDD.toInt(); textSize = 13 * dens }
    private val path = Path()

    // Буфери ліній за кольором/товщиною: ключ = індекс стилю.
    private val styles = 3 * COLORS.size
    private val buf = Array(styles) { FloatArray(4096) }
    private val bufN = IntArray(styles)

    companion object {
        // 4 градації ліміту (макет «7a. Легенда», зб. 19). Дороги без ліміту на карті — за правилом ПДР.
        private val COLORS = intArrayOf(
            0xFF66BB6A.toInt(), // до 50
            0xFFFFEE58.toInt(), // 70
            0xFFFFA726.toInt(), // 90
            0xFFEF5350.toInt(), // 110 і більше
            0xFF9E9E9E.toInt(), // менше 50: двори, житлові зони (зб. 23)
        )
        fun colorIdx(lim: Int): Int = when { lim < 50 -> 4; lim <= 50 -> 0; lim <= 70 -> 1; lim <= 90 -> 2; else -> 3 }
        val LEGEND = listOf("менше 50 (двори, житлові зони)" to 4, "50 км/год" to 0, "70 км/год" to 1, "90 км/год" to 2, "110 км/год і більше" to 3)
        /** Кнопки масштабу: ширина екрана ≈ стільки метрів. */
        val ZOOMS = intArrayOf(200, 500, 2000)
        fun legendColor(i: Int) = COLORS[i]
    }

    /** Активна кнопка масштабу (індекс у ZOOMS) або -1 — масштаб змінено пальцями. */
    var zoomPreset = 1
        private set
    var onZoomPresetChanged: (() -> Unit)? = null
    private var zoomAnim: android.animation.ValueAnimator? = null

    /** Кнопка масштабу: плавний перехід ~350 мс (зб. 23), рівномірний у логарифмі масштабу. */
    fun setZoomPreset(i: Int) {
        zoomPreset = i
        onZoomPresetChanged?.invoke()
        if (width <= 0) return
        val to = (ZOOMS[i].toDouble() / width).coerceIn(0.1, 20.0)
        val from = mpp
        zoomAnim?.cancel()
        if (abs(ln(to / from)) < 0.01) { mpp = to; invalidate(); return }
        zoomAnim = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 350
            interpolator = android.view.animation.DecelerateInterpolator()
            addUpdateListener { a ->
                if (zoomPreset != i) { cancel(); return@addUpdateListener }
                val f = a.animatedValue as Float
                mpp = exp(ln(from) + (ln(to) - ln(from)) * f)
                invalidate()
            }
            start()
        }
    }
    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        if (zoomPreset >= 0 && w > 0) mpp = (ZOOMS[zoomPreset].toDouble() / w).coerceIn(0.1, 20.0)
    }

    // Ліміт для кольору дороги: з карти, а без нього — за правилом ПДР (кеш по дорогах).
    private var effData: SpeedMap.Data? = null
    private var eff = ByteArray(0)
    private fun effLimit(d: SpeedMap.Data, r: Int): Int {
        if (effData !== d) { effData = d; eff = ByteArray(d.cls.size) }
        val c = eff[r].toInt() and 0xFF
        if (c != 0) return c
        val lim = d.lim[r].toInt() and 0xFF
        val v = if (lim > 0 && d.src[r].toInt() != 0) lim else when (d.cls[r].toInt()) {
            1, 2 -> 130
            13, SpeedMap.CLS_SERVICE -> 20
            else -> {
                val p = (d.start[r] + d.start[r + 1]) / 2
                if (SpeedMap.inSettlement(d, d.lat[p], d.lon[p])) 50 else 90
            }
        }
        eff[r] = v.toByte()
        return v
    }

    private val scaleDet = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(det: ScaleGestureDetector): Boolean {
            zoomAnim?.cancel()
            mpp = (mpp / det.scaleFactor).coerceIn(0.1, 20.0)
            if (zoomPreset != -1) { zoomPreset = -1; onZoomPresetChanged?.invoke() }
            invalidate(); return true
        }
    })
    private var lastX = 0f; private var lastY = 0f; private var dragging = false
    private var lastAng = Double.NaN; private var rotAcc = 0.0; private var rotating = false

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaleDet.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> { lastX = e.x; lastY = e.y; dragging = false }
            MotionEvent.ACTION_POINTER_DOWN -> { lastAng = Double.NaN; rotAcc = 0.0; rotating = false }
            MotionEvent.ACTION_POINTER_UP -> {
                lastAng = Double.NaN
                // Після двох пальців — продовжити перетягування від пальця, що лишився.
                val i = if (e.actionIndex == 0) 1 else 0
                if (i < e.pointerCount) { lastX = e.getX(i); lastY = e.getY(i) }
            }
            MotionEvent.ACTION_MOVE -> if (e.pointerCount >= 2) {
                // Поворот двома пальцями.
                val a = Math.toDegrees(kotlin.math.atan2((e.getY(1) - e.getY(0)).toDouble(), (e.getX(1) - e.getX(0)).toDouble()))
                if (!lastAng.isNaN()) {
                    val da = Nav.signedDiff(lastAng, a)
                    if (!rotating) { rotAcc += da; if (abs(rotAcc) > 12) {
                        rotating = true
                        if (rotMode != Rot.FREE) prePanMode = rotMode
                        rotMode = Rot.FREE
                    } }
                    else { bearing = (bearing - da + 360) % 360; invalidate() }
                }
                lastAng = a
            } else if (!scaleDet.isInProgress && e.pointerCount == 1) {
                val dx = e.x - lastX; val dy = e.y - lastY
                if (!dragging && hypot(dx, dy) > 12 * dens) dragging = true
                if (dragging) {
                    if (follow) {
                        // Перехід у вільний огляд: центр там, де була позиція.
                        cLat = sLat; cLon = sLon
                        if (cLat.isNaN()) return true
                        follow = false
                    }
                    // Зсув екрана → зсув на мапі з урахуванням повороту.
                    if (rotMode == Rot.HEADING) { prePanMode = Rot.HEADING; rotMode = Rot.FREE }
                    follow = false
                    val b = Math.toRadians(bearing)
                    val mx = dx * cos(b) - dy * kotlin.math.sin(b)
                    val my = dx * kotlin.math.sin(b) + dy * cos(b)
                    cLat += my * mpp / 110540.0
                    cLon -= mx * mpp / (111320.0 * cos(Math.toRadians(cLat)))
                    lastX = e.x; lastY = e.y
                    invalidate()
                }
            }
        }
        return true
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(0xFF101418.toInt())
        smooth()
        val pLat = sLat; val pLon = sLon
        val pHead = sHead
        val w = width.toFloat(); val h = height.toFloat()
        val cx: Float; val cy: Float
        val rot: Float
        if (follow) {
            if (pLat.isNaN()) {
                if (cLat.isNaN()) { msg(c, "Позиція невідома — чекаю GPS"); return }
            } else { cLat = pLat; cLon = pLon }
        } else {
            if (cLat.isNaN()) { msg(c, "Позиція невідома"); return }
        }
        cx = w / 2; cy = h * 0.62f
        if (rotMode == Rot.HEADING && !pHead.isNaN()) bearing = pHead
        if (rotMode == Rot.NORTH) bearing = 0.0
        rot = -bearing.toFloat()
        onFrame?.invoke()
        val d = SpeedMap.data
        val kx = 111320.0 * cos(Math.toRadians(cLat))
        val ky = 110540.0
        fun sx(lon: Double) = (cx + (lon - cLon) * kx / mpp).toFloat()
        fun sy(lat: Double) = (cy - (lat - cLat) * ky / mpp).toFloat()

        c.save()
        c.rotate(rot, cx, cy)

        if (d == null) {
            drawMe(c, cx, cy, rot, pLat, pLon, pHead, ::sx, ::sy)
            msg(c, "Карту лімітів не завантажено"); return
        }
        // Видима область (з запасом на поворот).
        val r = hypot(w.toDouble(), h.toDouble()) * mpp
        val dLa = r / ky; val dLo = r / kx
        val minLa = ((cLat - dLa) * 1e5).toInt(); val maxLa = ((cLat + dLa) * 1e5).toInt()
        val minLo = ((cLon - dLo) * 1e5).toInt(); val maxLo = ((cLon + dLo) * 1e5).toInt()
        java.util.Arrays.fill(bufN, 0)
        val showMinor = mpp < 8.0
        var lastS = -1; var road0 = -1; var roadEnd = -1; var style = 0
        SpeedMap.forSegments(d, minLa, minLo, maxLa, maxLo) { s ->
            if (s == lastS) return@forSegments
            lastS = s
            if (s < road0 || s + 1 >= roadEnd) {
                val ri = SpeedMap.roadOf(d, s)
                road0 = d.start[ri]; roadEnd = d.start[ri + 1]
                val cls = d.cls[ri].toInt()
                val wIdx = when { cls <= 6 -> 2; cls <= 10 -> 1; else -> 0 }
                style = if (!showMinor && wIdx == 0) -1
                    else wIdx * COLORS.size + colorIdx(effLimit(d, ri))
            }
            if (style < 0) return@forSegments
            var a = buf[style]; var n = bufN[style]
            if (n + 4 > a.size) { a = a.copyOf(a.size * 2); buf[style] = a }
            a[n] = sx(d.lon[s] / 1e5); a[n + 1] = sy(d.lat[s] / 1e5)
            a[n + 2] = sx(d.lon[s + 1] / 1e5); a[n + 3] = sy(d.lat[s + 1] / 1e5)
            bufN[style] = n + 4
        }
        val base = (1.0 / sqrt(mpp / 2.5)).coerceIn(0.5, 1.6).toFloat()
        for (wIdx in 0..2) for (ci in COLORS.indices) {
            val st = wIdx * COLORS.size + ci
            if (bufN[st] == 0) continue
            road.color = COLORS[ci]
            road.strokeWidth = dens * base * when (wIdx) { 2 -> 6f; 1 -> 4f; else -> 2.2f }
            c.drawLines(buf[st], 0, bufN[st], road)
        }

        // Камери.
        fill.color = 0xFFFFFFFF.toInt()
        stroke.color = 0xFFD32F2F.toInt(); stroke.strokeWidth = 3 * dens
        for (cam in d.cams) {
            if (abs(cam.lat - cLat) > dLa || abs(cam.lon - cLon) > dLo) continue
            val x = sx(cam.lon); val y = sy(cam.lat)
            c.drawCircle(x, y, 9 * dens, fill); c.drawCircle(x, y, 9 * dens, stroke)
        }

        // Слід: GPS — блакитний, розрахунок — сірий.
        stroke.strokeWidth = 3 * dens
        var px = Float.NaN; var py = 0f
        Track.forEach { la, lo, g ->
            val x = sx(lo); val y = sy(la)
            if (!px.isNaN()) {
                stroke.color = if (g) 0x9929B6F6.toInt() else 0x99BDBDBD.toInt()
                c.drawLine(px, py, x, y, stroke)
            }
            px = x; py = y
        }

        // Відкинутий GPS (підміна / стрибок) — червоний хрестик і лінія до нього.
        val rLat = LoggerState.rawLat; val rLon = LoggerState.rawLon
        if (!rLat.isNaN() && !pLat.isNaN()) {
            val x = sx(rLon); val y = sy(rLat)
            stroke.color = 0xFFFF5252.toInt(); stroke.strokeWidth = 3 * dens
            val m = 10 * dens
            c.drawLine(x - m, y - m, x + m, y + m, stroke); c.drawLine(x - m, y + m, x + m, y - m, stroke)
            stroke.strokeWidth = 1.5f * dens
            c.drawLine(sx(pLon), sy(pLat), x, y, stroke)
        }

        drawMe(c, cx, cy, rot, pLat, pLon, pHead, ::sx, ::sy)

        // Масштаб.
        val barM = niceMeters(mpp * 100 * dens)
        val barPx = (barM / mpp).toFloat()
        stroke.color = 0xFFDDDDDD.toInt(); stroke.strokeWidth = 2 * dens
        val bx = 12 * dens; val by = h - 14 * dens
        c.drawLine(bx, by, bx + barPx, by, stroke)
        c.drawText(if (barM >= 1000) "${barM / 1000} км" else "$barM м", bx, by - 6 * dens, text)
        if (!showMinor) c.drawText("дрібні вулиці приховано — наблизьте", bx, by - 24 * dens, text)
    }

    private inline fun drawMe(c: Canvas, cx: Float, cy: Float, rot: Float,
                              pLat: Double, pLon: Double, pHead: Double,
                              sx: (Double) -> Float, sy: (Double) -> Float) {
        if (pLat.isNaN()) { c.restore(); return }
        val x = sx(pLon); val y = sy(pLat)
        val approx = LoggerState.posSrc != "gps"
        // Коло похибки.
        val err = LoggerState.posErr
        if (approx && !err.isNaN() && err > 0) {
            fill.color = 0x33FFFFFF
            c.drawCircle(x, y, (err / mpp).toFloat().coerceAtMost(4000f), fill)
        }
        c.restore()
        // Стрілка — у координатах екрана (після повороту мапи).
        val ang = if (pHead.isNaN()) Float.NaN else (pHead.toFloat() + rot)
        val ex: Float; val ey: Float
        val ddx = x - cx; val ddy = y - cy
        val rr = Math.toRadians(rot.toDouble())
        ex = (cx + ddx * cos(rr) - ddy * kotlin.math.sin(rr)).toFloat()
        ey = (cy + ddx * kotlin.math.sin(rr) + ddy * cos(rr)).toFloat()
        fill.color = if (approx) 0xFFBDBDBD.toInt() else 0xFFFFFFFF.toInt()
        stroke.color = 0xFF000000.toInt(); stroke.strokeWidth = 2 * dens
        if (ang.isNaN()) {
            c.drawCircle(ex, ey, 10 * dens, fill); c.drawCircle(ex, ey, 10 * dens, stroke)
            return
        }
        c.save(); c.rotate(ang, ex, ey)
        val s = 14 * dens
        path.reset()
        path.moveTo(ex, ey - s); path.lineTo(ex + s * 0.7f, ey + s * 0.8f)
        path.lineTo(ex, ey + s * 0.35f); path.lineTo(ex - s * 0.7f, ey + s * 0.8f); path.close()
        c.drawPath(path, fill); c.drawPath(path, stroke)
        c.restore()
    }

    private fun msg(c: Canvas, s: String) {
        val tw = text.measureText(s)
        c.drawText(s, (width - tw) / 2, height / 2f, text)
    }

    private fun niceMeters(m: Double): Int {
        val steps = intArrayOf(10, 20, 50, 100, 200, 500, 1000, 2000, 5000, 10000)
        return steps.lastOrNull { it <= m } ?: 10
    }
}
