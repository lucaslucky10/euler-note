package com.sidetab.notes

import kotlin.math.acos
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * "Draw and hold" for a curve: a hand-drawn arc, wave or S becomes a clean curve through the same places.
 *
 * The stroke is cut at its sharp corners (they stay corners), and a chain of cubic Bezier curves that join
 * without a kink is fitted to each part by least squares (Schneider's "fitting digitized curves": fit one
 * curve, improve where each point sits along it, and split at the worst point when it is still too far
 * off). Few curves follow the stroke, so the wobble of the hand has nothing to hold on to.
 */
object CurveFit {
    private const val P = 0.5f

    /** The fitted stroke (x, y, pressure ...) for pts (x, y, pressure ...), or null when it is too small. */
    fun fit(pts: List<Float>): FloatArray? {
        val n0 = pts.size / 3
        if (n0 < 6) return null
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE; var len = 0f
        for (i in 0 until n0) {
            val x = pts[3 * i]; val y = pts[3 * i + 1]
            x0 = min(x0, x); x1 = max(x1, x); y0 = min(y0, y); y1 = max(y1, y)
            if (i > 0) len += hypot(x - pts[3 * i - 3], y - pts[3 * i - 2])
        }
        val diag = hypot(x1 - x0, y1 - y0)
        if (diag < 16f || len < 20f) return null
        // evenly spaced points along the stroke (the pen's uneven speed and the densest tremble are gone)
        val m = (len / max(0.8f, diag * 0.012f)).toInt().coerceIn(24, 400)
        val xs = FloatArray(m); val ys = FloatArray(m)
        run {
            val step = len / (m - 1); var seg = 0; var segStart = 0f
            var segLen = hypot(pts[3] - pts[0], pts[4] - pts[1])
            for (c in 0 until m) {
                val t = c * step
                while (seg < n0 - 2 && segStart + segLen < t) { segStart += segLen; seg++; segLen = hypot(pts[3 * seg + 3] - pts[3 * seg], pts[3 * seg + 4] - pts[3 * seg + 1]) }
                val f = if (segLen < 1e-6f) 0f else ((t - segStart) / segLen).coerceIn(0f, 1f)
                xs[c] = pts[3 * seg] + (pts[3 * seg + 3] - pts[3 * seg]) * f; ys[c] = pts[3 * seg + 1] + (pts[3 * seg + 4] - pts[3 * seg + 1]) * f
            }
            xs[m - 1] = pts[3 * n0 - 3]; ys[m - 1] = pts[3 * n0 - 2]
        }
        // sharp corners: where the direction over a short stretch before and after differs by more than 70 degrees
        // (a real corner also shows over twice the stretch; a wobble of the hand does not)
        val w = max(2, m / 28)
        fun turnAt(i: Int, k: Int): Float {
            val p = max(0, i - k); val q = min(m - 1, i + k)
            val ux = xs[i] - xs[p]; val uy = ys[i] - ys[p]; val vx = xs[q] - xs[i]; val vy = ys[q] - ys[i]
            val l = hypot(ux, uy) * hypot(vx, vy)
            return if (l > 1e-6f) Math.toDegrees(acos(((ux * vx + uy * vy) / l).coerceIn(-1f, 1f)).toDouble()).toFloat() else 0f
        }
        val turn = FloatArray(m)
        for (i in w until m - w) turn[i] = min(turnAt(i, w), turnAt(i, 2 * w) + 15f)
        val cuts = ArrayList<Int>(); cuts.add(0)
        var i = w
        while (i < m - w) {
            if (turn[i] > 70f) {
                var b = i; var j = i
                while (j < m - w && turn[j] > 45f) { if (turn[j] > turn[b]) b = j; j++ }
                if (b - cuts.last() >= 3 && m - 1 - b >= 3) cuts.add(b)
                i = j + w
            } else i++
        }
        cuts.add(m - 1)
        val tol = max(1.0f, diag * 0.03f)
        val bez = ArrayList<FloatArray>()
        for (c in 0 until cuts.size - 1) {
            val a = cuts[c]; val b = cuts[c + 1]
            if (b - a < 1) continue
            val t1 = dir(xs, ys, a, min(b, a + max(1, w)))
            val t2 = dir(xs, ys, b, max(a, b - max(1, w)))
            cubic(xs, ys, a, b, t1, t2, tol * tol, 0, bez)
        }
        if (bez.isEmpty()) return null
        val out = ArrayList<Float>()
        out.add(bez[0][0]); out.add(bez[0][1]); out.add(P)
        for (q in bez) {
            val l = hypot(q[2] - q[0], q[3] - q[1]) + hypot(q[4] - q[2], q[5] - q[3]) + hypot(q[6] - q[4], q[7] - q[5])
            val k = ceil(l / 1.0f).toInt().coerceIn(6, 200)
            for (s in 1..k) { val t = s.toFloat() / k; out.add(bx(q, t)); out.add(by(q, t)); out.add(P) }
        }
        return out.toFloatArray()
    }

    private fun dir(xs: FloatArray, ys: FloatArray, from: Int, to: Int): FloatArray {
        val dx = xs[to] - xs[from]; val dy = ys[to] - ys[from]; val l = hypot(dx, dy)
        return if (l < 1e-6f) floatArrayOf(1f, 0f) else floatArrayOf(dx / l, dy / l)
    }

    private fun bx(q: FloatArray, t: Float): Float { val u = 1 - t; return u * u * u * q[0] + 3 * u * u * t * q[2] + 3 * u * t * t * q[4] + t * t * t * q[6] }
    private fun by(q: FloatArray, t: Float): Float { val u = 1 - t; return u * u * u * q[1] + 3 * u * u * t * q[3] + 3 * u * t * t * q[5] + t * t * t * q[7] }

    /** Fits points a..b with the end directions t1 (leaving a) and t2 (leaving b, backwards); adds the curves to out. */
    private fun cubic(xs: FloatArray, ys: FloatArray, a: Int, b: Int, t1: FloatArray, t2: FloatArray, err: Float, depth: Int, out: ArrayList<FloatArray>) {
        val n = b - a + 1
        if (n == 2) {
            val d = hypot(xs[b] - xs[a], ys[b] - ys[a]) / 3
            out.add(floatArrayOf(xs[a], ys[a], xs[a] + t1[0] * d, ys[a] + t1[1] * d, xs[b] + t2[0] * d, ys[b] + t2[1] * d, xs[b], ys[b]))
            return
        }
        // where each point sits along the curve, to begin with: by the length of the path up to it
        var u = FloatArray(n)
        for (k in 1 until n) u[k] = u[k - 1] + hypot(xs[a + k] - xs[a + k - 1], ys[a + k] - ys[a + k - 1])
        val total = u[n - 1]
        if (total < 1e-6f) return
        for (k in 1 until n) u[k] /= total
        var q = generate(xs, ys, a, b, u, t1, t2)
        var worst = worstPoint(xs, ys, a, b, q, u)
        if (worst[0] < err) { out.add(q); return }
        if (worst[0] < err * 25) {
            for (it in 0 until 5) {
                val u2 = FloatArray(n) { k -> newton(q, xs[a + k], ys[a + k], u[k]) }
                q = generate(xs, ys, a, b, u2, t1, t2)
                worst = worstPoint(xs, ys, a, b, q, u2)
                if (worst[0] < err) { out.add(q); return }
                u = u2
            }
        }
        val sp = worst[1].toInt().coerceIn(a + 1, b - 1)
        if (depth >= 4 || n < 5) { out.add(q); return }
        // split at the worst point; both halves leave it in opposite directions, so there is no kink
        val cx = xs[sp - 1] - xs[sp + 1]; val cy = ys[sp - 1] - ys[sp + 1]; val cl = max(1e-6f, hypot(cx, cy))
        val tc = floatArrayOf(cx / cl, cy / cl)
        cubic(xs, ys, a, sp, t1, tc, err, depth + 1, out)
        cubic(xs, ys, sp, b, floatArrayOf(-tc[0], -tc[1]), t2, err, depth + 1, out)
    }

    private fun generate(xs: FloatArray, ys: FloatArray, a: Int, b: Int, u: FloatArray, t1: FloatArray, t2: FloatArray): FloatArray {
        val n = b - a + 1
        val p0x = xs[a]; val p0y = ys[a]; val p3x = xs[b]; val p3y = ys[b]
        var c00 = 0f; var c01 = 0f; var c11 = 0f; var x0 = 0f; var x1 = 0f
        for (k in 0 until n) {
            val t = u[k]; val s = 1 - t
            val b0 = s * s * s; val b1 = 3 * s * s * t; val b2 = 3 * s * t * t; val b3 = t * t * t
            val a1x = t1[0] * b1; val a1y = t1[1] * b1; val a2x = t2[0] * b2; val a2y = t2[1] * b2
            c00 += a1x * a1x + a1y * a1y; c01 += a1x * a2x + a1y * a2y; c11 += a2x * a2x + a2y * a2y
            val tx = xs[a + k] - (p0x * (b0 + b1) + p3x * (b2 + b3)); val ty = ys[a + k] - (p0y * (b0 + b1) + p3y * (b2 + b3))
            x0 += a1x * tx + a1y * ty; x1 += a2x * tx + a2y * ty
        }
        val det = c00 * c11 - c01 * c01
        var al = 0f; var ar = 0f
        if (kotlin.math.abs(det) > 1e-9f) { al = (x0 * c11 - x1 * c01) / det; ar = (c00 * x1 - c01 * x0) / det }
        val seg = hypot(p3x - p0x, p3y - p0y)
        // (handles that point backwards or are far longer than the piece: a plain third of the chord instead)
        if (al < 1e-3f * seg || ar < 1e-3f * seg || al > 3f * seg + 1f || ar > 3f * seg + 1f) { al = seg / 3; ar = seg / 3 }
        return floatArrayOf(p0x, p0y, p0x + t1[0] * al, p0y + t1[1] * al, p3x + t2[0] * ar, p3y + t2[1] * ar, p3x, p3y)
    }

    /** (the largest squared distance of a point from the curve, which point) */
    private fun worstPoint(xs: FloatArray, ys: FloatArray, a: Int, b: Int, q: FloatArray, u: FloatArray): FloatArray {
        var worst = 0f; var at = (a + b) / 2
        for (k in 1 until b - a) {
            val dx = bx(q, u[k]) - xs[a + k]; val dy = by(q, u[k]) - ys[a + k]; val d = dx * dx + dy * dy
            if (d >= worst) { worst = d; at = a + k }
        }
        return floatArrayOf(worst, at.toFloat())
    }

    /** A better place along the curve for the point (px, py) that was put at t (one Newton step). */
    private fun newton(q: FloatArray, px: Float, py: Float, t: Float): Float {
        val s = 1 - t
        val x = bx(q, t) - px; val y = by(q, t) - py
        val d1x = 3 * (s * s * (q[2] - q[0]) + 2 * s * t * (q[4] - q[2]) + t * t * (q[6] - q[4]))
        val d1y = 3 * (s * s * (q[3] - q[1]) + 2 * s * t * (q[5] - q[3]) + t * t * (q[7] - q[5]))
        val d2x = 6 * (s * (q[4] - 2 * q[2] + q[0]) + t * (q[6] - 2 * q[4] + q[2]))
        val d2y = 6 * (s * (q[5] - 2 * q[3] + q[1]) + t * (q[7] - 2 * q[5] + q[3]))
        val den = d1x * d1x + d1y * d1y + x * d2x + y * d2y
        if (kotlin.math.abs(den) < 1e-9f) return t
        return (t - (x * d1x + y * d1y) / den).coerceIn(0f, 1f)
    }
}
