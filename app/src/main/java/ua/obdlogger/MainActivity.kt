package ua.obdlogger

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Головний екран. */
class MainActivity : Activity() {

    companion object {
        private const val REQ_BT_ENABLE = 2
        private const val GREEN = 0xFFA5D6A7.toInt()     // усі події описані
        private const val LIGHT_RED = 0xFFEF9A9A.toInt() // є неописані
    }

    private lateinit var prefs: Prefs
    private lateinit var store: LogStore
    private lateinit var statusView: TextView
    private lateinit var toggleBtn: Button
    private lateinit var spinner: Spinner
    private lateinit var tiles: Tiles
    private lateinit var eventsBtn: Button
    private lateinit var infoBtn: Button
    private lateinit var infoView: TextView
    private var infoShown = false
    private var shownEventsVersion = -1
    private var addresses: List<String> = emptyList()
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000)
        }
    }
    private val tf = SimpleDateFormat("dd.MM HH:mm:ss", Locale.US)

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
        if (!LoggerState.running) LoggerService.showIdle(this)
        shownEventsVersion = -1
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

    /** Заокруглена кнопка (як у повноекранній панелі): сіра, білий текст. */
    private fun rounded(b: Button) {
        b.setTextColor(0xFFFFFFFF.toInt())
        b.stateListAnimator = null
        b.background = android.graphics.drawable.GradientDrawable().apply {
            cornerRadius = px(32).toFloat()
            setColor(0xFF5A5A5A.toInt())
        }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(8), px(16), px(32))
        }

        // 1. Рядок стану.
        statusView = TextView(this).apply { textSize = 14f; setPadding(0, 0, 0, px(4)) }
        root.addView(statusView)

        // 2. Старт/Стоп + адаптер (стан Bluetooth).
        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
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

        // 3. Приладова панель: натискання — повноекранний режим.
        tiles = Tiles(this, big = false)
        tiles.root.setPadding(0, px(8), 0, px(8))
        tiles.root.setOnClickListener { startActivity(Intent(this, DashboardActivity::class.java)) }
        root.addView(tiles.root)

        // 4. «ПРОБЛЕМА» і «Інфо» одним рядком з проміжком.
        val actionRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        actionRow.addView(button("⚠  ПРОБЛЕМА") { markProblem() }.apply {
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            rounded(this)
        }, LinearLayout.LayoutParams(0, px(64), 2.2f))
        actionRow.addView(View(this), LinearLayout.LayoutParams(px(32), 1))
        actionRow.addView(button("Інфо") { sensorsDialog() }.apply {
            textSize = 18f
            rounded(this)
        }, LinearLayout.LayoutParams(0, px(64), 1f))
        root.addView(actionRow)

        // 5. Події — одна кнопка, колір: зелений / світло-червоний.
        eventsBtn = button("Події") { eventsDialog(onlyUndescribed = false, onDone = null) }.apply {
            textSize = 16f
            setTextColor(0xFF000000.toInt())
        }
        root.addView(eventsBtn)

        // 6. Інформація про обмін (розгортається).
        infoBtn = button("Інформація про обмін ▸") {
            infoShown = !infoShown
            infoView.visibility = if (infoShown) View.VISIBLE else View.GONE
            infoBtn.text = if (infoShown) "Інформація про обмін ▾" else "Інформація про обмін ▸"
        }
        root.addView(infoBtn)
        infoView = TextView(this).apply { textSize = 14f; setPadding(0, px(4), 0, px(8)); visibility = View.GONE }
        root.addView(infoView)

        // 7. Експорт.
        root.addView(button("Надіслати архів логів") { shareArchive() })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun refresh() {
        toggleBtn.text = if (LoggerState.running) "Стоп" else "Старт"
        statusView.text = (if (LoggerState.running) "● " else "○ ") + LoggerState.status
        infoView.text = buildString {
            append("Частота опитування: ")
            append(if (LoggerState.hz > 0) String.format(Locale.US, "%.1f Гц", LoggerState.hz) else "—")
            append("\nАдаптер: ").append(LoggerState.adapter.ifEmpty { "—" })
            append("\nПротокол: ").append(LoggerState.protocol.ifEmpty { "—" })
            append("\nПідтримує: ").append(LoggerState.supported.ifEmpty { "—" })
            if (LoggerState.supportedHex.isNotEmpty()) append("\nPID від ЕБУ: ").append(LoggerState.supportedHex)
            LoggerState.chunkName?.let { append("\nПоточний файл: ").append(it) }
        }
        tiles.update()
        if (shownEventsVersion != LoggerState.filesVersion) {
            shownEventsVersion = LoggerState.filesVersion
            refreshEventsButton()
        }
    }

    // ---------------- Bluetooth і старт ----------------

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

    private fun btAdapter(): BluetoothAdapter? = getSystemService(BluetoothManager::class.java)?.adapter

    @SuppressLint("MissingPermission")
    private fun loadDevices() {
        if (!hasBtPerm()) {
            addresses = emptyList()
            spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Немає дозволу Bluetooth"))
            return
        }
        val bt = btAdapter()
        if (bt == null || !bt.isEnabled) {
            // Коли Bluetooth вимкнено, Android не віддає список спарених — вибір не скидаємо.
            addresses = emptyList()
            spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, listOf("Bluetooth вимкнено"))
            return
        }
        val bonded = try { bt.bondedDevices?.toList() ?: emptyList() } catch (_: SecurityException) { emptyList() }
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
        val bt = btAdapter()
        if (bt == null) { toast("На телефоні немає Bluetooth"); return }
        if (!bt.isEnabled) {
            // Системний запит «Увімкнути Bluetooth? Так / Ні».
            @Suppress("DEPRECATION")
            startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT_ENABLE)
            return
        }
        startLogger()
    }

    private fun startLogger() {
        if (prefs.deviceAddress == null) { toast("Спершу спарте адаптер (коліщатко → Bluetooth)"); return }
        prefs.enabled = true
        LoggerService.start(this)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_BT_ENABLE) {
            if (resultCode == RESULT_OK) {
                loadDevices()
                startLogger()
            } else {
                toast("Без Bluetooth логер не запуститься")
            }
        }
    }

    // ---------------- Налаштування (коліщатко) ----------------

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menu.add(0, 1, 0, "Налаштування")
            .setIcon(R.drawable.ic_settings)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == 1) { settingsDialog(); return true }
        return super.onOptionsItemSelected(item)
    }

    private fun settingsDialog() {
        val items = arrayOf(
            "Bluetooth (спарити адаптер)",
            "Дозволити роботу у фоні",
            "Підсвітка фону за швидкістю (експериментально): " + if (prefs.speedHighlight) "увімк." else "вимк.",
        )
        AlertDialog.Builder(this)
            .setTitle("Налаштування")
            .setItems(items) { _, which ->
                when (which) {
                    0 -> startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
                    1 -> askBattery()
                    2 -> {
                        prefs.speedHighlight = !prefs.speedHighlight
                        toast(if (prefs.speedHighlight)
                            "Підсвітка увімкнена: 60–70 світло-помаранчевий, 70–90 помаранчевий, від 90 червоний"
                        else "Підсвітка вимкнена")
                    }
                }
            }
            .setNegativeButton("Закрити", null)
            .show()
    }

    // ---------------- Датчики ----------------

    /** Модальне вікно з усіма поточними значеннями, оновлюється щосекунди. */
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
        val dlg = AlertDialog.Builder(this)
            .setTitle("Датчики")
            .setView(ScrollView(this).apply { addView(tv) })
            .setPositiveButton("Закрити", null)
            .create()
        dlg.setOnDismissListener { handler.removeCallbacks(updater) }
        dlg.show()
        handler.postDelayed(updater, 1000)
    }

    // ---------------- Події ----------------

    private fun markProblem() {
        Events.mark(this)
        toast("⚠ Подію зафіксовано — опишіть її, коли буде зручно")
    }

    private fun refreshEventsButton() {
        val list = Events.load(this)
        val undescribed = list.count { !it.described }
        eventsBtn.text = when {
            list.isEmpty() -> "Події: немає"
            undescribed > 0 -> "Події: $undescribed не описано (усього ${list.size})"
            else -> "Події: усі описані (${list.size})"
        }
        eventsBtn.backgroundTintList = ColorStateList.valueOf(if (undescribed > 0) LIGHT_RED else GREEN)
    }

    private fun eventLine(e: ProblemEvent): String {
        val desc = if (!e.described) "❗ не описано" else buildString {
            append(e.problem.ifEmpty { Events.OTHER })
            if (e.timing.isNotEmpty()) append(" · ").append(e.timing.lowercase())
            if (e.note.isNotEmpty()) append(" · ").append(e.note)
        }
        return "${tf.format(Date(e.t))} — $desc"
    }

    /**
     * Модальне вікно зі списком подій. Натискання на подію — опис.
     * onlyUndescribed + onDone: режим «спершу опишіть» перед експортом —
     * коли неописаних не лишилось, викликається onDone.
     */
    private fun eventsDialog(onlyUndescribed: Boolean, onDone: (() -> Unit)?) {
        val all = Events.load(this).sortedByDescending { it.t }
        val list = if (onlyUndescribed) all.filter { !it.described } else all.take(30)
        if (onlyUndescribed && list.isEmpty()) { onDone?.invoke(); return }

        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(12), px(8), px(12), px(8))
        }
        if (onlyUndescribed) {
            box.addView(TextView(this).apply {
                text = "Перед експортом опишіть усі події."
                setPadding(px(8), 0, px(8), px(8))
            })
        }
        if (list.isEmpty()) box.addView(TextView(this).apply { text = "Поки що немає"; setPadding(px(8), 0, 0, 0) })

        val dlg = AlertDialog.Builder(this)
            .setTitle(if (onlyUndescribed) "Опишіть події" else "Події")
            .setView(ScrollView(this).apply { addView(box) })
            .setNegativeButton(if (onlyUndescribed) "Скасувати експорт" else "Закрити", null)
            .create()
        for (e in list) {
            box.addView(button(eventLine(e)) {
                dlg.dismiss()
                describeDialog(e) { eventsDialog(onlyUndescribed, onDone) }
            }.apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                textSize = 14f
                backgroundTintList = ColorStateList.valueOf(if (e.described) GREEN else LIGHT_RED)
                setTextColor(0xFF000000.toInt())
            })
        }
        dlg.show()
    }

    /** Опис події: 3 стандартні проблеми + «Інше», коли натиснули (під час / після), коментар. */
    private fun describeDialog(e: ProblemEvent, after: () -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(8), px(20), px(8))
        }
        box.addView(TextView(this).apply { text = "Що сталося?"; setTypeface(typeface, Typeface.BOLD) })
        val rgP = RadioGroup(this)
        val options = Events.PROBLEMS + Events.OTHER
        options.forEachIndexed { i, p -> rgP.addView(RadioButton(this).apply { id = 100 + i; text = p }) }
        val pi = options.indexOf(e.problem)
        if (pi >= 0) rgP.check(100 + pi)
        box.addView(rgP)

        box.addView(TextView(this).apply {
            text = "Коли натиснули кнопку?"; setTypeface(typeface, Typeface.BOLD); setPadding(0, px(8), 0, 0)
        })
        val rgT = RadioGroup(this)
        Events.TIMINGS.forEachIndexed { i, t -> rgT.addView(RadioButton(this).apply { id = 200 + i; text = t }) }
        rgT.check(200 + Events.TIMINGS.indexOf(e.timing).coerceAtLeast(0))
        box.addView(rgT)

        val note = EditText(this).apply { hint = "Коментар (необов'язково)"; setText(e.note) }
        box.addView(note)

        AlertDialog.Builder(this)
            .setTitle("Подія ${tf.format(Date(e.t))}")
            .setView(ScrollView(this).apply { addView(box) })
            .setPositiveButton("Зберегти") { _, _ ->
                e.problem = options.getOrNull(rgP.checkedRadioButtonId - 100) ?: ""
                e.timing = Events.TIMINGS.getOrNull(rgT.checkedRadioButtonId - 200) ?: ""
                e.note = note.text.toString().trim()
                if (!e.described) {
                    toast("Виберіть проблему або напишіть коментар")
                } else {
                    e.describedAt = System.currentTimeMillis()
                    Events.update(this, e)
                    toast("Збережено")
                }
                after()
            }
            .setNegativeButton("Назад") { _, _ -> after() }
            .show()
    }

    // ---------------- Експорт ----------------

    /** Спершу — опис усіх подій; потім події й поточний шматок в архів, і «Поділитися». */
    private fun shareArchive() {
        eventsDialog(onlyUndescribed = true) { doShare() }
    }

    private fun doShare() {
        toast("Готую архів…")
        Thread {
            Events.exportDay(applicationContext, System.currentTimeMillis())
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
