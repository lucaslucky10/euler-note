package com.sidetab.notes

import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Canvas
import android.provider.MediaStore
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.util.Matrix
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** "PDF로 내보내기": the open PDF with its handwriting drawn into it, saved to the tablet's Downloads
 *  folder. The PDF's own pages stay as they are (text stays sharp and searchable); each page that was
 *  written on gets its ink laid over it as one see-through picture. Everything happens on the tablet. */
object PdfExport {
    private const val PX_PER_PT = 2.5f
    @Volatile private var busy = false

    fun run(act: MainActivity, d: OpenDoc, view: NoteView) {
        if (busy) { act.toast("이미 PDF를 만드는 중이에요."); return }
        busy = true
        d.saveNow()
        act.toast("PDF를 만드는 중…")
        val name = d.name + "_필기.pdf"
        val pages = (0 until d.pdf.pageCount).filter { d.notes.page(it).isNotEmpty() }
        val sizes = d.pdf.sizes.map { it.copyOf() }
        val src = d.file
        val tmp = File(act.cacheDir, "export.pdf")
        Thread {
            var err: String? = null
            var doc: PDDocument? = null
            try {
                com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(act.applicationContext)
                doc = PDDocument.load(src, MemoryUsageSetting.setupMixed(48L * 1024 * 1024).setTempDir(act.cacheDir))
                if (doc.isEncrypted) throw IllegalStateException("암호가 걸린 PDF는 필기를 넣어 내보낼 수 없어요.")
                for (i in pages) {
                    if (i >= doc.numberOfPages) break
                    val sz = sizes[i]
                    // (a very large page: fewer pixels per point, so the picture stays a size that fits in memory)
                    val k = minOf(PX_PER_PT, Math.sqrt(9_000_000.0 / (sz[0] * sz[1])).toFloat())
                    val bmp = Bitmap.createBitmap((sz[0] * k).toInt().coerceAtLeast(1), (sz[1] * k).toInt().coerceAtLeast(1), Bitmap.Config.ARGB_8888)
                    // the ink is drawn by the page view (its pens, pencil grain and pictures), on the main thread
                    val drawn = CountDownLatch(1)
                    var ok = false
                    act.runOnUiThread {
                        try { if (act.doc === d) { val c = Canvas(bmp); c.scale(k, k); view.drawPageInk(c, i); ok = true } } catch (e: Throwable) { }
                        drawn.countDown()
                    }
                    if (!drawn.await(60, TimeUnit.SECONDS) || !ok) throw IllegalStateException("만드는 동안 문서가 닫혀서 내보내지 못했어요.")
                    val page = doc.getPage(i)
                    val img = LosslessFactory.createFromImage(doc, bmp)
                    bmp.recycle()
                    val crop = page.cropBox
                    val cw = crop.width; val ch = crop.height
                    PDPageContentStream(doc, page, PDPageContentStream.AppendMode.APPEND, true, true).use { cs ->
                        // from the page as it is shown (turned by its /Rotate) to the page's own coordinates
                        when (((page.rotation % 360) + 360) % 360) {
                            90 -> { cs.transform(Matrix(0f, 1f, -1f, 0f, crop.lowerLeftX + cw, crop.lowerLeftY)); cs.drawImage(img, 0f, 0f, ch, cw) }
                            180 -> { cs.transform(Matrix(-1f, 0f, 0f, -1f, crop.lowerLeftX + cw, crop.lowerLeftY + ch)); cs.drawImage(img, 0f, 0f, cw, ch) }
                            270 -> { cs.transform(Matrix(0f, -1f, 1f, 0f, crop.lowerLeftX, crop.lowerLeftY + ch)); cs.drawImage(img, 0f, 0f, ch, cw) }
                            else -> cs.drawImage(img, crop.lowerLeftX, crop.lowerLeftY, cw, ch)
                        }
                    }
                }
                doc.save(tmp)
                doc.close(); doc = null
                val v = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                }
                val uri = act.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw IllegalStateException("다운로드 폴더에 쓰지 못했어요.")
                act.contentResolver.openOutputStream(uri)?.use { out -> tmp.inputStream().use { it.copyTo(out) } } ?: throw IllegalStateException("다운로드 폴더에 쓰지 못했어요.")
            } catch (e: IllegalStateException) { err = e.message
            } catch (e: OutOfMemoryError) { err = "PDF가 너무 커서 내보내지 못했어요."
            } catch (e: Throwable) {
                android.util.Log.w("EulerNote", "export failed", e)
                err = "PDF를 내보내지 못했어요."
            } finally {
                try { doc?.close() } catch (e: Throwable) { }
                tmp.delete()
                busy = false
            }
            act.runOnUiThread { if (!act.isDestroyed) act.toast(err ?: "다운로드 폴더에 저장했어요: $name") }
        }.start()
    }
}
