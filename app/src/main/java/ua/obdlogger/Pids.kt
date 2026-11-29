package ua.obdlogger

/**
 * Опис параметра OBD-II Mode 01.
 * fast = опитувати кожен цикл; інакше — кожен 5-й (значення протягується між опитуваннями).
 */
class PidDef(
    val pid: Int,
    val col: String,
    val label: String,
    val bytes: Int,
    val dec: Int,
    val fast: Boolean,
    val decode: (IntArray) -> Double,
)

class Sample(val t: Long, val v: DoubleArray)

object Pids {
    val all: List<PidDef> = listOf(
        PidDef(0x0C, "rpm", "Оберти", 2, 0, true) { (it[0] * 256 + it[1]) / 4.0 },
        PidDef(0x0D, "speed_kmh", "Швидкість", 1, 0, true) { it[0].toDouble() },
        PidDef(0x04, "load_pct", "Навантаження", 1, 1, true) { it[0] * 100.0 / 255 },
        PidDef(0x11, "tps_pct", "Дросель", 1, 1, true) { it[0] * 100.0 / 255 },
        PidDef(0x4C, "throttle_cmd_pct", "Дросель (команда)", 1, 1, true) { it[0] * 100.0 / 255 },
        PidDef(0x0B, "map_kpa", "MAP", 1, 0, true) { it[0].toDouble() },
        PidDef(0x10, "maf_gs", "MAF", 2, 2, true) { (it[0] * 256 + it[1]) / 100.0 },
        PidDef(0x0E, "timing_deg", "УОЗ", 1, 1, true) { it[0] / 2.0 - 64 },
        PidDef(0x06, "stft_pct", "STFT", 1, 1, true) { (it[0] - 128) * 100.0 / 128 },
        PidDef(0x14, "o2_b1s1_v", "Лямбда 1", 2, 3, true) { it[0] / 200.0 },
        PidDef(0x44, "lambda_cmd", "Лямбда (команда)", 2, 3, true) { (it[0] * 256 + it[1]) * 2.0 / 65536 },
        PidDef(0x2E, "purge_pct", "Адсорбер", 1, 1, true) { it[0] * 100.0 / 255 },
        PidDef(0x03, "fuel_sys", "Паливна система", 2, 0, false) { it[0].toDouble() },
        PidDef(0x07, "ltft_pct", "LTFT", 1, 1, false) { (it[0] - 128) * 100.0 / 128 },
        PidDef(0x05, "ect_c", "Темп. ОР", 1, 0, false) { it[0] - 40.0 },
        PidDef(0x0F, "iat_c", "Темп. впуску", 1, 0, false) { it[0] - 40.0 },
        PidDef(0x15, "o2_b1s2_v", "Лямбда 2", 2, 3, false) { it[0] / 200.0 },
        PidDef(0x33, "baro_kpa", "Атм. тиск", 1, 0, false) { it[0].toDouble() },
        PidDef(0x46, "ambient_c", "Темп. повітря", 1, 0, false) { it[0] - 40.0 },
        PidDef(0x2F, "fuel_level_pct", "Пальне", 1, 0, false) { it[0] * 100.0 / 255 },
        PidDef(0x42, "ecu_v", "Напруга ЕБУ", 2, 2, false) { (it[0] * 256 + it[1]) / 1000.0 },
    )

    /** Індекс колонки напруги з адаптера (ATRV). */
    val VOLT = all.size
    val N = all.size + 1

    fun colName(i: Int) = if (i == VOLT) "volt" else all[i].col
    fun label(i: Int) = if (i == VOLT) "Бортмережа" else all[i].label
    fun decimals(i: Int) = if (i == VOLT) 1 else all[i].dec

    fun fmt(i: Int, x: Double): String =
        if (x.isNaN()) "" else String.format(java.util.Locale.US, "%.${decimals(i)}f", x)
}
