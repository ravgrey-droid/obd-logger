package ua.obdlogger

import java.io.File
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Офлайн-карта лімітів (файл speedmap.bin з tools/speedmap/build.py) і камери (speedcams.csv).
 * Координати — цілі «градуси × 1e5». Пошук найближчої дороги — через сітку 0.01°.
 */
object SpeedMap {

    class Poly(val type: Int, val lat: IntArray, val lon: IntArray,
               val minLa: Int, val maxLa: Int, val minLo: Int, val maxLo: Int)

    class Cam(val lat: Double, val lon: Double, val limit: Int, val dir: Double?)

    class Data(
        val cls: ByteArray, val lim: ByteArray, val src: ByteArray,
        val start: IntArray,                 // дорога i — точки [start[i], start[i+1])
        val lat: IntArray, val lon: IntArray,
        val index: LongArray,                // відсортовано: (клітинка shl 32) | індекс точки початку відрізка
        val polys: List<Poly>,
        val placePts: List<IntArray>,        // [тип, lat, lon]
        val cams: List<Cam>,
    )

    /** Результат пошуку ліміту. src: 1 — тег з карти, 2 — зона з карти, 3 — правило ПДР, 0 — немає. */
    class Limit(val limit: Int, val src: Int, val road: Int, val distM: Double)

    private const val CELL = 1000 // 0.01° у одиницях 1e-5

    // Класи доріг (як у build.py)
    private const val MOTORWAY = 1
    private const val MOTORWAY_LINK = 2
    private const val LIVING_STREET = 13

    @Volatile var data: Data? = null
        private set
    @Volatile private var loading = false

    /** Клас «service» (дворові проїзди, парковки): лише малюється на мапі. */
    const val CLS_SERVICE = 14

    fun binFile(dir: File) = File(dir, "speedmap.bin")
    fun camsFile(dir: File) = File(dir, "speedcams.csv")

    fun loadAsync(dir: File) {
        if (loading) return
        loading = true
        Thread {
            try { data = load(dir) } catch (_: Throwable) { data = null } finally { loading = false }
        }.start()
    }

    fun clear() { data = null }

    fun install(d: Data?) { data = d }

    // ---------------- читання ----------------

    private class IntList(cap: Int = 1024) {
        var a = IntArray(cap); var n = 0
        fun add(v: Int) { if (n == a.size) a = a.copyOf(a.size * 2); a[n++] = v }
        fun toArray() = a.copyOf(n)
    }

    private class LongList(cap: Int = 1024) {
        var a = LongArray(cap); var n = 0
        fun add(v: Long) { if (n == a.size) a = a.copyOf(a.size * 2); a[n++] = v }
        fun toArray() = a.copyOf(n)
    }

    fun load(dir: File): Data? {
        val f = binFile(dir)
        if (!f.exists()) return null
        val b = f.readBytes()
        if (b.size < 5 || String(b, 0, 4, Charsets.US_ASCII) != "SPDM") return null
        var p = 4
        fun rv(): Long {
            var r = 0L; var s = 0
            while (true) {
                val x = b[p++].toInt() and 0xFF
                r = r or ((x and 0x7F).toLong() shl s)
                if (x < 0x80) return r
                s += 7
            }
        }
        fun uz(n: Long) = ((n ushr 1) xor -(n and 1)).toInt()

        if (rv() != 1L) return null
        val nr = rv().toInt()
        val cls = ByteArray(nr); val lim = ByteArray(nr); val src = ByteArray(nr)
        val start = IntArray(nr + 1)
        val la = IntList(nr * 4); val lo = IntList(nr * 4)
        fun readPts(outLa: IntList, outLo: IntList) {
            val np = rv().toInt()
            var pla = 0; var plo = 0
            for (k in 0 until np) {
                val a = uz(rv()); val c = uz(rv())
                if (k == 0) { pla = a; plo = c } else { pla += a; plo += c }
                outLa.add(pla); outLo.add(plo)
            }
        }
        for (i in 0 until nr) {
            cls[i] = b[p]; lim[i] = b[p + 1]; src[i] = b[p + 2]; p += 3
            start[i] = la.n
            readPts(la, lo)
        }
        start[nr] = la.n
        val lat = la.toArray(); val lon = lo.toArray()

        val polys = ArrayList<Poly>()
        val npol = rv().toInt()
        for (i in 0 until npol) {
            val t = b[p++].toInt() and 0xFF
            val pl = IntList(16); val po = IntList(16)
            readPts(pl, po)
            val a = pl.toArray(); val c = po.toArray()
            polys.add(Poly(t, a, c, a.min(), a.max(), c.min(), c.max()))
        }
        val pts = ArrayList<IntArray>()
        val npp = rv().toInt()
        for (i in 0 until npp) {
            val t = b[p++].toInt() and 0xFF
            pts.add(intArrayOf(t, uz(rv()), uz(rv())))
        }

        // Індекс відрізків по клітинках сітки.
        val idx = LongList(lat.size + nr)
        for (i in 0 until nr) {
            for (k in start[i] until start[i + 1] - 1) {
                val c0 = Math.floorDiv(minOf(lat[k], lat[k + 1]), CELL)
                val c1 = Math.floorDiv(maxOf(lat[k], lat[k + 1]), CELL)
                val d0 = Math.floorDiv(minOf(lon[k], lon[k + 1]), CELL)
                val d1 = Math.floorDiv(maxOf(lon[k], lon[k + 1]), CELL)
                for (c in c0..c1) for (d in d0..d1) idx.add((key(c, d) shl 32) or k.toLong())
            }
        }
        val index = idx.toArray()
        index.sort()

        return Data(cls, lim, src, start, lat, lon, index, polys, pts, loadCams(dir))
    }

    private fun key(c: Int, d: Int): Long = c.toLong() * 100000L + d

    private fun loadCams(dir: File): List<Cam> {
        val f = camsFile(dir)
        if (!f.exists()) return emptyList()
        val res = ArrayList<Cam>()
        f.forEachLine { line ->
            if (line.startsWith("lat")) return@forEachLine
            val c = line.split(",")
            if (c.size < 2) return@forEachLine
            val la = c[0].toDoubleOrNull() ?: return@forEachLine
            val lo = c[1].toDoubleOrNull() ?: return@forEachLine
            res.add(Cam(la, lo, c.getOrNull(2)?.toIntOrNull() ?: 0, c.getOrNull(3)?.trim()?.toDoubleOrNull()))
        }
        return res
    }

    // ---------------- пошук ----------------

    /** Відстань від точки до відрізка, метри (локальна площина). */
    private fun segDist(qla: Int, qlo: Int, la1: Int, lo1: Int, la2: Int, lo2: Int, kx: Double): Double {
        val ky = 1.1054
        val ax = (lo1 - qlo) * kx; val ay = (la1 - qla) * ky
        val bx = (lo2 - qlo) * kx; val by = (la2 - qla) * ky
        val dx = bx - ax; val dy = by - ay
        val l2 = dx * dx + dy * dy
        val t = if (l2 == 0.0) 0.0 else (-(ax * dx + ay * dy) / l2).coerceIn(0.0, 1.0)
        return hypot(ax + t * dx, ay + t * dy)
    }

    fun roadOf(d: Data, pointIdx: Int): Int {
        var lo = 0; var hi = d.start.size - 2
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (d.start[mid] <= pointIdx) lo = mid else hi = mid - 1
        }
        return lo
    }

    /** Найближча дорога в радіусі maxM: (дорога, відстань) або null. */
    private fun nearestRoad(d: Data, qla: Int, qlo: Int, maxM: Double, prefer: Int): Pair<Int, Double>? {
        val kx = 1.1132 * cos(Math.toRadians(qla / 1e5))
        val c = Math.floorDiv(qla, CELL); val e = Math.floorDiv(qlo, CELL)
        var best = -1; var bestD = Double.MAX_VALUE
        var preferD = Double.MAX_VALUE
        for (dc in -1..1) for (de in -1..1) {
            val k = key(c + dc, e + de)
            var i = lowerBound(d.index, k shl 32)
            while (i < d.index.size && (d.index[i] ushr 32) == k) {
                val s = (d.index[i] and 0xFFFFFFFFL).toInt()
                if (d.cls[roadOf(d, s)].toInt() == CLS_SERVICE) { i++; continue }  // двори — лише для мапи
                val dist = segDist(qla, qlo, d.lat[s], d.lon[s], d.lat[s + 1], d.lon[s + 1], kx)
                if (dist < bestD) { bestD = dist; best = s }
                if (prefer >= 0 && dist < preferD && roadOf(d, s) == prefer) preferD = dist
                i++
            }
        }
        if (best < 0 || bestD > maxM) return null
        // Гістерезис: тримаємося попередньої дороги, поки вона ближче 25 м.
        if (prefer >= 0 && preferD <= 25.0) return prefer to preferD
        return roadOf(d, best) to bestD
    }

    private fun lowerBound(a: LongArray, v: Long): Int {
        var lo = 0; var hi = a.size
        while (lo < hi) { val m = (lo + hi) ushr 1; if (a[m] < v) lo = m + 1 else hi = m }
        return lo
    }

    private fun inPoly(pl: Poly, qla: Int, qlo: Int): Boolean {
        if (qla < pl.minLa || qla > pl.maxLa || qlo < pl.minLo || qlo > pl.maxLo) return false
        var inside = false
        var j = pl.lat.size - 1
        for (i in pl.lat.indices) {
            val yi = pl.lat[i]; val yj = pl.lat[j]
            if ((yi > qla) != (yj > qla)) {
                val x = pl.lon[i] + (qla - yi).toDouble() * (pl.lon[j] - pl.lon[i]) / (yj - yi)
                if (qlo < x) inside = !inside
            }
            j = i
        }
        return inside
    }

    /** Чи точка в населеному пункті (полігон або радіус довкола точки без полігона). */
    fun inSettlement(d: Data, qla: Int, qlo: Int): Boolean {
        for (pl in d.polys) if (inPoly(pl, qla, qlo)) return true
        val kx = 1.1132 * cos(Math.toRadians(qla / 1e5))
        for (pt in d.placePts) {
            val r = when (pt[0]) { 1 -> 4000.0; 2 -> 1500.0; 3 -> 600.0; else -> 300.0 }
            if (abs(pt[1] - qla) > 5000) continue
            if (hypot((pt[2] - qlo) * kx, (pt[1] - qla) * 1.1054) < r) return true
        }
        return false
    }

    fun limitAt(d: Data, latDeg: Double, lonDeg: Double, prevRoad: Int): Limit {
        val qla = Math.round(latDeg * 1e5).toInt(); val qlo = Math.round(lonDeg * 1e5).toInt()
        val nr = nearestRoad(d, qla, qlo, 35.0, prevRoad) ?: return Limit(0, 0, -1, Double.NaN)
        val (road, dist) = nr
        val l = d.lim[road].toInt() and 0xFF
        if (l > 0) return Limit(l, d.src[road].toInt(), road, dist)
        val c = d.cls[road].toInt()
        val rule = when {
            c == MOTORWAY || c == MOTORWAY_LINK -> 130
            c == LIVING_STREET -> 20
            inSettlement(d, qla, qlo) -> 50
            else -> 90
        }
        return Limit(rule, 3, road, dist)
    }

    // ---------------- для мапи ----------------

    /**
     * Відрізки (індекс точки початку) у прямокутнику клітинок, що покриває межі в 1e-5°.
     * Відрізок може повторитись у сусідніх клітинках — для малювання це не важливо.
     */
    inline fun forSegments(d: Data, minLa: Int, minLo: Int, maxLa: Int, maxLo: Int, f: (Int) -> Unit) {
        for (c in Math.floorDiv(minLa, CELL_SIZE)..Math.floorDiv(maxLa, CELL_SIZE))
            for (e in Math.floorDiv(minLo, CELL_SIZE)..Math.floorDiv(maxLo, CELL_SIZE)) {
                val k = cellKey(c, e)
                var i = lowerBoundPub(d.index, k shl 32)
                while (i < d.index.size && (d.index[i] ushr 32) == k) {
                    f((d.index[i] and 0xFFFFFFFFL).toInt()); i++
                }
            }
    }
    const val CELL_SIZE = 1000
    fun cellKey(c: Int, e: Int): Long = key(c, e)
    fun lowerBoundPub(a: LongArray, v: Long): Int = lowerBound(a, v)

    // ---------------- прив'язка до доріг (рахування шляху без GPS) ----------------

    /** Точка на дорозі: координати, напрямок відрізка (узгоджений з курсом), відстань до нього. */
    class Snap(val lat: Double, val lon: Double, val bearing: Double, val distM: Double, val road: Int)

    /**
     * Найкращий відрізок дороги в радіусі maxM, напрямок якого збігається з курсом
     * (в один чи інший бік) не гірше ніж на maxAngle. Ціна = відстань + 1 м за градус.
     */
    fun snapToRoad(d: Data, latDeg: Double, lonDeg: Double, course: Double, maxM: Double, maxAngle: Double): Snap? {
        val qla = Math.round(latDeg * 1e5).toInt(); val qlo = Math.round(lonDeg * 1e5).toInt()
        val kx = 1.1132 * cos(Math.toRadians(latDeg)); val ky = 1.1054
        val c = Math.floorDiv(qla, CELL); val e = Math.floorDiv(qlo, CELL)
        var best: Snap? = null; var bestCost = Double.MAX_VALUE
        for (dc in -1..1) for (de in -1..1) {
            val k = key(c + dc, e + de)
            var i = lowerBound(d.index, k shl 32)
            while (i < d.index.size && (d.index[i] ushr 32) == k) {
                val s = (d.index[i] and 0xFFFFFFFFL).toInt()
                i++
                if (d.cls[roadOf(d, s)].toInt() == CLS_SERVICE) continue  // двори — лише для мапи
                val ax = (d.lon[s] - qlo) * kx; val ay = (d.lat[s] - qla) * ky
                val bx = (d.lon[s + 1] - qlo) * kx; val by = (d.lat[s + 1] - qla) * ky
                val dx = bx - ax; val dy = by - ay
                val l2 = dx * dx + dy * dy
                if (l2 < 1.0) continue
                val tr = -(ax * dx + ay * dy) / l2
                val t = tr.coerceIn(0.0, 1.0)
                val px = ax + t * dx; val py = ay + t * dy
                val dist = hypot(px, py)
                if (dist > maxM) continue
                // Точка за кінцем відрізка (тупик, край дороги на карті) — не «прилипати» до кінця:
                // інакше позиція завмирає на місці, поки авто їде (зб. 21, поїздка 01.12).
                val overM = (if (tr < 0) -tr else if (tr > 1) tr - 1 else 0.0) * sqrt(l2)
                if (overM > 3.0) continue
                val segB = (Math.toDegrees(atan2(dx, dy)) + 360) % 360
                val fwd = angleDiff(segB, course); val back = angleDiff((segB + 180) % 360, course)
                val ang = minOf(fwd, back)
                if (ang > maxAngle) continue
                val cost = dist + ang
                if (cost < bestCost) {
                    bestCost = cost
                    best = Snap(
                        (qla + py / ky) / 1e5, (qlo + px / kx) / 1e5,
                        if (fwd <= back) segB else (segB + 180) % 360, dist, roadOf(d, s),
                    )
                }
            }
        }
        return best
    }

    // ---------------- камери ----------------

    private fun bearingTo(la1: Double, lo1: Double, la2: Double, lo2: Double): Double {
        val y = (lo2 - lo1) * cos(Math.toRadians(la1))
        val x = la2 - la1
        return (Math.toDegrees(atan2(y, x)) + 360) % 360
    }

    private fun angleDiff(a: Double, b: Double): Double {
        val d = abs(a - b) % 360
        return if (d > 180) 360 - d else d
    }

    /**
     * Найближча камера попереду (до 800 м). course — курс руху в градусах або NaN.
     * Якщо в камери вказано напрямок, він має збігатися з курсом (±60°).
     */
    fun cameraAhead(d: Data, latDeg: Double, lonDeg: Double, course: Double): Pair<Cam, Double>? {
        var best: Cam? = null; var bestD = 800.0
        val kx = 111320.0 * cos(Math.toRadians(latDeg))
        for (cam in d.cams) {
            val dy = (cam.lat - latDeg) * 110540.0
            if (abs(dy) > 800) continue
            val dist = sqrt(dy * dy + ((cam.lon - lonDeg) * kx).let { it * it })
            if (dist >= bestD) continue
            if (!course.isNaN()) {
                if (dist > 40 && angleDiff(bearingTo(latDeg, lonDeg, cam.lat, cam.lon), course) > 45) continue
                val dir = cam.dir
                if (dir != null && angleDiff(dir, course) > 60) continue
            }
            best = cam; bestD = dist
        }
        return best?.let { it to bestD }
    }
}
