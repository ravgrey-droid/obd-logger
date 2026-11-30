package ua.obdlogger

import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.Looper
import java.util.Locale
import java.util.concurrent.Executors

/**
 * GPS під час сесії: раз на секунду — координати, ліміт з карти, камера попереду,
 * запис у gps_*.csv (погодинні шматки → архів дня).
 */
class Gps(private val ctx: Context, private val store: LogStore) : LocationListener {

    private val lm = ctx.getSystemService(LocationManager::class.java)
    private val exec = Executors.newSingleThreadExecutor()
    @Volatile private var writer: GpsWriter? = null
    private var lastRoad = -1
    private var beepedCam: SpeedMap.Cam? = null

    @SuppressLint("MissingPermission")
    fun start() {
        try {
            lm?.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, this, Looper.getMainLooper())
            LoggerState.gpsOn = true
            LoggerState.gpsStatus = "GPS: чекаю супутники"
        } catch (e: Exception) {
            LoggerState.gpsOn = false
            LoggerState.gpsStatus = "GPS: ${e.message}"
        }
    }

    fun stop() {
        try { lm?.removeUpdates(this) } catch (_: Exception) {}
        LoggerState.gpsOn = false
        LoggerState.gpsSpeed = Double.NaN
        LoggerState.limit = 0
        LoggerState.limitSrc = 0
        LoggerState.camDist = -1
        LoggerState.gpsStatus = ""
        val w = writer
        writer = null
        LoggerState.gpsChunkUri = null
        LoggerState.gpsChunkName = null
        if (w != null) exec.execute { w.close(); store.archiveChunk(w.uri, w.name) }
    }

    override fun onLocationChanged(loc: Location) {
        val now = System.currentTimeMillis()
        val la = loc.latitude
        val lo = loc.longitude
        val acc = if (loc.hasAccuracy()) loc.accuracy.toDouble() else Double.NaN
        val spd = if (loc.hasSpeed()) loc.speed * 3.6 else Double.NaN
        val brg = if (loc.hasBearing() && !spd.isNaN() && spd > 5) loc.bearing.toDouble() else Double.NaN
        LoggerState.gpsSpeed = spd
        LoggerState.gpsAcc = acc
        LoggerState.gpsStatus = if (acc.isNaN()) "GPS: є сигнал" else String.format(Locale.US, "GPS: ±%.0f м", acc)

        // Ліміт і камера — лише за пристойної точності.
        val d = SpeedMap.data
        var lim = 0; var src = 0
        var camD = -1; var camL = 0
        if (d != null && (acc.isNaN() || acc <= 40)) {
            val r = SpeedMap.limitAt(d, la, lo, lastRoad)
            lim = r.limit; src = r.src; lastRoad = r.road
            val c = SpeedMap.cameraAhead(d, la, lo, brg)
            if (c != null) {
                camD = c.second.toInt(); camL = c.first.limit
                if (c.second < 300 && beepedCam !== c.first) { beepedCam = c.first; beep() }
            }
        }
        LoggerState.limit = lim
        LoggerState.limitSrc = src
        LoggerState.camDist = camD
        LoggerState.camLimit = camL

        // Запис; щогодини — новий шматок, старий в архів.
        var w = writer
        if (w == null || store.hourChanged(w.start, now)) {
            val old = w
            w = try { store.openGps() } catch (_: Exception) { null }
            writer = w
            if (old != null) exec.execute { old.close(); store.archiveChunk(old.uri, old.name) }
        }
        val obd = LoggerState.values?.let { Fuel.speed(it) } ?: Double.NaN
        fun f(x: Double, dec: Int) = if (x.isNaN()) "" else String.format(Locale.US, "%.${dec}f", x)
        w?.write(now, listOf(
            String.format(Locale.US, "%.6f", la), String.format(Locale.US, "%.6f", lo),
            f(acc, 0), f(spd, 1), f(brg, 0), f(obd, 0),
            if (lim > 0) lim.toString() else "", src.toString(),
            if (camD >= 0) camD.toString() else "", if (camD >= 0 && camL > 0) camL.toString() else "",
        ))
    }

    // Для Android 10 (на 11+ мають реалізацію за замовчуванням).
    @Deprecated("Deprecated in Java")
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    override fun onProviderEnabled(provider: String) {}
    override fun onProviderDisabled(provider: String) { LoggerState.gpsStatus = "GPS вимкнено в телефоні" }

    private fun beep() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP, 300)
            android.os.Handler(Looper.getMainLooper()).postDelayed({ tg.release() }, 800)
        } catch (_: Exception) {}
    }
}
