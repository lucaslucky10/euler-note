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
class PdfSource(val file: File, private val sizeCache: File? = null) {
    private val fd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
    // (a PDF the renderer cannot read: the file is let go of again before the error goes up)
    private val renderer = try { PdfRenderer(fd) } catch (e: Throwable) { try { fd.close() } catch (x: Exception) { }; throw e }
    val pageCount = renderer.pageCount
    /** page sizes in PDF points */
    val sizes: List<FloatArray>
    // (below the screen's threads: rendering a page must never hold up the pen's frames)
    private val thread = HandlerThread("pdf", android.os.Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false

    init {
        val s = ArrayList<FloatArray>()
        try {
            if (pageCount <= 0) throw IllegalStateException("no pages")
            // the page sizes, kept beside the PDF: asking the renderer for every page of a long PDF took
            // most of a second each time it was opened
            val stamp = "${file.length()} ${file.lastModified()} $pageCount"
            val cached = try {
                sizeCache?.takeIf { it.isFile }?.readLines()?.takeIf { it.firstOrNull() == stamp }?.drop(1)
                    ?.map { l -> l.split(' ').let { p -> floatArrayOf(p[0].toFloat(), p[1].toFloat()) } }?.takeIf { it.size == pageCount }
            } catch (e: Exception) { null }
            if (cached != null) s.addAll(cached)
            else {
                for (i in 0 until pageCount) renderer.openPage(i).use { s.add(floatArrayOf(it.width.toFloat().coerceAtLeast(1f), it.height.toFloat().coerceAtLeast(1f))) }
                val nl = '\n'
                try { sizeCache?.let { c -> c.parentFile?.mkdirs(); c.writeText(stamp + nl + s.joinToString(nl.toString()) { "${it[0]} ${it[1]}" }) } } catch (e: Exception) { }
            }
        } catch (e: Throwable) {
            try { renderer.close() } catch (x: Exception) { }
            try { fd.close() } catch (x: Exception) { }
            thread.quitSafely()
            throw e
        }
        sizes = s
    }

    /** Renders the part `clip` (page points; null = whole page) of page i at `scale` px per point.
     *  `wanted()` is asked again just before the work starts: a request that is out of date by then
     *  (the user scrolled on) is dropped. `gpu`: the picture is handed over already in graphics memory
     *  (a hardware bitmap: only for drawing; it cannot be drawn on or read). Otherwise its first frame
     *  on the screen uploads it, ~20 MB for a sharp page, on the render thread, while the pen writes. */
    fun render(i: Int, scale: Float, clip: RectF?, wanted: () -> Boolean, gpu: Boolean = false, done: (Bitmap) -> Unit) {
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
                val out = if (gpu) (try { bmp.copy(Bitmap.Config.HARDWARE, false) } catch (e: Throwable) { null })?.also { bmp.recycle() } ?: bmp else bmp
                main.post { if (!closed) done(out) else out.recycle() }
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
