package ua.obdlogger

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Після перезавантаження/оновлення — знову запускає логер, якщо він був увімкнений. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (Prefs(context).exited) return   // вийшли з застосунку — до наступного відкриття нічого
        if (Prefs(context).enabled) {
            try { LoggerService.start(context) } catch (_: Exception) { LoggerService.showIdle(context) }
        } else {
            LoggerService.showIdle(context)  // шторка зі «Старт» і після перезавантаження
        }
    }
}
