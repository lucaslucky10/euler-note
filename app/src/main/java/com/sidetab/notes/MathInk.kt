package com.sidetab.notes

import kotlin.math.max
import kotlin.math.min

/** Reading a formula written by hand ("y = x² − 3x + 1/x", "√(x+1)", "2sin x") as text the graph
 *  card can draw, on the tablet itself.
 *
 *  A text recognizer reads lines of writing; it knows nothing of exponents or fractions. So the
 *  layout is worked out here first, from where the strokes are: a long horizontal line with writing
 *  above and below it is a fraction, a radical sign with writing under its bar a root, smaller
 *  writing raised after something an exponent. Each piece of plain writing is then read on its own
 *  (MathInk), and of everything the recognizer thinks each piece might say, the combination that is
 *  a formula the graph can read (Expr) is taken. */
object MathLayout {
    /** one stroke, in the coordinates of the pad (y down); n: its place in the order of writing */
    class S(val xs: FloatArray, val ys: FloatArray, val ts: LongArray, val n: Int) {
        val x0 = xs.minOrNull() ?: 0f; val x1 = xs.maxOrNull() ?: 0f
        val y0 = ys.minOrNull() ?: 0f; val y1 = ys.maxOrNull() ?: 0f
        val w get() = x1 - x0
        val h get() = y1 - y0
        val cx get() = (x0 + x1) / 2
        val cy get() = (y0 + y1) / 2
        /** tests: what this stroke is a part of */
        var tag: String? = null
    }

    sealed class L {
        /** plain writing on one line: read by the recognizer */
        class Ink(val strokes: List<S>) : L()
        class Frac(val num: List<L>, val den: List<L>) : L()
        class Root(val inner: List<L>) : L()
        /** an exponent: belongs to what is before it */
        class Sup(val inner: List<L>) : L()
    }

    private class Box(val strokes: List<S>, val node: L?) {
        val x0 = strokes.minOf { it.x0 }; val x1 = strokes.maxOf { it.x1 }
        val y0 = strokes.minOf { it.y0 }; val y1 = strokes.maxOf { it.y1 }
        val w get() = x1 - x0
        val h get() = y1 - y0
        val cy get() = (y0 + y1) / 2
    }

    /** the height of ordinary writing here: the middle of the strokes' heights, horizontal lines left out */
    fun refHeight(all: List<S>): Float {
        val hs = all.filter { it.h >= 0.3f * it.w }.map { it.h }.sorted()
        if (hs.isNotEmpty()) return max(hs[hs.size / 2], 1f)
        return max((all.maxOfOrNull { it.w } ?: 2f) * 0.5f, 1f)
    }

    /** a horizontal line (a minus, a fraction bar, half of "=") */
    fun hline(s: S, ref: Float): Boolean {
        if (s.w < 0.35f * ref || s.h > 0.25f * s.w) return false
        // straight: no point far from the line between its ends
        val n = s.xs.size
        val ax = s.xs[0]; val ay = s.ys[0]; val bx = s.xs[n - 1]; val by = s.ys[n - 1]
        val len = kotlin.math.hypot(bx - ax, by - ay).coerceAtLeast(1e-3f)
        for (i in 0 until n) if (kotlin.math.abs((bx - ax) * (ay - s.ys[i]) - (ax - s.xs[i]) * (by - ay)) / len > max(0.14f * s.w, 0.12f * ref)) return false
        return true
    }

    /** a radical sign written in one stroke: down into the tick, up, and a bar along the top to the right */
    fun rootSign(s: S, ref: Float): Boolean {
        if (s.w < 0.9f * ref || s.h < 0.6f * ref || s.xs.size < 6) return false
        val n = s.xs.size
        var low = 0
        for (i in 1 until n) if (s.ys[i] > s.ys[low]) low = i
        if (s.xs[low] > s.x0 + 0.45f * s.w || s.xs[0] > s.x0 + 0.4f * s.w) return false
        // after the lowest point: up to the top ...
        var top = -1
        for (i in low until n) if (s.ys[i] < s.y0 + 0.22f * s.h) { top = i; break }
        if (top < 0 || s.xs[top] > s.x0 + 0.6f * s.w) return false
        // ... and along it to the right end
        for (i in top until n) if (s.ys[i] > s.y0 + 0.3f * s.h) return false
        return s.xs[n - 1] > s.x0 + 0.75f * s.w
    }

    private fun overlap(a0: Float, a1: Float, b0: Float, b1: Float) = min(a1, b1) - max(a0, b0)

    /** does stroke s belong to the same written sign as the strokes in g ("x", "+", "=", "π", the dot of an i)? */
    private fun joins(g: List<S>, s: S, ref: Float): Boolean {
        val b = Box(g, null)
        val xo = overlap(b.x0, b.x1, s.x0, s.x1); val yo = overlap(b.y0, b.y1, s.y0, s.y1)
        val minW = max(1f, min(b.w, s.w)); val minH = max(1f, min(b.h, s.h))
        if (max(s.w, s.h) < 0.3f * ref) return xo > -0.15f * ref && yo > -0.8f * ref              // a dot
        if (g.size == 1 && hline(g[0], ref) && hline(s, ref)) return xo > 0.4f * minW && yo > -0.9f * ref   // "="
        return (xo > 0.45f * minW && yo > -0.2f * ref) || (xo > 0.15f * minW && yo > 0.4f * minH)
    }

    /** smaller writing raised after `base`: its exponent */
    private fun raised(it: Box, base: Box) =
        it.y1 < base.y0 + 0.62f * base.h && it.cy < base.y0 + 0.3f * base.h && it.h < (if (it.node != null) 2.2f else 1.3f) * base.h

    /** something an exponent can belong to: not an operator */
    private fun operand(b: Box, ref: Float) = b.node != null || (b.h >= 0.45f * ref && !b.strokes.all { hline(it, ref) })

    fun layout(all: List<S>): List<L> {
        if (all.isEmpty()) return emptyList()
        val ref = refHeight(all)
        val pool = all.toMutableList()
        val boxes = ArrayList<Box>()
        // fractions, the longest bar first (a fraction inside a fraction is read with its outer one)
        for (b in all.filter { hline(it, ref) }.sortedByDescending { it.w }) {
            if (b !in pool) continue
            val pad = b.w * 0.08f
            fun under(s: S) = s !== b && s.cx >= b.x0 - pad && s.cx <= b.x1 + pad
            // (writing that touches or crosses the bar a little still counts as above or below it)
            val up = pool.filter { under(it) && it.cy < b.cy && it.y1 < b.cy + 0.4f * ref && it.y0 > b.cy - 3.2f * ref }
            val dn = pool.filter { under(it) && it.cy > b.cy && it.y0 > b.cy - 0.4f * ref && it.y1 < b.cy + 3.2f * ref }
            if (up.isEmpty() || dn.isEmpty()) continue
            // "=": two lines of about the same length, one over the other
            fun twin(l: List<S>) = l.size == 1 && hline(l[0], ref) && l[0].w > 0.55f * b.w && l[0].w < 1.8f * b.w
            if (twin(up) || twin(dn)) continue
            if (b.w < 0.6f * max(Box(up, null).w, Box(dn, null).w)) continue
            pool.remove(b); pool.removeAll(up.toSet()); pool.removeAll(dn.toSet())
            boxes.add(Box(up + dn + b, L.Frac(layout(up), layout(dn))))
        }
        // roots
        for (r in pool.filter { rootSign(it, ref) }.sortedByDescending { it.w }) {
            if (r !in pool) continue
            val inner = pool.filter { it !== r && it.cx > r.x0 + 0.2f * r.w && it.cx < r.x1 + 0.1f * r.w && it.cy > r.y0 && it.cy < r.y1 + 0.1f * r.h }
            if (inner.isEmpty()) continue
            pool.remove(r); pool.removeAll(inner.toSet())
            boxes.add(Box(inner + r, L.Root(layout(inner))))
        }
        // the rest: written signs (strokes that go together), left to right
        val glyphs = ArrayList<MutableList<S>>()
        for (s in pool.sortedBy { it.x0 }) {
            val g = glyphs.takeLast(3).lastOrNull { joins(it, s, ref) }
            if (g != null) g.add(s) else glyphs.add(mutableListOf(s))
        }
        for (g in glyphs) boxes.add(Box(g, null))
        boxes.sortBy { it.x0 }

        // along the line: plain writing, boxes, and exponents
        val out = ArrayList<L>()
        val run = ArrayList<S>()
        fun flush() { if (run.isNotEmpty()) { out.add(L.Ink(run.sortedBy { it.n })); run.clear() } }
        var base: Box? = null
        var i = 0
        while (i < boxes.size) {
            val bx = boxes[i]
            val b = base
            if (b != null && raised(bx, b)) {
                var j = i
                val grp = ArrayList<S>()
                while (j < boxes.size && raised(boxes[j], b)) { grp.addAll(boxes[j].strokes); j++ }
                flush()
                out.add(L.Sup(layout(grp)))
                base = null; i = j
                continue
            }
            if (bx.node != null) { flush(); out.add(bx.node) } else run.addAll(bx.strokes)
            base = if (operand(bx, ref)) bx else null
            i++
        }
        flush()
        return out
    }

    /** the pieces to be read, in order */
    fun inks(ls: List<L>): List<L.Ink> = ls.flatMap {
        when (it) {
            is L.Ink -> listOf(it)
            is L.Frac -> inks(it.num) + inks(it.den)
            is L.Root -> inks(it.inner)
            is L.Sup -> inks(it.inner)
        }
    }

    private val SIMPLE = Regex("[0-9.]+|[a-zπ]|pi")
    /** wrapped in brackets unless it is one number or one letter, or already bracketed */
    fun atom(t: String): String {
        if (SIMPLE.matches(t)) return t
        if (t.startsWith("(") && t.endsWith(")")) {
            var d = 0
            for ((k, c) in t.withIndex()) { if (c == '(') d++ else if (c == ')') { d--; if (d == 0 && k < t.length - 1) return "($t)" } }
            return t
        }
        return "($t)"
    }

    /** the formula, with `pick` saying what each piece of writing reads */
    fun text(ls: List<L>, pick: (L.Ink) -> String): String {
        val parts = ls.map { l ->
            when (l) {
                is L.Ink -> pick(l)
                is L.Frac -> atom(text(l.num, pick)) + "/" + atom(text(l.den, pick))
                is L.Root -> "√(" + text(l.inner, pick) + ")"
                is L.Sup -> text(l.inner, pick)
            }
        }
        val sb = StringBuilder()
        for ((k, l) in ls.withIndex()) {
            var t = parts[k]
            if (l is L.Sup) { if (sb.isNotEmpty()) t = "^" + atom(t) }
            else if (l is L.Frac) {
                // a fraction next to something that is not + or - (2·½, ½·x, ½ squared) keeps to itself
                val before = sb.isNotEmpty() && sb.last() !in "+-*/(="
                val next = parts.getOrNull(k + 1)
                val after = next != null && (ls[k + 1] is L.Sup || next.firstOrNull()?.let { it !in "+-*/)=" } == true)
                if (before || after) t = "($t)"
            }
            sb.append(t)
        }
        return sb.toString()
    }

    private val FN = listOf("arcsin", "arccos", "arctan", "sqrt", "asin", "acos", "atan", "sinh", "cosh", "tanh", "sin", "cos", "tan", "sec", "csc", "cot", "log", "abs", "exp", "ln", "pi")
    /** what the recognizer reads for a sign that cannot be in a formula, as the sign that was meant */
    private val LIKE = mapOf(
        'X' to "x", '×' to "x", '✕' to "x", 'χ' to "x", 'E' to "e",
        'o' to "0", 'O' to "0", 'D' to "0", 'Q' to "0", '°' to "0", 'ø' to "0",
        'l' to "1", 'I' to "1", 'i' to "1", 'j' to "1", '!' to "1",
        'z' to "2", 'Z' to "2", 's' to "5", 'S' to "5", '$' to "5", 'b' to "6", 'G' to "6",
        'g' to "9", 'q' to "9", 'B' to "8", 't' to "+", 'T' to "+",
        'c' to "(", 'C' to "(", '<' to "(", '[' to "(", '{' to "(", '>' to ")", ']' to ")", '}' to ")",
        '−' to "-", '–' to "-", '—' to "-", '_' to "-", '~' to "-", '÷' to "/", '·' to "*", '•' to "*", '∙' to "*", '⋅' to "*",
        ',' to ".", '\'' to "", '"' to "", '`' to "")

    /** what one reading of a piece could mean as part of a formula, with a cost for every guess made */
    fun normalize(raw: String): List<Pair<String, Float>> {
        val s = raw.replace(" ", "")
        val lower = s.lowercase()
        val out = StringBuilder()
        var guesses = 0
        var i = 0
        while (i < s.length) {
            val fn = FN.firstOrNull { lower.startsWith(it, i) }
            if (fn != null) { out.append(fn); i += fn.length; continue }
            val c = s[i]
            val m = LIKE[c]
            if (m != null) { out.append(m); if (c.isLetter() || c in "!$°ø<>{}[]~_") guesses++ } else out.append(c)
            i++
        }
        val a = out.toString()
        val res = arrayListOf(a to 0.35f * guesses)
        if ('|' in a) res.add(a.replace('|', '1') to 0.35f * guesses + 0.3f)
        return res
    }

    /** Of what each piece might read (best first), the combinations that make a formula `ok` accepts,
     *  most likely first (at most `want`, and only those nearly as likely as the best: `window`); the
     *  first combination when none does. */
    fun choose(ls: List<L>, reads: Map<L.Ink, List<String>>, ok: (String) -> Boolean, want: Int = 4, window: Double = 1.2): List<String> {
        val pieces = inks(ls)
        if (pieces.isEmpty()) return emptyList()
        // every piece: its readings made formula-like, each with what it costs to believe it
        val opts = pieces.map { p ->
            val l = ArrayList<Pair<String, Float>>()
            (reads[p] ?: emptyList()).forEachIndexed { r, t -> for ((v, c) in normalize(t)) if (l.none { it.first == v }) l.add(v to r + c) }
            if (l.isEmpty()) l.add("" to 0f)
            l.sortedBy { it.second }
        }
        fun textOf(ix: IntArray): String { val m = HashMap<L.Ink, String>(); pieces.forEachIndexed { k, p -> m[p] = opts[k][ix[k]].first }; return text(ls) { m[it] ?: "" } }
        fun cost(ix: IntArray) = ix.indices.sumOf { opts[it][ix[it]].second.toDouble() }
        val seen = HashSet<String>()
        val q = java.util.PriorityQueue<IntArray>(compareBy { cost(it) })
        val start = IntArray(pieces.size)
        q.add(start); seen.add(start.joinToString(","))
        val found = ArrayList<String>()
        var best = -1.0
        var tries = 0
        while (q.isNotEmpty() && tries < 600 && found.size < want) {
            val ix = q.poll()!!; tries++
            val c = cost(ix)
            if (best >= 0 && c > best + window) break
            val t = textOf(ix)
            if (t !in found && ok(t)) { found.add(t); if (best < 0) best = c }
            for (k in ix.indices) if (ix[k] + 1 < opts[k].size) {
                val nx = ix.copyOf(); nx[k]++
                if (seen.add(nx.joinToString(","))) q.add(nx)
            }
        }
        return found.ifEmpty { listOf(textOf(start)) }
    }

    fun valid(t: String): Boolean = t.isNotBlank() && try { Expr.parse(t); true } catch (e: Exception) { false }
}

/** The recognizer (Google's ML Kit digital ink, English handwriting model) and the reading of a
 *  whole formula with it. Runs on the tablet; the model is downloaded once (about 20 MB). */
class MathInk {
    private val model = com.google.mlkit.vision.digitalink.DigitalInkRecognitionModel.builder(
        com.google.mlkit.vision.digitalink.DigitalInkRecognitionModelIdentifier.fromLanguageTag("en-US")!!).build()
    private var recognizer: com.google.mlkit.vision.digitalink.DigitalInkRecognizer? = null
    private val manager = com.google.mlkit.common.model.RemoteModelManager.getInstance()
    /** 0 not asked yet, 1 being downloaded, 2 ready, 3 could not be downloaded */
    var state = 0
        private set
    private val waiting = ArrayList<(Boolean) -> Unit>()

    /** makes sure the model is here (downloads it the first time); `done(ready)` on the main thread */
    fun prepare(done: (Boolean) -> Unit) {
        if (state == 2) { done(true); return }
        waiting.add(done)
        if (state == 1) return
        state = 1
        fun finish(ok: Boolean) {
            state = if (ok) 2 else 3
            if (ok && recognizer == null) recognizer = com.google.mlkit.vision.digitalink.DigitalInkRecognition.getClient(
                com.google.mlkit.vision.digitalink.DigitalInkRecognizerOptions.builder(model).build())
            val l = waiting.toList(); waiting.clear(); l.forEach { it(ok) }
        }
        manager.isModelDownloaded(model).addOnSuccessListener { have ->
            if (have) finish(true)
            else manager.download(model, com.google.mlkit.common.model.DownloadConditions.Builder().build())
                .addOnSuccessListener { finish(true) }
                .addOnFailureListener { e -> android.util.Log.w("SideTab", "handwriting model: $e"); finish(false) }
        }.addOnFailureListener { finish(false) }
    }

    /** Reads the formula in `strokes` (pad of w x h); `done(readings)` on the main thread: the likely
     *  formulas, best first (empty: nothing could be read). */
    fun read(strokes: List<MathLayout.S>, w: Float, h: Float, done: (List<String>) -> Unit) {
        val rec = recognizer
        if (rec == null || strokes.isEmpty()) { done(emptyList()); return }
        val t0 = android.os.SystemClock.uptimeMillis()
        val ls = MathLayout.layout(strokes)
        val pieces = MathLayout.inks(ls)
        if (pieces.isEmpty()) { done(emptyList()); return }
        val reads = HashMap<MathLayout.L.Ink, List<String>>()
        var left = pieces.size
        val ctx = com.google.mlkit.vision.digitalink.RecognitionContext.builder().setPreContext("")
            .setWritingArea(com.google.mlkit.vision.digitalink.WritingArea(w, h)).build()
        for (p in pieces) {
            val ink = com.google.mlkit.vision.digitalink.Ink.builder()
            for (s in p.strokes) {
                val sb = com.google.mlkit.vision.digitalink.Ink.Stroke.builder()
                for (k in s.xs.indices) sb.addPoint(com.google.mlkit.vision.digitalink.Ink.Point.create(s.xs[k], s.ys[k], s.ts[k]))
                ink.addStroke(sb.build())
            }
            rec.recognize(ink.build(), ctx)
                .addOnSuccessListener { r -> reads[p] = r.candidates.map { it.text } }
                .addOnCompleteListener {
                    if (--left == 0) {
                        val best = MathLayout.choose(ls, reads, MathLayout::valid)
                        android.util.Log.i("SideTab", "formula read in ${android.os.SystemClock.uptimeMillis() - t0} ms: ${pieces.size} pieces ${pieces.map { reads[it]?.take(3) }} -> $best")
                        done(best)
                    }
                }
        }
    }

    fun close() { recognizer?.close(); recognizer = null; if (state == 2) state = 0 }
}
