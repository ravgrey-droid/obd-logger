package ua.obdlogger

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import java.util.Locale
import kotlin.math.PI
import kotlin.math.min
import kotlin.math.sin

/**
 * Звукові оповіщення (зб. 20):
 * - гучний «Біііп — Бііп» (синус 1 кГц, повна гучність потоку «Медіа»);
 * - голос українською через системний синтез мовлення (Google «Синтез мовлення»).
 *   Якщо українського голосу немає — замість фрази гучний сигнал.
 * Обидва йдуть потоком навігаційних підказок (гучність «Медіа»), музику на час фрази приглушують.
 */
object Voice {
    private val h = Handler(Looper.getMainLooper())
    private var tts: TextToSpeech? = null
    @Volatile var ready = false
        private set
    @Volatile var note = ""        // для «Інформації»: стан голосу
        private set

    private val attrs = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    fun init(ctx: Context) {
        if (tts != null) return
        val app = ctx.applicationContext
        h.post {
            if (tts != null) return@post
            tts = TextToSpeech(app) { st -> onInit(st) }
        }
    }

    private fun onInit(st: Int) {
        val t = tts
        if (st != TextToSpeech.SUCCESS || t == null) { note = "синтез мовлення недоступний"; return }
        val r = t.setLanguage(Locale("uk", "UA"))
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
            note = "немає українського голосу — встановіть у «Синтез мовлення» (Google)"
        } else {
            t.setAudioAttributes(attrs)
            t.setSpeechRate(1.05f)
            ready = true
            note = "українська"
        }
    }

    /** Звільнити синтез мовлення (вихід з застосунку). */
    fun shutdown() {
        val t = tts
        tts = null; ready = false
        try { t?.stop(); t?.shutdown() } catch (_: Exception) {}
    }

    /** Сказати фразу; якщо голосу немає — гучний подвійний сигнал. */
    fun say(text: String) {
        val t = tts
        if (ready && t != null) {
            try { t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "a" + System.nanoTime()); return } catch (_: Exception) {}
        }
        beepTwice()
    }

    /** «Біііп — Бііп»: 450 мс, пауза 150 мс, 300 мс. */
    fun beepTwice() = Thread {
        try { play(listOf(450 to true, 150 to false, 300 to true)) } catch (_: Exception) {}
    }.start()

    private fun play(parts: List<Pair<Int, Boolean>>) {
        val rate = 22050
        val total = parts.sumOf { it.first } * rate / 1000
        val buf = ShortArray(total)
        var pos = 0
        val f = 1000.0
        for ((ms, on) in parts) {
            val n = ms * rate / 1000
            if (on) {
                val fade = rate / 200 // 5 мс без клацання
                for (i in 0 until n) {
                    val env = min(1.0, min(i, n - 1 - i).toDouble() / fade)
                    buf[pos + i] = (sin(2 * PI * f * i / rate) * env * 32000).toInt().toShort()
                }
            }
            pos += n
        }
        val track = AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(buf.size * 2)
            .build()
        track.write(buf, 0, buf.size)
        track.play()
        Thread.sleep(parts.sumOf { it.first }.toLong() + 200)
        track.release()
    }

}
