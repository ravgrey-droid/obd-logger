package ua.obdlogger

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.TrafficStats
import android.os.BatteryManager
import android.os.Debug
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import java.util.Locale
import kotlin.math.abs

/**
 * Ресурси застосунку і акумулятор телефона (раз на 10 с).
 * Android не дає звичайному застосунку його власну частку споживання акумулятора —
 * тож показуємо навантаження процесора нашим процесом, пам'ять, мережу і загальний розряд телефона.
 */
object ResMon {
    private const val PERIOD = 10_000L
    private val h = Handler(Looper.getMainLooper())
    private var app: Context? = null
    private var started = false

    private var lastWall = 0L; private var lastCpu = 0L
    private var firstWall = 0L; private var firstCpu = 0L
    private var rx0 = 0L; private var tx0 = 0L

    // Розряд: точка відліку від моменту, коли телефон відключено від зарядки.
    private var dischStartT = 0L; private var dischStartPct = -1.0
    private var wasCharging: Boolean? = null
    // Середній струм за сесію логера.
    private var curSum = 0.0; private var curN = 0

    @Volatile var text = "збираю дані…"
        private set

    private val tick = object : Runnable {
        override fun run() { try { sample() } catch (_: Exception) {}; h.postDelayed(this, PERIOD) }
    }

    fun start(ctx: Context) {
        if (started) return
        started = true
        app = ctx.applicationContext
        firstWall = SystemClock.elapsedRealtime(); firstCpu = Process.getElapsedCpuTime()
        lastWall = firstWall; lastCpu = firstCpu
        rx0 = TrafficStats.getUidRxBytes(Process.myUid()); tx0 = TrafficStats.getUidTxBytes(Process.myUid())
        h.postDelayed(tick, 1000)
    }

    private fun sample() {
        val ctx = app ?: return
        val wall = SystemClock.elapsedRealtime(); val cpu = Process.getElapsedCpuTime()
        val cpuNow = if (wall > lastWall) (cpu - lastCpu) * 100.0 / (wall - lastWall) else 0.0
        val cpuAvg = if (wall > firstWall) (cpu - firstCpu) * 100.0 / (wall - firstWall) else 0.0
        lastWall = wall; lastCpu = cpu
        val pssMb = Debug.getPss() / 1024.0
        val rx = TrafficStats.getUidRxBytes(Process.myUid()) - rx0
        val tx = TrafficStats.getUidTxBytes(Process.myUid()) - tx0

        val bi = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val lvl = bi?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = bi?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val st = bi?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val temp = (bi?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE)
        val charging = st == BatteryManager.BATTERY_STATUS_CHARGING || st == BatteryManager.BATTERY_STATUS_FULL
        val pct = if (lvl >= 0 && scale > 0) lvl * 100.0 / scale else -1.0
        val bm = ctx.getSystemService(BatteryManager::class.java)
        var curMa = Double.NaN
        try {
            val raw = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            if (raw != Int.MIN_VALUE && raw != 0) {
                // Виробники пишуть то мкА, то мА, і з різним знаком — беремо модуль.
                curMa = abs(raw.toDouble()).let { if (it > 20_000) it / 1000.0 else it }
            }
        } catch (_: Exception) {}

        val now = System.currentTimeMillis()
        if (wasCharging != charging || dischStartPct < 0) {
            wasCharging = charging
            dischStartT = now; dischStartPct = pct
        }
        if (LoggerState.running && !curMa.isNaN() && !charging) { curSum += curMa; curN++ }

        val sessionMin = if (LoggerState.running) (now - LoggerState.sessionStart) / 60000 else -1L
        text = buildString {
            append(String.format(Locale.US, "Процесор (застосунок): %.1f %% зараз, %.1f %% у середньому", cpuNow, cpuAvg))
            append(String.format(Locale.US, "\nПам'ять: %.0f МБ", pssMb))
            append(String.format(Locale.US, "\nМережа з запуску: ↓ %.1f МБ, ↑ %.2f МБ", rx / 1e6, tx / 1e6))
            if (sessionMin >= 0) {
                append("\nСесія логера: ").append(String.format(Locale.US, "%d:%02d", sessionMin / 60, sessionMin % 60))
                append(" · процесор не засинає (wakelock)")
                if (LoggerState.gpsOn) append(" · GPS увімкнено")
            } else append("\nЛогер зупинено: wakelock і GPS не використовуються")
            append("\nАкумулятор телефона: ")
            append(if (pct >= 0) String.format(Locale.US, "%.0f %%", pct) else "—")
            append(if (charging) " · заряджається" else " · розряджається")
            if (!curMa.isNaN()) append(String.format(Locale.US, " · %.0f мА", curMa))
            if (temp != Int.MIN_VALUE) append(String.format(Locale.US, " · %.1f °C", temp / 10.0))
            val hours = (now - dischStartT) / 3_600_000.0
            if (!charging && hours >= 0.1 && pct >= 0 && dischStartPct >= 0) {
                append(String.format(Locale.US, "\nРозряд телефона: %.1f %%/год (за %.1f год без зарядки)",
                    (dischStartPct - pct) / hours, hours))
            }
            if (curN > 0) append(String.format(Locale.US, "\nСередній струм телефона під час сесій: %.0f мА", curSum / curN))
            append("\nЧастку саме цього застосунку Android показує лише в Налаштуваннях → Акумулятор.")
        }
    }
}
