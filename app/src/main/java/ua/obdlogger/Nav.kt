package ua.obdlogger

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Експериментально: захист від глушіння/підміни GPS.
 * Позиція = GPS, поки він правдоподібний; інакше — рахування шляху:
 * відстань з OBD-швидкості (відкаліброваної за GPS), поворот з гіроскопа,
 * прив'язка до доріг з карти лімітів. Без Android-залежностей — тестується локально.
 */
class Nav(private val drEnabled: Boolean) {

    /**
     * [healthy] — «здоровий» фікс (зб. 24): точність ≤ 15 м, ≥ 6 супутників у фіксі, звичайний сигнал 20–40 дБ
     * (підміна зазвичай дає сильніший). Такому фіксу віримо, навіть якщо розрахунок далеко (розрахунок міг заблукати).
     */
    class Fix(val t: Long, val lat: Double, val lon: Double, val acc: Double, val speed: Double, val bearing: Double,
              val healthy: Boolean = false)

    /** Результат такту. src: "gps" / "dr" (розрахунок) / "net" (мережа) / "" (позиції немає). */
    class Out(
        val lat: Double, val lon: Double, val src: String, val errM: Double,
        val heading: Double, val note: String, val raw: Fix?, val spoof: Boolean,
    )

    var lat = Double.NaN; private set
    var lon = Double.NaN; private set
    var heading = Double.NaN; private set
    var errM = 0.0; private set
    /** Поправка OBD-швидкості: GPS / OBD (спідометр зазвичай завищує). */
    var speedK = 1.0; private set
    var spoof = false; private set

    // Збережене з минулої поїздки місце і напрямок (авто зазвичай стоїть так, як його поставили).
    private var seedLat = Double.NaN; private var seedLon = Double.NaN; private var seedHead = Double.NaN

    /** Підказка з минулої поїздки: де стояло авто і куди дивилось. */
    fun seed(lat: Double, lon: Double, head: Double) { seedLat = lat; seedLon = lon; seedHead = head }

    private fun applySeed(t: Long, net: Fix?) {
        if (seedHead.isNaN() || !heading.isNaN()) return
        if (!lat.isNaN()) {
            // Позиція вже є (GPS на стоянці без курсу): якщо там само, де стояли, — беремо збережений курс.
            if (dist(lat, lon, seedLat, seedLon) < 50) heading = seedHead
            seedHead = Double.NaN
        } else if (net != null && dist(net.lat, net.lon, seedLat, seedLon) < net.acc + 150) {
            // GPS немає зовсім, мережа каже «приблизно там само» — стартуємо з місця стоянки.
            lat = seedLat; lon = seedLon; heading = seedHead; errM = 15.0; lastGood = t
            seedHead = Double.NaN
        }
    }

    private var lastTick = 0L
    private var lastNetT = 0L
    /** Скільки разів розрахунок переносили на позицію мережі (для журналу). */
    var netJumps = 0; private set
    private var lastGood = 0L
    private var bad = 0
    private var good = 0

    companion object {
        const val M_PER_DEG = 111320.0
        fun dist(la1: Double, lo1: Double, la2: Double, lo2: Double): Double =
            hypot((la2 - la1) * 110540.0, (lo2 - lo1) * M_PER_DEG * cos(Math.toRadians(la1)))
        fun angleDiff(a: Double, b: Double): Double { val d = abs(a - b) % 360; return if (d > 180) 360 - d else d }
        /** Знакова різниця b - a в межах -180…180. */
        fun signedDiff(a: Double, b: Double): Double = ((b - a + 540) % 360) - 180
        const val MAX_ERR = 400.0
        const val MAX_DR_MS = 30 * 60_000L
        const val NET_USE_ACC = 150.0      // мережа точніша за це — звіряємо з нею розрахунок
        const val NET_RESTART_ACC = 60.0   // з такої — відновлюємо втрачену позицію
    }

    /**
     * Один такт (~1 с).
     * fix — свіжий GPS-фікс з минулого такту або null; obd — OBD-швидкість км/год або NaN;
     * dHeading — поворот за такт з гіроскопа, градуси за годинниковою стрілкою (NaN — немає гіроскопа);
     * turning — зараз іде поворот (не підтягувати курс до дороги); net — свіжа позиція з мережі або null.
     */
    fun tick(t: Long, fix: Fix?, obd: Double, dHeading: Double, turning: Boolean, net: Fix?,
             map: SpeedMap.Data?): Out {
        val dt = if (lastTick == 0L) 1.0 else ((t - lastTick) / 1000.0).coerceIn(0.0, 5.0)
        lastTick = t

        if (!drEnabled) {
            // Як раніше: лише GPS, без перевірок.
            if (fix != null) {
                lat = fix.lat; lon = fix.lon; errM = fix.acc
                if (!fix.bearing.isNaN()) heading = fix.bearing
                return Out(fix.lat, fix.lon, "gps", fix.acc, fix.bearing, "", fix, false)
            }
            return Out(Double.NaN, Double.NaN, "", 0.0, Double.NaN, "", null, false)
        }

        applySeed(t, net)

        // 1. Прогноз: зсув за OBD-швидкістю і поворот за гіроскопом.
        val known = !lat.isNaN() && !heading.isNaN()
        if (!heading.isNaN() && !dHeading.isNaN()) heading = (heading + dHeading + 360) % 360
        var moved = 0.0
        if (known && !obd.isNaN()) {
            moved = obd / 3.6 * speedK * dt
            val h = Math.toRadians(heading)
            lat += moved * cos(h) / 110540.0
            lon += moved * sin(h) / (M_PER_DEG * cos(Math.toRadians(lat)))
        }

        // 2. Перевірка GPS-фікса.
        var note = ""
        var accepted = false
        if (fix != null) {
            note = check(fix, obd, dt, net)
            if (note.isEmpty()) {
                good++; bad = 0
                // Після підміни довіряємо знову лише після 5 узгоджених фіксів поспіль
                // (10 — якщо порівнювати нема з чим).
                // Здорові фікси (зб. 24) — досить 2 поспіль.
                val need = if (fix.healthy && !obd.isNaN()) 2 else if (!lat.isNaN() && errM < MAX_ERR) 5 else 10
                if (spoof && good < need) note = "чекаю підтвердження"
                else { spoof = false; accepted = true }
            } else {
                good = 0; bad++
                if (bad >= 3 && note != "слабкий сигнал") spoof = true
            }
        }

        if (accepted) {
            fix!!
            // Калібрування OBD-швидкості за GPS (рівний рух, точний фікс).
            if (!obd.isNaN() && obd > 25 && fix.speed > 25 && fix.acc <= 20 && !turning) {
                speedK = (speedK * 0.98 + 0.02 * (fix.speed / obd)).coerceIn(0.9, 1.1)
            }
            lat = fix.lat; lon = fix.lon; errM = fix.acc
            if (!fix.bearing.isNaN()) heading = fix.bearing
            lastGood = t
            return Out(lat, lon, "gps", errM, heading, "", fix, false)
        }

        // 3. Рахування шляху.
        // Втрачену позицію (похибка > 400 м) відновлюємо з мережі, якщо вона точна, а курс відомий (гіроскоп веде його далі).
        if (lat.isNaN() && !heading.isNaN() && net != null && net.acc <= NET_RESTART_ACC && t - net.t < 10_000) {
            lat = net.lat; lon = net.lon; errM = net.acc; lastGood = t
        }
        val knownNow = !lat.isNaN() && !heading.isNaN()
        if (knownNow && !obd.isNaN() && t - lastGood < MAX_DR_MS) {
            errM += 0.03 * moved + (if (moved > 0) 0.3 else 0.0)
            val snap = map?.let { SpeedMap.snapToRoad(it, lat, lon, heading, 20.0 + minOf(errM, 40.0), 35.0) }
            if (snap != null) {
                lat = snap.lat; lon = snap.lon
                if (!turning) heading = (heading + 0.3 * signedDiff(heading, snap.bearing) + 360) % 360
            } else errM += 0.1 * moved
            // Звірка з мережею (зб. 21): розрахунок не може бути далі від мережі, ніж їхні похибки разом.
            if (net != null && net.t != lastNetT && net.acc <= NET_USE_ACC) {
                lastNetT = net.t
                val age = (t - net.t) / 1000.0
                val netAcc = net.acc + (if (obd.isNaN()) 0.0 else obd / 3.6 * age)   // мережа могла відстати
                val dn = dist(lat, lon, net.lat, net.lon)
                if (dn > netAcc + errM + 30) {
                    // Розрахунок «заблукав» — переносимо на позицію мережі.
                    lat = net.lat; lon = net.lon; errM = netAcc; lastGood = t
                    netJumps++
                    if (note.isEmpty()) note = "розрахунок перенесено за мережею"
                } else if (errM > netAcc * 0.7) {
                    // Похибки порівнянні — зважене підтягування до мережі.
                    val k = 0.5 * errM * errM / (errM * errM + netAcc * netAcc)
                    lat += k * (net.lat - lat); lon += k * (net.lon - lon)
                    errM = maxOf(errM * (1 - k), netAcc * 0.6)
                    lastGood = t
                }
            }
            if (errM <= MAX_ERR) return Out(lat, lon, "dr", errM, heading, note, fix, spoof)
        }
        // Позицію втрачено (курс лишаємо — гіроскоп веде його далі).
        if (t - lastGood >= MAX_DR_MS || errM > MAX_ERR) { lat = Double.NaN; lon = Double.NaN }
        if (net != null && net.acc <= 500) {
            return Out(net.lat, net.lon, "net", net.acc, Double.NaN, note, fix, spoof)
        }
        return Out(Double.NaN, Double.NaN, "", 0.0, Double.NaN, note, fix, spoof)
    }

    /** Порожній рядок — фікс правдоподібний; інакше причина відмови. */
    private fun check(f: Fix, obd: Double, dt: Double, net: Fix?): String {
        if (!f.acc.isNaN() && f.acc > 50) return "слабкий сигнал"
        if (!obd.isNaN() && !f.speed.isNaN()) {
            val v = obd * speedK
            if (abs(f.speed - v) > maxOf(15.0, 0.25 * v)) return "швидкість ≠ OBD"
        }
        // Здоровий фікс зі швидкістю, що збігається з OBD, — не відкидаємо через «стрибок» / курс:
        // 01.12 19:38 GPS (±4–11 м, 7–27 супутників, 33 дБ) 43 с відкидався, бо розрахунок був на ~150 м убік.
        val trusted = f.healthy && !obd.isNaN() && !f.speed.isNaN()
        if (!trusted && !lat.isNaN() && errM < MAX_ERR) {
            val d = dist(lat, lon, f.lat, f.lon)
            val lim = 100.0 + (if (f.acc.isNaN()) 30.0 else f.acc) + errM
            if (obd.isNaN()) { if (d > 70.0 * dt + lim) return "стрибок" }
            else if (d > lim) return "стрибок"
        }
        if (!trusted && !obd.isNaN() && obd > 30 && !f.bearing.isNaN() && !heading.isNaN() && !lat.isNaN()
            && angleDiff(f.bearing, heading) > 60) return "курс ≠ гіроскоп"
        if (net != null && dist(net.lat, net.lon, f.lat, f.lon) > 5000 + net.acc) return "далеко від мережі"
        return ""
    }
}
