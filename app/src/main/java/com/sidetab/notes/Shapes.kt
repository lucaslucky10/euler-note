package com.sidetab.notes

import android.graphics.RectF
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlin.math.sin

/** "Draw and hold": a rough line, circle / ellipse or rectangle becomes a clean one (the same rules
 *  as the web app). Shapes are ordinary strokes, so eraser, lasso, undo and export need nothing special. */
object Shapes {
    private const val P = 0.5f

    fun rect(x0: Float, y0: Float, x1: Float, y1: Float) = floatArrayOf(x0, y0, P, x1, y0, P, x1, y1, P, x0, y1, P, x0, y0, P)
    fun ellipse(x0: Float, y0: Float, x1: Float, y1: Float): FloatArray {
        val cx = (x0 + x1) / 2; val cy = (y0 + y1) / 2; val rx = abs(x1 - x0) / 2; val ry = abs(y1 - y0) / 2
        val n = ((rx + ry) * 3f).roundToInt().coerceIn(72, 360)       // about one point per page unit, never fewer than 72
        val out = FloatArray((n + 1) * 3)
        for (i in 0..n) { val t = i.toFloat() / n * 2 * PI.toFloat(); out[3 * i] = cx + rx * cos(t); out[3 * i + 1] = cy + ry * sin(t); out[3 * i + 2] = P }
        return out
    }
    /** The end of a line from (ax, ay), pulled onto horizontal / vertical / 45 degrees when it is within `tol` degrees. */
    fun snapLine(ax: Float, ay: Float, bx: Float, by: Float, tol: Float = 4f): FloatArray {
        val dx = bx - ax; val dy = by - ay; val l = hypot(dx, dy)
        if (l < 1) return floatArrayOf(bx, by)
        val ang = atan2(dy, dx); val step = PI.toFloat() / 4; val near = (ang / step).roundToInt() * step
        if (abs(ang - near) > tol * PI.toFloat() / 180) return floatArrayOf(bx, by)
        return floatArrayOf(ax + l * cos(near), ay + l * sin(near))
    }

    /** The clean shape for a hand-drawn stroke, or null: a straight line, or for a closed stroke a
     *  triangle, a rectangle (also a tilted one), another four-sided shape, a circle or an ellipse.
     *
     *  Closed strokes: the loop is cut where its two ends meet (the ends may overshoot or stop a
     *  little short), its corners are found, a straight line is fitted to the writing between two
     *  corners and neighbouring lines are intersected, so rounded or wobbly corners still give exact
     *  ones. Whether it is a polygon or an ellipse is decided by which of the two fits the stroke better. */
    fun recognize(pts: List<Float>): FloatArray? {
        val n = pts.size / 3
        if (n < 6) return null
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE; var len = 0f
        val cum = FloatArray(n)
        for (i in 0 until n) {
            val x = pts[3 * i]; val y = pts[3 * i + 1]
            x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y)
            if (i > 0) len += hypot(x - pts[3 * i - 3], y - pts[3 * i - 2])
            cum[i] = len
        }
        val diag = hypot(x1 - x0, y1 - y0)
        if (diag < 12) return null
        val ax = pts[0]; val ay = pts[1]; val bx = pts[3 * n - 3]; val by = pts[3 * n - 2]; val chord = hypot(bx - ax, by - ay)
        if (chord > 0.85f * len) {
            var dev = 0f
            for (i in 1 until n - 1) dev = max(dev, abs((bx - ax) * (ay - pts[3 * i + 1]) - (ax - pts[3 * i]) * (by - ay)) / chord)
            if (dev < max(1.5f, chord * 0.06f)) { val e = snapLine(ax, ay, bx, by); return floatArrayOf(ax, ay, P, e[0], e[1], P) }
        }
        if (len < 1.9f * max(x1 - x0, y1 - y0) || min(x1 - x0, y1 - y0) < 5) return null
        // ---- where the loop closes: the nearest pair of (a point of the first fifth, a point of the last fifth)
        var bi = 0; var bj = n - 1; var best = Float.MAX_VALUE
        var i = 0
        while (i < n && cum[i] <= 0.2f * len) {
            var j = n - 1
            while (j > i && cum[j] >= 0.8f * len) {
                val d = hypot(pts[3 * i] - pts[3 * j], pts[3 * i + 1] - pts[3 * j + 1]) + 0.12f * (cum[i] + len - cum[j])   // prefers cutting little off
                if (d < best) { best = d; bi = i; bj = j }
                j--
            }
            i++
        }
        if (hypot(pts[3 * bi] - pts[3 * bj], pts[3 * bi + 1] - pts[3 * bj + 1]) > 0.22f * diag) return null
        val q = resampleClosed(pts, bi, bj, 96)
        val m = q.size / 2
        x0 = Float.MAX_VALUE; y0 = Float.MAX_VALUE; x1 = -Float.MAX_VALUE; y1 = -Float.MAX_VALUE
        for (k in 0 until m) { x0 = min(x0, q[2 * k]); x1 = max(x1, q[2 * k]); y0 = min(y0, q[2 * k + 1]); y1 = max(y1, q[2 * k + 1]) }
        val w = x1 - x0; val h = y1 - y0
        if (w < 5 || h < 5) return null
        val cx = (x0 + x1) / 2; val cy = (y0 + y1) / 2; val rx = w / 2; val ry = h / 2
        var eErr = 0f
        for (k in 0 until m) eErr += abs(hypot((q[2 * k] - cx) / rx, (q[2 * k + 1] - cy) / ry) - 1)
        eErr /= m
        val poly = polygon(q, hypot(w, h))
        var pErr = Float.MAX_VALUE
        if (poly != null) {
            var s = 0f
            val pc = poly.size / 2
            for (k in 0 until m) {
                var d = Float.MAX_VALUE
                for (e in 0 until pc) { val f = (e + 1) % pc; d = min(d, segDist(q[2 * k], q[2 * k + 1], poly[2 * e], poly[2 * e + 1], poly[2 * f], poly[2 * f + 1])) }
                s += d
            }
            pErr = s / m / ((rx + ry) / 2)
            if (pErr < 0.11f && pErr < eErr * 0.9f) return tidy(poly)
        }
        if (eErr < 0.14f) {
            if (abs(w - h) < 0.14f * max(w, h)) { val r = (w + h) / 4; return ellipse(cx - r, cy - r, cx + r, cy + r) }
            return ellipse(x0, y0, x1, y1)
        }
        if (poly != null && pErr < 0.13f) return tidy(poly)
        return null
    }

    private fun segDist(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax; val dy = by - ay; val l2 = dx * dx + dy * dy
        if (l2 < 1e-9f) return hypot(px - ax, py - ay)
        val t = (((px - ax) * dx + (py - ay) * dy) / l2).coerceIn(0f, 1f)
        return hypot(px - (ax + dx * t), py - (ay + dy * t))
    }

    /** Points a to b of pts (x, y, pressure ...) as a closed loop of `count` evenly spaced points (x, y ...). */
    private fun resampleClosed(pts: List<Float>, a: Int, b: Int, count: Int): FloatArray {
        val k = b - a + 1
        val xs = FloatArray(k + 1); val ys = FloatArray(k + 1)
        for (i in 0 until k) { xs[i] = pts[3 * (a + i)]; ys[i] = pts[3 * (a + i) + 1] }
        xs[k] = xs[0]; ys[k] = ys[0]
        var total = 0f
        for (i in 0 until k) total += hypot(xs[i + 1] - xs[i], ys[i + 1] - ys[i])
        val out = FloatArray(count * 2)
        val step = total / count
        var seg = 0; var segStart = 0f; var segLen = hypot(xs[1] - xs[0], ys[1] - ys[0])
        for (c in 0 until count) {
            val t = c * step
            while (seg < k - 1 && segStart + segLen < t) { segStart += segLen; seg++; segLen = hypot(xs[seg + 1] - xs[seg], ys[seg + 1] - ys[seg]) }
            val f = if (segLen < 1e-6f) 0f else ((t - segStart) / segLen).coerceIn(0f, 1f)
            out[2 * c] = xs[seg] + (xs[seg + 1] - xs[seg]) * f; out[2 * c + 1] = ys[seg] + (ys[seg + 1] - ys[seg]) * f
        }
        return out
    }

    /** The 3 or 4 corners of the closed loop q (x, y ...), or null when it has another number of them. */
    private fun polygon(q: FloatArray, diag: Float): FloatArray? {
        val m = q.size / 2
        fun X(i: Int) = q[2 * (((i % m) + m) % m)]
        fun Y(i: Int) = q[2 * (((i % m) + m) % m) + 1]
        var mx = 0f; var my = 0f
        for (i in 0 until m) { mx += X(i); my += Y(i) }
        mx /= m; my /= m
        var i0 = 0; var far = -1f
        for (i in 0 until m) { val d = hypot(X(i) - mx, Y(i) - my); if (d > far) { far = d; i0 = i } }
        var i1 = i0; far = -1f
        for (i in 0 until m) { val d = hypot(X(i) - X(i0), Y(i) - Y(i0)); if (d > far) { far = d; i1 = i } }
        val keep = BooleanArray(m); keep[i0] = true; keep[i1] = true
        val eps = 0.05f * diag
        val stack = ArrayList<IntArray>()
        stack.add(intArrayOf(i0, if (i1 > i0) i1 else i1 + m)); stack.add(intArrayOf(i1, if (i0 > i1) i0 else i0 + m))
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeAt(stack.size - 1)
            if (b - a < 2) continue
            val ax = X(a); val ay = Y(a); val bx = X(b); val by = Y(b)
            var worst = -1f; var wi = -1
            for (i in a + 1 until b) { val d = segDist(X(i), Y(i), ax, ay, bx, by); if (d > worst) { worst = d; wi = i } }
            if (worst > eps) { keep[((wi % m) + m) % m] = true; stack.add(intArrayOf(a, wi)); stack.add(intArrayOf(wi, b)) }
        }
        val idx = ArrayList<Int>()
        for (i in 0 until m) if (keep[i]) idx.add(i)
        fun angleAt(k: Int): Float {      // interior angle at corner k, degrees
            val c = idx.size
            val p = idx[(k + c - 1) % c]; val o = idx[k]; val nx = idx[(k + 1) % c]
            val ux = X(p) - X(o); val uy = Y(p) - Y(o); val vx = X(nx) - X(o); val vy = Y(nx) - Y(o)
            val den = hypot(ux, uy) * hypot(vx, vy)
            if (den < 1e-6f) return 180f
            return Math.toDegrees(kotlin.math.acos(((ux * vx + uy * vy) / den).coerceIn(-1f, 1f)).toDouble()).toFloat()
        }
        // corners that are not corners: two close together (a rounded corner), or one on a nearly straight side
        while (idx.size > 3) {
            val c = idx.size
            var se = -1; var sl = Float.MAX_VALUE
            for (k in 0 until c) { val a = idx[k]; val b = idx[(k + 1) % c]; val l = hypot(X(a) - X(b), Y(a) - Y(b)); if (l < sl) { sl = l; se = k } }
            if (sl < 0.14f * diag) { idx.removeAt(if (angleAt(se) > angleAt((se + 1) % c)) se else (se + 1) % c); continue }
            var wk = -1; var wa = 0f
            for (k in 0 until c) { val a = angleAt(k); if (a > wa) { wa = a; wk = k } }
            if (wa > 150f || c > 4 && wa > 128f) { idx.removeAt(wk); continue }
            break
        }
        val c = idx.size
        if (c != 3 && c != 4) return null
        for (k in 0 until c) if (angleAt(k) > 163f || angleAt(k) < 12f) return null
        // a line through the writing of each side (its middle part, away from the corners)
        val lx = FloatArray(c); val ly = FloatArray(c); val dx = FloatArray(c); val dy = FloatArray(c)
        for (k in 0 until c) {
            val a = idx[k]; var b = idx[(k + 1) % c]; if (b <= a) b += m
            val trim = max(1, ((b - a) * 0.18f).toInt())
            var from = a + trim; var to = b - trim
            if (to - from < 1) { from = a; to = b }
            var sx = 0f; var sy = 0f; val cnt = to - from + 1
            for (i in from..to) { sx += X(i); sy += Y(i) }
            sx /= cnt; sy /= cnt
            var sxx = 0f; var sxy = 0f; var syy = 0f
            for (i in from..to) { val ex = X(i) - sx; val ey = Y(i) - sy; sxx += ex * ex; sxy += ex * ey; syy += ey * ey }
            val th = 0.5f * atan2(2 * sxy, sxx - syy)
            lx[k] = sx; ly[k] = sy; dx[k] = cos(th); dy[k] = sin(th)
        }
        val out = FloatArray(c * 2)
        for (k in 0 until c) {
            val p = (k + c - 1) % c                      // corner k = side p meets side k
            val cr = dx[p] * dy[k] - dy[p] * dx[k]
            var vx = X(idx[k]); var vy = Y(idx[k])
            if (abs(cr) > 0.2f) {
                val t = ((lx[k] - lx[p]) * dy[k] - (ly[k] - ly[p]) * dx[k]) / cr
                val ix = lx[p] + dx[p] * t; val iy = ly[p] + dy[p] * t
                if (hypot(ix - vx, iy - vy) < 0.2f * diag) { vx = ix; vy = iy }
            }
            out[2 * k] = vx; out[2 * k + 1] = vy
        }
        return out
    }

    /** Corners -> the stroke of a neat shape: right angles and level / upright sides where the drawing nearly had them. */
    private fun tidy(v: FloatArray): FloatArray {
        val c = v.size / 2
        fun deg(r: Float) = Math.toDegrees(r.toDouble()).toFloat()
        /** how far the direction a is from level (0) or upright (90), as -45..45 */
        fun off90(a: Float): Float { var d = a % 90f; if (d > 45f) d -= 90f; if (d < -45f) d += 90f; return d }
        if (c == 4) {
            val ang = FloatArray(4) { k -> deg(atan2(v[2 * ((k + 1) % 4) + 1] - v[2 * k + 1], v[2 * ((k + 1) % 4)] - v[2 * k])) }
            fun par(a: Float, b: Float): Float { var d = abs(a - b) % 180f; if (d > 90f) d = 180f - d; return d }      // 0 = parallel, 90 = at right angles
            if (par(ang[0], ang[2]) < 18f && par(ang[1], ang[3]) < 18f && abs(par(ang[0], ang[1]) - 90f) < 20f) {
                // a rectangle: its tilt = the mean of what the four sides say
                val t0 = off90(ang[0]); var tilt = 0f
                for (k in 0 until 4) { var t = off90(ang[k]); if (t - t0 > 45f) t -= 90f; if (t0 - t > 45f) t += 90f; tilt += t }
                tilt /= 4
                val mx = (v[0] + v[2] + v[4] + v[6]) / 4; val my = (v[1] + v[3] + v[5] + v[7]) / 4
                var la = (hypot(v[2] - v[0], v[3] - v[1]) + hypot(v[6] - v[4], v[7] - v[5])) / 2      // sides 0 and 2
                var lb = (hypot(v[4] - v[2], v[5] - v[3]) + hypot(v[0] - v[6], v[1] - v[7])) / 2      // sides 1 and 3
                if (abs(la - lb) < 0.08f * max(la, lb)) { la = (la + lb) / 2; lb = la }               // nearly a square: a square
                if (abs(tilt) < 9f) {
                    val lev = ((ang[0] % 180f) + 180f) % 180f
                    val wide = lev < 45f || lev > 135f                                                // side 0 runs left-right
                    val hw = (if (wide) la else lb) / 2; val hh = (if (wide) lb else la) / 2
                    return rect(mx - hw, my - hh, mx + hw, my + hh)
                }
                val a0 = Math.toRadians(ang[0].toDouble()).toFloat()
                val a1 = Math.toRadians(ang[1].toDouble()).toFloat()
                // side 0's direction, with side 1 exactly at right angles on the side it really is
                val ux = cos(a0); val uy = sin(a0)
                var px = -uy; var py = ux
                if (px * cos(a1) + py * sin(a1) < 0) { px = -px; py = -py }
                val ha = la / 2; val hb = lb / 2
                val out = FloatArray(15)
                val cs = arrayOf(floatArrayOf(-1f, -1f), floatArrayOf(1f, -1f), floatArrayOf(1f, 1f), floatArrayOf(-1f, 1f), floatArrayOf(-1f, -1f))
                for (k in 0 until 5) { out[3 * k] = mx + ux * ha * cs[k][0] + px * hb * cs[k][1]; out[3 * k + 1] = my + uy * ha * cs[k][0] + py * hb * cs[k][1]; out[3 * k + 2] = P }
                return out
            }
        }
        // any other shape: sides that are nearly level or upright become exactly so
        val p = v.copyOf()
        for (k in 0 until c) {
            val f = (k + 1) % c
            val a = deg(atan2(p[2 * f + 1] - p[2 * k + 1], p[2 * f] - p[2 * k]))
            val lev = ((a % 180f) + 180f) % 180f
            if (lev < 7f || lev > 173f) { val y = (p[2 * k + 1] + p[2 * f + 1]) / 2; p[2 * k + 1] = y; p[2 * f + 1] = y }
            else if (abs(lev - 90f) < 7f) { val x = (p[2 * k] + p[2 * f]) / 2; p[2 * k] = x; p[2 * f] = x }
        }
        if (c == 3) {
            // a triangle standing on a level (or upright) side with its tip nearly over the middle: exactly over the middle
            for (k in 0 until 3) {
                val f = (k + 1) % 3; val t = (k + 2) % 3
                val l = hypot(p[2 * f] - p[2 * k], p[2 * f + 1] - p[2 * k + 1])
                if (p[2 * k + 1] == p[2 * f + 1] && abs(p[2 * t] - (p[2 * k] + p[2 * f]) / 2) < 0.08f * l) { p[2 * t] = (p[2 * k] + p[2 * f]) / 2; break }
                if (p[2 * k] == p[2 * f] && abs(p[2 * t + 1] - (p[2 * k + 1] + p[2 * f + 1]) / 2) < 0.08f * l) { p[2 * t + 1] = (p[2 * k + 1] + p[2 * f + 1]) / 2; break }
            }
        }
        val out = FloatArray((c + 1) * 3)
        for (k in 0..c) { out[3 * k] = p[2 * (k % c)]; out[3 * k + 1] = p[2 * (k % c) + 1]; out[3 * k + 2] = P }
        return out
    }

    /** For tests: hand-like shapes (wobble, rounded corners, ends that overshoot or stop short) and what they are taken for. */
    fun selfTest(): String {
        val rnd = java.util.Random(11)
        fun path(corners: FloatArray, wobble: Float, round: Float, gap: Float): List<Float> {
            val c = corners.size / 2
            val out = ArrayList<Float>()
            val steps = 26
            // start a little after corner 0 or run past it at the end (gap < 0 = overshoot)
            for (k in 0 until c) {
                val ax = corners[2 * k]; val ay = corners[2 * k + 1]; val bx = corners[2 * ((k + 1) % c)]; val by = corners[2 * ((k + 1) % c) + 1]
                for (s in 0 until steps) {
                    var t = s.toFloat() / steps
                    if (k == 0 && gap > 0 && t < gap) continue
                    // corners cut round: near a corner the point is pulled towards the middle of the shape
                    val near = min(t, 1 - t)
                    var x = ax + (bx - ax) * t; var y = ay + (by - ay) * t
                    if (near < round) {
                        var mx = 0f; var my = 0f
                        for (j in 0 until c) { mx += corners[2 * j]; my += corners[2 * j + 1] }
                        mx /= c; my /= c
                        val pull = (round - near) / round * round * 0.5f
                        x += (mx - x) * pull; y += (my - y) * pull
                    }
                    x += (rnd.nextFloat() - 0.5f) * wobble; y += (rnd.nextFloat() - 0.5f) * wobble
                    out.add(x); out.add(y); out.add(0.5f)
                }
            }
            if (gap < 0) { val ax = corners[0]; val ay = corners[1]; val bx = corners[2]; val by = corners[3]
                for (s in 0..(-gap * steps).toInt()) { val t = s.toFloat() / steps; out.add(ax + (bx - ax) * t + 1f); out.add(ay + (by - ay) * t + 1f); out.add(0.5f) } }
            return out
        }
        fun kind(r: FloatArray?): String = when {
            r == null -> "none"
            r.size == 6 -> "line"
            r.size == 12 -> "triangle"
            r.size == 15 -> {
                val level = abs(r[1] - r[4]) < 0.01f || abs(r[0] - r[3]) < 0.01f
                val d0 = hypot(r[3] - r[0], r[4] - r[1]); val d1 = hypot(r[6] - r[3], r[7] - r[4])
                val dot = ((r[3] - r[0]) * (r[6] - r[3]) + (r[4] - r[1]) * (r[7] - r[4])) / max(1e-3f, d0 * d1)
                if (abs(dot) < 0.02f) (if (level) "rect" else "tilted-rect") else "quad"
            }
            else -> "ellipse"
        }
        val cases = listOf(
            "triangle" to floatArrayOf(100f, 200f, 220f, 205f, 160f, 110f),
            "right-triangle" to floatArrayOf(100f, 100f, 100f, 220f, 190f, 220f),
            "flat-triangle" to floatArrayOf(100f, 200f, 300f, 204f, 190f, 150f),
            "small-triangle" to floatArrayOf(100f, 130f, 130f, 131f, 114f, 104f),
            "rect" to floatArrayOf(100f, 100f, 260f, 104f, 257f, 190f, 98f, 187f),
            "tall-rect" to floatArrayOf(100f, 100f, 150f, 102f, 148f, 300f, 99f, 297f),
            "square" to floatArrayOf(100f, 100f, 180f, 102f, 179f, 181f, 99f, 180f),
            "small-rect" to floatArrayOf(100f, 100f, 134f, 101f, 133f, 121f, 100f, 120f),
            "tilted-rect" to floatArrayOf(100f, 150f, 220f, 90f, 260f, 170f, 140f, 230f),
            "diamond" to floatArrayOf(160f, 100f, 230f, 170f, 160f, 240f, 90f, 170f),
            "trapezoid" to floatArrayOf(130f, 100f, 210f, 100f, 260f, 180f, 80f, 180f),
        )
        val sb = StringBuilder()
        var ok = 0; var total = 0
        for ((name, cs) in cases) for ((wob, rd, gap) in listOf(Triple(0f, 0f, 0f), Triple(2.5f, 0.08f, 0.1f), Triple(4f, 0.16f, -0.12f), Triple(3f, 0.22f, 0.05f))) {
            val got = kind(recognize(path(cs, wob, rd, gap)))
            val want = when { name.endsWith("triangle") -> "triangle"; name == "tilted-rect" -> "tilted-rect"; name == "diamond" -> "tilted-rect|quad"; name == "trapezoid" -> "quad"; else -> "rect" }
            total++
            if (got in want.split("|")) ok++ else sb.append(" FAIL ").append(name).append(" wob=").append(wob).append(" round=").append(rd).append(" gap=").append(gap).append(" -> ").append(got).append(';')
        }
        // circles and ellipses must stay what they are
        for ((rx, ry) in listOf(60f to 60f, 90f to 50f, 30f to 55f, 16f to 16f)) for (wob in listOf(0f, 3f)) {
            val p = ArrayList<Float>()
            for (s in 0..66) { val t = s / 64f * 2 * PI.toFloat(); p.add(200 + rx * cos(t) + (rnd.nextFloat() - 0.5f) * wob); p.add(200 + ry * sin(t) + (rnd.nextFloat() - 0.5f) * wob); p.add(0.5f) }
            total++
            val got = kind(recognize(p))
            if (got == "ellipse") ok++ else sb.append(" FAIL ellipse ").append(rx).append('x').append(ry).append(" wob=").append(wob).append(" -> ").append(got).append(';')
        }
        return "shapes $ok/$total" + sb
    }

    /** A clean shape (made by "draw and hold" or the shape fit): every point has the shape pressure. */
    fun isShape(s: Stroke): Boolean { if (!s.isInk || s.n < 2) return false; var k = 2; while (k < s.pts.size) { if (s.pts[k] != P) return false; k += 3 }; return true }
    fun isLine(s: Stroke) = s.n == 2 && isShape(s)

    /** A zigzag scribbled over writing: the strokes it covers (they get erased). */
    fun scribbleTargets(pts: FloatArray, page: List<Stroke>, selfId: String?): List<Stroke> {
        val n = pts.size / 3
        if (n < 14) return emptyList()
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        var len = 0f; var turns = 0; var dir = 0f; var run = 0f
        for (i in 0 until n) {
            val x = pts[3 * i]; val y = pts[3 * i + 1]
            x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y)
            if (i > 0) {
                val dx = x - pts[3 * i - 3]
                len += hypot(dx, y - pts[3 * i - 2]); run += dx
                if (abs(run) > 2.2f) { val d = sign(run); if (dir != 0f && d != dir) turns++; dir = d; run = 0f }
            }
        }
        val w = x1 - x0; val h = y1 - y0
        if (turns < 4 || w < 7 || len < 2.6f * hypot(w, h) || h > w * 1.6f) return emptyList()
        val out = ArrayList<Stroke>()
        for (o in page) {
            if (o.id == selfId || !o.isInk) continue
            val b = o.bbox()
            if (b[2] < x0 || b[0] > x1 || b[3] < y0 || b[1] > y1) continue
            val m = o.n; val step = max(1, m / 30)
            var inb = 0; var tot = 0
            var k = 0
            while (k < m) { tot++; if (o.pts[3 * k] >= x0 - 2 && o.pts[3 * k] <= x1 + 2 && o.pts[3 * k + 1] >= y0 - 2 && o.pts[3 * k + 1] <= y1 + 2) inb++; k += step }
            if (tot > 0 && inb.toFloat() / tot >= 0.5f) out.add(o)
        }
        return out
    }

    /** Are these two strokes an "=" sign? Returns its box, or null. */
    fun equalsSign(a: Stroke, b: Stroke): RectF? {
        if (!a.isInk || !b.isInk || a.pg != b.pg || a.tool != "pen" || b.tool != "pen") return null
        val p = a.bbox(); val q = b.bbox()
        val wa = p[2] - p[0]; val wb = q[2] - q[0]; val ha = p[3] - p[1]; val hb = q[3] - q[1]
        if (wa < 4 || wb < 4 || ha > 0.42f * wa + a.w || hb > 0.42f * wb + b.w) return null          // two flat dashes
        if (wa / wb !in 0.45f..2.2f) return null
        val over = min(p[2], q[2]) - max(p[0], q[0])
        if (over < 0.5f * min(wa, wb)) return null
        val gap = abs((p[1] + p[3]) / 2 - (q[1] + q[3]) / 2)
        val wm = max(wa, wb)
        if (gap < max(1.5f, 0.12f * wm) || gap > 1.1f * wm) return null
        // each really is one stroke going across (not a zigzag)
        for (s in listOf(a, b)) { var l = 0f; var k = 3; while (k < s.pts.size) { l += hypot(s.pts[k] - s.pts[k - 3], s.pts[k + 1] - s.pts[k - 2]); k += 3 }; if (l > 1.5f * (s.bbox()[2] - s.bbox()[0]) + 2) return null }
        return RectF(min(p[0], q[0]), min(p[1], q[1]), max(p[2], q[2]), max(p[3], q[3]))
    }
}
