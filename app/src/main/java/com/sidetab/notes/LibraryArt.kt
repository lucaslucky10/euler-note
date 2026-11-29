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
        val fy = y0 + tabH + h * 0.085f
        p.color = Pal.mix(front, Color.WHITE, 0.3f)
        c.drawRoundRect(x0, fy, x0 + w, y1, r, r, p)
        // (the lighter one shows as a thin edge along the top, like paper catching light)
        p.color = front
        c.drawRoundRect(x0, fy + max(1.3f * dp, h * 0.018f), x0 + w, y1, r, r, p)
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

    override fun onDraw(c: Canvas) {
        val b = bitmap
        val a = if (b != null) b.width.toFloat() / b.height else aspect
        var w = width * fill; var h = w / a
        val maxH = height - 10 * dp
        if (h > maxH) { h = maxH; w = h * a }
        val x0 = (width - w) / 2; val y1 = height - 5 * dp
        box.set(x0, y1 - h, x0 + w, y1)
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
    private val pool = Executors.newFixedThreadPool(2)
    private val main = Handler(Looper.getMainLooper())
    private const val W = 300

    private fun key(it: Store.Item) = it.rel + "@" + it.modified + "@" + it.size + (if (it.hwp) "@" + it.view.length() else "")
    fun cached(it: Store.Item): Bitmap? = mem.get(key(it))

    fun load(ctx: Context, store: Store, it: Store.Item, done: (Bitmap?) -> Unit) {
        val k = key(it)
        mem.get(k)?.let { b -> done(b); return }
        pool.execute {
            val dir = File(ctx.cacheDir, "thumbs").apply { mkdirs() }
            val f = File(dir, sha(k) + ".jpg")
            var bmp: Bitmap? = null
            if (f.exists()) bmp = try { BitmapFactory.decodeFile(f.path) } catch (e: Throwable) { null }
            if (bmp == null) {
                bmp = try { render(store, it) } catch (e: Throwable) { null }
                if (bmp != null) try { f.outputStream().use { o -> bmp.compress(Bitmap.CompressFormat.JPEG, 88, o) } } catch (e: Exception) { }
            }
            if (bmp != null) mem.put(k, bmp)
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
