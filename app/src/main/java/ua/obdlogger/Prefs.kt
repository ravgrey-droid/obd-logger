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

    var minutesBefore: Int
        get() = sp.getInt("before", 5)
        set(v) = sp.edit().putInt("before", v.coerceIn(1, 30)).apply()

    var minutesAfter: Int
        get() = sp.getInt("after", 2)
        set(v) = sp.edit().putInt("after", v.coerceIn(0, 30)).apply()

    var intervalMs: Int
        get() = sp.getInt("interval", 500)
        set(v) = sp.edit().putInt("interval", v.coerceIn(0, 5000)).apply()

    var tripLog: Boolean
        get() = sp.getBoolean("trip", true)
        set(v) = sp.edit().putBoolean("trip", v).apply()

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
    @Volatile var hz = 0.0
    @Volatile var adapter = ""
    @Volatile var protocol = ""
    @Volatile var supported = ""
    @Volatile var lastEventId = -1
    @Volatile var filesVersion = 0
}
