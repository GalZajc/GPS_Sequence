package com.gpssequence.tracker

import android.content.Context
import com.gpssequence.tracker.data.EditStore
import com.gpssequence.tracker.data.GpsDatabaseHelper
import com.gpssequence.tracker.data.GpsPoint
import com.gpssequence.tracker.map.Fix
import com.gpssequence.tracker.map.KnownPaths
import com.gpssequence.tracker.map.LastWalk
import com.gpssequence.tracker.map.PathEdits
import com.gpssequence.tracker.map.PathGraph
import com.gpssequence.tracker.map.PathNetwork
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.io.File

fun GpsPoint.toFix() = Fix(timestamp, latitude, longitude, accuracy, speed)

/** Shranjena mreža poti; dopolnjuje se z novimi sprehodi, ročni popravki pa se uporabijo ob vsakem branju. */
class PathStore(context: Context) {
    private companion object {
        /** Izračun teče največ enkrat naenkrat, čeprav ga lahko sprožita zemljevid in sledenje. */
        val lock = Mutex()
    }

    /** Znane poti in dosedanja hoja, ki v mreži še ni upoštevana. */
    class Surroundings(val known: KnownPaths, val open: List<DoubleArray>, val recent: List<Fix>)

    private val file = File(context.filesDir, AppConfig.PATH_NETWORK_FILE)
    private val assets = context.assets
    private val db = GpsDatabaseHelper.getInstance(context)
    private val edits = EditStore.getInstance(context)

    fun load(): PathNetwork? = PathNetwork.load(file)

    /** Doda sprehode, končane pred [beforeMs], in vrne mrežo ter ali se je spremenila. */
    suspend fun update(beforeMs: Long, onProgress: suspend (Int) -> Unit = {}): Pair<PathNetwork, Boolean> = lock.withLock {
        var network = load() ?: PathNetwork()
        val lastDbId = db.getLastPoint()?.id ?: 0L
        var changed = false
        while (true) {
            currentCoroutineContext().ensureActive()
            val points = db.getPointsAfterId(network.lastId, beforeMs, AppConfig.PATH_CHUNK_POINTS)
            if (points.isEmpty()) break
            network.addFixes(points.map { it.toFix() })
            network.lastId = points.last().id
            changed = true
            if (points.size < AppConfig.PATH_CHUNK_POINTS) break
            network.save(file)
            onProgress((100 * network.lastId / lastDbId).toInt())
        }
        // Ko je dom prvič znan ali se preseliš, se sprehodi preračunajo, da v mreži ne ostane šum iz stavbe.
        if (changed && network.homeMoved()) {
            val end = network.lastId
            network = network.restarted()
            while (network.lastId < end) {
                currentCoroutineContext().ensureActive()
                val points = db.getPointsAfterId(network.lastId, beforeMs, AppConfig.PATH_CHUNK_POINTS)
                if (points.isEmpty()) break
                network.addFixes(points.map { it.toFix() })
                network.lastId = points.last().id
                onProgress((100 * network.lastId / lastDbId).toInt())
            }
        }
        if (changed) network.save(file)
        network to changed
    }

    fun graph(network: PathNetwork, roads: List<Pair<DoubleArray, DoubleArray>> = emptyList()): PathGraph =
        network.graph().also { PathEdits.apply(it, edits.all(), roads) }

    /** Ceste samo za avtomobile (OpenStreetMap); pripravi jih desktop/prenesi_ceste.py. */
    fun roads(): List<Pair<DoubleArray, DoubleArray>> {
        val list = JSONObject(assets.open(AppConfig.ROADS_ASSET).bufferedReader().use { it.readText() }).getJSONArray("roads")
        return List(list.length()) { i ->
            val r = list.getJSONArray(i)
            DoubleArray(r.length()) { r.getJSONArray(it).getDouble(0) } to DoubleArray(r.length()) { r.getJSONArray(it).getDouble(1) }
        }
    }

    suspend fun surroundings(): Surroundings {
        val recent = db.getRecentPoints(0, System.currentTimeMillis() - AppConfig.WALK_LOOKBACK_H * 3_600_000L).map { it.toFix() }
        val walk = LastWalk.find(recent.filter { it.acc <= AppConfig.WALK_MAX_ACCURACY_M }, load()?.hub(), AppConfig.WALK_SMOOTH_S)
        val start = walk.firstOrNull()?.firstOrNull()?.t ?: Long.MAX_VALUE
        val g = graph(update(start).first)
        val open = g.open.map { g.pos.getValue(it) }.map { doubleArrayOf(g.lat(it[1]), g.lon(it[0])) }
        return Surroundings(KnownPaths(g), open, recent.filter { it.t >= start })
    }
}
