package ua.obdlogger

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.GnssStatus
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * GPS під час сесії: раз на секунду — позиція, ліміт з карти, камера попереду,
 * запис у gps_*.csv (погодинні шматки → архів дня).
 * Експериментально (налаштування «Захист від глушіння/підміни GPS»): перевірка фіксів
 * на правдоподібність і рахування шляху без GPS (OBD-швидкість + гіроскоп + дороги) — див. Nav.
 */
class Gps(private val ctx: Context, private val store: LogStore) : LocationListener, SensorEventListener {

    private val lm = ctx.getSystemService(LocationManager::class.java)
    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val exec = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val dr = Prefs(ctx).drEnabled
    private val prefs = Prefs(ctx)
    private val nav = Nav(dr).also { n ->
        prefs.parked?.let { (la, lo, h) -> n.seed(la, lo, h) }
    }
    private var lastSave = 0L
    @Volatile private var writer: GpsWriter? = null
    private var lastRoad = -1
    private var running = false

    // Останні фікси (головний потік).
    private var gpsFix: Nav.Fix? = null
    private var netFix: Nav.Fix? = null
    private var usedFixT = 0L

    // Гіроскоп: поворот навколо вертикалі (вертикаль — з датчика гравітації), за годинниковою стрілкою.
    private val grav = floatArrayOf(0f, 0f, 9.81f)
    private var gravOk = false
    private var lastGyroNs = 0L
    private var yawAcc = 0.0          // градуси з минулого такту
    private var yawRateNow = 0.0      // °/с, згладжено
    private var gyroBias = 0.0        // °/с, оцінка на стоянці
    private var hasGyro = false

    // Супутники (з GnssStatus): у фіксі / видно, середня і максимальна сила сигналу C/N0, дБГц.
    @Volatile private var satUsed = -1
    @Volatile private var satView = -1
    @Volatile private var cn0Avg = Double.NaN
    @Volatile private var cn0Max = Double.NaN
    private val gnssCb = object : GnssStatus.Callback() {
        override fun onSatelliteStatusChanged(s: GnssStatus) {
            var used = 0; var sumUsed = 0.0
            val all = ArrayList<Double>(s.satelliteCount)
            for (i in 0 until s.satelliteCount) {
                val c = s.getCn0DbHz(i).toDouble()
                if (c > 0) all.add(c)
                if (s.usedInFix(i)) { used++; sumUsed += c }
            }
            satUsed = used; satView = s.satelliteCount
            all.sortDescending()
            cn0Max = all.firstOrNull() ?: Double.NaN
            // Середнє — по супутниках у фіксі; без фіксу — по 4 найсильніших.
            cn0Avg = if (used > 0) sumUsed / used else if (all.isNotEmpty()) all.take(4).average() else Double.NaN
        }
        override fun onStopped() { satUsed = -1; satView = -1; cn0Avg = Double.NaN; cn0Max = Double.NaN }
    }

    // Автоскидання A-GPS (лише з «Захистом від глушіння»): якщо після глушіння/підміни приймач «застряг».
    private var noFixSince = 0L
    private var noFixAnySince = 0L
    private var spoofSince = 0L
    private var lastReset = 0L
    private var resetNote = ""

    /** Скинути допоміжні дані GPS (як «Reset A-GPS»): приймач шукає супутники заново, свіжий час/дані з інтернету. */
    @SuppressLint("MissingPermission")
    fun resetAgps(reason: String) {
        lastReset = System.currentTimeMillis()
        resetNote = "скидання GPS: $reason"
        resetAgpsNow(ctx)
        try {
            lm?.removeUpdates(this)
            lm?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
            if (dr && lm?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true)
                lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 10_000L, 0f, this, Looper.getMainLooper())
        } catch (_: Exception) {}
    }

    companion object {
        /** Активний GPS (сесія з авто або тест) — для ручного скидання з меню мапи. */
        @Volatile var current: Gps? = null

        fun resetAgpsNow(ctx: Context) {
            val lm = ctx.getSystemService(LocationManager::class.java) ?: return
            for (cmd in listOf("delete_aiding_data", "force_time_injection", "force_psds_injection", "force_xtra_injection")) {
                try { lm.sendExtraCommand(LocationManager.GPS_PROVIDER, cmd, null) } catch (_: Exception) {}
            }
        }
    }

    private val tickTask = object : Runnable {
        override fun run() {
            if (!running) return
            try { tick() } catch (_: Exception) {}
            main.postDelayed(this, 1000L)
        }
    }

    @SuppressLint("MissingPermission")
    fun start() {
        Voice.init(ctx)
        running = true
        try {
            lm?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
            LoggerState.gpsOn = true
            LoggerState.gpsStatus = "GPS: чекаю супутники"
            current = this
            try { lm?.registerGnssStatusCallback(gnssCb, main) } catch (_: Exception) {}
        } catch (e: Exception) {
            LoggerState.gpsOn = false
            LoggerState.gpsStatus = "GPS: ${e.message}"
        }
        if (dr) {
            try {
                if (lm?.isProviderEnabled(LocationManager.NETWORK_PROVIDER) == true)
                    lm.requestLocationUpdates(LocationManager.NETWORK_PROVIDER, 10_000L, 0f, this, Looper.getMainLooper())
            } catch (_: Exception) {}
            val gyro = sm?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            val g = sm?.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            if (gyro != null && g != null) {
                hasGyro = true
                sm.registerListener(this, gyro, SensorManager.SENSOR_DELAY_GAME, main)
                sm.registerListener(this, g, SensorManager.SENSOR_DELAY_GAME, main)
            }
        }
        main.postDelayed(tickTask, 1000L)
    }

    fun stop() {
        running = false
        saveParked(force = true)
        main.removeCallbacks(tickTask)
        try { lm?.removeUpdates(this) } catch (_: Exception) {}
        try { lm?.unregisterGnssStatusCallback(gnssCb) } catch (_: Exception) {}
        if (current === this) current = null
        try { sm?.unregisterListener(this) } catch (_: Exception) {}
        LoggerState.gpsOn = false
        LoggerState.gpsSpeed = Double.NaN
        LoggerState.limit = 0
        LoggerState.limitSrc = 0
        LoggerState.camDist = -1
        LoggerState.gpsStatus = ""
        LoggerState.posSrc = ""
        LoggerState.posLat = Double.NaN
        LoggerState.posLon = Double.NaN
        LoggerState.rawLat = Double.NaN
        LoggerState.gpsSpoof = false
        LoggerState.gpsNote = ""
        val w = writer
        writer = null
        LoggerState.gpsChunkUri = null
        LoggerState.gpsChunkName = null
        if (w != null) exec.execute { w.close(); store.archiveChunk(w.uri, w.name) }
    }

    override fun onLocationChanged(loc: Location) {
        val acc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else Double.NaN
        val spd = if (loc.hasSpeed()) loc.speed * 3.6 else Double.NaN
        val brg = if (loc.hasBearing() && !spd.isNaN() && spd > 5) loc.bearing.toDouble() else Double.NaN
        val healthy = loc.provider == LocationManager.GPS_PROVIDER && !acc.isNaN() && acc <= 15 &&
            satUsed >= 6 && !cn0Avg.isNaN() && cn0Avg in 20.0..40.0
        val f = Nav.Fix(System.currentTimeMillis(), loc.latitude, loc.longitude, acc, spd, brg, healthy)
        if (loc.provider == LocationManager.NETWORK_PROVIDER) { netFix = f; return }
        gpsFix = f
        LoggerState.gpsSpeed = spd
        LoggerState.gpsAcc = acc
    }

    /**
     * Запам'ятати місце і напрямок (для старту наступної поїздки без GPS).
     * Лише з руху авто (OBD-швидкість > 5): після зупинки телефон могли винести з авто —
     * зб. 21: 01.12 збереглися місце і курс пішохода (190°), а авто стояло курсом 123°.
     */
    private fun saveParked(force: Boolean) {
        lastSave = System.currentTimeMillis()
        val la = driveLat; val lo = driveLon; val h = driveHead
        if (la.isNaN() || h.isNaN()) return
        prefs.parked = Triple(la, lo, h)
    }
    private var driveLat = Double.NaN; private var driveLon = Double.NaN; private var driveHead = Double.NaN

    // ---------------- датчики ----------------

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_GRAVITY -> { System.arraycopy(e.values, 0, grav, 0, 3); gravOk = true }
            Sensor.TYPE_ACCELEROMETER -> {
                // Немає датчика гравітації — низькочастотний фільтр акселерометра.
                for (i in 0..2) grav[i] = grav[i] * 0.95f + e.values[i] * 0.05f
                gravOk = true
            }
            Sensor.TYPE_GYROSCOPE -> {
                val ns = e.timestamp
                val dt = if (lastGyroNs == 0L) 0.0 else (ns - lastGyroNs) / 1e9
                lastGyroNs = ns
                if (!gravOk || dt <= 0 || dt > 0.5) return
                val gn = sqrt((grav[0] * grav[0] + grav[1] * grav[1] + grav[2] * grav[2]).toDouble())
                if (gn < 1) return
                // Обертання навколо «вгору» (проти год. стрілки, якщо дивитись згори) → курс зменшується.
                val upRate = (e.values[0] * grav[0] + e.values[1] * grav[1] + e.values[2] * grav[2]) / gn
                val cw = -Math.toDegrees(upRate)
                yawRateNow = yawRateNow * 0.9 + cw * 0.1
                yawAcc += (cw - gyroBias) * dt
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    // ---------------- такт ----------------

    private fun tick() {
        val now = System.currentTimeMillis()
        val obd = if (LoggerState.connected) LoggerState.values?.let { Fuel.speed(it) } ?: Double.NaN else Double.NaN

        // Свіжий GPS-фікс (з минулого такту) і позиція з мережі (до 60 с).
        val fix = gpsFix?.takeIf { it.t > usedFixT && now - it.t < 2500 }
        if (fix != null) usedFixT = fix.t
        val gpsAlive = gpsFix?.let { now - it.t < 3000 } == true
        val net = netFix?.takeIf { now - it.t < 60_000 }

        // Поворот за такт; на стоянці — уточнення зміщення нуля гіроскопа.
        var dH = Double.NaN
        if (hasGyro) {
            dH = yawAcc; yawAcc = 0.0
            if (!obd.isNaN() && obd < 0.5) { gyroBias = gyroBias * 0.95 + yawRateNow * 0.05; dH = 0.0 }
        }
        val turning = abs(yawRateNow - gyroBias) > 3.0

        val o = nav.tick(now, fix, obd, dH, turning, net, SpeedMap.data)

        LoggerState.posSrc = o.src
        // Останнє місце і курс, коли авто їхало (> 5 км/год) — це і є стоянка; після зупинки не оновлюємо.
        if (!obd.isNaN() && obd > 5 && (o.src == "gps" || o.src == "dr") && o.errM <= 50 &&
            !o.lat.isNaN() && !o.heading.isNaN()) { driveLat = o.lat; driveLon = o.lon; driveHead = o.heading }
        if (now - lastSave > 10_000) saveParked(force = false)
        LoggerState.posLat = o.lat
        LoggerState.posLon = o.lon
        LoggerState.posHeading = o.heading
        LoggerState.posT = now
        val rejected = o.raw != null && o.src != "gps"
        LoggerState.rawLat = if (rejected) o.raw!!.lat else Double.NaN
        LoggerState.rawLon = if (rejected) o.raw!!.lon else Double.NaN
        if (o.src == "gps" || o.src == "dr") Track.add(o.lat, o.lon, o.src == "gps")
        LoggerState.posErr = o.errM
        LoggerState.gpsSpoof = o.spoof
        LoggerState.gpsNote = o.note
        val lf = gpsFix
        val sats = if (satView >= 0) String.format(Locale.US, " · супутники %d/%d", maxOf(satUsed, 0), satView) +
            (if (!cn0Avg.isNaN()) String.format(Locale.US, ", сигнал %.0f дБ", cn0Avg) else "") else ""
        // Ознака глушіння: супутники видно, але сигнал слабкий і фіксу немає.
        val jam = !gpsAlive && satView > 0 && !cn0Avg.isNaN() && cn0Avg < 22
        // Ознака підміни (зб. 21, поїздка 01.12): супутників багато і сигнал сильний, а фіксу немає довше хвилини.
        val strongNoFix = !gpsAlive && satView >= 8 && !cn0Avg.isNaN() && cn0Avg >= 35 &&
            noFixAnySince > 0 && now - noFixAnySince > 60_000L
        noFixAnySince = if (gpsAlive) 0L else if (noFixAnySince == 0L) now else noFixAnySince
        LoggerState.gpsStatus = when {
            lf == null && !gpsAlive -> "GPS: чекаю супутники"
            !gpsAlive -> "GPS: немає сигналу"
            lf!!.acc.isNaN() -> "GPS: є сигнал"
            else -> String.format(Locale.US, "GPS: ±%.0f м", lf.acc)
        } + sats + (if (jam) " · схоже на глушіння" else if (strongNoFix) " · сильний сигнал без фіксу — схоже на підміну" else "")

        // Автоскидання A-GPS: немає фіксу ≥ 3 хв на ходу або «підміна» ≥ 3 хв; не частіше ніж раз на 10 хв.
        if (dr) {
            val moving = !obd.isNaN() && obd > 10
            // Зупинки (світлофор, затор) лічильник не обнуляють — лише фікс (зб. 21: у місті 3 хв поспіль на ходу не набиралось).
            noFixSince = if (gpsAlive) 0L else if (noFixSince == 0L && moving) now else noFixSince
            spoofSince = if (!o.spoof) 0L else if (spoofSince == 0L) now else spoofSince
            if (now - lastReset > 10 * 60_000L) {
                if (noFixSince > 0 && moving && now - noFixSince > 3 * 60_000L) { resetAgps("немає фіксу 3 хв"); noFixSince = 0L }
                else if (spoofSince > 0 && now - spoofSince > 3 * 60_000L) { resetAgps("підміна 3 хв"); spoofSince = 0L }
            }
        }

        // Ліміт і камера.
        val d = SpeedMap.data
        var lim = 0; var src = 0
        var camD = -1; var camL = 0
        if (d != null && o.src != "") {
            if (o.src == "net") {
                // Позиція з мережі — лише «населений пункт / поза ним».
                lim = if (SpeedMap.inSettlement(d, Math.round(o.lat * 1e5).toInt(), Math.round(o.lon * 1e5).toInt())) 50 else 90
                src = 4
            } else if (o.errM.isNaN() || o.errM <= (if (o.src == "gps") 40.0 else 200.0)) {
                val r = SpeedMap.limitAt(d, o.lat, o.lon, lastRoad)
                lim = r.limit; src = r.src; lastRoad = r.road
                val c = SpeedMap.cameraAhead(d, o.lat, o.lon, o.heading)
                if (c != null) {
                    camD = c.second.toInt(); camL = c.first.limit
                    CamAlert.update(c.first, c.second)
                }
            }
        }
        LoggerState.limit = lim
        LoggerState.limitSrc = src
        LoggerState.camDist = camD
        LoggerState.camLimit = camL
        SpeedAlert.update(prefs, if (!obd.isNaN()) obd else fix?.speed ?: Double.NaN, lim)

        if (o.src == "" && fix == null && satView < 0 && resetNote.isEmpty()) return   // нічого писати

        // Запис; щогодини — новий шматок, старий в архів.
        var w = writer
        if (w == null || store.hourChanged(w.start, now)) {
            val old = w
            w = try { store.openGps() } catch (_: Exception) { null }
            writer = w
            if (old != null) exec.execute { old.close(); store.archiveChunk(old.uri, old.name) }
        }
        fun f(x: Double, dec: Int) = if (x.isNaN()) "" else String.format(Locale.US, "%.${dec}f", x)
        val raw = o.raw
        w?.write(now, listOf(
            f(o.lat, 6), f(o.lon, 6), f(o.errM, 0),
            f(fix?.speed ?: Double.NaN, 1), f(fix?.bearing ?: Double.NaN, 0), f(obd, 0),
            if (lim > 0) lim.toString() else "", src.toString(),
            if (camD >= 0) camD.toString() else "", if (camD >= 0 && camL > 0) camL.toString() else "",
            o.src, o.note + (if (o.spoof) " (підміна?)" else ""),
            f(raw?.lat ?: Double.NaN, 6), f(raw?.lon ?: Double.NaN, 6), f(raw?.acc ?: Double.NaN, 0),
            f(o.heading, 0), if (dr) String.format(Locale.US, "%.3f", nav.speedK) else "",
            if (satUsed >= 0) satUsed.toString() else "", if (satView >= 0) satView.toString() else "",
            f(cn0Avg, 1), f(cn0Max, 1), resetNote,
        ))
        resetNote = ""
    }

    // Для Android 10 (на 11+ мають реалізацію за замовчуванням).
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) {
        if (provider == LocationManager.GPS_PROVIDER) LoggerState.gpsStatus = "GPS вимкнено в телефоні"
    }

    private fun beep() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 300)
            main.postDelayed({ tg.release() }, 800)
        } catch (_: Exception) {}
    }
}

/**
 * Тест (меню мапи): GPS телефона без підключення до авто — позиція, ліміти, камери, мапа,
 * запис gps_*.csv. Вимикається при виході з мапи або коли починається сесія з авто.
 */
object TestGps {
    private var g: Gps? = null
    val on: Boolean get() = g != null

    fun start(ctx: Context) {
        if (g != null || LoggerState.gpsOn) return
        val app = ctx.applicationContext
        g = Gps(app, LogStore(app)).also { it.start() }
    }

    fun stop() {
        val x = g ?: return
        g = null
        x.stop()
    }
}

/**
 * Голос про камеру (зб. 20): «Попереду камера», коли камера з'являється (≤ 800 м),
 * і «Камера близько» — за 300 м. Для кожної камери — по разу.
 */
object CamAlert {
    private var far: SpeedMap.Cam? = null
    private var near: SpeedMap.Cam? = null

    fun update(cam: SpeedMap.Cam, dist: Double) {
        if (dist < 300 && near !== cam) { near = cam; far = cam; Voice.say("Камера близько"); return }
        if (dist <= 800 && far !== cam) { far = cam; Voice.say("Попереду камера") }
    }
}

/**
 * Звук перевищення (зб. 20), разом з «Підсвіткою відносно ліміту»:
 * перша межа (жовта) — гучне «Біііп — Бііп» при вході;
 * друга межа (червона) — голосом випадкова фраза одразу і далі кожні 10 с, поки триває
 * (та сама фраза двічі поспіль не повторюється).
 * Вихід із рівня — коли швидкість опустилась на 3 км/год нижче межі.
 */
object SpeedAlert {
    private var level = 0
    private var lastRed = 0L

    fun update(prefs: Prefs, speed: Double, limit: Int) {
        if (!prefs.speedHighlight || speed.isNaN() || limit <= 0) { level = 0; return }
        val y = limit + prefs.warnYellow; val r = limit + prefs.warnRed
        val now = System.currentTimeMillis()
        val newLevel = when {
            speed >= r -> 2
            level == 2 && speed >= r - 3 -> 2
            speed >= y -> 1
            level >= 1 && speed >= y - 3 -> 1
            else -> 0
        }
        if (newLevel == 2 && (level != 2 || now - lastRed >= 10_000)) { lastRed = now; Voice.say(phrase()) }
        else if (newLevel == 1 && level == 0) Voice.beepTwice()
        level = newLevel
    }

    private val PHRASES = listOf("Ой-йой", "Не треба", "Ай-яй-яй", "Пригальмуй", "Впевнені?")
    private var last = -1
    private fun phrase(): String {
        var i = kotlin.random.Random.nextInt(PHRASES.size)
        if (i == last) i = (i + 1 + kotlin.random.Random.nextInt(PHRASES.size - 1)) % PHRASES.size
        last = i
        return PHRASES[i]
    }
}
