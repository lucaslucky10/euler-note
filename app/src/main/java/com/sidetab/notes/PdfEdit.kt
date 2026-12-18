package com.sidetab.notes

import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import java.io.File

/** Pages put into / taken out of a PDF. The result is written to a new file and checked (it opens,
 *  and has the number of pages it should have) before anyone swaps it in; the PDF itself is never
 *  written over here. */
object PdfEdit {
    /** what to do, `at` = a page index of the PDF as it is now */
    sealed class What {
        /** an empty page before page `at` (at = page count: after the last one). `paper` = the page
         *  whose paper it gets (a ruled notebook: the same ruling), or -1 for a white page of `w` x `h`. */
        class Insert(val at: Int, val paper: Int, val w: Float, val h: Float, val tpl: Paper? = null) : What()
        class Delete(val at: Int) : What()
        /** page `at` once more, right after itself */
        class Duplicate(val at: Int) : What()
    }

    class Failed(msg: String) : Exception(msg)

    /** Writes `src` with the change to `out`. Throws Failed (with words for the user) when it cannot be done. */
    fun apply(src: File, out: File, what: What, cacheDir: File) {
        out.delete()
        val mem = MemoryUsageSetting.setupMixed(48L * 1024 * 1024).setTempDir(cacheDir)
        val doc = try { PDDocument.load(src, mem) } catch (e: Throwable) { throw Failed("이 PDF는 쪽을 바꿀 수 없어요 (읽지 못했어요).") }
        val want: Int
        try {
            if (doc.isEncrypted) throw Failed("암호가 걸린 PDF는 쪽을 바꿀 수 없어요.")
            val n = doc.numberOfPages
            when (what) {
                is What.Insert -> {
                    val page = when {
                        // a notebook: its paper drawn anew (a copy of a neighbouring page could carry ink that
                        // was drawn into it, e.g. a "…_필기" copy of a notebook)
                        what.tpl != null -> {
                            val w = what.w.coerceIn(50f, 5000f); val h = what.h.coerceIn(50f, 5000f)
                            PDPage(PDRectangle(w, h)).also { p ->
                                val ops = what.tpl.pdfOps(w, h)
                                if (ops.isNotEmpty()) {
                                    val s = com.tom_roush.pdfbox.pdmodel.common.PDStream(doc)
                                    s.createOutputStream(COSName.FLATE_DECODE).use { it.write(ops.toByteArray(Charsets.ISO_8859_1)) }
                                    p.setContents(s)
                                }
                            }
                        }
                        what.paper in 0 until n -> paperOf(doc.getPage(what.paper))
                        else -> PDPage(PDRectangle(what.w.coerceIn(50f, 5000f), what.h.coerceIn(50f, 5000f)))
                    }
                    if (what.at >= n) doc.pages.add(page) else doc.pages.insertBefore(page, doc.getPage(what.at.coerceAtLeast(0)))
                    want = n + 1
                }
                is What.Duplicate -> {
                    if (what.at !in 0 until n) throw Failed("그 쪽이 없어요.")
                    val o = doc.getPage(what.at)
                    doc.pages.insertAfter(paperOf(o), o)
                    want = n + 1
                }
                is What.Delete -> {
                    if (n <= 1) throw Failed("한 쪽뿐인 문서의 쪽은 지울 수 없어요.")
                    if (what.at !in 0 until n) throw Failed("그 쪽이 없어요.")
                    doc.removePage(what.at)
                    want = n - 1
                }
            }
            doc.save(out)
        } catch (e: Failed) { out.delete(); throw e
        } catch (e: Throwable) {
            out.delete()
            android.util.Log.w("SideTab", "pages: could not write the PDF", e)
            throw Failed(if (e is OutOfMemoryError) "PDF가 너무 커서 쪽을 바꾸지 못했어요." else "쪽을 바꾸지 못했어요 (PDF를 다시 쓰지 못했어요).")
        } finally { try { doc.close() } catch (e: Throwable) { } }
        // the tablet's own PDF reader must be able to show what was written
        val got = try { ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_READ_ONLY).use { fd -> PdfRenderer(fd).use { it.pageCount } } } catch (e: Throwable) { -1 }
        if (got != want) { out.delete(); throw Failed("쪽을 바꾸지 못했어요 (새로 쓴 PDF가 열리지 않아요). 원래 PDF는 그대로예요.") }
    }

    /** A page that shows what `o` shows (the same drawing, not a copy of it: the file hardly grows),
     *  without the things that belong to that one page (links, form fields, comments). */
    private fun paperOf(o: PDPage): PDPage {
        val d = COSDictionary(o.cosObject)
        for (k in listOf("Annots", "B", "StructParents", "Parent", "Tabs", "AA")) d.removeItem(COSName.getPDFName(k))
        // what a page takes from the page tree above it must be written on the copy itself
        d.setItem(COSName.MEDIA_BOX, o.mediaBox)
        d.setItem(COSName.CROP_BOX, o.cropBox)
        d.setInt(COSName.ROTATE, o.rotation)
        o.resources?.let { d.setItem(COSName.RESOURCES, it) }
        return PDPage(d)
    }
}
