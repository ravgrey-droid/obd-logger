package ua.obdlogger

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import java.io.IOException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class LoggerService : Service() {

    companion object {
        const val ACTION_START = "ua.obdlogger.START"
        const val ACTION_STOP = "ua.obdlogger.STOP"
        const val ACTION_MARK = "ua.obdlogger.MARK"
        const val ACTION_NOTE = "ua.obdlogger.NOTE"
        const val EXTRA_EVENT = "event"
        const val EXTRA_TEXT = "text"
        const val KEY_NOTE = "note"

        private const val CH_STATUS = "status"
        private const val CH_EVENTS = "events"
        private const val NOTIF_ID = 1
        private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")

        fun start(ctx: Context) {
            ctx.startForegroundService(Intent(ctx, LoggerService::class.java).setAction(ACTION_START))
        }

        fun send(ctx: Context, action: String, block: Intent.() -> Unit = {}) {
            val i = Intent(ctx, LoggerService::class.java).setAction(action).apply(block)
            ctx.startService(i)
        }
    }

    private lateinit var prefs: Prefs
    private lateinit var store: EventStore
    private lateinit var nm: NotificationManager
    private val buffer = ArrayDeque<Sample>()
    private val pending = ArrayList<PendingEvent>()
    private val done = LinkedHashMap<Int, PendingEvent>()
    private val ids = AtomicInteger((System.currentTimeMillis() / 1000 % 100000).toInt())
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var worker: Thread? = null
    @Volatile private var running = false
    @Volatile private var socket: BluetoothSocket? = null
    @Volatile private var trip: TripWriter? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotif = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        store = EventStore(this)
        nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CH_STATUS, "Стан логера", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(CH_EVENTS, "Події", NotificationManager.IMPORTANCE_DEFAULT)
        )
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "obdlogger:poll")
            .apply { setReferenceCounted(false) }
        scheduler.scheduleWithFixedDelay(Runnable { finalizeDue() }, 2, 2, TimeUnit.SECONDS)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action == ACTION_STOP) {
            prefs.enabled = false
            shutdown()
            return START_NOT_STICKY
        }
        if (action == null && !prefs.enabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!goForeground()) return START_NOT_STICKY
        when (action) {
            ACTION_MARK -> mark()
            ACTION_NOTE -> note(intent!!)
        }
        if (worker == null) {
            running = true
            LoggerState.running = true
            worker = Thread({ workerLoop() }, "obd-worker").also { it.start() }
        }
        return START_STICKY
    }

    private fun goForeground(): Boolean = try {
        startForeground(NOTIF_ID, statusNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        true
    } catch (e: Exception) {
        LoggerState.status = "Не вдалося запустити: ${e.message} (перевірте дозвіл Bluetooth)"
        stopSelf()
        false
    }

    private fun shutdown() {
        running = false
        worker?.interrupt()
        closeSocket()
        worker = null
        finalizeAll()
        LoggerState.running = false
        LoggerState.status = "Зупинено"
        LoggerState.live = ""
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        running = false
        worker?.interrupt()
        closeSocket()
        finalizeAll()
        scheduler.shutdownNow()
        releaseWake()
        LoggerState.running = false
        super.onDestroy()
    }

    // ---------------- Події ----------------

    private fun mark() {
        val ev = PendingEvent(ids.incrementAndGet(), System.currentTimeMillis(), prefs.minutesBefore, prefs.minutesAfter)
        synchronized(pending) { pending.add(ev) }
        LoggerState.lastEventId = ev.id
        trip?.mark(ev.mark, ev.id)
        beep()
        val msg = if (ev.after > 0) "Записую ще ${ev.after} хв, потім збережу" else "Зберігаю…"
        eventNotification(ev, "⚠ Подію позначено", msg)
        if (ev.after == 0) scheduler.execute(Runnable { finalizeDue() })
    }

    private fun note(intent: Intent) {
        val text = RemoteInput.getResultsFromIntent(intent)?.getCharSequence(KEY_NOTE)?.toString()
            ?: intent.getStringExtra(EXTRA_TEXT)
        val id = intent.getIntExtra(EXTRA_EVENT, LoggerState.lastEventId)
        if (text.isNullOrBlank()) return
        val p = synchronized(pending) { pending.firstOrNull { it.id == id } }
        if (p != null) {
            synchronized(p.notes) { p.notes.add(text) }
            eventNotification(p, "⚠ Подію позначено", "Примітку додано: $text")
            return
        }
        val d = synchronized(done) { done[id] } ?: return
        val uri = d.uri ?: return
        store.appendNote(uri, text)
        eventNotification(d, "Подію збережено", "Примітку додано: $text")
    }

    private fun finalizeDue() {
        val now = System.currentTimeMillis()
        val due = synchronized(pending) {
            pending.filter { it.until <= now }.also { pending.removeAll(it.toSet()) }
        }
        due.forEach { finalizeEvent(it) }
    }

    private fun finalizeAll() {
        val all = synchronized(pending) { pending.toList().also { pending.clear() } }
        all.forEach { finalizeEvent(it) }
    }

    private fun finalizeEvent(ev: PendingEvent) {
        val from = ev.mark - ev.before * 60_000L
        val rows = synchronized(buffer) { buffer.filter { it.t in from..ev.until } }
        val uri = try { store.writeEvent(ev, rows, prefs.car) } catch (e: Exception) { null }
        ev.uri = uri
        synchronized(done) {
            done[ev.id] = ev
            while (done.size > 20) done.remove(done.keys.first())
        }
        if (uri != null) {
            eventNotification(ev, "Подію збережено", "${ev.name} · ${rows.size} рядків · Download/OBDLogger")
        } else {
            eventNotification(ev, "Помилка збереження події", "Не вдалося записати файл")
        }
    }

    private fun beep() {
        try {
            val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, 90)
            tg.startTone(ToneGenerator.TONE_PROP_BEEP2, 400)
            scheduler.schedule(Runnable { tg.release() }, 1, TimeUnit.SECONDS)
        } catch (_: Exception) {}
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
            if (adapter == null || !adapter.isEnabled) { setStatus("Bluetooth вимкнено"); sleepQuiet(10_000); continue }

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
                    setStatus("Адаптер підключено · чекаю ЕБУ (запалювання)")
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
                trip?.close()
                trip = null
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
        val active = Pids.all.indices.filter { elm.supported.contains(Pids.all[it].pid) }
        LoggerState.protocol = elm.protocol
        LoggerState.supported = active.joinToString(", ") { Pids.all[it].col }
        acquireWake()
        val cols = active + Pids.VOLT
        trip = if (prefs.tripLog) try { store.openTrip(cols, prefs.car) } catch (_: Exception) { null } else null
        setStatus("Пишу · протокол ${elm.protocol}")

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
                addSample(s)
                trip?.write(s)
                cycle++

                rateN++
                val now = SystemClock.elapsedRealtime()
                if (now - rateT >= 3000) {
                    LoggerState.hz = rateN * 1000.0 / (now - rateT)
                    rateT = now
                    rateN = 0
                }
                LoggerState.live = cols.joinToString("\n") { "${Pids.label(it)}: ${Pids.fmt(it, s.v[it])}" }
                updateNotification(force = false)

                val wait = prefs.intervalMs - (SystemClock.elapsedRealtime() - start)
                if (wait > 0) Thread.sleep(wait)
            }
        } catch (_: InterruptedException) {
        } finally {
            trip?.close()
            trip = null
            releaseWake()
            LoggerState.live = ""
            LoggerState.hz = 0.0
        }
    }

    private fun addSample(s: Sample) {
        val keepMs = maxOf(10, prefs.minutesBefore + prefs.minutesAfter + 1) * 60_000L
        synchronized(buffer) {
            buffer.addLast(s)
            while (buffer.isNotEmpty() && buffer.first().t < s.t - keepMs) buffer.removeFirst()
        }
    }

    private fun acquireWake() {
        try { wakeLock?.acquire(12 * 60 * 60_000L) } catch (_: Exception) {}
    }

    private fun releaseWake() {
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
    }

    // ---------------- Сповіщення ----------------

    private fun servicePI(action: String, req: Int, mutable: Boolean = false, extra: Intent.() -> Unit = {}): PendingIntent {
        val i = Intent(this, LoggerService::class.java).setAction(action).apply(extra)
        val f = PendingIntent.FLAG_UPDATE_CURRENT or
            if (mutable) PendingIntent.FLAG_MUTABLE else PendingIntent.FLAG_IMMUTABLE
        return PendingIntent.getService(this, req, i, f)
    }

    private fun openAppPI(): PendingIntent = PendingIntent.getActivity(
        this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
    )

    private fun icon() = Icon.createWithResource(this, R.drawable.ic_stat)

    private fun statusNotification(): Notification {
        val text = buildString {
            append(LoggerState.status)
            if (LoggerState.hz > 0) append(String.format(java.util.Locale.US, " · %.1f Гц", LoggerState.hz))
        }
        val big = if (LoggerState.live.isNotEmpty()) text + "\n" + LoggerState.live.lines().take(6).joinToString(" · ") else text
        return Notification.Builder(this, CH_STATUS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle("OBD Логер")
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(big))
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppPI())
            .addAction(Notification.Action.Builder(icon(), "⚠ ПРОБЛЕМА", servicePI(ACTION_MARK, 1)).build())
            .addAction(Notification.Action.Builder(icon(), "Стоп", servicePI(ACTION_STOP, 2)).build())
            .apply {
                if (android.os.Build.VERSION.SDK_INT >= 31)
                    setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
            }
            .build()
    }

    private fun updateNotification(force: Boolean) {
        if (!running) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastNotif < 5000) return
        lastNotif = now
        try { nm.notify(NOTIF_ID, statusNotification()) } catch (_: Exception) {}
    }

    private fun eventNotification(ev: PendingEvent, title: String, text: String) {
        val ri = RemoteInput.Builder(KEY_NOTE).setLabel("Що сталося? (можна голосом)").build()
        val notePI = servicePI(ACTION_NOTE, 1000 + ev.id, mutable = true) { putExtra(EXTRA_EVENT, ev.id) }
        val n = Notification.Builder(this, CH_EVENTS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setContentIntent(openAppPI())
            .addAction(Notification.Action.Builder(icon(), "Примітка", notePI).addRemoteInput(ri).build())
            .build()
        try { nm.notify(1000 + ev.id, n) } catch (_: Exception) {}
    }
}
