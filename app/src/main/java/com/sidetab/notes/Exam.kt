package com.sidetab.notes

import android.graphics.RectF
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 모의고사: what a PDF's problems are, their answers and where their solutions are. The laptop works it
 *  out (sidetab/host/exam.py from the bookmarks of a workbook, host/mock.py from any problem and solution
 *  PDFs) and the result is kept beside the PDF in `.sidetab/<name>.exam.json`, so it works without the
 *  laptop from then on. How a test went is kept apart from it, in Meta (X: marks, Y: answers given,
 *  E: the try under way, H: tries), the same on the tablet and the laptop. */
class Exam(val problems: List<Problem>) {
    /** A piece of a solution (or of a problem): part of a page (page points). */
    class Seg(val page: Int, val box: RectF)
    /** box: where the problem is on its page, if known: its ✓ button sits at the box's top right.
     *  more: where it goes on (the next column or page). group: the number of the problem whose box holds
     *  the text they share. */
    class Problem(val n: Int, val title: String, val page: Int, val y: Float, val ans: String, val sol: List<Seg>, val box: RectF? = null, val more: List<Seg> = emptyList(), val group: Int = 0) {
        val kind = kindOf(ans)
    }

    /** The problem someone looking at height y (page points) of that page is working on: the one that
     *  starts there, else the one whose solution is there, else the last one before that page. */
    fun at(page: Int, y: Float, among: List<Problem> = problems): Problem? {
        val here = among.filter { it.page == page }
        if (here.isNotEmpty()) return here.lastOrNull { it.y <= y + 40 } ?: here.first()
        among.firstOrNull { p -> p.sol.any { it.page == page && y >= it.box.top - 20 && y <= it.box.bottom + 20 } }?.let { return it }
        among.firstOrNull { p -> p.sol.any { it.page == page } }?.let { return it }
        return among.lastOrNull { it.page < page } ?: among.firstOrNull()
    }

    companion object {
        const val CIRC = "①②③④⑤⑥⑦⑧⑨⑩"
        fun file(pdf: File) = File(File(pdf.parentFile, ".sidetab"), pdf.name + ".exam.json")
        private fun oldMarks(pdf: File) = File(File(pdf.parentFile, ".sidetab"), pdf.name + ".exam.marks.json")

        private val versions = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, Long>>()
        /** When that description was last changed (ms; 0 = there is none): the later one is kept on both sides. */
        fun version(pdf: File): Long {
            val f = file(pdf)
            if (f.length() < 40) return 0
            val t = f.lastModified()
            versions[f.path]?.let { if (it.first == t) return it.second }
            val m = try { JSONObject(f.readText()).let { if ((it.optJSONArray("problems")?.length() ?: 0) == 0) 0L else maxOf(1L, it.optLong("m")) } } catch (e: Exception) { 0L }
            versions[f.path] = t to m
            return m
        }

        private fun rect(a: JSONArray, i: Int) = RectF(a.getDouble(i).toFloat(), a.getDouble(i + 1).toFloat(), a.getDouble(i + 2).toFloat(), a.getDouble(i + 3).toFloat())
        private fun segs(a: JSONArray?) = (0 until (a?.length() ?: 0)).mapNotNull { k -> a!!.optJSONArray(k)?.takeIf { it.length() == 5 }?.let { Seg(it.getInt(0), rect(it, 1)) } }

        /** The description kept for that PDF (null: none, or made for another version of the file). */
        fun load(pdf: File): Exam? = try {
            val f = file(pdf)
            if (!f.isFile) null else {
                val j = JSONObject(f.readText())
                val a = j.optJSONArray("problems")
                if (a == null || a.length() == 0 || j.optLong("size", pdf.length()) != pdf.length()) null
                else Exam((0 until a.length()).map { i ->
                    val o = a.getJSONObject(i)
                    Problem(o.getInt("n"), o.optString("title"), o.optInt("page"), o.optDouble("y", 0.0).toFloat(), o.optString("ans").trim(), segs(o.optJSONArray("sol")),
                        o.optJSONArray("box")?.takeIf { it.length() == 4 }?.let { rect(it, 0) }, segs(o.optJSONArray("more")), o.optInt("group"))
                }.sortedBy { it.n })
            }
        } catch (e: Exception) { null }

        /** Corrects a problem (a new number: adds it), or takes it out (`change` null). */
        fun fix(pdf: File, n: Int, change: ((JSONObject) -> Unit)?) {
            val f = file(pdf)
            val j = try { JSONObject(f.readText()) } catch (e: Exception) { JSONObject().put("v", 3) }
            val old = j.optJSONArray("problems") ?: JSONArray()
            val out = ArrayList<JSONObject>()
            var hit = false
            for (i in 0 until old.length()) { val o = old.getJSONObject(i); if (o.optInt("n") != n) out.add(o) else if (change != null) { change(o); out.add(o); hit = true } }
            if (!hit && change != null) out.add(JSONObject().put("n", n).put("title", "${n}번").put("page", 0).put("y", 0).put("ans", "").put("sol", JSONArray()).also(change))
            if (out.isEmpty()) return
            j.put("problems", JSONArray(out.sortedBy { it.optInt("n") })).put("size", pdf.length()).put("m", System.currentTimeMillis())
            f.parentFile?.mkdirs(); f.writeText(j.toString())
        }

        /** The pages of a test were changed here: its problems and solutions are where `to` says (-1: gone). */
        fun movePages(pdf: File, to: (Int) -> Int) {
            val f = file(pdf)
            try {
                if (f.length() < 40) return
                val j = JSONObject(f.readText()); val a = j.optJSONArray("problems") ?: return
                val out = JSONArray()
                for (i in 0 until a.length()) {
                    val o = a.getJSONObject(i); val pg = to(o.optInt("page")); if (pg < 0) continue
                    o.put("page", pg)
                    for (k in listOf("more", "sol")) o.optJSONArray(k)?.let { l -> val m = JSONArray(); for (q in 0 until l.length()) l.optJSONArray(q)?.let { s -> val np = to(s.optInt(0)); if (np >= 0) m.put(s.put(0, np)) }; o.put(k, m) }
                    out.put(o)
                }
                f.writeText(j.put("problems", out).put("size", pdf.length()).put("m", System.currentTimeMillis()).toString())
            } catch (e: Exception) { }
        }

        /** The marks as the app kept them before, one file per PDF: into Meta, once. */
        fun importMarks(store: Store) {
            val ch = HashMap<String, Any?>(); val done = ArrayList<File>(); var at = 0L
            for (it in store.list()) {
                val f = oldMarks(it.file)
                if (!f.isFile) continue
                try { val j = JSONObject(f.readText()); for (k in j.keys()) ch["X:${it.rel}#$k"] = j.getString(k); at = maxOf(at, f.lastModified()); done.add(f) } catch (e: Exception) { }
            }
            if (done.isEmpty()) return
            android.os.Handler(android.os.Looper.getMainLooper()).post { Meta.put(ch.filterKeys { Meta[it] == null }, at); for (f in done) f.renameTo(File(f.path + ".old")) }
        }

        // ---- answers (the same rules as host/mock.py)
        fun kindOf(ans: String): String {
            val a = ans.trim()
            return if (a.isEmpty()) "essay" else if (Regex("[$CIRC](\\s*[,，]?\\s*[$CIRC])*").matches(a)) "choice" else if (a.length <= 24) "short" else "essay"
        }
        private fun tidy(s: String): String {
            var t = s.trim()
            CIRC.forEachIndexed { i, c -> t = t.replace(c.toString(), " ${i + 1} ") }
            t = t.replace(Regex("(?<=\\d)\\s*번"), " ").replace('，', ',').replace('−', '-').replace('–', '-')
            return t.replace(Regex("\\s+"), " ").trim()
        }
        private fun num(s: String): Double? {
            val t = s.replace(Regex("\\s+"), "")
            Regex("([+-]?\\d+)/(\\d+)").matchEntire(t)?.let { m -> val d = m.groupValues[2].toDouble(); return if (d == 0.0) null else m.groupValues[1].toDouble() / d }
            return if (Regex("[+-]?(\\d+\\.?\\d*|\\.\\d+)").matches(t)) t.toDoubleOrNull() else null
        }
        /** right, wrong, or null: only the solution can tell */
        fun judge(given: String?, ans: String): Boolean? {
            val g = tidy(given ?: ""); val a = tidy(ans)
            if (g.isEmpty() || a.isEmpty() || kindOf(ans) == "essay") return null
            fun nums(s: String) = Regex("\\d+").findAll(s).map { it.value }.sorted().toList()
            if (kindOf(ans) == "choice") return nums(g) == nums(a)
            val x = num(g); val y = num(a)
            if (x != null && y != null) return Math.abs(x - y) < 1e-9 * maxOf(1.0, Math.abs(y))
            fun flat(s: String) = s.replace(Regex("[\\s$\\\\{}()]"), "").lowercase()
            return if (flat(g) == flat(a)) true else if (y != null) false else null
        }
    }
}
