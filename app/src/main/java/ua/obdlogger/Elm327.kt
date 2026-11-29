package ua.obdlogger

import android.os.SystemClock
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class ElmTimeout(cmd: String) : IOException("Немає відповіді на $cmd")

/** Мінімальний драйвер ELM327 поверх потоку Bluetooth SPP. */
class Elm327(private val inp: InputStream, private val out: OutputStream) {

    var version = ""
        private set
    var protocol = ""
        private set
    val supported = HashSet<Int>()

    /** Суфікс "1" після PID: адаптер не чекає інших ЕБУ — у рази швидше на CAN. */
    private var oneResponse = true

    fun cmd(c: String, timeoutMs: Long = 1500): String {
        while (inp.available() > 0) inp.read()
        out.write((c + "\r").toByteArray(Charsets.US_ASCII))
        out.flush()
        val sb = StringBuilder()
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (true) {
            if (inp.available() > 0) {
                val b = inp.read()
                if (b < 0) throw IOException("Потік закрито")
                if (b == '>'.code) break
                if (b != 0) sb.append(b.toChar())
            } else {
                if (SystemClock.elapsedRealtime() > deadline) throw ElmTimeout(c)
                Thread.sleep(4)
            }
        }
        return sb.toString()
            .replace("SEARCHING...", "")
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.equals(c, ignoreCase = true) }
            .joinToString("\n")
    }

    fun init() {
        cmd("ATZ", 5000)
        Thread.sleep(300)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT1")) {
            try { cmd(c) } catch (_: ElmTimeout) {}
        }
        version = try { cmd("ATI") } catch (_: ElmTimeout) { "?" }
        cmd("ATSP0")
    }

    /** Пробує достукатися до ЕБУ двигуна. true — ЕБУ відповідає (запалювання ввімкнене). */
    fun connectEcu(): Boolean {
        val r = try { cmd("0100", 10000) } catch (_: ElmTimeout) { return false }
        if (parseAll(r, 0x00, 4).isEmpty()) return false
        protocol = try { cmd("ATDPN").removePrefix("A") } catch (_: ElmTimeout) { "?" }
        // На CAN 11 біт (протоколи 6, 8) звертаємось напряму до ЕБУ двигуна (7E0),
        // щоб робот Easy-R та інші блоки не змішувались у відповідях.
        if (protocol == "6" || protocol == "8") {
            try {
                cmd("ATSH7E0")
                if (parseAll(cmd("0100", 3000), 0x00, 4).isEmpty()) cmd("ATSH7DF")
            } catch (_: ElmTimeout) {
                try { cmd("ATSH7DF") } catch (_: ElmTimeout) {}
            }
        }
        readSupported()
        return true
    }

    private fun readSupported() {
        supported.clear()
        var base = 0x00
        while (base <= 0x40) {
            val r = try { cmd("01%02X".format(base), 3000) } catch (_: ElmTimeout) { break }
            val all = parseAll(r, base, 4)
            if (all.isEmpty()) break
            for (d in all) {
                for (i in 0 until 32) {
                    if ((d[i / 8] shr (7 - i % 8)) and 1 == 1) supported.add(base + i + 1)
                }
            }
            if (!supported.contains(base + 0x20)) break
            base += 0x20
        }
    }

    fun readPid(pid: Int, n: Int): IntArray? {
        val c = "01%02X".format(pid) + if (oneResponse) "1" else ""
        val r = try { cmd(c, 1000) } catch (_: ElmTimeout) { return null }
        if (oneResponse && r.trim() == "?") {
            oneResponse = false
            return readPid(pid, n)
        }
        return parseAll(r, pid, n).firstOrNull()
    }

    fun voltage(): Double? = try {
        cmd("ATRV", 800).trim().removeSuffix("V").replace(',', '.').toDoubleOrNull()
    } catch (_: ElmTimeout) { null }

    companion object {
        /** Усі відповіді виду "41 PP AA BB ..." (кілька ЕБУ — кілька рядків). */
        fun parseAll(resp: String, pid: Int, n: Int): List<IntArray> {
            val key = "41%02X".format(pid)
            val res = ArrayList<IntArray>()
            for (raw in resp.uppercase().lines()) {
                val line = raw.replace(" ", "")
                val i = line.indexOf(key)
                if (i < 0) continue
                val data = line.substring(i + 4)
                if (data.length < n * 2) continue
                try {
                    res.add(IntArray(n) { data.substring(it * 2, it * 2 + 2).toInt(16) })
                } catch (_: NumberFormatException) {}
            }
            return res
        }
    }
}
