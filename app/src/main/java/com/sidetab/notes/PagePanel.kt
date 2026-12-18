package com.sidetab.notes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.util.concurrent.Executors

/** The pages of the open document as small pictures down the left side: tap one to go there, hold
 *  it (or press its ⋯) to put a page above or below it, copy it or take it out. */
class PagePanel(private val act: MainActivity) {
    private val dp = act.resources.displayMetrics.density
    val root = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; visibility = View.GONE }
    private val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Pal.SIDEBAR) }
    private val count = Ui.text(act, "", 13.5f, Pal.MUTED)
    private val list = ListView(act).apply { divider = null; dividerHeight = 0; isVerticalScrollBarEnabled = false; selector = android.graphics.drawable.ColorDrawable(0); cacheColorHint = 0 }
    private val main = Handler(Looper.getMainLooper())
    private val pool = Executors.newSingleThreadExecutor { r -> Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "pages") }
    fun close() { pool.shutdownNow() }
    private val thumbs = LruCache<Int, Bitmap>(48)
    private val asked = HashSet<Int>()
    private val stale = HashSet<Int>()
    private var doc: OpenDoc? = null
    private var cur = 0
    private var gen = 0
    val showing get() = root.visibility == View.VISIBLE

    private val watcher: (Set<Int>) -> Unit = { pages -> stale.addAll(pages); main.removeCallbacks(refresh); main.postDelayed(refresh, 1500) }
    /** thumbnails of the pages just written on, made again -- once the pen has been lifted for a while */
    private val refresh = object : Runnable {
        override fun run() {
            val d = doc ?: return
            if (!showing) return
            if (d.busy()) { main.postDelayed(this, 1500); return }
            val first = list.firstVisiblePosition; val last = list.lastVisiblePosition
            for (i in stale.toList()) { stale.remove(i); if (i in first..last) ask(i) else thumbs.remove(i) }
        }
    }

    init {
        val head = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding((16 * dp).toInt(), 0, (4 * dp).toInt(), 0) }
        head.addView(Ui.text(act, "쪽", 15f, Pal.TEXT).apply { typeface = Ui.MEDIUM })
        head.addView(count, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = (8 * dp).toInt() })
        head.addView(IconView(act, Icons.CLOSE, 40).apply { padDp = 12.5f; tint = Pal.MUTED; setOnClickListener { act.showPages(false) } })
        col.addView(head, LinearLayout.LayoutParams(-1, (46 * dp).toInt()))
        col.addView(list, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(col, LinearLayout.LayoutParams((WIDTH * dp).toInt(), -1))
        root.addView(View(act).apply { setBackgroundColor(Pal.LINE) }, LinearLayout.LayoutParams(maxOf(1, (0.8f * dp).toInt()), -1))
        list.adapter = adapter()
    }

    fun show(on: Boolean) {
        root.visibility = if (on) View.VISIBLE else View.GONE
        if (on) { (list.adapter as BaseAdapter).notifyDataSetChanged(); list.post { reveal() } }
    }

    /** another document (or the same one with other pages) is open */
    fun docChanged(d: OpenDoc?) {
        doc?.watchers?.remove(watcher)
        doc = d
        d?.watchers?.add(watcher)
        gen++
        thumbs.evictAll(); asked.clear(); stale.clear()
        (list.adapter as BaseAdapter).notifyDataSetChanged()
        count.text = if (d == null) "" else "${cur + 1} / ${d.pdf.pageCount}"
    }

    /** the page being looked at changed */
    fun follow(page: Int) {
        val d = doc ?: return
        if (page == cur && count.text.isNotEmpty()) return
        cur = page
        count.text = "${page + 1} / ${d.pdf.pageCount}"
        if (!showing) return
        for (k in 0 until list.childCount) (list.getChildAt(k) as? Cell)?.let { it.mark(it.page == cur) }
        reveal()
    }

    private fun reveal() { if (cur < list.firstVisiblePosition || cur > list.lastVisiblePosition - 1) list.setSelectionFromTop(cur, (60 * dp).toInt()) }

    private fun ask(i: Int) {
        val d = doc ?: return
        if (i !in 0 until d.pdf.pageCount || !asked.add(i)) return
        val g = gen
        val sz = d.pdf.sizes[i]
        val k = THUMB_PX / sz[0]
        d.pdf.render(i, k, null, { g == gen }) { bmp ->
            if (g != gen || doc !== d) { asked.remove(i); bmp.recycle(); return@render }
            val strokes = d.notes.page(i).toList()          // (strokes are never changed in place)
            if (!pool.isShutdown) pool.execute {
                try { if (strokes.isNotEmpty()) { val c = Canvas(bmp); c.scale(k, k); Thumbs.drawInk(c, strokes, k) } } catch (e: Throwable) { }
                main.post {
                    asked.remove(i)
                    if (g != gen) return@post
                    thumbs.put(i, bmp)
                    for (n in 0 until list.childCount) (list.getChildAt(n) as? Cell)?.let { if (it.page == i) it.pic.invalidate() }
                }
            }
        }
    }

    private fun menu(anchor: View, i: Int) {
        val d = doc ?: return
        val items = arrayListOf(
            Dlg.Item("위에 쪽 추가", icon = Icons.PAGE_PLUS) { act.editPages("above", i) },
            Dlg.Item("아래에 쪽 추가", icon = Icons.PAGE_PLUS) { act.editPages("below", i) },
            Dlg.Item("아래에 다른 양식으로 쪽 추가 (모눈·줄·점…)", icon = Icons.PAGE_PLUS) { act.addPageWithPaper("below", i) },
            Dlg.Item("쪽 복제 (필기 포함)", icon = Icons.COPY) { act.editPages("dup", i) })
        if (d.pdf.pageCount > 1) items.add(Dlg.Item("쪽 삭제", danger = true, icon = Icons.TRASH, sep = true) { act.editPages("del", i) })
        act.dlg.menu(anchor, items)
    }

    private inner class Pic : View(act) {
        private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        private val r = RectF()
        var page = -1
        var on = false
        var ratio = 1.414f
        override fun onMeasure(w: Int, h: Int) { val ww = MeasureSpec.getSize(w); setMeasuredDimension(ww, (ww * ratio).toInt().coerceIn((40 * dp).toInt(), (ww * 2.2f).toInt())) }
        override fun onDraw(c: Canvas) {
            val e = 2.5f * dp
            r.set(e, e, width - e, height - e)
            p.style = Paint.Style.FILL; p.color = android.graphics.Color.WHITE; c.drawRect(r, p)
            val b = thumbs.get(page)
            if (b != null && !b.isRecycled) c.drawBitmap(b, null, r, p) else ask(page)
            p.style = Paint.Style.STROKE
            if (on) { p.color = Pal.ACCENT; p.strokeWidth = 2.5f * dp; c.drawRect(r, p) }
            else { p.color = Pal.LINE; p.strokeWidth = 1 * dp; c.drawRect(r, p) }
        }
    }

    private inner class Cell : LinearLayout(act) {
        var page = -1
        val pic = Pic()
        val num = Ui.text(act, "", 12.5f, Pal.MUTED)
        val more = IconView(act, Icons.MORE, 30).apply { padDp = 7f; tint = Pal.MUTED }
        val plus = Ui.text(act, "+  쪽 추가", 14f, Pal.TEXT2).apply { typeface = Ui.MEDIUM; gravity = Gravity.CENTER; background = Ui.roundLine(0, 12f, Pal.FAINT, act) }
        private val foot = LinearLayout(act).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        init {
            orientation = VERTICAL
            setPadding((16 * dp).toInt(), (6 * dp).toInt(), (16 * dp).toInt(), (4 * dp).toInt())
            addView(pic, LayoutParams(-1, -2))
            foot.addView(num, LayoutParams(0, -2, 1f).apply { leftMargin = (30 * dp).toInt() })
            num.gravity = Gravity.CENTER
            foot.addView(more)
            addView(foot, LayoutParams(-1, (30 * dp).toInt()))
            addView(plus, LayoutParams(-1, (64 * dp).toInt()).apply { topMargin = (4 * dp).toInt(); bottomMargin = (16 * dp).toInt() })
            pic.setOnClickListener { if (page >= 0) act.view.scrollToPage(page) }
            pic.setOnLongClickListener { if (page >= 0) menu(more, page); true }
            more.setOnClickListener { if (page >= 0) menu(more, page) }
            plus.isClickable = true; Ui.press(plus)
            plus.setOnClickListener { doc?.let { d -> act.editPages("below", d.pdf.pageCount - 1) } }
            plus.setOnLongClickListener { doc?.let { d -> act.addPageWithPaper("below", d.pdf.pageCount - 1) }; true }
        }
        fun mark(v: Boolean) { pic.on = v; pic.invalidate(); num.setTextColor(if (v) Pal.ACCENT else Pal.MUTED); num.typeface = if (v) Ui.MEDIUM else android.graphics.Typeface.DEFAULT }
        fun bind(i: Int, n: Int, d: OpenDoc) {
            val end = i >= n          // the last row: "add a page"
            pic.visibility = if (end) View.GONE else View.VISIBLE
            foot.visibility = pic.visibility
            plus.visibility = if (end) View.VISIBLE else View.GONE
            page = if (end) -1 else i; pic.page = page
            if (end) return
            val sz = d.pdf.sizes[i]
            val ra = sz[1] / sz[0]
            if (ra != pic.ratio) { pic.ratio = ra; pic.requestLayout() }
            num.text = "${i + 1}"
            mark(i == cur)
        }
    }

    private fun adapter() = object : BaseAdapter() {
        override fun getCount() = doc?.let { if (it.hwp) it.pdf.pageCount else it.pdf.pageCount + 1 } ?: 0
        override fun getItem(i: Int): Any = i
        override fun getItemId(i: Int) = i.toLong()
        override fun getView(i: Int, old: View?, parent: ViewGroup): View {
            val c = (old as? Cell) ?: Cell()
            doc?.let { c.bind(i, it.pdf.pageCount, it) }
            return c
        }
    }

    companion object {
        const val WIDTH = 168
        private const val THUMB_PX = 300f
    }
}
