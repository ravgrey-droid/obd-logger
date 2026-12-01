package ua.obdlogger

import android.content.Context
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Подія «Проблема»: час натискання + опис, який додається пізніше в застосунку. */
class ProblemEvent(
    val id: Long,
    val t: Long,
    var problem: String = "",
    var timing: String = "",
    var note: String = "",
    var describedAt: Long = 0,
    /** Уже надіслано в архіві — у списку «Події» не показується, але лишається в events_*.csv свого дня. */
    var exported: Boolean = false,
) {
    val described get() = problem.isNotEmpty() || note.isNotEmpty()
}

/**
 * Зберігає події у внутрішньому файлі events.json і щоразу дублює події дня
 * в архів дня (obd_РРРР-ММ-ДД.zip → events_РРРРММДД.csv).
 */
object Events {
    val PROBLEMS = listOf("Оберти плавають довго", "Оберти плавають коротко", "Вібрації двигуна", "Проблема навігації")
    const val OTHER = "Інше"
    val TIMINGS = listOf("Під час проблеми", "Після проблеми")

    private val lock = Any()
    private fun file(ctx: Context) = File(ctx.filesDir, "events.json")

    fun load(ctx: Context): MutableList<ProblemEvent> = synchronized(lock) {
        val res = ArrayList<ProblemEvent>()
        try {
            val f = file(ctx)
            if (f.exists()) {
                val arr = JSONArray(f.readText())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    res.add(
                        ProblemEvent(
                            o.getLong("id"), o.getLong("t"),
                            o.optString("problem"), o.optString("timing"),
                            o.optString("note"), o.optLong("describedAt"),
                            o.optBoolean("exported", false),
                        )
                    )
                }
            }
        } catch (_: Exception) {}
        res
    }

    private fun save(ctx: Context, list: List<ProblemEvent>) = synchronized(lock) {
        val arr = JSONArray()
        for (e in list) {
            arr.put(
                JSONObject()
                    .put("id", e.id).put("t", e.t)
                    .put("problem", e.problem).put("timing", e.timing)
                    .put("note", e.note).put("describedAt", e.describedAt)
                    .put("exported", e.exported)
            )
        }
        file(ctx).writeText(arr.toString())
    }

    /** Натиснули «Проблема»: фіксуємо час, сигнал, оновлюємо архів дня (у фоні). */
    fun mark(ctx: Context): ProblemEvent {
        val now = System.currentTimeMillis()
        val e = ProblemEvent(now, now)
        synchronized(lock) {
            val list = load(ctx)
            list.add(e)
            save(ctx, list)
        }
        LoggerState.filesVersion++
        beep()
        Thread { exportDay(ctx.applicationContext, e.t) }.start()
        return e
    }

    fun update(ctx: Context, e: ProblemEvent) {
        synchronized(lock) {
            val list = load(ctx)
            val i = list.indexOfFirst { it.id == e.id }
            if (i >= 0) list[i] = e else list.add(e)
            save(ctx, list)
        }
        LoggerState.filesVersion++
        Thread { exportDay(ctx.applicationContext, e.t) }.start()
    }

    /** Події для списку «Події» (ще не надіслані). */
    fun visible(ctx: Context): List<ProblemEvent> = load(ctx).filter { !it.exported }

    /**
     * Після експорту: спершу кожен день, де є неекспортовані події, ще раз пишеться у свій архів,
     * потім усі події позначаються надісланими (список «Події» стає порожнім).
     * Надіслані старші за 14 днів видаляються зовсім — їхні архіви вже готові.
     */
    fun markExported(ctx: Context, onlyDay: String? = null) {
        // onlyDay — «yyyy-MM-dd»: лише події цього дня; null — усі.
        val key = onlyDay?.replace("-", "")
        val days = load(ctx).filter { !it.exported && (key == null || dayKey(it.t) == key) }
            .map { dayKey(it.t) to it.t }.distinctBy { it.first }
        for ((_, t) in days) exportDay(ctx, t)
        synchronized(lock) {
            val cutoff = System.currentTimeMillis() - 14L * 24 * 3600 * 1000
            val list = load(ctx).filter { !(it.exported && it.t < cutoff) }
            list.forEach { if (key == null || dayKey(it.t) == key) it.exported = true }
            save(ctx, list)
        }
        LoggerState.filesVersion++
    }

    private fun dayKey(t: Long) = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(t))

    private fun csv(s: String) = "\"" + s.replace("\"", "\"\"").replace('\n', ' ') + "\""

    /** Події дня → events_РРРРММДД.csv в архіві дня. */
    fun exportDay(ctx: Context, t: Long) {
        val key = dayKey(t)
        val day = load(ctx).filter { dayKey(it.t) == key }.sortedBy { it.t }
        val tf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val sb = StringBuilder("# Sandero Logbook — події «Проблема». time = момент натискання кнопки\n")
        sb.append("id,time,problem,timing,note,described_at\n")
        for (e in day) {
            sb.append(e.id).append(',')
                .append(tf.format(Date(e.t))).append(',')
                .append(csv(e.problem)).append(',')
                .append(csv(e.timing)).append(',')
                .append(csv(e.note)).append(',')
                .append(if (e.describedAt > 0) tf.format(Date(e.describedAt)) else "")
                .append('\n')
        }
        val zip = "obd_" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(t)) + ".zip"
        try { LogStore(ctx).putInArchive(zip, "events_$key.csv", sb.toString().toByteArray()) } catch (_: Exception) {}
    }

    private fun beep() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 400)
            Handler(Looper.getMainLooper()).postDelayed({ tg.release() }, 1000)
        } catch (_: Exception) {}
    }
}
