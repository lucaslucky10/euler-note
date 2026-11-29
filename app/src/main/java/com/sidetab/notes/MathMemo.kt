package com.sidetab.notes

import android.graphics.Rect
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import kotlin.math.max

/** Math memo: write an expression by hand, finish it with "=", rest the pen -- the answer is written
 *  after it (in blue). Arithmetic, simplifying, solving for x, derivatives, simple integrals.
 *  Claude does the reading and the calculating (the user's own API key, see Claude.kt). */
class MathMemo(private val act: MainActivity) {
    var enabled = true
    private var last: Stroke? = null
    private var lastAt = 0L
    private val main = Handler(Looper.getMainLooper())
    private var pending: Runnable? = null
    private var busy = false

    fun onStroke(s: Stroke) {
        pending?.let { main.removeCallbacks(it) }; pending = null
        val prev = last; val prevAt = lastAt
        last = s; lastAt = SystemClock.uptimeMillis()
        if (!enabled || busy || s.tool != "pen" || s.dash || prev == null || lastAt - prevAt > 2500) return
        val eq = Shapes.equalsSign(prev, s) ?: return
        val d = act.doc ?: return
        val ids = setOf(prev.id, s.id)
        val r = Runnable { pending = null; if (!act.view.writing && act.doc === d) fire(d, s.pg, eq, ids) }
        pending = r
        main.postDelayed(r, 800)
    }

    /** Called directly too (tests, "계산하기" on a selection). */
    fun fire(d: OpenDoc, pg: Int, eq: RectF, eqIds: Set<String>) {
        if (busy) return
        val page = d.notes.page(pg)
        val hgt = max(eq.width() * 1.4f, 9f)
        val cy = eq.centerY()
        // already answered? (something is written right after the "=")
        for (o in page) {
            if (o.id in eqIds || !o.isInk) continue
            val b = o.bbox()
            if (b[0] > eq.right - 1 && b[0] < eq.right + 2.2f * hgt && b[3] > cy - hgt && b[1] < cy + hgt) return
        }
        // what was written before the "=": grow leftwards from it
        val box = RectF(eq)
        val used = HashSet(eqIds)
        val heights = ArrayList<Float>()
        var grew = true
        while (grew) {
            grew = false
            for (o in page) {
                if (o.id in used || !o.isInk) continue
                val b = o.bbox()
                if (b[0] >= eq.left) continue
                if (b[2] < box.left - 2.5f * hgt) continue
                if (b[3] < cy - 2.8f * hgt || b[1] > cy + 2.8f * hgt) continue
                if (b[3] < box.top - hgt || b[1] > box.bottom + hgt) continue
                used.add(o.id); box.union(b[0], b[1], b[2], b[3]); grew = true
                if (b[3] - b[1] > 3) heights.add(b[3] - b[1])
            }
        }
        if (used.size <= eqIds.size) return
        // from here on the user clearly asked for an answer: say why, rather than doing nothing
        // from here on the user clearly asked for an answer. Without a key the memo stays quiet, apart from one hint.
        if (!act.claude.hasKey) {
            if (!hinted) { hinted = true; act.toast("수학 메모: Claude API 키를 넣으면 = 뒤에 답을 써 줘요 (⋯ › Claude API 연결). 끄려면 ⋯ › 수학 메모.") }
            return
        }
        heights.sort()
        // the answer as large as the writing: digits and letters are the taller strokes of the line
        val size = (if (heights.isEmpty()) 12f else heights[(heights.size * 0.7f).toInt().coerceAtMost(heights.size - 1)] * 0.92f).coerceIn(8f, 30f)
        val scr = act.view.pageRectToScreen(pg, RectF(box.left - 8, box.top - 8, box.right + 8, box.bottom + 8))
        busy = true
        act.view.snapshot(Rect(scr.left.toInt(), scr.top.toInt(), scr.right.toInt(), scr.bottom.toInt())) { bmp ->
            if (bmp == null) { busy = false; return@snapshot }
            act.claude.ask(Claude.MATH_SYSTEM, "What goes after the last \"=\"?", AiPanel.png(bmp), quick = true) { r ->
                if (act.doc !== d) { busy = false; return@ask }
                val ans = r.text?.lines()?.firstOrNull { it.isNotBlank() }?.trim()
                if (ans == null) { busy = false; act.toast("수학 메모: " + (r.error ?: "답을 받지 못했어요.")); return@ask }
                if (ans.equals("NONE", true)) { busy = false; act.toast("수학 메모: 식을 읽지 못했어요. 조금 더 또박또박 써 볼까요?"); return@ask }
                act.pics.lineOfText(d, ans, size, 0xFF1F4FD8.toInt()) { pic ->
                    busy = false
                    if (pic == null || act.doc !== d) return@lineOfText
                    val sz = d.pdf.sizes[pg]
                    var w = pic.second; var h = pic.third
                    if (w > sz[0] - 16) { val k = (sz[0] - 16) / w; w *= k; h *= k }          // shrink an answer wider than the page
                    var ox = eq.right + size * 0.45f
                    var oy = cy - h / 2
                    if (ox + w > sz[0] - 8) {                // no room after the "=": on the next line, under the expression
                        ox = (eq.right - w).coerceIn(8f, max(8f, sz[0] - 8 - w))
                        oy = box.bottom + size * 0.45f
                    }
                    oy = oy.coerceIn(4f, max(4f, sz[1] - 4 - h))
                    act.view.addStrokes(listOf(Stroke(Ids.stroke(), pg, "img", "", 0f, floatArrayOf(ox, oy, 1f, ox + w, oy + h, 1f), Ids.z(), 0L, pic.first)))
                }
            }
        }
    }
    private var hinted = false
}
