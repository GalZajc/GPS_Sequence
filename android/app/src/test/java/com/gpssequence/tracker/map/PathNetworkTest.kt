package com.gpssequence.tracker.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Random
import kotlin.math.abs

class PathNetworkTest {
    private fun PathNetwork.polylines() = graph().let { g ->
        g.edges.map { e -> List(e.x.size) { doubleArrayOf(g.lat(e.y[it]), g.lon(e.x[it])) } }
    }
    private val rnd = Random(1)

    /** Hoja proti vzhodu s hitrostjo 1,4 m/s in šumom; [offset] je stalen prečni zamik v metrih. */
    private fun walk(startMs: Long, seconds: Int, offset: Double) = List(seconds) { i ->
        Fix(startMs + i * 1000L, 46.0 + (offset + rnd.nextGaussian()) / 111_195.0, 14.0 + 1.4 * i / 77_240.0, 4f, 1.4f)
    }

    private fun rest(startMs: Long, seconds: Int) = List(seconds) { i ->
        Fix(startMs + i * 1000L, 46.0 + rnd.nextGaussian() * 1.5 / 111_195.0, 14.0, 4f, 0.05f)
    }

    @Test
    fun repeatedWalkMergesIntoOneLine() {
        val net = PathNetwork()
        net.addFixes(walk(0, 600, -4.0))
        net.addFixes(walk(10_000_000, 600, 4.0))
        val lines = net.polylines()
        assertEquals(1, lines.size)
        val inner = lines[0].drop(3).dropLast(3)
        assertTrue(inner.all { abs((it[0] - 46.0) * 111_195.0) < 2.5 })
    }

    @Test
    fun restingProducesNoPath() {
        val net = PathNetwork()
        net.addFixes(rest(0, 3600))
        assertTrue(net.polylines().isEmpty())
    }

    @Test
    fun positionDriftWithoutSpeedIsIgnored() {
        val drift = walk(0, 600, 0.0).map { Fix(it.t, it.lat, it.lon, it.acc, 0.05f) }
        assertTrue(PathNetwork.movingRuns(drift).isEmpty())
    }

    @Test
    fun movingRunsSkipRest() {
        val f = rest(0, 600) + walk(600_000, 300, 0.0)
        val runs = PathNetwork.movingRuns(f)
        assertEquals(1, runs.size)
        assertTrue(runs[0].first in 540..610 && runs[0].last == f.size - 1)
    }

    /** Hoja od doma [meters] proti vzhodu in nazaj, potem ko je dom že znan. */
    private fun outing(meters: Double, acc: Float): PathNetwork {
        val seconds = (2 * meters / 1.4).toInt()
        val walk = List(seconds) { i ->
            val x = if (i < seconds / 2) 1.4 * i else 1.4 * (seconds - i)
            Fix(20_000_000L + i * 1000L, 46.0 + rnd.nextGaussian() / 111_195.0, 14.0 + x / 77_240.0, acc, 1.4f)
        }
        // Dom leži na vogalu štirih celic mreže, zato mirovanje štirikrat preseže HUB_MIN_FIXES.
        return PathNetwork().apply { addFixes(rest(-60_000_000L, 60_000)); addFixes(walk) }
    }

    @Test
    fun outingIsDrawnFromHome() {
        val net = outing(400.0, 4f)
        val hub = net.hub()!!
        val nearest = net.polylines().flatten().minOf { PathNetwork.distance(it[0], it[1], hub[0], hub[1]) }
        assertTrue("najbliže domu: $nearest m", nearest < 25)
    }

    @Test
    fun shortOutingNeedsGoodAccuracy() {
        assertTrue(outing(180.0, 4f).polylines().isNotEmpty())
        assertTrue(outing(180.0, 8f).polylines().isEmpty())
    }

    @Test
    fun shortInterruptionKeepsPathConnected() {
        val net = PathNetwork()
        net.addFixes(walk(0, 600, 0.0).filter { it.t !in 300_000L..325_000L })
        assertEquals(1, net.polylines().size)
    }

    /** 100 m slabega signala ne prekine poti, sama slaba hoja pa je ne nariše. */
    @Test
    fun poorSignalOnlyBridgesGaps() {
        fun poor(range: LongRange) = walk(0, 600, 0.0).map { Fix(it.t, it.lat, it.lon, if (it.t in range) 20f else 4f, it.speed) }
        assertEquals(1, PathNetwork().apply { addFixes(poor(200_000L..272_000L)) }.polylines().size)
        assertTrue(PathNetwork().apply { addFixes(poor(0L..600_000L)) }.polylines().isEmpty())
    }

    /** Izguba signala med enakomerno hojo se premosti; po spremembi smeri ali predolgi luknji pot ni znana. */
    @Test
    fun lostSignalIsBridgedOnlyWhenSteady() {
        fun pieces(gapS: Int, turn: Boolean): Int {
            val before = walk(0, 200, 0.0)
            val end = before.last()
            val after = List(200) { i ->
                val s = gapS + i
                if (turn) Fix(end.t + s * 1000L, end.lat + 1.4 * gapS / 111_195.0, end.lon - 1.4 * i / 77_240.0, 4f, 1.4f)
                else Fix(end.t + s * 1000L, end.lat, end.lon + 1.4 * s / 77_240.0, 4f, 1.4f)
            }
            return PathNetwork().apply { addFixes(before + after) }.polylines().size
        }
        assertEquals(1, pieces(100, false))
        assertEquals(2, pieces(100, true))
        assertEquals(2, pieces(200, false))
    }

    /** Stezi, ki tečeta 25 m narazen, ostaneta ločeni; sprehoda 8 m narazen sta ista pot. */
    @Test
    fun parallelPathsStaySeparate() {
        fun bow(startMs: Long, width: Double) = walk(startMs, 300, 0.0).mapIndexed { i, p ->
            val side = width * minOf(1.0, minOf(i, 299 - i) / 60.0)
            Fix(p.t, p.lat + side / 111_195.0, p.lon, p.acc, p.speed)
        }
        fun paths(width: Double) = PathNetwork().apply { addFixes(walk(0, 300, 0.0)); addFixes(bow(10_000_000, width)) }.polylines().size
        assertTrue(paths(25.0) >= 2)
        assertEquals(1, paths(8.0))
    }

    @Test
    fun saveAndLoadKeepsNetwork() {
        val net = PathNetwork().apply { addFixes(walk(0, 600, 0.0)); lastId = 42 }
        val file = File.createTempFile("paths", ".bin")
        net.save(file)
        val copy = PathNetwork.load(file)!!
        file.delete()
        assertEquals(42L, copy.lastId)
        assertEquals(net.polylines().map { it.size }, copy.polylines().map { it.size })
    }
}
