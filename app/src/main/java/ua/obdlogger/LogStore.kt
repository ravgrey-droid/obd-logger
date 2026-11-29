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

/** Пише логи CSV у Download/OBDLogger через MediaStore (без дозволів на сховище). */
class LogStore(private val ctx: Context) {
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
        "time,t_s," + cols.joinToString(",") { Pids.colName(it) }

    private fun legend(sb: StringBuilder, car: String) {
        sb.append("# авто: ").append(car).append('\n')
        sb.append("# fuel_sys: 1=розімкнений (холодний), 2=замкнений (лямбда), 4=розімкнений (навантаження/відсічка), 8=розімкнений (несправність), 16=замкнений з несправністю\n")
        sb.append("# повільні параметри (ect, iat, ltft, fuel_sys...) опитуються раз на 5 циклів і протягуються між опитуваннями\n")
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
            w.write(",")
            w.write(cols.joinToString(",") { Pids.fmt(it, s.v[it]) })
            w.write("\n")
            if (++n % 10 == 0) w.flush()
        } catch (_: Exception) {}
    }

    fun close() {
        try { w.flush(); w.close() } catch (_: Exception) {}
    }
}
