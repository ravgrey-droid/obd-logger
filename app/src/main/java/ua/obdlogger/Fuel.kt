package ua.obdlogger

/**
 * Оцінка миттєвої витрати пального.
 * MAF і PID витрати (5E) ЕБУ не віддає, а MAP масштабований, тому повітря рахуємо
 * через розрахункове навантаження (PID 04): частка від повітря при повному дроселі
 * для атмосферного 0.898 л. Далі — склад суміші (лямбда-команда) і корекції STFT+LTFT.
 * Це оцінка (точність ~±20 %), але динаміку показує правильно.
 */
object Fuel {
    private const val DISPLACEMENT_L = 0.898
    private const val AIR_G_PER_L = 1.2
    private const val STOICH = 14.7
    private const val PETROL_G_PER_L = 745.0

    private fun idx(col: String) = Pids.all.indexOfFirst { it.col == col }
    private val RPM = idx("rpm")
    private val LOAD = idx("load_pct")
    private val LAMBDA = idx("lambda_cmd")
    private val STFT = idx("stft_pct")
    private val LTFT = idx("ltft_pct")
    private val SPEED = idx("speed_kmh")

    private fun DoubleArray.at(i: Int) = if (i < 0) Double.NaN else this[i]

    /** Літри на годину, або null, якщо даних немає. */
    fun litersPerHour(v: DoubleArray): Double? {
        val rpm = v.at(RPM)
        val load = v.at(LOAD)
        if (rpm.isNaN() || load.isNaN()) return null
        if (rpm < 300 || load < 1.0) return 0.0 // двигун стоїть або відсічка палива
        val airGs = load / 100.0 * DISPLACEMENT_L * rpm / 120.0 * AIR_G_PER_L
        val lambda = v.at(LAMBDA).takeIf { !it.isNaN() && it > 0.5 } ?: 1.0
        val stft = v.at(STFT).takeIf { !it.isNaN() } ?: 0.0
        val ltft = v.at(LTFT).takeIf { !it.isNaN() } ?: 0.0
        val fuelGs = airGs / (STOICH * lambda) * (1 + (stft + ltft) / 100.0)
        return fuelGs * 3600.0 / PETROL_G_PER_L
    }

    fun speed(v: DoubleArray) = v.at(SPEED)
    fun rpm(v: DoubleArray) = v.at(RPM)
}
