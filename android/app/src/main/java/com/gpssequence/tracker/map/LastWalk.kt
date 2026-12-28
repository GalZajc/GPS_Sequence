package com.gpssequence.tracker.map

import com.gpssequence.tracker.map.PathNetwork.Companion.HUB_MIN_EXCURSION_M
import com.gpssequence.tracker.map.PathNetwork.Companion.HUB_RADIUS_M
import com.gpssequence.tracker.map.PathNetwork.Companion.JUMP_M
import com.gpssequence.tracker.map.PathNetwork.Companion.distance
import com.gpssequence.tracker.map.PathNetwork.Companion.movingRuns
import kotlin.math.abs

object LastWalk {
    /**
     * Pot, odkar je bil telefon nazadnje doma; če je spet doma, zadnji izhod od doma. [fixes] naj
     * vsebuje le najdaljše dovoljeno obdobje, [home] je [lat, lon] ali null, če dom še ni znan.
     * Postanki se ne rišejo, čez luknjo v meritvah, daljšo od JUMP_M, se črta prekine.
     */
    fun find(fixes: List<Fix>, home: DoubleArray?, smoothS: Double): List<List<Fix>> {
        var runs = movingRuns(fixes)
        if (home != null) {
            val fromHome = { i: Int -> distance(fixes[i].lat, fixes[i].lon, home[0], home[1]) }
            val away = runs.asReversed().firstNotNullOfOrNull { run ->
                run.lastOrNull { fromHome(it) >= HUB_MIN_EXCURSION_M }
            } ?: return emptyList()
            var start = away
            while (start > 0 && fromHome(start) > HUB_RADIUS_M) start--
            var end = away
            while (end < fixes.size - 1 && fromHome(end) > HUB_RADIUS_M) end++
            runs = runs.map { maxOf(it.first, start)..minOf(it.last, end) }.filter { it.last > it.first }
        }

        val segments = ArrayList<MutableList<Fix>>()
        for (run in runs) {
            val first = fixes[run.first]
            val previous = segments.lastOrNull()?.last()
            if (previous == null || distance(previous.lat, previous.lon, first.lat, first.lon) > JUMP_M) {
                segments.add(ArrayList())
            }
            segments.last().addAll(fixes.subList(run.first, run.last + 1))
        }
        return segments.map { smooth(it, smoothS) }
    }

    /** Trikotno uteženo povprečje v oknu +-[windowS]; proti koncema se okno oži, zato konca ostaneta točna. */
    fun smooth(f: List<Fix>, windowS: Double): List<Fix> = f.indices.map { i ->
        var lat = f[i].lat
        var lon = f[i].lon
        var sum = 1.0
        var k = 1
        while (i - k >= 0 && i + k < f.size) {
            val dt = maxOf(abs(f[i].t - f[i - k].t), abs(f[i + k].t - f[i].t)) / 1000.0
            if (dt >= windowS) break
            val w = 1 - dt / windowS
            lat += w * (f[i - k].lat + f[i + k].lat)
            lon += w * (f[i - k].lon + f[i + k].lon)
            sum += 2 * w
            k++
        }
        Fix(f[i].t, lat / sum, lon / sum, f[i].acc, f[i].speed)
    }
}
