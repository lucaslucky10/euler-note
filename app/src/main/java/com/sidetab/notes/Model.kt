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
            // one buffer for the whole stroke (no boxed floats: this runs for every stroke a page shows)
            val buf = FloatArray((n - 1) * 4)
            var start = 0; var k = 0
            for (i in 0 until n - 1) {
                val a = pressureWidth(w, pts[3 * i + 2], tool); val b = pressureWidth(w, pts[3 * i + 5], tool)
                var q = ((a + b) / 2 / step).roundToInt() * step
                if (q < step) q = step
                if (q != curW) {
                    if (k > start) out.add(Run(curW, buf.copyOfRange(start, k)))
                    curW = q; start = k
                }
                buf[k++] = pts[3 * i]; buf[k++] = pts[3 * i + 1]; buf[k++] = pts[3 * i + 3]; buf[k++] = pts[3 * i + 4]
            }
            if (k > start) out.add(Run(curW, buf.copyOfRange(start, k)))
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
    /** at: when it was erased (s), set each time it is done */
    class Del(val ids: List<String>, var at: Long = 0L) : Op()

    fun toJson(): JSONObject {
        val o = JSONObject()
        when (this) {
            is Add -> { o.put("op", "add"); val a = JSONArray(); strokes.forEach { a.put(it.toJson()) }; o.put("s", a) }
            is Del -> { o.put("op", "del"); val a = JSONArray(); ids.forEach { a.put(it) }; o.put("ids", a); if (at != 0L) o.put("t", at) }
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
                Del((0 until a.length()).map { a.optString(it) }, o.optLong("t", 0L))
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
                // (put back in the second it was erased: dated after that second, or the erase would win in a merge)
                if (stamp) s.m = maxOf(now, (gone[s.id] ?: 0L) * 1000 + 1000)
                strokes[s.id] = s; gone.remove(s.id); pages.add(s.pg)
            }
            is Op.Del -> { if (stamp) op.at = now / 1000; for (id in op.ids) {
                val s = strokes.remove(id) ?: continue
                pages.add(s.pg)
                // (an erase read back from the journal after a crash: it must still beat the stroke it
                //  erased when the laptop's copy is merged, so it is dated just after that stroke)
                if (stamp) gone[id] = now / 1000 else gone[id] = maxOf(gone[id] ?: 0L, s.m / 1000 + 1, op.at)
            } }
        }
        pages.forEach { byPage.remove(it) }
        return pages
    }

    /** An edit made on the laptop. Its strokes keep the time they were changed there (so that both copies
     *  stay the same to the letter); what was changed here after that stays. Returns the pages that
     *  changed, and the edit as it was taken (null: all of it was out of date). */
    fun applyRemote(op: Op): Pair<Set<Int>, Op?> {
        val now = System.currentTimeMillis()
        val take: Op? = when (op) {
            is Op.Add -> op.strokes.filter { s ->
                if (s.m == 0L) s.m = now
                val old = strokes[s.id]; val g = gone[s.id]
                (old == null || old.m <= s.m) && (g == null || s.m > g * 1000 + 999)
            }.let { if (it.isEmpty()) null else Op.Add(it) }
            is Op.Del -> op.ids.filter { it in strokes }.let { if (it.isEmpty()) null else Op.Del(it, now / 1000) }
        }
        return if (take == null) emptySet<Int>() to null else apply(take, stamp = false) to take
    }

    /** [latest change (ms), strokes, latest erase (s), sum of the changes]: two copies with the same one are the same. */
    fun stamp(): LongArray {
        var m = 0L; var sum = 0L; var g = 0L
        for (s in strokes.values) { if (s.m > m) m = s.m; sum = (sum + s.m) % 1000000007L }
        for (t in gone.values) if (t > g) g = t
        return longArrayOf(m, strokes.size.toLong(), g, sum)
    }

    /** the pages the last merge() changed */
    var merged: Set<Int> = emptySet()
        private set

    /** Joins another copy of the same notes into this one (the rule the computers use: of a stroke
     *  changed on both sides the later change wins; an erased stroke stays erased unless it was put
     *  back after that). Returns true if anything here changed. */
    fun merge(other: Notes): Boolean {
        var changed = false
        val pages = HashSet<Int>(); merged = pages
        for ((k, t) in other.gone) {
            val mine = gone[k]
            if (mine == null || t > mine) { gone[k] = t; changed = true }
        }
        for ((k, s) in other.strokes) {
            val old = strokes[k]
            if (old == null || s.m > old.m) { strokes[k] = s; changed = true; pages.add(s.pg); if (old != null) pages.add(old.pg) }
        }
        val it = strokes.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            val g = gone[e.key] ?: continue
            if (e.value.m > g * 1000 + 999) gone.remove(e.key) else { pages.add(e.value.pg); it.remove(); changed = true }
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

    /** As snapshot(), but straight to text (NotesCodec): what is saved to disk. */
    fun snapshotText(): () -> String {
        val ss = strokes.values.toList(); val gg = HashMap(gone)
        return { NotesCodec.write(ss, gg) }
    }
    fun toText(): String = NotesCodec.write(strokes.values, gone)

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

fun sameStamp(a: LongArray, b: LongArray) = a[0] == b[0] && a[1] == b[1] && a[3] == b[3] && Math.abs(a[2] - b[2]) <= 2

object Ids {
    private val cid = java.lang.Long.toString((Math.random() * 1e9).toLong(), 36)
    private var seq = 0
    fun stroke(): String = "t" + cid + java.lang.Long.toString(System.currentTimeMillis(), 36) + Integer.toString(seq++, 36)
    fun z(): Double = System.currentTimeMillis() + (seq++ % 1000) / 1000.0
}

/** The notes file as text, fast: written with one StringBuilder and read with a streaming reader
 *  straight into FloatArrays. (org.json made an object for every number: a notebook of ~5000 strokes
 *  took over a second to open, and every save made millions of objects for the garbage collector --
 *  pauses that could land on the pen.) The format is the same JSON as Notes.toJson. */
object NotesCodec {
    fun write(strokes: Collection<Stroke>, gone: Map<String, Long>): String {
        var est = 64
        for (s in strokes) est += 140 + s.pts.size * 8
        val b = StringBuilder(est)
        b.append("{\"v\":1,\"strokes\":{")
        var first = true
        for (s in strokes) {
            if (!first) b.append(','); first = false
            str(b, s.id); b.append(':'); stroke(b, s)
        }
        b.append("},\"gone\":{")
        first = true
        for ((k, t) in gone) { if (!first) b.append(','); first = false; str(b, k); b.append(':').append(t) }
        b.append("}}")
        return b.toString()
    }

    /** One journal line (same JSON as Op.toJson). */
    fun op(o: Op): String {
        val b = StringBuilder()
        when (o) {
            is Op.Add -> { b.append("{\"op\":\"add\",\"s\":["); o.strokes.forEachIndexed { i, s -> if (i > 0) b.append(','); stroke(b, s) }; b.append("]}") }
            is Op.Del -> { b.append("{\"op\":\"del\",\"ids\":["); o.ids.forEachIndexed { i, s -> if (i > 0) b.append(','); str(b, s) }; b.append(']'); if (o.at != 0L) b.append(",\"t\":").append(o.at); b.append('}') }
        }
        return b.toString()
    }

    private fun stroke(b: StringBuilder, s: Stroke) {
        run {
            b.append("{\"id\":"); str(b, s.id)
            b.append(",\"pg\":").append(s.pg).append(",\"tool\":"); str(b, s.tool)
            b.append(",\"c\":"); str(b, s.cs)
            b.append(",\"w\":"); num(b, s.w, 10000)
            b.append(",\"pts\":[")
            val p = s.pts
            for (i in p.indices) { if (i > 0) b.append(','); num(b, p[i], 1000) }
            b.append("],\"z\":").append(s.z)
            if (s.m != 0L) b.append(",\"m\":").append(s.m)
            s.src?.let { b.append(",\"src\":"); str(b, it) }
            if (s.dash) b.append(",\"d\":1")
            b.append('}')
        }
    }

    /** v rounded to 1/scale, without trailing zeros ("12.5", "3", "-0.25") */
    private fun num(b: StringBuilder, v: Float, scale: Int) {
        if (v.isNaN() || v.isInfinite()) { b.append('0'); return }
        var r = Math.round(v.toDouble() * scale)
        if (r < 0) { b.append('-'); r = -r }
        b.append(r / scale)
        var frac = (r % scale).toInt()
        if (frac == 0) return
        b.append('.')
        var div = scale / 10
        while (frac > 0 && div > 0) { b.append(('0'.code + frac / div).toChar()); frac %= div; div /= 10 }
    }

    private fun str(b: StringBuilder, s: String) {
        b.append('"')
        for (ch in s) when {
            ch == '"' -> b.append('\\').append('"')
            ch == '\\' -> b.append('\\').append('\\')
            ch < ' ' -> b.append('\\').append('u').append(String.format("%04x", ch.code))
            else -> b.append(ch)
        }
        b.append('"')
    }

    fun read(r: java.io.Reader): Notes {
        val n = Notes()
        android.util.JsonReader(r).use { j ->
            j.isLenient = true
            j.beginObject()
            while (j.hasNext()) {
                when (j.nextName()) {
                    "strokes" -> {
                        if (j.peek() == android.util.JsonToken.BEGIN_ARRAY) {
                            j.beginArray(); while (j.hasNext()) stroke(j)?.let { n.strokes[it.id] = it }; j.endArray()
                        } else {
                            j.beginObject(); while (j.hasNext()) { j.nextName(); stroke(j)?.let { n.strokes[it.id] = it } }; j.endObject()
                        }
                    }
                    "gone" -> {
                        if (j.peek() != android.util.JsonToken.BEGIN_OBJECT) { j.skipValue(); continue }
                        j.beginObject()
                        while (j.hasNext()) { val k = j.nextName(); if (j.peek() == android.util.JsonToken.NUMBER) n.gone[k] = j.nextDouble().toLong() else j.skipValue() }
                        j.endObject()
                    }
                    else -> j.skipValue()
                }
            }
            j.endObject()
        }
        return n
    }

    private fun stroke(j: android.util.JsonReader): Stroke? {
        if (j.peek() != android.util.JsonToken.BEGIN_OBJECT) { j.skipValue(); return null }
        var id = ""; var pg = 0; var tool = "pen"; var c = "#111111"; var w = 1f; var z = 0.0; var m = 0L; var src: String? = null; var dash = false
        var pts = FloatArray(0)
        j.beginObject()
        while (j.hasNext()) {
            val name = j.nextName()
            if (j.peek() == android.util.JsonToken.NULL) { j.nextNull(); continue }
            when (name) {
                "id" -> id = j.nextString()
                "pg" -> pg = j.nextDouble().toInt()
                "tool" -> tool = j.nextString()
                "c" -> c = j.nextString()
                "w" -> w = j.nextDouble().toFloat()
                "z" -> z = j.nextDouble()
                "m" -> m = j.nextDouble().toLong()
                "src" -> src = j.nextString()
                "d" -> dash = j.nextDouble().toInt() == 1
                "pts" -> {
                    var a = FloatArray(96); var k = 0
                    j.beginArray()
                    while (j.hasNext()) {
                        if (k == a.size) a = a.copyOf(a.size * 2)
                        a[k++] = if (j.peek() == android.util.JsonToken.NUMBER) j.nextDouble().toFloat() else { j.skipValue(); 0f }
                    }
                    j.endArray()
                    pts = a.copyOf(k / 3 * 3)
                }
                else -> j.skipValue()
            }
        }
        j.endObject()
        if (id.isEmpty()) return null
        return Stroke(id, pg, tool, c, w, pts, z, m, src, dash)
    }
}

/** A hand-made reader for notes files (the JSON NotesCodec / Notes.toJson write): one pass over the
 *  characters, numbers parsed by hand straight into FloatArrays -- several times faster than a general
 *  JSON reader (a notebook of ~5000 strokes opened in over a second before). Anything unexpected
 *  throws, and the caller falls back on the general reader. */
class FastNotesReader(private val s: CharArray, private val n: Int = s.size) {
    private var i = 0

    fun read(): Notes {
        val out = Notes()
        ws(); expect('{')
        ws()
        if (peek() == '}') { i++; return out }
        while (true) {
            ws(); val key = str(); ws(); expect(':'); ws()
            when (key) {
                "strokes" -> {
                    expect('{'); ws()
                    if (peek() == '}') i++ else while (true) {
                        ws(); str(); ws(); expect(':'); ws()
                        stroke()?.let { out.strokes[it.id] = it }
                        ws(); if (next() == '}') break
                    }
                }
                "gone" -> {
                    expect('{'); ws()
                    if (peek() == '}') i++ else while (true) {
                        ws(); val k = str(); ws(); expect(':'); ws()
                        out.gone[k] = number().toLong()
                        ws(); if (next() == '}') break
                    }
                }
                else -> skip()
            }
            ws(); if (next() == '}') break
        }
        return out
    }

    private fun stroke(): Stroke? {
        expect('{')
        var id = ""; var pg = 0; var tool = "pen"; var c = "#111111"; var w = 1f; var z = 0.0; var m = 0L; var src: String? = null; var dash = false
        var pts = FloatArray(0)
        ws()
        if (peek() == '}') { i++; return null }
        while (true) {
            ws(); val key = str(); ws(); expect(':'); ws()
            if (peek() == 'n') { i += 4 }          // null
            else when (key) {
                "id" -> id = str()
                "pg" -> pg = number().toInt()
                "tool" -> tool = str()
                "c" -> c = str()
                "w" -> w = number().toFloat()
                "z" -> z = number()
                "m" -> m = number().toLong()
                "src" -> src = str()
                "d" -> dash = number().toInt() == 1
                "pts" -> {
                    expect('['); ws()
                    var a = FloatArray(96); var k = 0
                    if (peek() == ']') i++ else while (true) {
                        ws()
                        if (k == a.size) a = a.copyOf(a.size * 2)
                        a[k++] = number().toFloat()
                        ws(); if (next() == ']') break
                    }
                    pts = a.copyOf(k / 3 * 3)
                }
                else -> skip()
            }
            ws(); if (next() == '}') break
        }
        if (id.isEmpty()) return null
        return Stroke(id, pg, tool, c, w, pts, z, m, src, dash)
    }

    private fun peek(): Char { if (i >= n) throw IllegalStateException("end"); return s[i] }
    private fun next(): Char { if (i >= n) throw IllegalStateException("end"); return s[i++] }
    private fun expect(ch: Char) { if (next() != ch) throw IllegalStateException("expected $ch at $i") }
    private fun ws() { while (i < n && s[i] <= ' ') i++ }

    private fun str(): String {
        expect('"')
        val start = i
        while (i < n && s[i] != '"' && s[i] != '\\') i++
        if (i < n && s[i] == '"') { val r = String(s, start, i - start); i++; return r }
        val b = StringBuilder().append(s, start, i - start)
        while (true) {
            val ch = next()
            if (ch == '"') break
            if (ch != '\\') { b.append(ch); continue }
            when (val e = next()) {
                'n' -> b.append('\n'); 't' -> b.append('\t'); 'r' -> b.append('\r'); 'b' -> b.append('\b'); 'f' -> b.append('\u000c')
                'u' -> { b.append(String(s, i, 4).toInt(16).toChar()); i += 4 }
                else -> b.append(e)
            }
        }
        return b.toString()
    }

    private fun number(): Double {
        var neg = false
        if (peek() == '-') { neg = true; i++ }
        var mant = 0L; var digits = 0; var exp = 0
        while (i < n && s[i] in '0'..'9') { if (digits < 18) { mant = mant * 10 + (s[i] - '0'); digits++ } else exp++; i++ }
        if (i < n && s[i] == '.') {
            i++
            while (i < n && s[i] in '0'..'9') { if (digits < 18) { mant = mant * 10 + (s[i] - '0'); digits++; exp-- }; i++ }
        }
        if (i < n && (s[i] == 'e' || s[i] == 'E')) {
            i++
            var eneg = false
            if (s[i] == '+') i++ else if (s[i] == '-') { eneg = true; i++ }
            var e = 0
            while (i < n && s[i] in '0'..'9') { e = e * 10 + (s[i] - '0'); i++ }
            exp += if (eneg) -e else e
        }
        if (digits == 0) throw IllegalStateException("number at $i")
        var v = mant.toDouble()
        if (exp > 0) v *= pow10(exp) else if (exp < 0) v /= pow10(-exp)
        return if (neg) -v else v
    }

    private fun skip() {
        when (peek()) {
            '"' -> str()
            '{' -> { i++; ws(); if (peek() == '}') { i++; return }; while (true) { ws(); str(); ws(); expect(':'); ws(); skip(); ws(); if (next() == '}') break } }
            '[' -> { i++; ws(); if (peek() == ']') { i++; return }; while (true) { ws(); skip(); ws(); if (next() == ']') break } }
            't' -> i += 4
            'f' -> i += 5
            'n' -> i += 4
            else -> number()
        }
    }

    companion object {
        private val P = DoubleArray(23) { Math.pow(10.0, it.toDouble()) }
        private fun pow10(e: Int) = if (e < P.size) P[e] else Math.pow(10.0, e.toDouble())
    }
}
