package com.gpssequence.tracker.map

import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max

/** Že znane poti kot gosto posejane točke v mreži celic, za hitro iskanje razdalje. */
class KnownPaths(private val g: PathGraph) {
    private companion object {
        const val CELL_M = 25.0
        const val STEP_M = 4.0
        const val ALWAYS = Long.MIN_VALUE
    }

    private class Sample(val x: Double, val y: Double, val t: Long)

    private val cells = HashMap<Long, ArrayList<Sample>>()
    private var last: Sample? = null

    init {
        for (e in g.edges) {
            val n = max(ceil(e.length / STEP_M).toInt(), 1)
            for (i in 0..n) e.at(e.length * i / n).let { (x, y) -> add(Sample(x, y, ALWAYS)) }
        }
    }

    fun x(f: Fix) = g.toX(f.lon)
    fun y(f: Fix) = g.toY(f.lat)

    private fun key(cx: Int, cy: Int) = (cx.toLong() shl 32) xor (cy.toLong() and 0xffffffffL)
    private fun cell(v: Double) = floor(v / CELL_M).toInt()
    private fun add(s: Sample) { cells.getOrPut(key(cell(s.x), cell(s.y))) { ArrayList(4) }.add(s) }

    /** Doda del trenutne hoje, ki še ni v izračunani mreži. */
    fun add(f: Fix) {
        val s = Sample(x(f), y(f), f.t)
        last?.let { if (hypot(it.x - s.x, it.y - s.y) < STEP_M) return }
        last = s
        add(s)
    }

    /** Razdalja do poti, znane pred časom [before]; nad 25 m vrne neskončno. */
    fun distance(x: Double, y: Double, before: Long): Double {
        var best = Double.POSITIVE_INFINITY
        for (cx in cell(x) - 1..cell(x) + 1) for (cy in cell(y) - 1..cell(y) + 1) {
            for (s in cells[key(cx, cy)] ?: continue) {
                if (s.t < before) best = minOf(best, hypot(s.x - x, s.y - y))
            }
        }
        return if (best <= CELL_M) best else Double.POSITIVE_INFINITY
    }
}

/**
 * Med hojo spremlja dvoje: kdaj se segment izven poti konča na že znani poti in kdaj si šel skozi
 * neraziskano križišče po novi poti. Dobiva meritve po vrsti; brez Androida, zato ga je mogoče preizkusiti.
 */
class WalkWatcher(
    private val known: KnownPaths,
    openVertices: List<DoubleArray>,
    /** Začetek segmenta izven poti ali null, če se ne snema. */
    private val segmentStart: Long?
) {
    companion object {
        const val MAX_ACCURACY_M = 12f
        /** Segment se lahko samodejno konča šele, ko si se od znanih poti res oddaljil. */
        const val AWAY_M = 24.0
        const val ON_PATH_M = 12.0
        /** Toliko je treba prehoditi po znani poti, da samo prečkanje segmenta ne konča. */
        const val ARRIVAL_RUN_M = 30.0
        const val VERTEX_PASS_M = 20.0
        const val VERTEX_EXIT_M = 50.0
        const val BRANCH_FROM_M = 20.0
        const val BRANCH_TO_M = 45.0
        const val BRANCH_FIXES = 4
        const val MIN_PART_M = 20.0
        const val ATTACH_M = 5.0
        const val LINE_STEP_M = 4.0

        /**
         * Deli segmenta, ki niso na znanih poteh, podaljšani do priključka. Če je bil ves na znani poti,
         * vrne celega: uporabnik je tedaj želel pobarvati obstoječo pot.
         */
        fun offPathParts(fixes: List<Fix>, known: KnownPaths, segmentStart: Long, smoothS: Double): List<List<Fix>> {
            val f = thin(LastWalk.smooth(fixes.filter { it.acc <= MAX_ACCURACY_M }, smoothS), known)
            if (f.size < 2) return emptyList()
            val d = DoubleArray(f.size) { known.distance(known.x(f[it]), known.y(f[it]), segmentStart) }
            val parts = ArrayList<IntRange>()
            var i = 0
            while (i < f.size) {
                if (d[i] <= ON_PATH_M) { i++; continue }
                var end = i
                while (end + 1 < f.size && d[end + 1] > ON_PATH_M) end++
                var a = i
                var b = end
                while (a > 0 && d[a] > ATTACH_M && d[a - 1] < d[a]) a--
                while (b < f.size - 1 && d[b] > ATTACH_M && d[b + 1] < d[b]) b++
                if (length(f.subList(i, end + 1), known) >= MIN_PART_M) parts.add(a..b)
                i = end + 1
            }
            return if (parts.isEmpty()) listOf(f) else parts.map { f.subList(it.first, it.last + 1) }
        }

        fun length(f: List<Fix>, known: KnownPaths) =
            f.zipWithNext().sumOf { (a, b) -> hypot(known.x(a) - known.x(b), known.y(a) - known.y(b)) }

        private fun thin(f: List<Fix>, known: KnownPaths): List<Fix> {
            val out = ArrayList<Fix>()
            for (p in f) {
                val q = out.lastOrNull()
                if (q == null || hypot(known.x(p) - known.x(q), known.y(p) - known.y(q)) >= LINE_STEP_M) out.add(p)
            }
            if (f.isNotEmpty() && out.last() !== f.last()) out.add(f.last())
            return out
        }
    }

    sealed class Event(val t: Long) {
        /** Znana pot je bila dosežena ob času [t]. */
        class SegmentEnd(t: Long) : Event(t)
        class NewBranch(t: Long, val lat: Double, val lon: Double) : Event(t)
    }

    private inner class Vertex(val place: DoubleArray) {
        val x = known.x(Fix(0, place[0], place[1], 0f, 0f))
        val y = known.y(Fix(0, place[0], place[1], 0f, 0f))
        var armed = false
        var entered: Long? = null
        var closest = Double.MAX_VALUE
        var newFixes = 0
    }

    private val vertices = openVertices.map { Vertex(it) }
    private var away = false
    private var arrivedAt: Long? = null
    private var arrivalRun = 0.0
    private var ended = false
    private var previous: Fix? = null
    var lastT = Long.MIN_VALUE
        private set

    fun add(f: Fix): List<Event> {
        if (f.t <= lastT) return emptyList()
        lastT = f.t
        if (f.acc > MAX_ACCURACY_M) return emptyList()
        val events = ArrayList<Event>()
        if (segmentStart != null && !ended && f.t >= segmentStart) checkArrival(f, segmentStart)?.let(events::add)
        for (v in vertices) checkVertex(v, f)?.let(events::add)
        known.add(f)
        previous = f
        return events
    }

    private fun checkArrival(f: Fix, start: Long): Event? {
        val d = known.distance(known.x(f), known.y(f), start)
        if (d > AWAY_M) away = true
        if (!away || d > ON_PATH_M) {
            arrivedAt = null
            arrivalRun = 0.0
            return null
        }
        if (arrivedAt == null) arrivedAt = f.t
        else previous?.let { arrivalRun += hypot(known.x(f) - known.x(it), known.y(f) - known.y(it)) }
        if (arrivalRun < ARRIVAL_RUN_M) return null
        ended = true
        return Event.SegmentEnd(arrivedAt!!)
    }

    private fun checkVertex(v: Vertex, f: Fix): Event? {
        val x = known.x(f)
        val y = known.y(f)
        val d = hypot(x - v.x, y - v.y)
        if (d <= VERTEX_EXIT_M) {
            // Dokler se od križišča nisi enkrat oddaljil, si morda še vedno na mestu, kjer si ga označil.
            if (!v.armed) return null
            val entered = v.entered ?: f.t.also { v.entered = it }
            v.closest = minOf(v.closest, d)
            if (d in BRANCH_FROM_M..BRANCH_TO_M && known.distance(x, y, entered) > ON_PATH_M) v.newFixes++
            return null
        }
        val passed = v.closest <= VERTEX_PASS_M && v.newFixes >= BRANCH_FIXES
        v.armed = true
        v.entered = null
        v.closest = Double.MAX_VALUE
        v.newFixes = 0
        return if (passed) Event.NewBranch(f.t, v.place[0], v.place[1]) else null
    }
}
