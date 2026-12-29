package com.gpssequence.tracker.map

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Videz poti; imena barv so ista kot v desktop/path_edits.py. */
data class PathStyle(val color: String = "blue", val dashed: Boolean = false)

/** Mreža vozlišč in poti med njimi, v metrih glede na izhodišče. Na njej delujejo ročni popravki. */
class PathGraph(val lat0: Double, val lon0: Double) {
    private val kx = M_PER_DEG * cos(Math.toRadians(lat0))

    class Edge(var u: Int, var v: Int, var x: DoubleArray, var y: DoubleArray) {
        var style = PathStyle()
        /** Kolikokrat prehojena; pri dvojnih črtah ostane bolj uhojena. */
        var weight = 1.0
        /** Običajna hitrost v m/s ali NaN, če ni znana. */
        var speed = Double.NaN

        private var lengths: DoubleArray? = null
        val cum: DoubleArray
            get() = lengths ?: DoubleArray(x.size).also { c ->
                for (i in 1 until c.size) c[i] = c[i - 1] + hypot(x[i] - x[i - 1], y[i] - y[i - 1])
                lengths = c
            }
        val length get() = cum.last()

        fun set(nx: DoubleArray, ny: DoubleArray) { x = nx; y = ny; lengths = null }

        fun copyStyle(from: Edge) = apply { style = from.style; weight = from.weight; speed = from.speed }

        fun at(s: Double): Pair<Double, Double> {
            val c = cum
            var i = 0
            while (i < c.size - 2 && c[i + 1] < s) i++
            val f = ((s - c[i]) / max(c[i + 1] - c[i], 1e-12)).coerceIn(0.0, 1.0)
            return x[i] + f * (x[i + 1] - x[i]) to y[i] + f * (y[i + 1] - y[i])
        }

        fun cut(s0: Double, s1: Double): Pair<DoubleArray, DoubleArray> {
            val c = cum
            val inner = c.indices.filter { c[it] > s0 + 1e-6 && c[it] < s1 - 1e-6 }
            val a = at(s0)
            val b = at(s1)
            return DoubleArray(inner.size + 2) { if (it == 0) a.first else if (it > inner.size) b.first else x[inner[it - 1]] } to
                    DoubleArray(inner.size + 2) { if (it == 0) a.second else if (it > inner.size) b.second else y[inner[it - 1]] }
        }

        fun reverse() {
            val t = u; u = v; v = t
            set(x.reversedArray(), y.reversedArray())
        }

        /** Ali se očrtana pravokotnika, razširjena za [margin], prekrivata. */
        fun near(x0: Double, y0: Double, x1: Double, y1: Double, margin: Double): Boolean {
            var ax = x[0]; var bx = ax; var ay = y[0]; var by = ay
            for (i in 1 until x.size) {
                if (x[i] < ax) ax = x[i] else if (x[i] > bx) bx = x[i]
                if (y[i] < ay) ay = y[i] else if (y[i] > by) by = y[i]
            }
            return ax <= x1 + margin && bx >= x0 - margin && ay <= y1 + margin && by >= y0 - margin
        }
    }

    /** Najbližje mesto na poti: razdalja, dolžina od začetka in smer. */
    class Hit(val d: Double, val s: Double, val dx: Double, val dy: Double)

    val pos = LinkedHashMap<Int, DoubleArray>()
    val edges = ArrayList<Edge>()
    val open = LinkedHashSet<Int>()
    /** Navadna vozlišča z dvema povezavama, ki jih je postavil uporabnik ali ločijo dve ročni barvi. */
    val kept = HashSet<Int>()
    val home = HashSet<Int>()
    private var nextId = 0

    fun addVertex(x: Double, y: Double): Int { pos[nextId] = doubleArrayOf(x, y); return nextId++ }
    fun toX(lon: Double) = (lon - lon0) * kx
    fun toY(lat: Double) = (lat - lat0) * M_PER_DEG
    fun lat(y: Double) = lat0 + y / M_PER_DEG
    fun lon(x: Double) = lon0 + x / kx

    fun incident(): Map<Int, MutableList<Edge>> {
        val at = HashMap<Int, MutableList<Edge>>()
        for (e in edges) {
            at.getOrPut(e.u) { ArrayList(4) }.add(e)
            at.getOrPut(e.v) { ArrayList(4) }.add(e)
        }
        return at
    }

    fun degrees(): Map<Int, Int> = incident().mapValues { it.value.size }

    /** Povezavi, ki se stikata v vozlišču [i], združi v eno s slogom [style] in vozlišče odstrani. */
    fun join(i: Int, a: Edge, b: Edge, style: PathStyle): Edge {
        if (a.v != i) a.reverse()
        if (b.u != i) b.reverse()
        val la = a.length
        val f = la / max(la + b.length, 1e-9)
        val joined = Edge(a.u, b.v, a.x + b.x.drop(1), a.y + b.y.drop(1)).copyStyle(a)
        joined.style = style
        joined.weight = f * a.weight + (1 - f) * b.weight
        joined.speed = if (a.speed.isNaN()) b.speed else if (b.speed.isNaN()) a.speed else f * a.speed + (1 - f) * b.speed
        edges[edges.indexOfFirst { it === a }] = joined
        edges.removeAt(edges.indexOfFirst { it === b })
        pos.remove(i)
        return joined
    }

    /** Odstrani osamljena vozlišča in združi poti, med katerima križišča ni več. */
    fun simplify() {
        val at = incident()
        for (i in pos.keys.toList()) {
            if (i in open) continue
            val inc = at[i]
            if (inc.isNullOrEmpty()) {
                if (i !in home) pos.remove(i)
                continue
            }
            if (inc.size != 2 || inc[0] === inc[1] || i in home || i in kept) continue
            val (a, b) = inc
            if (a.style != b.style) continue
            val joined = join(i, a, b, a.style)
            for ((node, old) in listOf(a.u to a, b.v to b)) {
                val list = at.getValue(node)
                list[list.indexOfFirst { it === old }] = joined
            }
        }
    }

    /** Meja ročno določenih barv je vidno vozlišče; samodejna siva cesta ga ne naredi. */
    fun keepBorders() {
        for ((i, inc) in incident()) {
            if (inc.size != 2 || inc[0] === inc[1] || inc[0].style == inc[1].style) continue
            if (inc.none { it.style.color == "gray" }) kept.add(i)
        }
    }

    /**
     * Počisti šum izračunane mreže: kratke slepe odcepe, dvojne črte iste poti in več križišč tik drugo
     * ob drugem. Meje so enake kot v desktop/path_network.py.
     */
    fun clean(minSpur: Double) {
        simplify()
        do {
            val changed = removeSpurs(minSpur) || removeSliver() || mergeClose()
            if (changed) simplify()
        } while (changed)
    }

    private fun removeSpurs(minSpur: Double): Boolean {
        val deg = degrees()
        fun spur(e: Edge, end: Int, other: Int): Boolean {
            if (deg.getValue(end) != 1 || deg.getValue(other) <= 2 || end in home) return false
            val p = pos.getValue(end)
            val byHome = home.any { val h = pos.getValue(it); hypot(p[0] - h[0], p[1] - h[1]) <= PathNetwork.HUB_RADIUS_M }
            return e.length < if (byHome) HUB_SPUR_M else minSpur
        }
        return edges.removeAll { spur(it, it.u, it.v) || spur(it, it.v, it.u) }
    }

    private fun removeSliver(): Boolean {
        edges.firstOrNull { it.u == it.v && isSliver(it, null) }?.let { return edges.remove(it) }
        for (same in edges.groupBy { min(it.u, it.v) to max(it.u, it.v) }.values) {
            for (i in same.indices) for (j in 0 until i) {
                if (same[i].u == same[i].v || !isSliver(same[i], same[j])) continue
                return edges.remove(if (same[i].weight < same[j].weight) same[i] else same[j])
            }
        }
        return false
    }

    private fun isSliver(a: Edge, b: Edge?): Boolean {
        val perimeter = a.length + (b?.length ?: 0.0)
        if (perimeter < SLIVER_SHORT_M) return true
        if (perimeter >= SLIVER_LONG_M) return false
        val back = b?.let { if (it.v == a.v) it.x.reversedArray() to it.y.reversedArray() else it.x to it.y }
        val x = a.x + (back?.first ?: DoubleArray(0))
        val y = a.y + (back?.second ?: DoubleArray(0))
        val area = abs(x.indices.sumOf { val k = (it + 1) % x.size; x[it] * y[k] - x[k] * y[it] }) / 2
        return area / (perimeter / 2) < SLIVER_WIDTH_M
    }

    private fun mergeClose(): Boolean {
        val deg = degrees()
        fun junction(i: Int) = deg.getValue(i) > 2 || i in home
        val e = edges.filter { it.u != it.v && it.length <= MERGE_JUNCTIONS_M && junction(it.u) && junction(it.v) }
            .minByOrNull { it.length } ?: return false
        val keep = if (e.v in home) e.v else e.u
        val drop = if (keep == e.u) e.v else e.u
        val a = pos.getValue(keep)
        val b = pos.getValue(drop)
        if (keep !in home) pos[keep] = doubleArrayOf((a[0] + b[0]) / 2, (a[1] + b[1]) / 2)
        edges.remove(e)
        for (o in edges) {
            val touchesU = o.u == keep || o.u == drop
            val touchesV = o.v == keep || o.v == drop
            if (touchesU) o.u = keep
            if (touchesV) o.v = keep
            if (touchesU || touchesV) stretch(o)
        }
        pos.remove(drop)
        return true
    }

    /** Konca črte premakne na vozlišči, okolico pa mehko prilagodi. */
    fun stretch(e: Edge, blend: Double = MERGE_JUNCTIONS_M) {
        val c = e.cum
        val a = pos.getValue(e.u)
        val b = pos.getValue(e.v)
        val total = c.last()
        val reach = min(blend, max(total / 2, 1e-6))
        val n = c.size - 1
        val fa = DoubleArray(n + 1) { max(0.0, 1 - c[it] / reach) }
        val fb = DoubleArray(n + 1) { max(0.0, 1 - (total - c[it]) / reach) }
        val x = DoubleArray(n + 1) { e.x[it] + fa[it] * (a[0] - e.x[0]) + fb[it] * (b[0] - e.x[n]) }
        val y = DoubleArray(n + 1) { e.y[it] + fa[it] * (a[1] - e.y[0]) + fb[it] * (b[1] - e.y[n]) }
        x[0] = a[0]; y[0] = a[1]; x[n] = b[0]; y[n] = b[1]
        e.set(x, y)
    }

    companion object {
        const val M_PER_DEG = 111_194.93
        /** Do te dolžine se odstrani slepa pot, ki se konča ob domu: GPS je bil ob odhodu zamaknjen. */
        const val HUB_SPUR_M = 110.0
        const val SLIVER_SHORT_M = 70.0
        const val SLIVER_LONG_M = 380.0
        const val SLIVER_WIDTH_M = 12.0
        const val MERGE_JUNCTIONS_M = 18.0

        fun project(px: Double, py: Double, x: DoubleArray, y: DoubleArray): Hit {
            var best = Double.MAX_VALUE
            var s = 0.0; var bs = 0.0; var bx = 1.0; var by = 0.0
            for (i in 1 until x.size) {
                val vx = x[i] - x[i - 1]
                val vy = y[i] - y[i - 1]
                val l = max(hypot(vx, vy), 1e-6)
                val f = (((px - x[i - 1]) * vx + (py - y[i - 1]) * vy) / (l * l)).coerceIn(0.0, 1.0)
                val d = hypot(px - x[i - 1] - f * vx, py - y[i - 1] - f * vy)
                if (d < best) { best = d; bs = s + f * l; bx = vx / l; by = vy / l }
                s += l
            }
            return Hit(best, bs, bx, by)
        }

        /** Enakomerno vzorčena črta: x, y in smer v vsakem vzorcu. */
        class Samples(val x: DoubleArray, val y: DoubleArray, val dx: DoubleArray, val dy: DoubleArray, val total: Double) {
            val size get() = x.size
        }

        fun sample(line: Edge, step: Double): Samples {
            val total = line.length
            val n = if (total < 1e-6) 1 else max(ceil(total / step).toInt(), 1) + 1
            val p = List(n) { line.at(if (n == 1) 0.0 else total * it / (n - 1)) }
            val dx = DoubleArray(n)
            val dy = DoubleArray(n)
            for (i in 0 until n) {
                val a = p[max(i - 1, 0)]
                val b = p[min(i + 1, n - 1)]
                val l = max(hypot(b.first - a.first, b.second - a.second), 1e-9)
                dx[i] = (b.first - a.first) / l
                dy[i] = (b.second - a.second) / l
            }
            return Samples(DoubleArray(n) { p[it].first }, DoubleArray(n) { p[it].second }, dx, dy, total)
        }
    }
}
