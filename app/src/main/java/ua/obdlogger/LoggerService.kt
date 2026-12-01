package ua.obdlogger

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import java.io.IOException
import java.util.Locale
import java.util.UUID

/**
 * Фоновий сервіс: підключення до ELM327, опитування параметрів, запис у trip_*.csv, щогодини — в архів дня obd_*.zip.
 */
class LoggerService : Service() {

    companion object {
        const val ACTION_START = "ua.obdlogger.START"
        const val ACTION_STOP = "ua.obdlogger.STOP"
        const val ACTION_MARK = "ua.obdlogger.MARK"
        const val ACTION_EXIT = "ua.obdlogger.EXIT"

        private const val CH_STATUS = "status"
        private const val NOTIF_ID = 1
        private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, LoggerService::class.java).setAction(ACTION_START))
        }

        /**
         * Шторка, коли логер зупинено: «Sandero Logbook зупинено», кнопка «Старт»,
         * натискання відкриває застосунок. Той самий id, що й у робочої шторки.
         */
        fun showIdle(ctx: Context) {
            if (LoggerState.running) return
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            nm.createNotificationChannel(
                NotificationChannel(CH_STATUS, "Стан логера", NotificationManager.IMPORTANCE_LOW)
            )
            val openApp = PendingIntent.getActivity(
                ctx, 0, Intent(ctx, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
            )
            // «▶ Старт» відкриває застосунок і стартує звідти: там можна спитати «Увімкнути Bluetooth?».
            val startPI = PendingIntent.getActivity(
                ctx, 4, Intent(ctx, MainActivity::class.java).setAction(MainActivity.ACTION_START_FROM_SHADE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val n = Notification.Builder(ctx, CH_STATUS)
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("Sandero Logbook зупинено")
                .setContentText("Натисніть «Старт», щоб почати запис")
                .setColor(StateColors.ORANGE)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(openApp)
                .addAction(Notification.Action.Builder(Icon.createWithResource(ctx, R.drawable.ic_stat), "▶ Старт", startPI).build())
                .build()
            try { nm.notify(NOTIF_ID, n) } catch (_: Exception) {}
        }

        /** «Вийти з застосунку»: зупинити все, прибрати шторку і завершити процес. */
        fun exit(ctx: Context) {
            ctx.startService(Intent(ctx, LoggerService::class.java).setAction(ACTION_EXIT))
        }

        fun stop(ctx: Context) {
            ctx.startService(Intent(ctx, LoggerService::class.java).setAction(ACTION_STOP))
        }
    }

    private lateinit var prefs: Prefs
    private lateinit var store: LogStore
    private var gps: Gps? = null
    private lateinit var nm: NotificationManager
    private var worker: Thread? = null
    @Volatile private var running = false
    @Volatile private var socket: BluetoothSocket? = null
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        ResMon.start(this)
        super.onCreate()
        prefs = Prefs(this)
        store = LogStore(this)
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_STATUS, "Стан логера", NotificationManager.IMPORTANCE_LOW)
        )
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "obdlogger:poll")
            .apply { setReferenceCounted(false) }
        if (SpeedMap.data == null) SpeedMap.loadAsync(filesDir)
        if (LoggerState.mapInfo.isEmpty() && prefs.mapRegion != null && SpeedMap.binFile(filesDir).exists()) {
            LoggerState.mapInfo = prefs.mapRegion + ", завантажено " +
                java.text.SimpleDateFormat("dd.MM.yyyy", Locale.US).format(java.util.Date(prefs.mapDate))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_EXIT) {
            prefs.enabled = false
            prefs.exited = true
            val w = worker
            shutdown(idle = false)
            Thread {
                // Дати запису дописати поточну частину в архів дня, потім прибрати все і завершити процес.
                try { w?.join(8000) } catch (_: Exception) {}
                try { getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID) } catch (_: Exception) {}
                try { Voice.shutdown() } catch (_: Exception) {}
                android.os.Process.killProcess(android.os.Process.myPid())
            }.start()
            return START_NOT_STICKY
        }
        if (action == ACTION_STOP) {
            prefs.enabled = false
            shutdown()
            return START_NOT_STICKY
        }
        if (action == ACTION_START) prefs.enabled = true
        if (action == null && !prefs.enabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!goForeground()) return START_NOT_STICKY
        if (action == ACTION_MARK) Events.mark(this)
        if (worker == null) {
            running = true
            LoggerState.running = true
            worker = Thread({ workerLoop() }, "obd-worker").also { it.start() }
        }
        return START_STICKY
    }

    private fun hasLocationPerm() =
        checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** Foreground: connectedDevice, а з увімкненим GPS — ще й location (якщо дозволено). */
    private fun goForeground(): Boolean {
        val base = ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        if (prefs.gpsEnabled && hasLocationPerm()) {
            try {
                startForeground(NOTIF_ID, statusNotification(), base or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
                LoggerState.gpsAllowed = true
                return true
            } catch (e: Exception) {
                // Запуск з фону без дозволу «завжди» — працюємо без GPS.
                LoggerState.gpsStatus = "GPS недоступний у фоні: дайте дозвіл «Дозволити завжди»"
            }
        }
        LoggerState.gpsAllowed = false
        return try {
            startForeground(NOTIF_ID, statusNotification(), base)
            true
        } catch (e: Exception) {
            LoggerState.status = "Не вдалося запустити: ${e.message} (перевірте дозвіл Bluetooth)"
            stopSelf()
            false
        }
    }

    private fun shutdown(idle: Boolean = true) {
        running = false
        worker?.interrupt()
        closeSocket()
        worker = null
        LoggerState.running = false
        LoggerState.connected = false
        LoggerState.status = "Зупинено"
        LoggerState.live = ""
        LoggerState.hz = 0.0
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (idle) showIdle(this)
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        closeSocket()
        releaseWake()
        LoggerState.running = false
        super.onDestroy()
    }

    // ---------------- Опитування ----------------

    private fun setStatus(s: String) {
        LoggerState.status = s
        updateNotification(force = true)
    }

    private fun sleepQuiet(ms: Long) {
        try { Thread.sleep(ms) } catch (_: InterruptedException) {}
    }

    @SuppressLint("MissingPermission")
    private fun connect(dev: BluetoothDevice): BluetoothSocket {
        try {
            val s = dev.createRfcommSocketToServiceRecord(SPP)
            s.connect()
            return s
        } catch (e: IOException) {
            // Запасний варіант для китайських клонів ELM327.
            val m = dev.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
            val s = m.invoke(dev, 1) as BluetoothSocket
            s.connect()
            return s
        }
    }

    private fun closeSocket() {
        try { socket?.close() } catch (_: Exception) {}
        socket = null
    }

    private fun workerLoop() {
        var ecuSilentSince = 0L
        while (running) {
            val addr = prefs.deviceAddress
            val adapter = getSystemService(BluetoothManager::class.java)?.adapter
            if (addr == null) { setStatus("Не вибрано адаптер"); sleepQuiet(10_000); continue }
            if (adapter == null || !adapter.isEnabled) {
                setStatus("Bluetooth вимкнено"); LoggerState.btOff = true; updateNotification(force = false)
                sleepQuiet(10_000); continue
            }
            if (LoggerState.btOff) { LoggerState.btOff = false; updateNotification(force = false) }

            setStatus("Підключаюсь до адаптера…")
            val sock = try { connect(adapter.getRemoteDevice(addr)) } catch (e: Exception) { null }
            if (sock == null) {
                setStatus("Адаптер недоступний — повтор через 20 с")
                sleepQuiet(20_000)
                continue
            }
            socket = sock
            var longPause = false
            try {
                val elm = Elm327(sock.inputStream, sock.outputStream)
                elm.init()
                LoggerState.adapter = elm.version
                while (running) {
                    setStatus("Адаптер підключено · чекаю ЕБУ (увімкніть запалювання)")
                    if (elm.connectEcu()) {
                        ecuSilentSince = 0
                        session(elm)
                    } else {
                        val now = SystemClock.elapsedRealtime()
                        if (ecuSilentSince == 0L) ecuSilentSince = now
                        if (now - ecuSilentSince > 10 * 60_000L) {
                            longPause = true
                            break
                        }
                        sleepQuiet(10_000)
                    }
                }
            } catch (e: Exception) {
                if (running) setStatus("Зв'язок втрачено: ${e.message}")
            } finally {
                releaseWake()
            }
            closeSocket()
            if (!running) break
            if (longPause) {
                setStatus("ЕБУ мовчить (авто вимкнене) · перевірка раз на хвилину")
                sleepQuiet(60_000)
            } else {
                sleepQuiet(3_000)
            }
        }
    }

    private fun session(elm: Elm327) {
        // Масштаби з PID 4F: A — макс. λ, D — макс. MAP ×10 кПа.
        Pids.mapScale = 1.0
        Pids.lambdaScale = 2.0
        if (elm.supported.contains(0x4F)) {
            elm.readPid(0x4F, 4)?.let { d ->
                if (d[0] > 0) Pids.lambdaScale = d[0].toDouble()
                if (d[3] > 0) Pids.mapScale = d[3] * 10.0 / 255.0
            }
        }
        val active = Pids.all.indices.filter { i ->
            val p = Pids.all[i]
            elm.supported.contains(p.pid) &&
                // якщо є 34, колонки з 24 не потрібні (та сама λ)
                !(p.pid == 0x24 && elm.supported.contains(0x34))
        }
        LoggerState.protocol = elm.protocol
        LoggerState.supported = active.map { Pids.all[it].col }.distinct().joinToString(", ")
        LoggerState.supportedHex = elm.supported.sorted().joinToString(" ") { "%02X".format(it) } +
            String.format(java.util.Locale.US, " · масштаб MAP %.2f, λ %.0f", Pids.mapScale, Pids.lambdaScale)
        acquireWake()
        if (prefs.gpsEnabled && LoggerState.gpsAllowed) {
            TestGps.stop()
            gps = Gps(this, store).also { it.start() }
        }
        LoggerState.connected = true
        updateNotification(force = true)
        val cols = active + Pids.VOLT
        try { store.archiveOrphans() } catch (_: Exception) {}
        val sessionStart = System.currentTimeMillis()
        LoggerState.sessionStart = sessionStart
        var part = 1
        var trip = try { store.openTrip(cols, prefs.car, sessionStart, part) } catch (_: Exception) { null }
        setStatus(if (trip != null) "Пишу лог · протокол ${elm.protocol}" else "Читаю (файл логу не створено!) · протокол ${elm.protocol}")

        val v = DoubleArray(Pids.N) { Double.NaN }
        var cycle = 0
        var fails = 0
        var rateT = SystemClock.elapsedRealtime()
        var rateN = 0
        try {
            while (running) {
                val start = SystemClock.elapsedRealtime()
                var gotFast = false
                for (i in active) {
                    val p = Pids.all[i]
                    if (!p.fast && cycle % 5 != 0) continue
                    val d = elm.readPid(p.pid, p.bytes)
                    v[i] = if (d != null) p.decode(d) else Double.NaN
                    if (p.fast && d != null) gotFast = true
                }
                v[Pids.VOLT] = elm.voltage() ?: Double.NaN
                if (!gotFast) {
                    if (++fails >= 5) break // ЕБУ замовк — запалювання вимкнули
                    continue
                }
                fails = 0
                val s = Sample(System.currentTimeMillis(), v.copyOf())
                trip?.write(s)
                // Щогодини: закрити шматок, перенести в архів дня, почати новий.
                val cur = trip
                if (cur != null && store.hourChanged(cur.chunkStart, s.t)) {
                    cur.close()
                    LoggerState.chunkUri = null
                    LoggerState.chunkName = null
                    store.archiveChunk(cur.uri, cur.name)
                    part++
                    trip = try { store.openTrip(cols, prefs.car, sessionStart, part) } catch (_: Exception) { null }
                }
                cycle++

                rateN++
                val now = SystemClock.elapsedRealtime()
                if (now - rateT >= 3000) {
                    LoggerState.hz = rateN * 1000.0 / (now - rateT)
                    rateT = now
                    rateN = 0
                }
                LoggerState.values = s.v
                LoggerState.live = cols.joinToString("\n") { "${Pids.label(it)}: ${Pids.fmt(it, s.v[it])}" }
                updateNotification(force = false)

                val wait = prefs.intervalMs - (SystemClock.elapsedRealtime() - start)
                if (wait > 0) Thread.sleep(wait)
            }
        } catch (_: InterruptedException) {
        } finally {
            trip?.let {
                it.close()
                LoggerState.chunkUri = null
                LoggerState.chunkName = null
                store.archiveChunk(it.uri, it.name)
            }
            gps?.stop()
            gps = null
            releaseWake()
            LoggerState.live = ""
            LoggerState.values = null
            LoggerState.hz = 0.0
            LoggerState.connected = false
            updateNotification(force = true)
        }
    }

    private fun acquireWake() {
        try { wakeLock?.acquire(12 * 60 * 60_000L) } catch (_: Exception) {}
    }

    private fun releaseWake() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
    }

    // ---------------- Сповіщення ----------------

    private var lastNotifState: Int? = null

    /** У шторці — лише стан зв'язку, кнопки «Проблема» і «Стоп». Колір: navy / помаранчевий. */
    private fun statusNotification(): Notification {
        val connected = LoggerState.connected
        val btOff = !connected && LoggerState.btOff
        val openApp = if (btOff) PendingIntent.getActivity(
            this, 5, Intent(this, MainActivity::class.java).setAction(MainActivity.ACTION_ENABLE_BT)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        ) else PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val stopPI = PendingIntent.getService(
            this, 2, Intent(this, LoggerService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val markPI = PendingIntent.getService(
            this, 3, Intent(this, LoggerService::class.java).setAction(ACTION_MARK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val icon = Icon.createWithResource(this, R.drawable.ic_stat)
        return Notification.Builder(this, CH_STATUS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(if (connected) "Зв'язок з OBD встановлено" else "Немає зв'язку з OBD")
            .setContentText(when {
                connected -> "Обмін даними йде"
                btOff -> "Bluetooth вимкнено — натисніть, щоб увімкнути"
                else -> "Очікую адаптер і запалювання"
            })
            .setColor(StateColors.bg(connected))
            .setColorized(true)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openApp)
            .addAction(Notification.Action.Builder(icon, "⚠ Проблема", markPI).build())
            .addAction(Notification.Action.Builder(icon, "Стоп", stopPI).build())
            .apply {
                if (android.os.Build.VERSION.SDK_INT >= 31)
                    setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }
            .build()
    }

    /** Оновлює шторку лише коли змінився стан зв'язку. */
    private fun updateNotification(force: Boolean) {
        if (!running) return
        val state = if (LoggerState.connected) 1 else if (LoggerState.btOff) 2 else 0
        if (state == lastNotifState) return
        lastNotifState = state
        try { nm.notify(NOTIF_ID, statusNotification()) } catch (_: Exception) {}
    }
}
