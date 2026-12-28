package com.gpssequence.tracker

import com.gpssequence.tracker.map.Fix
import com.gpssequence.tracker.map.PathNetwork
import kotlin.math.max

/**
 * Presodi, ali telefon miruje: v zadnjih [windowMs] ni bilo zaznanega gibanja, položaj se ni premaknil
 * za več kot [radiusM] (oziroma natančnost meritve) in hitrost ne kaže hoje.
 */
class StillDetector(private val windowMs: Long, private val radiusM: Double, private val movingSpeed: Double) {
    private val fixes = ArrayDeque<Fix>()
    private var lastMotion = 0L

    fun onMotion(now: Long) {
        lastMotion = now
    }

    fun add(fix: Fix) {
        fixes.addLast(fix)
        while (fix.t - fixes.first().t > windowMs) fixes.removeFirst()
    }

    fun isStill(now: Long): Boolean {
        if (now - lastMotion < windowMs) return false
        val recent = fixes.filter { now - it.t <= windowMs }
        if (recent.isEmpty()) return true
        val accurate = recent.filter { it.acc <= ACCURATE_M }
        if (accurate.count { it.speed >= movingSpeed } > MOVING_SHARE * accurate.size) return false
        val span = max(1L, (recent.last().t - recent.first().t) / 3)
        val a = median(recent.filter { it.t <= recent.first().t + span })
        val b = median(recent.filter { it.t >= recent.last().t - span })
        return PathNetwork.distance(a.lat, a.lon, b.lat, b.lon) <= maxOf(radiusM, a.acc.toDouble(), b.acc.toDouble())
    }

    /** Mesto mirovanja ali null, če v zadnjem obdobju ni bilo meritev. */
    fun place(): Fix? = if (fixes.isEmpty()) null else median(fixes)

    fun reset(now: Long) {
        fixes.clear()
        lastMotion = now
    }

    private fun median(f: Collection<Fix>): Fix {
        val m = f.size / 2
        return Fix(f.last().t, f.map { it.lat }.sorted()[m], f.map { it.lon }.sorted()[m], f.map { it.acc }.sorted()[m], 0f)
    }

    private companion object {
        const val ACCURATE_M = 20f
        const val MOVING_SHARE = 0.2
    }
}
