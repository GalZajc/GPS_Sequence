package com.gpssequence.tracker

import android.content.Context
import android.os.Process
import android.os.SystemClock
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * MIUI ubije aplikacijo, ki ob ugasnjenem zaslonu preveč troši procesor, in s tem ustavi sledenje. Tu se
 * zato zabeleži, katere niti so krive. Preveri se le ob dogodkih, ko je telefon tako ali tako buden.
 */
class CpuWatch(context: Context) {
    private val file = File(context.filesDir, AppConfig.CPU_LOG_FILE)
    private var since = 0L
    private var cpuBefore = 0L
    private var threadsBefore = emptyMap<String, Long>()

    fun reset() {
        since = SystemClock.elapsedRealtime()
        cpuBefore = Process.getElapsedCpuTime()
        threadsBefore = threads()
    }

    fun check() {
        val elapsed = SystemClock.elapsedRealtime() - since
        if (since != 0L && elapsed < AppConfig.CPU_LOG_INTERVAL_MS) return
        val share = (Process.getElapsedCpuTime() - cpuBefore).toDouble() / elapsed
        if (since != 0L && share > AppConfig.CPU_LOG_MAX_SHARE) {
            val busiest = threads().mapValues { it.value - (threadsBefore[it.key] ?: 0L) }.entries
                .sortedByDescending { it.value }.take(6).joinToString { "${it.key} ${it.value * 10} ms" }
            if (file.length() > AppConfig.CPU_LOG_MAX_BYTES) file.delete()
            val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            file.appendText("$time ${"%.0f".format(Locale.US, share * 100)} % v ${elapsed / 1000} s: $busiest\n")
        }
        reset()
    }

    /** Porabljeni čas po imenu niti, v stotinkah sekunde. */
    private fun threads(): Map<String, Long> {
        val out = HashMap<String, Long>()
        File("/proc/self/task").listFiles().orEmpty().forEach { task ->
            runCatching {
                val stat = File(task, "stat").readText()
                val fields = stat.substringAfterLast(')').trim().split(' ')
                out.merge(stat.substringAfter('(').substringBeforeLast(')'), fields[11].toLong() + fields[12].toLong(), Long::plus)
            }
        }
        return out
    }
}
