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
        // MAP: якщо ЕБУ віддає PID 4F, масштаб = D*10/255 (для турбо-двигунів), інакше 1 кПа/біт.
        PidDef(0x0B, "map_kpa", "MAP", 1, 0, true) { it[0] * mapScale },
        PidDef(0x87, "map2_kpa", "MAP (PID 87)", 3, 1, true) { (it[1] * 256 + it[2]) / 32.0 },
        PidDef(0x10, "maf_gs", "MAF", 2, 2, true) { (it[0] * 256 + it[1]) / 100.0 },
        PidDef(0x0E, "timing_deg", "УОЗ", 1, 1, true) { it[0] / 2.0 - 64 },
        PidDef(0x06, "stft_pct", "STFT", 1, 1, true) { (it[0] - 128) * 100.0 / 128 },
        PidDef(0x14, "o2_b1s1_v", "Лямбда 1", 2, 3, true) { o2v(it[0]) },
        // Широкосмугова лямбда до каталізатора: 34 (λ + струм) краща, 24 (λ + напруга) — запасна.
        PidDef(0x34, "lambda_b1s1", "Лямбда 1 (λ)", 4, 3, true) { (it[0] * 256 + it[1]) * lambdaScale / 65536.0 },
        PidDef(0x34, "lambda_b1s1_ma", "Лямбда 1 (струм, мА)", 4, 2, false) { (it[2] * 256 + it[3]) / 256.0 - 128 },
        PidDef(0x24, "lambda_b1s1", "Лямбда 1 (λ)", 4, 3, true) { (it[0] * 256 + it[1]) * lambdaScale / 65536.0 },
        PidDef(0x24, "lambda_b1s1_v", "Лямбда 1 (напруга)", 4, 3, false) { (it[2] * 256 + it[3]) * 8.0 / 65536 },
        PidDef(0x44, "lambda_cmd", "Лямбда (команда)", 2, 3, true) { (it[0] * 256 + it[1]) * 2.0 / 65536 },
        PidDef(0x2E, "purge_pct", "Адсорбер", 1, 1, true) { it[0] * 100.0 / 255 },
        PidDef(0x03, "fuel_sys", "Паливна система", 2, 0, false) { it[0].toDouble() },
        PidDef(0x07, "ltft_pct", "LTFT", 1, 1, false) { (it[0] - 128) * 100.0 / 128 },
        PidDef(0x05, "ect_c", "Темп. ОР", 1, 0, false) { it[0] - 40.0 },
        PidDef(0x0F, "iat_c", "Темп. впуску", 1, 0, false) { it[0] - 40.0 },
        PidDef(0x15, "o2_b1s2_v", "Лямбда 2", 2, 3, false) { o2v(it[0]) },
        PidDef(0x33, "baro_kpa", "Атм. тиск", 1, 0, false) { it[0].toDouble() },
        PidDef(0x46, "ambient_c", "Темп. повітря", 1, 0, false) { it[0] - 40.0 },
        PidDef(0x2F, "fuel_level_pct", "Пальне", 1, 0, false) { it[0] * 100.0 / 255 },
        PidDef(0x42, "ecu_v", "Напруга ЕБУ", 2, 2, false) { (it[0] * 256 + it[1]) / 1000.0 },
    )

    /** Масштаби з PID 4F (виставляються на початку сесії). */
    @Volatile var mapScale = 1.0
    @Volatile var lambdaScale = 2.0

    /** Вузькосмугова лямбда: байт 255 = «датчик не використовується / недоступно». */
    private fun o2v(a: Int) = if (a == 0xFF) Double.NaN else a / 200.0

    /** Індекс колонки напруги з адаптера (ATRV). */
    val VOLT = all.size
    val N = all.size + 1

    fun colName(i: Int) = if (i == VOLT) "volt" else all[i].col
    fun label(i: Int) = if (i == VOLT) "Бортмережа" else all[i].label
    fun decimals(i: Int) = if (i == VOLT) 1 else all[i].dec

    fun fmt(i: Int, x: Double): String =
        if (x.isNaN()) "" else String.format(java.util.Locale.US, "%.${decimals(i)}f", x)
}
