package com.gpssequence.tracker.map

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sqrt

/** Ena meritev, kot jo potrebuje izračun poti. */
class Fix(val t: Long, val lat: Double, val lon: Double, val acc: Float, val speed: Float)

/**
 * Mreža ustaljenih poti. Vsak nov sprehod se sproti zlije z obstoječo mrežo: kjer poteka ob že znani
 * poti, jo le rahlo popravi (tehtano povprečje), drugod doda nova vozlišča. Zato se ob odprtju
 * zemljevida obdelajo samo nove točke. Postopek in meje so enaki kot v desktop/path_network.py
 * in desktop/walk_store.py.
 */
class PathNetwork {
    companion object {
        const val MAX_ACCURACY_M = 12f
        /** Pri hoji (do WALK_MAX_SPEED v m/s) mora biti meritev natančnejša kot pri vožnji. */
        const val WALK_MAX_ACCURACY_M = 8f
        const val WALK_MAX_SPEED = 3f
        /** Luknja, daljša od JUMP_M, se poveže, če se nadaljevanji gibanja z obeh strani srečata blizu njene sredine. */
        const val LINK_MAX_S = 120.0
        const val LINK_MAX_M = 300.0
        /** Iz toliko sekund pred luknjo in po njej se oceni hitrost. */
        const val LINK_WINDOW_S = 20.0
        /** Največji zgrešek in največja vsota natančnosti obeh robov glede na dolžino luknje. */
        const val LINK_MISS = 0.6
        const val LINK_ACCURACY = 0.5
        /** Manj natančne meritve do te meje samo zapolnijo luknje, da se pot ne prekine. */
        const val BRIDGE_ACCURACY_M = 25f
        const val GAP_S = 10.0
        const val JUMP_M = 60.0
        const val STEP_M = 6.0
        const val MERGE_RADIUS_M = 16.0
        const val MIN_ALIGNMENT = 0.6
        const val MAX_NODE_WEIGHT = 30
        const val MIN_TRIP_EXTENT_M = 45.0
        const val MIN_TRIP_LENGTH_M = 60.0
        const val MIN_SPUR_M = 40.0
        /** Hitrost, izmerjena po Dopplerju, mora pojasniti vsaj tolikšen delež poti. Skoki položaja ob
         *  slabem signalu (npr. v stavbi) imajo hitrost blizu 0; pri pravi hoji je delež okoli 0,9. */
        const val MIN_SPEED_CONSISTENCY = 0.4
        /** Dom je kraj, kjer telefon preživi največ časa; ni ga treba nastaviti. Tam šum riše lažne kratke sprehode: izlet zato šteje šele, če seže
         *  dlje od HUB_MIN_EXCURSION_M, znotraj HUB_RADIUS_M pa se nariše samo neposreden odhod in prihod. */
        const val HUB_CELL_M = 25.0
        const val HUB_MIN_TIME_S = 3 * 3600.0
        /** Premor brez meritev šteje do te meje, če se konča tam, kjer se je začel. */
        const val HUB_MAX_GAP_S = 12 * 3600.0
        const val HUB_CANDIDATES = 50
        const val HUB_RADIUS_M = 50.0
        const val HUB_ARRIVAL_M = 8.0
        /** Po daljšem premoru pri domu odhod ali prihod ni več del istega sprehoda. */
        const val HUB_MAX_PAUSE_S = 120
        const val HUB_MIN_EXCURSION_M = 110.0
        /** Kratek izlet mora biti izmerjen natančneje, ker ga lahko posnema odboj signala v stavbi. */
        const val HUB_SHORT_EXCURSION_M = 250.0
        const val HUB_SHORT_MAX_ACCURACY_M = 6f
        private const val VERSION = 6
        private const val M_PER_DEG = 111_194.93

        /** Odseki [začetek, konec), v katerih se telefon res premika (brez šuma pri mirovanju). */
        fun movingRuns(f: List<Fix>): List<IntRange> {
            val runs = ArrayList<IntRange>()
            if (f.isEmpty()) return runs
            val kx = M_PER_DEG * cos(Math.toRadians(f[0].lat))
            val x = DoubleArray(f.size) { (f[it].lon - f[0].lon) * kx }
            val y = DoubleArray(f.size) { (f[it].lat - f[0].lat) * M_PER_DEG }
            val t = DoubleArray(f.size) { f[it].t / 1000.0 }
            var s = 0
            for (i in 1..f.size) {
                val split = i == f.size || t[i] - t[i - 1] > GAP_S || t[i] < t[i - 1] ||
                        hypot(x[i] - x[i - 1], y[i] - y[i - 1]) > JUMP_M
                if (split) {
                    addMoving(f, x, y, t, s, i, runs)
                    s = i
                }
            }
            return runs
        }

        private fun addMoving(
            f: List<Fix>, x: DoubleArray, y: DoubleArray, t: DoubleArray, a: Int, b: Int, out: MutableList<IntRange>
        ) {
            if (b - a < 10) return
            val n30 = netDisplacement(x, y, t, a, b, 30.0)
            val n60 = netDisplacement(x, y, t, a, b, 60.0)
            var i = a
            while (i < b) {
                if (n30[i - a] < 6.0 || n60[i - a] < 12.0) { i++; continue }
                var end = i + 1
                var lastMoving = i
                while (end < b && t[end] - t[lastMoving] <= 10.0) {
                    if (n30[end - a] >= 6.0 && n60[end - a] >= 12.0) lastMoving = end
                    end++
                }
                end = lastMoving + 1
                var len = 0.0
                var speedLen = 0.0
                var x0 = x[i]; var x1 = x[i]; var y0 = y[i]; var y1 = y[i]
                for (k in i + 1 until end) {
                    len += hypot(x[k] - x[k - 1], y[k] - y[k - 1])
                    speedLen += f[k].speed * (t[k] - t[k - 1])
                    x0 = minOf(x0, x[k]); x1 = maxOf(x1, x[k]); y0 = minOf(y0, y[k]); y1 = maxOf(y1, y[k])
                }
                if (hypot(x1 - x0, y1 - y0) >= MIN_TRIP_EXTENT_M && len >= MIN_TRIP_LENGTH_M &&
                    speedLen >= MIN_SPEED_CONSISTENCY * len
                ) out.add(i until end)
                i = end
            }
        }

        private fun netDisplacement(x: DoubleArray, y: DoubleArray, t: DoubleArray, a: Int, b: Int, w: Double): DoubleArray {
            val r = DoubleArray(b - a)
            var p = a
            var q = a
            for (i in a until b) {
                while (t[p] < t[i] - w) p++
                while (q + 1 < b && t[q + 1] <= t[i] + w) q++
                r[i - a] = max(hypot(x[q] - x[i], y[q] - y[i]), hypot(x[i] - x[p], y[i] - y[p]))
            }
            return r
        }

        fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double) =
            hypot((lat1 - lat2) * M_PER_DEG, (lon1 - lon2) * M_PER_DEG * cos(Math.toRadians(lat1)))

        /**
         * Ali sta zaporedna konca gibanja del iste poti: blizu skupaj ali pa je med njima verjetno le izguba
         * signala med enakomernim gibanjem. Enako kot bridgeable v desktop/walk_store.py.
         */
        fun connected(f: List<Fix>, last: Int, first: Int): Boolean {
            val p = f[last]
            val q = f[first]
            val d = distance(p.lat, p.lon, q.lat, q.lon)
            if (d <= JUMP_M) return true
            val dt = (q.t - p.t) / 1000.0
            if (dt > LINK_MAX_S || d > LINK_MAX_M || p.acc + q.acc > LINK_ACCURACY * d) return false
            var a = last
            while (a > 0 && p.t - f[a - 1].t <= LINK_WINDOW_S * 1000) a--
            var b = first
            while (b < f.size - 1 && f[b + 1].t - q.t <= LINK_WINDOW_S * 1000) b++
            val before = max((p.t - f[a].t) / 1000.0, 1.0)
            val after = max((f[b].t - q.t) / 1000.0, 1.0)
            // Od vsakega roba pol časa naprej oziroma nazaj z dotedanjo hitrostjo; ostane zgrešek na sredini.
            fun miss(value: (Fix) -> Double) =
                value(q) - value(p) - ((value(p) - value(f[a])) / before + (value(f[b]) - value(q)) / after) * dt / 2
            val missX = miss { it.lon } * M_PER_DEG * cos(Math.toRadians(p.lat))
            return hypot(missX, miss { it.lat } * M_PER_DEG) <= LINK_MISS * d
        }

        fun load(file: File): PathNetwork? = try {
            DataInputStream(file.inputStream().buffered()).use { d ->
                if (d.readInt() != VERSION) return null
                PathNetwork().apply {
                    lastId = d.readLong(); lat0 = d.readDouble(); lon0 = d.readDouble()
                    repeat(d.readInt()) { addNode(d.readDouble(), d.readDouble(), d.readInt(), d.readFloat()) }
                    repeat(d.readInt()) { link(d.readInt(), d.readInt()) }
                    repeat(d.readInt()) { dwell[d.readLong()] = d.readDouble() }
                    lastT = d.readLong(); lastX = d.readDouble(); lastY = d.readDouble()
                    filterHub = d.readDouble() to d.readDouble()
                }
            }
        } catch (e: java.io.IOException) {
            null
        }
    }

    /** Zadnji id iz baze, ki je že upoštevan. */
    var lastId = 0L
    private var lat0 = Double.NaN
    private var lon0 = 0.0
    private val nx = ArrayList<Double>()
    private val ny = ArrayList<Double>()
    private val weight = ArrayList<Int>()
    /** Povprečna hitrost v vozlišču (m/s); loči vožnjo po avtocesti od hoje ob njej. */
    private val speed = ArrayList<Float>()
    private val links = ArrayList<LinkedHashSet<Int>>()
    private val grid = HashMap<Long, MutableList<Int>>()
    /** Sekunde, preživete v celicah HUB_CELL_M, in zadnja upoštevana meritev. */
    private val dwell = HashMap<Long, Double>()
    private var lastT = Long.MIN_VALUE
    private var lastX = 0.0
    private var lastY = 0.0
    /** Dom, s katerim so bili izločeni lažni sprehodi v mreži; NaN, če takrat še ni bil znan. */
    private var filterHub = Double.NaN to Double.NaN

    private val kx get() = M_PER_DEG * cos(Math.toRadians(lat0))
    private fun cell(v: Double) = floor(v / MERGE_RADIUS_M).toInt()
    private fun key(cx: Int, cy: Int) = (cx.toLong() shl 32) xor (cy.toLong() and 0xffffffffL)

    fun save(file: File) {
        val tmp = File(file.path + ".tmp")
        DataOutputStream(tmp.outputStream().buffered()).use { d ->
            d.writeInt(VERSION); d.writeLong(lastId); d.writeDouble(lat0); d.writeDouble(lon0)
            d.writeInt(nx.size)
            for (i in nx.indices) { d.writeDouble(nx[i]); d.writeDouble(ny[i]); d.writeInt(weight[i]); d.writeFloat(speed[i]) }
            d.writeInt(links.indices.sumOf { i -> links[i].count { it > i } })
            for (i in links.indices) for (j in links[i]) if (j > i) { d.writeInt(i); d.writeInt(j) }
            d.writeInt(dwell.size)
            for ((cell, seconds) in dwell) { d.writeLong(cell); d.writeDouble(seconds) }
            d.writeLong(lastT); d.writeDouble(lastX); d.writeDouble(lastY)
            d.writeDouble(filterHub.first); d.writeDouble(filterHub.second)
        }
        Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }

    /** Ali je dom zdaj drugje (ali prvič znan) kot takrat, ko so bili sprehodi dodani v mrežo. */
    fun homeMoved(): Boolean {
        val (x, y) = hubXY() ?: return false
        return nx.isNotEmpty() && !(hypot(x - filterHub.first, y - filterHub.second) <= HUB_RADIUS_M)
    }

    /** Prazna mreža, ki že pozna dom; iste meritve ji je treba dodati znova od začetka. */
    fun restarted() = PathNetwork().also {
        it.lat0 = lat0; it.lon0 = lon0; it.dwell.putAll(dwell)
        it.lastT = lastT; it.lastX = lastX; it.lastY = lastY
    }

    /** Prišteje čas med meritvami; že upoštevane preskoči, zato se ob ponovnem izračunu ne šteje dvakrat. */
    private fun countDwell(f: List<Fix>, x: DoubleArray, y: DoubleArray) {
        for (i in f.indices) {
            if (f[i].t <= lastT) continue
            if (lastT != Long.MIN_VALUE) {
                val stayed = hypot(x[i] - lastX, y[i] - lastY) <= HUB_RADIUS_M
                val cell = key(floor(lastX / HUB_CELL_M).toInt(), floor(lastY / HUB_CELL_M).toInt())
                dwell.merge(cell, minOf((f[i].t - lastT) / 1000.0, if (stayed) HUB_MAX_GAP_S else GAP_S), Double::plus)
            }
            lastT = f[i].t; lastX = x[i]; lastY = y[i]
        }
    }

    fun addFixes(all: List<Fix>) {
        val f = all.filter { it.acc <= BRIDGE_ACCURACY_M }
        if (f.isEmpty()) return
        if (lat0.isNaN()) { lat0 = f[0].lat; lon0 = f[0].lon }
        val x = DoubleArray(f.size) { (f[it].lon - lon0) * kx }
        val y = DoubleArray(f.size) { (f[it].lat - lat0) * M_PER_DEG }
        countDwell(f, x, y)
        val hub = hubXY()
        if (nx.isEmpty()) filterHub = hub ?: (Double.NaN to Double.NaN)
        val (hubX, hubY) = hub ?: (0.0 to 0.0)

        // Kratka prekinitev (postanek, izguba signala) ne razreže sprehoda na nepovezane kose.
        var trip = ArrayList<Int>()
        fun finish() {
            val walks = if (hub == null) listOf(trip) else excursions(f, trip) { hypot(x[it] - hubX, y[it] - hubY) }
            for (walk in walks) addTrip(f, x, y, accurate(f, x, y, walk))
        }
        for (run in movingRuns(f)) {
            if (trip.isNotEmpty() && !connected(f, trip.last(), run.first)) {
                finish()
                trip = ArrayList()
            }
            trip.addAll(run)
        }
        if (trip.isNotEmpty()) finish()
    }

    /** Izleti od doma: deli poti, ki sežejo dovolj daleč, skupaj z neposrednim odhodom in prihodom. */
    private fun excursions(f: List<Fix>, trip: List<Int>, fromHub: (Int) -> Double): List<List<Int>> {
        val d = DoubleArray(trip.size) { fromHub(trip[it]) }
        val out = ArrayList<List<Int>>()
        var i = 0
        while (i < d.size) {
            if (d[i] <= HUB_RADIUS_M) { i++; continue }
            var end = i
            while (end < d.size && d[end] > HUB_RADIUS_M) end++
            val farthest = (i until end).maxOf { d[it] }
            val accuracy = (i until end).map { f[trip[it]].acc }.sorted()[(end - i) / 2]
            if (farthest >= HUB_SHORT_EXCURSION_M || farthest >= HUB_MIN_EXCURSION_M && accuracy <= HUB_SHORT_MAX_ACCURACY_M) {
                out.add(trip.subList(approach(f, trip, d, i, -1), approach(f, trip, d, end - 1, 1) + 1))
            }
            i = end
        }
        return out
    }

    /**
     * Natančne meritve sprehoda. Kjer jih ni dlje kot JUMP_M, luknjo zapolnijo manj natančne. Skoki, ki
     * še ostanejo, so premostljivi (bridgeable) in se povežejo naravnost.
     */
    private fun accurate(f: List<Fix>, x: DoubleArray, y: DoubleArray, trip: List<Int>): List<Int> {
        fun jump(a: Int, b: Int) = hypot(x[a] - x[b], y[a] - y[b]) > JUMP_M
        val good = trip.indices.filter {
            val p = f[trip[it]]
            p.acc <= if (p.speed < WALK_MAX_SPEED) WALK_MAX_ACCURACY_M else MAX_ACCURACY_M
        }
        if (good.size < 5) return emptyList()
        val used = arrayListOf(trip[good[0]])
        for (k in 1 until good.size) {
            if (jump(trip[good[k - 1]], trip[good[k]])) used.addAll(trip.subList(good[k - 1] + 1, good[k]))
            used.add(trip[good[k]])
        }
        return used
    }

    /** Od roba domačega kroga do prve točke, ki je domu skoraj najbližje; tavanje pri domu se izpusti. */
    private fun approach(f: List<Fix>, trip: List<Int>, d: DoubleArray, edge: Int, step: Int): Int {
        var closest = d[edge]
        var k = edge + step
        fun paused(k: Int) = abs(f[trip[k]].t - f[trip[k - step]].t) > HUB_MAX_PAUSE_S * 1000L
        while (k in d.indices && d[k] <= HUB_RADIUS_M && !paused(k)) { closest = minOf(closest, d[k]); k += step }
        k = edge
        while (d[k] > closest + HUB_ARRIVAL_M) k += step
        return k
    }

    private fun hubXY(): Pair<Double, Double>? {
        fun cx(key: Long) = ((key shr 32).toInt() + 0.5) * HUB_CELL_M
        fun cy(key: Long) = (key.toInt() + 0.5) * HUB_CELL_M
        var best = HUB_MIN_TIME_S
        var hub: Pair<Double, Double>? = null
        for (candidate in dwell.entries.sortedByDescending { it.value }.take(HUB_CANDIDATES)) {
            var total = 0.0; var sumX = 0.0; var sumY = 0.0
            for ((k, seconds) in dwell) {
                if (hypot(cx(k) - cx(candidate.key), cy(k) - cy(candidate.key)) > HUB_RADIUS_M) continue
                total += seconds; sumX += seconds * cx(k); sumY += seconds * cy(k)
            }
            if (total > best) { best = total; hub = sumX / total to sumY / total }
        }
        return hub
    }

    /** Kraj, kjer telefon preživi največ časa, kot [lat, lon] ali null, če še ni znano. */
    fun hub(): DoubleArray? = hubXY()?.let { (x, y) -> doubleArrayOf(lat0 + y / M_PER_DEG, lon0 + x / kx) }

    private fun addTrip(f: List<Fix>, rawX: DoubleArray, rawY: DoubleArray, trip: List<Int>) {
        if (trip.size < 5) return
        // Glajenje (drseče povprečje 5 meritev) in prevzorčenje na enakomeren korak.
        val n = trip.size
        fun smooth(v: DoubleArray) = DoubleArray(n) { i ->
            val a = max(0, i - 2)
            val b = minOf(n - 1, i + 2)
            var sum = 0.0
            for (k in a..b) sum += v[trip[k]]
            sum / (b - a + 1)
        }
        val sx = smooth(rawX)
        val sy = smooth(rawY)
        val px = arrayListOf(sx[0]); val py = arrayListOf(sy[0]); val pv = arrayListOf(f[trip[0]].speed)
        for (i in 1 until n) {
            var d = hypot(sx[i] - px.last(), sy[i] - py.last())
            while (d >= STEP_M) {
                px.add(px.last() + (sx[i] - px.last()) * STEP_M / d)
                py.add(py.last() + (sy[i] - py.last()) * STEP_M / d)
                pv.add(f[trip[i]].speed)
                d = hypot(sx[i] - px.last(), sy[i] - py.last())
            }
        }
        if (px.size < 5) return

        val firstNew = nx.size
        var prev = -1
        for (i in px.indices) {
            val a = max(0, i - 2); val b = minOf(px.size - 1, i + 2)
            var tx = px[b] - px[a]; var ty = py[b] - py[a]
            val l = sqrt(tx * tx + ty * ty)
            if (l < 1.0) continue
            tx /= l; ty /= l
            var node = nearest(px[i], py[i], tx, ty, firstNew)
            if (node < 0) {
                // Nova pot: vozlišča naj bodo približno STEP_M narazen, tudi če pot zavije sama k sebi.
                node = addNode(px[i], py[i], 1, pv[i])
            } else if (node < firstNew) {
                // Znana pot: premik samo prečno na smer hoje, da se vozlišča ne nabirajo skupaj.
                val w = minOf(weight[node], MAX_NODE_WEIGHT)
                val lat = ((px[i] - nx[node]) * -ty + (py[i] - ny[node]) * tx) / (w + 1)
                move(node, nx[node] - ty * lat, ny[node] + tx * lat)
                speed[node] = (speed[node] * w + pv[i]) / (w + 1)
                weight[node] = weight[node] + 1
            }
            if (prev >= 0 && prev != node && !nearlyConnected(prev, node)) link(prev, node)
            prev = node
        }
    }

    /** Najbližje vozlišče znane poti v podobni smeri; vozlišča istega sprehoda štejejo šele, če so zelo blizu. */
    private fun nearest(x: Double, y: Double, tx: Double, ty: Double, firstNew: Int): Int {
        var best = -1
        var bestD = MERGE_RADIUS_M
        val cx = cell(x); val cy = cell(y)
        for (gx in cx - 1..cx + 1) for (gy in cy - 1..cy + 1) for (i in grid[key(gx, gy)] ?: continue) {
            val d = hypot(nx[i] - x, ny[i] - y)
            if (d >= bestD || (i >= firstNew && i > nx.size - 4)) continue
            if (!aligned(i, tx, ty)) continue
            best = i; bestD = d
        }
        return best
    }

    private fun aligned(i: Int, tx: Double, ty: Double): Boolean {
        if (links[i].isEmpty()) return true
        return links[i].any { j ->
            val dx = nx[j] - nx[i]; val dy = ny[j] - ny[i]
            val l = hypot(dx, dy)
            l < 0.5 || abs(dx * tx + dy * ty) / l >= MIN_ALIGNMENT
        }
    }

    /** Ali sta vozlišči že povezani po kratki poti; s tem preprečimo snope vzporednih povezav. */
    private fun nearlyConnected(a: Int, b: Int): Boolean {
        val limit = 2.0 * hypot(nx[a] - nx[b], ny[a] - ny[b]) + 2 * STEP_M
        val dist = hashMapOf(a to 0.0)
        val queue = ArrayDeque<Int>().apply { add(a) }
        while (queue.isNotEmpty()) {
            val u = queue.removeFirst()
            for (v in links[u]) {
                val d = dist[u]!! + hypot(nx[u] - nx[v], ny[u] - ny[v])
                if (d > limit || d >= (dist[v] ?: Double.MAX_VALUE)) continue
                if (v == b) return true
                dist[v] = d
                queue.add(v)
            }
        }
        return false
    }

    private fun addNode(x: Double, y: Double, w: Int, v: Float): Int {
        nx.add(x); ny.add(y); weight.add(w); speed.add(v); links.add(LinkedHashSet())
        grid.getOrPut(key(cell(x), cell(y))) { ArrayList() }.add(nx.size - 1)
        return nx.size - 1
    }

    private fun move(i: Int, x: Double, y: Double) {
        val from = key(cell(nx[i]), cell(ny[i]))
        val to = key(cell(x), cell(y))
        if (from != to) {
            grid[from]?.remove(i)
            grid.getOrPut(to) { ArrayList() }.add(i)
        }
        nx[i] = x; ny[i] = y
    }

    private fun link(a: Int, b: Int) {
        links[a].add(b); links[b].add(a)
    }

    /** Očiščena mreža križišč in poti med njimi; na njej delujejo ročni popravki (PathEdits). */
    fun graph(): PathGraph {
        val g = PathGraph(if (lat0.isNaN()) 0.0 else lat0, lon0)
        val seen = HashSet<Long>()
        val vertex = HashMap<Int, Int>()
        fun vertexOf(i: Int) = vertex.getOrPut(i) { g.addVertex(nx[i], ny[i]) }
        fun key(a: Int, b: Int) = (minOf(a, b).toLong() shl 32) or max(a, b).toLong()
        for (pass in 0..1) for (i in links.indices) {
            if (pass == 0 && links[i].size == 2) continue   // zaključeni krogi brez križišč pridejo na vrsto drugič
            for (j in links[i]) {
                if (!seen.add(key(i, j))) continue
                val c = arrayListOf(i, j)
                while (links[c.last()].size == 2) {
                    val next = links[c.last()].first { it != c[c.size - 2] }
                    if (!seen.add(key(c.last(), next))) break
                    c.add(next)
                }
                g.edges.add(PathGraph.Edge(
                    vertexOf(c.first()), vertexOf(c.last()), DoubleArray(c.size) { nx[c[it]] }, DoubleArray(c.size) { ny[c[it]] }
                ).apply {
                    weight = c.sumOf { this@PathNetwork.weight[it] }.toDouble() / c.size
                    speed = c.sumOf { this@PathNetwork.speed[it].toDouble() } / c.size
                })
            }
        }
        hubXY()?.let { (x, y) ->
            g.pos.entries.minByOrNull { hypot(it.value[0] - x, it.value[1] - y) }
                ?.takeIf { hypot(it.value[0] - x, it.value[1] - y) <= HUB_RADIUS_M }?.let { g.home.add(it.key) }
        }
        g.clean(MIN_SPUR_M)
        for (e in g.edges) repeat(3) { e.set(smooth(e.x), smooth(e.y)) }
        return g
    }

    private fun smooth(v: DoubleArray) = DoubleArray(v.size) { i ->
        if (i == 0 || i == v.size - 1) v[i] else (v[i - 1] + 2 * v[i] + v[i + 1]) / 4
    }
}
