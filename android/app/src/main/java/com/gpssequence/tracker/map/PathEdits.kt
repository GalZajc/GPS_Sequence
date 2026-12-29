package com.gpssequence.tracker.map

import com.gpssequence.tracker.map.PathGraph.Edge
import org.json.JSONException
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Ročni popravek poti; oblika in pomen polj sta opisana v desktop/path_edits.py. */
class PathEdit(
    val id: String, val t: Long, val op: String,
    val lat: DoubleArray = DoubleArray(0), val lon: DoubleArray = DoubleArray(0),
    val ends: List<String> = listOf("", ""), val style: PathStyle = PathStyle(),
    val state: String = "", val target: String = ""
) {
    companion object {
        /** Prebere vrstico dnevnika; neveljavne (npr. prekinjen zapis) preskoči. */
        fun parse(json: String): PathEdit? = try {
            val o = JSONObject(json)
            val line = o.optJSONArray("line")
            fun coordinate(k: Int, single: String) = when {
                line != null -> DoubleArray(line.length()) { line.getJSONArray(it).getDouble(k) }
                o.has(single) -> doubleArrayOf(o.getDouble(single))
                else -> DoubleArray(0)
            }
            val ends = o.optJSONArray("ends")
            PathEdit(
                o.getString("id"), o.getLong("t"), o.getString("op"), coordinate(0, "lat"), coordinate(1, "lon"),
                if (ends == null) listOf("", "") else listOf(ends.getString(0), ends.getString(1)),
                PathStyle(o.optString("color", "blue"), o.optBoolean("dashed")),
                o.optString("state"), o.optString("target")
            ).takeIf { it.op == "undo" || it.lat.size >= if (it.op == "vertex") 1 else 2 }
        } catch (e: JSONException) {
            null
        }
    }
}

/**
 * Uporabi popravke na izračunani mreži. Pravila in meje so enaki kot v desktop/path_edits.py; obe izvedbi
 * preverjajo isti primeri (src/test/resources/path_edits_cases.json).
 */
class PathEdits(private val g: PathGraph) {
    companion object {
        const val STEP_M = 3.0
        const val MATCH_M = 15.0
        const val MIN_ALIGNMENT = 0.6
        const val MIN_RUN_M = 12.0
        const val SNAP_VERTEX_M = 25.0
        const val SNAP_FREE_M = 3.0
        const val TRACK_SNAP_M = 15.0
        const val ATTACH_FREE_M = 12.0
        const val MIN_MISSING_M = 15.0
        const val COVERED_M = 8.0
        const val MARK_M = 20.0
        const val ROAD_MATCH_M = 12.0
        const val ROAD_ALIGNMENT = 0.9
        const val ROAD_MIN_RUN_M = 40.0
        const val ROAD_MIN_SPEED = 6.0
        val GRAY = PathStyle("gray")

        /** Posegi, ki niso razveljavljeni, po času. */
        fun active(ops: List<PathEdit>): List<PathEdit> {
            val undone = HashSet<String>()
            val out = ArrayList<PathEdit>()
            for (op in ops.associateBy { it.id }.values.sortedWith(compareBy({ it.t }, { it.id })).asReversed()) {
                if (op.id in undone) continue
                if (op.op == "undo") undone.add(op.target) else out.add(op)
            }
            return out.asReversed()
        }

        fun apply(g: PathGraph, ops: List<PathEdit>, roads: List<Pair<DoubleArray, DoubleArray>>) {
            val edits = PathEdits(g)
            edits.roads(roads)
            active(ops).forEach(edits::apply)
            g.simplify()
            g.keepBorders()
        }
    }

    /** Del črte (vzorci [i0]..[i1]), ki teče ob poti [e] od dolžine [a] do [b]. */
    private class Run(val e: Edge, var a: Double, var b: Double, val i0: Int, var i1: Int) {
        var lo = a
        var hi = a
    }

    private fun near(p: PathGraph.Companion.Samples, margin: Double, among: List<Edge>): List<Edge> {
        val x0 = p.x.min(); val x1 = p.x.max(); val y0 = p.y.min(); val y1 = p.y.max()
        return among.filter { it.near(x0, y0, x1, y1, margin) }
    }

    private fun match(
        p: PathGraph.Companion.Samples, radius: Double, alignment: Double = MIN_ALIGNMENT,
        minRun: Double = MIN_RUN_M, among: List<Edge> = g.edges
    ): List<Run> {
        val found = near(p, radius, among)
        val runs = ArrayList<Run>()
        for (i in 0 until p.size) {
            var owner: Edge? = null
            var best = radius
            var s = 0.0
            for (e in found) {
                val hit = PathGraph.project(p.x[i], p.y[i], e.x, e.y)
                if (hit.d >= best) continue
                if (p.total >= 2 * STEP_M && abs(hit.dx * p.dx[i] + hit.dy * p.dy[i]) < alignment) continue
                best = hit.d; owner = e; s = hit.s
            }
            if (owner == null) continue
            val last = runs.lastOrNull()
            if (last != null && last.e === owner && i - last.i1 <= 3) {
                last.b = s; last.i1 = i
                last.lo = min(last.lo, s); last.hi = max(last.hi, s)
            } else runs.add(Run(owner, s, s, i, i))
        }
        return runs.filter { r ->
            val size = r.hi - r.lo
            size >= minRun || size >= 0.5 * r.e.length || p.total > 0 && size >= 0.5 * p.total
        }.onEach { r -> if (r.b >= r.a) { r.a = r.lo; r.b = r.hi } else { r.a = r.hi; r.b = r.lo } }
    }

    /** Razdeli pot na dolžini [s]: vozlišče ter dela pred njim in za njim (null, če je [s] na koncu). */
    private fun split(e: Edge, s: Double): Triple<Int, Edge?, Edge?> {
        val total = e.length
        if (s <= 1.0) return Triple(e.u, null, e)
        if (s >= total - 1.0) return Triple(e.v, e, null)
        val left = e.cut(0.0, s)
        val right = e.cut(s, total)
        val node = g.addVertex(right.first[0], right.second[0])
        val a = Edge(e.u, node, left.first, left.second).copyStyle(e)
        val b = Edge(node, e.v, right.first, right.second).copyStyle(e)
        val k = g.edges.indexOfFirst { it === e }
        g.edges[k] = a
        g.edges.add(k + 1, b)
        return Triple(node, a, b)
    }

    /** Izreže del [s0, s1] v svojo pot; vrne del pred njim in izrezani del. */
    private fun isolate(e: Edge, s0: Double, s1: Double): Pair<Edge?, Edge?> {
        val (_, before, rest) = split(e, s0)
        if (rest == null) return before to null
        return before to split(rest, s1 - (if (before != null) s0 else 0.0)).second
    }

    private fun pieces(runs: List<Run>, n: Int, ends: List<String>, freeSnap: Double = SNAP_FREE_M): List<Edge> {
        val spans = LinkedHashMap<Edge, ArrayList<DoubleArray>>()
        for (r in runs) {
            // Znotraj črte se odsek konča tam, kjer pot preide v drugo, torej na vozlišču.
            val snapA = if (r.i0 > 2 || ends[0] == "v") SNAP_VERTEX_M else freeSnap
            val snapB = if (r.i1 < n - 3 || ends[1] == "v") SNAP_VERTEX_M else freeSnap
            val forward = r.a <= r.b
            var lo = min(r.a, r.b)
            var hi = max(r.a, r.b)
            val total = r.e.length
            if (lo <= min(if (forward) snapA else snapB, total / 2)) lo = 0.0
            if (hi >= total - min(if (forward) snapB else snapA, total / 2)) hi = total
            spans.getOrPut(r.e) { ArrayList() }.add(doubleArrayOf(lo, hi))
        }
        val out = ArrayList<Edge>()
        for ((edge, list) in spans) {
            list.sortBy { it[0] }
            val merged = arrayListOf(list[0])
            for (s in list.drop(1)) {
                if (s[0] <= merged.last()[1] + 2 * STEP_M) merged.last()[1] = max(merged.last()[1], s[1]) else merged.add(s)
            }
            var e: Edge? = edge
            for (s in merged.asReversed()) {
                val (before, piece) = isolate(e ?: break, s[0], s[1])
                piece?.let(out::add)
                e = before
            }
        }
        return out
    }

    private fun nearestVertex(x: Double, y: Double, radius: Double): Int? =
        g.pos.entries.minByOrNull { hypot(it.value[0] - x, it.value[1] - y) }
            ?.takeIf { hypot(it.value[0] - x, it.value[1] - y) <= radius }?.key

    /** Vozlišče, na katero se priključi konec črte; po potrebi razdeli pot ali doda prosto vozlišče. */
    private fun attach(x: Double, y: Double, kind: String, radius: Double): Int {
        if (kind == "v") nearestVertex(x, y, radius)?.let { return it }
        if (kind.isNotEmpty()) {
            val best = g.edges.filter { it.near(x, y, x, y, radius) }
                .map { it to PathGraph.project(x, y, it.x, it.y) }.minByOrNull { it.second.d }
            if (best != null && best.second.d <= radius) {
                val (e, hit) = best
                val total = e.length
                val end = min(4.0, total / 2)
                return if (hit.s <= end) e.u else if (hit.s >= total - end) e.v else split(e, hit.s).first
            }
        }
        return nearestVertex(x, y, 1.0) ?: g.addVertex(x, y)
    }

    private fun addLine(raw: Edge, ends: List<String>, radius: List<Double>, style: PathStyle) {
        val n = raw.x.size - 1
        val u = attach(raw.x[0], raw.y[0], ends[0], radius[0])
        val v = attach(raw.x[n], raw.y[n], ends[1], radius[1])
        val line = Edge(u, v, raw.x, raw.y)
        val c = line.cum
        val total0 = max(c[n], 1e-9)
        val a = g.pos.getValue(u)
        val b = g.pos.getValue(v)
        line.set(
            DoubleArray(n + 1) { val f = c[it] / total0; raw.x[it] + (1 - f) * (a[0] - raw.x[0]) + f * (b[0] - raw.x[n]) },
            DoubleArray(n + 1) { val f = c[it] / total0; raw.y[it] + (1 - f) * (a[1] - raw.y[0]) + f * (b[1] - raw.y[n]) }
        )
        val total = line.length
        if (total < 1.0) return
        val cuts = arrayListOf(0.0 to u)
        for (s in crossings(line)) {
            if (s > 4.0 && s < total - 4.0 && s - cuts.last().first > 4.0) {
                val (x, y) = line.at(s)
                cuts.add(s to attach(x, y, "e", 1.0))
            }
        }
        cuts.add(total to v)
        for (i in 1 until cuts.size) {
            val (x, y) = line.cut(cuts[i - 1].first, cuts[i].first)
            val from = g.pos.getValue(cuts[i - 1].second)
            val to = g.pos.getValue(cuts[i].second)
            x[0] = from[0]; y[0] = from[1]; x[x.size - 1] = to[0]; y[y.size - 1] = to[1]
            g.edges.add(Edge(cuts[i - 1].second, cuts[i].second, x, y).apply { this.style = style })
        }
    }

    private fun crossings(l: Edge): List<Double> {
        val out = ArrayList<Double>()
        val x0 = l.x.min(); val x1 = l.x.max(); val y0 = l.y.min(); val y1 = l.y.max()
        for (e in g.edges) {
            if (!e.near(x0, y0, x1, y1, 0.0)) continue
            for (i in 1 until l.x.size) for (j in 1 until e.x.size) {
                val rx = l.x[i] - l.x[i - 1]; val ry = l.y[i] - l.y[i - 1]
                val wx = e.x[j] - e.x[j - 1]; val wy = e.y[j] - e.y[j - 1]
                val den = rx * wy - ry * wx
                if (abs(den) <= 1e-9) continue
                val qx = e.x[j - 1] - l.x[i - 1]; val qy = e.y[j - 1] - l.y[i - 1]
                val t = (qx * wy - qy * wx) / den
                val k = (qx * ry - qy * rx) / den
                if (t in 0.0..1.0 && k in 0.0..1.0) out.add(l.cum[i - 1] + t * hypot(rx, ry))
            }
        }
        return out.sorted()
    }

    private fun apply(op: PathEdit) {
        if (op.op == "vertex") return mark(g.toX(op.lon[0]), g.toY(op.lat[0]), op.state)
        if (op.lat.size < 2) return
        val line = Edge(-1, -1, DoubleArray(op.lon.size) { g.toX(op.lon[it]) }, DoubleArray(op.lat.size) { g.toY(op.lat[it]) })
        val p = PathGraph.sample(line, STEP_M)
        if (op.op == "track") return track(p, op.style)
        val runs = match(p, if (op.op == "draw") COVERED_M else MATCH_M)
        if (op.op == "draw" && runs.sumOf { it.i1 - it.i0 + 1 } < 0.9 * p.size) {
            return addLine(line, op.ends, op.ends.map { if (it.isEmpty()) 0.0 else SNAP_VERTEX_M }, op.style)
        }
        for (e in pieces(runs, p.size, op.ends)) {
            if (op.op == "erase") g.edges.removeAt(g.edges.indexOfFirst { it === e }) else e.style = op.style
        }
    }

    /** Na telefonu posnet segment: znane dele pobarva, manjkajoče doda. */
    private fun track(p: PathGraph.Companion.Samples, style: PathStyle) {
        val runs = match(p, MATCH_M)
        val covered = BooleanArray(p.size)
        for (r in runs) for (i in r.i0..r.i1) covered[i] = true
        for (e in pieces(runs, p.size, listOf("", ""), TRACK_SNAP_M)) e.style = style
        var i = 0
        while (i < p.size) {
            if (covered[i]) { i++; continue }
            var j = i
            while (j + 1 < p.size && !covered[j + 1]) j++
            val a = max(i - 1, 0)
            val b = min(j + 1, p.size - 1)
            val inner = listOf(i > 0, j < p.size - 1)
            if (b > a) {
                val part = Edge(-1, -1, p.x.copyOfRange(a, b + 1), p.y.copyOfRange(a, b + 1))
                if (part.length >= MIN_MISSING_M) addLine(
                    part, inner.map { if (it) "v" else "e" }, inner.map { if (it) SNAP_VERTEX_M else ATTACH_FREE_M }, style
                )
            }
            i = j + 1
        }
    }

    private fun mark(x: Double, y: Double, state: String) {
        if (state == "open") {
            g.open.add(attach(x, y, "v", MARK_M))
            return
        }
        if (state == "node") {
            val node = attach(x, y, "e", MARK_M)
            if (g.degrees()[node] == 2) g.kept.add(node)
            return
        }
        if (state == "remove") g.simplify()  // pot naj se združi v celoti, tudi prek mest, kjer je bil izbrisan odcep
        fun d(i: Int) = g.pos.getValue(i).let { hypot(it[0] - x, it[1] - y) }
        val at = g.incident()
        val among = if (state == "done") g.open else g.pos.keys.filter { i ->
            i !in g.home && at[i]?.let { it.size == 2 && it[0] !== it[1] } == true
        }
        val node = among.filter { d(it) <= SNAP_VERTEX_M }.minByOrNull(::d) ?: return
        g.open.remove(node)
        if (state == "done") {
            if (at[node]?.size == 2) g.kept.add(node)
        } else if (state == "remove") {
            g.kept.remove(node)
            val (a, b) = at.getValue(node)
            g.join(node, a, b, if (a.length >= b.length) a.style else b.style)
        }
    }

    /** Ceste samo za avtomobile pobarva sivo, razen kjer hitrost kaže, da si hodil ali kolesaril. */
    private fun roads(roads: List<Pair<DoubleArray, DoubleArray>>) {
        if (g.edges.isEmpty() || roads.isEmpty()) return
        val lines = roads.map { (lat, lon) ->
            Edge(-1, -1, DoubleArray(lon.size) { g.toX(lon[it]) }, DoubleArray(lat.size) { g.toY(lat[it]) })
        }
        for (edge in g.edges.toList()) {
            if (edge.speed < ROAD_MIN_SPEED) continue
            val p = PathGraph.sample(edge, STEP_M)
            val on = BooleanArray(p.size)
            for (r in match(p, ROAD_MATCH_M, ROAD_ALIGNMENT, 0.0, lines)) for (i in r.i0..r.i1) on[i] = true
            val step = edge.length / max(p.size - 1, 1)
            val spans = ArrayList<IntArray>()
            var i = 0
            while (i < p.size) {
                var j = i
                while (j + 1 < p.size && on[j + 1] == on[i]) j++
                if (on[i]) {
                    val last = spans.lastOrNull()
                    if (last != null && (i - last[1]) * step < ROAD_MIN_RUN_M) last[1] = j else spans.add(intArrayOf(i, j))
                }
                i = j + 1
            }
            var e: Edge? = edge
            for (s in spans.asReversed()) {
                val rest = e ?: break
                val total = rest.length
                var a = s[0] * step
                var b = s[1] * step
                if (a < SNAP_VERTEX_M) a = 0.0
                if (b > total - SNAP_VERTEX_M) b = total
                if (b - a < min(ROAD_MIN_RUN_M, 0.8 * total)) continue
                val (before, piece) = isolate(rest, a, b)
                piece?.style = GRAY
                e = before
            }
        }
    }
}
