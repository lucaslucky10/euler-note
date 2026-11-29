package com.sidetab.notes

import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * 획 다듬기: takes the tremble out of a stroke while it is written, the way a steady hand would have drawn it.
 *
 * Every point becomes the weighted mean of the points around it - the ones written before it AND after it -
 * so the line is not dragged behind the pen and does not cut corners to one side (the first version, a
 * low-pass that follows the pen, did both and looked artificial). The weight falls off with distance on the
 * page and with time, so slow, careful lines (where the hand trembles) are steadied most and quick letters
 * keep their shape; near a sharp turn the neighbourhood shrinks, so corners stay corners. The few
 * millimetres just behind the pen are still settling while it moves (their "after" is not there yet): there
 * the missing side is filled in by mirroring the written side about the pen tip, which keeps the line
 * attached to the pen with no delay. The result is passed through a curve (Catmull-Rom) so fast strokes are
 * round rather than made of straight pieces.
 *
 * Works in page units; `perDp` = page units per dp, so the feel is the same at every zoom.
 * @param k strength, 0 (off) .. 1
 */
class Stabilizer(k: Float, perDp: Float) {
    private val ss = (1f + 12f * k) * perDp           // how far on the page the neighbours count (sigma)
    private val st = 80f + 300f * k                   // ... and how far in time, ms
    private val gap = 1.6f * perDp                    // no straight piece longer than this
    private var n = 0
    private var rx = FloatArray(256); private var ry = FloatArray(256); private var rp = FloatArray(256); private var rt = LongArray(256)
    private var sx = FloatArray(256); private var sy = FloatArray(256)
    private var fin = 0          // the first `fin` points have settled
    private var done = 0         // curve pieces (piece i ends at point i) that are in `pts` for good
    private var doneLen = 0      // ... and how long `pts` is with them

    private fun grow() {
        val m = n * 2
        rx = rx.copyOf(m); ry = ry.copyOf(m); rp = rp.copyOf(m); rt = rt.copyOf(m); sx = sx.copyOf(m); sy = sy.copyOf(m)
    }

    /** exp(-q) for q in 0 .. 4.5 */
    private fun w(q: Float): Float { val i = (q * (LUT.size - 1) / 4.5f).toInt(); return if (i >= LUT.size) 0f else LUT[i] }

    /** How much of the neighbourhood counts at point i: 1 on a straight run, down to 0.3 where the path turns back. */
    private fun turnFactor(i: Int): Float {
        var a = i - 1
        while (a >= 0 && hypot(rx[a] - rx[i], ry[a] - ry[i]) < ss) { if (i - a > 80) break; a-- }
        var b = i + 1
        while (b < n && hypot(rx[b] - rx[i], ry[b] - ry[i]) < ss) { if (b - i > 80) break; b++ }
        if (a < 0 || b >= n) return 1f
        val ux = rx[i] - rx[a]; val uy = ry[i] - ry[a]; val vx = rx[b] - rx[i]; val vy = ry[b] - ry[i]
        val l = hypot(ux, uy) * hypot(vx, vy)
        if (l < 1e-6f) return 1f
        val h = (1f + (ux * vx + uy * vy) / l) / 2f
        return 0.3f + 0.7f * h * h
    }

    private fun smooth(i: Int) {
        val s = ss * turnFactor(i)
        val ks = 1f / (2f * s * s); val kt = 1f / (2f * st * st)
        val x0 = rx[i]; val y0 = ry[i]; val t0 = rt[i]
        var sw = 1f; var ax = x0; var ay = y0
        val last = n - 1
        val tx = rx[last]; val ty = ry[last]; val tt = rt[last]
        // backwards in time: the points before, then (before the first point) the written side mirrored about the start
        var j = i - 1
        while (true) {
            val px: Float; val py: Float; val pt: Long
            if (j >= 0) { px = rx[j]; py = ry[j]; pt = rt[j] }
            else { val m = -j; if (m > last) break; px = 2 * rx[0] - rx[m]; py = 2 * ry[0] - ry[m]; pt = 2 * rt[0] - rt[m] }
            val dt = (t0 - pt).toFloat()
            if (dt > 3f * st || i - j > 400) break
            val dx = px - x0; val dy = py - y0
            val q = (dx * dx + dy * dy) * ks + dt * dt * kt
            if (q < 4.5f) { val ww = w(q); sw += ww; ax += ww * px; ay += ww * py }
            j--
        }
        // forwards: the points after, then (past the pen) the written side mirrored about the pen tip
        j = i + 1
        while (true) {
            val px: Float; val py: Float; val pt: Long
            if (j <= last) { px = rx[j]; py = ry[j]; pt = rt[j] }
            else { val m = 2 * last - j; if (m < 0) break; px = 2 * tx - rx[m]; py = 2 * ty - ry[m]; pt = 2 * tt - rt[m] }
            val dt = (pt - t0).toFloat()
            if (dt > 3f * st || j - i > 400) break
            val dx = px - x0; val dy = py - y0
            val q = (dx * dx + dy * dy) * ks + dt * dt * kt
            if (q < 4.5f) { val ww = w(q); sw += ww; ax += ww * px; ay += ww * py }
            j++
        }
        sx[i] = ax / sw; sy[i] = ay / sw
    }

    /** The curve piece that ends at point i (from point i-1), added to pts. */
    private fun piece(i: Int, pts: ArrayList<Float>) {
        val i0 = max(0, i - 2); val i3 = min(n - 1, i + 1)
        val x1 = sx[i - 1]; val y1 = sy[i - 1]; val x2 = sx[i]; val y2 = sy[i]
        val d = hypot(x2 - x1, y2 - y1)
        val m = min(8, max(1, ceil(d / gap).toInt()))
        if (m > 1) {
            val x0 = sx[i0]; val y0 = sy[i0]; val x3 = sx[i3]; val y3 = sy[i3]
            for (q in 1 until m) {
                val u = q.toFloat() / m; val u2 = u * u; val u3 = u2 * u
                pts.add(0.5f * (2 * x1 + (x2 - x0) * u + (2 * x0 - 5 * x1 + 4 * x2 - x3) * u2 + (3 * x1 - x0 - 3 * x2 + x3) * u3))
                pts.add(0.5f * (2 * y1 + (y2 - y0) * u + (2 * y0 - 5 * y1 + 4 * y2 - y3) * u2 + (3 * y1 - y0 - 3 * y2 + y3) * u3))
                pts.add(rp[i - 1] + (rp[i] - rp[i - 1]) * u)
            }
        }
        pts.add(x2); pts.add(y2); pts.add(rp[i])
    }

    /** One more point from the pen (page units, time in ms): `pts` (x, y, pressure ...) becomes the stroke so far. */
    fun feed(x: Float, y: Float, pr: Float, t: Long, pts: ArrayList<Float>) {
        if (n > 0 && hypot(x - rx[n - 1], y - ry[n - 1]) < 0.12f) { if (pr > rp[n - 1]) rp[n - 1] = pr; return }
        if (n == rx.size) grow()
        rx[n] = x; ry[n] = y; rp[n] = pr; rt[n] = if (n > 0) max(t, rt[n - 1] + 1) else t
        n++
        if (n == 1) { sx[0] = x; sy[0] = y; pts.add(x); pts.add(y); pts.add(pr); doneLen = pts.size; return }
        for (i in fin until n) smooth(i)
        // settled: the pen has gone on far enough (on the page or in time) that nothing new will count for this point
        val tx = rx[n - 1]; val ty = ry[n - 1]; val tt = rt[n - 1]
        while (fin < n - 1 && (tt - rt[fin] > 3f * st || hypot(tx - rx[fin], ty - ry[fin]) > 3.2f * ss)) fin++
        while (pts.size > doneLen) pts.removeAt(pts.size - 1)
        // a piece is for good once the point after its end has settled too (the curve through it leans on that one)
        while (done + 1 <= fin - 2) { done++; piece(done, pts) }
        doneLen = pts.size
        for (i in done + 1 until n) piece(i, pts)
    }

    /** (kept for the callers: `pts` already reaches the pen) */
    fun withTip(pts: ArrayList<Float>): ArrayList<Float> = pts

    fun finish(pts: ArrayList<Float>) { }

    companion object {
        private val LUT = FloatArray(96) { kotlin.math.exp(-4.5 * it / 95.0).toFloat() }
    }
}
