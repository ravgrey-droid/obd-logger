package ua.obdlogger

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class FileItem(val uri: Uri, val name: String, val size: Long, val modified: Long)

class PendingEvent(
    val id: Int,
    val mark: Long,
    val before: Int,
    val after: Int,
) {
    val until: Long get() = mark + after * 60_000L
    val notes = ArrayList<String>()
    @Volatile var uri: Uri? = null
    var name: String = ""
}

/** Пише CSV у Download/OBDLogger через MediaStore (без дозволів на сховище). */
class EventStore(private val ctx: Context) {
    private val relPath = Environment.DIRECTORY_DOWNLOADS + "/OBDLogger"
    private val resolver get() = ctx.contentResolver

    private fun create(name: String): Uri? {
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, "text/csv")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relPath)
        }
        return resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)
    }

    private fun header(cols: List<Int>) =
        "time,t_s,mark," + cols.joinToString(",") { Pids.colName(it) }

    private fun legend(sb: StringBuilder, car: String) {
        sb.append("# авто: ").append(car).append('\n')
        sb.append("# fuel_sys: 1=розімкнений (холодний), 2=замкнений (лямбда), 4=розімкнений (навантаження/відсічка), 8=розімкнений (несправність), 16=замкнений з несправністю\n")
        sb.append("# повільні параметри (ect, iat, ltft, fuel_sys...) опитуються раз на 5 циклів і протягуються між опитуваннями\n")
    }

    fun writeEvent(ev: PendingEvent, rows: List<Sample>, car: String): Uri? {
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(ev.mark))
        ev.name = "event_$stamp.csv"
        val uri = create(ev.name) ?: return null
        val cols = (0 until Pids.N).filter { i -> rows.any { !it.v[i].isNaN() } }
        val markIdx = rows.indices.minByOrNull { kotlin.math.abs(rows[it].t - ev.mark) } ?: -1
        val tf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
        val sb = StringBuilder()
        sb.append("# OBD Логер — подія\n")
        sb.append("# позначка: ").append(tf.format(Date(ev.mark))).append('\n')
        sb.append("# вікно: ").append(ev.before).append(" хв до, ").append(ev.after).append(" хв після\n")
        synchronized(ev.notes) { for (n in ev.notes) sb.append("# примітка: ").append(n.replace('\n', ' ')).append('\n') }
        legend(sb, car)
        if (rows.isEmpty()) sb.append("# УВАГА: у буфері немає даних (адаптер/ЕБУ не був підключений)\n")
        sb.append(header(cols)).append('\n')
        rows.forEachIndexed { idx, s ->
            sb.append(tf.format(Date(s.t))).append(',')
            sb.append(String.format(Locale.US, "%.1f", (s.t - ev.mark) / 1000.0)).append(',')
            sb.append(if (idx == markIdx) "1" else "").append(',')
            sb.append(cols.joinToString(",") { Pids.fmt(it, s.v[it]) }).append('\n')
        }
        resolver.openOutputStream(uri, "w")?.use { it.write(sb.toString().toByteArray()) }
        LoggerState.filesVersion++
        return uri
    }

    fun appendNote(uri: Uri, text: String): Boolean {
        val t = SimpleDateFormat("HH:mm", Locale.US).format(Date())
        val line = "# примітка (додано $t): ${text.replace('\n', ' ')}\n"
        return try {
            resolver.openOutputStream(uri, "wa")?.use { it.write(line.toByteArray()) } != null
        } catch (_: Exception) {
            false
        }
    }

    fun openTrip(cols: List<Int>, car: String): TripWriter? {
        val start = System.currentTimeMillis()
        val name = "trip_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(start)) + ".csv"
        val uri = create(name) ?: return null
        val os = resolver.openOutputStream(uri, "w") ?: return null
        val w = BufferedWriter(OutputStreamWriter(os, Charsets.UTF_8))
        val sb = StringBuilder("# OBD Логер — поїздка\n")
        legend(sb, car)
        sb.append("# протокол: ").append(LoggerState.protocol).append(", адаптер: ").append(LoggerState.adapter).append('\n')
        sb.append(header(cols)).append('\n')
        w.write(sb.toString())
        w.flush()
        LoggerState.filesVersion++
        return TripWriter(w, cols, start)
    }

    fun list(): List<FileItem> {
        val res = ArrayList<FileItem>()
        val proj = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.DATE_MODIFIED,
        )
        try {
            resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, proj,
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("%OBDLogger%"),
                "${MediaStore.MediaColumns.DATE_ADDED} DESC",
            )?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getLong(0)
                    res.add(
                        FileItem(
                            ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, id),
                            c.getString(1) ?: "?", c.getLong(2), c.getLong(3) * 1000,
                        )
                    )
                }
            }
        } catch (_: Exception) {}
        return res
    }

    fun delete(uri: Uri) {
        try { resolver.delete(uri, null, null) } catch (_: Exception) {}
        LoggerState.filesVersion++
    }
}

class TripWriter(private val w: BufferedWriter, private val cols: List<Int>, private val start: Long) {
    private val tf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private var n = 0

    fun write(s: Sample) {
        try {
            w.write(tf.format(Date(s.t)))
            w.write(",")
            w.write(String.format(Locale.US, "%.1f", (s.t - start) / 1000.0))
            w.write(",,")
            w.write(cols.joinToString(",") { Pids.fmt(it, s.v[it]) })
            w.write("\n")
            if (++n % 10 == 0) w.flush()
        } catch (_: Exception) {}
    }

    fun mark(t: Long, id: Int) {
        try {
            w.write(tf.format(Date(t)) + "," + String.format(Locale.US, "%.1f", (t - start) / 1000.0) + ",$id\n")
            w.flush()
        } catch (_: Exception) {}
    }

    fun close() {
        try { w.flush(); w.close() } catch (_: Exception) {}
    }
}
