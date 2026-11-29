package ua.obdlogger

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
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
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var prefs: Prefs
    private lateinit var store: EventStore
    private lateinit var statusView: TextView
    private lateinit var liveView: TextView
    private lateinit var toggleBtn: Button
    private lateinit var spinner: Spinner
    private lateinit var beforeEd: EditText
    private lateinit var afterEd: EditText
    private lateinit var intervalEd: EditText
    private lateinit var tripCb: CheckBox
    private lateinit var filesBox: LinearLayout
    private var addresses: List<String> = emptyList()
    private val selected = HashSet<Uri>()
    private var files: List<FileItem> = emptyList()
    private var shownFilesVersion = -1
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 1000)
        }
    }

    private val dp get() = resources.displayMetrics.density
    private fun px(v: Int) = (v * dp).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        store = EventStore(this)
        buildUi()
        requestPerms()
    }

    override fun onResume() {
        super.onResume()
        loadDevices()
        shownFilesVersion = -1
        handler.post(tick)
    }

    override fun onPause() {
        super.onPause()
        saveSettings()
        handler.removeCallbacks(tick)
    }

    // ---------------- UI ----------------

    private fun title(text: String) = TextView(this).apply {
        this.text = text
        textSize = 18f
        setTypeface(typeface, Typeface.BOLD)
        setPadding(0, px(18), 0, px(6))
    }

    private fun button(text: String, onClick: () -> Unit) = Button(this).apply {
        this.text = text
        isAllCaps = false
        setOnClickListener { onClick() }
    }

    private fun numberRow(label: String, value: Int): Pair<LinearLayout, EditText> {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        row.addView(TextView(this).apply { text = label; textSize = 15f }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val ed = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER
            setText(value.toString())
            gravity = Gravity.END
        }
        row.addView(ed, LinearLayout.LayoutParams(px(90), WRAP_CONTENT))
        return row to ed
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(16), px(16), px(16), px(32))
        }
        // Відступ під системні панелі (edge-to-edge на нових Android).
        root.setOnApplyWindowInsetsListener { v, insets ->
            @Suppress("DEPRECATION")
            v.setPadding(px(16), px(16) + insets.systemWindowInsetTop, px(16), px(32) + insets.systemWindowInsetBottom)
            insets
        }

        statusView = TextView(this).apply { textSize = 15f }
        root.addView(statusView)

        toggleBtn = button("Запустити логер") { toggle() }
        root.addView(toggleBtn)

        val markBtn = button("⚠  ПРОБЛЕМА") { mark() }.apply {
            textSize = 22f
            setTypeface(typeface, Typeface.BOLD)
            minHeight = px(72)
        }
        root.addView(markBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(button("Примітка до останньої події") { noteDialog(null) })

        liveView = TextView(this).apply {
            typeface = Typeface.MONOSPACE
            textSize = 14f
            setPadding(0, px(8), 0, 0)
        }
        root.addView(liveView)

        root.addView(title("Адаптер ELM327"))
        spinner = Spinner(this)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (pos < addresses.size) prefs.deviceAddress = addresses[pos]
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        root.addView(spinner)
        root.addView(TextView(this).apply {
            text = "Адаптер спершу спарте в налаштуваннях Bluetooth телефона (PIN зазвичай 1234 або 0000)."
            textSize = 13f
        })
        root.addView(button("Налаштування Bluetooth") { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) })

        root.addView(title("Налаштування"))
        numberRow("Хвилин до позначки", prefs.minutesBefore).also { root.addView(it.first); beforeEd = it.second }
        numberRow("Хвилин після позначки", prefs.minutesAfter).also { root.addView(it.first); afterEd = it.second }
        numberRow("Мін. період опитування, мс", prefs.intervalMs).also { root.addView(it.first); intervalEd = it.second }
        tripCb = CheckBox(this).apply {
            text = "Записувати кожну поїздку повністю (trip_*.csv)"
            isChecked = prefs.tripLog
        }
        root.addView(tripCb)
        root.addView(button("Дозволити роботу у фоні (батарея)") { askBattery() })
        root.addView(TextView(this).apply {
            text = "Порада: додайте плитку «OBD: Проблема» у шторку швидких налаштувань — позначка одним дотиком."
            textSize = 13f
        })

        root.addView(title("Записи (Download/OBDLogger)"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("Надіслати позначені") { shareSelected() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        row.addView(button("Остання подія") { shareLastEvent() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(row)
        filesBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(filesBox)

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun refresh() {
        val running = LoggerState.running
        toggleBtn.text = if (running) "Зупинити логер" else "Запустити логер"
        val hz = if (LoggerState.hz > 0) String.format(Locale.US, " · %.1f Гц", LoggerState.hz) else ""
        statusView.text = buildString {
            append(if (running) "● " else "○ ")
            append(LoggerState.status).append(hz)
            if (LoggerState.adapter.isNotEmpty()) append("\nАдаптер: ").append(LoggerState.adapter)
            if (LoggerState.protocol.isNotEmpty()) append(" · протокол ").append(LoggerState.protocol)
            if (LoggerState.supported.isNotEmpty()) append("\nПідтримує: ").append(LoggerState.supported)
        }
        liveView.text = LoggerState.live
        if (shownFilesVersion != LoggerState.filesVersion) {
            shownFilesVersion = LoggerState.filesVersion
            refreshFiles()
        }
    }

    private fun refreshFiles() {
        files = store.list()
        filesBox.removeAllViews()
        if (files.isEmpty()) {
            filesBox.addView(TextView(this).apply { text = "Поки що немає записів" })
            return
        }
        val df = SimpleDateFormat("dd.MM HH:mm", Locale.US)
        for (f in files.take(60)) {
            val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val cb = CheckBox(this).apply {
                text = "${f.name}\n${df.format(Date(f.modified))} · ${f.size / 1024} КБ"
                textSize = 13f
                isChecked = selected.contains(f.uri)
                setOnCheckedChangeListener { _, c -> if (c) selected.add(f.uri) else selected.remove(f.uri) }
            }
            row.addView(cb, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            row.addView(button("✎") { noteDialog(f) }, LinearLayout.LayoutParams(px(48), WRAP_CONTENT))
            row.addView(button("↗") { share(listOf(f.uri)) }, LinearLayout.LayoutParams(px(48), WRAP_CONTENT))
            row.addView(button("✕") { confirmDelete(f) }, LinearLayout.LayoutParams(px(48), WRAP_CONTENT))
            filesBox.addView(row)
        }
    }

    // ---------------- Дії ----------------

    private fun saveSettings() {
        beforeEd.text.toString().toIntOrNull()?.let { prefs.minutesBefore = it }
        afterEd.text.toString().toIntOrNull()?.let { prefs.minutesAfter = it }
        intervalEd.text.toString().toIntOrNull()?.let { prefs.intervalMs = it }
        prefs.tripLog = tripCb.isChecked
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
        val bonded = try {
            getSystemService(BluetoothManager::class.java)?.adapter?.bondedDevices?.toList() ?: emptyList()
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
        saveSettings()
        if (LoggerState.running) {
            prefs.enabled = false
            LoggerService.send(this, LoggerService.ACTION_STOP)
            return
        }
        if (!hasBtPerm()) { requestPerms(); toast("Потрібен дозвіл «Пристрої поблизу»"); return }
        if (prefs.deviceAddress == null) { toast("Виберіть адаптер"); return }
        prefs.enabled = true
        LoggerService.start(this)
    }

    private fun mark() {
        saveSettings()
        if (!LoggerState.running) { toast("Логер не запущено"); return }
        LoggerService.send(this, LoggerService.ACTION_MARK)
        toast("Позначено. Збережу через ${prefs.minutesAfter} хв")
    }

    private fun noteDialog(f: FileItem?) {
        if (f == null && (!LoggerState.running || LoggerState.lastEventId < 0)) {
            toast("Немає активної події — використайте ✎ біля файлу")
            return
        }
        val ed = EditText(this).apply { hint = "Наприклад: плавають оберти, стою на N" }
        AlertDialog.Builder(this)
            .setTitle(if (f == null) "Примітка до останньої події" else f.name)
            .setView(ed)
            .setPositiveButton("Зберегти") { _, _ ->
                val text = ed.text.toString().trim()
                if (text.isEmpty()) return@setPositiveButton
                if (f == null) {
                    LoggerService.send(this, LoggerService.ACTION_NOTE) {
                        putExtra(LoggerService.EXTRA_EVENT, LoggerState.lastEventId)
                        putExtra(LoggerService.EXTRA_TEXT, text)
                    }
                } else {
                    toast(if (store.appendNote(f.uri, text)) "Додано" else "Не вдалося дописати")
                    LoggerState.filesVersion++
                }
            }
            .setNegativeButton("Скасувати", null)
            .show()
    }

    private fun share(uris: List<Uri>) {
        if (uris.isEmpty()) { toast("Нічого не вибрано"); return }
        val i = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
        }
        i.type = "text/csv"
        i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(i, "Надіслати лог"))
    }

    private fun shareSelected() = share(files.filter { selected.contains(it.uri) }.map { it.uri })

    private fun shareLastEvent() {
        val f = files.firstOrNull { it.name.startsWith("event_") }
        if (f == null) toast("Подій ще немає") else share(listOf(f.uri))
    }

    private fun confirmDelete(f: FileItem) {
        AlertDialog.Builder(this)
            .setMessage("Видалити ${f.name}?")
            .setPositiveButton("Видалити") { _, _ -> selected.remove(f.uri); store.delete(f.uri) }
            .setNegativeButton("Ні", null)
            .show()
    }

    @SuppressLint("BatteryLife")
    private fun askBattery() {
        val pm = getSystemService(PowerManager::class.java)
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Вже дозволено")
            return
        }
        try {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (_: Exception) {
            startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}
