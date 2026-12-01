package ua.obdlogger

import android.content.Context

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("obd", Context.MODE_PRIVATE)

    var deviceAddress: String?
        get() = sp.getString("device", null)
        set(v) = sp.edit().putString("device", v).apply()

    var enabled: Boolean
        get() = sp.getBoolean("enabled", false)
        set(v) = sp.edit().putBoolean("enabled", v).apply()

    /** Вийшли кнопкою «Вийти з застосунку»: після перезавантаження нічого не запускати і не показувати. */
    var exited: Boolean
        get() = sp.getBoolean("exited", false)
        set(v) = sp.edit().putBoolean("exited", v).apply()

    var intervalMs: Int
        get() = sp.getInt("interval", 500)
        set(v) = sp.edit().putInt("interval", v.coerceIn(0, 5000)).apply()

    /** Експериментально: підсвітка фону повноекранної панелі за швидкістю. */
    var speedHighlight: Boolean
        get() = sp.getBoolean("speedHighlight", false)
        set(v) = sp.edit().putBoolean("speedHighlight", v).apply()

    /** GPS: запис координат і ліміти (експериментально). */
    var gpsEnabled: Boolean
        get() = sp.getBoolean("gps", false)
        set(v) = sp.edit().putBoolean("gps", v).apply()

    /** Межі підсвітки відносно ліміту, км/год понад ліміт. */
    var warnYellow: Int
        get() = sp.getInt("warn_y", 15)
        set(v) = sp.edit().putInt("warn_y", v).apply()
    var warnRed: Int
        get() = sp.getInt("warn_r", 18)
        set(v) = sp.edit().putInt("warn_r", v).apply()

    /** Де стояло авто і куди дивилось наприкінці останньої поїздки (широта, довгота, курс). */
    var parked: Triple<Double, Double, Double>?
        get() {
            val s = sp.getString("parked", null) ?: return null
            val p = s.split(',').mapNotNull { it.toDoubleOrNull() }
            return if (p.size == 3) Triple(p[0], p[1], p[2]) else null
        }
        set(v) = sp.edit().putString("parked", v?.let { "${it.first},${it.second},${it.third}" }).apply()

    /** Мапа: північ угорі (інакше — за курсом). */
    var mapNorthUp: Boolean
        get() = sp.getBoolean("map_north", false)
        set(v) = sp.edit().putBoolean("map_north", v).apply()

    /** Захист від глушіння/підміни GPS: рахування шляху за OBD і гіроскопом (експериментально). */
    var drEnabled: Boolean
        get() = sp.getBoolean("dr", false)
        set(v) = sp.edit().putBoolean("dr", v).apply()

    /** Завантажена карта лімітів: назва регіону і дата завантаження. */
    var mapRegion: String?
        get() = sp.getString("mapRegion", null)
        set(v) = sp.edit().putString("mapRegion", v).apply()

    var mapDate: Long
        get() = sp.getLong("mapDate", 0)
        set(v) = sp.edit().putLong("mapDate", v).apply()

    var car: String
        get() = sp.getString("car", null)
            ?: "Renault Sandero Stepway 2020, 0.9 TCe H4Bt, Easy-R"
        set(v) = sp.edit().putString("car", v).apply()
}

/** Спільний стан сервісу для UI (читається раз на секунду). */
object LoggerState {
    @Volatile var running = false
    /** Зв'язок з ЕБУ встановлено і йде обмін. */
    @Volatile var connected = false
    @Volatile var status = "Зупинено"
    @Volatile var live = ""
    /** Останні значення всіх колонок (для плиток на екрані). */
    @Volatile var values: DoubleArray? = null
    @Volatile var hz = 0.0
    @Volatile var adapter = ""
    @Volatile var protocol = ""
    @Volatile var supported = ""
    /** Усі PID, які оголошує ЕБУ (hex), і масштаби з 4F. */
    @Volatile var supportedHex = ""
    @Volatile var filesVersion = 0
    // ---- GPS і ліміти ----
    /** Сервіс отримав право на геолокацію (тип foreground-сервісу location). */
    @Volatile var gpsAllowed = false
    @Volatile var gpsOn = false
    @Volatile var gpsStatus = ""
    @Volatile var gpsSpeed = Double.NaN
    @Volatile var gpsAcc = Double.NaN
    /** Поточний ліміт, км/год (0 — невідомо) і джерело: 1 тег карти, 2 зона, 3 правило ПДР. */
    @Volatile var limit = 0
    @Volatile var limitSrc = 0
    /** Камера попереду: відстань, м (-1 — немає) і ліміт на ній. */
    @Volatile var camDist = -1
    @Volatile var camLimit = 0
    /** Джерело позиції: "gps" / "dr" (розрахунок) / "net" (мережа) / "" і оцінка похибки, м. */
    @Volatile var posSrc = ""
    @Volatile var posErr = 0.0
    @Volatile var gpsSpoof = false
    @Volatile var gpsNote = ""
    /** Сервіс працює, але Bluetooth у телефоні вимкнено. */
    @Volatile var btOff = false
    /** Початок поточної сесії з'єднання з авто (мс). */
    @Volatile var sessionStart = 0L
    /** Поточна позиція для мапи (NaN — невідома), курс; сирий GPS, якщо його відкинуто. */
    @Volatile var posLat = Double.NaN
    @Volatile var posLon = Double.NaN
    @Volatile var posHeading = Double.NaN
    /** Час, коли позицію оновлено (мс). */
    @Volatile var posT = 0L
    @Volatile var rawLat = Double.NaN
    @Volatile var rawLon = Double.NaN
    /** Опис завантаженої карти лімітів, напр. «Дніпропетровська обл., 30.11.2026». */
    @Volatile var mapInfo = ""
    @Volatile var gpsChunkUri: android.net.Uri? = null
    @Volatile var gpsChunkName: String? = null

    /** Поточний відкритий шматок логу (для копії в архів перед відправкою). */
    @Volatile var chunkUri: android.net.Uri? = null
    @Volatile var chunkName: String? = null
}

/** Кольори стану: немає зв'язку — помаранчевий/чорний текст, зв'язок є — navy/білий текст. */
object StateColors {
    const val ORANGE = 0xFFFF8C00.toInt()
    const val NAVY = 0xFF0B1F4B.toInt()
    fun bg(connected: Boolean) = if (connected) NAVY else ORANGE
    const val YELLOW = 0xFFFFD600.toInt()
    const val RED = 0xFFE53935.toInt()
    /** Підсвітка відносно ліміту: жовтий — від ліміт+yellow, червоний — від ліміт+red (налаштування); 0 — без підсвітки. */
    fun overLimit(speed: Double, limit: Int, yellow: Int, red: Int): Int = when {
        speed.isNaN() || limit <= 0 -> 0
        speed >= limit + red -> RED
        speed >= limit + yellow -> YELLOW
        else -> 0
    }
    fun fg(connected: Boolean) = if (connected) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
}
