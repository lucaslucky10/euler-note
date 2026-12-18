package com.sidetab.notes

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import java.util.Locale

/** Note paper: what is printed on a notebook's pages. Kept as "kind:pitch" (pitch = line distance or
 *  square size in PDF points). The older plain "lined" / "grid" are the first sizes SideTab had
 *  (22.7 pt lines, 14.17 pt squares), so notebooks made before keep their paper when a page is added.
 *  The laptop (host/pdfstore.py `_paper`) draws the same paper. */
class Paper(val kind: String, val pitch: Float) {
    override fun toString() = if (kind == "blank") "blank" else kind + ":" + String.format(Locale.US, "%.2f", pitch)

    /** The lines handwriting sits on: first line, distance, last line (page points); null = none. */
    fun rule(h: Float): FloatArray? = when (kind) {
        "lined" -> floatArrayOf(LINED_TOP, pitch, h - 40)
        "cornell" -> floatArrayOf(CORNELL_TOP + pitch, pitch, h - CORNELL_SUMMARY)
        "grid", "dot" -> floatArrayOf(pitch, pitch, h - 2)
        else -> null
    }

    /** Draws the paper of one page of size w x h (points) on c. */
    fun draw(c: Canvas, w: Float, h: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        when (kind) {
            "lined" -> {
                p.color = Color.rgb(153, 171, 199); p.strokeWidth = 0.6f
                var y = LINED_TOP
                while (y < h - 40) { c.drawLine(40f, y, w - 40, y, p); y += pitch }
            }
            "grid" -> {
                p.color = Color.rgb(178, 191, 212); p.strokeWidth = 0.5f
                var x = pitch
                while (x < w - 1) { c.drawLine(x, 0f, x, h, p); x += pitch }
                var y = pitch
                while (y < h - 1) { c.drawLine(0f, y, w, y, p); y += pitch }
            }
            "dot" -> {
                p.color = Color.rgb(140, 152, 176); p.strokeWidth = 1.5f; p.strokeCap = Paint.Cap.ROUND
                val pts = ArrayList<Float>()
                var y = pitch
                while (y < h - 1) { var x = pitch; while (x < w - 1) { pts.add(x); pts.add(y); x += pitch }; y += pitch }
                c.drawPoints(pts.toFloatArray(), p)
            }
            "cornell" -> {
                val bottom = h - CORNELL_SUMMARY
                p.color = Color.rgb(153, 171, 199); p.strokeWidth = 0.6f
                var y = CORNELL_TOP + pitch
                while (y < bottom - 2) { c.drawLine(40f, y, w - 40, y, p); y += pitch }
                p.color = Color.rgb(112, 133, 168); p.strokeWidth = 1.0f
                c.drawLine(40f, CORNELL_TOP, w - 40, CORNELL_TOP, p)            // title line
                c.drawLine(CORNELL_CUE, CORNELL_TOP, CORNELL_CUE, bottom, p)    // cue column | notes
                c.drawLine(40f, bottom, w - 40, bottom, p)                      // summary below
            }
        }
    }

    /** The same paper as PDF drawing operators for a page of w x h points (PDF space: y goes up). */
    fun pdfOps(w: Float, h: Float): String {
        val b = StringBuilder()
        fun n(v: Float) = String.format(Locale.US, "%.2f", v)
        fun line(x0: Float, y0: Float, x1: Float, y1: Float) { b.append(n(x0)).append(' ').append(n(h - y0)).append(" m ").append(n(x1)).append(' ').append(n(h - y1)).append(" l\n") }
        fun pen(r: Int, g: Int, bl: Int, width: Float) { b.append(n(r / 255f)).append(' ').append(n(g / 255f)).append(' ').append(n(bl / 255f)).append(" RG ").append(n(width)).append(" w\n") }
        when (kind) {
            "lined" -> { pen(153, 171, 199, 0.6f); var y = LINED_TOP; while (y < h - 40) { line(40f, y, w - 40, y); y += pitch }; b.append("S\n") }
            "grid" -> {
                pen(178, 191, 212, 0.5f)
                var x = pitch; while (x < w - 1) { line(x, 0f, x, h); x += pitch }
                var y = pitch; while (y < h - 1) { line(0f, y, w, y); y += pitch }
                b.append("S\n")
            }
            "dot" -> {
                pen(140, 152, 176, 1.5f); b.append("1 J\n")
                var y = pitch
                while (y < h - 1) { var x = pitch; while (x < w - 1) { line(x, y, x, y); x += pitch }; y += pitch }
                b.append("S\n")
            }
            "cornell" -> {
                val bottom = h - CORNELL_SUMMARY
                pen(153, 171, 199, 0.6f); var y = CORNELL_TOP + pitch; while (y < bottom - 2) { line(40f, y, w - 40, y); y += pitch }; b.append("S\n")
                pen(112, 133, 168, 1.0f); line(40f, CORNELL_TOP, w - 40, CORNELL_TOP); line(CORNELL_CUE, CORNELL_TOP, CORNELL_CUE, bottom); line(40f, bottom, w - 40, bottom); b.append("S\n")
            }
        }
        return b.toString()
    }

    companion object {
        const val MM = 72f / 25.4f
        const val LINED_TOP = 90f
        const val CORNELL_TOP = 80f
        const val CORNELL_SUMMARY = 150f
        const val CORNELL_CUE = 170f
        val KINDS = listOf("lined" to "줄 노트", "grid" to "모눈 노트", "dot" to "점 노트", "cornell" to "코넬 노트", "blank" to "빈 노트")

        /** Slider range in millimetres: lines 5–12 mm, squares / dots 2.5–10 mm, in 0.5 mm steps. */
        fun rangeMm(kind: String): ClosedFloatingPointRange<Float> = if (kind == "grid" || kind == "dot") 2.5f..10f else 5f..12f
        fun defaultMm(kind: String) = if (kind == "grid" || kind == "dot") 5f else 8f

        fun parse(tpl: String?): Paper? {
            val t = tpl?.trim().orEmpty()
            if (t.isEmpty()) return null
            val k = t.substringBefore(':')
            if (KINDS.none { it.first == k }) return null
            val v = t.substringAfter(':', "").toFloatOrNull()?.takeIf { it in 3f..60f }
            val legacy = when (k) { "lined" -> 22.7f; "grid" -> 14.17f; else -> defaultMm(k) * MM }
            return Paper(k, v ?: legacy)
        }
    }
}

/** The top of an A4 page with the chosen paper, for the new-note card. */
class PaperPreview(ctx: Context) : View(ctx) {
    var paper: Paper = Paper("lined", 8f * Paper.MM)
        set(v) { field = v; invalidate() }
    private val dp = resources.displayMetrics.density
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }

    override fun onMeasure(w: Int, h: Int) {
        val width = MeasureSpec.getSize(w)
        setMeasuredDimension(width, (width * 0.62f).toInt())       // about the top 370 points of the page
    }

    override fun onDraw(c: Canvas) {
        val r = 14 * dp
        c.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, bg)
        val s = width / 595f
        c.save()
        c.clipPath(android.graphics.Path().apply { addRoundRect(0f, 0f, width.toFloat(), height.toFloat(), r, r, android.graphics.Path.Direction.CW) })
        c.scale(s, s)
        paper.draw(c, 595f, 842f)
        c.restore()
        bg.style = Paint.Style.STROKE; bg.strokeWidth = 1 * dp; bg.color = Pal.LINE
        c.drawRoundRect(0.5f * dp, 0.5f * dp, width - 0.5f * dp, height - 0.5f * dp, r, r, bg)
        bg.style = Paint.Style.FILL; bg.color = Color.WHITE
    }
}
