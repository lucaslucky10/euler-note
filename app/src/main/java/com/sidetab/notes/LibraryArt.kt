package com.sidetab.notes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.util.LruCache
import android.view.View
import androidx.core.graphics.PathParser
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.Executors
import kotlin.math.max
import kotlin.math.min

/** A folder as it looks in the library: a coloured folder with a tab, an optional glyph on its
 *  front and a star when it is a favourite. Drawn at the bottom of the view, as wide as it can. */
class FolderView(ctx: Context) : View(ctx) {
    private val dp = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val m = Matrix()
    private var glyphPaths: List<Path> = emptyList()
    var color = 0xFF6FA8F5.toInt()
        set(v) { field = v; invalidate() }
    var glyph = ""
        set(v) { field = v; val d = if (v == "laptop") Icons.LAPTOP else Icons.glyph(v); glyphPaths = if (d.isEmpty()) emptyList() else d.split("|").map { PathParser.createPathFromPathData(it) }; invalidate() }
    var star = false
        set(v) { field = v; invalidate() }
    /** part of the view's width the folder takes */
    var fill = 0.86f
    /** 0 = shut .. 1 = its front leans forward (something is held over it) */
    var open = 0f
        set(v) { field = v; invalidate() }

    override fun onDraw(c: Canvas) {
        val w = width * fill; val h = min(w * 0.78f, height - 6 * dp)
        val x0 = (width - w) / 2; val y1 = height - 5 * dp; val y0 = y1 - h
        val r = w * 0.075f
        val back = Pal.mix(color, Color.BLACK, 0.16f)
        val front = color
        // the back with its tab
        val tabW = w * 0.42f; val tabH = h * 0.13f
        path.rewind()
        path.moveTo(x0, y0 + r); path.quadTo(x0, y0, x0 + r, y0)
        path.lineTo(x0 + tabW - r, y0); path.quadTo(x0 + tabW, y0, x0 + tabW + tabH * 0.55f, y0 + tabH * 0.6f)
        path.quadTo(x0 + tabW + tabH, y0 + tabH, x0 + tabW + tabH * 1.6f, y0 + tabH)
        path.lineTo(x0 + w - r, y0 + tabH); path.quadTo(x0 + w, y0 + tabH, x0 + w, y0 + tabH + r)
        path.lineTo(x0 + w, y1 - r); path.quadTo(x0 + w, y1, x0 + w - r, y1)
        path.lineTo(x0 + r, y1); path.quadTo(x0, y1, x0, y1 - r); path.close()
        p.style = Paint.Style.FILL; p.color = back
        p.setShadowLayer(7 * dp, 0f, 3 * dp, if (Pal.dark) 0x66000000 else 0x26000000)
        c.drawPath(path, p)
        p.clearShadowLayer()
        // the front
        val fy = y0 + tabH + h * (0.085f + 0.17f * open)
        if (open > 0f) {          // a sheet looks out of it
            p.color = Pal.mix(back, Color.WHITE, 0.86f)
            c.drawRoundRect(x0 + w * 0.07f, fy - h * 0.15f * open, x0 + w * 0.93f, y1 - r, r * 0.6f, r * 0.6f, p)
        }
        p.color = Pal.mix(front, Color.WHITE, 0.3f)
        flap(c, x0, fy, w, y1, r)
        // (the lighter one shows as a thin edge along the top, like paper catching light)
        p.color = front
        flap(c, x0, fy + max(1.3f * dp, h * 0.018f), w, y1, r)
        val ink = if (Pal.on(front) == Color.WHITE) 0x8CFFFFFF.toInt() else 0x59000000
        if (glyphPaths.isNotEmpty()) {
            val s = (y1 - fy) * 0.44f; val k = s / 24f
            m.setScale(k, k); m.postTranslate(x0 + w / 2 - s / 2, (fy + y1) / 2 - s / 2)
            p.style = Paint.Style.STROKE; p.strokeWidth = max(1.4f * dp, s * 0.07f); p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND; p.color = ink
            for (g in glyphPaths) { path.rewind(); g.transform(m, path); c.drawPath(path, p) }
            p.style = Paint.Style.FILL
        }
        if (star) {
            val s = w * 0.15f; val k = s / 24f
            m.setScale(k, k); m.postTranslate(x0 + w - s - w * 0.06f, fy + h * 0.06f)
            path.rewind(); STAR.transform(m, path)
            p.color = 0xFFFFC53D.toInt(); c.drawPath(path, p)
        }
    }
    /** the front: a rounded sheet whose upper edge comes nearer (wider) as it opens */
    private fun flap(c: Canvas, x0: Float, y0: Float, w: Float, y1: Float, r: Float) {
        if (open == 0f) { c.drawRoundRect(x0, y0, x0 + w, y1, r, r, p); return }
        val o = w * 0.045f * open
        path.rewind()
        path.moveTo(x0 - o, y0 + r); path.quadTo(x0 - o, y0, x0 - o + r, y0)
        path.lineTo(x0 + w + o - r, y0); path.quadTo(x0 + w + o, y0, x0 + w + o, y0 + r)
        path.lineTo(x0 + w, y1 - r); path.quadTo(x0 + w, y1, x0 + w - r, y1)
        path.lineTo(x0 + r, y1); path.quadTo(x0, y1, x0, y1 - r); path.close()
        c.drawPath(path, p)
    }
    companion object { private val STAR = PathParser.createPathFromPathData(Icons.STAR) }
}

/** The first page of a PDF, small, with its handwriting; a paper-like placeholder until it is ready. */
class ThumbView(ctx: Context) : View(ctx) {
    private val dp = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val box = RectF()
    private val path = Path()
    private val m = Matrix()
    var bitmap: Bitmap? = null
        set(v) { val first = field == null && v != null; field = v; if (first) { fade = 0f; post(fadeIn) } else invalidate() }
    private var fade = 1f
    private val fadeIn = object : Runnable { override fun run() { fade = min(1f, fade + 0.14f); invalidate(); if (fade < 1f) postOnAnimation(this) } }
    var star = false
        set(v) { field = v; invalidate() }
    /** a picture that is ready already: shown at once, without the fade */
    fun setNow(b: Bitmap) { bitmap = b; removeCallbacks(fadeIn); fade = 1f; invalidate() }
    /** not on the tablet yet (a PDF on the laptop): drawn as an outline with a download arrow */
    var remote = false
    /** width / height of the page while the picture is not there yet */
    var aspect = 0.707f
    var fill = 0.80f

    /** where the page is drawn inside this view */
    fun page(): RectF {
        val b = bitmap
        val a = if (b != null) b.width.toFloat() / b.height else aspect
        var w = width * fill; var h = w / a
        val maxH = height - 10 * dp
        if (h > maxH) { h = maxH; w = h * a }
        val x0 = (width - w) / 2; val y1 = height - 5 * dp
        box.set(x0, y1 - h, x0 + w, y1)
        return box
    }

    override fun onDraw(c: Canvas) {
        page()
        val b = bitmap; val w = box.width(); val h = box.height()
        val r = 7 * dp
        p.style = Paint.Style.FILL; p.color = if (remote) Pal.CARD2 else Color.WHITE
        if (!remote) p.setShadowLayer(7 * dp, 0f, 3 * dp, if (Pal.dark) 0x66000000 else 0x24000000)
        c.drawRoundRect(box, r, r, p)
        p.clearShadowLayer()
        if (b != null) {
            path.rewind(); path.addRoundRect(box, r, r, Path.Direction.CW)
            c.save(); c.clipPath(path)
            p.alpha = (255 * fade).toInt(); c.drawBitmap(b, null, box, p); p.alpha = 255
            c.restore()
        }
        p.style = Paint.Style.STROKE; p.strokeWidth = max(1f, 0.8f * dp); p.color = if (Pal.dark) 0x33FFFFFF else 0x1F000000
        c.drawRoundRect(box, r, r, p)
        if (remote) {
            val s = min(w, h) * 0.3f; val k = s / 24f
            m.setScale(k, k); m.postTranslate(box.centerX() - s / 2, box.centerY() - s / 2)
            p.strokeWidth = 1.8f * dp; p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND; p.color = Pal.MUTED
            for (g in DOWN) { path.rewind(); g.transform(m, path); c.drawPath(path, p) }
        }
        if (star) {
            val s = 18 * dp; val k = s / 24f
            m.setScale(k, k); m.postTranslate(box.right - s - 5 * dp, box.top + 5 * dp)
            path.rewind(); STAR.transform(m, path)
            p.style = Paint.Style.FILL; p.color = 0xFFFFC53D.toInt(); c.drawPath(path, p)
        }
    }
    companion object {
        private val STAR = PathParser.createPathFromPathData(Icons.STAR)
        private val DOWN = Icons.IMPORT.split("|").map { PathParser.createPathFromPathData(it) }
    }
}

/** Small pictures of first pages: made once on a background thread, kept in memory and in the cache folder. */
object Thumbs {
    private val mem = LruCache<String, Bitmap>(90)
    /** the last picture shown of each document: stands in while a newer one is being made */
    private val latest = LruCache<String, Bitmap>(90)
    private val pool = Executors.newFixedThreadPool(2) { r -> Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "thumbs") }
    private val main = Handler(Looper.getMainLooper())
    private const val W = 300

    private fun key(it: Store.Item) = it.rel + "@" + it.modified + "@" + it.size + (if (it.hwp) "@" + it.view.length() else "")
    fun cached(it: Store.Item): Bitmap? = mem.get(key(it))
    fun older(it: Store.Item): Bitmap? = latest.get(it.rel)

    fun load(ctx: Context, store: Store, it: Store.Item, done: (Bitmap?) -> Unit) {
        val k = key(it)
        mem.get(k)?.let { b -> done(b); return }
        pool.execute {
            val dir = File(ctx.cacheDir, "thumbs").apply { mkdirs() }
            // named after the document too, so the pictures of its older versions can be thrown away
            val prefix = sha(it.rel).take(12) + "_"
            val f = File(dir, prefix + sha(k) + ".jpg")
            var bmp: Bitmap? = null
            if (f.exists()) bmp = try { BitmapFactory.decodeFile(f.path) } catch (e: Throwable) { null }
            if (bmp == null) {
                bmp = try { render(store, it) } catch (e: Throwable) { null }
                if (bmp != null) try {
                    f.outputStream().use { o -> bmp.compress(Bitmap.CompressFormat.JPEG, 88, o) }
                    dir.listFiles { x -> x.name.startsWith(prefix) && x.name != f.name }?.forEach { old -> old.delete() }
                } catch (e: Exception) { }
            }
            if (bmp != null) { mem.put(k, bmp); latest.put(it.rel, bmp) }
            main.post { done(bmp) }
        }
    }

    private fun render(store: Store, it: Store.Item): Bitmap? {
        if (!it.view.isFile) return null          // a HWP that no computer has turned into pages yet
        ParcelFileDescriptor.open(it.view, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
            val r = PdfRenderer(fd)
            try {
                if (r.pageCount == 0) return null
                r.openPage(0).use { pg ->
                    val k = W / pg.width.toFloat()
                    val h = (pg.height * k).toInt().coerceIn(40, W * 3)
                    val bmp = Bitmap.createBitmap(W, h, Bitmap.Config.ARGB_8888)
                    bmp.eraseColor(Color.WHITE)
                    pg.render(bmp, null, Matrix().apply { setScale(k, k) }, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    if (it.hasNotes) {
                        val c = Canvas(bmp); c.scale(k, k)
                        drawInk(c, store.loadNotes(it.file).strokes.values.filter { s -> s.pg == 0 }.sortedBy { s -> s.z }, k)
                    }
                    return bmp
                }
            } finally { r.close() }
        }
    }

    /** Handwriting in a small picture: plain lines (no pressure), pictures as pale boxes. k = pixels per page point. */
    fun drawInk(c: Canvas, strokes: List<Stroke>, k: Float) {
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
        val path = Path()
        for (s in strokes) {
            val q = s.pts
            if (q.size < 3) continue
            if (s.tool == "cover") { p.style = Paint.Style.FILL; p.color = Color.WHITE; c.drawRect(min(q[0], q[3]), min(q[1], q[4]), max(q[0], q[3]), max(q[1], q[4]), p); continue }
            if (s.tool == "img") { p.style = Paint.Style.FILL; p.color = 0x22607090; c.drawRect(min(q[0], q[3]), min(q[1], q[4]), max(q[0], q[3]), max(q[1], q[4]), p); continue }
            p.style = Paint.Style.STROKE; p.color = s.color
            p.alpha = if (s.tool == "hl") 89 else 255
            p.strokeWidth = max(if (s.tool == "hl") s.w else s.w * 0.8f, 0.9f / k)
            path.rewind(); path.moveTo(q[0], q[1])
            var i = 3
            while (i < q.size) { path.lineTo(q[i], q[i + 1]); i += 3 }
            if (q.size == 3) path.lineTo(q[0] + 0.1f, q[1])
            c.drawPath(path, p)
        }
    }

    private fun sha(s: String) = MessageDigest.getInstance("SHA-1").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }.take(24)
}

/** A page on its way between the note and its place in the library. */
class PageCard(ctx: Context) : View(ctx) {
    private val dp = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val path = Path()
    private val to = RectF()
    val at = RectF()
    var radius = 0f
    /** what the note shows, and the small picture of the library; `mix` = how much of the second */
    var page: Bitmap? = null
    var small: Bitmap? = null
    var mix = 0f

    override fun onDraw(c: Canvas) {
        if (at.width() < 2 || at.height() < 2) return
        p.style = Paint.Style.FILL; p.color = Color.WHITE
        p.setShadowLayer(12 * dp, 0f, 4 * dp, if (Pal.dark) 0x80000000.toInt() else 0x33000000)
        c.drawRoundRect(at, radius, radius, p)
        p.clearShadowLayer()
        path.rewind(); path.addRoundRect(at, radius, radius, Path.Direction.CW)
        c.save(); c.clipPath(path)
        draw(c, page, if (small == null) 1f else 1f - mix); draw(c, small, if (page == null) 1f else mix)
        c.restore()
        p.style = Paint.Style.STROKE; p.strokeWidth = max(1f, 0.8f * dp); p.color = if (Pal.dark) 0x33FFFFFF else 0x1F000000
        c.drawRoundRect(at, radius, radius, p)
    }
    private fun draw(c: Canvas, b: Bitmap?, a: Float) {
        if (b == null || a <= 0f) return
        to.set(at.left, at.top, at.right, at.top + at.width() * b.height / b.width)
        p.style = Paint.Style.FILL; p.alpha = (255 * a).toInt(); c.drawBitmap(b, null, to, p); p.alpha = 255
    }
}

/** The round tick on a tile while documents are being chosen. */
class PickMark(private val art: View, private val small: Boolean) : android.graphics.drawable.Drawable() {
    private val dp = art.resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private var run: Motion.Run? = null
    /** the empty circle is there (choosing) 0..1, the tick is set 0..1 */
    private var show = 0f
    private var tick = 0f

    fun set(on: Boolean, picked: Boolean, now: Boolean) {
        val s1 = if (on) 1f else 0f; val t1 = if (picked) 1f else 0f
        run?.cancel()
        if (now) { show = s1; tick = t1; pose(); return }
        if (show == s1 && tick == t1) return
        val s0 = show; val t0 = tick
        run = Motion.run(if (picked) 220 else 140, ease = if (picked) Motion.SPRING else Ui.EASE) { t -> show = Motion.mix(s0, s1, t); tick = Motion.mix(t0, t1, t); pose() }
    }
    private fun pose() { val s = 1f - 0.07f * tick; art.scaleX = s; art.scaleY = s; invalidateSelf() }

    override fun draw(c: Canvas) {
        if (show <= 0.01f) return
        val f = if (tick > 0.01f) min(1f, tick) else 0f
        if (f > 0f) { p.style = Paint.Style.FILL; p.color = Pal.SEL; p.alpha = (android.graphics.Color.alpha(Pal.SEL) * f).toInt(); val r = 18 * dp; c.drawRoundRect(bounds.left.toFloat(), bounds.top.toFloat(), bounds.right.toFloat(), bounds.bottom.toFloat(), r, r, p) }
        val r = (if (small) 9.5f else 12f) * dp
        val cx: Float; val cy: Float
        if (small) { cx = art.left + 4 * dp; cy = art.top + 6 * dp } else { cx = bounds.left + 20 * dp; cy = bounds.top + 22 * dp }
        val rr = r * show.coerceIn(0f, 1f)
        p.style = Paint.Style.FILL; p.color = Color.WHITE; p.alpha = (235 * min(1f, show)).toInt(); c.drawCircle(cx, cy, rr, p)
        p.style = Paint.Style.STROKE; p.strokeWidth = 1.6f * dp; p.color = 0x66808692; c.drawCircle(cx, cy, rr, p)
        if (tick > 0.01f) {
            p.style = Paint.Style.FILL; p.color = Pal.ACCENT; p.alpha = 255; c.drawCircle(cx, cy, rr * tick, p)
            p.style = Paint.Style.STROKE; p.strokeWidth = 2.1f * dp; p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND; p.color = Color.WHITE
            val k = rr * tick
            path.rewind(); path.moveTo(cx - k * 0.42f, cy + k * 0.02f); path.lineTo(cx - k * 0.1f, cy + k * 0.34f); path.lineTo(cx + k * 0.44f, cy - k * 0.3f); c.drawPath(path, p)
        }
    }
    override fun setAlpha(a: Int) {}
    override fun setColorFilter(f: android.graphics.ColorFilter?) {}
    @Deprecated("Deprecated in Java") override fun getOpacity() = android.graphics.PixelFormat.TRANSLUCENT
}
