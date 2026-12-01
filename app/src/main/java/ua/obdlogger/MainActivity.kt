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
        private const val REQ_BT_ONLY = 5
        const val ACTION_START_FROM_SHADE = "ua.obdlogger.START_FROM_SHADE"
        const val ACTION_ENABLE_BT = "ua.obdlogger.ENABLE_BT"
        private const val REQ_LOCATION = 3
        private const val REQ_BG_LOCATION = 4
        private const val MAP_URL = "https://github.com/ravgrey-droid/obd-logger/releases/download/speedmap/speedmap_%s.zip"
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
    private lateinit var resBtn: Button
    private lateinit var resView: TextView
    private var resShown = false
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
        Voice.init(this)
        prefs = Prefs(this)
        prefs.exited = false   // застосунок відкрили — після «Вийти» знову працює як завжди
        ResMon.start(this)
        store = LogStore(this)
        updateMapInfo()
        if (SpeedMap.data == null) SpeedMap.loadAsync(filesDir)
        buildUi()
        requestPerms()
        handleAction(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleAction(intent)
    }

    /** Дії зі шторки: «▶ Старт» і «Bluetooth вимкнено — натисніть, щоб увімкнути». */
    private fun handleAction(i: Intent?) {
        when (i?.action) {
            ACTION_START_FROM_SHADE -> { i.action = null; if (!LoggerState.running) toggle() }
            ACTION_ENABLE_BT -> {
                i.action = null
                val bt = btAdapter()
                if (hasBtPerm() && bt != null && !bt.isEnabled) {
                    @Suppress("DEPRECATION")
                    startActivityForResult(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE), REQ_BT_ONLY)
                }
            }
        }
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

    /** «Вийти з застосунку» — завжди з підтвердженням (макет 2c). */
    private fun exitDialog() {
        val msg = buildString {
            append("Буде зупинено все: запис, Bluetooth, GPS, тестовий режим; сповіщення зникне зі шторки.")
            if (LoggerState.running) append("\n\nЙде запис поїздки — поточна частина збережеться в архів дня.")
            append("\n\nПісля виходу логер сам не запуститься (і після перезавантаження телефона) — перед поїздкою відкрийте застосунок і натисніть «Старт».")
        }
        val d = AlertDialog.Builder(this)
            .setTitle("Вийти з застосунку?")
            .setMessage(msg)
            .setNegativeButton("Скасувати", null)
            .setPositiveButton("Вийти") { _, _ -> doExit() }
            .create()
        d.setOnShowListener { d.getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(0xFFC62828.toInt()) }
        d.show()
    }

    private fun doExit() {
        try { Sim.stop() } catch (_: Exception) {}
        try { TestGps.stop() } catch (_: Exception) {}
        prefs.enabled = false
        prefs.exited = true
        handler.removeCallbacksAndMessages(null)
        LoggerService.exit(this)
        finishAndRemoveTask()
    }

    /** Межі підсвітки відносно ліміту: два перемикачі чисел 0…40 км/год. */
    private fun warnDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
            setPadding(px(16), px(12), px(16), px(4))
        }
        fun col(title: String, color: Int, value: Int): android.widget.NumberPicker {
            val c = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = android.view.Gravity.CENTER_HORIZONTAL }
            c.addView(TextView(this).apply {
                text = title; textSize = 16f; setTextColor(color); gravity = android.view.Gravity.CENTER
            })
            val np = android.widget.NumberPicker(this).apply {
                minValue = 0; maxValue = 40; this.value = value; wrapSelectorWheel = false
                setFormatter { "+$it" }
            }
            c.addView(np)
            box.addView(c, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            return np
        }
        val y = col("Жовтий", 0xFFF9A825.toInt(), prefs.warnYellow)
        val r = col("Червоний", 0xFFE53935.toInt(), prefs.warnRed)
        AlertDialog.Builder(this)
            .setTitle("Межі підсвітки, км/год понад ліміт")
            .setView(box)
            .setPositiveButton("Зберегти") { _, _ ->
                var yv = y.value; var rv = r.value
                if (rv < yv) rv = yv
                prefs.warnYellow = yv; prefs.warnRed = rv
                toast("Жовтий від ліміт+$yv, червоний від ліміт+$rv (ліміт 50 → ${50 + yv} / ${50 + rv})")
            }
            .setNeutralButton("Типово 15 / 18") { _, _ -> prefs.warnYellow = 15; prefs.warnRed = 18; toast("Жовтий +15, червоний +18") }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    private fun longHint(v: View, title: String, text: String) =
        v.setOnLongClickListener { Hints.one(this, title, text); true }

    /** Рядок: кнопка на всю ширину + кружечок «ⓘ» з поясненнями. */
    private fun withHint(b: View, onHint: () -> Unit): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = android.view.Gravity.CENTER_VERTICAL
        (b.parent as? android.view.ViewGroup)?.removeView(b)
        addView(b, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        addView(TextView(this@MainActivity).apply {
            text = "i"; textSize = 20f; gravity = android.view.Gravity.CENTER
            setTypeface(typeface, android.graphics.Typeface.BOLD_ITALIC)
            setTextColor(0xFFFFFFFF.toInt())
            contentDescription = "Пояснення"
            background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(0xFF1E88E5.toInt())
            }
            isClickable = true
            setOnClickListener { onHint() }
        }, LinearLayout.LayoutParams(px(40), px(40)).apply { leftMargin = px(10) })
    }

    /** Прокрутка з завжди видимою смугою — щоб було видно, що вміст довший за екран. */
    private fun vScroll(v: View) = ScrollView(this).apply {
        isVerticalScrollBarEnabled = true
        isScrollbarFadingEnabled = false
        scrollBarStyle = View.SCROLLBARS_INSIDE_INSET
        isFillViewport = false
        addView(v)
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
        val openDash = { startActivity(Intent(this, DashboardActivity::class.java)) }
        tiles.root.setOnClickListener { openDash() }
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
        root.addView(withHint(infoBtn) { Hints.show(this, "Інформація про обмін", Hints.EXCHANGE) })
        infoView = TextView(this).apply { textSize = 14f; setPadding(0, px(4), 0, px(8)); visibility = View.GONE }
        root.addView(infoView)

        // 6а. Ресурси і акумулятор (розгортається).
        resBtn = button("Ресурси і акумулятор ▸") {
            resShown = !resShown
            resView.visibility = if (resShown) View.VISIBLE else View.GONE
            resBtn.text = if (resShown) "Ресурси і акумулятор ▾" else "Ресурси і акумулятор ▸"
        }
        root.addView(withHint(resBtn) { Hints.show(this, "Ресурси і акумулятор", Hints.RESOURCES) })
        resView = TextView(this).apply { textSize = 14f; setPadding(0, px(4), 0, px(8)); visibility = View.GONE }
        root.addView(resView)

        // 7. Експорт.
        root.addView(button("Експорт логів") { shareArchive() })

        setContentView(vScroll(root))
    }

    private fun refresh() {
        toggleBtn.text = if (LoggerState.running) "Стоп" else "Старт"
        statusView.text = if (Sim.on) "🧪 ТЕСТОВИЙ РЕЖИМ — ${Sim.phaseName}"
            else if (TestGps.on) "🧪 ТЕСТ: справжній GPS телефона без авто"
            else (if (LoggerState.running) "● " else "○ ") + LoggerState.status
        resView.text = ResMon.text
        infoView.text = buildString {
            append("Версія: ").append(AppInfo.version(this@MainActivity)).append("\n")
            append("Частота опитування: ")
            append(if (LoggerState.hz > 0) String.format(Locale.US, "%.1f Гц", LoggerState.hz) else "—")
            append("\nАдаптер: ").append(LoggerState.adapter.ifEmpty { "—" })
            append("\nПротокол: ").append(LoggerState.protocol.ifEmpty { "—" })
            append("\nПідтримує: ").append(LoggerState.supported.ifEmpty { "—" })
            if (LoggerState.supportedHex.isNotEmpty()) append("\nPID від ЕБУ: ").append(LoggerState.supportedHex)
            LoggerState.chunkName?.let { append("\nПоточний файл: ").append(it) }
            append("\nGPS: ").append(when {
                !prefs.gpsEnabled -> "вимкнено (коліщатко → GPS)"
                LoggerState.gpsOn -> LoggerState.gpsStatus
                LoggerState.gpsStatus.isNotEmpty() -> LoggerState.gpsStatus
                else -> "увімкнеться разом зі зв'язком з авто"
            })
            if (LoggerState.gpsOn && LoggerState.limit > 0) append(" · ліміт ").append(LoggerState.limit).append(when (LoggerState.limitSrc) {
                1 -> " (знак на карті)"; 2 -> " (зона на карті)"; 3 -> " (правило ПДР)"; 4 -> " (приблизно, мережа)"; else -> "" })
            if (prefs.drEnabled && LoggerState.gpsOn) {
                append("\nПозиція: ").append(when (LoggerState.posSrc) {
                    "gps" -> "GPS"
                    "dr" -> String.format(java.util.Locale.US, "розрахунок, ±%.0f м", LoggerState.posErr)
                    "net" -> String.format(java.util.Locale.US, "мережа, ±%.0f м", LoggerState.posErr)
                    else -> "невідома"
                })
                if (LoggerState.gpsSpoof) append(" · ⚠ схоже на підміну GPS")
                if (LoggerState.gpsNote.isNotEmpty()) append(" · GPS відкинуто: ").append(LoggerState.gpsNote)
            }
            append("\nКарта лімітів: ").append(LoggerState.mapInfo.ifEmpty { "не завантажена" })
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
        when (requestCode) {
            REQ_LOCATION -> if (hasFineLocation()) enableGps() else toast("Без дозволу на місцезнаходження GPS не працюватиме")
            REQ_BG_LOCATION -> if (hasBgLocation()) toast("GPS працюватиме і у фоні")
            else -> loadDevices()
        }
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
        if (Sim.on) { Sim.stop(); toast("Тестовий режим вимкнено") }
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
        if (requestCode == REQ_BT_ONLY) {
            if (resultCode == RESULT_OK) loadDevices() else toast("Без Bluetooth логер не підключиться")
        }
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

    private val SEP = Triple<String, Int, () -> Unit>("", 0) {}

    /** Діалог з заокругленими кнопками; null у списку — роздільник. */
    private fun choiceDialog(title: String, items: List<Triple<String, Int, () -> Unit>?>, closeText: String = "Закрити") {
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(20), px(8), px(20), px(8)) }
        val dlg = AlertDialog.Builder(this).setTitle(title).setView(vScroll(list)).setNegativeButton(closeText, null).create()
        for (it in items) {
            if (it == null) {
                list.addView(View(this).apply { setBackgroundColor(0xFFB9B8BE.toInt()) },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(1)).apply { topMargin = px(12); leftMargin = px(6); rightMargin = px(6) })
                continue
            }
            list.addView(roundItem(it.first, it.second) { dlg.dismiss(); it.third() })
        }
        dlg.show()
    }

    /** Налаштування → «Карти лімітів ▸» (макет 2b). */
    private fun mapsDialog() {
        val map = prefs.mapRegion
        val GREY = 0xFF5A5A5A.toInt(); val GREEN = 0xFF2E7D32.toInt(); val RED = 0xFFC62828.toInt()
        choiceDialog("Карти лімітів", listOf(
            Triple("Дніпропетровська обл. (~1.6 МБ)\n" + if (map == REGION_DNIPRO) "завантажена ${mapDateStr()} · оновити" else "завантажити",
                if (map == REGION_DNIPRO) GREEN else GREY) { downloadMap("dnipro_oblast", REGION_DNIPRO) },
            Triple("Україна (~27 МБ)\n" + if (map == REGION_UA) "завантажена ${mapDateStr()} · оновити" else "завантажити",
                if (map == REGION_UA) GREEN else GREY) { downloadMap("ukraine", REGION_UA) },
            null,
            Triple("Видалити карту" + if (map != null) "\n($map)" else "\n(не завантажена)",
                if (map != null) RED else GREY) { deleteMap() },
        ), "Назад")
    }

    private fun mapDateStr() = if (prefs.mapDate > 0)
        java.text.SimpleDateFormat("dd.MM.yyyy", Locale.US).format(java.util.Date(prefs.mapDate)) else ""

    /** Налаштування → «Тестовий режим» (макет 2a): вимкнено / імітація / справжній GPS без авто. */
    private fun testModeDialog() {
        val GREY = 0xFF5A5A5A.toInt(); val ORANGE = 0xFFEF6C00.toInt()
        val off = !Sim.on && !TestGps.on
        choiceDialog("Тестовий режим", listOf(
            Triple("Вимкнено", if (off) ORANGE else GREY) {
                Sim.stop(); TestGps.stop(); toast("Тестовий режим вимкнено")
            },
            Triple("Імітація поїздки\n(усе вигадане, без авто; логи не пишуться)", if (Sim.on) ORANGE else GREY) {
                when {
                    LoggerState.running -> toast("Спершу зупиніть логер (Стоп)")
                    else -> { TestGps.stop(); Sim.start(this); toast("Імітація: авто «їде» дорогами з карти — холостий, рух, перевищення, камера, глушіння і підміна GPS") }
                }
            },
            Triple("Справжній GPS телефона без авто\n(реальне місце, ліміти, камери; без OBD)", if (TestGps.on) ORANGE else GREY) {
                when {
                    LoggerState.running -> toast("Спершу зупиніть логер (Стоп)")
                    checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED -> {
                        toast("Потрібен дозвіл на геолокацію: Налаштування → GPS")
                    }
                    else -> { Sim.stop(); TestGps.start(this); toast("Тест: справжній GPS телефона без авто") }
                }
            },
        ))
    }

    private fun settingsDialog() {
        val map = prefs.mapRegion
        val GREY = 0xFF5A5A5A.toInt()
        val GREEN = 0xFF2E7D32.toInt()
        val RED = 0xFFC62828.toInt()
        // (текст, колір, дія); увімкнені перемикачі — зелені.
        val items = listOf<Triple<String, Int, () -> Unit>>(
            Triple("Bluetooth (спарити адаптер)", GREY) { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) },
            if (getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName))
                Triple("Робота у фоні: дозволено", GREEN) { askBattery() }
            else Triple("Дозволити роботу у фоні", GREY) { askBattery() },
            Triple("GPS: запис координат і ліміти\n(експериментально): " + if (prefs.gpsEnabled) "увімк." else "вимк.",
                if (prefs.gpsEnabled) GREEN else GREY) { toggleGps() },
            SEP,
            Triple("Карти лімітів  ▸\n" + (map?.let { "$it — завантажена" } ?: "не завантажено"),
                if (map != null) GREEN else GREY) { mapsDialog() },
            SEP,
            Triple("Тестовий режим: " + when { Sim.on -> "імітація поїздки"; TestGps.on -> "справжній GPS без авто"; else -> "вимк." } +
                "\n(імітація поїздки або справжній GPS без авто)",
                if (Sim.on || TestGps.on) 0xFFEF6C00.toInt() else GREY) { testModeDialog() },
            Triple("Захист від глушіння/підміни GPS\n(експериментально): " + if (prefs.drEnabled) "увімк." else "вимк.",
                if (prefs.drEnabled) GREEN else GREY) {
                prefs.drEnabled = !prefs.drEnabled
                toast(if (prefs.drEnabled)
                    "Увімкнено: без GPS або при підміні позиція рахується за OBD-швидкістю, гіроскопом і картою доріг. Діє з наступного старту логера"
                else "Вимкнено (з наступного старту логера)")
            },
            Triple("Підсвітка фону відносно ліміту\n(експериментально): " + if (prefs.speedHighlight) "увімк." else "вимк.",
                if (prefs.speedHighlight) GREEN else GREY) {
                prefs.speedHighlight = !prefs.speedHighlight
                toast(if (prefs.speedHighlight)
                    "Підсвітка увімкнена (повноекранна панель і мапа): жовтий від ліміт+${prefs.warnYellow}, червоний від ліміт+${prefs.warnRed}"
                else "Підсвітка вимкнена")
            },
            SEP,
            Triple("Межі підсвітки: жовтий +${prefs.warnYellow}, червоний +${prefs.warnRed} км/год\n(напр. ліміт 50 → ${50 + prefs.warnYellow} / ${50 + prefs.warnRed})", GREY) { warnDialog() },
            SEP,
            Triple("⏻  Вийти з застосунку\n(зупинити все — не садить батарею)", 0xFFC62828.toInt()) { exitDialog() },
        )
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(8), px(20), px(4))
        }
        val scroll = vScroll(list)
        val dlg = AlertDialog.Builder(this)
            .setTitle("Налаштування")
            .setView(scroll)
            .setNegativeButton("Закрити", null)
            .create()
        for (it in items) {
            if (it === SEP) {
                list.addView(View(this).apply { setBackgroundColor(0xFFB9B8BE.toInt()) },
                    LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, px(1)).apply { topMargin = px(14); leftMargin = px(6); rightMargin = px(6) })
                continue
            }
            val (text, color, action) = it
            val b = Button(this).apply {
                this.text = text
                isAllCaps = false
                textSize = 15f
                gravity = android.view.Gravity.CENTER_VERTICAL or android.view.Gravity.START
                setPadding(px(18), px(10), px(18), px(10))
                minHeight = px(52)
                setTextColor(0xFFFFFFFF.toInt())
                stateListAnimator = null
                background = android.graphics.drawable.GradientDrawable().apply {
                    cornerRadius = px(20).toFloat()
                    setColor(color)
                }
                setOnClickListener { dlg.dismiss(); action() }
            }
            list.addView(b, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(10) })
        }
        list.addView(TextView(this).apply {
            text = "Sandero Logbook " + AppInfo.version(this@MainActivity)
            textSize = 13f; setTextColor(0xFF888888.toInt())
            gravity = android.view.Gravity.CENTER
            setPadding(0, px(14), 0, px(2))
        })
        dlg.show()
    }

    // ---------------- GPS ----------------

    private fun hasFineLocation() =
        checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasBgLocation() =
        checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun toggleGps() {
        if (prefs.gpsEnabled) {
            prefs.gpsEnabled = false
            toast("GPS вимкнено")
            refreshServiceType()
            return
        }
        if (!hasFineLocation()) {
            requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), REQ_LOCATION)
            return
        }
        enableGps()
    }

    private fun enableGps() {
        prefs.gpsEnabled = true
        if (SpeedMap.data == null && prefs.mapRegion == null) toast("GPS увімкнено. Для лімітів завантажте карту в налаштуваннях")
        else toast("GPS увімкнено")
        if (!hasBgLocation()) {
            AlertDialog.Builder(this)
                .setTitle("GPS у фоні")
                .setMessage("Щоб GPS працював, коли логер стартує сам (після перезавантаження чи зі шторки), " +
                    "дайте дозвіл «Дозволити завжди». Без нього GPS працює, лише якщо логер запущено з відкритого застосунку.")
                .setPositiveButton("Дати дозвіл") { _, _ ->
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_BACKGROUND_LOCATION), REQ_BG_LOCATION)
                }
                .setNegativeButton("Пізніше", null)
                .show()
        }
        refreshServiceType()
    }

    /** Перезапуск foreground-сервісу з потрібним типом (GPS увімк./вимк.). */
    private fun refreshServiceType() {
        if (LoggerState.running) {
            LoggerService.start(this)
            toast("Зміни GPS діятимуть з наступного з'єднання з авто")
        }
    }

    // ---------------- Карта лімітів ----------------

    private val REGION_DNIPRO = "Дніпропетровська обл."
    private val REGION_UA = "Україна"

    private fun updateMapInfo() {
        val r = prefs.mapRegion
        LoggerState.mapInfo = if (r == null || !SpeedMap.binFile(filesDir).exists()) "" else
            r + ", завантажено " + SimpleDateFormat("dd.MM.yyyy", Locale.US).format(Date(prefs.mapDate))
    }

    private fun downloadMap(code: String, region: String) {
        toast("Завантажую карту: $region…")
        Thread {
            try {
                val conn = java.net.URL(String.format(MAP_URL, code)).openConnection() as java.net.HttpURLConnection
                conn.instanceFollowRedirects = true
                conn.connectTimeout = 15000
                conn.readTimeout = 30000
                if (conn.responseCode != 200) throw java.io.IOException("HTTP ${conn.responseCode}")
                val tmp = java.io.File(cacheDir, "speedmap.zip")
                conn.inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
                val binTmp = java.io.File(filesDir, "speedmap.bin.tmp")
                val camTmp = java.io.File(filesDir, "speedcams.csv.tmp")
                camTmp.delete()
                java.util.zip.ZipInputStream(tmp.inputStream()).use { zis ->
                    var e = zis.nextEntry
                    while (e != null) {
                        when {
                            e.name.endsWith(".bin") -> binTmp.outputStream().use { zis.copyTo(it) }
                            e.name.startsWith("speedcams") -> camTmp.outputStream().use { zis.copyTo(it) }
                        }
                        e = zis.nextEntry
                    }
                }
                tmp.delete()
                if (!binTmp.exists() || binTmp.length() < 10) throw java.io.IOException("у файлі немає карти")
                binTmp.renameTo(SpeedMap.binFile(filesDir))
                if (camTmp.exists()) camTmp.renameTo(SpeedMap.camsFile(filesDir))
                prefs.mapRegion = region
                prefs.mapDate = System.currentTimeMillis()
                updateMapInfo()
                SpeedMap.clear()
                val d = SpeedMap.load(filesDir)
                SpeedMap.install(d)
                runOnUiThread {
                    if (d == null) toast("Карту завантажено, але не вдалося прочитати")
                    else toast("Карту завантажено: $region · доріг ${d.cls.size}, камер ${d.cams.size}")
                }
            } catch (e: Exception) {
                runOnUiThread { toast("Не вдалося завантажити карту: ${e.message}") }
            }
        }.start()
    }

    private fun deleteMap() {
        if (prefs.mapRegion == null) { toast("Карту не завантажено"); return }
        SpeedMap.binFile(filesDir).delete()
        SpeedMap.camsFile(filesDir).delete()
        SpeedMap.clear()
        prefs.mapRegion = null
        updateMapInfo()
        toast("Карту лімітів видалено")
    }

    // ---------------- Датчики ----------------

    /** Модальне вікно з усіма поточними значеннями, оновлюється щосекунди. */
    /** «Датчики»: кожен параметр окремим рядком — назва, значення і «i» з поясненням саме до нього. */
    private fun sensorsDialog() {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(4), px(12), px(8))
        }
        val head = TextView(this).apply { textSize = 14f; setTextColor(0xFF888888.toInt()); setPadding(px(4), 0, 0, px(6)) }
        box.addView(head)
        // Усі параметри (без повторів за колонкою) + бортмережа; значення — з останнього опитування.
        val cols = (0 until Pids.N).distinctBy { Pids.colName(it) }
        val valueViews = HashMap<Int, TextView>()
        for (i in cols) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, px(3), 0, px(3))
            }
            row.addView(TextView(this).apply { text = Pids.label(i); textSize = 15f },
                LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            val vt = TextView(this).apply { textSize = 15f; typeface = Typeface.MONOSPACE; setPadding(px(8), 0, px(10), 0) }
            valueViews[i] = vt
            row.addView(vt)
            val hint = Hints.sensor(Pids.colName(i))
            row.addView(TextView(this).apply {
                text = "i"; textSize = 15f; gravity = Gravity.CENTER
                setTypeface(typeface, Typeface.BOLD_ITALIC)
                setTextColor(0xFFFFFFFF.toInt())
                background = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(if (hint != null) 0xFF1E88E5.toInt() else 0xFFBDBDBD.toInt())
                }
                isClickable = true
                setOnClickListener { Hints.one(this@MainActivity, Pids.label(i), hint ?: "Пояснення ще немає.") }
            }, LinearLayout.LayoutParams(px(30), px(30)))
            box.addView(row)
        }
        fun fill() {
            val v = LoggerState.values
            head.text = when {
                v != null -> "Оновлення щосекунди. «i» — пояснення до параметра."
                LoggerState.running -> "Немає даних: чекаю зв'язку з ЕБУ (запалювання). «i» — пояснення."
                else -> "Логер зупинено. «i» — пояснення до параметра."
            }
            for ((i, tv) in valueViews) {
                val x = v?.getOrNull(i) ?: Double.NaN
                tv.text = if (x.isNaN()) "—" else Pids.fmt(i, x)
            }
        }
        fill()
        val updater = object : Runnable {
            override fun run() { fill(); handler.postDelayed(this, 1000) }
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle("Датчики")
            .setView(vScroll(box))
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
        val list = Events.visible(this)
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
        val all = Events.visible(this).sortedByDescending { it.t }
        val list = if (onlyUndescribed) all.filter { !it.described } else all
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
            .setView(vScroll(box))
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

        // Коментар — поле-кнопка; текст вводиться в окремому вікні (зб. 21, макет 8a).
        box.addView(TextView(this).apply {
            text = "Коментар"; setTypeface(typeface, Typeface.BOLD); setPadding(0, px(8), 0, px(6))
        })
        var noteText = e.note
        val note = TextView(this).apply {
            textSize = 15f; minHeight = px(64)
            setPadding(px(14), px(10), px(14), px(10))
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(0xFFFFFFFF.toInt()); cornerRadius = px(14).toFloat(); setStroke(px(1), 0xFF79747E.toInt())
            }
            isClickable = true
        }
        fun showNote() {
            note.text = if (noteText.isEmpty()) "✎  Додати коментар" else "$noteText  ✎"
            note.setTextColor(if (noteText.isEmpty()) 0xFF1565C0.toInt() else 0xFF1C1B1F.toInt())
        }
        showNote()
        note.setOnClickListener {
            val sub = buildString {
                options.getOrNull(rgP.checkedRadioButtonId - 100)?.let { append(it) }
                Events.TIMINGS.getOrNull(rgT.checkedRadioButtonId - 200)?.let { if (isNotEmpty()) append(" · "); append(it.lowercase()) }
            }
            commentDialog("Коментар до події ${tf.format(Date(e.t))}", sub, noteText) { noteText = it; showNote() }
        }
        box.addView(note, LinearLayout.LayoutParams(-1, -2))

        AlertDialog.Builder(this)
            .setTitle("Подія ${tf.format(Date(e.t))}")
            .setView(vScroll(box))
            .setPositiveButton("Зберегти") { _, _ ->
                e.problem = options.getOrNull(rgP.checkedRadioButtonId - 100) ?: ""
                e.timing = Events.TIMINGS.getOrNull(rgT.checkedRadioButtonId - 200) ?: ""
                e.note = noteText.trim()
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

    /** Окреме вікно для коментаря: велике поле, клавіатура одразу, курсор у кінці. */
    private fun commentDialog(title: String, sub: String, initial: String, done: (String) -> Unit) {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(20), px(4), px(20), px(4))
        }
        if (sub.isNotEmpty()) box.addView(TextView(this).apply {
            text = sub; textSize = 13f; setTextColor(0xFF49454F.toInt()); setPadding(0, 0, 0, px(10))
        })
        val ed = EditText(this).apply {
            setText(initial)
            hint = "Що саме, коли, за яких умов…"
            textSize = 18f
            gravity = Gravity.TOP or Gravity.START
            minLines = 6; maxLines = 12
            isVerticalScrollBarEnabled = true
            inputType = android.text.InputType.TYPE_CLASS_TEXT or
                android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
            setSelection(text.length)
        }
        box.addView(ed, LinearLayout.LayoutParams(-1, -2))
        val dlg = AlertDialog.Builder(this)
            .setTitle(title)
            .setView(box)
            .setPositiveButton("Готово") { _, _ -> done(ed.text.toString()) }
            .setNegativeButton("Скасувати", null)
            .setNeutralButton("Очистити", null)
            .create()
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE or
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener { ed.setText("") }
            ed.requestFocus()
        }
        dlg.show()
    }

    // ---------------- Експорт ----------------

    /** Спершу — опис усіх подій; потім події й поточний шматок в архів, і «Поділитися». */
    /** «Надіслати архів логів»: останній архів або архів за вибрану дату. */
    private fun shareArchive() {
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(20), px(8), px(20), px(8)) }
        val dlg = AlertDialog.Builder(this).setTitle("Експорт логів").setView(list)
            .setNegativeButton("Скасувати", null).create()
        list.addView(roundItem("Останній архів\n(сьогоднішній, з поточною поїздкою)", 0xFF1565C0.toInt()) {
            dlg.dismiss()
            eventsDialog(onlyUndescribed = true) { doShare(null) }
        })
        list.addView(roundItem("Архів за дату…", 0xFF5A5A5A.toInt()) { dlg.dismiss(); pickArchive() })
        dlg.show()
    }

    /** Список наявних архівів днів (новіші зверху) — натискання надсилає вибраний. */
    private fun pickArchive() {
        Thread {
            val items = store.list().filter { it.name.startsWith("obd_") && it.name.endsWith(".zip") }
                .sortedByDescending { it.name }
            runOnUiThread {
                if (items.isEmpty()) { toast("Архівів ще немає"); return@runOnUiThread }
                val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(px(20), px(8), px(20), px(8)) }
                val dlg = AlertDialog.Builder(this).setTitle("Архів за дату").setView(vScroll(box))
                    .setNegativeButton("Скасувати", null).create()
                val inFmt = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US)
                val outFmt = java.text.SimpleDateFormat("d MMMM yyyy, EEEE", Locale("uk"))
                for (f in items) {
                    val ds = f.name.removePrefix("obd_").removeSuffix(".zip")
                    val date = try { inFmt.parse(ds) } catch (_: Exception) { null }
                    val label = (date?.let { outFmt.format(it) } ?: ds) +
                        String.format(Locale.US, "\n%.2f МБ", f.size / 1e6)
                    box.addView(roundItem(label, 0xFF5A5A5A.toInt()) { dlg.dismiss(); doShare(ds) })
                }
                dlg.show()
            }
        }.start()
    }

    private fun roundItem(text: String, color: Int, onClick: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false; textSize = 16f
        gravity = Gravity.CENTER_VERTICAL or Gravity.START
        setPadding(px(18), px(10), px(18), px(10)); minHeight = px(56)
        setTextColor(0xFFFFFFFF.toInt()); stateListAnimator = null
        background = android.graphics.drawable.GradientDrawable().apply { cornerRadius = px(20).toFloat(); setColor(color) }
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)
            .apply { topMargin = px(8) }
    }

    /** date = null — останній архів (з поточною поїздкою і очищенням списку подій); інакше «yyyy-MM-dd». */
    private fun doShare(date: String?) {
        toast("Готую архів…")
        Thread {
            val today = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).format(java.util.Date())
            val f: FileItem?
            if (date == null || date == today) {
                Events.exportDay(applicationContext, System.currentTimeMillis())
                store.snapshotCurrent()
                f = if (date == null) store.latestArchive() else store.list().firstOrNull { it.name == "obd_$date.zip" }
            } else {
                val t = java.text.SimpleDateFormat("yyyy-MM-dd", Locale.US).parse(date)!!.time + 12 * 3600_000L
                Events.exportDay(applicationContext, t)
                f = store.list().firstOrNull { it.name == "obd_$date.zip" }
            }
            // Події вже в архіві: «Останній» — список «Події» з нуля; за дату — прибираються події цього дня.
            if (f != null) Events.markExported(applicationContext, if (date == null) null else date)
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
