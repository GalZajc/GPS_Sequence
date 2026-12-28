package com.gpssequence.tracker.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.hypot

/** Koordinate v metrih; znana pot teče po osi x od 0 do 400, hodi se 1,5 m/s. */
class WalkWatcherTest {
    private val g = PathGraph(46.0, 14.0)
    private var t = 0L

    init {
        val a = g.addVertex(0.0, 0.0)
        val b = g.addVertex(400.0, 0.0)
        g.edges.add(PathGraph.Edge(a, b, doubleArrayOf(0.0, 400.0), doubleArrayOf(0.0, 0.0)))
    }

    private fun fix(x: Double, y: Double) = Fix(t, g.lat(y), g.lon(x), 4f, 1.5f).also { t += 1000 }

    private fun walk(vararg p: Pair<Int, Int>) = p.toList().zipWithNext().flatMap { (a, b) ->
        val n = (hypot((b.first - a.first).toDouble(), (b.second - a.second).toDouble()) / 1.5).toInt()
        (0 until n).map { fix(a.first + (b.first - a.first) * it / n.toDouble(), a.second + (b.second - a.second) * it / n.toDouble()) }
    }

    private fun ends(f: List<Fix>) = WalkWatcher(KnownPaths(g), emptyList(), f[0].t).let { w -> f.flatMap(w::add) }
    private fun y(f: List<Fix>, t: Long) = g.toY(f.first { it.t == t }.lat)

    @Test fun segmentEndsWhereKnownPathIsReached() {
        val f = walk(100 to 0, 100 to 80, 200 to 80, 200 to 0, 300 to 0)
        val e = ends(f)
        assertEquals(1, e.size)
        assertEquals(12.0, y(f, e[0].t), 2.0)
    }

    @Test fun crossingAndStartDoNotEndSegment() {
        assertTrue(ends(walk(100 to 0, 100 to 80, 200 to 80, 200 to -80, 300 to -80)).isEmpty())
        assertTrue(ends(walk(100 to 0, 200 to 0, 200 to 60)).isEmpty())
    }

    @Test fun ownLoopDoesNotEndSegment() {
        assertTrue(ends(walk(100 to 0, 100 to 100, 160 to 100, 160 to 160, 100 to 160, 100 to 100, 40 to 100)).isEmpty())
    }

    @Test fun pathWalkedEarlierTodayEndsSegment() {
        val earlier = walk(400 to 0, 400 to 200, 100 to 200)
        val segment = walk(100 to 200, 100 to 100, 300 to 100, 300 to 200, 200 to 200)
        val w = WalkWatcher(KnownPaths(g), emptyList(), segment[0].t)
        earlier.forEach { assertTrue(w.add(it).isEmpty()) }
        val e = segment.flatMap(w::add)
        assertEquals(1, e.size)
        assertEquals(188.0, y(segment, e[0].t), 3.0)
    }

    private fun branches(f: List<Fix>) =
        WalkWatcher(KnownPaths(g), listOf(doubleArrayOf(g.lat(0.0), g.lon(200.0))), null).let { w -> f.flatMap(w::add) }

    @Test fun openVertexAsksOnlyAfterNewBranch() {
        assertTrue("po znani poti", branches(walk(0 to 0, 400 to 0)).isEmpty())
        assertEquals("nova pot", 1, branches(walk(0 to 0, 200 to 0, 200 to 100)).size)
        assertEquals("vrnitev po novi poti", 1, branches(walk(200 to 0, 200 to -100, 0 to -100, 0 to 0, 200 to 0, 200 to 90)).size)
        assertTrue("mimo", branches(walk(120 to 200, 230 to 25, 350 to 200)).isEmpty())
        assertTrue("označeno med hojo", branches(walk(200 to 0, 200 to 100)).isEmpty())
    }

    @Test fun samePathBackIsNotNew() {
        // Prvič po novi poti vpraša, ob vrnitvi po isti poti ne več.
        assertEquals(1, branches(walk(0 to 0, 200 to 0, 200 to 150, 200 to 0, 0 to 0)).size)
    }

    @Test fun onlyUnknownPartIsSaved() {
        val f = walk(50 to 0, 100 to 0, 100 to 80, 200 to 80, 200 to 0, 300 to 0)
        val part = WalkWatcher.offPathParts(f, KnownPaths(g), f[0].t, 6.0).single()
        assertEquals(260.0, WalkWatcher.length(part, KnownPaths(g)), 20.0)
        assertTrue(g.toY(part.first().lat) < 7 && g.toY(part.last().lat) < 7)
    }

    @Test fun segmentOnKnownPathIsKeptWhole() {
        val f = walk(50 to 0, 150 to 0)
        assertEquals(100.0, WalkWatcher.length(WalkWatcher.offPathParts(f, KnownPaths(g), f[0].t, 6.0).single(), KnownPaths(g)), 5.0)
    }
}
