package ua.obdlogger

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

/** Примітивний екран: адаптер, старт/стоп, статус, поточні значення, надіслати лог. */
class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var store: LogStore
    private lateinit var statusView: TextView
    private lateinit var infoBtn: Button
    private lateinit var infoView: TextView
    private var infoShown = false
    private lateinit var speedTile: TextView
    private lateinit var rpmTile: TextView
    private lateinit var fuelTile: TextView
    private lateinit var fuelLabel: TextView
    private lateinit var eventsBox: LinearLayout
    private var shownEventsVersion = -1
    private val tileBoxes = ArrayList<LinearLayout>()
    private val tileTexts = ArrayList<TextView>()
    private var shownConnected: Boolean? = null
    private lateinit var toggleBtn: Button
    private lateinit var spinner: Spinner
    private var addresses: List<String> = emptyList()
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    private fun px(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        store = LogStore(this)
        buildUi()
        requestPerms()
    }

    override fun onResume() {
        super.onResume()
        loadDevices()
        handler.post(tick)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(tick)
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(16), px(16), px(32))
        }
        root.setOnApplyWindowInsetsListener { v, insets ->
            @Suppress("DEPRECATION")
            v.setPadding(px(16), px(16) + insets.systemWindowInsetTop, px(16), px(32) + insets.systemWindowInsetBottom)
            insets
        }

        // Верхній рядок: Старт/Стоп + адаптер (стан Bluetooth), під ним — рядок стану.
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
        }
        toggleBtn = button("Старт") { toggle() }
        topRow.addView(toggleBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        spinner = Spinner(this)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (pos < addresses.size) prefs.deviceAddress = addresses[pos]
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        topRow.addView(spinner, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(topRow)

        statusView = TextView(this).apply { textSize = 14f; setPadding(0, px(2), 0, px(10)) }
        root.addView(statusView)

        // Три плитки: швидкість, оберти, миттєва витрата.
        val tiles = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        speedTile = tile(tiles, "км/год").first
        rpmTile = tile(tiles, "об/хв").first
        tile(tiles, "л/год").also { fuelTile = it.first; fuelLabel = it.second }
        root.addView(tiles, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))

        // Кнопка «Проблема»: фіксує момент, описати можна нижче.
        // «ПРОБЛЕМА» і «Інфо» одним рядком, з проміжком, щоб не натиснути випадково.
        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actionRow.addView(button("⚠  ПРОБЛЕМА") { markProblem() }.apply {
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            minHeight = px(64)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2.2f))
        actionRow.addView(View(this), LinearLayout.LayoutParams(px(32), 1))
        actionRow.addView(button("Інфо") { sensorsDialog() }.apply {
            textSize = 18f
            minHeight = px(64)
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(actionRow)
        root.addView(TextView(this).apply {
            text = "Події (натисніть, щоб описати)"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, px(8), 0, px(4))
        })
        eventsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(eventsBox)

        infoBtn = button("Інформація про обмін ▸") {
            infoShown = !infoShown
            infoView.visibility = if (infoShown) View.VISIBLE else View.GONE
            infoBtn.text = if (infoShown) "Інформація про обмін ▾" else "Інформація про обмін ▸"
        }
        root.addView(infoBtn)
        infoView = TextView(this).apply { textSize = 14f; setPadding(0, px(4), 0, px(8)); visibility = View.GONE }
        root.addView(infoView)


        root.addView(button("Надіслати архів логів") { shareArchive() })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    /** Плитка: велике число + підпис. Повертає (число, підпис). */
    private fun tile(parent: LinearLayout, label: String): Pair<TextView, TextView> {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setPadding(px(4), px(10), px(4), px(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                cornerRadius = px(12).toFloat()
                setColor(0x22888888)
            }
        }
        val value = TextView(this).apply {
            text = "—"; textSize = 30f; setTypeface(typeface, Typeface.BOLD)
            gravity = android.view.Gravity.CENTER
        }
        val lbl = TextView(this).apply { text = label; textSize = 13f; gravity = android.view.Gravity.CENTER }
        box.addView(value); box.addView(lbl)
        tileBoxes.add(box); tileTexts.add(value); tileTexts.add(lbl)
        val lp = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(px(4), 0, px(4), px(12))
        }
        parent.addView(box, lp)
        return value to lbl
    }

    private fun refresh() {
        toggleBtn.text = if (LoggerState.running) "Стоп" else "Старт"
        statusView.text = buildString {
            append(if (LoggerState.running) "● " else "○ ").append(LoggerState.status)
        }
        infoView.text = buildString {
            append("Частота опитування: ")
            append(if (LoggerState.hz > 0) String.format(Locale.US, "%.1f Гц", LoggerState.hz) else "—")
            append("\nАдаптер: ").append(LoggerState.adapter.ifEmpty { "—" })
            append("\nПротокол: ").append(LoggerState.protocol.ifEmpty { "—" })
            append("\nПідтримує: ").append(LoggerState.supported.ifEmpty { "—" })
            if (LoggerState.supportedHex.isNotEmpty()) append("\nPID від ЕБУ: ").append(LoggerState.supportedHex)
            LoggerState.chunkName?.let { append("\nПоточний файл: ").append(it) }
        }

        // Колір плиток: немає зв'язку — помаранчевий/чорний, зв'язок — navy/білий.
        val connected = LoggerState.connected
        if (connected != shownConnected) {
            shownConnected = connected
            for (b in tileBoxes) (b.background as android.graphics.drawable.GradientDrawable).setColor(StateColors.bg(connected))
            for (t in tileTexts) t.setTextColor(StateColors.fg(connected))
        }
        if (shownEventsVersion != LoggerState.filesVersion) {
            shownEventsVersion = LoggerState.filesVersion
            refreshEvents()
        }

        val v = LoggerState.values
        if (v == null) {
            speedTile.text = "—"; rpmTile.text = "—"; fuelTile.text = "—"; fuelLabel.text = "л/год"
        } else {
            val sp = Fuel.speed(v)
            val rpm = Fuel.rpm(v)
            speedTile.text = if (sp.isNaN()) "—" else String.format(Locale.US, "%.0f", sp)
            rpmTile.text = if (rpm.isNaN()) "—" else String.format(Locale.US, "%.0f", rpm)
            val lph = Fuel.litersPerHour(v)
            if (lph == null) {
                fuelTile.text = "—"; fuelLabel.text = "л/год"
            } else if (!sp.isNaN() && sp >= 5) {
                fuelTile.text = String.format(Locale.US, "%.1f", lph * 100.0 / sp)
                fuelLabel.text = "л/100 км ≈"
            } else {
                fuelTile.text = String.format(Locale.US, "%.1f", lph)
                fuelLabel.text = "л/год ≈"
            }
        }
    }

    private fun hasBtPerm() = checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun requestPerms() {
        val need = listOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.POST_NOTIFICATIONS)
            .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (need.isNotEmpty()) requestPermissions(need.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        loadDevices()
    }

    @SuppressLint("MissingPermission")
    private fun loadDevices() {
        if (!hasBtPerm()) {
            addresses = emptyList()
            spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Немає дозволу Bluetooth"))
            return
        }
        val btAdapter = getSystemService(BluetoothManager::class.java)?.adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            // Коли Bluetooth вимкнено, Android не віддає список спарених — не скидаємо вибір.
            addresses = emptyList()
            spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Bluetooth вимкнено"))
            return
        }
        val bonded = try {
            btAdapter.bondedDevices?.toList() ?: emptyList()
        } catch (_: SecurityException) { emptyList() }
        val obdLike = Regex("OBD|ELM|V-?LINK|VGATE|ICAR|KONNWEI|SCAN", RegexOption.IGNORE_CASE)
        val sorted = bonded.sortedBy { if (obdLike.containsMatchIn(it.name ?: "")) 0 else 1 }
        addresses = sorted.map { it.address }
        val names = sorted.map { "${it.name ?: "?"}  (${it.address})" }
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item,
            names.ifEmpty { listOf("Немає спарених пристроїв") })
        val cur = addresses.indexOf(prefs.deviceAddress)
        if (cur >= 0) spinner.setSelection(cur)
        else if (addresses.isNotEmpty()) prefs.deviceAddress = addresses[0]
    }

    private fun toggle() {
        if (LoggerState.running) {
            prefs.enabled = false
            LoggerService.stop(this)
            return
        }
        if (!hasBtPerm()) { requestPerms(); toast("Потрібен дозвіл «Пристрої поблизу»"); return }
        if (prefs.deviceAddress == null) { toast("Спершу спарте адаптер"); return }
        prefs.enabled = true
        LoggerService.start(this)
    }

    // ---------------- Налаштування (коліщатко в заголовку) ----------------

    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean {
        menu.add(0, 1, 0, "Налаштування")
            .setIcon(R.drawable.ic_settings)
            .setShowAsAction(android.view.MenuItem.SHOW_AS_ACTION_ALWAYS)
        return true
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        if (item.itemId == 1) { settingsDialog(); return true }
        return super.onOptionsItemSelected(item)
    }

    private fun settingsDialog() {
        val items = arrayOf("Bluetooth (спарити адаптер)", "Дозволити роботу у фоні")
        android.app.AlertDialog.Builder(this)
            .setTitle("Налаштування")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    1 -> askBattery()
                }
            }
            .setNegativeButton("Закрити", null)
            .show()
    }

    /** Модальне вікно з усіма поточними значеннями датчиків, оновлюється щосекунди. */
    private fun sensorsDialog() {
        val tv = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 16f
            setPadding(px(20), px(8), px(20), px(8))
        }
        fun fill() {
            tv.text = LoggerState.live.ifEmpty {
                if (LoggerState.running) "Немає даних: чекаю зв'язку з ЕБУ (запалювання)" else "Логер зупинено"
            }
        }
        fill()
        val updater = object : Runnable {
            override fun run() { fill(); handler.postDelayed(this, 1000) }
        }
        val dlg = android.app.AlertDialog.Builder(this)
            .setTitle("Датчики")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Закрити", null)
            .create()
        dlg.setOnDismissListener { handler.removeCallbacks(updater) }
        dlg.show()
        handler.postDelayed(updater, 1000)
    }

    private fun markProblem() {
        Events.mark(this)
        toast("⚠ Подію зафіксовано — опишіть її, коли буде зручно")
    }

    /** Останні 15 подій, найновіші зверху. */
    private fun refreshEvents() {
        eventsBox.removeAllViews()
        val list = Events.load(this).sortedByDescending { it.t }.take(15)
        if (list.isEmpty()) {
            eventsBox.addView(TextView(this).apply { text = "Поки що немає"; textSize = 14f })
            return
        }
        val tf = java.text.SimpleDateFormat("dd.MM HH:mm:ss", Locale.US)
        for (e in list) {
            val desc = if (!e.described) "❗ не описано" else buildString {
                append(e.problem.ifEmpty { Events.OTHER })
                if (e.timing.isNotEmpty()) append(" · ").append(e.timing.lowercase())
                if (e.note.isNotEmpty()) append(" · ").append(e.note)
            }
            eventsBox.addView(button("${tf.format(java.util.Date(e.t))} — $desc") { describeDialog(e) }.apply {
                gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
                textSize = 14f
            })
        }
    }

    /** Опис події: 3 стандартні проблеми + «Інше», коли натиснули (під час / після), коментар. */
    private fun describeDialog(e: ProblemEvent) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(8), px(20), px(8))
        }
        box.addView(TextView(this).apply { text = "Що сталося?"; setTypeface(typeface, Typeface.BOLD) })
        val rgP = android.widget.RadioGroup(this)
        val options = Events.PROBLEMS + Events.OTHER
        options.forEachIndexed { i, p ->
            rgP.addView(android.widget.RadioButton(this).apply { id = 100 + i; text = p })
        }
        val pi = options.indexOf(e.problem)
        if (pi >= 0) rgP.check(100 + pi)
        box.addView(rgP)

        box.addView(TextView(this).apply {
            text = "Коли натиснули кнопку?"; setTypeface(typeface, Typeface.BOLD); setPadding(0, px(8), 0, 0)
        })
        val rgT = android.widget.RadioGroup(this)
        Events.TIMINGS.forEachIndexed { i, t ->
            rgT.addView(android.widget.RadioButton(this).apply { id = 200 + i; text = t })
        }
        rgT.check(200 + Events.TIMINGS.indexOf(e.timing).coerceAtLeast(0))
        box.addView(rgT)

        val note = android.widget.EditText(this).apply {
            hint = "Коментар (необов'язково)"
            setText(e.note)
        }
        box.addView(note)

        val tf = java.text.SimpleDateFormat("dd.MM HH:mm:ss", Locale.US)
        android.app.AlertDialog.Builder(this)
            .setTitle("Подія ${tf.format(java.util.Date(e.t))}")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Зберегти") { _, _ ->
                val p = rgP.checkedRadioButtonId - 100
                val t = rgT.checkedRadioButtonId - 200
                e.problem = options.getOrNull(p) ?: ""
                e.timing = Events.TIMINGS.getOrNull(t) ?: ""
                e.note = note.text.toString().trim()
                if (!e.described) { toast("Виберіть проблему або напишіть коментар"); return@setPositiveButton }
                e.describedAt = System.currentTimeMillis()
                Events.update(this, e)
                toast("Збережено")
            }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    /** Спершу кладе поточний шматок у архів, потім ділиться найсвіжішим архівом дня. */
    private fun shareArchive() {
        toast("Готую архів…")
        Thread {
            store.snapshotCurrent()
            val f = store.latestArchive()
            runOnUiThread {
                if (f == null) { toast("Логів ще немає"); return@runOnUiThread }
                val i = Intent(Intent.ACTION_SEND)
                    .setType("application/zip")
                    .putExtra(Intent.EXTRA_STREAM, f.uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                startActivity(Intent.createChooser(i, f.name))
            }
        }.start()
    }

    @SuppressLint("BatteryLife")
    private fun askBattery() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) { toast("Вже дозволено"); return }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
