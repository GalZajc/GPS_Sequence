package com.gpssequence.tracker.map

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max

/** Primeri v path_edits_cases.json so skupni z računalnikom (desktop/test_path_edits.py). Koordinate so v metrih. */
class PathEditsTest {
    private val g0 = PathGraph(46.0, 14.0)

    private fun objects(a: JSONArray?) = List(a?.length() ?: 0) { a!!.getJSONObject(it) }
    private fun points(a: JSONArray) = List(a.length()) { a.getJSONArray(it).let { p -> p.getDouble(0) to p.getDouble(1) } }

    private fun dense(p: List<Pair<Double, Double>>): List<Pair<Double, Double>> = listOf(p[0]) + p.zipWithNext().flatMap { (a, b) ->
        val n = max((hypot(b.first - a.first, b.second - a.second) / 3.5).toInt(), 1)
        (1..n).map { a.first + (b.first - a.first) * it / n to a.second + (b.second - a.second) * it / n }
    }

    private fun run(case: JSONObject): PathGraph {
        val g = PathGraph(46.0, 14.0)
        points(case.getJSONArray("vertices")).forEach { g.addVertex(it.first, it.second) }
        for (e in objects(case.getJSONArray("edges"))) {
            val line = dense(points(e.getJSONArray("line")))
            g.edges.add(PathGraph.Edge(
                e.getInt("u"), e.getInt("v"), line.map { it.first }.toDoubleArray(), line.map { it.second }.toDoubleArray()
            ).apply {
                objects(e.optJSONArray("passages")).firstOrNull()?.let {
                    speed = abs(it.getDouble("s_end") - it.getDouble("s_start")) * length /
                            ((it.getLong("t_end") - it.getLong("t_start")) / 1000.0)
                }
            })
        }
        val ops = objects(case.getJSONArray("ops")).mapIndexed { i, o ->
            if (!o.has("id")) o.put("id", "$i")
            if (!o.has("t")) o.put("t", i)
            o.optJSONArray("line")?.let { l ->
                val line = JSONArray()
                points(l).forEach { line.put(JSONArray().put(g0.lat(it.second)).put(g0.lon(it.first))) }
                o.put("line", line)
            }
            o.optJSONArray("at")?.let { o.put("lat", g0.lat(it.getDouble(1))).put("lon", g0.lon(it.getDouble(0))) }
            PathEdit.parse(o.toString())!!
        }
        val roads = case.optJSONArray("roads")?.let { r -> List(r.length()) { points(r.getJSONArray(it)) } }.orEmpty()
        PathEdits.apply(g, ops, roads.map { r ->
            r.map { g0.lat(it.second) }.toDoubleArray() to r.map { g0.lon(it.first) }.toDoubleArray()
        })
        return g
    }

    private fun check(case: JSONObject) {
        val g = run(case)
        val want = case.getJSONObject("expect")
        val order = compareBy<Pair<String, Double>>({ it.first }, { it.second })
        val edges = g.edges.map { it.style.color + (if (it.style.dashed) "-" else "") to it.length }.sortedWith(order)
        val wanted = want.getJSONArray("edges").let { a ->
            List(a.length()) { a.getJSONArray(it).let { e -> e.getString(0) to e.getDouble(1) } }
        }.sortedWith(order)
        assertEquals("$edges", wanted.map { it.first }, edges.map { it.first })
        edges.zip(wanted).forEach { (a, b) -> assertEquals("$edges", b.second, a.second, 5.0) }
        val deg = g.degrees()
        assertEquals("križišča", want.getInt("junction"), g.pos.keys.count { (deg[it] ?: 0) > 2 })
        assertEquals("konci", want.getInt("terminal"), g.pos.keys.count { deg[it] == 1 })
        assertEquals("odprta", want.optInt("open"), g.open.size)
    }

    @Test fun sharedCases() {
        val cases = objects(JSONArray(javaClass.getResource("/path_edits_cases.json")!!.readText()))
        assertEquals(true, cases.size >= 24)
        val failures = cases.mapNotNull { case ->
            runCatching { check(case) }.exceptionOrNull()?.let { "${case.getString("name")}: $it" }
        }
        assertEquals(failures.joinToString("\n"), 0, failures.size)
    }
}
