package com.sidetab.notes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** A coordinate plane with function graphs, drawn exactly (grid, axes, smooth curves) the way a
 *  graphing program does, with the points worth knowing marked: where a curve meets the axes,
 *  its peaks and valleys, and where two curves cross. Drag to move, pinch to zoom. */
class GraphView(ctx: Context) : View(ctx) {
    var fns: List<Expr?> = emptyList()
        set(v) { field = v; recalcSoon(0); invalidate() }
    var showZeros = true; var showTurns = true; var showCross = true
    var onPoints: ((List<Analyze.Pt>) -> Unit)? = null
    var picked: Analyze.Pt? = null
    private var pts: List<Analyze.Pt> = emptyList()
    private val dp = resources.displayMetrics.density
    private var cx = 0.0; private var cy = 0.0          // the point of the plane in the middle of the view
    private var k = 0.0                                  // pixels per unit
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tp = Paint(Paint.ANTI_ALIAS_FLAG).apply { typeface = Typeface.create("sans-serif", Typeface.NORMAL) }
    private val path = Path()
    private val main = Handler(Looper.getMainLooper())
    private val recalc = Runnable { computePoints() }

    companion object {
        val COLORS = intArrayOf(0xFF1565C0.toInt(), 0xFFD32F2F.toInt(), 0xFF2E7D32.toInt(), 0xFFEF6C00.toInt(), 0xFF6A1B9A.toInt(), 0xFF00838F.toInt())
        const val AXIS = 0xFF2A2D34.toInt()
        const val MAJOR = 0xFFD3D7DE.toInt()
        const val MINOR = 0xFFECEEF2.toInt()
        const val LABEL = 0xFF5B616B.toInt()
    }

    fun reset() { cx = 0.0; cy = 0.0; k = if (width > 0) min(width, height) / 12.0 else 0.0; recalcSoon(0); invalidate() }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) { if (k == 0.0) reset() else recalcSoon(0) }

    private fun sx(x: Double, w: Int) = ((x - cx) * k + w / 2.0).toFloat()
    private fun sy(y: Double, h: Int) = (h / 2.0 - (y - cy) * k).toFloat()
    private fun wx(px: Float, w: Int) = cx + (px - w / 2.0) / k
    private fun wy(py: Float, h: Int) = cy - (py - h / 2.0) / k

    private fun recalcSoon(ms: Long) { main.removeCallbacks(recalc); main.postDelayed(recalc, ms) }

    private fun computePoints() {
        if (width == 0 || k == 0.0) return
        val all = Analyze.points(fns, wx(0f, width), wx(width.toFloat(), width))
        pts = all
        picked = picked?.let { old -> all.firstOrNull { it.kind == old.kind && it.fn == old.fn && abs(it.x - old.x) < 1e-6 } }
        onPoints?.invoke(all)
        invalidate()
    }

    private fun shown(q: Analyze.Pt) = when (q.kind) { "zero", "yint" -> showZeros; "max", "min" -> showTurns; else -> showCross }

    /** 1, 2 or 5 times a power of ten: the grid step that puts lines about `px` pixels apart. */
    private fun step(px: Double): Double {
        val raw = px / k
        val e = 10.0.pow(floor(log10(raw)))
        val m = raw / e
        return (if (m < 1.5) 1.0 else if (m < 3.5) 2.0 else if (m < 7.5) 5.0 else 10.0) * e
    }

    override fun onDraw(c: Canvas) = paint(c, width, height, dp)

    /** Draws the plane into any canvas (the view itself, or a picture for the note). */
    fun paint(c: Canvas, w: Int, h: Int, d: Float) {
        if (k == 0.0) return
        c.drawColor(Color.WHITE)
        val x0 = wx(0f, w); val x1 = wx(w.toFloat(), w); val y1 = wy(0f, h); val y0 = wy(h.toFloat(), h)
        val st = step(78.0 * d / dp)
        val sub = if (abs(st / 10.0.pow(floor(log10(st))) - 2.0) < 0.01) st / 4 else st / 5
        p.style = Paint.Style.STROKE; p.pathEffect = null
        // fine grid, then the main grid
        p.color = MINOR; p.strokeWidth = max(1f, 0.8f * d)
        var v = ceil(x0 / sub) * sub
        while (v <= x1) { val X = sx(v, w); c.drawLine(X, 0f, X, h.toFloat(), p); v += sub }
        v = ceil(y0 / sub) * sub
        while (v <= y1) { val Y = sy(v, h); c.drawLine(0f, Y, w.toFloat(), Y, p); v += sub }
        p.color = MAJOR; p.strokeWidth = 1.2f * d
        v = ceil(x0 / st) * st
        while (v <= x1) { val X = sx(v, w); c.drawLine(X, 0f, X, h.toFloat(), p); v += st }
        v = ceil(y0 / st) * st
        while (v <= y1) { val Y = sy(v, h); c.drawLine(0f, Y, w.toFloat(), Y, p); v += st }
        // axes with arrow heads
        val ax = sx(0.0, w); val ay = sy(0.0, h)
        p.color = AXIS; p.strokeWidth = 1.6f * d
        val ar = 7f * d
        if (ay in 0f..h.toFloat()) {
            c.drawLine(0f, ay, w.toFloat(), ay, p)
            p.style = Paint.Style.FILL
            path.rewind(); path.moveTo(w.toFloat(), ay); path.lineTo(w - ar * 1.5f, ay - ar * 0.55f); path.lineTo(w - ar * 1.5f, ay + ar * 0.55f); path.close(); c.drawPath(path, p)
            p.style = Paint.Style.STROKE
        }
        if (ax in 0f..w.toFloat()) {
            c.drawLine(ax, 0f, ax, h.toFloat(), p)
            p.style = Paint.Style.FILL
            path.rewind(); path.moveTo(ax, 0f); path.lineTo(ax - ar * 0.55f, ar * 1.5f); path.lineTo(ax + ar * 0.55f, ar * 1.5f); path.close(); c.drawPath(path, p)
            p.style = Paint.Style.STROKE
        }
        // numbers along the axes (they stay at the edge when an axis is out of sight)
        tp.textSize = 11.5f * d; tp.color = LABEL
        val ly = (ay + 15f * d).coerceIn(14f * d, h - 5f * d)
        val lx = ax.coerceIn(4f * d, w - 4f * d)
        val leftSide = ax > w - 40f * d
        tp.textAlign = Paint.Align.CENTER
        v = ceil(x0 / st) * st
        while (v <= x1) {
            if (abs(v) > st * 1e-6) { val X = sx(v, w); if (X > 14 * d && X < w - 14 * d) { halo(c, Analyze.num(v), X, ly, d) } }
            v += st
        }
        tp.textAlign = if (leftSide || ax < 0) (if (ax < 0) Paint.Align.LEFT else Paint.Align.RIGHT) else Paint.Align.RIGHT
        v = ceil(y0 / st) * st
        while (v <= y1) {
            if (abs(v) > st * 1e-6) {
                val Y = sy(v, h)
                if (Y > 16 * d && Y < h - 8 * d) halo(c, Analyze.num(v), if (ax < 0) lx + 2 * d else lx - 6f * d, Y + 4f * d, d)
            }
            v += st
        }
        if (ax in 0f..w.toFloat() && ay in 0f..h.toFloat()) { tp.textAlign = Paint.Align.RIGHT; halo(c, "0", ax - 6f * d, ay + 15f * d, d) }
        tp.textAlign = Paint.Align.RIGHT
        tp.typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC); tp.textSize = 14f * d; tp.color = AXIS
        if (ay in 0f..h.toFloat()) c.drawText("x", w - 6f * d, ay - 9f * d, tp)
        if (ax in 0f..w.toFloat()) { tp.textAlign = Paint.Align.LEFT; c.drawText("y", ax + 9f * d, 15f * d, tp) }
        tp.typeface = Typeface.create("sans-serif", Typeface.NORMAL)

        // curves
        p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND
        val stepPx = 0.75f
        for ((i, f) in fns.withIndex()) {
            f ?: continue
            p.color = COLORS[i % COLORS.size]; p.strokeWidth = 2.6f * d; p.style = Paint.Style.STROKE
            path.rewind()
            var pen = false; var py = 0.0; var pY = 0f
            var X = -2f
            while (X <= w + 2f) {
                val x = wx(X, w); val y = f.at(x)
                if (y.isNaN() || y.isInfinite()) { pen = false; X += stepPx; continue }
                val Y = sy(y, h).coerceIn(-4f * h, 5f * h)
                if (pen) {
                    // a leap across the screen between two neighbouring pixels is a break (1/x, tan x), not a line
                    var jump = false
                    if (abs(Y - pY) > h * 0.6f || (abs(Y - pY) > 24 * d && (Y < 0 || Y > h || pY < 0 || pY > h))) {
                        val ym = f.at(wx(X - stepPx / 2, w))
                        jump = ym.isNaN() || ym.isInfinite() || ym < min(py, y) - abs(y - py) * 0.01 || ym > max(py, y) + abs(y - py) * 0.01 || abs(Y - pY) > h * 2.5f
                    }
                    if (jump) path.moveTo(X, Y) else path.lineTo(X, Y)
                } else { path.moveTo(X, Y); pen = true }
                py = y; pY = Y
                X += stepPx
            }
            c.save(); c.clipRect(0, 0, w, h); c.drawPath(path, p); c.restore()
        }

        // marked points
        val taken = ArrayList<RectF>()
        tp.textSize = 12f * d; tp.textAlign = Paint.Align.LEFT
        val order = pts.filter { shown(it) }.sortedBy { if (it === picked) 0 else 1 }
        for (q in order) {
            val X = sx(q.x, w); val Y = sy(q.y, h)
            if (X < -8 * d || X > w + 8 * d || Y < -8 * d || Y > h + 8 * d) continue
            val col = if (q.kind == "cross") AXIS else COLORS[q.fn % COLORS.size]
            val r = (if (q === picked) 6.5f else 4.6f) * d
            p.style = Paint.Style.FILL; p.color = Color.WHITE; c.drawCircle(X, Y, r + 1.8f * d, p)
            p.color = col; c.drawCircle(X, Y, r, p)
            val label = "(" + Analyze.num(q.x) + ", " + Analyze.num(q.y) + ")"
            val tw = tp.measureText(label); val th = 15f * d
            // try four places around the point; the first free one gets the label
            val spots = arrayOf(floatArrayOf(X + 8 * d, Y - 9 * d - th), floatArrayOf(X + 8 * d, Y + 8 * d), floatArrayOf(X - 8 * d - tw - 8 * d, Y - 9 * d - th), floatArrayOf(X - 8 * d - tw - 8 * d, Y + 8 * d))
            for (s in spots) {
                val box = RectF(s[0], s[1], s[0] + tw + 10 * d, s[1] + th + 4 * d)
                if (box.left < 2 * d || box.right > w - 2 * d || box.top < 2 * d || box.bottom > h - 2 * d) continue
                if (q !== picked && taken.any { RectF.intersects(it, box) }) continue
                taken.add(box)
                p.color = 0xF2FFFFFF.toInt(); c.drawRoundRect(box, 6 * d, 6 * d, p)
                p.style = Paint.Style.STROKE; p.strokeWidth = 1f * d; p.color = if (q === picked) col else 0x33000000; c.drawRoundRect(box, 6 * d, 6 * d, p)
                tp.color = if (q === picked) col else 0xFF2A2D34.toInt()
                c.drawText(label, box.left + 5 * d, box.bottom - 5.5f * d, tp)
                break
            }
        }
    }

    private fun halo(c: Canvas, s: String, x: Float, y: Float, d: Float) {
        tp.style = Paint.Style.STROKE; tp.strokeWidth = 3f * d; val keep = tp.color; tp.color = Color.WHITE
        c.drawText(s, x, y, tp)
        tp.style = Paint.Style.FILL; tp.color = keep
        c.drawText(s, x, y, tp)
    }

    /** The plane as it is on screen now, as a picture `pw` pixels wide. */
    fun picture(pw: Int): Bitmap {
        val ph = (pw.toFloat() * height / max(1, width)).toInt().coerceAtLeast(1)
        val b = Bitmap.createBitmap(pw, ph, Bitmap.Config.ARGB_8888)
        val keepK = k
        val f = pw.toDouble() / max(1, width)
        k *= f
        paint(Canvas(b), pw, ph, dp * f.toFloat())
        k = keepK
        return b
    }

    // ---- moving about ----
    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(g: ScaleGestureDetector): Boolean {
            val fx = wx(g.focusX, width); val fy = wy(g.focusY, height)
            k = (k * g.scaleFactor).coerceIn(1e-4, 1e7)
            // the point under the fingers stays under the fingers
            cx = fx - (g.focusX - width / 2.0) / k; cy = fy + (g.focusY - height / 2.0) / k
            recalcSoon(140); invalidate(); return true
        }
    })
    private val taps = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (e2.pointerCount > 1) return false
            cx += dx / k; cy -= dy / k
            recalcSoon(140); invalidate(); return true
        }
        override fun onDoubleTap(e: MotionEvent): Boolean { reset(); return true }
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val near = pts.filter { shown(it) }.minByOrNull { val a = sx(it.x, width) - e.x; val b = sy(it.y, height) - e.y; a * a + b * b }
            picked = near?.takeIf { val a = sx(it.x, width) - e.x; val b = sy(it.y, height) - e.y; a * a + b * b < (26 * dp) * (26 * dp) }
            onPoints?.invoke(pts); invalidate(); return true
        }
    })

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        parent?.requestDisallowInterceptTouchEvent(true)
        scaler.onTouchEvent(ev)
        if (!scaler.isInProgress) taps.onTouchEvent(ev)
        return true
    }
}

/** The graph card: type functions of x, look at the graph, put it on the page as a picture. */
class GraphPanel(private val act: MainActivity, private val root: FrameLayout) {
    private val dp = act.resources.displayMetrics.density
    private var layer: FrameLayout? = null
    private val prefs = act.getSharedPreferences("sidetab", 0)
    private lateinit var graph: GraphView
    private lateinit var rows: LinearLayout
    private lateinit var info: TextView
    private val fields = ArrayList<EditText>()
    private var lastFocus: EditText? = null

    val showing get() = layer != null

    fun close() {
        val l = layer ?: return
        layer = null
        save()
        (act.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(l.windowToken, 0)
        l.animate().alpha(0f).setDuration(140).withEndAction { root.removeView(l) }
    }

    private fun save() { prefs.edit().putString("graphFns", JSONArray(fields.map { it.text.toString() }).toString()).apply() }

    /** `given`: functions to start with (read from the page); otherwise the ones typed last time. */
    fun show(given: List<String>? = null) {
        if (layer != null) { if (given == null) return; close() }
        val l = FrameLayout(act).apply { setBackgroundColor(Pal.DIM); isClickable = true; elevation = 40 * dp; alpha = 0f }
        l.setOnClickListener { close() }
        val card = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; background = Ui.round(Pal.CARD, 28f, act); isClickable = true
            setPadding((18 * dp).toInt(), (14 * dp).toInt(), (18 * dp).toInt(), (16 * dp).toInt())
        }
        Ui.shape(card, 28f, 24f)

        // title
        val head = LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(Ui.text(act, "그래프", 20f, Pal.TEXT).apply { typeface = Ui.MEDIUM; setPadding((4 * dp).toInt(), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(IconView(act, Icons.CLOSE, 40).apply { setOnClickListener { close() } })
        card.addView(head)

        // the functions
        fields.clear()
        rows = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val rowsScroll = ScrollView(act).apply { addView(rows) }
        card.addView(rowsScroll, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (6 * dp).toInt() })
        val saved = try { JSONArray(prefs.getString("graphFns", "[]")).let { a -> (0 until a.length()).map { a.getString(it) } } } catch (e: Exception) { emptyList() }
        for (s in (given ?: saved).ifEmpty { listOf("x^2 - 2x - 3") }.take(6)) addRow(s)

        // keys that a keyboard does not have at hand
        val keys = LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL }
        for (kx in listOf("x", "^", "²", "√", "π", "e", "(", ")", "|", "/", "sin", "cos", "tan", "ln", "log", "abs")) {
            keys.addView(TextView(act).apply {
                text = kx; textSize = 15f; setTextColor(Pal.TEXT); gravity = Gravity.CENTER; includeFontPadding = false
                typeface = if (kx.length == 1) Typeface.create(Typeface.SERIF, if (kx == "x" || kx == "e") Typeface.ITALIC else Typeface.NORMAL) else Typeface.DEFAULT
                background = Ui.rippled(Pal.CARD2, 12f, act); isClickable = true
                minWidth = (42 * dp).toInt(); setPadding((11 * dp).toInt(), (10 * dp).toInt(), (11 * dp).toInt(), (10 * dp).toInt())
                setOnClickListener { type(if (kx.length > 1) "$kx(" else if (kx == "√") "√(" else kx) }
            }, LinearLayout.LayoutParams(-2, -2).apply { rightMargin = (6 * dp).toInt() })
        }
        val addBtn = Ui.button(act, "+ 함수", Pal.SEL, Pal.ACCENT) { if (fields.size < 6) { addRow(""); fields.last().requestFocus(); update() } else act.toast("함수는 여섯 개까지 그릴 수 있어요.") }
        val keyRow = LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL }
        keyRow.addView(HorizontalScrollView(act).apply { isHorizontalScrollBarEnabled = false; addView(keys) }, LinearLayout.LayoutParams(0, -2, 1f))
        keyRow.addView(addBtn, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = (8 * dp).toInt() })
        card.addView(keyRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * dp).toInt() })

        // the plane
        graph = GraphView(act)
        val frame = FrameLayout(act).apply { background = Ui.roundLine(Color.WHITE, 18f, Pal.LINE, act); clipToOutline = true; setPadding(1, 1, 1, 1) }
        Ui.shape(frame, 18f)
        frame.addView(graph, FrameLayout.LayoutParams(-1, -1))
        card.addView(frame, LinearLayout.LayoutParams(-1, 0, 1f).apply { topMargin = (10 * dp).toInt() })

        // what to mark
        val chips = LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL }
        fun chip(label: String, get: () -> Boolean, set: (Boolean) -> Unit): TextView {
            val t = TextView(act).apply { text = label; textSize = 13.5f; gravity = Gravity.CENTER; includeFontPadding = false; typeface = Ui.MEDIUM; isClickable = true
                setPadding((14 * dp).toInt(), (9 * dp).toInt(), (14 * dp).toInt(), (9 * dp).toInt()) }
            fun look() { t.background = Ui.rippled(if (get()) Pal.SEL else Pal.CARD2, 18f, act); t.setTextColor(if (get()) Pal.ACCENT else Pal.MUTED) }
            look()
            t.setOnClickListener { set(!get()); look(); graph.invalidate(); describe() }
            return t
        }
        chips.addView(chip("절편", { graph.showZeros }, { graph.showZeros = it }))
        chips.addView(chip("최대·최소", { graph.showTurns }, { graph.showTurns = it }), LinearLayout.LayoutParams(-2, -2).apply { leftMargin = (6 * dp).toInt() })
        chips.addView(chip("교점", { graph.showCross }, { graph.showCross = it }), LinearLayout.LayoutParams(-2, -2).apply { leftMargin = (6 * dp).toInt() })
        chips.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
        chips.addView(Ui.button(act, "처음 크기로", 0, Pal.MUTED) { graph.reset() })
        card.addView(chips, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (10 * dp).toInt() })

        info = Ui.text(act, "", 13.5f, Pal.TEXT2).apply { setLineSpacing(3 * dp, 1f); setTextIsSelectable(true) }
        val infoBox = ScrollView(act).apply { addView(info) }
        card.addView(infoBox, LinearLayout.LayoutParams(-1, (58 * dp).toInt()).apply { topMargin = (8 * dp).toInt() })

        val put = act.dlg.pill("노트에 넣기", true) { insert() }
        card.addView(put, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * dp).toInt() })

        graph.onPoints = { lastPts = it; describe() }
        val w = minOf((780 * dp).toInt(), root.width - (28 * dp).toInt())
        l.addView(card, FrameLayout.LayoutParams(w, -1, Gravity.CENTER_HORIZONTAL).apply { topMargin = (22 * dp).toInt(); bottomMargin = (18 * dp).toInt() })
        root.addView(l, FrameLayout.LayoutParams(-1, -1))
        // the keyboard takes the lower part of the screen: the card keeps to what is left
        l.setOnApplyWindowInsetsListener { v, ins ->
            val ime = if (android.os.Build.VERSION.SDK_INT >= 30) ins.getInsets(android.view.WindowInsets.Type.ime()).bottom else 0
            val lp = card.layoutParams as FrameLayout.LayoutParams
            val want = if (ime > 0) ime + (6 * dp).toInt() else (18 * dp).toInt()
            if (lp.bottomMargin != want) { lp.bottomMargin = want; lp.topMargin = if (ime > 0) (6 * dp).toInt() else (22 * dp).toInt(); card.layoutParams = lp }
            // with the keyboard up there is little room: the notes under the graph make way for it
            infoBox.visibility = if (ime > 0) View.GONE else View.VISIBLE
            put.visibility = if (ime > 0) View.GONE else View.VISIBLE
            ins
        }
        l.requestApplyInsets()
        layer = l
        l.animate().alpha(1f).setDuration(160)
        update()
    }

    private fun addRow(value: String) {
        val i = fields.size
        val row = LinearLayout(act).apply { gravity = Gravity.CENTER_VERTICAL }
        row.addView(DotView(act, GraphView.COLORS[i % GraphView.COLORS.size], 12f, 30))
        row.addView(Ui.text(act, "y =", 16f, Pal.TEXT2).apply { typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC); setPadding((2 * dp).toInt(), 0, (8 * dp).toInt(), 0) })
        val f = act.dlg.field("x에 대한 식  (예: x^2 - 3x + 2,  2sin(x),  1/x)", value).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_DONE or EditorInfo.IME_FLAG_NO_EXTRACT_UI
            typeface = Typeface.create("sans-serif", Typeface.NORMAL); textSize = 16f
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { update() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
            setOnFocusChangeListener { v, has -> if (has) lastFocus = v as EditText }
        }
        fields.add(f)
        row.addView(f, LinearLayout.LayoutParams(0, -2, 1f))
        row.addView(IconView(act, Icons.CLOSE, 36).apply { alpha = 0.55f; setOnClickListener {
            if (fields.size == 1) f.setText("") else { fields.remove(f); rows.removeView(row); if (lastFocus === f) lastFocus = null; recolor(); update() }
        } })
        rows.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (4 * dp).toInt() })
    }

    private fun recolor() {
        for (i in 0 until rows.childCount) ((rows.getChildAt(i) as LinearLayout).getChildAt(0) as DotView).apply { color = GraphView.COLORS[i % GraphView.COLORS.size]; invalidate() }
    }

    private fun type(s: String) {
        val f = lastFocus ?: fields.lastOrNull() ?: return
        val a = min(f.selectionStart, f.selectionEnd).coerceAtLeast(0); val b = max(f.selectionStart, f.selectionEnd).coerceAtLeast(0)
        f.text.replace(a, b, s)
    }

    private var errors: List<String?> = emptyList()

    private fun update() {
        val errs = ArrayList<String?>()
        val fs = fields.map { e ->
            val t = e.text.toString()
            if (t.isBlank()) { errs.add(null); e.background = Ui.round(Pal.CARD2, 16f, act); return@map null }
            try { Expr.parse(t).also { errs.add(null); e.background = Ui.round(Pal.CARD2, 16f, act) } }
            catch (x: Expr.Bad) { errs.add(x.message); e.background = Ui.roundLine(Pal.CARD2, 16f, Pal.DANGER, act); null }
        }
        errors = errs
        graph.fns = fs
        describe()
    }

    private fun describe() {
        if (layer == null) return
        val sb = StringBuilder()
        errors.forEachIndexed { i, e -> if (e != null) sb.append("${i + 1}번 식: $e\n") }
        val pts = lastPts
        val many = graph.fns.count { it != null } > 1
        fun list(kind: String, fn: Int) = pts.filter { it.kind == kind && it.fn == fn }.joinToString(",  ") { "(" + Analyze.num(it.x) + ", " + Analyze.num(it.y) + ")" }
        for ((i, f) in graph.fns.withIndex()) {
            f ?: continue
            val parts = ArrayList<String>()
            if (graph.showZeros) {
                val z = pts.filter { it.kind == "zero" && it.fn == i }
                parts.add("x절편 " + if (z.isEmpty()) "없음(보이는 범위)" else z.joinToString(", ") { Analyze.num(it.x) })
                val y0 = f.at(0.0)
                parts.add("y절편 " + if (y0.isNaN() || y0.isInfinite()) "없음" else Analyze.num(y0))
            }
            if (graph.showTurns) {
                list("max", i).takeIf { it.isNotEmpty() }?.let { parts.add("극대 $it") }
                list("min", i).takeIf { it.isNotEmpty() }?.let { parts.add("극소 $it") }
            }
            sb.append(if (many) "${"①②③④⑤⑥"[i]} " else "").append(parts.joinToString("   ·   ")).append('\n')
        }
        if (graph.showCross) {
            val cr = pts.filter { it.kind == "cross" }
            if (cr.isNotEmpty()) sb.append("교점 ").append(cr.joinToString(",  ") { "(" + Analyze.num(it.x) + ", " + Analyze.num(it.y) + ")" }).append('\n')
        }
        graph.picked?.let { q ->
            val name = when (q.kind) { "zero" -> "x절편"; "yint" -> "y절편"; "max" -> "극대"; "min" -> "극소"; else -> "교점" }
            sb.insert(0, "고른 점: $name (" + Analyze.num(q.x) + ", " + Analyze.num(q.y) + ")\n")
        }
        if (sb.isEmpty()) sb.append("식을 적으면 그래프가 그려져요. 끌어서 옮기고 두 손가락으로 크기를 바꿔요.")
        info.text = sb.toString().trimEnd()
    }

    private var lastPts: List<Analyze.Pt> = emptyList()

    private fun insert() {
        val d = act.doc ?: run { act.toast("먼저 PDF나 노트를 여세요"); return }
        if (graph.fns.all { it == null }) { act.toast("그릴 식이 없어요."); return }
        val bmp = graph.picture(1400)
        val bytes = java.io.ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val sha = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }
        val src = "$sha.png"
        try {
            val dir = d.store.imgDir(d.file); dir.mkdirs()
            File(dir, src).writeBytes(bytes)
        } catch (e: Exception) { act.toast("그림을 저장하지 못했어요."); return }
        val w = (act.view.visibleWidthPt() * 0.62f).coerceIn(150f, 380f)
        close()
        act.view.placePicture(src, w, w * bmp.height / bmp.width)
        act.setTool("lasso")
        act.toast("그래프를 넣었어요. 끌어서 옮기거나 모서리로 크기를 바꾸세요.")
    }
}
