package com.sidetab.notes

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A function of x typed as text ("x^2 - 3x + 2", "2sin(x)", "|x| / (x-1)"), ready to evaluate.
 *  Everything is worked out here on the tablet: no computer and no AI is asked. */
class Expr private constructor(private val root: Node, val text: String) {
    fun at(x: Double): Double = try { root.ev(x) } catch (e: Throwable) { Double.NaN }

    private abstract class Node { abstract fun ev(x: Double): Double }
    private class Num(val v: Double) : Node() { override fun ev(x: Double) = v }
    private object X : Node() { override fun ev(x: Double) = x }
    private class Neg(val a: Node) : Node() { override fun ev(x: Double) = -a.ev(x) }
    private class Bin(val op: Char, val a: Node, val b: Node) : Node() {
        override fun ev(x: Double): Double {
            val p = a.ev(x); val q = b.ev(x)
            return when (op) {
                '+' -> p + q; '-' -> p - q; '*' -> p * q; '/' -> p / q
                else -> pow(p, q)
            }
        }
    }
    private class Fn(val f: (Double) -> Double, val a: Node) : Node() { override fun ev(x: Double) = f(a.ev(x)) }

    class Bad(msg: String) : Exception(msg)

    private class Parser(val s: String) {
        var i = 0
        fun peek(): Char = if (i < s.length) s[i] else '\u0000'
        fun parse(): Node {
            val n = sum()
            if (i < s.length) throw Bad(if (peek() == ')') "닫는 괄호가 더 많아요" else "'${peek()}' 을(를) 읽을 수 없어요")
            return n
        }
        fun sum(): Node {
            var n = product()
            while (true) {
                val c = peek()
                if (c == '+' || c == '-') { i++; n = Bin(c, n, product()) } else return n
            }
        }
        fun product(): Node {
            var n = unary()
            while (true) {
                val c = peek()
                if (c == '*' || c == '/') { i++; n = Bin(c, n, unary()) }
                // 2x, x(x+1), 2sin(x), (x+1)(x-1): written next to each other means times
                else if (c == '(' || c == '|' && !closingBar || c.isLetter() || c.isDigit() || c == '.') n = Bin('*', n, power())
                else return n
            }
        }
        fun unary(): Node {
            if (peek() == '-') { i++; return Neg(unary()) }
            if (peek() == '+') { i++; return unary() }
            return power()
        }
        fun power(): Node {
            val base = atom()
            if (peek() == '^') {
                i++
                val e = if (peek() == '-') { i++; Neg(powerOperand()) } else powerOperand()
                return Bin('^', base, e)
            }
            return base
        }
        fun powerOperand(): Node { val b = atom(); return if (peek() == '^') { i++; Bin('^', b, powerOperand()) } else b }
        var bars = 0
        var closingBar = false
        fun atom(): Node {
            val c = peek()
            if (c == '(') {
                i++
                val keep = closingBar; closingBar = false
                val n = sum()
                closingBar = keep
                if (peek() != ')') throw Bad("괄호가 닫히지 않았어요")
                i++; return n
            }
            if (c == '|') {
                i++; bars++
                val keep = closingBar; closingBar = true
                val n = sum()
                closingBar = keep
                if (peek() != '|') throw Bad("절댓값 기호 | 가 닫히지 않았어요")
                i++; bars--; return Fn({ abs(it) }, n)
            }
            if (c.isDigit() || c == '.') {
                val st = i
                while (peek().isDigit() || peek() == '.') i++
                return Num(s.substring(st, i).toDoubleOrNull() ?: throw Bad("숫자를 읽을 수 없어요"))
            }
            if (c.isLetter()) {
                val st = i
                while (peek().isLetter()) i++
                var word = s.substring(st, i)
                // the longest function name at the start; the rest is read again (so "xsin(x)" and "pix" work)
                val name = NAMES.firstOrNull { word.startsWith(it) }
                if (name == null) {
                    i = st + 1
                    return when (word[0]) {
                        'x' -> X
                        'e' -> Num(Math.E)
                        else -> throw Bad("'$word' 은(는) 모르는 이름이에요 (변수는 x 하나만 써요)")
                    }
                }
                i = st + name.length
                word = name
                if (word == "pi") return Num(Math.PI)
                val f = FUNCS[word]!!
                // log2(x), log10(x)
                if (word == "log" && peek().isDigit()) {
                    val b0 = i
                    while (peek().isDigit()) i++
                    val base = s.substring(b0, i).toDouble()
                    val arg = fnArg()
                    return Fn({ Math.log(it) / Math.log(base) }, arg)
                }
                // sin^2(x)
                if (peek() == '^') {
                    i++
                    val e = if (peek() == '-') { i++; Neg(atom()) } else atom()
                    return Bin('^', Fn(f, fnArg()), e)
                }
                return Fn(f, fnArg())
            }
            if (c == '\u0000') throw Bad("식이 끝나지 않았어요")
            throw Bad("'$c' 을(를) 읽을 수 없어요")
        }
        /** sin(x) or, without brackets, the next piece: sin x, sin 2x */
        fun fnArg(): Node {
            if (peek() == '(') return atom()
            var n = power()
            while (peek().isLetter() && NAMES.none { s.startsWith(it, i) } || peek().isDigit()) n = Bin('*', n, power())
            return n
        }
    }

    companion object {
        private val FUNCS: Map<String, (Double) -> Double> = mapOf(
            "sin" to { v -> Math.sin(v) }, "cos" to { v -> Math.cos(v) }, "tan" to { v -> Math.tan(v) },
            "asin" to { v -> Math.asin(v) }, "acos" to { v -> Math.acos(v) }, "atan" to { v -> Math.atan(v) },
            "arcsin" to { v -> Math.asin(v) }, "arccos" to { v -> Math.acos(v) }, "arctan" to { v -> Math.atan(v) },
            "sinh" to { v -> Math.sinh(v) }, "cosh" to { v -> Math.cosh(v) }, "tanh" to { v -> Math.tanh(v) },
            "sec" to { v -> 1 / Math.cos(v) }, "csc" to { v -> 1 / Math.sin(v) }, "cot" to { v -> 1 / Math.tan(v) },
            "sqrt" to { v -> Math.sqrt(v) }, "cbrt" to { v -> Math.cbrt(v) }, "abs" to { v -> abs(v) },
            "ln" to { v -> Math.log(v) }, "log" to { v -> Math.log10(v) }, "exp" to { v -> Math.exp(v) },
            "floor" to { v -> Math.floor(v) }, "ceil" to { v -> Math.ceil(v) }, "sign" to { v -> Math.signum(v) },
            "pi" to { v -> v })
        private val NAMES = FUNCS.keys.sortedByDescending { it.length }

        private fun pow(p: Double, q: Double): Double {
            if (p < 0 && q != Math.rint(q)) {
                // (-8)^(1/3): a negative number to a fraction with an odd denominator has a real value
                for (d in 3..9 step 2) { val n = q * d; if (abs(n - Math.rint(n)) < 1e-9) { val r = Math.pow(-p, q); return if (Math.rint(n).toLong() % 2 == 0L) r else -r } }
                return Double.NaN
            }
            return Math.pow(p, q)
        }

        /** Reads what was typed; throws Bad (with a Korean message) when it is not a function of x. */
        fun parse(raw: String): Expr {
            var s = raw.trim()
            // "y = ...", "f(x) = ...": only the right side counts
            val eq = s.lastIndexOf('=')
            if (eq >= 0) s = s.substring(eq + 1)
            s = s.lowercase()
                .replace("×", "*").replace("·", "*").replace("⋅", "*").replace("÷", "/").replace("−", "-").replace("–", "-")
                .replace("π", "pi").replace("√", "sqrt").replace("²", "^2").replace("³", "^3")
                .replace("**", "^").replace(" ", "").replace("\t", "").replace("{", "(").replace("}", ")").replace("[", "(").replace("]", ")")
            if (s.isEmpty()) throw Bad("식을 적어 주세요")
            // sqrt2 / √x without brackets takes the next piece: handled by fnArg
            return Expr(Parser(s).parse(), raw.trim())
        }
    }
}

/** What is worth marking on a graph: where it crosses the axes and where it turns. */
object Analyze {
    class Pt(val x: Double, val y: Double, val kind: String, val fn: Int, val fn2: Int = -1)

    private fun ok(v: Double) = !v.isNaN() && !v.isInfinite()

    private fun bisect(f: (Double) -> Double, a0: Double, b0: Double): Double? {
        var a = a0; var b = b0
        var fa = f(a); var fb = f(b)
        if (!ok(fa) || !ok(fb)) return null
        if (fa == 0.0) return a
        if (fb == 0.0) return b
        if (fa * fb > 0) return null
        repeat(70) {
            val m = (a + b) / 2; val fm = f(m)
            if (!ok(fm)) return null
            if (fa * fm <= 0) { b = m; fb = fm } else { a = m; fa = fm }
        }
        val x = (a + b) / 2
        // a jump from one side of zero to the other (1/x, tan x) is not a zero
        val w = b0 - a0
        if (abs(f(x)) > 1e-6 * max(1.0, abs(f(a0)) + abs(f(b0))) && abs(f(x - w * 1e-7) - f(x + w * 1e-7)) > 1e-3) return null
        return x
    }

    private fun clean(v: Double): Double {
        // the searches stop within about 1e-8 of the true place: a value that close to a round one is it
        val r = Math.rint(v * 1e5) / 1e5
        return if (abs(v - r) < 5e-7 * max(1.0, abs(v))) (if (r == 0.0) 0.0 else r) else v
    }

    /** Zeros of f between x0 and x1 (also the ones where the curve only touches the axis). */
    fun zeros(f: (Double) -> Double, x0: Double, x1: Double, n: Int = 1600): List<Double> {
        val out = ArrayList<Double>()
        val h = (x1 - x0) / n
        var px = x0; var py = f(px)
        var ppy = Double.NaN
        for (k in 1..n) {
            val x = x0 + h * k; val y = f(x)
            if (ok(py) && ok(y)) {
                if (py == 0.0) out.add(px)
                else if (py * y < 0) bisect(f, px, x)?.let { out.add(it) }
                else if (ok(ppy) && abs(py) < abs(ppy) && abs(py) <= abs(y) && abs(py) < 1e-2 * max(1.0, abs(ppy) + abs(y))) {
                    // a dip towards zero without crossing: look for the lowest point of |f|
                    val m = minimize({ v -> abs(f(v)) }, px - h, x)
                    if (abs(f(m)) < 1e-7) out.add(m)
                }
            }
            ppy = py; px = x; py = y
        }
        if (ok(py) && py == 0.0) out.add(px)
        return dedupe(out.map { clean(it) }, h * 0.5)
    }

    private fun minimize(g: (Double) -> Double, a0: Double, b0: Double): Double {
        var a = a0; var b = b0
        val r = 0.6180339887498949
        var c = b - r * (b - a); var d = a + r * (b - a)
        var gc = g(c); var gd = g(d)
        repeat(80) {
            if (gc < gd) { b = d; d = c; gd = gc; c = b - r * (b - a); gc = g(c) }
            else { a = c; c = d; gc = gd; d = a + r * (b - a); gd = g(d) }
        }
        return (a + b) / 2
    }

    private fun dedupe(xs: List<Double>, tol: Double): List<Double> {
        val out = ArrayList<Double>()
        for (x in xs.sorted()) if (out.isEmpty() || abs(x - out.last()) > tol) out.add(x)
        return out
    }

    /** Turning points between x0 and x1: (x, true = a peak, false = a valley). */
    fun turns(f: (Double) -> Double, x0: Double, x1: Double, n: Int = 1600): List<Pair<Double, Boolean>> {
        val out = ArrayList<Pair<Double, Boolean>>()
        val h = (x1 - x0) / n
        var a = f(x0); var b = f(x0 + h)
        for (k in 2..n) {
            val x = x0 + h * k; val c = f(x)
            if (ok(a) && ok(b) && ok(c)) {
                val up = b > a && b > c; val down = b < a && b < c
                if (up || down) {
                    val xm = if (up) minimize({ v -> -f(v) }, x - 2 * h, x) else minimize(f, x - 2 * h, x)
                    val ym = f(xm)
                    // a real turn is smooth around its tip; a break (jump, pole) is not
                    val e = h * 1e-3
                    val l = f(xm - e); val r = f(xm + e)
                    if (ok(ym) && ok(l) && ok(r) && abs(ym) <= 4 * max(abs(a), max(abs(b), abs(c))) + 1e-9 && abs(l - ym) < 1e-3 * max(1.0, abs(ym)) + abs(b - a) && abs(r - ym) < 1e-3 * max(1.0, abs(ym)) + abs(b - c)
                        && xm > x0 + h * 0.5 && xm < x1 - h * 0.5) out.add(clean(xm) to up)
                }
            }
            a = b; b = c
        }
        val seen = ArrayList<Pair<Double, Boolean>>()
        for (p in out.sortedBy { it.first }) if (seen.isEmpty() || abs(p.first - seen.last().first) > h * 0.5) seen.add(p)
        // a flat stretch (a constant) has no turning points
        return if (seen.size > 60) emptyList() else seen
    }

    /** All marked points of these functions in the window x0..x1. */
    fun points(fs: List<Expr?>, x0: Double, x1: Double): List<Pt> {
        val out = ArrayList<Pt>()
        for ((i, f) in fs.withIndex()) {
            f ?: continue
            val g = { x: Double -> f.at(x) }
            val zs = zeros(g, x0, x1)
            if (zs.size <= 40) for (z in zs) out.add(Pt(z, 0.0, "zero", i))
            val y0 = f.at(0.0)
            val ts = turns(g, x0, x1)
            // the y-intercept gets a dot of its own unless a zero or a turning point is already there
            if (0.0 in x0..x1 && ok(y0) && zs.none { abs(it) < 1e-9 } && ts.none { abs(it.first) < 1e-9 }) out.add(Pt(0.0, clean(y0), "yint", i))
            for ((x, up) in ts) out.add(Pt(x, clean(f.at(x)), if (up) "max" else "min", i))
        }
        for (i in fs.indices) for (j in i + 1 until fs.size) {
            val a = fs[i] ?: continue; val b = fs[j] ?: continue
            val xs = zeros({ x -> a.at(x) - b.at(x) }, x0, x1)
            if (xs.size <= 40) for (x in xs) out.add(Pt(x, clean(a.at(x)), "cross", i, j))
        }
        return out
    }

    /** 1.5, -0.25, 3.142 : short, without a trailing ".0" */
    fun num(v: Double): String {
        if (!ok(v)) return "?"
        val a = abs(v)
        if (a != 0.0 && (a >= 1e6 || a < 1e-4)) return String.format("%.3g", v).replace("e+0", "e").replace("e-0", "e-").replace("-", "−")
        var s = String.format(if (a >= 100) "%.2f" else "%.4f", v)
        if (s.contains('.')) s = s.trimEnd('0').trimEnd('.')
        if (s == "-0") s = "0"
        return s.replace("-", "−")
    }

    fun minOf3(a: Double, b: Double, c: Double) = min(a, min(b, c))
}
