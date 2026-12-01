package ua.obdlogger

import android.os.Handler
import android.os.Looper
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/**
 * Тестовий режим (налаштування): імітація поїздки без авто — для перевірки інтерфейсу.
 * Авто «їде» дорогами з завантаженої карти лімітів (без карти — по колу біля Дніпра),
 * фази по черзі: холостий з плаванням обертів, рух у межах ліміту, перевищення +16 і +20,
 * глушіння GPS (розрахунок), підміна GPS, гальмування до зупинки.
 * Датчики, GPS, ліміти, камери — у LoggerState; логи і архіви НЕ пишуться.
 */
object Sim {
    @Volatile var on = false
        private set
    @Volatile var phaseName = ""
        private set
    /** Пауза імітації: усе завмирає (швидкість, позиція, датчики, фаза). */
    @Volatile var paused = false
        private set
    fun togglePause() { if (on) paused = !paused }

    private val h = Handler(Looper.getMainLooper())
    private const val DT = 0.5
    private val rnd = Random(System.currentTimeMillis())

    private class Phase(val name: String, val sec: Double, val target: (Int) -> Double)
    private val phases = listOf(
        Phase("холостий, плавають оберти", 25.0) { 0.0 },
        Phase("рух у межах ліміту", 60.0) { lim -> lim - 4.0 },
        Phase("перевищення +16 (жовтий)", 30.0) { lim -> lim + 16.0 },
        Phase("перевищення +20 (червоний)", 25.0) { lim -> lim + 20.0 },
        Phase("рух у межах ліміту", 30.0) { lim -> lim - 2.0 },
        Phase("камера попереду + перевищення +20", 60.0) { lim -> lim + 20.0 },
        Phase("глушіння GPS (позиція — розрахунок)", 40.0) { lim -> lim - 3.0 },
        Phase("підміна GPS", 30.0) { lim -> lim - 3.0 },
        Phase("гальмування до зупинки", 15.0) { 0.0 },
    )
    private var phase = 0
    private var phaseT = 0.0

    // Позиція і рух.
    private var lat = 48.4647; private var lon = 35.0462; private var head = 0.0
    private var v = 0.0              // км/год
    private var road = -1; private var pt = 0; private var dir = 1
    private var circleA = 0.0
    private var errM = 0.0
    private var t = 0.0
    private var ect = 20.0
    private var fuelLevel = 58.0
    private var lastRoad = -1

    private fun idx(col: String) = Pids.all.indexOfFirst { it.col == col }

    private var prefs: Prefs? = null
    // Вигадана камера попереду (фаза «камера попереду»): відстань до неї зменшується з рухом.
    private var fakeCam: SpeedMap.Cam? = null
    private var fakeCamDist = 0.0

    fun start(ctx: android.content.Context) {
        Voice.init(ctx)
        if (on) return
        on = true
        paused = false
        prefs = Prefs(ctx.applicationContext)
        phase = 0; phaseT = 0.0; v = 0.0; t = 0.0; ect = 20.0; road = -1; errM = 0.0
        LoggerState.posLat.takeIf { !it.isNaN() }?.let { lat = it; lon = LoggerState.posLon }
        LoggerState.connected = true
        LoggerState.gpsOn = true
        LoggerState.hz = 2.0
        LoggerState.adapter = "Імітація (тестовий режим)"
        LoggerState.protocol = "—"
        LoggerState.status = "🧪 Тестовий режим: імітація поїздки"
        Track.clear()
        h.post(loop)
    }

    fun stop() {
        if (!on) return
        on = false
        paused = false
        h.removeCallbacks(loop)
        LoggerState.connected = false
        LoggerState.gpsOn = false
        LoggerState.values = null
        LoggerState.live = ""
        LoggerState.hz = 0.0
        LoggerState.limit = 0; LoggerState.limitSrc = 0
        LoggerState.camDist = -1
        LoggerState.posSrc = ""; LoggerState.posLat = Double.NaN; LoggerState.posLon = Double.NaN
        LoggerState.rawLat = Double.NaN; LoggerState.rawLon = Double.NaN
        LoggerState.gpsSpoof = false; LoggerState.gpsNote = ""
        LoggerState.gpsStatus = ""; LoggerState.gpsSpeed = Double.NaN
        LoggerState.status = "Зупинено"
        LoggerState.adapter = ""
        phaseName = ""
        Track.clear()
    }

    private val loop = object : Runnable {
        override fun run() {
            if (!on) return
            if (!paused) try { step() } catch (_: Exception) {}
            h.postDelayed(this, (DT * 1000).toLong())
        }
    }

    private fun step() {
        t += DT; phaseT += DT
        val p = phases[phase]
        if (phaseT >= p.sec && !(p.name.startsWith("гальмування") && v > 0.5)) {
            phase = (phase + 1) % phases.size; phaseT = 0.0
            fakeCam = null
        }
        val ph = phases[phase]
        val camPhase = ph.name.startsWith("камера")
        if (camPhase && fakeCam == null) {
            fakeCam = SpeedMap.Cam(lat, lon, LoggerState.limit.takeIf { it > 0 } ?: 50, null)
            fakeCamDist = 900.0
        }
        phaseName = ph.name
        val d = SpeedMap.data

        // Ліміт у поточному місці (для цільової швидкості).
        var lim = LoggerState.limit.takeIf { it > 0 } ?: 50
        val target = ph.target(lim).coerceAtLeast(0.0)
        val acc = if (target > v) 2.2 else 3.0          // м/с²
        val dv = acc * 3.6 * DT
        v = if (abs(target - v) <= dv) target else v + Math.signum(target - v) * dv
        v = (v + rnd.nextDouble(-0.4, 0.4)).coerceAtLeast(0.0)
        if (target == 0.0 && v < 1.0) v = 0.0

        // Рух.
        val dist = v / 3.6 * DT
        val oldLat = lat; val oldLon = lon
        if (d != null) moveOnRoads(d, dist) else moveCircle(dist)
        if (dist > 0.2) head = (Math.toDegrees(atan2((lon - oldLon) * cos(Math.toRadians(lat)), lat - oldLat)) + 360) % 360

        // GPS / позиція.
        val jam = ph.name.startsWith("глушіння")
        val spoof = ph.name.startsWith("підміна")
        if (jam || spoof) errM += 0.03 * dist + 0.3 else errM = 4.0 + rnd.nextDouble(0.0, 4.0)
        LoggerState.posSrc = if (jam || spoof) "dr" else "gps"
        LoggerState.posErr = errM
        LoggerState.posLat = lat; LoggerState.posLon = lon; LoggerState.posHeading = head
        LoggerState.posT = System.currentTimeMillis()
        LoggerState.gpsSpoof = spoof && phaseT > 3
        LoggerState.gpsNote = if (spoof) "стрибок" else if (jam) "" else ""
        LoggerState.rawLat = if (spoof) lat + 0.03 else Double.NaN
        LoggerState.rawLon = if (spoof) lon - 0.02 else Double.NaN
        LoggerState.gpsSpeed = if (jam) Double.NaN else if (spoof) 0.0 else v * 1.0 + rnd.nextDouble(-0.5, 0.5)
        LoggerState.gpsAcc = if (jam) Double.NaN else errM
        LoggerState.gpsStatus = when {
            jam -> "GPS: немає сигналу · супутники 0/14, сигнал 16 дБ · схоже на глушіння"
            spoof -> "GPS: ±3 м · супутники 11/11, сигнал 44 дБ"
            else -> String.format(Locale.US, "GPS: ±%.0f м · супутники %d/%d, сигнал %d дБ", errM, 9 + rnd.nextInt(4), 18 + rnd.nextInt(6), 31 + rnd.nextInt(6))
        }
        Track.add(lat, lon, !(jam || spoof))

        // Ліміт і камера — з карти, як у справжньому GPS.
        if (d != null) {
            val r = SpeedMap.limitAt(d, lat, lon, lastRoad)
            lastRoad = r.road
            lim = r.limit
            LoggerState.limit = r.limit; LoggerState.limitSrc = r.src
            val c = SpeedMap.cameraAhead(d, lat, lon, head)
            if (c != null) CamAlert.update(c.first, c.second)
            LoggerState.camDist = c?.second?.toInt() ?: -1
            LoggerState.camLimit = c?.first?.limit ?: 0
        } else {
            LoggerState.limit = if (((t / 120).toInt()) % 2 == 0) 50 else 90
            LoggerState.limitSrc = 3
            LoggerState.camDist = -1
        }

        // Вигадана камера: наближаємось, проїжджаємо, далі зникає.
        val fc = fakeCam
        if (camPhase && fc != null) {
            fakeCamDist -= dist
            if (fakeCamDist > 0) {
                LoggerState.camDist = fakeCamDist.toInt(); LoggerState.camLimit = fc.limit
                CamAlert.update(fc, fakeCamDist)
            } else LoggerState.camDist = -1
        }
        prefs?.let { SpeedAlert.update(it, v, LoggerState.limit) }

        engine(ph.name.startsWith("холостий"))
    }

    /** Двигун: оберти за передачею, навантаження, суміш, температура, напруга. */
    private fun engine(hunting: Boolean) {
        val vals = DoubleArray(Pids.N) { Double.NaN }
        fun set(col: String, x: Double) { val i = idx(col); if (i >= 0) vals[i] = x }
        ect = (ect + 0.15).coerceAtMost(88.0 + rnd.nextDouble(0.0, 2.0))
        val accel = phases[phase].target(LoggerState.limit.takeIf { it > 0 } ?: 50) > v + 1
        var rpm: Double; var load: Double
        if (v < 1) {
            rpm = 800 + rnd.nextDouble(-20.0, 20.0); load = 26 + rnd.nextDouble(-2.0, 2.0)
            if (hunting && phaseT in 8.0..18.0) {
                // Плавання обертів: цикл ~2.5 с, провали до ~560 при навантаженні ~90 %.
                val ph = (phaseT % 2.5) / 2.5
                rpm = if (ph < 0.5) 1050 - ph * 900 else 600 + (ph - 0.5) * 900
                load = if (rpm < 700) 90.0 else 15.0
            }
        } else {
            val kmhPer1000 = when { v < 18 -> 8.0; v < 32 -> 15.0; v < 50 -> 23.0; v < 70 -> 30.0; else -> 38.0 }
            rpm = (v / kmhPer1000 * 1000).coerceIn(900.0, 4500.0) + rnd.nextDouble(-30.0, 30.0)
            load = (if (accel) 65.0 else 32.0) + rnd.nextDouble(-6.0, 6.0)
        }
        set("rpm", rpm); set("speed_kmh", Math.round(v).toDouble()); set("load_pct", load)
        val tps = if (v < 1) 3.0 else if (accel) 28.0 else 12.0
        set("tps_pct", tps + 10); set("throttle_cmd_pct", tps)
        set("map_kpa", if (accel && v > 20) 150.0 else 100.0)
        set("timing_deg", if (hunting && rpm < 700) -8.0 else 12 + rnd.nextDouble(-3.0, 3.0))
        set("stft_pct", if (hunting && rpm < 700) -40.0 else rnd.nextDouble(-6.0, 6.0))
        set("ltft_pct", 28.1)
        set("lambda_b1s1", 1.0 + rnd.nextDouble(-0.04, 0.04)); set("lambda_cmd", 1.0)
        set("purge_pct", if (ect > 80 && v > 30) 40.0 else 0.0)
        set("fuel_sys", if (ect > 40) 2.0 else 1.0)
        set("ect_c", Math.round(ect).toDouble()); set("iat_c", 4.0); set("ambient_c", -2.0)
        set("baro_kpa", 101.0)
        fuelLevel = (fuelLevel - 0.0005).coerceAtLeast(5.0); set("fuel_level_pct", fuelLevel)
        set("ecu_v", 14.3)
        vals[Pids.VOLT] = 14.2 + rnd.nextDouble(-0.1, 0.1)
        LoggerState.values = vals
        LoggerState.live = (0 until Pids.N).filter { !vals[it].isNaN() }.distinctBy { Pids.colName(it) }
            .joinToString("\n") { "${Pids.label(it)}: ${Pids.fmt(it, vals[it])}" }
    }

    // ---------------- рух дорогами з карти ----------------

    private fun moveOnRoads(d: SpeedMap.Data, distIn: Double) {
        if (road < 0) pickStartRoad(d)
        if (road < 0) { moveCircle(distIn); return }
        var dist = distIn
        var guard = 0
        while (dist > 0 && guard++ < 50) {
            val tLat = d.lat[pt] / 1e5; val tLon = d.lon[pt] / 1e5
            val toT = Nav.dist(lat, lon, tLat, tLon)
            if (toT <= dist) {
                lat = tLat; lon = tLon; dist -= toT
                nextPoint(d)
            } else {
                val f = dist / toT
                lat += (tLat - lat) * f; lon += (tLon - lon) * f
                dist = 0.0
            }
        }
    }

    private fun roadRange(d: SpeedMap.Data, r: Int) = d.start[r] until d.start[r + 1]

    private fun pickStartRoad(d: SpeedMap.Data) {
        var best = -1; var bd = Double.MAX_VALUE
        val qa = (lat * 1e5).toInt(); val qo = (lon * 1e5).toInt()
        SpeedMap.forSegments(d, qa - 1500, qo - 1500, qa + 1500, qo + 1500) { s ->
            val r = SpeedMap.roadOf(d, s)
            if (d.cls[r].toInt() in 3..9) {
                val dd = Nav.dist(lat, lon, d.lat[s] / 1e5, d.lon[s] / 1e5)
                if (dd < bd) { bd = dd; best = s }
            }
        }
        if (best < 0) return
        road = SpeedMap.roadOf(d, best); pt = best; dir = 1
        lat = d.lat[pt] / 1e5; lon = d.lon[pt] / 1e5
    }

    /** Перехід до наступної точки дороги; на перехрестях — інколи поворот на іншу дорогу. */
    private fun nextPoint(d: SpeedMap.Data) {
        val range = roadRange(d, road)
        val atEnd = pt + dir !in range
        if (atEnd || rnd.nextDouble() < 0.12) {
            val j = junction(d)
            if (j != null) { road = j.first; pt = j.second; dir = j.third; return }
            if (atEnd) { dir = -dir; pt += dir; if (pt !in range) pt = range.first; return }
        }
        pt += dir
    }

    /** Інша дорога, що проходить через поточну точку (±12 м): (дорога, точка, напрямок). */
    private fun junction(d: SpeedMap.Data): Triple<Int, Int, Int>? {
        val qa = (lat * 1e5).toInt(); val qo = (lon * 1e5).toInt()
        val cands = ArrayList<Triple<Int, Int, Int>>()
        SpeedMap.forSegments(d, qa - 20, qo - 20, qa + 20, qo + 20) { s ->
            val r = SpeedMap.roadOf(d, s)
            if (r == road || d.cls[r].toInt() !in 1..11) return@forSegments
            for (k in intArrayOf(s, s + 1)) {
                if (Nav.dist(lat, lon, d.lat[k] / 1e5, d.lon[k] / 1e5) < 12) {
                    val rr = roadRange(d, r)
                    if (k + 1 in rr) cands.add(Triple(r, k + 1, 1))
                    if (k - 1 in rr) cands.add(Triple(r, k - 1, -1))
                }
            }
        }
        return cands.distinct().randomOrNull(rnd)
    }

    private fun moveCircle(dist: Double) {
        // Без карти: коло радіусом ~1.5 км.
        circleA += dist / 1500.0
        lat = 48.4647 + 1500 * cos(circleA) / 110540.0
        lon = 35.0462 + 1500 * sin(circleA) / (111320.0 * cos(Math.toRadians(48.4647)))
    }
}
