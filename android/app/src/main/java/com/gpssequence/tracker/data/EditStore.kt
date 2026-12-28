package com.gpssequence.tracker.data

import android.content.Context
import com.gpssequence.tracker.AppConfig
import com.gpssequence.tracker.map.PathEdit
import com.gpssequence.tracker.map.PathStyle
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Dnevnika ročnih popravkov poti: posegi s tega telefona in kopija posegov z računalnika.
 * V datotekah in ne v bazi, da surove meritve ostanejo povsem ločene.
 */
class EditStore private constructor(context: Context) {
    companion object {
        @Volatile private var instance: EditStore? = null
        fun getInstance(context: Context): EditStore = instance ?: synchronized(this) {
            instance ?: EditStore(context.applicationContext).also { instance = it }
        }
    }

    private val own = File(context.filesDir, AppConfig.EDITS_OWN_FILE)
    private val desktop = File(context.filesDir, AppConfig.EDITS_DESKTOP_FILE)
    private val prefs = context.getSharedPreferences(AppConfig.PREFS_NAME, Context.MODE_PRIVATE)
    private val ownLines = read(own)
    private var desktopLines = read(desktop)

    private val _revision = MutableStateFlow(0)
    /** Se poveča ob vsaki spremembi popravkov. */
    val revision: StateFlow<Int> = _revision

    private fun read(f: File) = if (f.exists()) f.readLines().filterTo(ArrayList()) { it.isNotBlank() } else ArrayList()

    @Synchronized
    fun all(): List<PathEdit> = (ownLines + desktopLines).mapNotNull { PathEdit.parse(it) }

    @Synchronized
    private fun add(op: JSONObject) {
        op.put("id", UUID.randomUUID().toString()).put("t", System.currentTimeMillis())
        val line = op.toString()
        own.appendText(line + "\n")
        ownLines.add(line)
        _revision.update { it + 1 }
    }

    /** Segment izven poti; vsaka točka je [širina, dolžina]. */
    fun addTrack(line: List<DoubleArray>, style: PathStyle) {
        val points = JSONArray()
        line.forEach { p -> points.put(JSONArray().put(round(p[0])).put(round(p[1]))) }
        add(JSONObject().put("op", "track").put("line", points).put("color", style.color).put("dashed", style.dashed))
    }

    /** Označi, ali iz križišča vodijo še neraziskane poti. */
    fun markVertex(lat: Double, lon: Double, open: Boolean) =
        add(JSONObject().put("op", "vertex").put("lat", round(lat)).put("lon", round(lon)).put("state", if (open) "open" else "done"))

    private fun round(v: Double) = Math.round(v * 1e6) / 1e6

    // --- Izmenjava z računalnikom prek Google Drive ---

    val desktopCount: Int @Synchronized get() = desktopLines.size

    /** Še neposlani posegi in zaporedna številka, do katere bodo s tem poslani. */
    @Synchronized
    fun pending(): Pair<List<String>, Int> {
        val sent = prefs.getInt(AppConfig.KEY_EDITS_SENT, 0).coerceIn(0, ownLines.size)
        return ownLines.subList(sent, ownLines.size).toList() to ownLines.size
    }

    @Synchronized
    fun markSent(upTo: Int) = prefs.edit().putInt(AppConfig.KEY_EDITS_SENT, upTo).apply()

    /** Doda vrstice z računalnika, ki se začnejo pri [from]; ob 0 dnevnik v celoti zamenja. */
    @Synchronized
    fun receive(from: Int, lines: List<String>) {
        if (from > desktopLines.size || lines.isEmpty() && from == desktopLines.size) return
        val next = ArrayList(desktopLines.subList(0, from) + lines)
        if (next == desktopLines) return
        val tmp = File(desktop.path + ".tmp")
        tmp.writeText(next.joinToString("") { it + "\n" })
        if (!tmp.renameTo(desktop)) return
        desktopLines = next
        _revision.update { it + 1 }
    }
}
