package com.sidetab.notes

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs

/** The panel beside the pages for a test (Exam): against the clock it takes the answers and nothing else;
 *  afterwards (or without a clock at all) the answer and the solution of the problem being looked at are a
 *  press away, with what was right and wrong. It follows the page on the screen and stays open while
 *  writing. Everything it keeps is in Meta, so the laptop shows the same. */
@SuppressLint("ClickableViewAccessibility")
class ExamPanel(private val act: MainActivity) {
    val root = FrameLayout(act)
    private val dp = act.resources.displayMetrics.density
    private fun px(v: Float) = (v * dp).toInt()
    private val prefs = act.getSharedPreferences("sidetab", 0)
    private var exam: Exam? = null
    private var doc: OpenDoc? = null
    private var cur: Exam.Problem? = null
    private var filter = "all"
    private var ansShown = false
    private var solShown = false
    private var wide = false
    private var grid = false            // the numbers are shown while taking it
    private var pinned = false
    private var gen = 0
    private val bitmaps = ArrayList<Bitmap>()

    /** a scrolling part that takes the room it needs, up to a limit */
    private class Body(ctx: Context) : ScrollView(ctx) {
        var most = 2000
        override fun onMeasure(w: Int, h: Int) = super.onMeasure(w, MeasureSpec.makeMeasureSpec(most.coerceAtLeast(0), MeasureSpec.AT_MOST))
    }
    private val card = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; background = Ui.round(Pal.POP, 22f, act); isClickable = true }
    private val head = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(px(6f), px(6f), px(6f), 0) }
    private val numText = Ui.text(act, "", 19f, Pal.TEXT).apply { typeface = Ui.MEDIUM; gravity = Gravity.CENTER }
    private val srcText = Ui.text(act, "", 12f, Pal.MUTED).apply { isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.END; gravity = Gravity.CENTER }
    private val moreBtn = IconView(act, Icons.MORE, 40).apply { tint = Pal.MUTED; setOnClickListener { more(it) } }
    private val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding(px(14f), px(8f), px(14f), px(6f)) }
    private val body = Body(act).apply { addView(col) }
    private val foot = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(px(14f), px(6f), px(14f), px(12f)) }
    private var timeText: TextView? = null
    private var timeBar: Bar? = null

    val showing get() = root.visibility == View.VISIBLE
    val available get() = exam != null
    /** the ✓ buttons beside the problems on the pages changed (another document, a problem marked) */
    var onSpots: (() -> Unit)? = null

    // ---- what is kept
    private val rel get() = doc?.rel ?: ""
    private val problems get() = exam?.problems ?: emptyList()
    private fun mark(n: Int) = Meta.str("X:$rel#$n")
    private fun given(n: Int) = Meta.str("Y:$rel#$n") ?: ""
    private val run: JSONObject? get() = Meta["E:$rel"] as? JSONObject
    /** a test is under way: answers and solutions are covered */
    val taking get() = exam != null && run?.let { it.optLong("done") == 0L } == true
    private fun used(): Long = run?.let { it.optLong("u") + (it.optLong("s").let { s -> if (s > 0) System.currentTimeMillis() - s else 0 }) } ?: 0
    private fun only(): Set<Int>? = run?.optJSONArray("only")?.let { a -> (0 until a.length()).map { a.optInt(it) }.toSet() }
    private fun list(): List<Exam.Problem> {
        if (taking) { val o = only() ?: return problems; return problems.filter { it.n in o } }
        return when (filter) { "x" -> problems.filter { mark(it.n) == "x" }; "left" -> problems.filter { mark(it.n) == null }; else -> problems }
    }

    init {
        root.visibility = View.GONE
        Ui.shape(card, 22f, 14f)
        head.addView(IconView(act, Icons.BACK, 40).apply { setOnClickListener { step(-1) } })
        val titles = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(px(8f), px(6f), px(8f), px(6f)) }
        titles.addView(numText, LinearLayout.LayoutParams(-1, -2))
        titles.addView(srcText, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(3f) })
        head.addView(titles, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(IconView(act, Icons.BACK, 40).apply { rotation = 180f; setOnClickListener { step(1) } })
        head.addView(moreBtn)
        head.addView(IconView(act, Icons.CLOSE, 40).apply { tint = Pal.MUTED; setOnClickListener { show(false) } })
        card.addView(head)
        card.addView(body, LinearLayout.LayoutParams(-1, -2))
        card.addView(foot, LinearLayout.LayoutParams(-1, -2))
        root.addView(card, FrameLayout.LayoutParams(-1, -2))
        // the panel can be pushed out of the way by its title
        var sx = 0f; var sy = 0f; var tx = 0f; var ty = 0f; var moved = false
        titles.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { sx = e.rawX; sy = e.rawY; tx = root.translationX; ty = root.translationY; moved = false }
                MotionEvent.ACTION_MOVE -> if (moved || abs(e.rawX - sx) + abs(e.rawY - sy) > 10 * dp) {
                    moved = true
                    val st = root.parent as View
                    root.translationX = (tx + e.rawX - sx).coerceIn(-(root.left - 6 * dp), maxOf(0f, st.width - root.right - 6 * dp))
                    root.translationY = (ty + e.rawY - sy).coerceIn(0f, maxOf(0f, st.height - root.top - 120 * dp))
                }
                MotionEvent.ACTION_UP -> if (!moved) jump()
            }
            true
        }
    }

    // ---- small parts
    private fun pill(label: String, on: Boolean = false, color: Int = Pal.ACCENT, click: () -> Unit) = TextView(act).apply {
        text = label; textSize = 14f; gravity = Gravity.CENTER; typeface = Ui.MEDIUM; includeFontPadding = false
        setTextColor(if (on) Color.WHITE else Pal.TEXT); background = Ui.rippled(if (on) color else Pal.CARD2, 15f, act)
        setPadding(px(14f), px(12f), px(14f), px(12f))
        isClickable = true; Ui.press(this); setOnClickListener { click() }
    }
    private fun row(top: Float = 8f) = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }.also { col.addView(it, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(top) }) }
    private fun LinearLayout.add(v: View, weight: Float = 0f, left: Float = 8f) = addView(v, LinearLayout.LayoutParams(if (weight > 0) 0 else -2, -2, weight).apply { if (childCount > 0) leftMargin = px(left) })
    private fun small(s: String, color: Int = Pal.MUTED) = Ui.text(act, s, 12.5f, color)

    /** right / wrong / left as one line, or how much time is left */
    private class Bar(ctx: Context) : View(ctx) {
        var parts: List<Pair<Float, Int>> = emptyList(); set(v) { field = v; invalidate() }
        private val p = Paint(Paint.ANTI_ALIAS_FLAG); private val clip = android.graphics.Path()
        override fun onDraw(c: Canvas) {
            val sum = parts.sumOf { it.first.toDouble() }.toFloat(); if (sum <= 0f) return
            clip.rewind(); clip.addRoundRect(0f, 0f, width.toFloat(), height.toFloat(), height / 2f, height / 2f, android.graphics.Path.Direction.CW); c.clipPath(clip)
            var x = 0f
            for ((v, col) in parts) { val w = width * v / sum; p.color = col; c.drawRect(x, 0f, x + w, height.toFloat(), p); x += w }
        }
    }

    // ---- which document, which problem
    fun docChanged(d: OpenDoc?) {
        val same = d != null && d.rel == doc?.rel
        doc = d?.takeIf { !it.hwp }
        exam = doc?.let { Exam.load(it.file) }
        cur = if (same) problems.firstOrNull { it.n == cur?.n } else null
        if (!same) { filter = "all"; ansShown = false; solShown = false }
        if (exam == null) show(false)
        else if (taking && !same) { if (!showing) show(true) else follow(true) }
        else if (showing) { if (cur == null) follow(true) else draw() }
        tickSoon(); onSpots?.invoke()
    }

    /** Marks or answers came from the laptop (or were set here). */
    fun metaChanged(keys: Set<String>) {
        if (exam == null) return
        val mine = keys.filter { it.length > 2 && it[0] in "XYNEH" && (it.startsWith("$rel#", 2) || it.substring(2) == rel) }
        if (mine.isEmpty()) return
        if (mine.any { it[0] == 'X' || it[0] == 'E' }) onSpots?.invoke()
        tickSoon()
        // (not while an answer is being typed)
        if (showing && !(root.findFocus() is EditText && mine.all { it[0] == 'Y' })) draw()
    }

    fun show(on: Boolean) {
        if (on && exam == null) return
        val was = showing
        pinned = false
        if (on) {
            root.visibility = View.VISIBLE; place()
            if (!was) { root.alpha = 0f; root.scaleX = 0.97f; root.scaleY = 0.97f; root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(180).setInterpolator(Ui.EASE).start() }
            follow(true)
        } else { hideKeys(); clearPictures(); root.visibility = View.GONE }
    }
    private fun hideKeys() { root.findFocus()?.let { (act.getSystemService(Context.INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(it.windowToken, 0); it.clearFocus() } }

    private fun place() {
        val stage = root.parent as? View ?: return
        val w = if (wide || solShown) minOf(px(660f), (stage.width * 0.56f).toInt()).coerceAtLeast(minOf(px(390f), stage.width - px(20f))) else minOf(px(390f), stage.width - px(20f))
        val lp = root.layoutParams as FrameLayout.LayoutParams
        if (lp.width != w) { lp.width = w; root.requestLayout() }
        body.most = stage.height - lp.topMargin - px(130f)
    }

    /** The page on the screen changed: the panel goes to the problem there. */
    fun follow(force: Boolean = false) {
        val e = exam ?: return
        if (!showing || (!force && (pinned || solShown || root.findFocus() is EditText))) return
        val (pg, y) = act.view.lookingAt()
        val l = list().ifEmpty { problems }
        // (several problems on the page: the one chosen stays while it is in sight)
        if (!force && cur?.page == pg) return
        val p = e.at(pg, y, l) ?: return
        if (force || p !== cur) { cur = p; ansShown = false; solShown = false; draw() }
    }

    private fun step(d: Int) {
        val l = list()
        val i = l.indexOf(cur)
        go(if (i < 0) l.firstOrNull { it.n > (cur?.n ?: 0) } ?: l.firstOrNull() else l.getOrNull(i + d))
    }
    private fun go(p: Exam.Problem?) {
        p ?: return
        hideKeys()
        cur = p; ansShown = false; solShown = false
        if (p.page != act.view.cur || p.box == null) act.view.showPlace(p.page, RectF(0f, p.y, 10f, p.y + 10f)) else act.view.showPlace(p.page, RectF(p.box.left, p.box.top, p.box.left + 10f, p.box.top + 10f))
        draw()
    }
    private fun jump() {
        act.dlg.input("문제 번호", "", "1 ~ ${problems.lastOrNull()?.n ?: 1}", ok = "가기") { s -> s.trim().toIntOrNull()?.let { n -> problems.firstOrNull { it.n == n }?.let { go(it) } ?: act.toast("${n}번 문제는 없어요.") } }
    }

    /** Where each problem's button goes (page points) and how it was marked. */
    fun spots(): List<NoteView.ExamSpot> {
        val e = exam ?: return emptyList(); val d = act.doc ?: return emptyList()
        val t = taking; val o = only()
        return e.problems.filter { it.page in 0 until d.pdf.pageCount && (!t || o == null || it.n in o) }.map { p ->
            val sz = d.pdf.sizes[p.page]; val b = p.box; val m = if (t) null else mark(p.n)
            if (b != null) NoteView.ExamSpot(p.n, p.page, b.right.coerceIn(40f, sz[0] - 2f), b.top.coerceIn(0f, sz[1] - 20f), m)
            else NoteView.ExamSpot(p.n, p.page, sz[0] - 14f, p.y.coerceIn(0f, sz[1] - 20f), m)
        }
    }

    /** A problem's button on the page was pressed: its answer and solution right away (its answer sheet
     *  while a test is under way). Pressed again: hidden. */
    fun reveal(n: Int) {
        val p = problems.firstOrNull { it.n == n } ?: return
        if (showing && cur === p && (taking || ansShown || solShown)) { show(false); return }
        if (!showing) show(true)
        pinned = true                 // (stays on this problem while the page is scrolled, until closed)
        cur = p
        if (!taking) { ansShown = p.ans.isNotEmpty(); solShown = p.sol.isNotEmpty() }
        draw()
    }
    fun showAnswer(on: Boolean) { ansShown = on; draw() }
    fun showSolution(on: Boolean) { solShown = on; draw() }

    // ------------------------------------------------------------------------------------ the panel
    private fun draw() {
        val p = cur ?: list().firstOrNull() ?: problems.firstOrNull() ?: return
        cur = p
        val l = list(); val i = l.indexOf(p)
        numText.text = "${p.n}번"
        srcText.text = (if (i < 0) "" else "${i + 1} / ${l.size}") + (p.title.trim().let { if (it.isEmpty() || it == "${p.n}번" || it == "${p.n}") "" else " · $it" })
        moreBtn.visibility = if (taking) View.GONE else View.VISIBLE
        place(); clearPictures()
        val y = body.scrollY
        col.removeAllViews(); foot.removeAllViews(); timeText = null; timeBar = null
        if (taking) drawTaking(p) else drawReview(p)
        if (!solShown) body.post { body.scrollTo(0, y) }
    }

    private fun drawTaking(p: Exam.Problem) {
        val r = run ?: return
        val lim = r.optInt("lim"); val going = r.optLong("s") > 0
        row(2f).apply {
            timeText = Ui.text(act, "", 25f, Pal.TEXT).apply { typeface = Ui.MEDIUM; fontFeatureSettings = "tnum" }.also { add(it) }
            add(small(if (lim > 0) "${lim}분 시험" else "시간 제한 없음"), 1f)
            add(pill(if (going) "멈추기" else "이어서 하기", !going) { pause() })
        }
        if (lim > 0) timeBar = Bar(act).also { col.addView(it, LinearLayout.LayoutParams(-1, px(5f)).apply { topMargin = px(8f) }) }
        if (!going) col.addView(small("멈춰 두었어요. 이어서 하기를 누르면 시간이 다시 가요."), LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(14f) })
        else if (p.kind == "choice") {
            val most = maxOf(5, problems.maxOf { q -> q.ans.maxOfOrNull { Exam.CIRC.indexOf(it) + 1 } ?: 0 })
            val many = p.ans.count { it in Exam.CIRC } > 1
            val g = given(p.n)
            row(14f).apply {
                for (k in 0 until most) {
                    val c = Exam.CIRC[k]; val on = c in g
                    val size = if (most > 6) 34f else 46f
                    val b = Ui.text(act, "${k + 1}", 17f, if (on) Color.WHITE else Pal.TEXT).apply {
                        gravity = Gravity.CENTER; typeface = Ui.MEDIUM; background = Ui.rippled(if (on) Pal.ACCENT else Pal.CARD2, size / 2, act); isClickable = true; Ui.press(this, 0.9f)
                        setOnClickListener {
                            val v = if (many) Exam.CIRC.filter { x -> if (x == c) !on else x in g }.toList().joinToString(",") else if (on) "" else c.toString()
                            put("Y#${p.n}" to v.ifEmpty { null })
                            if (v.isNotEmpty() && !many) root.postDelayed({ if (taking && cur?.n == p.n && list().lastOrNull() !== cur) step(1) }, 260)
                        }
                    }
                    if (k > 0) addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
                    addView(b, LinearLayout.LayoutParams(px(size), px(size)))
                }
            }
        } else {
            val f = act.dlg.field(if (p.kind == "short") "답" else "답 (종이에 썼으면 비워 둬도 돼요)", given(p.n)).apply { isSingleLine = true; imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_NEXT }
            fun keep() { val v = f.text.toString().trim(); if (v != given(p.n)) put("Y#${p.n}" to v.ifEmpty { null }) }
            f.setOnEditorActionListener { _, _, _ -> keep(); step(1); true }
            f.setOnFocusChangeListener { _, has -> if (!has) keep() }
            col.addView(f, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(14f) })
        }
        val l = list(); val n = l.count { given(it.n).isNotEmpty() }
        if (grid) numbers(l)
        foot.addView(pill(if (grid) "번호 접기" else "$n / ${l.size}") { grid = !grid; draw() })
        foot.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
        foot.addView(pill("제출하기", true) { submit(false) })
        tick()
    }

    private fun drawReview(p: Exam.Problem) {
        val m = mark(p.n); val g = given(p.n); val x = problems.count { mark(it.n) == "x" }; val o = problems.count { mark(it.n) == "o" }
        row(2f).apply {
            add(pill(if (ansShown) "답 가리기" else "답 보기", ansShown) { if (p.ans.isEmpty()) act.toast("정답 글자가 없어요. 해설을 봐 주세요.") else { ansShown = !ansShown; draw() } }.apply { if (p.ans.isEmpty()) alpha = 0.45f }, 1f)
            add(pill(if (solShown) "해설 닫기" else "해설 보기", solShown) { if (p.sol.isEmpty()) act.toast("해설 자리를 찾지 못했어요.") else { solShown = !solShown; draw() } }.apply { if (p.sol.isEmpty()) alpha = 0.45f }, 1f)
            add(pill("○", m == "o", Pal.GOOD) { put("X#${p.n}" to if (m == "o") null else "o") })
            add(pill("✕", m == "x", Pal.DANGER) { put("X#${p.n}" to if (m == "x") null else "x") }, left = 6f)
        }
        if (g.isNotEmpty() || ansShown) row(12f).apply {
            if (g.isNotEmpty()) { add(small("내 답")); add(Ui.text(act, g, 19f, when (m) { "o" -> Pal.GOOD; "x" -> Pal.DANGER; else -> Pal.TEXT }).apply { typeface = Ui.MEDIUM }, left = 8f) }
            if (ansShown) { add(small("정답"), left = 22f); add(Ui.text(act, p.ans, if (p.ans.length > 12) 15f else 21f, Pal.ACCENT).apply { typeface = Ui.MEDIUM }, 1f) }
        }
        if (solShown) drawSolution(p)
        else {
            Bar(act).also { it.parts = listOf(o.toFloat() to Pal.GOOD, x.toFloat() to Pal.DANGER, (problems.size - o - x).toFloat() to Pal.CARD3); col.addView(it, LinearLayout.LayoutParams(-1, px(6f)).apply { topMargin = px(16f) }) }
            val last = Meta.live("H:$rel#").maxByOrNull { it.key.toLongOrNull() ?: 0 }?.value as? JSONObject
            col.addView(small("맞음 $o · 틀림 $x · 남음 ${problems.size - o - x}" + (last?.let { " · 지난 시험 ${mins(it.optLong("u"))}" } ?: "")), LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8f) })
            row(12f).apply {
                for ((k, t) in listOf("all" to "전체", "x" to "틀린 문제", "left" to "남은 문제")) add(pill(t, filter == k) { filter = k; val l = list(); if (l.isNotEmpty() && cur !in l) go(l[0]) else draw() }, 1f, 6f)
            }
            val l = list()
            if (l.isEmpty()) col.addView(small(if (filter == "x") "틀린 문제가 없어요." else "모두 풀었어요."), LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(14f); bottomMargin = px(6f) }) else numbers(l)
        }
        if (x > 0) foot.addView(pill("오답노트 $x") { wrong() })
        foot.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f))
        foot.addView(pill("시험 보기", true) { start() })
    }

    private fun numbers(l: List<Exam.Problem>) {
        val t = taking; val per = 8
        val g = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        for (r in l.chunked(per)) {
            val line = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
            for (p in r) {
                val m = if (t) null else mark(p.n); val here = p === cur
                val bg = when { m == "o" -> Pal.GOOD; m == "x" -> Pal.DANGER; t && given(p.n).isNotEmpty() -> Pal.ACCENT; else -> Pal.CARD2 }
                val b = Ui.text(act, p.n.toString(), 14f, if (bg != Pal.CARD2) Color.WHITE else if (here) Pal.ACCENT else Pal.TEXT2).apply {
                    gravity = Gravity.CENTER; typeface = Ui.MEDIUM; isClickable = true; setOnClickListener { go(p) }
                    background = if (here) android.graphics.drawable.GradientDrawable().apply { cornerRadius = 11 * dp; setColor(bg); setStroke(px(2.2f), if (bg == Pal.CARD2) Pal.ACCENT else Pal.TEXT) } else Ui.rippled(bg, 11f, act)
                }
                line.addView(b, LinearLayout.LayoutParams(0, px(38f), 1f).apply { setMargins(px(2.5f), px(2.5f), px(2.5f), px(2.5f)) })
            }
            for (k in r.size until per) line.addView(View(act), LinearLayout.LayoutParams(0, 1, 1f).apply { setMargins(px(2.5f), 0, px(2.5f), 0) })
            g.addView(line)
        }
        col.addView(g, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(12f) })
    }

    private fun clearPictures() { gen++; bitmaps.forEach { it.recycle() }; bitmaps.clear() }
    private fun drawSolution(p: Exam.Problem) {
        val d = act.doc ?: return
        val my = gen
        val w = (root.layoutParams as FrameLayout.LayoutParams).width - px(28f)
        for (s in p.sol) {
            if (s.page !in 0 until d.pdf.pageCount || s.box.width() < 4f || s.box.height() < 4f) continue
            val iv = ImageView(act).apply { scaleType = ImageView.ScaleType.FIT_XY; setBackgroundColor(Color.WHITE) }
            col.addView(iv, LinearLayout.LayoutParams(w, (s.box.height() * w / s.box.width()).toInt().coerceAtLeast(1)).apply { topMargin = if (s === p.sol[0]) px(12f) else 0 })
            d.pdf.render(s.page, minOf(w / s.box.width(), 3.4f), s.box, { my == gen }) { bmp -> if (my != gen) bmp.recycle() else { bitmaps.add(bmp); iv.setImageBitmap(bmp) } }
        }
        body.scrollTo(0, 0)
    }

    /** "X#12" -> X:<rel>#12, "E" -> E:<rel> */
    private fun put(vararg c: Pair<String, Any?>) = Meta.put(c.associate { (k, v) -> "${k[0]}:$rel${k.substring(1)}" to v })

    // ------------------------------------------------------------------------------------ the clock
    private val ticker = Runnable { tick() }
    private var ending = false
    private fun tickSoon() { root.removeCallbacks(ticker); if (taking) root.post(ticker) }
    private fun tick() {
        root.removeCallbacks(ticker)
        val r = run ?: return
        if (!taking) return
        val u = used(); val lim = r.optInt("lim") * 60000L
        timeText?.apply { text = clock(if (lim > 0) lim - u else u); setTextColor(if (lim > 0 && lim - u < 300_000) Pal.DANGER else Pal.TEXT) }
        timeBar?.parts = listOf(maxOf(0L, lim - u).toFloat() to (if (lim - u < 300_000) Pal.DANGER else Pal.ACCENT), minOf(lim, u).toFloat() to Pal.CARD3)
        if (r.optLong("s") == 0L) return
        if (lim in 1..u && !ending) {
            ending = true                     // (a moment later: the laptop may be ending it right now)
            root.postDelayed({ ending = false; if (taking && run?.optLong("s") != 0L) { act.toast("시간이 다 됐어요. 답안을 제출했어요."); submit(true) } }, 1200)
            return
        }
        root.postDelayed(ticker, 1000 - u % 1000)
    }
    private fun clock(ms: Long): String { val s = Math.max(0, Math.round(ms / 1000.0)); val h = s / 3600; return (if (h > 0) "$h:" else "") + String.format(java.util.Locale.US, "%02d:%02d", s / 60 % 60, s % 60) }
    private fun mins(ms: Long): String { val m = Math.round(ms / 60000.0); return if (m < 1) "1분 안" else if (m < 60) "${m}분" else "${m / 60}시간" + (if (m % 60 > 0) " ${m % 60}분" else "") }

    private fun start() {
        val x = problems.filter { mark(it.n) == "x" }; val left = problems.filter { mark(it.n) == null }
        val sets = listOfNotNull("전체 ${problems.size}" to problems, if (x.isNotEmpty()) "틀린 것 ${x.size}" to x else null, if (left.isNotEmpty() && left.size < problems.size) "남은 것 ${left.size}" to left else null)
        var which = if (filter == "x" && x.isNotEmpty()) 1 else if (filter == "left" && sets.size > 1) sets.size - 1 else 0
        var lim = prefs.getInt("examLim", 50)
        act.dlg.card("시험 보기", 480, typing = true) { c, close ->
            fun seg(items: List<String>, now: () -> Int, pick: (Int) -> Unit) = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL; background = Ui.round(Pal.CARD2, 14f, act); setPadding(px(3f), px(3f), px(3f), px(3f))
                fun paint() { for (i in 0 until childCount) (getChildAt(i) as TextView).apply { val on = i == now(); setTextColor(if (on) Color.WHITE else Pal.TEXT2); background = if (on) Ui.round(Pal.ACCENT, 11.5f, act) else null } }
                items.forEachIndexed { i, t -> addView(Ui.text(act, t, 14f).apply { gravity = Gravity.CENTER; typeface = Ui.MEDIUM; setPadding(0, px(11f), 0, px(11f)); isClickable = true; setOnClickListener { pick(i); paint() } }, LinearLayout.LayoutParams(0, -2, 1f)) }
                paint(); tag = Runnable { paint() }
            }
            fun label(s: String, top: Float) = c.addView(small(s), LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(top); bottomMargin = px(8f); leftMargin = px(2f) })
            label("풀 문제", 0f); c.addView(seg(sets.map { it.first }, { which }) { which = it })
            label("제한 시간", 18f)
            val times = listOf(0, 30, 50, 80, 100)
            val own = act.dlg.field("직접 입력 (분)", if (lim !in times) "$lim" else "").apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER }
            val ts = seg(listOf("없음", "30분", "50분", "80분", "100분"), { times.indexOf(lim) }) { lim = times[it]; own.setText("") }
            c.addView(ts); c.addView(own, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8f) })
            own.addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(e: android.text.Editable?) { e.toString().toIntOrNull()?.let { lim = it.coerceIn(0, 600); (ts.tag as Runnable).run() } }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, d: Int) {}
            })
            c.addView(small("시험을 보는 동안 정답과 해설은 가려져요. 객관식과 단답형은 제출하면 바로 채점돼요. 풀 문제의 지난 답과 ○✕ 표시는 지워져요.").apply { setLineSpacing(0f, 1.4f) }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(16f) })
            act.dlg.buttons(c, act.dlg.pill("취소", false) { close() }, act.dlg.pill("시작하기", true) {
                close()
                prefs.edit().putInt("examLim", lim).apply()
                val l = sets[which].second
                val ch = HashMap<String, Any?>()
                for (p in l) for (k in "XYN") if (Meta["$k:$rel#${p.n}"] != null) ch["$k:$rel#${p.n}"] = null
                ch["E:$rel"] = JSONObject().put("s", System.currentTimeMillis()).put("u", 0).put("lim", lim).put("done", 0).put("only", if (which == 0) JSONObject.NULL else JSONArray(l.map { it.n }))
                filter = "all"; grid = false
                Meta.put(ch); go(l.firstOrNull())
            })
        }
    }

    private fun pause() {
        val r = JSONObject((run ?: return).toString())
        if (r.optLong("s") > 0) r.put("u", used()).put("s", 0) else r.put("s", System.currentTimeMillis())
        put("E" to r)
    }

    private fun submit(now: Boolean) {
        hideKeys()
        val l = list(); val blank = l.count { given(it.n).isEmpty() && it.kind != "essay" }
        if (!now) { act.dlg.message("답안을 제출할까요?", if (blank > 0) "아직 답을 쓰지 않은 문제가 ${blank}개 있어요." else "제출하면 정답과 해설을 볼 수 있어요.", "제출하기", "더 풀기") { if (taking) finish(l) }; return }
        finish(l)
    }

    /** The end of a try: what can be told from the answers alone is marked. */
    private fun finish(l: List<Exam.Problem>) {
        val r = run ?: return
        val now = System.currentTimeMillis()
        var u = used(); r.optInt("lim").let { if (it > 0) u = minOf(u, it * 60000L) }
        val any = l.any { given(it.n).isNotEmpty() }
        val ch = HashMap<String, Any?>(); val left = ArrayList<Exam.Problem>(); var o = 0; var x = 0
        for (p in l) {
            var v = Exam.judge(given(p.n), p.ans)
            if (v == null && p.kind == "choice" && given(p.n).isEmpty() && any) v = false        // (nothing typed at all: the answers are on the paper)
            if (v == null) left.add(p) else { ch["X:$rel#${p.n}"] = if (v) "o" else "x"; if (v) o++ else x++ }
        }
        ch["E:$rel"] = JSONObject().put("s", 0).put("u", u).put("lim", r.optInt("lim")).put("done", now).put("only", r.opt("only") ?: JSONObject.NULL)
        ch["H:$rel#$now"] = JSONObject().put("o", o).put("x", x).put("n", l.size).put("u", u)
        filter = "all"; ansShown = false; solShown = false
        Meta.put(ch)
        if (!showing) show(true)
        act.dlg.card("채점 결과", 420) { c, close ->
            if (o + x > 0) c.addView(Ring(act, o, o + x), LinearLayout.LayoutParams(px(150f), px(150f)).apply { gravity = Gravity.CENTER_HORIZONTAL })
            c.addView(Ui.text(act, "걸린 시간 ${mins(u)}", 14f, Pal.MUTED).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(14f) })
            fun line(v: View) = c.addView(v, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8f) })
            if (left.isNotEmpty()) {
                line(Ui.text(act, "풀이를 보고 채점할 문제가 ${left.size}개 있어요.", 14.5f, Pal.TEXT2).apply { gravity = Gravity.CENTER; setPadding(0, px(10f), 0, px(4f)) })
                line(pill("해설 보고 채점하기", true) { close(); filter = "left"; go(left[0]) })
            }
            if (x > 0) line(pill("틀린 ${x}문제 보기") { close(); filter = "x"; go(problems.firstOrNull { mark(it.n) == "x" }) })
            act.dlg.buttons(c, act.dlg.pill("확인", true) { close() })
        }
    }

    /** how many were right, as a ring that fills */
    private class Ring(ctx: Context, val o: Int, val n: Int) : View(ctx) {
        private val d = resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = Ui.MEDIUM }
        private var f = 0f
        init { android.animation.ValueAnimator.ofFloat(0f, 1f).apply { duration = 750; interpolator = Ui.EASE; addUpdateListener { f = it.animatedValue as Float; invalidate() }; start() } }
        override fun onDraw(c: Canvas) {
            val w = 13 * d; val r = RectF(w, w, width - w, height - w)
            p.style = Paint.Style.STROKE; p.strokeWidth = w; p.strokeCap = Paint.Cap.ROUND
            p.color = Pal.CARD3; c.drawArc(r, 0f, 360f, false, p)
            p.color = Pal.GOOD; if (o > 0) c.drawArc(r, -90f, 360f * o / n * f, false, p)
            p.style = Paint.Style.FILL; p.color = Pal.TEXT; p.textSize = 38 * d; c.drawText("$o", width / 2f, height / 2f + 9 * d, p)
            p.color = Pal.MUTED; p.textSize = 14 * d; c.drawText("/ $n", width / 2f, height / 2f + 31 * d, p)
        }
    }

    // ------------------------------------------------------------------------------------ with the laptop
    private fun wrong() {
        val d = doc ?: return
        if (!act.sync.isOnline) { act.toast("오답노트는 노트북과 연결됐을 때 만들 수 있어요."); return }
        act.toast("틀린 문제를 모으는 중…")
        act.sync.post("/api/x/wrong", JSONObject().put("rel", d.rel)) { j ->
            if (j?.optBoolean("ok") != true) act.toast(j?.optString("msg")?.ifEmpty { null } ?: "만들지 못했어요.")
            else act.dlg.message("오답노트를 만들었어요", "틀린 ${j.optInt("n")}문제를 풀 자리와 함께 모았어요. 해설은 뒤에 있어요.", "열기", "나중에") { act.sync.download(j.optString("rel"), open = true) }
        }
    }

    private fun more(at: View) {
        val p = cur ?: return
        act.dlg.menu(at, listOfNotNull(
            Dlg.Item("${p.n}번 고치기", icon = Icons.EDIT) { edit(p) },
            Dlg.Item("빠진 문제 넣기", icon = Icons.PLUS) { edit(null) },
            Dlg.Item(if (wide) "패널 좁게" else "패널 넓게", icon = Icons.FIT) { wide = !wide; draw() },
            Dlg.Item("답과 표시 모두 지우기", danger = true, sep = true, icon = Icons.TRASH) { act.dlg.message("답과 표시를 모두 지울까요?", "○✕ 표시와 쓴 답이 노트북에서도 지워져요. 필기는 그대로예요.", "지우기", "취소", danger = true) {
                val ch = HashMap<String, Any?>(); ch["E:$rel"] = null
                for (k in "XYN") for (n in Meta.live("$k:$rel#").keys) ch["$k:$rel#$n"] = null
                Meta.put(ch)
            } }))
    }

    private fun changed(n: Int) { val d = doc ?: return; act.sync.examChanged(d.rel); exam = Exam.load(d.file); cur = problems.firstOrNull { it.n == n } ?: problems.firstOrNull(); draw(); onSpots?.invoke() }

    private fun edit(p: Exam.Problem?) {
        val d = doc ?: return
        act.dlg.card(p?.let { "${it.n}번 고치기" } ?: "빠진 문제 넣기", 460, typing = true) { c, close ->
            val num = if (p == null) act.dlg.field("번호", "${(problems.lastOrNull()?.n ?: 0) + 1}").apply { inputType = android.text.InputType.TYPE_CLASS_NUMBER }.also { c.addView(it) } else null
            fun n() = p?.n ?: num?.text.toString().toIntOrNull() ?: 0
            val a = act.dlg.field("정답  예: ③ 또는 12", p?.ans ?: "")
            c.addView(a, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8f) })
            val circ = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
            for (x in Exam.CIRC.take(5)) circ.addView(pill(x.toString()) { val t = a.text.toString(); a.setText(if (x in t) t.replace(x.toString(), "").trim(',', ' ') else if (t.any { it in Exam.CIRC }) "$t,$x" else x.toString()) }, LinearLayout.LayoutParams(0, -2, 1f).apply { if (circ.childCount > 0) leftMargin = px(6f) })
            c.addView(circ, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8f) })
            fun area(sol: Boolean) {
                val k = n(); if (k <= 0) { act.toast("번호를 적어 주세요."); return }
                val ans = a.text.toString().trim(); close(); show(false)
                act.pickArea(if (sol) "${k}번의 해설을 둘러싸 주세요" else "${k}번 문제를 둘러싸 주세요") { pg, r ->
                    fun q(v: Float) = Math.round(v * 10) / 10.0
                    Exam.fix(d.file, k) { o ->
                        o.put("ans", ans)
                        if (sol) o.put("sol", JSONArray().put(JSONArray().put(pg).put(q(r.left)).put(q(r.top)).put(q(r.right)).put(q(r.bottom))))
                        else { o.put("page", pg).put("y", q(r.top)).put("box", JSONArray().put(q(r.left)).put(q(r.top)).put(q(r.right)).put(q(r.bottom))); o.remove("more") }
                    }
                    if (doc === d) { changed(k); show(true); cur = problems.firstOrNull { it.n == k }; draw() }
                }
            }
            val places = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
            places.addView(pill(if (p == null) "문제 자리 잡기" else "문제 자리 다시 잡기") { area(false) }, LinearLayout.LayoutParams(0, -2, 1f))
            if (p != null) places.addView(pill("해설 자리 잡기") { area(true) }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = px(8f) })
            c.addView(places, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(14f) })
            if (p != null) {
                c.addView(Ui.text(act, "이 문제 빼기", 14f, Pal.DANGER).apply { setPadding(px(4f), px(18f), 0, 0); isClickable = true; setOnClickListener { close(); Exam.fix(d.file, p.n, null); changed(p.n) } })
                act.dlg.buttons(c, act.dlg.pill("취소", false) { close() }, act.dlg.pill("저장", true) { close(); Exam.fix(d.file, p.n) { it.put("ans", a.text.toString().trim()) }; changed(p.n) })
            } else act.dlg.buttons(c, act.dlg.pill("취소", false) { close() })
        }
    }
}

/** "모의고사로 만들기": which PDFs belong together, what was found in them (shown on the pages), and the
 *  test is made. The laptop does the finding. */
object ExamMaker {
    fun show(act: MainActivity, rel: String) {
        val sync = act.sync
        if (!sync.isOnline) { act.toast("모의고사 만들기는 노트북과 연결됐을 때 할 수 있어요."); return }
        val dp = act.resources.displayMetrics.density
        fun px(v: Float) = (v * dp).toInt()
        val docs = act.store.list().filter { !it.hwp && it.rel != rel }.map { it.rel }
        var sol: String? = null; var key: String? = null; var found: JSONObject? = null; var pairs: List<Pair<String, String>> = emptyList()
        var page = 0; var gen = 0
        act.dlg.card("모의고사로 만들기", 560) { c, close ->
            val sum = Ui.text(act, "문제를 찾는 중…", 14.5f, Pal.TEXT2).apply { setLineSpacing(0f, 1.45f) }
            val pic = ImageView(act).apply { adjustViewBounds = true; scaleType = ImageView.ScaleType.FIT_CENTER; background = Ui.round(Pal.CARD2, 12f, act) }
            val no = Ui.text(act, "", 13f, Pal.MUTED).apply { gravity = Gravity.CENTER }
            fun body() = JSONObject().put("rel", rel).put("sol", sol ?: JSONObject.NULL).put("key", key ?: JSONObject.NULL)
            fun look(i: Int) {
                val n = found?.optInt("pages") ?: return
                if (i !in 0 until n) return
                page = i; no.text = "${i + 1} / ${n}쪽"; val my = gen
                sync.postRaw("/api/x/look", body().put("n", i).put("w", 900)) { b -> if (my == gen && page == i && b != null) pic.setImageBitmap(android.graphics.BitmapFactory.decodeByteArray(b, 0, b.size)) }
            }
            fun find() {
                val my = ++gen; found = null; sum.text = "문제를 찾는 중…"; pic.alpha = 0.4f
                sync.post("/api/x/find", body(), 200) { j ->
                    if (my != gen) return@post
                    pic.alpha = 1f
                    if (j?.optBoolean("ok") != true) { sum.text = j?.optString("msg")?.ifEmpty { null } ?: "노트북에서 답을 받지 못했어요."; return@post }
                    found = j
                    val n = j.optInt("n"); val s = j.optInt("solutions"); val a = j.optInt("answers"); val miss = j.optJSONArray("missing")
                    fun some(l: JSONArray) = (0 until minOf(10, l.length())).joinToString(", ") { l.optString(it) } + if (l.length() > 10) " 외 ${l.length() - 10}개" else ""
                    sum.text = if (n == 0) "문제 번호를 찾지 못했어요. 글자가 없는 스캔 PDF일 수 있어요."
                        else "문제 $n · 해설 $s · 정답 $a" + (if (miss != null && miss.length() > 0) "\n번호가 빠졌어요: ${some(miss)}" else "") +
                            (if (s == 0) "\n해설을 찾지 못했어요. 해설 PDF를 골라 주세요." else if (n - a > n / 2) "\n서술형이라 정답 글자는 비워 둬요. 해설로 확인하거나 문제마다 직접 적을 수 있어요." else "")
                    if (n > 0) look(j.optJSONArray("problems")?.optJSONObject(0)?.optInt("page") ?: 0)
                }
            }
            fun chooser(label: String, none: String, get: () -> String?, set: (String?) -> Unit): TextView {
                val line = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = Ui.rippled(Pal.CARD2, 14f, act); setPadding(px(14f), px(12f), px(14f), px(12f)); isClickable = true }
                line.addView(Ui.text(act, label, 13f, Pal.MUTED), LinearLayout.LayoutParams(px(76f), -2))
                val v = Ui.text(act, get()?.let { Store.title(it) } ?: none, 14.5f).apply { isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE }
                line.addView(v, LinearLayout.LayoutParams(0, -2, 1f))
                line.setOnClickListener {
                    val near = pairs.map { it.first }; val all = listOf<String?>(null) + near + docs.filter { it !in near }
                    act.dlg.list(label, all.map { it?.let(Store::title) ?: none }, all.map { if (it in near) "짝으로 보이는 문서" else "" }, all.indexOf(get())) { i -> set(all[i]); v.text = all[i]?.let { Store.title(it) } ?: none; find() }
                }
                c.addView(line, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = px(8f) })
                return v
            }
            c.addView(Ui.text(act, Store.title(rel), 15f, Pal.TEXT).apply { typeface = Ui.MEDIUM; isSingleLine = true; ellipsize = android.text.TextUtils.TruncateAt.MIDDLE; setPadding(px(2f), 0, 0, px(12f)) })
            val sv = chooser("해설", "이 PDF 안에 있음", { sol }) { sol = it }
            val kv = chooser("빠른 정답", "없음", { key }) { key = it }
            c.addView(sum, LinearLayout.LayoutParams(-1, -2).apply { topMargin = px(8f); bottomMargin = px(10f); leftMargin = px(2f) })
            c.addView(pic, LinearLayout.LayoutParams(-1, (act.view.height * 0.42f).toInt()))
            val nav = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
            nav.addView(IconView(act, Icons.BACK, 38).apply { setOnClickListener { look(page - 1) } }); nav.addView(no, LinearLayout.LayoutParams(px(110f), -2)); nav.addView(IconView(act, Icons.BACK, 38).apply { rotation = 180f; setOnClickListener { look(page + 1) } })
            c.addView(nav)
            act.dlg.buttons(c, act.dlg.pill("취소", false) { gen++; close() }, act.dlg.pill("만들기", true) {
                if ((found?.optInt("n") ?: 0) == 0) { act.toast("아직 찾은 문제가 없어요."); return@pill }
                gen++; close(); act.toast("모의고사를 만드는 중…")
                sync.post("/api/x/make", body(), 300) { j ->
                    if (j?.optBoolean("ok") != true) { act.toast(j?.optString("msg")?.ifEmpty { null } ?: "만들지 못했어요."); return@post }
                    act.toast(if (j.optBoolean("new")) "한 문서로 합쳐 모의고사를 만들었어요. 원래 문서는 그대로예요." else "모의고사 모드를 켰어요.")
                    if (j.optBoolean("new") || act.doc?.rel != j.optString("rel")) { act.openExam = j.optString("rel"); sync.download(j.optString("rel"), open = true) } else act.openExam = rel
                }
            })
            sync.get("/api/x/partners?rel=" + sync.q(rel)) { j ->
                val l = j?.optJSONArray("list")
                pairs = (0 until (l?.length() ?: 0)).map { l!!.getJSONObject(it).let { o -> o.optString("rel") to o.optString("role") } }
                sol = pairs.firstOrNull { it.second == "sol" }?.first; key = pairs.firstOrNull { it.second == "key" }?.first
                sol?.let { sv.text = Store.title(it) }; key?.let { kv.text = Store.title(it) }
                find()
            }
        }
    }
}
