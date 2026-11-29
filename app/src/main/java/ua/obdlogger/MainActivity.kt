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
    private lateinit var liveView: TextView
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

        spinner = Spinner(this)
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (pos < addresses.size) prefs.deviceAddress = addresses[pos]
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        root.addView(spinner)

        toggleBtn = button("Старт") { toggle() }
        root.addView(toggleBtn)

        statusView = TextView(this).apply { textSize = 14f; setPadding(0, px(8), 0, px(8)) }
        root.addView(statusView)

        liveView = TextView(this).apply { typeface = Typeface.MONOSPACE; textSize = 18f }
        root.addView(liveView)

        root.addView(button("Надіслати архів логів") { shareArchive() })
        root.addView(button("Bluetooth (спарити адаптер)") { startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS)) })
        root.addView(button("Дозволити роботу у фоні") { askBattery() })

        setContentView(ScrollView(this).apply { addView(root) })
    }

    private fun refresh() {
        toggleBtn.text = if (LoggerState.running) "Стоп" else "Старт"
        statusView.text = buildString {
            append(if (LoggerState.running) "● " else "○ ").append(LoggerState.status)
            if (LoggerState.hz > 0) append(String.format(Locale.US, " · %.1f Гц", LoggerState.hz))
            if (LoggerState.adapter.isNotEmpty()) append("\nАдаптер: ").append(LoggerState.adapter)
            if (LoggerState.protocol.isNotEmpty()) append(" · протокол ").append(LoggerState.protocol)
            if (LoggerState.supported.isNotEmpty()) append("\nПідтримує: ").append(LoggerState.supported)
        }
        liveView.text = LoggerState.live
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
