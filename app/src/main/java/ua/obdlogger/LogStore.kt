package ua.obdlogger

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class FileItem(val uri: Uri, val name: String, val size: Long, val modified: Long)

/**
 * Логи в Download/OBDLogger через MediaStore (без дозволів на сховище).
 * Поточний шматок — trip_ДАТА_ЧАС.csv; щогодини (і в кінці сесії) він переноситься
 * в архів дня obd_РРРР-ММ-ДД.zip і видаляється.
 */
class LogStore(private val ctx: Context) {

    companion object {
        /** Один замок на архіви: сервіс і екран можуть писати в той самий zip. */
        private val lock = Any()
    }

    private val relPath = Environment.DIRECTORY_DOWNLOADS + "/OBDLogger"
    private val resolver get() = ctx.contentResolver

    private fun create(name: String, mime: String): Uri? {
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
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

    /** Новий погодинний шматок. sessionStart — початок поїздки (для t_s). */
    fun openTrip(cols: List<Int>, car: String, sessionStart: Long, part: Int): TripWriter? {
        val start = System.currentTimeMillis()
        val name = "trip_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(start)) + ".csv"
        val uri = create(name, "text/csv") ?: return null
        val os = resolver.openOutputStream(uri, "w") ?: return null
        val w = BufferedWriter(OutputStreamWriter(os, Charsets.UTF_8))
        val sb = StringBuilder("# Sandero Logbook — поїздка\n# застосунок: ${AppInfo.header(ctx)}\n")
        legend(sb, car)
        sb.append("# протокол: ").append(LoggerState.protocol).append(", адаптер: ").append(LoggerState.adapter).append('\n')
        sb.append("# PID від ЕБУ: ").append(LoggerState.supportedHex).append('\n')
        sb.append("# початок поїздки: ")
            .append(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(sessionStart)))
            .append(", частина ").append(part).append(" (t_s — від початку поїздки)\n")
        sb.append(header(cols)).append('\n')
        w.write(sb.toString())
        w.flush()
        LoggerState.chunkUri = uri
        LoggerState.chunkName = name
        LoggerState.filesVersion++
        return TripWriter(uri, name, w, cols, sessionStart, start)
    }

    /** Чи час переходити на новий шматок (змінилась година). */
    fun hourChanged(chunkStart: Long, now: Long): Boolean {
        val a = Calendar.getInstance().apply { timeInMillis = chunkStart }
        val b = Calendar.getInstance().apply { timeInMillis = now }
        return a.get(Calendar.HOUR_OF_DAY) != b.get(Calendar.HOUR_OF_DAY) ||
            a.get(Calendar.DAY_OF_YEAR) != b.get(Calendar.DAY_OF_YEAR)
    }

    /** trip_20261129_183507.csv → obd_2026-11-29.zip */
    private fun archiveNameFor(chunkName: String): String {
        val d = Regex("(?:trip|gps)_(\\d{4})(\\d{2})(\\d{2})_").find(chunkName)
            ?: return "obd_" + SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date()) + ".zip"
        val (y, m, dd) = d.destructured
        return "obd_$y-$m-$dd.zip"
    }

    private fun findByName(name: String): Uri? {
        try {
            resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, arrayOf(MediaStore.MediaColumns._ID),
                "${MediaStore.MediaColumns.DISPLAY_NAME} = ? AND ${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?",
                arrayOf(name, "%OBDLogger%"), null,
            )?.use { c ->
                if (c.moveToFirst()) return ContentUris.withAppendedId(MediaStore.Downloads.EXTERNAL_CONTENT_URI, c.getLong(0))
            }
        } catch (_: Exception) {}
        return null
    }

    /** Додає (або замінює) файл у архіві дня. */
    fun putInArchive(zipName: String, entryName: String, data: ByteArray): Uri? = synchronized(lock) {
        val existing = findByName(zipName)
        val tmp = File(ctx.cacheDir, "archive.tmp")
        ZipOutputStream(FileOutputStream(tmp)).use { zos ->
            if (existing != null) {
                resolver.openInputStream(existing)?.use { ins ->
                    ZipInputStream(ins).use { zis ->
                        var e = zis.nextEntry
                        while (e != null) {
                            if (e.name != entryName) {
                                zos.putNextEntry(ZipEntry(e.name).apply { time = e.time })
                                zis.copyTo(zos)
                                zos.closeEntry()
                            }
                            e = zis.nextEntry
                        }
                    }
                }
            }
            zos.putNextEntry(ZipEntry(entryName))
            zos.write(data)
            zos.closeEntry()
        }
        val uri = existing ?: create(zipName, "application/zip") ?: return@synchronized null
        resolver.openOutputStream(uri, "wt")?.use { out -> tmp.inputStream().use { it.copyTo(out) } }
        tmp.delete()
        LoggerState.filesVersion++
        uri
    }

    /** Переносить закритий шматок в архів дня і видаляє CSV. */
    fun archiveChunk(uri: Uri, name: String) {
        try {
            val data = resolver.openInputStream(uri)?.use { it.readBytes() } ?: return
            if (putInArchive(archiveNameFor(name), name, data) != null) delete(uri)
        } catch (_: Exception) {}
    }

    /** Кладе копії поточних (ще відкритих) шматків — лог і GPS — в архів перед відправкою. */
    fun snapshotCurrent() {
        snapshot(LoggerState.chunkUri, LoggerState.chunkName)
        snapshot(LoggerState.gpsChunkUri, LoggerState.gpsChunkName)
    }

    private fun snapshot(uri: Uri?, name: String?) {
        if (uri == null || name == null) return
        try {
            val data = resolver.openInputStream(uri)?.use { it.readBytes() } ?: return
            putInArchive(archiveNameFor(name), name, data)
        } catch (_: Exception) {}
    }

    /** Новий шматок GPS-логу gps_ДАТА_ЧАС.csv. */
    fun openGps(): GpsWriter? {
        val start = System.currentTimeMillis()
        val name = "gps_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(start)) + ".csv"
        val uri = create(name, "text/csv") ?: return null
        val os = resolver.openOutputStream(uri, "w") ?: return null
        val w = BufferedWriter(OutputStreamWriter(os, Charsets.UTF_8))
        w.write("# Sandero Logbook — GPS\n# застосунок: ${AppInfo.header(ctx)}\n")
        w.write("# limit_src: 1=тег maxspeed з карти, 2=зона з карти, 3=правило ПДР (населений пункт 50 / поза 90 / автомагістраль 130 / житлова 20), 0=немає\n")
        w.write("# карта: " + (LoggerState.mapInfo.ifEmpty { "не завантажена" }) + "\n")
        w.write("# sats_used/sats_view — супутники у фіксі / видно; cn0_avg_dbhz — середня сила сигналу (у фіксі; без фіксу — 4 найсильніших), cn0_max_dbhz — найсильніший. Норма просто неба ~30–45 дБГц; глушіння — сигнали падають < ~20 або зникають; підміна — підозріло однакові сильні сигнали. agps_reset — скидання допоміжних даних GPS\n")
        w.write("# limit_src 4 = приблизно за позицією з мережі (населений пункт 50 / поза 90)\n")
        w.write("# pos_src: gps / dr (розрахунок: OBD-швидкість + гіроскоп + дороги) / net (мережа); lat,lon — прийнята позиція, acc_m — її похибка; raw_* — сирий GPS-фікс; gps_note — чому фікс відкинуто; speed_k — поправка OBD-швидкості за GPS\n")
        w.write("time,lat,lon,acc_m,gps_speed_kmh,bearing_deg,obd_speed_kmh,limit_kmh,limit_src,cam_dist_m,cam_limit_kmh,pos_src,gps_note,raw_lat,raw_lon,raw_acc_m,heading_deg,speed_k,sats_used,sats_view,cn0_avg_dbhz,cn0_max_dbhz,agps_reset\n")
        w.flush()
        LoggerState.gpsChunkUri = uri
        LoggerState.gpsChunkName = name
        LoggerState.filesVersion++
        return GpsWriter(uri, name, w, start)
    }

    /** Шматки, що лишились неархівованими (застосунок закрили посеред запису, старі логи). */
    fun archiveOrphans() {
        val current = setOf(LoggerState.chunkUri, LoggerState.gpsChunkUri)
        for (f in list()) {
            if ((f.name.startsWith("trip_") || f.name.startsWith("gps_")) && f.name.endsWith(".csv") && f.uri !in current) {
                archiveChunk(f.uri, f.name)
            }
        }
    }

    /** Найсвіжіший архів дня. */
    fun latestArchive(): FileItem? =
        list().filter { it.name.startsWith("obd_") && it.name.endsWith(".zip") }.maxByOrNull { it.name }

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

class TripWriter(
    val uri: Uri,
    val name: String,
    private val w: BufferedWriter,
    private val cols: List<Int>,
    private val sessionStart: Long,
    val chunkStart: Long,
) {
    private val tf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private var n = 0

    fun write(s: Sample) {
        try {
            w.write(tf.format(Date(s.t)))
            w.write(",")
            w.write(String.format(Locale.US, "%.1f", (s.t - sessionStart) / 1000.0))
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

class GpsWriter(val uri: Uri, val name: String, private val w: BufferedWriter, val start: Long) {
    private val tf = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private var n = 0

    @Synchronized
    fun write(t: Long, fields: List<String>) {
        try {
            w.write(tf.format(Date(t)))
            w.write(",")
            w.write(fields.joinToString(","))
            w.write("\n")
            if (++n % 10 == 0) w.flush()
        } catch (_: Exception) {}
    }

    @Synchronized
    fun close() {
        try { w.flush(); w.close() } catch (_: Exception) {}
    }
}
