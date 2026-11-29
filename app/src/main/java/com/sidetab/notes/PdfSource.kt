package com.sidetab.notes

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.pdf.PdfRenderer
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.ParcelFileDescriptor
import java.io.File

/** A PDF's pages as pictures. Android's renderer handles one page at a time, so all drawing runs
 *  on one worker thread; results come back on the main thread. */
class PdfSource(val file: File) {
    private val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    private val renderer = PdfRenderer(fd)
    val pageCount = renderer.pageCount
    /** page sizes in PDF points */
    val sizes: List<FloatArray>
    private val thread = HandlerThread("pdf").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false

    init {
        val s = ArrayList<FloatArray>()
        for (i in 0 until pageCount) renderer.openPage(i).use { s.add(floatArrayOf(it.width.toFloat(), it.height.toFloat())) }
        sizes = s
    }

    /** Renders the part `clip` (page points; null = whole page) of page i at `scale` px per point.
     *  `wanted()` is asked again just before the work starts: a request that is out of date by then
     *  (the user scrolled on) is dropped. */
    fun render(i: Int, scale: Float, clip: RectF?, wanted: () -> Boolean, done: (Bitmap) -> Unit) {
        worker.post {
            if (closed || !wanted()) return@post
            try {
                val sz = sizes[i]
                val c = clip ?: RectF(0f, 0f, sz[0], sz[1])
                val w = (c.width() * scale).toInt().coerceAtLeast(1)
                val h = (c.height() * scale).toInt().coerceAtLeast(1)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                bmp.eraseColor(Color.WHITE)
                val m = Matrix()
                m.setScale(scale, scale)
                m.postTranslate(-c.left * scale, -c.top * scale)
                renderer.openPage(i).use { it.render(bmp, null, m, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY) }
                main.post { if (!closed) done(bmp) else bmp.recycle() }
            } catch (e: Throwable) { /* out of memory or a damaged page: the page stays white */ }
        }
    }

    fun cancelPending() { worker.removeCallbacksAndMessages(null) }

    /** Where `query` is written in this PDF: (page, rectangle in page points), in reading order. */
    fun search(query: String, done: (List<Pair<Int, RectF>>) -> Unit) {
        worker.post {
            val out = ArrayList<Pair<Int, RectF>>()
            if (android.os.Build.VERSION.SDK_INT >= 35 && !closed) {
                for (i in 0 until pageCount) {
                    if (closed || out.size > 2000) break
                    try { renderer.openPage(i).use { p -> for (m in p.searchText(query)) m.bounds.firstOrNull()?.let { r -> out.add(i to RectF(r)) } } } catch (e: Throwable) { }
                }
            }
            main.post { if (!closed) done(out) }
        }
    }

    fun close() {
        closed = true
        worker.removeCallbacksAndMessages(null)
        worker.post {
            try { renderer.close() } catch (e: Exception) { }
            try { fd.close() } catch (e: Exception) { }
            thread.quitSafely()
        }
    }
}
