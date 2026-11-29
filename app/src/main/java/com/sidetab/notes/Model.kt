package com.sidetab.notes

import android.graphics.Color
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** One thing on a page: a pen / highlighter stroke, a pasted picture ("img") or a white patch ("cover").
 *  Same shape as in the computers' notes files, so the two can be merged stroke by stroke.
 *  pts = x, y, pressure, x, y, pressure ... in PDF points of the page. */
class Stroke(
    val id: String,
    var pg: Int,
    val tool: String,
    var cs: String,
    var w: Float,
    var pts: FloatArray,
    var z: Double,
    var m: Long = 0L,
    var src: String? = null,
    var dash: Boolean = false,
) {
    var color: Int = parseColor(cs)
    private var bb: FloatArray? = null
    private var runs: List<Run>? = null

    class Run(val w: Float, val segs: FloatArray)

    val isInk get() = tool != "img" && tool != "cover"
    val n get() = pts.size / 3

    fun setColor(c: String) { cs = c; color = parseColor(c) }
    fun touch() { bb = null; runs = null; paths = null }

    private var paths: Array<android.graphics.Path>? = null

    /** runs() as one Path each, drawn stroked with round caps and joins: the same line as drawing every
     *  segment on its own (drawLines), but one shape per run for the renderer instead of one per
     *  segment -- redrawing a page of ~640 strokes took the GPU ~170 ms segment by segment -- and the
     *  same Path objects every time, so the renderer can reuse its work for strokes it drew before. */
    fun runPaths(): Array<android.graphics.Path> {
        paths?.let { return it }
        val rs = runs()
        return Array(rs.size) { i ->
            val s = rs[i].segs
            android.graphics.Path().apply {
                var k = 0; var lx = Float.NaN; var ly = Float.NaN
                while (k + 3 < s.size) {
                    if (s[k] != lx || s[k + 1] != ly) moveTo(s[k], s[k + 1])
                    lineTo(s[k + 2], s[k + 3]); lx = s[k + 2]; ly = s[k + 3]; k += 4
                }
            }
        }.also { paths = it }
    }

    fun bbox(): FloatArray {
        bb?.let { return it }
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        var k = 0
        while (k < pts.size) {
            x0 = min(x0, pts[k]); x1 = max(x1, pts[k]); y0 = min(y0, pts[k + 1]); y1 = max(y1, pts[k + 1]); k += 3
        }
        val hw = if (isInk) w / 2 else 0f
        return floatArrayOf(x0 - hw, y0 - hw, x1 + hw, y1 + hw).also { bb = it }
    }

    /** Polylines whose segments share one (quantized) width; identical to the computers' ink_runs. */
    fun runs(): List<Run> {
        runs?.let { return it }
        return runsOf(pts, pts.size, w, tool).also { runs = it }
    }

    fun copy(newId: String = id) = Stroke(newId, pg, tool, cs, w, pts.copyOf(), z, m, src, dash)

    fun toJson(): JSONObject {
        val o = JSONObject()
        o.put("id", id); o.put("pg", pg); o.put("tool", tool); o.put("c", cs); o.put("w", w.toDouble())
        val a = JSONArray()
        for (v in pts) a.put((v * 1000).roundToInt() / 1000.0)
        o.put("pts", a); o.put("z", z)
        if (m != 0L) o.put("m", m)
        src?.let { o.put("src", it) }
        if (dash) o.put("d", 1)
        return o
    }

    companion object {
        /** Same formula as the computers' pressure_width / pressureWidth. */
        fun pressureWidth(base: Float, p: Float, tool: String): Float {
            if (tool == "hl") return base
            val q = min(1f, max(0f, p))
            if (tool == "pencil") return base * (0.5f + 0.5f * q)       // a pencil's line changes less with pressure
            return base * (0.3f + 0.7f * q.toDouble().pow(0.8).toFloat())
        }

        /** The runs of the first `size` values of pts (x, y, pressure ...); used for live strokes too. */
        fun runsOf(pts: FloatArray, size: Int, w: Float, tool: String): List<Run> {
            val n = size / 3
            val out = ArrayList<Run>()
            if (n == 0) return out
            if (n == 1) {
                out.add(Run(pressureWidth(w, pts[2], tool), floatArrayOf(pts[0], pts[1], pts[0] + 0.01f, pts[1])))
                return out
            }
            val step = max(w * 0.08f, 0.05f)
            var curW = -1f
            var cur = ArrayList<Float>()
            for (i in 0 until n - 1) {
                val a = pressureWidth(w, pts[3 * i + 2], tool); val b = pressureWidth(w, pts[3 * i + 5], tool)
                var q = ((a + b) / 2 / step).roundToInt() * step
                if (q < step) q = step
                if (q != curW) {
                    if (cur.isNotEmpty()) out.add(Run(curW, cur.toFloatArray()))
                    curW = q; cur = ArrayList()
                }
                cur.add(pts[3 * i]); cur.add(pts[3 * i + 1]); cur.add(pts[3 * i + 3]); cur.add(pts[3 * i + 4])
            }
            if (cur.isNotEmpty()) out.add(Run(curW, cur.toFloatArray()))
            return out
        }

        fun parseColor(c: String): Int = try { Color.parseColor(if (c.isEmpty()) "#000000" else c) } catch (e: Exception) { Color.BLACK }

        fun fromJson(o: JSONObject): Stroke? {
            val id = o.optString("id"); if (id.isEmpty()) return null
            val a = o.optJSONArray("pts") ?: return null
            val pts = FloatArray(a.length() / 3 * 3) { a.optDouble(it, 0.0).toFloat() }
            return Stroke(id, o.optInt("pg", 0), o.optString("tool", "pen"), o.optString("c", "#111111"),
                o.optDouble("w", 1.0).toFloat(), pts, o.optDouble("z", 0.0), o.optLong("m", 0L),
                if (o.has("src")) o.optString("src") else null, o.optInt("d", 0) == 1)
        }
    }
}

/** An edit: strokes put on the pages, or strokes taken away. */
sealed class Op {
    class Add(val strokes: List<Stroke>) : Op()
    class Del(val ids: List<String>) : Op()

    fun toJson(): JSONObject {
        val o = JSONObject()
        when (this) {
            is Add -> { o.put("op", "add"); val a = JSONArray(); strokes.forEach { a.put(it.toJson()) }; o.put("s", a) }
            is Del -> { o.put("op", "del"); val a = JSONArray(); ids.forEach { a.put(it) }; o.put("ids", a) }
        }
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): Op? = when (o.optString("op")) {
            "add" -> {
                val a = o.optJSONArray("s") ?: JSONArray()
                Add((0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(Stroke::fromJson) })
            }
            "del" -> {
                val a = o.optJSONArray("ids") ?: JSONArray()
                Del((0 until a.length()).map { a.optString(it) })
            }
            else -> null
        }
    }
}

/** The notes of one PDF. "gone" remembers erased strokes (id -> seconds) so that another computer's
 *  copy erases them too instead of bringing them back. */
class Notes {
    val strokes = LinkedHashMap<String, Stroke>()
    val gone = HashMap<String, Long>()
    private val byPage = HashMap<Int, List<Stroke>>()

    fun page(i: Int): List<Stroke> = byPage.getOrPut(i) { strokes.values.filter { it.pg == i }.sortedBy { it.z } }

    /** Applies an edit made here, now. Returns the pages that changed. */
    fun apply(op: Op, stamp: Boolean = true): Set<Int> {
        val pages = HashSet<Int>()
        val now = System.currentTimeMillis()
        when (op) {
            is Op.Add -> for (s in op.strokes) {
                strokes[s.id]?.let { pages.add(it.pg) }
                if (stamp) s.m = now
                strokes[s.id] = s; gone.remove(s.id); pages.add(s.pg)
            }
            is Op.Del -> for (id in op.ids) {
                val s = strokes.remove(id) ?: continue
                pages.add(s.pg)
                if (stamp) gone[id] = now / 1000
            }
        }
        pages.forEach { byPage.remove(it) }
        return pages
    }

    /** Joins another copy of the same notes into this one (the rule the computers use: of a stroke
     *  changed on both sides the later change wins; an erased stroke stays erased unless it was put
     *  back after that). Returns true if anything here changed. */
    fun merge(other: Notes): Boolean {
        var changed = false
        for ((k, t) in other.gone) {
            val mine = gone[k]
            if (mine == null || t > mine) { gone[k] = t; changed = true }
        }
        for ((k, s) in other.strokes) {
            val old = strokes[k]
            if (old == null || s.m > old.m) { strokes[k] = s; changed = true }
        }
        val it = strokes.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            val g = gone[e.key] ?: continue
            if (e.value.m > g * 1000 + 999) gone.remove(e.key) else { it.remove(); changed = true }
        }
        if (changed) byPage.clear()
        return changed
    }

    /** The notes as they are now, to be made into JSON later on another thread (strokes are never changed
     *  in place: an edit puts a new one in). */
    fun snapshot(): () -> JSONObject {
        val ss = strokes.values.toList(); val gg = HashMap(gone)
        return {
            val o = JSONObject(); o.put("v", 1)
            val s = JSONObject(); ss.forEach { s.put(it.id, it.toJson()) }; o.put("strokes", s)
            val g = JSONObject(); gg.forEach { (k, t) -> g.put(k, t) }; o.put("gone", g)
            o
        }
    }

    fun toJson(): JSONObject {
        val o = JSONObject(); o.put("v", 1)
        val s = JSONObject(); strokes.values.forEach { s.put(it.id, it.toJson()) }; o.put("strokes", s)
        val g = JSONObject(); gone.forEach { (k, t) -> g.put(k, t) }; o.put("gone", g)
        return o
    }

    companion object {
        fun fromJson(o: JSONObject): Notes {
            val n = Notes()
            val s = o.optJSONObject("strokes")
            if (s != null) for (k in s.keys()) s.optJSONObject(k)?.let(Stroke::fromJson)?.let { n.strokes[it.id] = it }
            val g = o.optJSONObject("gone")
            if (g != null) for (k in g.keys()) n.gone[k] = g.optLong(k)
            return n
        }
    }
}

object Ids {
    private val cid = java.lang.Long.toString((Math.random() * 1e9).toLong(), 36)
    private var seq = 0
    fun stroke(): String = "t" + cid + java.lang.Long.toString(System.currentTimeMillis(), 36) + Integer.toString(seq++, 36)
    fun z(): Double = System.currentTimeMillis() + (seq++ % 1000) / 1000.0
}
