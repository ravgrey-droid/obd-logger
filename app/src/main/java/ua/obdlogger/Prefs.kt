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

    var intervalMs: Int
        get() = sp.getInt("interval", 500)
        set(v) = sp.edit().putInt("interval", v.coerceIn(0, 5000)).apply()

    var car: String
        get() = sp.getString("car", null)
            ?: "Renault Sandero Stepway 2020, 0.9 TCe H4Bt, Easy-R"
        set(v) = sp.edit().putString("car", v).apply()
}

/** Спільний стан сервісу для UI (читається раз на секунду). */
object LoggerState {
    @Volatile var running = false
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
    /** Поточний відкритий шматок логу (для копії в архів перед відправкою). */
    @Volatile var chunkUri: android.net.Uri? = null
    @Volatile var chunkName: String? = null
}
