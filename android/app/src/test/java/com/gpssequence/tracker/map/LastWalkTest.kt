package com.gpssequence.tracker.map

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import java.util.Random

class LastWalkTest {
    private val home = doubleArrayOf(46.0, 14.0)
    private val rnd = Random(2)

    /** Gibanje vzdolž vzporednika od [fromM] do [toM] metrov od doma; pri enaki vrednosti mirovanje. */
    private fun move(start: Long, seconds: Int, fromM: Double, toM: Double) = List(seconds) { i ->
        Fix(
            start + i * 1000L, 46.0 + rnd.nextGaussian() * 1.5 / 111_195.0,
            14.0 + (fromM + (toM - fromM) * i / seconds) / 77_240.0, 4f, (abs(toM - fromM) / seconds).toFloat()
        )
    }

    private fun outing(start: Long) =
        move(start, 300, 0.0, 420.0) + move(start + 300_000, 1800, 420.0, 420.0) + move(start + 2_100_000, 300, 420.0, 840.0)

    @Test
    fun startsAtLastHomeVisitAndSurvivesLongStop() {
        val earlier = move(0, 300, 420.0, 0.0) + move(300_000, 600, 0.0, 0.0)
        val walk = LastWalk.find(earlier + outing(900_000), home, 6.0)
        assertEquals(1, walk.size)
        assertTrue(walk[0].first().t >= 900_000)
        assertTrue(walk[0].last().t >= 900_000 + 2_390_000)
    }

    @Test
    fun atHomeShowsLastOuting() {
        val back = move(3_300_000, 600, 840.0, 0.0) + move(3_900_000, 3600, 0.0, 0.0)
        val walk = LastWalk.find(outing(900_000) + back, home, 6.0)
        assertTrue(walk.isNotEmpty())
        assertTrue(walk.last().last().t < 3_900_000)
    }

    @Test
    fun smoothingReducesNoise() {
        val raw = outing(0)
        val noise = { f: List<Fix> -> f.map { abs(it.lat - 46.0) }.average() }
        assertTrue(noise(LastWalk.find(raw, home, 6.0).flatten()) < 0.7 * noise(raw))
    }

    @Test
    fun nothingWhenOnlyAtHome() {
        assertTrue(LastWalk.find(move(0, 3600, 0.0, 0.0), home, 6.0).isEmpty())
    }
}
