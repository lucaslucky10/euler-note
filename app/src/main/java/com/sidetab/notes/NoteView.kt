package com.sidetab.notes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Shader
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RenderNode
import android.os.SystemClock
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.widget.OverScroller
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** The pages with the handwriting on them. Pen writes, finger scrolls and pinches.
 *
 *  Speed: the ink of a page is recorded once into a RenderNode that the GPU keeps as a texture, so
 *  scrolling and zooming move pictures instead of redrawing thousands of strokes. Strokes just
 *  written are drawn on top directly and folded into that texture when the pen rests. */
class NoteView(ctx: Context) : View(ctx) {
    var doc: OpenDoc? = null
        private set

    // ---- tools ----
    var tool = "pen"
        set(v) { field = v; if (v != "lasso") clearSelection(); if (v != "ailasso") clearRegion(); invalidate() }
    var penColor = "#111111"; var penWidth = 1.0f
    var penDash = false                  // dotted / dashed pen
    var snapShapes = true                // hold the pen still at the end of a stroke: clean line / circle / rectangle
    var gestures = false                 // scribble over writing to erase it
    var hlStraight = true                // the highlighter draws straight lines (level / upright when nearly so)
    var predict = true                   // the pen's line is drawn a few ms ahead of where the pen was last reported
    private var penT = 0L                // the time of the pen point being handled
    /** found text to mark on the pages (page -> rectangles in page points) and the one being looked at */
    var found: Map<Int, List<RectF>> = emptyMap()
        set(v) { field = v; invalidate() }
    var foundNow: Pair<Int, RectF>? = null
        set(v) { field = v; invalidate() }
    /** every stroke the pen finished */
    var onStroke: ((Stroke) -> Unit)? = null
    var hlColor = "#ffd43b"; var hlWidth = 10f
    var pencilColor = "#e03131"; var pencilWidth = 1.6f
    var eraserMode = "stroke"; var eraserR = 12f
    var onPage: ((Int, Int) -> Unit)? = null
    var onSelection: ((RectF?) -> Unit)? = null
    var onPenButtonEraser: ((Boolean) -> Unit)? = null
    /** the region lasso's box changed (screen rectangle, or null when it is gone) */
    var onRegion: ((RectF?) -> Unit)? = null
    private var region: RectF? = null        // page points
    private var regionPg = -1

    // ---- view state ----
    private val dp = resources.displayMetrics.density
    private val margin = 10 * dp
    private val gap = 12 * dp
    private var baseW = 600f
    private var tops = FloatArray(0)
    private var hs = FloatArray(0)
    private var totalH = 0f
    var zoom = 1f; private set
    private var sx = 0f
    private var sy = 0f
    var cur = 0; private set
    private val scroller = OverScroller(ctx)

    // ---- page pictures ----
    private class PageBmp(val bmp: Bitmap, val scale: Float)
    private class Tile(val bmp: Bitmap, val scale: Float, val clip: RectF)
    private val bmps = HashMap<Int, PageBmp>()
    private val tiles = HashMap<Int, Tile>()
    private val asked = HashMap<Int, Float>()
    private var gen = 0
    private val maxBasePx get() = min(2200f, max(width, height) * 1.0f)

    // ---- ink ----
    /** The ink of a page as one GPU texture. region = the part of the page it holds (page points);
     *  null = the whole page. */
    private class Ink(val node: RenderNode, val scale: Float, val count: Int, val region: RectF? = null)
    var debugNoRegion = false        // tests: the old behaviour when magnified (every stroke drawn every frame)
    private val inks = HashMap<Int, Ink>()
    /** Plain pen strokes written since a page's ink texture was made, in a small texture of their own
     *  (bounding box only): joining new writing in redraws just them, not the whole page -- on a page
     *  of ~640 strokes a whole redraw was a frame of ~60 ms. They move into the page texture whenever
     *  that is made again (erasing, undo, a selection, another magnification, an edit from elsewhere),
     *  or once RECENT_MAX are there and the pen has gone away. Only opaque pen ink: it looks the same in
     *  a layer of its own. Kept in pieces of RECENT_PIECE strokes: joining one more stroke records only
     *  the last piece again, so joining costs the same on a page that has been written on for an hour. */
    private class Recent(val node: RenderNode, val scale: Float) { val strokes = ArrayList<Stroke>(); var left = 0f; var top = 0f }
    private val recents = HashMap<Int, ArrayList<Recent>>()
    private val inkDirty = HashSet<Int>()
    private val fresh = ArrayList<Stroke>()          // written since the page's ink texture was made
    private val hidden = HashSet<String>()           // being moved / resized right now
    private val foldRun = Runnable { foldFresh() }

    private val pagePaint = Paint().apply { color = Color.WHITE }
    private val shadowPaint = Paint().apply { color = if (Pal.dark) 0x47000000 else 0x1A000000 }
    private val bmpPaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val penPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val hlPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; blendMode = BlendMode.MULTIPLY }
    private val uiPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val tmpPath = Path()

    // ---- what the pen / finger is doing ----
    sealed class Act {
        class Draw(val pg: Int, val tool: String, val color: String, val w: Float, val dash: Boolean = false) : Act() {
            val ci = Stroke.parseColor(color)
            var pts = ArrayList<Float>(256); var snapped = false; var stillX = 0f; var stillY = 0f; var stillAt = 0L
            // after "draw and hold" made a clean shape: what it is, and where the pen was at that moment
            var fitKind = ""; var fx0 = 0f; var fy0 = 0f; var fx1 = 0f; var fy1 = 0f; var fpx = 0f; var fpy = 0f; var fitMoved = false
            var fitBase: FloatArray? = null       // the fitted shape as it was made (it grows and shrinks from this)
            val id = Ids.stroke()                 // the stroke's name from the start: the laptop shows it while it is written
            var sent = 0; var sentAt = 0L         // how much of it the laptop has
            var straight = false                  // a straight line from where the pen landed to where it is
            // the last few places the pen was reported at (page points) and when: for drawing a little ahead
            val hx = FloatArray(6); val hy = FloatArray(6); val ht = LongArray(6); var hn = 0
        }
        class EndDrag(val id: String, val ox: Float, val oy: Float, val first: Boolean) : Act()
        /** one side (k .. k+1) of a four-cornered shape being pushed in or pulled out */
        class SideDrag(val id: String, val k: Int, val x0: Float, val y0: Float, val orig: FloatArray) : Act()
        class Rotate(val cx: Float, val cy: Float, var last: Float, var raw: Float) : Act()
        class Erase(val mode: String) : Act() {
            val deleted = LinkedHashMap<String, Stroke>(); val added = LinkedHashMap<String, Stroke>()
            var lastPg = -1; var lx = 0f; var ly = 0f
        }
        class Lasso(val pg: Int, val ai: Boolean = false) : Act() { val pts = ArrayList<Float>(128) }
        class RMove(val x0: Float, val y0: Float, val s: Float, val r0: RectF) : Act()
        class RSize(val corner: Int, val x0: Float, val y0: Float, val s: Float, val r0: RectF) : Act()
        class Move(val x0: Float, val y0: Float, val s: Float, val r0: RectF, val pw: Float, val ph: Float) : Act()
        class Scale(val start: Float, val ax: Float, val ay: Float) : Act()
        /** g: the same trail on the page, for the laptop */
        internal class Laser(val l: LaserTrail, val g: Draw?) : Act()
        /** the pen came down on a problem's ✓ button: pressed if it comes up there too */
        class Tap(val n: Int) : Act()
    }

    // ---- laser pointer: a red trail on the screen that fades away; nothing is saved (like the laptop's PDF app) ----
    internal class LaserTrail { val pts = ArrayList<Float>(128); var end = 0L }
    private val lasers = ArrayList<LaserTrail>()
    private val laserGlow = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = 0xFFFF3C3C.toInt() }
    private val laserCore = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; color = 0xFFFF3B3B.toInt() }

    // ---- colored pencil: the stroke is drawn whole into a layer, then the paper's grain is taken out of it ----
    private val grainPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        shader = BitmapShader(pencilGrain, Shader.TileMode.REPEAT, Shader.TileMode.REPEAT).apply { setLocalMatrix(Matrix().apply { setScale(0.42f, 0.42f) }) }
        blendMode = BlendMode.DST_IN
    }
    private var act: Act? = null
    private var penSeen = 0L
    private var penDown = false
    private var cursorX = -1f; private var cursorY = -1f; private var cursorOn = false
    val writing get() = penDown

    // ---- selection (lasso) ----
    val selIds = LinkedHashSet<String>()
    private var selPg = -1
    private var selDx = 0f; private var selDy = 0f; private var selF = 1f
    private var selRot = 0f; private var selRx = 0f; private var selRy = 0f; private var rotating = false
    private val dashPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.BUTT; strokeJoin = Paint.Join.ROUND }
    private val snapRun = Runnable { trySnap() }
    private var selAx = 0f; private var selAy = 0f

    // ---- finger gestures ----
    private var vt: VelocityTracker? = null
    private var fingers = 0
    private var gx = 0f; private var gy = 0f
    private var pinchD0 = 0f; private var pinchZ0 = 1f
    private var anchorU = 0f; private var anchorV = 0f
    private var zooming = false
    private var sbDrag = false; private var sbOff = 0f
    private val settleRun = Runnable { settle() }
    private var fingerSel = false            // a finger has hold of the selection

    init { isFocusable = true }

    // =================================================================================== document
    private val watcher: (Set<Int>) -> Unit = { pages ->
        val h = doc?.hint
        // a stroke that was growing here is finished: the real one takes its place
        if (remotes.isNotEmpty()) doc?.let { d -> remotes.keys.removeAll { it in d.notes.strokes } }
        // a stroke just written in the other pane: drawn on top here too, folded in when the pen rests
        if (h != null) { fresh.add(h); removeCallbacks(foldRun); postDelayed(foldRun, 900); invalidate() } else pagesChanged(pages)
    }
    private val busyCheck = { penDown }
    /** Called when a pen or finger lands on this view (two views side by side: this one is now in use). */
    var onActivate: (() -> Unit)? = null
    /** a thin line along the top: this is the pane the toolbar works on */
    var paneMark = false
        set(v) { if (field != v) { field = v; invalidate() } }

    fun copyToolsFrom(o: NoteView) {
        penColor = o.penColor; penWidth = o.penWidth; penDash = o.penDash; snapShapes = o.snapShapes; gestures = o.gestures
        hlStraight = o.hlStraight; predict = o.predict
        hlColor = o.hlColor; hlWidth = o.hlWidth; pencilColor = o.pencilColor; pencilWidth = o.pencilWidth
        eraserMode = o.eraserMode; eraserR = o.eraserR; debugNoRegion = o.debugNoRegion
        if (tool != o.tool) tool = o.tool
    }

    fun open(d: OpenDoc?, page: Int = 0) {
        doc?.let { it.watchers.remove(watcher); it.busyChecks.remove(busyCheck) }
        gen++
        bmps.values.forEach { it.bmp.recycle() }; bmps.clear()
        tiles.values.forEach { it.bmp.recycle() }; tiles.clear()
        asked.clear(); inks.clear(); recents.clear(); inkDirty.clear(); fresh.clear(); hidden.clear()
        selIds.clear(); selPg = -1; act = null
        examSpots = emptyList(); remotes.clear()
        doc = d
        d?.watchers?.add(watcher)
        d?.busyChecks?.add(busyCheck)
        zoom = 1f; sx = 0f; sy = 0f
        layoutPages()
        // the page to return to; before the view has a size the pages are not laid out yet, so it waits
        pendingPage = if (d != null && page in 1 until d.pdf.pageCount) page else -1
        applyPendingPage()
        clampScroll()
        onSelection?.invoke(null)
        invalidate()
    }

    /** pages changed by someone else (the laptop, the other pane) while the pen was writing here */
    private val laterDirty = HashSet<Int>()
    private val laterRun = Runnable { flushLater() }
    private fun flushLater() {
        if (laterDirty.isEmpty()) return
        if (penDown || penNear()) { removeCallbacks(laterRun); postDelayed(laterRun, 400); return }
        val p = HashSet(laterDirty); laterDirty.clear()
        pagesChanged(p)
    }

    private fun pagesChanged(pages: Set<Int>) {
        // an edit from elsewhere arriving while a stroke is being written here: its pages are drawn again
        // once the pen has gone away (drawing a page again is a frame of up to ~100 ms on a full page,
        // which stopped the stroke being written)
        // (an edit from the laptop also waits while the pen hovers: it is about to write again)
        if ((penDown && act is Act.Draw) || (doc?.fromRemote == true && (penDown || penNear()))) { laterDirty.addAll(pages); removeCallbacks(laterRun); postDelayed(laterRun, 400); return }
        // edits not made by the pen on this view (undo, remote, selection changes): rebuild those pages
        inkDirty.addAll(pages)
        fresh.removeAll { it.pg in pages }
        selIds.retainAll { doc?.notes?.strokes?.containsKey(it) == true }
        if (selIds.isEmpty() && selPg >= 0) { selPg = -1; onSelection?.invoke(null) }
        invalidate()
    }

    /** Pictures that were missing have arrived (from the laptop): the pages with pictures are drawn
     *  again, when the pen is not writing. */
    private val picRun = Runnable { picturesArrived() }
    fun picturesArrived() {
        val d = doc ?: return
        if (penDown || penNear()) { removeCallbacks(picRun); postDelayed(picRun, 600); return }
        for (s in d.notes.strokes.values) if (s.tool == "img") inkDirty.add(s.pg)
        invalidate()
    }

    // ---- problem book: a small ✓ button beside every problem (Exam) ----
    /** a problem's button: its top right corner at (x, y) of page pg (page points); mark = "o" / "x" / null */
    class ExamSpot(val n: Int, val pg: Int, val x: Float, val y: Float, val mark: String?)
    var examSpots: List<ExamSpot> = emptyList()
        set(v) { field = v; invalidate() }
    var examButtons = true
        set(v) { field = v; invalidate() }
    /** a problem's button was pressed (its number) */
    var onExamButton: ((Int) -> Unit)? = null
    private val examRect = RectF()
    private fun examRectOf(sp: ExamSpot): RectF? {
        if (sp.pg !in tops.indices || doc == null) return null
        val s = pageScale(sp.pg)
        val right = pageX() + sp.x * s; val top = pageY(sp.pg) + sp.y * s
        val w = 30 * dp; val h = 26 * dp
        examRect.set(right - w, top + 2 * dp, right, top + 2 * dp + h)
        return examRect
    }
    /** the problem whose button is at screen (x, y), or -1 */
    private fun examAt(x: Float, y: Float): Int {
        if (!examButtons || examSpots.isEmpty()) return -1
        for (sp in examSpots) {
            val r = examRectOf(sp) ?: continue
            if (x >= r.left - 6 * dp && x <= r.right + 6 * dp && y >= r.top - 6 * dp && y <= r.bottom + 6 * dp) return sp.n
        }
        return -1
    }
    private fun drawExamButtons(c: Canvas, first: Int, last: Int) {
        if (!examButtons || examSpots.isEmpty() || first < 0) return
        uiPaint.pathEffect = null; uiPaint.textAlign = Paint.Align.CENTER
        for (sp in examSpots) {
            if (sp.pg < first || sp.pg > last) continue
            val r = examRectOf(sp) ?: continue
            val (bg, fg) = when (sp.mark) { "o" -> 0xFF2F9E44.toInt() to Color.WHITE; "x" -> 0xFFE03131.toInt() to Color.WHITE; else -> 0xF2FFFFFF.toInt() to 0xFF2F6FED.toInt() }
            uiPaint.style = Paint.Style.FILL; uiPaint.color = 0x22000000; c.drawRoundRect(r.left, r.top + 1.5f * dp, r.right, r.bottom + 1.5f * dp, 9 * dp, 9 * dp, uiPaint)
            uiPaint.color = bg; c.drawRoundRect(r, 9 * dp, 9 * dp, uiPaint)
            if (sp.mark == null) { uiPaint.style = Paint.Style.STROKE; uiPaint.strokeWidth = 1.3f * dp; uiPaint.color = 0xFF2F6FED.toInt(); c.drawRoundRect(r, 9 * dp, 9 * dp, uiPaint) }
            uiPaint.style = Paint.Style.FILL; uiPaint.color = fg; uiPaint.textSize = 15 * dp
            c.drawText(if (sp.mark == "x") "✕" else "✓", r.centerX(), r.centerY() + 5.2f * dp, uiPaint)
        }
        uiPaint.textAlign = Paint.Align.LEFT
    }
    private var tapN = -1

    private var pendingPage = -1
    private fun applyPendingPage() {
        if (pendingPage < 0 || pendingPage >= tops.size) return
        sy = tops[pendingPage] * zoom - 6 * dp
        pendingPage = -1
    }

    private fun layoutPages() {
        val d = doc ?: run { tops = FloatArray(0); hs = FloatArray(0); totalH = 0f; return }
        if (width == 0) return
        baseW = max(200f, width - 2 * margin)
        val n = d.pdf.pageCount
        tops = FloatArray(n); hs = FloatArray(n)
        var y = margin
        for (i in 0 until n) {
            val sz = d.pdf.sizes[i]
            tops[i] = y; hs[i] = baseW * sz[1] / sz[0]
            y += hs[i] + gap
        }
        totalH = y - gap + margin
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val keep = if (tops.isNotEmpty() && ow > 0) (sy / zoom) / max(1f, totalH) else -1f
        layoutPages()
        if (keep >= 0) sy = keep * totalH * zoom
        applyPendingPage()
        clampScroll(); settleSoon()
    }

    private fun contentW() = max(width.toFloat(), baseW * zoom + 2 * margin)
    private fun leftOf() = (contentW() - baseW * zoom) / 2
    private fun pageX() = Math.round(leftOf() - sx).toFloat()
    private fun pageY(i: Int) = (Math.round(tops[i] * zoom) - Math.round(sy)).toFloat()
    private fun pageScale(i: Int) = baseW * zoom / doc!!.pdf.sizes[i][0]
    private fun clampScroll() {
        sx = sx.coerceIn(0f, max(0f, contentW() - width))
        sy = sy.coerceIn(0f, max(0f, totalH * zoom - height))
    }
    private fun pageAt(y: Float): Int {
        val n = tops.size
        if (n == 0) return -1
        for (i in 0 until n) if (y < pageY(i) + hs[i] * zoom + gap * zoom / 2) return i
        return n - 1
    }

    /** Where the user is: the page a third down the screen, and the height on it (page points). */
    fun lookingAt(): Pair<Int, Float> {
        if (tops.isEmpty() || doc == null) return 0 to 0f
        val pg = pageAt(height / 3f).coerceIn(0, tops.size - 1)
        return pg to ((height / 3f - pageY(pg)) / pageScale(pg)).coerceAtLeast(0f)
    }

    /** the page at the screen height y, or -1 */
    /** A rectangle of this view -> the page it is (mostly) on and where it is there (page points). */
    fun toPage(r: RectF): Pair<Int, RectF>? {
        val i = pageUnder((r.top + r.bottom) / 2); if (i < 0) return null
        val s = pageScale(i); val sz = doc!!.pdf.sizes[i]
        val q = RectF(((r.left - pageX()) / s).coerceIn(0f, sz[0]), ((r.top - pageY(i)) / s).coerceIn(0f, sz[1]), ((r.right - pageX()) / s).coerceIn(0f, sz[0]), ((r.bottom - pageY(i)) / s).coerceIn(0f, sz[1]))
        return if (q.width() < 12 || q.height() < 8) null else i to q
    }
    fun pageUnder(y: Float): Int = if (doc == null || tops.isEmpty()) -1 else pageAt(y)

    fun scrollToPage(i: Int) {
        if (tops.isEmpty()) return
        sy = tops[i.coerceIn(0, tops.size - 1)] * zoom - 6 * dp
        clampScroll(); settleSoon(); invalidate()
    }

    /** Brings a place on a page into view (a third from the top). */
    fun showPlace(pg: Int, r: RectF) {
        if (tops.isEmpty() || pg !in tops.indices) return
        val s = pageScale(pg)
        sy = tops[pg] * zoom + r.top * s - height / 3f
        val x = leftOf() + r.centerX() * s
        if (x - sx < 40 * dp || x - sx > width - 40 * dp) sx = x - width / 2f
        clampScroll(); settleSoon(); invalidate()
    }

    /** Back to a magnification and place (after the document was opened again with other pages). */
    fun zoomTo(z: Float, x: Float, page: Int) {
        zoom = z.coerceIn(0.5f, 6f); sx = x
        pendingPage = if (page >= 0) page else -1
        applyPendingPage(); clampScroll(); inkDirty.addAll(inks.keys); settleSoon(); invalidate()
    }
    val scrollX0 get() = sx

    /** tests: a magnification without fingers */
    fun debugZoom(v: Float) { zoom = v.coerceIn(0.5f, 6f); clampScroll(); inkDirty.addAll(inks.keys); settleSoon(); invalidate() }

    fun fitWidth() { zoom = 1f; clampScroll(); settleSoon(); invalidate() }

    // =================================================================================== drawing
    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Pal.CANVAS)
        val d = doc ?: return
        if (tops.isEmpty()) { layoutPages(); if (tops.isEmpty()) return; applyPendingPage(); clampScroll() }
        val n = tops.size
        var first = -1; var last = -1
        val px = pageX()
        val pw = baseW * zoom
        for (i in 0 until n) {
            val py = pageY(i); val ph = hs[i] * zoom
            if (py + ph < 0) continue
            if (py > height) break
            if (first < 0) first = i
            last = i
            canvas.drawRect(px + 2 * dp, py + 3 * dp, px + pw + 2 * dp, py + ph + 3 * dp, shadowPaint)
            canvas.drawRect(px, py, px + pw, py + ph, pagePaint)
            bmps[i]?.let { canvas.drawBitmap(it.bmp, null, RectF(px, py, px + pw, py + ph), bmpPaint) }
            val s = pageScale(i)
            tiles[i]?.let { t -> canvas.drawBitmap(t.bmp, null, RectF(px + t.clip.left * s, py + t.clip.top * s, px + t.clip.right * s, py + t.clip.bottom * s), bmpPaint) }
            // ink
            val es = eSplit?.takeIf { it.pg == i && act is Act.Erase }
            canvas.save()
            canvas.clipRect(px, py, px + pw, py + ph)
            canvas.translate(px, py)
            canvas.save()
            if (es != null) {
                // erasing on this page: the ink away from the eraser as it was, the ink near it drawn live
                canvas.scale(s / es.scale, s / es.scale)
                canvas.drawRenderNode(es.node)
            } else {
                val ink = inkFor(i, s)
                ink.region?.let { canvas.translate(it.left * s, it.top * s) }
                canvas.scale(s / ink.scale, s / ink.scale)
                canvas.drawRenderNode(ink.node)
            }
            canvas.restore()
            if (es == null) recents[i]?.let { rs ->
                for (r in rs) {
                    canvas.save(); canvas.scale(s / r.scale, s / r.scale)
                    canvas.translate(r.left * r.scale, r.top * r.scale); canvas.drawRenderNode(r.node)
                    canvas.restore()
                }
            }
            canvas.scale(s, s)
            if (es != null) {
                val z = es.zone; val list = d.notes.page(i)
                for (pass in 0..2) for (st in list) {
                    if (st.id in hidden) continue
                    if ((pass == 0) != (st.tool == "cover") || (pass == 1) != (st.tool == "img")) continue
                    val b = st.bbox()
                    if (b[2] < z.left || b[0] > z.right || b[3] < z.top || b[1] > z.bottom) continue
                    drawStroke(canvas, st, d)
                }
            }
            found[i]?.let { rs ->
                uiPaint.style = Paint.Style.FILL; uiPaint.pathEffect = null
                for (r in rs) { uiPaint.color = if (foundNow?.first == i && foundNow?.second == r) 0x88FF9F1A.toInt() else 0x55FFE14D; canvas.drawRect(r.left - 1, r.top - 1, r.right + 1, r.bottom + 1, uiPaint) }
            }
            for (st in fresh) if (st.pg == i && st.id !in hidden && d.notes.strokes[st.id] === st) drawStroke(canvas, st, d)
            drawLive(canvas, i)
            if (selPg == i && selIds.isNotEmpty()) drawSelected(canvas, d)
            canvas.restore()
        }
        if (first >= 0) {
            var c = first
            for (i in first..last) if (pageY(i) <= height / 2f) c = i
            if (c != cur || lastTotal != n) { cur = c; lastTotal = n; onPage?.invoke(cur, n) }
            requestPictures(first, last)
            warmFirst = first; warmLast = last
            if (!warmPosted) { warmPosted = true; postDelayed(warmRun, 160) }
        }
        drawExamButtons(canvas, first, last)
        drawOverlays(canvas)
        drawLasers(canvas)
        if (remotes.isNotEmpty()) drawRemoteLasers(canvas)
        drawScrollBar(canvas)
        if (act == null && (selPg >= 0 || region != null)) {
            val key = sx * 31f + sy * 17f + zoom * 1013f + width
            if (key != barKey) { barKey = key; post { if (act == null) { if (selPg >= 0 && selIds.isNotEmpty()) onSelection?.invoke(selBoxScreen()); if (region != null) onRegion?.invoke(regionScreen()) } } }
        }
        if (paneMark) { uiPaint.style = Paint.Style.FILL; uiPaint.pathEffect = null; uiPaint.color = Pal.ACCENT; canvas.drawRect(0f, 0f, width.toFloat(), 2.5f * dp, uiPaint) }
    }
    private var lastTotal = -1
    private var barKey = 0f

    // ---- ink of the neighbouring pages, ahead of time ----
    private var warmFirst = 0
    private var warmLast = 0
    private var warmPosted = false
    private val warmRun = Runnable { warmPosted = false; warmInk() }
    /** Makes the ink texture of one page next to the screen (the next ones first), then comes back for
     *  another. Never while the pen is down or near (it would land on the start of a stroke), nor
     *  while pinching. */
    private fun warmInk() {
        val d = doc ?: return
        if (tops.isEmpty() || !isAttachedToWindow) return
        if (act != null || zooming || SystemClock.uptimeMillis() - penSeen < FOLD_AWAY_MS) { warmPosted = true; postDelayed(warmRun, 500); return }
        for (i in intArrayOf(warmLast + 1, warmFirst - 1, warmLast + 2, warmFirst - 2)) {
            if (i !in tops.indices) continue
            val sc = pageScale(i)
            if (!layered(d.pdf.sizes[i], sc)) continue
            val old = inks[i]
            if (old != null && i !in inkDirty && old.region == null && abs(old.scale - sc) < 0.001f) continue
            if (d.notes.page(i).isEmpty() && old == null) { inkFor(i, sc); continue }       // (nothing on it: no time at all)
            inkFor(i, sc)
            warmPosted = true; postDelayed(warmRun, 40)
            return
        }
    }

    private fun inkFor(i: Int, s: Float): Ink {
        val d = doc!!
        val old = inks[i]
        val sz = d.pdf.sizes[i]
        if (old != null && !old.node.hasDisplayList()) inkDirty.add(i)      // thrown away while the app was in the background
        val whole = layered(sz, s) || debugNoRegion
        // while pinching the texture is simply stretched; it is made again at the new size afterwards
        if (old != null && i !in inkDirty && zooming) return old
        val list = d.notes.page(i)
        if (whole) {
            val sc = if (layered(sz, s)) s else 1f
            if (old != null && i !in inkDirty && old.region == null && abs(old.scale - sc) < 0.001f) return old
            val node = old?.node ?: RenderNode("ink$i")
            val w = ceil(sz[0] * sc).toInt().coerceAtLeast(1); val h = ceil(sz[1] * sc).toInt().coerceAtLeast(1)
            node.setPosition(0, 0, w, h)
            node.setUseCompositingLayer(sc != 1f && list.isNotEmpty(), null)
            val t0 = if (perf) System.nanoTime() else 0L
            val rc = node.beginRecording(w, h)
            try {
                rc.scale(sc, sc)
                for (st in list) if (st.tool == "cover" && st.id !in hidden) drawStroke(rc, st, d)
                for (st in list) if (st.tool == "img" && st.id !in hidden) drawStroke(rc, st, d)
                for (st in list) if (st.isInk && st.id !in hidden) drawStroke(rc, st, d)
            } finally { node.endRecording() }
            if (perf) android.util.Log.i("SideTab", "perf: page ${i + 1} ink recorded again: ${list.size} strokes in ${(System.nanoTime() - t0) / 1000} us")
            inkDirty.remove(i)
            fresh.removeAll { it.pg == i }
            recents.remove(i)
            return Ink(node, sc, list.size).also { inks[i] = it }
        }
        // Magnified: the whole page would be too large for one texture. Keep the part that is on the
        // screen (and a margin around it) as a texture instead; it is made again when the view
        // moves out of it. Without this every stroke of the page was drawn again for every frame,
        // which made the pen lag on pages with a lot of writing.
        val px = pageX(); val py = pageY(i)
        val vis = RectF(max(0f, -px / s), max(0f, -py / s), min(sz[0], (width - px) / s), min(sz[1], (height - py) / s))
        if (old != null && i !in inkDirty && old.region != null && abs(old.scale - s) < 0.001f && old.region.contains(vis)) return old
        val mx = width * 0.5f / s; val my = height * 0.5f / s
        val reg = RectF(max(0f, vis.left - mx), max(0f, vis.top - my), min(sz[0], vis.right + mx), min(sz[1], vis.bottom + my))
        val node = old?.node ?: RenderNode("ink$i")
        val w = ceil(reg.width() * s).toInt().coerceAtLeast(1); val h = ceil(reg.height() * s).toInt().coerceAtLeast(1)
        node.setPosition(0, 0, w, h)
        val inside = list.filter { st -> st.id !in hidden && st.bbox().let { b -> b[2] >= reg.left && b[0] <= reg.right && b[3] >= reg.top && b[1] <= reg.bottom } }
        node.setUseCompositingLayer(inside.isNotEmpty(), null)
        val rc = node.beginRecording(w, h)
        try {
            rc.scale(s, s)
            rc.translate(-reg.left, -reg.top)
            for (st in inside) if (st.tool == "cover") drawStroke(rc, st, d)
            for (st in inside) if (st.tool == "img") drawStroke(rc, st, d)
            for (st in inside) if (st.isInk) drawStroke(rc, st, d)
        } finally { node.endRecording() }
        inkDirty.remove(i)
        fresh.removeAll { it.pg == i }
        recents.remove(i)
        return Ink(node, s, list.size, reg).also { inks[i] = it }
    }
    /** A GPU texture for the page's ink, unless the page is magnified so far that it would be huge. */
    private fun layered(sz: FloatArray, s: Float) = sz[0] * s * sz[1] * s <= 16_000_000f

    private fun drawStroke(c: Canvas, s: Stroke, d: OpenDoc) {
        when (s.tool) {
            "cover" -> { val p = s.pts; c.drawRect(min(p[0], p[3]), min(p[1], p[4]), max(p[0], p[3]), max(p[1], p[4]), pagePaint) }
            "img" -> {
                val p = s.pts
                val r = RectF(min(p[0], p[3]), min(p[1], p[4]), max(p[0], p[3]), max(p[1], p[4]))
                val b = Pictures.get(d, s.src) { inkDirty.add(s.pg); invalidate() }
                if (b != null) c.drawBitmap(b, null, r, bmpPaint) else { uiPaint.style = Paint.Style.FILL; uiPaint.color = 0x2E7882A0; c.drawRect(r, uiPaint) }
            }
            "hl" -> {
                hlPaint.color = s.color; hlPaint.alpha = 89; hlPaint.strokeWidth = s.w
                val p = s.pts; tmpPath.rewind(); tmpPath.moveTo(p[0], p[1])
                var k = 3
                while (k < p.size) { tmpPath.lineTo(p[k], p[k + 1]); k += 3 }
                if (p.size == 3) tmpPath.lineTo(p[0] + 0.01f, p[1])
                c.drawPath(tmpPath, hlPaint)
            }
            "pencil" -> drawPencil(c, s.runs(), s.color, s.w)
            else -> {
                if (s.dash) { drawDashed(c, s.pts, s.pts.size, s.color, s.w); return }
                penPaint.color = s.color
                val rs = s.runs(); val ps = s.runPaths()          // (one shape per run: see Stroke.runPaths)
                for (k in rs.indices) { penPaint.strokeWidth = rs[k].w; c.drawPath(ps[k], penPaint) }
            }
        }
    }

    /** Colored pencil: the whole stroke goes into one layer first (so its pieces never overlap into
     *  darker spots), the paper grain is cut out of it, and it is laid on the page a little see-through. */
    /** How dark the pencil lays down, 0..1, from the width of a piece relative to the pencil's full
     *  width (which is how the pressure is kept: half width = no pressure, full width = full pressure). */
    private fun pencilDark(rel: Float): Float {
        val q = ((rel - 0.5f) * 2f).coerceIn(0f, 1f)
        return 0.42f + 0.58f * Math.pow(q.toDouble(), 0.75).toFloat()
    }

    private fun drawPencil(c: Canvas, runs: List<Stroke.Run>, color: Int, w: Float) {
        if (runs.isEmpty()) return
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        for (r in runs) {
            val p = r.segs; var k = 0
            while (k < p.size) { x0 = min(x0, p[k]); x1 = max(x1, p[k]); y0 = min(y0, p[k + 1]); y1 = max(y1, p[k + 1]); k += 2 }
        }
        val pad = w * 1.3f + 1f
        val save = c.saveLayerAlpha(x0 - pad, y0 - pad, x1 + pad, y1 + pad, 0xEA)
        // Inside the layer every piece REPLACES what is under it (it does not add up), so the line can
        // be lighter where the pen pressed lightly without dark beads where its pieces overlap.
        penPaint.color = color or 0xFF000000.toInt()
        penPaint.blendMode = BlendMode.SRC
        // a soft, lighter rim first (a pencil's line has no hard edge) ...
        for (r in runs) { penPaint.alpha = (pencilDark(r.w / w) * 105).toInt(); penPaint.strokeWidth = r.w * 1.22f; c.drawLines(r.segs, penPaint) }
        // ... then the body of the line: darker the harder the pen pressed
        for (r in runs) { penPaint.alpha = (pencilDark(r.w / w) * 255).toInt(); penPaint.strokeWidth = r.w * 0.86f; c.drawLines(r.segs, penPaint) }
        penPaint.blendMode = null; penPaint.alpha = 255
        c.drawRect(x0 - pad, y0 - pad, x1 + pad, y1 + pad, grainPaint)
        c.restoreToCount(save)
    }

    private fun drawLasers(c: Canvas) {
        if (lasers.isEmpty()) return
        val now = SystemClock.uptimeMillis()
        lasers.removeAll { it.end != 0L && now - it.end > LASER_FADE_MS }
        var fading = false
        for (l in lasers) {
            val p = l.pts
            if (p.size < 2) continue
            val f = if (l.end == 0L) 1f else (1f - (now - l.end) / LASER_FADE_MS.toFloat()).coerceIn(0f, 1f)
            if (l.end != 0L) fading = true
            tmpPath.rewind(); tmpPath.moveTo(p[0], p[1])
            var k = 2
            while (k < p.size) { tmpPath.lineTo(p[k], p[k + 1]); k += 2 }
            if (p.size == 2) tmpPath.lineTo(p[0] + 0.1f, p[1])
            laserGlow.strokeWidth = 7.5f * dp; laserGlow.alpha = (89 * f).toInt()
            laserCore.strokeWidth = 2.6f * dp; laserCore.alpha = (255 * f).toInt()
            c.drawPath(tmpPath, laserGlow); c.drawPath(tmpPath, laserCore)
        }
        if (fading) postInvalidateOnAnimation()
    }

    private fun drawDashed(c: Canvas, p: FloatArray, n: Int, color: Int, w: Float) {
        if (n < 3) return
        dashPaint.color = color; dashPaint.strokeWidth = w
        dashPaint.pathEffect = DashPathEffect(floatArrayOf(w * 2.6f, w * 2.8f), 0f)
        tmpPath.rewind(); tmpPath.moveTo(p[0], p[1])
        var k = 3
        while (k < n) { tmpPath.lineTo(p[k], p[k + 1]); k += 3 }
        if (n == 3) tmpPath.lineTo(p[0] + w, p[1])
        c.drawPath(tmpPath, dashPaint)
    }

    /** A stroke that is not finished yet (here, or on the laptop). */
    private fun drawGrowing(c: Canvas, p: ArrayList<Float>, tool: String, color: Int, w: Float, dash: Boolean) {
        if (tool == "hl") {
            hlPaint.color = color; hlPaint.alpha = 89; hlPaint.strokeWidth = w
            tmpPath.rewind(); tmpPath.moveTo(p[0], p[1])
            var k = 3
            while (k < p.size) { tmpPath.lineTo(p[k], p[k + 1]); k += 3 }
            if (p.size == 3) tmpPath.lineTo(p[0] + 0.01f, p[1])
            c.drawPath(tmpPath, hlPaint)
            return
        }
        if (dash) { drawDashed(c, p.toFloatArray(), p.size, color, w); return }
        if (tool == "pencil") { drawPencil(c, Stroke.runsOf(p.toFloatArray(), p.size, w, "pencil"), color, w); return }
        penPaint.color = color
        if (p.size == 3) { penPaint.strokeWidth = Stroke.pressureWidth(w, p[2], "pen"); c.drawLine(p[0], p[1], p[0] + 0.01f, p[1], penPaint); return }
        var k = 0
        while (k + 5 < p.size) {
            penPaint.strokeWidth = (Stroke.pressureWidth(w, p[k + 2], "pen") + Stroke.pressureWidth(w, p[k + 5], "pen")) / 2
            c.drawLine(p[k], p[k + 1], p[k + 3], p[k + 4], penPaint)
            k += 3
        }
    }

    // ---- the stroke under the pen: what is written of it is kept in small textures of LIVE_PIECE
    // segments each, so a frame draws only the last few segments anew. (Drawing every segment for every
    // frame made a long stroke slower the longer it got: ~13 ms of the graphics chip per frame for a
    // stroke of five seconds.)
    private class LivePiece(val node: RenderNode, var left: Float, var top: Float)
    private var livePts: ArrayList<Float>? = null
    private val liveNodes = ArrayList<LivePiece>()
    private val liveSpare = ArrayList<LivePiece>()
    private var liveDone = 0               // points up to this one are in liveNodes
    private var liveKey = 0L

    private fun drawPenGrowing(c: Canvas, p: ArrayList<Float>, color: Int, w: Float, s: Float) {
        val n = p.size / 3
        val key = (color.toLong() * 31 + w.toRawBits()) * 31 + s.toRawBits()
        if (p !== livePts || n <= liveDone || key != liveKey) { liveSpare.addAll(liveNodes); liveNodes.clear(); liveDone = 0; livePts = p; liveKey = key }
        penPaint.color = color
        // (never the last few points: the pen may still press harder on the last one)
        while (n - 1 - liveDone >= LIVE_PIECE + 4) {
            val i1 = liveDone + LIVE_PIECE
            var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
            for (i in liveDone..i1) { val k = 3 * i; x0 = min(x0, p[k]); x1 = max(x1, p[k]); y0 = min(y0, p[k + 1]); y1 = max(y1, p[k + 1]) }
            val pad = w + 2f
            val pc = liveSpare.removeLastOrNull() ?: LivePiece(RenderNode("live"), 0f, 0f)
            // whole pixels, so it lies where the line would have been drawn
            pc.left = floor((x0 - pad) * s) / s; pc.top = floor((y0 - pad) * s) / s
            val pw = ceil((x1 + pad - pc.left) * s).toInt().coerceAtLeast(1); val ph = ceil((y1 + pad - pc.top) * s).toInt().coerceAtLeast(1)
            pc.node.setPosition(0, 0, pw, ph)
            pc.node.setUseCompositingLayer(true, null)
            val rc = pc.node.beginRecording(pw, ph)
            try { rc.scale(s, s); rc.translate(-pc.left, -pc.top); segments(rc, p, liveDone, i1, w) } finally { pc.node.endRecording() }
            liveNodes.add(pc); liveDone = i1
        }
        for (pc in liveNodes) { c.save(); c.translate(pc.left, pc.top); c.scale(1 / s, 1 / s); c.drawRenderNode(pc.node); c.restore() }
        segments(c, p, liveDone, n - 1, w)
    }
    /** the pen's segments from point i0 to point i1 */
    private fun segments(c: Canvas, p: ArrayList<Float>, i0: Int, i1: Int, w: Float) {
        var prev = Stroke.pressureWidth(w, p[3 * i0 + 2], "pen")
        for (i in i0 until i1) {
            val k = 3 * i
            val next = Stroke.pressureWidth(w, p[k + 5], "pen")
            penPaint.strokeWidth = (prev + next) / 2
            c.drawLine(p[k], p[k + 1], p[k + 3], p[k + 4], penPaint)
            prev = next
        }
    }

    private fun drawLive(c: Canvas, page: Int) {
        for (r in remotes.values) if (r.pg == page && r.tool != "laser" && r.pts.size >= 3) drawGrowing(c, r.pts, r.tool, r.color, r.w, r.dash)
        val a = act as? Act.Draw ?: return
        if (a.pg != page || a.pts.size < 3) return
        val p = a.pts
        if (a.tool == "pen" && !a.dash && !a.snapped && !a.straight && p.size > 3) drawPenGrowing(c, p, a.ci, a.w, pageScale(page))
        else drawGrowing(c, p, a.tool, a.ci, a.w, a.dash)
        if (p.size > 3 && a.tool == "pen" && !a.dash && predict && penDown && !a.snapped && !a.straight) ahead(a)?.let { e ->
            val n = p.size
            penPaint.color = a.ci
            penPaint.strokeWidth = Stroke.pressureWidth(a.w, p[n - 1], "pen")
            c.drawLine(p[n - 3], p[n - 2], p[n - 3] + e[0], p[n - 2] + e[1], penPaint)
        }
    }

    // ---- what is being written on the laptop right now, and what is written here told to it ----
    /** the stroke under the pen grew (false) or ended without becoming writing (true) */
    var onLive: ((Act.Draw, Boolean) -> Unit)? = null
    private class Growing(val pg: Int, val tool: String, val color: Int, val w: Float, val dash: Boolean) { val pts = ArrayList<Float>(256); var at = 0L; var ended = 0L }
    private val remotes = LinkedHashMap<String, Growing>()
    private val remoteSweep = Runnable { sweepRemotes() }
    private fun sweepRemotes() {
        // (a stroke whose end never came, after the link broke)
        val now = SystemClock.uptimeMillis()
        if (remotes.values.removeAll { now - it.at > 8000 || (it.ended != 0L && now - it.ended > LASER_FADE_MS) }) invalidate()
        if (remotes.isNotEmpty()) postDelayed(remoteSweep, 1000)
    }
    fun remoteLive(m: org.json.JSONObject) {
        val id = m.optString("id")
        if (m.optInt("end") == 1) {
            val g = remotes[id] ?: return
            if (g.tool == "laser") g.ended = SystemClock.uptimeMillis() else remotes.remove(id)
            invalidate(); return
        }
        val a = m.optJSONArray("pts") ?: return
        val g = remotes.getOrPut(id) { Growing(m.optInt("pg"), m.optString("tool", "pen"), Stroke.parseColor(m.optString("c")), m.optDouble("w", 1.0).toFloat(), m.optBoolean("d") || m.optInt("d") == 1) }
        val from = m.optInt("i", g.pts.size)
        if (from > g.pts.size) return                          // (a part is missing: the whole stroke follows at its end)
        while (g.pts.size > from) g.pts.removeAt(g.pts.size - 1)
        for (k in 0 until a.length()) g.pts.add(a.optDouble(k).toFloat())
        g.at = SystemClock.uptimeMillis()
        removeCallbacks(remoteSweep); postDelayed(remoteSweep, 1000)
        invalidate()
    }
    private fun drawRemoteLasers(c: Canvas) {
        val now = SystemClock.uptimeMillis()
        for (g in remotes.values) {
            if (g.tool != "laser" || g.pts.size < 6 || g.pg !in tops.indices) continue
            val f = if (g.ended == 0L) 1f else (1f - (now - g.ended) / LASER_FADE_MS.toFloat()).coerceIn(0f, 1f)
            val s = pageScale(g.pg); val x0 = pageX(); val y0 = pageY(g.pg)
            tmpPath.rewind(); tmpPath.moveTo(x0 + g.pts[0] * s, y0 + g.pts[1] * s)
            var k = 3
            while (k + 1 < g.pts.size) { tmpPath.lineTo(x0 + g.pts[k] * s, y0 + g.pts[k + 1] * s); k += 3 }
            laserGlow.strokeWidth = 7.5f * dp; laserGlow.alpha = (89 * f).toInt()
            laserCore.strokeWidth = 2.6f * dp; laserCore.alpha = (255 * f).toInt()
            c.drawPath(tmpPath, laserGlow); c.drawPath(tmpPath, laserCore)
            if (g.ended != 0L) postInvalidateOnAnimation()
        }
    }

    private val aheadOut = FloatArray(2)
    /** How far past its last reported place the pen is by the time this frame is seen (page points),
     *  or null when that cannot be said: the pen is slow, has just turned, or has not been heard of
     *  for a moment. The line is only DRAWN that far ahead; what is kept is what the pen reported. */
    private fun ahead(a: Act.Draw): FloatArray? {
        val n = min(a.hn, 6)
        if (n < 3) return null
        val i0 = (a.hn - 1) % 6; val i1 = (a.hn - 2) % 6
        val t0 = a.ht[i0]
        if (SystemClock.uptimeMillis() - t0 > 24) return null
        // the speed over the last ~12 ms (not just the last two reports: those jitter)
        var j = i1; var back = 2
        while (back < n && t0 - a.ht[j] < 12) { back++; j = (a.hn - back) % 6 }
        val dt = (t0 - a.ht[j]).toFloat()
        if (dt < 3f || dt > 60f) return null
        val vx = (a.hx[i0] - a.hx[j]) / dt; val vy = (a.hy[i0] - a.hy[j]) / dt
        val sp = hypot(vx, vy)
        val s = pageScale(a.pg)
        if (sp * s < 0.25f) return null                    // slower than 250 px a second: nothing to gain
        // going on the way it went: the last step must point where the longer look back points
        val lx = a.hx[i0] - a.hx[i1]; val ly = a.hy[i0] - a.hy[i1]
        val ll = hypot(lx, ly)
        if (ll < 1e-4f) return null
        val cos = (lx * vx + ly * vy) / (ll * sp)
        if (cos < 0.92f) return null
        val len = min(sp * AHEAD_MS, 18f * dp / s)
        aheadOut[0] = vx / sp * len; aheadOut[1] = vy / sp * len
        return aheadOut
    }

    private var endPreview: Stroke? = null
    /** the one selected stroke if it is a straight line */
    private fun selLine(): Stroke? = if (selIds.size == 1) doc?.notes?.strokes?.get(selIds.first())?.takeIf { Shapes.isLine(it) } else null

    /** the one selected stroke if it is a clean four-cornered shape (a fitted rectangle, also turned) */
    private fun selQuad(): Stroke? = if (selIds.size == 1) doc?.notes?.strokes?.get(selIds.first())?.takeIf {
        Shapes.isShape(it) && it.n == 5 && abs(it.pts[0] - it.pts[12]) < 0.01f && abs(it.pts[1] - it.pts[13]) < 0.01f
    } else null

    /** Keeps only the part `part` (fractions of the picture) of a picture on the page; `src` is the cut picture. */
    fun cropPicture(id: String, part: RectF, src: String) {
        val d = doc ?: return
        val o = d.notes.strokes[id] ?: return
        val p = o.pts
        val x0 = min(p[0], p[3]); val y0 = min(p[1], p[4]); val w = abs(p[3] - p[0]); val h = abs(p[4] - p[1])
        val n = o.copy()
        n.pts[0] = x0 + part.left * w; n.pts[1] = y0 + part.top * h; n.pts[3] = x0 + part.right * w; n.pts[4] = y0 + part.bottom * h
        n.src = src; n.touch()
        d.doOps(listOf(Op.Add(listOf(n))), listOf(Op.Add(listOf(o.copy()))))
        select(listOf(id), o.pg)
    }

    private fun drawSelected(c: Canvas, d: OpenDoc) {
        endPreview?.let { drawStroke(c, it, d); return }
        c.save()
        c.translate(selDx, selDy)
        if (selF != 1f) c.scale(selF, selF, selAx, selAy)
        if (selRot != 0f) c.rotate(selRot, selRx, selRy)
        for (id in selIds) d.notes.strokes[id]?.let { if (it.id in hidden) drawStroke(c, it, d) }
        c.restore()
    }

    private fun selBoxPage(): RectF? {
        val d = doc ?: return null
        var r: RectF? = null
        for (id in selIds) {
            val b = d.notes.strokes[id]?.bbox() ?: continue
            if (r == null) r = RectF(b[0], b[1], b[2], b[3]) else r.union(b[0], b[1], b[2], b[3])
        }
        r ?: return null
        if (selF != 1f) { r.left = selAx + (r.left - selAx) * selF; r.right = selAx + (r.right - selAx) * selF; r.top = selAy + (r.top - selAy) * selF; r.bottom = selAy + (r.bottom - selAy) * selF }
        r.offset(selDx, selDy)
        return r
    }
    private fun selBoxScreen(): RectF? {
        if (selPg < 0 || selIds.isEmpty()) return null
        val b = selBoxPage() ?: return null
        val s = pageScale(selPg); val px = pageX(); val py = pageY(selPg)
        return RectF(px + b.left * s - 6 * dp, py + b.top * s - 6 * dp, px + b.right * s + 6 * dp, py + b.bottom * s + 6 * dp)
    }

    private fun drawOverlays(c: Canvas) {
        (act as? Act.Lasso)?.let { a ->
            if (a.pts.size >= 4) {
                tmpPath.rewind(); tmpPath.moveTo(a.pts[0], a.pts[1])
                var k = 2
                while (k < a.pts.size) { tmpPath.lineTo(a.pts[k], a.pts[k + 1]); k += 2 }
                tmpPath.close()
                uiPaint.style = Paint.Style.FILL; uiPaint.color = 0x144C8DFF; uiPaint.pathEffect = null
                c.drawPath(tmpPath, uiPaint)
                uiPaint.style = Paint.Style.STROKE; uiPaint.color = 0xFF4C8DFF.toInt(); uiPaint.strokeWidth = 1.6f * dp
                uiPaint.pathEffect = DashPathEffect(floatArrayOf(6 * dp, 5 * dp), 0f)
                c.drawPath(tmpPath, uiPaint); uiPaint.pathEffect = null
            }
        }
        val line = if (act == null || act is Act.EndDrag) (endPreview ?: selLine()) else null
        if (line != null && selPg >= 0 && selPg < tops.size) {
            // a straight line: a handle on each end (drag to turn it or make it longer / shorter)
            val s = pageScale(selPg); val px = pageX(); val py = pageY(selPg)
            for (k in intArrayOf(0, 3)) {
                val hx = px + line.pts[k] * s; val hy = py + line.pts[k + 1] * s
                uiPaint.pathEffect = null
                uiPaint.style = Paint.Style.FILL; uiPaint.color = Color.WHITE; c.drawCircle(hx, hy, 8 * dp, uiPaint)
                uiPaint.style = Paint.Style.STROKE; uiPaint.color = 0xFF4C8DFF.toInt(); uiPaint.strokeWidth = 2 * dp; c.drawCircle(hx, hy, 8 * dp, uiPaint)
            }
            if (act is Act.EndDrag) {
                val dx = line.pts[3] - line.pts[0]; val dy = line.pts[4] - line.pts[1]
                val deg = ((Math.round(Math.toDegrees(kotlin.math.atan2(-dy, dx).toDouble())).toInt() % 360) + 360) % 360
                uiPaint.style = Paint.Style.FILL; uiPaint.color = 0xFF4C8DFF.toInt(); uiPaint.textSize = 12 * dp; uiPaint.textAlign = Paint.Align.CENTER
                c.drawText("$deg°", px + (line.pts[0] + line.pts[3]) / 2 * s, py + (line.pts[1] + line.pts[4]) / 2 * s - 14 * dp, uiPaint)
            }
        }
        if (endPreview == null && line == null) selBoxScreen()?.let { b ->
            val blue = 0xFF3D8BFF.toInt()
            uiPaint.pathEffect = null
            uiPaint.style = Paint.Style.STROKE; uiPaint.color = blue; uiPaint.strokeWidth = 1.3f * dp
            c.drawRect(b, uiPaint)
            // the turning handle above the box
            val hx = (b.left + b.right) / 2; val hy = b.top - ROT_UP * dp
            c.drawLine(hx, b.top, hx, hy + 9 * dp, uiPaint)
            uiPaint.style = Paint.Style.FILL; uiPaint.color = Color.WHITE; c.drawCircle(hx, hy, 9 * dp, uiPaint)
            uiPaint.style = Paint.Style.STROKE; uiPaint.color = blue; uiPaint.strokeWidth = 1.6f * dp; c.drawCircle(hx, hy, 9 * dp, uiPaint)
            uiPaint.strokeWidth = 1.4f * dp
            c.drawArc(hx - 4.2f * dp, hy - 4.2f * dp, hx + 4.2f * dp, hy + 4.2f * dp, -50f, 280f, false, uiPaint)
            c.drawLine(hx + 2.7f * dp, hy - 3.2f * dp, hx + 2.9f * dp, hy - 6.3f * dp, uiPaint)
            c.drawLine(hx + 2.7f * dp, hy - 3.2f * dp, hx + 5.8f * dp, hy - 3.4f * dp, uiPaint)
            // a handle on every corner (drag: larger / smaller, the opposite corner stays)
            for (k in 0..3) {
                val cx = if (k == 0 || k == 3) b.left else b.right; val cy = if (k < 2) b.top else b.bottom
                uiPaint.style = Paint.Style.FILL; uiPaint.color = Color.WHITE; c.drawCircle(cx, cy, 6.5f * dp, uiPaint)
                uiPaint.style = Paint.Style.STROKE; uiPaint.color = blue; uiPaint.strokeWidth = 1.6f * dp; c.drawCircle(cx, cy, 6.5f * dp, uiPaint)
            }
            // a four-cornered shape: a handle in the middle of each side (drag it to move just that side)
            if (act == null) selQuad()?.let { q ->
                val s = pageScale(selPg); val px = pageX(); val py = pageY(selPg)
                for (k in 0..3) {
                    val mx = px + (q.pts[3 * k] + q.pts[3 * k + 3]) / 2 * s; val my = py + (q.pts[3 * k + 1] + q.pts[3 * k + 4]) / 2 * s
                    uiPaint.style = Paint.Style.FILL; uiPaint.color = Color.WHITE; c.drawCircle(mx, my, 6.5f * dp, uiPaint)
                    uiPaint.style = Paint.Style.STROKE; uiPaint.color = 0xFF4C8DFF.toInt(); uiPaint.strokeWidth = 2 * dp; c.drawCircle(mx, my, 6.5f * dp, uiPaint)
                }
            }
            if (rotating) {
                uiPaint.style = Paint.Style.FILL; uiPaint.color = 0xFF4C8DFF.toInt(); uiPaint.textSize = 12 * dp; uiPaint.textAlign = Paint.Align.CENTER
                c.drawText("${((Math.round(selRot) % 360) + 360) % 360}°", hx, hy - 14 * dp, uiPaint)
            }
        }
        regionScreen()?.let { b ->
            uiPaint.style = Paint.Style.FILL; uiPaint.color = 0x1A7048E8; c.drawRect(b, uiPaint)
            uiPaint.style = Paint.Style.STROKE; uiPaint.color = 0xFF8B6CFF.toInt(); uiPaint.strokeWidth = 1.6f * dp
            uiPaint.pathEffect = DashPathEffect(floatArrayOf(7 * dp, 5 * dp), 0f); c.drawRect(b, uiPaint); uiPaint.pathEffect = null
            for ((hx, hy) in listOf(b.left to b.top, b.right to b.top, b.right to b.bottom, b.left to b.bottom)) {
                uiPaint.style = Paint.Style.FILL; uiPaint.color = Color.WHITE; c.drawCircle(hx, hy, 7 * dp, uiPaint)
                uiPaint.style = Paint.Style.STROKE; uiPaint.color = 0xFF8B6CFF.toInt(); uiPaint.strokeWidth = 2 * dp; c.drawCircle(hx, hy, 7 * dp, uiPaint)
            }
        }
        if (cursorOn) {
            uiPaint.style = Paint.Style.STROKE; uiPaint.color = 0xAA333333.toInt(); uiPaint.strokeWidth = 1.2f * dp
            c.drawCircle(cursorX, cursorY, eraserR * dp * 0.75f, uiPaint)
        }
    }

    // ---- scroll bar (left edge: the writing hand rests on the right) ----
    private fun thumb(): FloatArray? {
        val maxSy = totalH * zoom - height
        if (maxSy <= 40) return null
        val th = (height * height / (totalH * zoom)).coerceIn(56 * dp, height.toFloat())
        return floatArrayOf((height - th) * (sy / maxSy).coerceIn(0f, 1f), th)
    }
    private var sbSy = -1f
    private var sbMovedAt = 0L
    private fun drawScrollBar(c: Canvas) {
        val t = thumb() ?: return
        val now = SystemClock.uptimeMillis()
        if (sy != sbSy) { if (sbSy >= 0) sbMovedAt = now; sbSy = sy }
        val live = sbDrag || now - sbMovedAt < 900
        uiPaint.style = Paint.Style.FILL; uiPaint.pathEffect = null
        if (!live) {
            uiPaint.color = if (Pal.dark) 0x66A8AEBB else 0x59767C8A
            c.drawRoundRect(3 * dp, t[0] + 2 * dp, 7 * dp, t[0] + t[1] - 2 * dp, 2 * dp, 2 * dp, uiPaint)
            return
        }
        uiPaint.color = if (sbDrag) Pal.ACCENT else (if (Pal.dark) 0xCCA8AEBB.toInt() else 0xB3767C8A.toInt())
        val w = if (sbDrag) 12 * dp else 7 * dp
        c.drawRoundRect(3 * dp, t[0], 3 * dp + w, t[0] + t[1], w / 2, w / 2, uiPaint)
        if (!sbDrag) postInvalidateDelayed(930)
    }

    // =================================================================================== pictures of pages
    private fun requestPictures(first: Int, last: Int) {
        val d = doc ?: return
        if (zooming) return
        val g = gen
        for (i in first..last) {
            val sz = d.pdf.sizes[i]
            val want = min(baseW * zoom, maxBasePx) / sz[0]
            val have = bmps[i]?.scale ?: 0f
            if ((have < want * 0.8f || have > want * 1.6f) && asked[i] != want) {
                asked[i] = want
                d.pdf.render(i, want, null, { g == gen && asked[i] == want }, gpu = true) { b ->
                    if (g != gen) { b.recycle(); return@render }
                    bmps.put(i, PageBmp(b, want))?.bmp?.recycle()
                    invalidate()
                }
            }
            // magnified beyond the whole-page picture: the visible part again, sharp
            val s = pageScale(i)
            if (s > want * 1.15f) {
                val px = pageX(); val py = pageY(i)
                val vis = RectF(max(0f, -px / s), max(0f, -py / s), min(sz[0], (width - px) / s), min(sz[1], (height - py) / s))
                if (vis.width() > 2 && vis.height() > 2) {
                    val t = tiles[i]
                    if (t == null || abs(t.scale - s) > 0.01f * s || !t.clip.contains(vis)) {
                        val padX = vis.width() * 0.2f; val padY = vis.height() * 0.2f
                        val clip = RectF(max(0f, vis.left - padX), max(0f, vis.top - padY), min(sz[0], vis.right + padX), min(sz[1], vis.bottom + padY))
                        val key = -(s * 1000 + clip.left + clip.top * 7)
                        if (asked[1000 + i] != key) {
                            asked[1000 + i] = key
                            d.pdf.render(i, s, clip, { g == gen && asked[1000 + i] == key }, gpu = true) { b ->
                                if (g != gen) { b.recycle(); return@render }
                                tiles.put(i, Tile(b, s, clip))?.bmp?.recycle()
                                invalidate()
                            }
                        }
                    }
                }
            } else tiles.remove(i)?.bmp?.recycle()
        }
        val it = bmps.entries.iterator()
        while (it.hasNext()) { val e = it.next(); if (e.key < first - 1 || e.key > last + 1) { e.value.bmp.recycle(); it.remove(); asked.remove(e.key) } }
        val it2 = tiles.entries.iterator()
        while (it2.hasNext()) { val e = it2.next(); if (e.key < first || e.key > last) { e.value.bmp.recycle(); it2.remove(); asked.remove(1000 + e.key) } }
        val it3 = inks.keys.iterator()
        while (it3.hasNext()) { val k = it3.next(); if (k < first - 2 || k > last + 2) { it3.remove(); recents.remove(k) } }
    }

    private fun settleSoon() { removeCallbacks(settleRun); postDelayed(settleRun, 140) }
    private fun settle() {
        zooming = false
        // ink textures made for another magnification are made again at this one
        val d = doc ?: return
        for ((i, ink) in inks) {
            val s = pageScale(i)
            val whole = layered(d.pdf.sizes[i], s)
            if (abs(ink.scale - s) > 0.001f || whole != (ink.region == null)) inkDirty.add(i)
        }
        invalidate()
    }
    /** the pen is over the screen, or was a moment ago: about to write again */
    private fun penNear() = SystemClock.uptimeMillis() - penSeen < FOLD_AWAY_MS

    private fun foldFresh() {
        if (fresh.isEmpty()) return
        // Joining the new strokes into the page's texture draws the whole page again: on a page with
        // ~640 strokes that held this thread and the renderer for 100-140 ms, and when it fell on the
        // next stroke (writing on after a pause of about a second) the start of that stroke stood
        // still. So the page itself is never drawn again while the pen is on the screen or hovers over
        // it (penSeen: about to write again) -- only once it has gone away. Meanwhile new strokes go
        // into the small recent-strokes pieces (a few ms), or, where they cannot (a highlighter, a
        // pencil), stay drawn one by one.
        val near = penNear()
        if (penDown || (near && fresh.size < FOLD_MAX_FRESH)) { removeCallbacks(foldRun); postDelayed(foldRun, 400); return }
        val d = doc ?: return
        val wait = ArrayList<Stroke>()
        for (pg in fresh.map { it.pg }.toSet()) {
            val mine = fresh.filter { it.pg == pg && d.notes.strokes[it.id] === it }
            if (mine.isEmpty()) continue
            val ink = inks[pg]
            val rs = recents[pg]
            val had = rs?.sumOf { it.strokes.size } ?: 0
            // into the page's recent-strokes pieces if it can be; else the page is made again (pen away)
            val ok = ink != null && pg !in inkDirty && (rs.isNullOrEmpty() || abs(rs[0].scale - ink.scale) < 0.001f) &&
                mine.all { plainInk(it) } && (near || had + mine.size <= RECENT_MAX)
            if (!ok) { if (near) wait.addAll(mine) else inkDirty.add(pg); continue }
            val sc = ink!!.scale
            val list = rs ?: ArrayList<Recent>().also { recents[pg] = it }
            var last = list.lastOrNull()
            val into = HashSet<Recent>()
            for (st in mine) {
                if (!fits(listOf(st), sc)) { if (near) wait.add(st) else inkDirty.add(pg); continue }
                // a new piece when the last is full, or would grow too large a texture with this stroke
                val prev = last
                val tgt = if (prev == null || prev.strokes.size >= RECENT_PIECE || !fits(prev.strokes + st, sc)) Recent(RenderNode("recent$pg"), sc).also { list.add(it) } else prev
                tgt.strokes.add(st); into.add(tgt); last = tgt
            }
            if (pg !in inkDirty) for (r in into) recordRecent(r, d)
        }
        fresh.clear(); fresh.addAll(wait)
        if (wait.isNotEmpty()) { removeCallbacks(foldRun); postDelayed(foldRun, 400) }
        invalidate()
    }

    /** strokes small enough together for a texture of their own at this scale (magnified a lot, a stroke
     *  across the page would be a huge one) */
    private fun fits(l: List<Stroke>, sc: Float): Boolean {
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        for (st in l) { val b = st.bbox(); x0 = min(x0, b[0]); y0 = min(y0, b[1]); x1 = max(x1, b[2]); y1 = max(y1, b[3]) }
        return (x1 - x0 + 4) * sc * (y1 - y0 + 4) * sc <= 8_000_000f
    }

    private fun plainInk(st: Stroke) = st.isInk && st.tool != "hl" && st.tool != "pencil" && (st.color ushr 24) == 0xFF

    private fun recordRecent(r: Recent, d: OpenDoc) {
        val live = r.strokes.filter { d.notes.strokes[it.id] === it }
        r.strokes.clear(); r.strokes.addAll(live)
        val sc = r.scale
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        for (st in live) { val b = st.bbox(); x0 = min(x0, b[0]); y0 = min(y0, b[1]); x1 = max(x1, b[2]); y1 = max(y1, b[3]) }
        if (live.isEmpty()) { x0 = 0f; y0 = 0f; x1 = 1f; y1 = 1f }
        // a margin for the soft edge, and whole texture pixels (so it lines up with the page texture)
        r.left = floor((x0 - 2f) * sc) / sc; r.top = floor((y0 - 2f) * sc) / sc
        val w = ceil((x1 + 2f - r.left) * sc).toInt().coerceAtLeast(1); val h = ceil((y1 + 2f - r.top) * sc).toInt().coerceAtLeast(1)
        r.node.setPosition(0, 0, w, h)
        r.node.setUseCompositingLayer(live.isNotEmpty(), null)
        val t0 = if (perf) System.nanoTime() else 0L
        val rc = r.node.beginRecording(w, h)
        try {
            rc.scale(sc, sc); rc.translate(-r.left, -r.top)
            for (st in live) if (st.id !in hidden) drawStroke(rc, st, d)
        } finally { r.node.endRecording() }
        if (perf) android.util.Log.i("SideTab", "perf: recent strokes texture: ${live.size} strokes, ${w}x$h, ${(System.nanoTime() - t0) / 1000} us")
    }

    // =================================================================================== input
    override fun onHoverEvent(ev: MotionEvent): Boolean {
        val tt = ev.getToolType(0)
        if (tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER) {
            penSeen = SystemClock.uptimeMillis()
            val er = tool == "eraser" || tt == MotionEvent.TOOL_TYPE_ERASER || (ev.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0
            val on = er && ev.actionMasked != MotionEvent.ACTION_HOVER_EXIT
            if (on != cursorOn || on) { cursorOn = on; cursorX = ev.x; cursorY = ev.y; invalidate() }
        }
        return true
    }

    // ---- diagnostics (`--es do perf`): per stroke, how late the pen events reached this view, how long
    // drawing a frame took on this thread, and the work done when the pen lifts. Off unless asked.
    var perf = false
    private val perfLag = ArrayList<Long>()
    private val perfDraw = ArrayList<Long>()
    private var perfFrames = 0
    override fun draw(canvas: Canvas) {
        if (!perf || !penDown) { super.draw(canvas); return }
        val t0 = System.nanoTime(); super.draw(canvas); perfDraw.add((System.nanoTime() - t0) / 1000); perfFrames++
    }
    private fun perfReport(upUs: Long) {
        fun q(l: List<Long>, p: Double) = if (l.isEmpty()) 0L else l.sorted()[((l.size - 1) * p).toInt()]
        android.util.Log.i("SideTab", "perf: ${perfLag.size} events, ${perfFrames} frames | event lag ms avg ${if (perfLag.isEmpty()) 0 else perfLag.sum() / perfLag.size} p90 ${q(perfLag, 0.9)} max ${q(perfLag, 1.0)}" +
            " | draw us avg ${if (perfDraw.isEmpty()) 0 else perfDraw.sum() / perfDraw.size} p90 ${q(perfDraw, 0.9)} max ${q(perfDraw, 1.0)} | pen-up work ${upUs / 1000.0} ms | strokes ${doc?.notes?.strokes?.size}")
        perfLag.clear(); perfDraw.clear(); perfFrames = 0
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (ev.actionMasked == MotionEvent.ACTION_DOWN) onActivate?.invoke()
        val tt = ev.getToolType(0)
        if (tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER || tt == MotionEvent.TOOL_TYPE_MOUSE) return penEvent(ev, tt)
        if (fingerSel) {
            val m = ev.actionMasked
            if (m == MotionEvent.ACTION_MOVE || m == MotionEvent.ACTION_UP || m == MotionEvent.ACTION_CANCEL) { val seen = penSeen; penEvent(ev, tt); penSeen = seen }
            if (m == MotionEvent.ACTION_UP || m == MotionEvent.ACTION_CANCEL) fingerSel = false
            return true
        }
        // fingers: never while the pen is writing or was just here (the side of the hand)
        if (penDown || SystemClock.uptimeMillis() - penSeen < 300) { if (fingers > 0) endFingers(); return true }
        if (ev.actionMasked == MotionEvent.ACTION_DOWN && doc != null && act == null && selTouches(ev.x, ev.y)) {
            fingerSel = true
            val seen = penSeen
            penEvent(ev, tt)
            penSeen = seen          // (a finger is not the pen coming near)
            return true
        }
        return fingerEvent(ev)
    }

    private fun wantsEraser(ev: MotionEvent, tt: Int) =
        tool == "eraser" || tt == MotionEvent.TOOL_TYPE_ERASER || (ev.buttonState and (MotionEvent.BUTTON_STYLUS_PRIMARY or MotionEvent.BUTTON_SECONDARY)) != 0

    private fun penEvent(ev: MotionEvent, tt: Int): Boolean {
        penSeen = SystemClock.uptimeMillis()
        val d = doc ?: return true
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                if (fingers > 0) endFingers()
                scroller.forceFinished(true)
                requestUnbufferedDispatch(ev)
                parent?.requestDisallowInterceptTouchEvent(true)
                penDown = true
                // scroll bar
                val t = thumb()
                // only the handle itself: writing near the left edge must not scroll the page away
                if (t != null && ev.x < 22 * dp && ev.y >= t[0] - 6 * dp && ev.y <= t[0] + t[1] + 6 * dp) {
                    sbDrag = true; sbOff = ev.y - t[0]
                    return true
                }
                startPen(ev, tt, d)
            }
            MotionEvent.ACTION_MOVE -> {
                if (sbDrag) { scrollBarTo(ev.y); return true }
                // the side button pressed after the pen landed: what was being written becomes erasing
                val a = act
                if (a is Act.Draw && (ev.buttonState and MotionEvent.BUTTON_STYLUS_PRIMARY) != 0) { onLive?.invoke(a, true); act = null; startErase(ev.x, ev.y, d) }
                for (h in 0 until ev.historySize) { penT = ev.getHistoricalEventTime(h); penPoint(ev.getHistoricalX(h), ev.getHistoricalY(h), ev.getHistoricalPressure(h), d) }
                penT = ev.eventTime
                if (perf) perfLag.add(SystemClock.uptimeMillis() - ev.eventTime)
                penPoint(ev.x, ev.y, ev.pressure, d)
                (act as? Act.Draw)?.let { onLive?.invoke(it, false) }
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                penDown = false
                if (sbDrag) { sbDrag = false; settleSoon(); invalidate(); return true }
                val t0 = if (perf) System.nanoTime() else 0L
                if (act is Act.Tap) { lastPenX = ev.x; lastPenY = ev.y }
                finishPen(d)
                if (perf) perfReport((System.nanoTime() - t0) / 1000)
                cursorOn = false
                invalidate()
            }
        }
        return true
    }

    private fun startPen(ev: MotionEvent, tt: Int, d: OpenDoc) {
        val x = ev.x; val y = ev.y
        if (wantsEraser(ev, tt)) { startErase(x, y, d); return }
        examAt(x, y).let { n -> if (n >= 0) { lastPenX = x; lastPenY = y; act = Act.Tap(n); return } }
        if (tool == "laser") {
            val l = LaserTrail().also { it.pts.add(x); it.pts.add(y) }
            lasers.add(l); act = Act.Laser(l, pageAt(y).takeIf { it >= 0 }?.let { Act.Draw(it, "laser", "#ff3b3b", 2f) }); invalidate()
            return
        }
        if (tool == "ailasso") {
            val b = regionScreen()
            if (b != null) {
                val s = pageScale(regionPg)
                val corners = listOf(b.left to b.top, b.right to b.top, b.right to b.bottom, b.left to b.bottom)
                val ci = corners.indexOfFirst { hypot(x - it.first, y - it.second) < 28 * dp }
                if (ci >= 0) { act = Act.RSize(ci, x, y, s, RectF(region)); onRegion?.invoke(null); return }
                if (b.contains(x, y)) { act = Act.RMove(x, y, s, RectF(region)); onRegion?.invoke(null); return }
                clearRegion()
            }
            val pg = pageAt(y); if (pg < 0) return
            act = Act.Lasso(pg, true).also { it.pts.add(x); it.pts.add(y) }
            return
        }
        if (tool == "lasso") {
            val ln = selLine()
            if (ln != null && selPg >= 0) {
                val s = pageScale(selPg); val px = pageX(); val py = pageY(selPg)
                val d0 = hypot(x - (px + ln.pts[0] * s), y - (py + ln.pts[1] * s)); val d1 = hypot(x - (px + ln.pts[3] * s), y - (py + ln.pts[4] * s))
                if (min(d0, d1) < 28 * dp) {
                    val first = d0 < d1          // the end being dragged; the other one stays
                    act = Act.EndDrag(ln.id, if (first) ln.pts[3] else ln.pts[0], if (first) ln.pts[4] else ln.pts[1], first)
                    endPreview = ln.copy()
                    hideSelection(true); onSelection?.invoke(null); return
                }
            }
            val quad = selQuad()
            if (quad != null && selPg >= 0) {
                val s = pageScale(selPg); val px = pageX(); val py = pageY(selPg)
                var best = -1; var bd = 22 * dp
                for (k in 0..3) {
                    val dd = hypot(x - (px + (quad.pts[3 * k] + quad.pts[3 * k + 3]) / 2 * s), y - (py + (quad.pts[3 * k + 1] + quad.pts[3 * k + 4]) / 2 * s))
                    if (dd < bd) { bd = dd; best = k }
                }
                if (best >= 0) {
                    act = Act.SideDrag(quad.id, best, x, y, quad.pts.copyOf())
                    endPreview = quad.copy()
                    hideSelection(true); onSelection?.invoke(null); return
                }
            }
            val b = selBoxScreen()
            if (b != null) {
                val s = pageScale(selPg)
                val grab = boxGrab(b, x, y)
                if (grab == GRAB_TURN) {
                    val pb = selBoxPage()!!
                    selRx = pb.centerX(); selRy = pb.centerY(); selRot = 0f; rotating = true
                    val cx = b.centerX(); val cy = b.centerY()
                    act = Act.Rotate(cx, cy, kotlin.math.atan2(y - cy, x - cx), 0f)
                    hideSelection(true); onSelection?.invoke(null); return
                }
                if (grab in 0..3) {
                    // corners: 0 top left, 1 top right, 2 bottom right, 3 bottom left. The one across stays put.
                    val pb = selBoxPage()!!
                    val stayLeft = grab == 1 || grab == 2; val stayTop = grab >= 2
                    selAx = if (stayLeft) pb.left else pb.right; selAy = if (stayTop) pb.top else pb.bottom
                    val ax = if (stayLeft) b.left else b.right; val ay = if (stayTop) b.top else b.bottom
                    act = Act.Scale(hypot(x - ax, y - ay), ax, ay)
                    hideSelection(true); onSelection?.invoke(null); return
                }
                if (grab == GRAB_MOVE) {
                    val sz = d.pdf.sizes[selPg]
                    act = Act.Move(x, y, s, selBoxPage()!!, sz[0], sz[1]); hideSelection(true); onSelection?.invoke(null); return
                }
                clearSelection()
            }
            val pg = pageAt(y); if (pg < 0) return
            act = Act.Lasso(pg).also { it.pts.add(x); it.pts.add(y) }
            return
        }
        val pg = pageAt(y); if (pg < 0) return
        act = when (tool) {
            "hl" -> Act.Draw(pg, "hl", hlColor, hlWidth)
            "pencil" -> Act.Draw(pg, "pencil", pencilColor, pencilWidth)
            else -> Act.Draw(pg, "pen", penColor, penWidth, penDash)
        }
        if (tool == "hl" && hlStraight) (act as Act.Draw).straight = true
        penT = ev.eventTime
        penPoint(x, y, ev.pressure, d)
        invalidate()
    }

    /** What of the selection's box (screen) is at (x, y): a corner 0..3 (clockwise from the top left),
     *  the turning handle, the inside (moving), or nothing. The middle of the box always moves it, so
     *  a small selection can still be moved although the corner handles reach over all of it. */
    private fun boxGrab(b: RectF, x: Float, y: Float): Int {
        if (hypot(x - (b.left + b.right) / 2, y - (b.top - ROT_UP * dp)) < 22 * dp) return GRAB_TURN
        val inset = min(18 * dp, min(b.width(), b.height()) * 0.3f)
        if (x > b.left + inset && x < b.right - inset && y > b.top + inset && y < b.bottom - inset) return GRAB_MOVE
        var best = -1; var bd = 26 * dp
        for (k in 0..3) {
            val dd = hypot(x - (if (k == 0 || k == 3) b.left else b.right), y - (if (k < 2) b.top else b.bottom))
            if (dd < bd) { bd = dd; best = k }
        }
        if (best >= 0) return best
        return if (b.contains(x, y)) GRAB_MOVE else GRAB_NONE
    }

    /** A finger put down here would take hold of the selection (move it, a handle) rather than the page. */
    private fun selTouches(x: Float, y: Float): Boolean {
        if (tool != "lasso" || selPg < 0 || selPg >= tops.size || selIds.isEmpty()) return false
        val s = pageScale(selPg); val px = pageX(); val py = pageY(selPg)
        selLine()?.let { ln -> if (min(hypot(x - (px + ln.pts[0] * s), y - (py + ln.pts[1] * s)), hypot(x - (px + ln.pts[3] * s), y - (py + ln.pts[4] * s))) < 28 * dp) return true }
        selQuad()?.let { q -> for (k in 0..3) if (hypot(x - (px + (q.pts[3 * k] + q.pts[3 * k + 3]) / 2 * s), y - (py + (q.pts[3 * k + 1] + q.pts[3 * k + 4]) / 2 * s)) < 22 * dp) return true }
        val b = selBoxScreen() ?: return false
        return boxGrab(b, x, y) != GRAB_NONE
    }

    private fun startErase(x: Float, y: Float, d: OpenDoc) {
        clearSelection()
        act = Act.Erase(eraserMode)
        cursorOn = true; cursorX = x; cursorY = y
        eraseAt(act as Act.Erase, x, y, d)
        invalidate()
    }

    private var lastPenX = 0f; private var lastPenY = 0f
    private fun penPoint(x: Float, y: Float, pressure: Float, d: OpenDoc) {
        lastPenX = x; lastPenY = y
        when (val a = act) {
            is Act.Draw -> {
                val s = pageScale(a.pg)
                val px = (x - pageX()) / s; val py = (y - pageY(a.pg)) / s
                a.hx[a.hn % 6] = px; a.hy[a.hn % 6] = py; a.ht[a.hn % 6] = penT; a.hn++
                if (a.straight) {
                    if (a.pts.size < 3) { a.pts.add(px); a.pts.add(py); a.pts.add(0.5f); return }
                    val e = Shapes.snapLine(a.pts[0], a.pts[1], px, py, 4f)
                    while (a.pts.size > 3) a.pts.removeAt(a.pts.size - 1)
                    if (hypot(e[0] - a.pts[0], e[1] - a.pts[1]) > 0.3f) { a.pts.add(e[0]); a.pts.add(e[1]); a.pts.add(0.5f) }
                    return
                }
                if (a.snapped) { adjustFit(a, px, py, s); return }
                if (snapShapes && (a.stillAt == 0L || hypot(px - a.stillX, py - a.stillY) > 1.5f)) {
                    a.stillX = px; a.stillY = py; a.stillAt = SystemClock.uptimeMillis()
                    removeCallbacks(snapRun); postDelayed(snapRun, 520)
                }
                val n = a.pts.size
                if (n >= 3 && hypot(px - a.pts[n - 3], py - a.pts[n - 2]) < 0.12f) {
                    if (pressure > a.pts[n - 1]) a.pts[n - 1] = pressure      // resting: keep the firmest touch
                    return
                }
                a.pts.add(px); a.pts.add(py); a.pts.add(pressure.coerceIn(0.02f, 1f))
            }
            is Act.Erase -> { cursorX = x; cursorY = y; eraseAt(a, x, y, d) }
            is Act.Laser -> { val p = a.l.pts; if (hypot(x - p[p.size - 2], y - p[p.size - 1]) > 0.8f * dp) { p.add(x); p.add(y); a.g?.let { g -> val s = pageScale(g.pg); g.pts.add((x - pageX()) / s); g.pts.add((y - pageY(g.pg)) / s); g.pts.add(0.5f); onLive?.invoke(g, false) } } }
            is Act.Lasso -> { val n = a.pts.size; if (hypot(x - a.pts[n - 2], y - a.pts[n - 1]) > 2 * dp) { a.pts.add(x); a.pts.add(y) } }
            is Act.RMove -> region?.let { r ->
                val sz = d.pdf.sizes[regionPg]
                val mx = ((x - a.x0) / a.s).coerceIn(-a.r0.left, sz[0] - a.r0.right); val my = ((y - a.y0) / a.s).coerceIn(-a.r0.top, sz[1] - a.r0.bottom)
                r.set(a.r0.left + mx, a.r0.top + my, a.r0.right + mx, a.r0.bottom + my)
            }
            is Act.RSize -> region?.let { r ->
                val sz = d.pdf.sizes[regionPg]; val dx = (x - a.x0) / a.s; val dy = (y - a.y0) / a.s
                var l = a.r0.left; var t = a.r0.top; var rr = a.r0.right; var bb = a.r0.bottom
                if (a.corner == 0 || a.corner == 3) l = (l + dx).coerceIn(0f, rr - 10) else rr = (rr + dx).coerceIn(l + 10, sz[0])
                if (a.corner == 0 || a.corner == 1) t = (t + dy).coerceIn(0f, bb - 10) else bb = (bb + dy).coerceIn(t + 10, sz[1])
                r.set(l, t, rr, bb)
            }
            is Act.Move -> {
                // (not off the page: what is outside it cannot be seen, nor taken hold of again)
                selDx = within((x - a.x0) / a.s, -a.r0.left, a.pw - a.r0.right); selDy = within((y - a.y0) / a.s, -a.r0.top, a.ph - a.r0.bottom)
            }
            is Act.Scale -> selF = (hypot(x - a.ax, y - a.ay) / max(10f, a.start)).coerceIn(0.15f, 8f)
            is Act.EndDrag -> endPreview?.let { pv ->
                val s = pageScale(selPg)
                val e = Shapes.snapLine(a.ox, a.oy, (x - pageX()) / s, (y - pageY(selPg)) / s, 3f)
                if (hypot(e[0] - a.ox, e[1] - a.oy) >= 3) {
                    if (a.first) { pv.pts[0] = e[0]; pv.pts[1] = e[1] } else { pv.pts[3] = e[0]; pv.pts[4] = e[1] }
                    pv.touch()
                }
            }
            is Act.SideDrag -> endPreview?.let { pv ->
                val s = pageScale(selPg)
                val o = a.orig; val k = a.k
                val ax = o[3 * k]; val ay = o[3 * k + 1]; val bx = o[3 * k + 3]; val by = o[3 * k + 4]
                val len = hypot(bx - ax, by - ay)
                if (len > 0.5f) {
                    // the side moves straight out or in (along its normal), by as much as the pen moved that way
                    val nx = -(by - ay) / len; val ny = (bx - ax) / len
                    val t = ((x - a.x0) / s) * nx + ((y - a.y0) / s) * ny
                    val p = o.copyOf()
                    val i0 = k; val i1 = (k + 1) % 4
                    for (i in intArrayOf(i0, i1)) { p[3 * i] = o[3 * i] + nx * t; p[3 * i + 1] = o[3 * i + 1] + ny * t }
                    p[12] = p[0]; p[13] = p[1]
                    // not through the opposite side: the two neighbouring sides must keep some length
                    val j0 = (k + 3) % 4; val j1 = (k + 2) % 4
                    val keep = hypot(p[3 * i0] - p[3 * j0], p[3 * i0 + 1] - p[3 * j0 + 1]) > 3f && hypot(p[3 * i1] - p[3 * j1], p[3 * i1 + 1] - p[3 * j1 + 1]) > 3f
                    val side0 = (p[3 * i0] - o[3 * j0]) * (o[3 * i0] - o[3 * j0]) + (p[3 * i0 + 1] - o[3 * j0 + 1]) * (o[3 * i0 + 1] - o[3 * j0 + 1])
                    if (keep && side0 > 0) { System.arraycopy(p, 0, pv.pts, 0, p.size); pv.touch() }
                }
            }
            is Act.Rotate -> {
                val ang = kotlin.math.atan2(y - a.cy, x - a.cx)
                var dd = ang - a.last
                if (dd > Math.PI) dd -= (2 * Math.PI).toFloat(); if (dd < -Math.PI) dd += (2 * Math.PI).toFloat()
                a.raw += Math.toDegrees(dd.toDouble()).toFloat(); a.last = ang
                // special angles hold on a little
                var best = ((a.raw % 360f) + 360f) % 360f          // shown and kept as 0..359
                for (sp in floatArrayOf(0f, 30f, 45f, 60f, 90f, 120f, 135f, 150f, 180f, 210f, 225f, 240f, 270f, 300f, 315f, 330f, 360f)) if (abs(best - sp) < 3f) best = sp
                selRot = best % 360f
            }
            is Act.Tap -> {}
            null -> {}
        }
    }

    private fun within(v: Float, lo: Float, hi: Float) = if (lo <= hi) v.coerceIn(lo, hi) else v.coerceIn(hi, lo)

    private fun finishPen(d: OpenDoc) {
        val a = act; act = null
        when (a) {
            is Act.Tap -> { if (examAt(lastPenX, lastPenY) == a.n) { performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY); onExamButton?.invoke(a.n) } }
            is Act.Draw -> {
                removeCallbacks(snapRun)
                if (a.pts.size < 3) { onLive?.invoke(a, true); return }
                val arr = a.pts.toFloatArray()
                if (gestures && a.tool == "pen" && !a.snapped) {
                    // scribbling back and forth over writing strikes it out
                    val hit = Shapes.scribbleTargets(arr, d.notes.page(a.pg), null)
                    if (hit.isNotEmpty()) { onLive?.invoke(a, true); d.doOps(listOf(Op.Del(hit.map { it.id })), listOf(Op.Add(hit))); return }
                }
                val s = Stroke(a.id, a.pg, a.tool, a.color, a.w, arr, Ids.z(), 0L, null, a.dash)
                // straight onto the notes (no page rebuild: it is drawn on top until the pen rests)
                d.quiet = watcher; d.hint = s
                try { d.doOps(listOf(Op.Add(listOf(s))), listOf(Op.Del(listOf(s.id)))) } finally { d.quiet = null; d.hint = null }
                fresh.add(s)
                removeCallbacks(foldRun); postDelayed(foldRun, 900)
                onStroke?.invoke(s)
            }
            is Act.Erase -> {
                eSplit?.let { inkDirty.add(it.pg) }; eSplit = null
                if (a.deleted.isEmpty() && a.added.isEmpty()) return
                // the strokes are already gone from the notes (erased live); record it as one undo step
                val del = a.deleted.values.toList(); val add = a.added.values.toList()
                d.quiet = watcher
                // put the notes back as they were, then apply the whole swipe as one edit
                d.notes.apply(Op.Del(add.map { it.id }), stamp = false)
                d.notes.apply(Op.Add(del), stamp = false)
                val redo = ArrayList<Op>(); val undo = ArrayList<Op>()
                redo.add(Op.Del(del.map { it.id })); if (add.isNotEmpty()) redo.add(Op.Add(add))
                if (add.isNotEmpty()) undo.add(Op.Del(add.map { it.id })); undo.add(Op.Add(del))
                try { d.doOps(redo, undo) } finally { d.quiet = null }
                del.forEach { inkDirty.add(it.pg) }
            }
            is Act.Lasso -> if (a.ai) finishRegion(a, d) else finishLasso(a, d)
            is Act.Laser -> { a.l.end = SystemClock.uptimeMillis(); a.g?.let { onLive?.invoke(it, true) }; invalidate() }
            is Act.RMove, is Act.RSize -> onRegion?.invoke(regionScreen())
            is Act.EndDrag -> {
                val pv = endPreview; endPreview = null
                val old = d.notes.strokes[a.id]
                hidden.clear()
                if (pv != null && old != null && !pv.pts.contentEquals(old.pts)) d.doOps(listOf(Op.Add(listOf(pv))), listOf(Op.Add(listOf(old.copy()))))
                else if (selPg >= 0) inkDirty.add(selPg)
                onSelection?.invoke(selBoxScreen()); invalidate()
            }
            is Act.SideDrag -> {
                val pv = endPreview; endPreview = null
                val old = d.notes.strokes[a.id]
                hidden.clear()
                if (pv != null && old != null && !pv.pts.contentEquals(old.pts)) d.doOps(listOf(Op.Add(listOf(pv))), listOf(Op.Add(listOf(old.copy()))))
                else if (selPg >= 0) inkDirty.add(selPg)
                onSelection?.invoke(selBoxScreen()); invalidate()
            }
            is Act.Move, is Act.Scale, is Act.Rotate -> { rotating = false; commitTransform(d) }
            null -> {}
        }
    }

    // ---- eraser ----
    /** While erasing: the page's ink split in two -- everything away from the eraser recorded once
     *  (node), and what lies in `zone` (page points) drawn live every frame. Recording the whole page
     *  again for every move of the eraser took ~40 ms a frame on a page of ~1300 strokes. */
    private class EraseSplit(val pg: Int, val zone: RectF, val node: RenderNode, val scale: Float)
    private var eSplit: EraseSplit? = null

    private fun splitFor(pg: Int, ax: Float, ay: Float, bx: Float, by: Float, d: OpenDoc): EraseSplit? {
        val sz = d.pdf.sizes[pg]; val s = pageScale(pg)
        if (!layered(sz, s) || debugNoRegion || zooming) return null
        val m = max(120f, 260 * dp / s)
        val zone = RectF(min(ax, bx) - m, min(ay, by) - m, max(ax, bx) + m, max(ay, by) + m)
        val node = eSplit?.node ?: RenderNode("erase")
        val w = ceil(sz[0] * s).toInt().coerceAtLeast(1); val h = ceil(sz[1] * s).toInt().coerceAtLeast(1)
        node.setPosition(0, 0, w, h)
        val list = d.notes.page(pg)
        node.setUseCompositingLayer(list.isNotEmpty(), null)
        val rc = node.beginRecording(w, h)
        try {
            rc.scale(s, s)
            for (pass in 0..2) for (st in list) {
                if (st.id in hidden) continue
                if ((pass == 0) != (st.tool == "cover") || (pass == 1) != (st.tool == "img")) continue
                val b = st.bbox()
                if (!(b[2] < zone.left || b[0] > zone.right || b[3] < zone.top || b[1] > zone.bottom)) continue      // near: drawn live
                drawStroke(rc, st, d)
            }
        } finally { node.endRecording() }
        // (what was shown for this page so far is made again once the erasing ends)
        inkDirty.add(pg); fresh.removeAll { it.pg == pg }; recents.remove(pg)
        return EraseSplit(pg, zone, node, s)
    }

    private fun eraseAt(a: Act.Erase, x: Float, y: Float, d: OpenDoc) {
        val pg = pageAt(y); if (pg < 0) return
        val s = pageScale(pg)
        val px = (x - pageX()) / s; val py = (y - pageY(pg)) / s
        val r = eraserR * dp * 0.75f / s
        val x0: Float; val y0: Float
        if (a.lastPg == pg) { x0 = a.lx; y0 = a.ly } else { x0 = px; y0 = py }
        // the eraser's way from (x0, y0) to (px, py) must lie well inside the live zone: else a new split
        val es0 = eSplit
        val reach0 = r + 8f
        if (es0 == null || es0.pg != pg || abs(es0.scale - s) > 0.001f ||
            min(x0, px) - reach0 < es0.zone.left || max(x0, px) + reach0 > es0.zone.right || min(y0, py) - reach0 < es0.zone.top || max(y0, py) + reach0 > es0.zone.bottom) {
            eSplit = splitFor(pg, x0, y0, px, py, d)
        }
        a.lastPg = pg; a.lx = px; a.ly = py
        val bx0 = min(x0, px) - r; val bx1 = max(x0, px) + r; val by0 = min(y0, py) - r; val by1 = max(y0, py) + r
        var changed = false
        for (st in d.notes.page(pg).toList()) {
            if (!st.isInk) continue
            val b = st.bbox()
            if (b[2] < bx0 || b[0] > bx1 || b[3] < by0 || b[1] > by1) continue
            val reach = r + st.w / 2
            val p = st.pts; val n = st.n
            if (a.mode == "stroke") {
                var hit = false
                var k = 0
                while (k < max(1, n - 1) && !hit) {
                    val k2 = min(k + 1, n - 1)
                    if (Geo.segSeg(p[3 * k], p[3 * k + 1], p[3 * k2], p[3 * k2 + 1], x0, y0, px, py) < reach) hit = true
                    k++
                }
                if (hit) { drop(a, st, d); changed = true }
            } else {
                // rub out only what is under the eraser: cut the stroke, keep the rest as new strokes
                val step = max(r / 3, 0.3f)
                val rs = ArrayList<Float>(n * 4)
                for (k in 0 until n) {
                    if (k > 0) {
                        val ax = p[3 * k - 3]; val ay = p[3 * k - 2]; val bx = p[3 * k]; val by = p[3 * k + 1]
                        val m = floor(hypot(bx - ax, by - ay) / step).toInt()
                        for (j in 1 until m) { val t = j.toFloat() / m; rs.add(ax + (bx - ax) * t); rs.add(ay + (by - ay) * t); rs.add(p[3 * k - 1] + (p[3 * k + 2] - p[3 * k - 1]) * t) }
                    }
                    rs.add(p[3 * k]); rs.add(p[3 * k + 1]); rs.add(p[3 * k + 2])
                }
                var any = false
                val keep = BooleanArray(rs.size / 3)
                for (k in keep.indices) { val cut = Geo.ptSeg(rs[3 * k], rs[3 * k + 1], x0, y0, px, py) < reach; keep[k] = !cut; if (cut) any = true }
                if (!any) continue
                drop(a, st, d)
                var piece = ArrayList<Float>()
                fun flush() {
                    if (piece.size >= 6) {
                        val ns = Stroke(Ids.stroke(), st.pg, st.tool, st.cs, st.w, piece.toFloatArray(), st.z)
                        a.added[ns.id] = ns; d.notes.apply(Op.Add(listOf(ns)), stamp = false)
                    }
                    piece = ArrayList()
                }
                for (k in keep.indices) if (keep[k]) { piece.add(rs[3 * k]); piece.add(rs[3 * k + 1]); piece.add(rs[3 * k + 2]) } else flush()
                flush()
                changed = true
            }
        }
        if (changed) { inkDirty.add(pg); fresh.removeAll { it.pg == pg } }
        // (with a split, the page is not recorded again now: its far part is unchanged, the near part is drawn live)
    }
    private fun drop(a: Act.Erase, st: Stroke, d: OpenDoc) {
        if (a.added.remove(st.id) == null) a.deleted[st.id] = st
        d.notes.apply(Op.Del(listOf(st.id)), stamp = false)
    }

    // ---- lasso ----
    private fun finishLasso(a: Act.Lasso, d: OpenDoc) {
        var span = 0f
        var k = 2
        while (k < a.pts.size) { span = max(span, hypot(a.pts[k] - a.pts[0], a.pts[k + 1] - a.pts[1])); k += 2 }
        val s = pageScale(a.pg); val px = pageX(); val py = pageY(a.pg)
        selIds.clear(); selDx = 0f; selDy = 0f; selF = 1f
        if (span < 8 * dp) {
            // a tap: the stroke under the pen
            val tx = (a.pts[0] - px) / s; val ty = (a.pts[1] - py) / s
            var best: Stroke? = null; var bestD = 14 * dp / s
            for (st in d.notes.page(a.pg)) {
                if (st.tool == "cover") continue
                val b = st.bbox()
                if (tx < b[0] - bestD || tx > b[2] + bestD || ty < b[1] - bestD || ty > b[3] + bestD) continue
                if (st.tool == "img") { if (best == null) best = st; continue }
                val p = st.pts
                for (i in 0 until max(1, st.n - 1)) {
                    val i2 = min(i + 1, st.n - 1)
                    val dd = Geo.ptSeg(tx, ty, p[3 * i], p[3 * i + 1], p[3 * i2], p[3 * i2 + 1])
                    if (dd < bestD) { bestD = dd; best = st }
                }
            }
            best?.let { selIds.add(it.id) }
        } else {
            val poly = FloatArray(a.pts.size)
            k = 0
            while (k < a.pts.size) { poly[k] = (a.pts[k] - px) / s; poly[k + 1] = (a.pts[k + 1] - py) / s; k += 2 }
            for (st in d.notes.page(a.pg)) {
                if (st.tool == "cover") continue
                if (st.tool == "img") {
                    val p = st.pts
                    val cs = arrayOf(floatArrayOf(p[0], p[1]), floatArrayOf(p[3], p[1]), floatArrayOf(p[3], p[4]), floatArrayOf(p[0], p[4]), floatArrayOf((p[0] + p[3]) / 2, (p[1] + p[4]) / 2))
                    if (cs.count { Geo.inPoly(it[0], it[1], poly) } >= 3) selIds.add(st.id)
                    continue
                }
                val n = st.n; val step = max(1, n / 40)
                var hit = 0; var tot = 0
                var i = 0
                while (i < n) { tot++; if (Geo.inPoly(st.pts[3 * i], st.pts[3 * i + 1], poly)) hit++; i += step }
                if (tot > 0 && hit.toFloat() / tot >= 0.5f) selIds.add(st.id)
            }
        }
        selPg = if (selIds.isEmpty()) -1 else a.pg
        onSelection?.invoke(selBoxScreen())
    }

    // ---- the region lasso: a part of the page, everything inside the loop, as it looks ----
    private fun finishRegion(a: Act.Lasso, d: OpenDoc) {
        val s = pageScale(a.pg); val px = pageX(); val py = pageY(a.pg); val sz = d.pdf.sizes[a.pg]
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        var k = 0
        while (k < a.pts.size) { x0 = min(x0, a.pts[k]); x1 = max(x1, a.pts[k]); y0 = min(y0, a.pts[k + 1]); y1 = max(y1, a.pts[k + 1]); k += 2 }
        val r = RectF(((x0 - px) / s).coerceIn(0f, sz[0]), ((y0 - py) / s).coerceIn(0f, sz[1]), ((x1 - px) / s).coerceIn(0f, sz[0]), ((y1 - py) / s).coerceIn(0f, sz[1]))
        if (r.width() < 8 || r.height() < 8) { clearRegion(); return }
        region = r; regionPg = a.pg
        onRegion?.invoke(regionScreen())
    }
    private fun regionScreen(): RectF? {
        val r = region ?: return null
        if (regionPg < 0 || regionPg >= tops.size) return null
        val s = pageScale(regionPg); val px = pageX(); val py = pageY(regionPg)
        return RectF(px + r.left * s, py + r.top * s, px + r.right * s, py + r.bottom * s)
    }
    fun clearRegion() { if (region != null) { region = null; regionPg = -1; onRegion?.invoke(null); invalidate() } }

    private fun hideSelection(on: Boolean) {
        hidden.clear()
        if (on) hidden.addAll(selIds)
        if (selPg >= 0) inkDirty.add(selPg)
        invalidate()
    }

    private fun commitTransform(d: OpenDoc) {
        val olds = selIds.mapNotNull { d.notes.strokes[it] }
        if (olds.isNotEmpty() && (selDx != 0f || selDy != 0f || selF != 1f || selRot != 0f)) {
            val cosr = kotlin.math.cos(Math.toRadians(selRot.toDouble())).toFloat(); val sinr = kotlin.math.sin(Math.toRadians(selRot.toDouble())).toFloat()
            val news = olds.map { o ->
                var n = o.copy()
                if (selRot != 0f && n.tool == "img") return@map n          // pictures stay upright
                val p = n.pts
                var k = 0
                while (k < p.size) {
                    var qx = p[k]; var qy = p[k + 1]
                    if (selRot != 0f) { val rx = qx - selRx; val ry = qy - selRy; qx = selRx + rx * cosr - ry * sinr; qy = selRy + rx * sinr + ry * cosr }
                    p[k] = selAx + (qx - selAx) * selF + selDx; p[k + 1] = selAy + (qy - selAy) * selF + selDy; k += 3
                }
                if (n.isInk && !Shapes.isShape(o)) n.w = o.w * selF        // handwriting scales with its size; lines and shapes keep their thickness
                n.touch(); n
            }
            hidden.clear()
            d.doOps(listOf(Op.Add(news)), listOf(Op.Add(olds.map { it.copy() })))
        } else hideSelection(false)
        selDx = 0f; selDy = 0f; selF = 1f; selRot = 0f
        hidden.clear()
        onSelection?.invoke(selBoxScreen())
        invalidate()
    }

    private fun trySnap() {
        val a = act as? Act.Draw ?: return
        if (a.snapped || !penDown || SystemClock.uptimeMillis() - a.stillAt < 500) return
        var curve = false
        // a line, circle, rectangle ...; anything else that is large enough: the same curve, drawn cleanly
        val shape = Shapes.recognize(a.pts) ?: (if (a.tool == "hl") null else CurveFit.fit(a.pts))?.also { curve = true } ?: return
        if (a.tool == "hl" && shape.size != 6) return
        a.pts = ArrayList(shape.toList()); a.snapped = true; a.sent = 0; a.sentAt = 0L
        a.fitKind = if (curve) "curve" else if (shape.size == 6) "line" else "shape"
        a.fitBase = shape
        var x0 = Float.MAX_VALUE; var y0 = Float.MAX_VALUE; var x1 = -Float.MAX_VALUE; var y1 = -Float.MAX_VALUE
        var k = 0
        while (k < shape.size) { x0 = min(x0, shape[k]); x1 = max(x1, shape[k]); y0 = min(y0, shape[k + 1]); y1 = max(y1, shape[k + 1]); k += 3 }
        a.fx0 = x0; a.fy0 = y0; a.fx1 = x1; a.fy1 = y1; a.fpx = a.stillX; a.fpy = a.stillY; a.fitMoved = false
        performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
        invalidate()
    }

    /** The pen is still down on a fitted shape: a line turns and stretches with the pen, a circle or
     *  rectangle grows and shrinks around its centre. */
    private fun adjustFit(a: Act.Draw, px: Float, py: Float, s: Float) {
        if (!a.fitMoved && hypot(px - a.fpx, py - a.fpy) < 3 * dp / s) return        // the hand's tremble while holding
        a.fitMoved = true
        if (a.fitKind == "curve") return          // a fitted curve stays as it is
        if (a.fitKind == "line") {
            val ax = a.pts[0]; val ay = a.pts[1]
            val e = Shapes.snapLine(ax, ay, px, py, 3f)
            if (hypot(e[0] - ax, e[1] - ay) < 4) return
            a.pts = arrayListOf(ax, ay, 0.5f, e[0], e[1], 0.5f)
        } else {
            val cx = (a.fx0 + a.fx1) / 2; val cy = (a.fy0 + a.fy1) / 2
            val k = (hypot(px - cx, py - cy) / max(2f, hypot(a.fpx - cx, a.fpy - cy))).coerceIn(0.15f, 12f)
            val base = a.fitBase ?: return
            val sh = ArrayList<Float>(base.size)
            var q = 0
            while (q < base.size) { sh.add(cx + (base[q] - cx) * k); sh.add(cy + (base[q + 1] - cy) * k); sh.add(base[q + 2]); q += 3 }
            a.pts = sh
        }
    }

    // ---- copy / paste (kept in a file, so it works across PDFs and windows) ----
    private fun clipFile() = java.io.File(context.filesDir, "clip.json")
    fun copySelection(): Boolean {
        val d = doc ?: return false
        val olds = selIds.mapNotNull { d.notes.strokes[it] }
        if (olds.isEmpty()) return false
        val b = selBoxPage() ?: return false
        val arr = org.json.JSONArray()
        for (o in olds) { val c = o.copy(); var k = 0; while (k < c.pts.size) { c.pts[k] -= b.left; c.pts[k + 1] -= b.top; k += 3 }; arr.put(c.toJson().put("from", d.rel)) }
        return try { clipFile().writeText(org.json.JSONObject().put("w", b.width().toDouble()).put("h", b.height().toDouble()).put("s", arr).toString()); true } catch (e: Exception) { false }
    }
    fun cutSelection() { if (copySelection()) deleteSelection() }
    fun canPaste() = clipFile().exists()
    /** when something was last copied inside the app (ms; 0 = never) */
    fun clipTime(): Long = clipFile().lastModified()

    /** Everything written on the page under the screen height y becomes the selection. */
    fun selectAllAt(y: Float): Boolean {
        val d = doc ?: return false
        var pg = pageAt(y); if (pg < 0) pg = cur
        val ids = d.notes.page(pg).filter { it.tool != "cover" }.map { it.id }
        if (ids.isEmpty()) return false
        tool = "lasso"
        select(ids, pg)
        return true
    }

    /** Puts what was copied onto the page: around the screen point (atX, atY), or in the middle of the screen. */
    fun paste(atX: Float = -1f, atY: Float = -1f): Boolean {
        val d = doc ?: return false
        if (tops.isEmpty()) return false
        val tx = if (atX < 0) width / 2f else atX; val ty = if (atY < 0) height / 2f else atY
        val o = try { org.json.JSONObject(clipFile().readText()) } catch (e: Exception) { return false }
        val arr = o.optJSONArray("s") ?: return false
        val w = o.optDouble("w").toFloat(); val h = o.optDouble("h").toFloat()
        var pg = pageAt(ty); if (pg < 0) pg = pageAt(height / 2f); if (pg < 0) return false
        val s = pageScale(pg); val sz = d.pdf.sizes[pg]
        val ox = ((tx - pageX()) / s - w / 2).coerceIn(2f, max(2f, sz[0] - w - 2))
        val oy = ((ty - pageY(pg)) / s - h / 2).coerceIn(2f, max(2f, sz[1] - h - 2))
        val list = ArrayList<Stroke>()
        for (i in 0 until arr.length()) {
            val j = arr.optJSONObject(i) ?: continue
            val st = Stroke.fromJson(j) ?: continue
            if (st.tool == "img") {       // the picture file comes along
                val from = j.optString("from"); val src = st.src ?: continue
                try { val a = java.io.File(d.store.imgDir(d.store.file(from)), src); val b = java.io.File(d.store.imgDir(d.file), src); if (a.exists() && !b.exists()) { b.parentFile?.mkdirs(); a.copyTo(b) } } catch (e: Exception) { }
            }
            val n = st.copy(Ids.stroke()); n.pg = pg; n.z = Ids.z(); n.m = 0
            var k = 0
            while (k < n.pts.size) { n.pts[k] += ox; n.pts[k + 1] += oy; k += 3 }
            n.touch(); list.add(n)
        }
        if (list.isEmpty()) return false
        d.doOps(listOf(Op.Add(list)), listOf(Op.Del(list.map { it.id })))
        select(list.map { it.id }, pg)
        return true
    }
    /** The one selected picture, if the selection is exactly that. */
    fun selectedPicture(): Stroke? = if (selIds.size == 1) doc?.notes?.strokes?.get(selIds.first())?.takeIf { it.tool == "img" } else null
    fun replacePictureSrc(id: String, src: String) {
        val d = doc ?: return
        val o = d.notes.strokes[id] ?: return
        val n = o.copy(); n.src = src
        d.doOps(listOf(Op.Add(listOf(n))), listOf(Op.Add(listOf(o.copy()))))
    }

    // ---- the region lasso's box: lift that part of the PDF out as a picture, or paint it white ----
    fun regionLift(wipeOnly: Boolean, done: (Boolean) -> Unit) {
        val d = doc ?: return done(false)
        val r = region ?: return done(false)
        val pg = regionPg
        val cover = Stroke(Ids.stroke(), pg, "cover", "#ffffff", 0f, floatArrayOf(r.left, r.top, 1f, r.right, r.bottom, 1f), Ids.z())
        if (wipeOnly) {
            d.doOps(listOf(Op.Add(listOf(cover))), listOf(Op.Del(listOf(cover.id))))
            clearRegion(); done(true); return
        }
        val scale = min(4f, 2400f / max(r.width(), r.height()))
        val clip = RectF(r)
        d.pdf.render(pg, scale, clip, { true }) { bmp ->
            d.store.ioHandler.post {
                var src: String? = null
                try {
                    val bytes = java.io.ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                    val md = java.security.MessageDigest.getInstance("SHA-1").digest(bytes)
                    src = md.joinToString("") { "%02x".format(it) }.take(20) + ".png"
                    val f = java.io.File(d.store.imgDir(d.file), src); f.parentFile?.mkdirs(); f.writeBytes(bytes)
                } catch (e: Exception) { src = null }
                post {
                    if (src == null || doc !== d) { done(false); return@post }
                    val pic = Stroke(Ids.stroke(), pg, "img", "", 0f, floatArrayOf(clip.left, clip.top, 1f, clip.right, clip.bottom, 1f), Ids.z(), 0L, src)
                    d.doOps(listOf(Op.Add(listOf(cover, pic))), listOf(Op.Del(listOf(cover.id, pic.id))))
                    clearRegion()
                    done(true)
                    select(listOf(pic.id), pg)
                }
            }
        }
    }

    // ---- helpers ----
    /** The part of this view that shows paper (the pages in view, between the grey margins). */
    fun paperOnScreen(): RectF? {
        val d = doc ?: return null
        if (tops.isEmpty() || width == 0 || height == 0) return null
        val pg = cur.coerceIn(0, tops.size - 1); val n = tops.size - 1
        val l = pageX(); val w = d.pdf.sizes[pg][0] * pageScale(pg)
        val r = RectF(max(0f, l), max(0f, pageY(0)), min(width.toFloat(), l + w), min(height.toFloat(), pageY(n) + hs[n] * zoom))
        return if (r.width() > 40 && r.height() > 40) r else null
    }

    fun clearSelection() {
        if (selIds.isEmpty() && selPg < 0) return
        selIds.clear(); selPg = -1; selDx = 0f; selDy = 0f; selF = 1f; selRot = 0f
        if (hidden.isNotEmpty()) { hidden.clear(); inkDirty.addAll(inks.keys) }
        onSelection?.invoke(null)
        invalidate()
    }
    fun selectionRect(): RectF? = selBoxScreen()
    /** how far above a selection's box its turning handle reaches (px) */
    val selReach get() = (ROT_UP + 9f) * dp

    fun deleteSelection() {
        val d = doc ?: return
        val olds = selIds.mapNotNull { d.notes.strokes[it] }
        if (olds.isEmpty()) return
        d.doOps(listOf(Op.Del(olds.map { it.id })), listOf(Op.Add(olds)))
        clearSelection()
    }
    fun restyleSelection(color: String?, widthFactor: Float) {
        val d = doc ?: return
        val olds = selIds.mapNotNull { d.notes.strokes[it] }.filter { it.isInk }
        if (olds.isEmpty()) return
        val news = olds.map { o -> o.copy().also { n -> if (color != null) n.setColor(color); n.w = (o.w * widthFactor).coerceIn(0.2f, 40f); n.touch() } }
        d.doOps(listOf(Op.Add(news)), listOf(Op.Add(olds.map { it.copy() })))
        onSelection?.invoke(selBoxScreen())
    }
    /** Copies of the selected strokes, placed a little lower; they become the selection. */
    fun duplicateSelection() {
        val d = doc ?: return
        val olds = selIds.mapNotNull { d.notes.strokes[it] }
        if (olds.isEmpty()) return
        val news = olds.map { o -> o.copy(Ids.stroke()).also { n -> n.z = Ids.z(); var k = 0; while (k < n.pts.size) { n.pts[k] += 12f; n.pts[k + 1] += 12f; k += 3 }; n.touch() } }
        d.doOps(listOf(Op.Add(news)), listOf(Op.Del(news.map { it.id })))
        selIds.clear(); selIds.addAll(news.map { it.id })
        onSelection?.invoke(selBoxScreen()); invalidate()
    }

    // ---- fingers: scroll, fling, pinch ----
    /** a finger rested on the page (screen x, y): the page's menu */
    var onLongPress: ((Float, Float) -> Unit)? = null
    private var lpX = 0f; private var lpY = 0f
    private val longRun = Runnable {
        if (fingers == 1 && !zooming && !sbDrag && doc != null && pageAt(lpY) >= 0) {
            endFingers(); scroller.forceFinished(true)
            performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
            onLongPress?.invoke(lpX, lpY)
        }
    }

    /** two fingers tapped together: undo; three: redo (like other note apps) */
    var onFingerTap: ((Int) -> Unit)? = null
    private var ftStart = 0L; private var ftMax = 0; private var ftMoved = false; private var ftZoom = 1f; private var ftSx = 0f; private var ftSy = 0f
    private val ftX = FloatArray(5); private val ftY = FloatArray(5)

    private fun fingerEvent(ev: MotionEvent): Boolean {
        if (doc == null) return true
        // a quick tap of several fingers (no scrolling, no pinching): undo / redo
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> { ftStart = ev.eventTime; ftMax = 1; ftMoved = false; ftZoom = zoom; ftSx = sx; ftSy = sy; ftX[0] = ev.x; ftY[0] = ev.y }
            MotionEvent.ACTION_POINTER_DOWN -> {
                ftMax = max(ftMax, ev.pointerCount)
                val k = ev.actionIndex; val id = ev.getPointerId(k)
                if (id in 0..4) { ftX[id] = ev.getX(k); ftY[id] = ev.getY(k) }
            }
            MotionEvent.ACTION_MOVE -> for (k in 0 until ev.pointerCount) {
                val id = ev.getPointerId(k)
                if (id in 0..4 && hypot(ev.getX(k) - ftX[id], ev.getY(k) - ftY[id]) > 18 * dp) ftMoved = true
            }
        }
        if (ev.actionMasked == MotionEvent.ACTION_UP && ftMax >= 2 && !ftMoved && ev.eventTime - ftStart < 320 && abs(zoom - ftZoom) < 0.02f) {
            val n = ftMax; ftMax = 0
            // (undo the little scroll / zoom the fingers may have made)
            zoom = ftZoom; sx = ftSx; sy = ftSy; clampScroll(); scroller.forceFinished(true)
            endFingers(); invalidate()
            onFingerTap?.invoke(n)
            return true
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                scroller.forceFinished(true)
                val t = thumb()
                if (t != null && ev.x < 26 * dp && ev.y in (t[0] - 8 * dp)..(t[0] + t[1] + 8 * dp) && ev.touchMajor < 46 * dp) {
                    sbDrag = true; sbOff = ev.y - t[0]; fingers = 1; return true
                }
                vt?.recycle(); vt = VelocityTracker.obtain(); vt?.addMovement(ev)
                fingers = 1; gx = ev.x; gy = ev.y
                lpX = ev.x; lpY = ev.y; removeCallbacks(longRun)
                tapN = examAt(ev.x, ev.y)
                if (tapN < 0) postDelayed(longRun, 480)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                if (sbDrag) return true
                removeCallbacks(longRun)
                fingers = ev.pointerCount
                if (fingers >= 2) beginPinch(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                if (sbDrag) { scrollBarTo(ev.y); return true }
                if (fingers == 0) return true
                if (hypot(ev.x - lpX, ev.y - lpY) > 9 * dp) removeCallbacks(longRun)
                vt?.addMovement(ev)
                if (ev.pointerCount >= 2) {
                    val dd = hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1))
                    val cx = (ev.getX(0) + ev.getX(1)) / 2; val cy = (ev.getY(0) + ev.getY(1)) / 2
                    val nz = (pinchZ0 * dd / max(10f, pinchD0)).coerceIn(0.5f, 6f)
                    if (abs(nz - zoom) > 1e-4f) { zoom = nz; zooming = true }
                    sx = anchorU * zoom + leftOf() - cx; sy = anchorV * zoom - cy
                    clampScroll()
                } else {
                    sx -= ev.x - gx; sy -= ev.y - gy; gx = ev.x; gy = ev.y
                    clampScroll()
                }
                invalidate()
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (sbDrag) return true
                val left = ev.pointerCount - 1
                fingers = left
                val keep = if (ev.actionIndex == 0) 1 else 0
                gx = ev.getX(keep); gy = ev.getY(keep)
                if (left >= 2) beginPinch(ev) else if (zooming) settleSoon()
            }
            MotionEvent.ACTION_UP -> {
                if (sbDrag) { sbDrag = false; fingers = 0; settleSoon(); invalidate(); return true }
                if (tapN >= 0 && fingers == 1 && !zooming && hypot(ev.x - lpX, ev.y - lpY) < 12 * dp && examAt(ev.x, ev.y) == tapN) {
                    val n = tapN; tapN = -1; endFingers(); onExamButton?.invoke(n); return true
                }
                tapN = -1
                val v = vt
                if (v != null && fingers == 1 && !zooming) {
                    v.computeCurrentVelocity(1000)
                    if (hypot(v.xVelocity, v.yVelocity) > 250) {
                        scroller.fling(sx.toInt(), sy.toInt(), -v.xVelocity.toInt(), -v.yVelocity.toInt(), 0, max(0f, contentW() - width).toInt(), 0, max(0f, totalH * zoom - height).toInt())
                        postInvalidateOnAnimation()
                    }
                }
                endFingers()
            }
            MotionEvent.ACTION_CANCEL -> endFingers()
        }
        return true
    }
    private fun beginPinch(ev: MotionEvent) {
        pinchD0 = hypot(ev.getX(0) - ev.getX(1), ev.getY(0) - ev.getY(1)); pinchZ0 = zoom
        val cx = (ev.getX(0) + ev.getX(1)) / 2; val cy = (ev.getY(0) + ev.getY(1)) / 2
        anchorU = (cx + sx - leftOf()) / zoom; anchorV = (cy + sy) / zoom
    }
    private fun endFingers() {
        removeCallbacks(longRun)
        fingers = 0; sbDrag = false
        vt?.recycle(); vt = null
        settleSoon()
    }
    private fun scrollBarTo(y: Float) {
        val t = thumb() ?: return
        val maxSy = max(0f, totalH * zoom - height)
        sy = ((y - sbOff) / max(1f, height - t[1])).coerceIn(0f, 1f) * maxSy
        clampScroll(); invalidate()
    }

    override fun computeScroll() {
        if (scroller.computeScrollOffset()) {
            sx = scroller.currX.toFloat(); sy = scroller.currY.toFloat()
            clampScroll(); postInvalidateOnAnimation()
        }
    }

    // =================================================================================== things put on the page
    fun visibleWidthPt(): Float {
        if (doc == null || tops.isEmpty()) return 400f
        val pg = pageAt(height / 2f); val s = pageScale(pg)
        return (min(width.toFloat(), pageX() + baseW * zoom) - max(0f, pageX())) / s - 60 * dp / s
    }


    /** A picture onto the page: around the screen point (atX, atY), or in the middle of the screen. */
    fun placePicture(src: String, w: Float, h: Float, atX: Float = -1f, atY: Float = -1f) {
        val d = doc ?: return
        if (tops.isEmpty()) return
        val tx = if (atX < 0) width / 2f else atX; val ty = if (atY < 0) height / 2f else atY
        val pg = pageAt(ty); val s = pageScale(pg); val sz = d.pdf.sizes[pg]
        val k = min(1f, min((sz[0] - 20) / w, (sz[1] - 20) / h))
        val pw = w * k; val ph = h * k
        val x = ((tx - pageX()) / s - pw / 2).coerceIn(2f, max(2f, sz[0] - pw - 2))
        val y = ((ty - pageY(pg)) / s - ph / 2).coerceIn(2f, max(2f, sz[1] - ph - 2))
        val st = Stroke(Ids.stroke(), pg, "img", "", 0f, floatArrayOf(x, y, 1f, x + pw, y + ph, 1f), Ids.z(), 0L, src)
        d.doOps(listOf(Op.Add(listOf(st))), listOf(Op.Del(listOf(st.id))))
        select(listOf(st.id), pg)
    }

    /** A picture of what the view shows (rect in view pixels; null = all of it). */
    fun snapshot(rect: android.graphics.Rect?, scale: Float = 1f, cb: (Bitmap?) -> Unit) {
        val win = (context as? android.app.Activity)?.window ?: run { cb(null); return }
        if (width == 0 || height == 0) { cb(null); return }
        val loc = IntArray(2); getLocationInWindow(loc)
        val r = android.graphics.Rect(rect ?: android.graphics.Rect(0, 0, width, height))
        r.intersect(0, 0, width, height)
        if (r.width() < 4 || r.height() < 4) { cb(null); return }
        r.offset(loc[0], loc[1])
        val bmp = Bitmap.createBitmap(max(1, (r.width() * scale).toInt()), max(1, (r.height() * scale).toInt()), Bitmap.Config.ARGB_8888)
        try {
            android.view.PixelCopy.request(win, r, bmp, { res -> cb(if (res == android.view.PixelCopy.SUCCESS) bmp else null) }, android.os.Handler(android.os.Looper.getMainLooper()))
        } catch (e: Exception) { cb(null) }
    }

    fun select(ids: Collection<String>, pg: Int) {
        selIds.clear(); selIds.addAll(ids); selPg = pg; selDx = 0f; selDy = 0f; selF = 1f
        selBoxScreen()?.let { android.util.Log.i("SideTab", "selected box ${it.left.toInt()} ${it.top.toInt()} ${it.right.toInt()} ${it.bottom.toInt()}") }
        onSelection?.invoke(selBoxScreen()); invalidate()
    }
}

private const val LASER_FADE_MS = 900L
/** how far ahead of the pen's last report its line is drawn (about a third of what the screen is behind) */
private const val AHEAD_MS = 9f
/** New strokes are joined into the page texture only once the pen has been away (not on the screen,
 *  not hovering) this long ... */
private const val FOLD_AWAY_MS = 1200L
/** ... or once this many are waiting (each is drawn on its own every frame until then). */
private const val FOLD_MAX_FRESH = 24
/** At most this many strokes in a page's recent-strokes pieces; then the page texture is made again
 *  (once the pen has gone away: while it is near, the pieces simply grow). */
private const val RECENT_MAX = 150
/** strokes in one piece of a page's recent-strokes texture */
private const val RECENT_PIECE = 40
/** segments in one recorded piece of the stroke being written */
private const val LIVE_PIECE = 48
/** the turning handle of a selection: this far (dp) above its box */
private const val ROT_UP = 30f
private const val GRAB_NONE = -1
private const val GRAB_TURN = 10
private const val GRAB_MOVE = 11

/** Paper grain for the colored pencil: a seamless tile of white whose alpha is mostly high, with soft
 *  lighter specks where the pencil skips over the paper's tooth. Made once. */
private val pencilGrain: Bitmap by lazy {
    val n = 128
    val rnd = java.util.Random(7)
    val raw = FloatArray(n * n) { rnd.nextFloat() }
    val px = IntArray(n * n)
    for (y in 0 until n) for (x in 0 until n) {
        var s = 0f
        for (dy in -1..1) for (dx in -1..1) s += raw[((y + dy + n) % n) * n + (x + dx + n) % n]
        val t = (s / 9f - 0.5f) / 0.096f                          // about a standard normal value
        // the paper's larger bumps: the same noise averaged over a wider patch
        var s2 = 0f
        for (dy in -4..4 step 2) for (dx in -4..4 step 2) s2 += raw[((y + dy + n) % n) * n + (x + dx + n) % n]
        val t2 = (s2 / 25f - 0.5f) / 0.058f
        // mostly covered, with clear light specks where the pencil skips the hollows of the paper
        val v = 0.74f + 0.20f * t + 0.13f * t2
        val a = (v * (0.86f + 0.14f * raw[y * n + x])).coerceIn(0.10f, 1f)
        px[y * n + x] = ((a * 255).toInt() shl 24) or 0xFFFFFF
    }
    Bitmap.createBitmap(px, n, n, Bitmap.Config.ARGB_8888)
}
