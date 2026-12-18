package com.sidetab.notes

import android.content.ContentValues
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.MediaStore
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.blend.BlendMode
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState
import org.json.JSONObject
import java.io.File
import java.util.Locale

/** "PDF로 내보내기", made here on the tablet (no computer needed):
 *  - the PDF's own pages stay as they are (text stays sharp and searchable);
 *  - the handwriting is drawn onto each page as vector lines (sharp at any zoom, small), inside one
 *    form per page, added as marked content streams;
 *  - the handwriting also goes in as live strokes (`eulernote-notes.json`, pictures too), so opening the
 *    exported PDF here again gives back strokes that can be moved and erased (PdfPack.unpack).
 *  The file is written whole first and only then shown in Downloads: a half-written PDF is never left
 *  behind (that is what made exported PDFs fail to open before). */
object PdfExport {
    @Volatile private var busy = false

    /** Export `d` with its handwriting. `done(uri, name)` on the main thread (uri null = failed, name = the error). */
    fun run(act: MainActivity, d: OpenDoc, done: ((Uri?, String) -> Unit)? = null) {
        if (busy) { act.toast("이미 PDF를 만드는 중이에요."); return }
        busy = true
        d.saveNow()
        act.toast("PDF를 만드는 중…")
        val name = d.name + "_필기.pdf"
        val notes = d.notes.snapshot()
        val src = act.store.viewFile(d.file)
        val imgDir = act.store.imgDir(d.file)
        val tpl = d.template
        val tmp = File(act.cacheDir, "export-${System.currentTimeMillis()}.pdf")
        Thread {
            var err: String? = null
            var uri: Uri? = null
            try {
                PdfPack.init(act)
                val nj = notes()
                if (tpl.isNotEmpty()) nj.put("tpl", tpl)
                write(src, Notes.fromJson(nj), nj, imgDir, tmp, act.cacheDir)
                val v = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, name)
                    put(MediaStore.Downloads.MIME_TYPE, "application/pdf")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val cr = act.contentResolver
                val u = cr.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw IllegalStateException("다운로드 폴더에 쓰지 못했어요.")
                try {
                    (cr.openOutputStream(u) ?: throw IllegalStateException("다운로드 폴더에 쓰지 못했어요.")).use { out -> tmp.inputStream().use { it.copyTo(out) } }
                    cr.update(u, ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }, null, null)
                    uri = u
                } catch (e: Throwable) { try { cr.delete(u, null, null) } catch (x: Throwable) { }; throw e }
            } catch (e: IllegalStateException) { err = e.message
            } catch (e: OutOfMemoryError) { err = "PDF가 너무 커서 내보내지 못했어요."
            } catch (e: Throwable) {
                android.util.Log.w("SideTab", "export failed", e)
                err = "PDF를 내보내지 못했어요."
            } finally { tmp.delete(); busy = false }
            act.runOnUiThread {
                if (act.isDestroyed) return@runOnUiThread
                if (done != null) done(uri, err ?: name) else act.toast(err ?: "다운로드 폴더에 저장했어요: $name")
            }
        }.start()
    }

    /** Writes `src` with `notes` drawn in (and packed in) to `out`. Off the main thread. */
    fun write(src: File, notes: Notes, notesJson: JSONObject, imgDir: File, out: File, cache: File) {
        val doc = PDDocument.load(src, PdfPack.mem(cache))
        try {
            if (doc.isEncrypted) throw IllegalStateException("암호가 걸린 PDF는 필기를 넣어 내보낼 수 없어요.")
            PdfPack.stripInk(doc)              // (a PDF exported before and opened as it was: not drawn in twice)
            val pics = HashMap<String, ByteArray>()
            for (i in 0 until doc.numberOfPages) {
                val list = notes.page(i)
                if (list.isEmpty()) continue
                drawPage(doc, doc.getPage(i), list, imgDir, pics)
            }
            val att = HashMap<String, ByteArray>()
            att[PdfPack.NOTES] = notesJson.toString().toByteArray(Charsets.UTF_8)
            for ((k, v) in pics) att[PdfPack.IMG + k] = v
            PdfPack.attach(doc, att)
            doc.save(out)
        } finally { doc.close() }
        if (PdfPack.pageCount(out) <= 0) { out.delete(); throw IllegalStateException("만든 PDF가 열리지 않아서 저장하지 않았어요.") }
    }

    private fun f(v: Float) = String.format(Locale.US, "%.3f", v).trimEnd('0').trimEnd('.').ifEmpty { "0" }

    private fun drawPage(doc: PDDocument, page: PDPage, list: List<Stroke>, imgDir: File, pics: HashMap<String, ByteArray>) {
        val crop = page.cropBox
        val cw = crop.width; val ch = crop.height
        val rot = ((page.rotation % 360) + 360) % 360
        // the page as it is shown (turned by /Rotate): what the strokes' points are measured on
        val sw = if (rot == 90 || rot == 270) ch else cw
        val sh = if (rot == 90 || rot == 270) cw else ch
        val res = PDResources()
        val gs = HashMap<String, COSName>()
        fun gstate(alpha: Int, multiply: Boolean): COSName = gs.getOrPut("$alpha/$multiply") {
            val g = PDExtendedGraphicsState()
            g.strokingAlphaConstant = alpha / 255f; g.nonStrokingAlphaConstant = alpha / 255f
            if (multiply) g.blendMode = BlendMode.MULTIPLY
            res.add(g)
        }
        val b = StringBuilder()
        b.append("1 0 0 -1 0 ").append(f(sh)).append(" cm\n1 J 1 j\n")
        fun rgb(c: Int) = "${f(((c shr 16) and 255) / 255f)} ${f(((c shr 8) and 255) / 255f)} ${f((c and 255) / 255f)}"
        // what lies under the ink first: white patches, pictures
        for (s in list) if (s.tool == "cover") {
            val p = s.pts
            b.append("q 1 1 1 rg ").append(f(minOf(p[0], p[3]))).append(' ').append(f(minOf(p[1], p[4]))).append(' ')
                .append(f(Math.abs(p[3] - p[0]))).append(' ').append(f(Math.abs(p[4] - p[1]))).append(" re f Q\n")
        }
        for (s in list) if (s.tool == "img") {
            val srcName = s.src ?: continue
            val file = File(imgDir, srcName)
            if (srcName.contains('/') || !file.isFile) continue
            val bmp = BitmapFactory.decodeFile(file.path) ?: continue
            val img = try { LosslessFactory.createFromImage(doc, bmp) } finally { bmp.recycle() }
            val nm = res.add(img)
            if (pics.size < 400) pics[srcName] = file.readBytes()
            val p = s.pts
            val x = minOf(p[0], p[3]); val y = minOf(p[1], p[4]); val w = Math.abs(p[3] - p[0]); val h = Math.abs(p[4] - p[1])
            b.append("q ").append(f(w)).append(" 0 0 ").append(f(-h)).append(' ').append(f(x)).append(' ').append(f(y + h)).append(" cm /").append(nm.name).append(" Do Q\n")
        }
        for (s in list) {
            if (!s.isInk || s.pts.size < 3) continue
            val a = (s.color ushr 24) and 255
            b.append("q ")
            when (s.tool) {
                "hl" -> {
                    b.append('/').append(gstate(89 * a / 255, true).name).append(" gs ").append(rgb(s.color)).append(" RG ")
                    b.append(f(s.w)).append(" w ")
                    val p = s.pts
                    b.append(f(p[0])).append(' ').append(f(p[1])).append(" m ")
                    var k = 3
                    while (k < p.size) { b.append(f(p[k])).append(' ').append(f(p[k + 1])).append(" l "); k += 3 }
                    if (p.size == 3) b.append(f(p[0] + 0.01f)).append(' ').append(f(p[1])).append(" l ")
                    b.append("S Q\n")
                    continue
                }
                "pencil" -> b.append('/').append(gstate(215 * a / 255, false).name).append(" gs ")
                else -> if (a < 255) b.append('/').append(gstate(a, false).name).append(" gs ")
            }
            b.append(rgb(s.color)).append(" RG ")
            if (s.dash) {
                b.append('[').append(f(s.w * 2.6f)).append(' ').append(f(s.w * 2.8f)).append("] 0 d ").append(f(s.w)).append(" w ")
                val p = s.pts
                b.append(f(p[0])).append(' ').append(f(p[1])).append(" m ")
                var k = 3
                while (k < p.size) { b.append(f(p[k])).append(' ').append(f(p[k + 1])).append(" l "); k += 3 }
                b.append("S Q\n")
                continue
            }
            for (r in s.runs()) {
                val w = if (s.tool == "pencil") r.w * 0.95f else r.w
                b.append(f(w)).append(" w ")
                val seg = r.segs
                var k = 0; var lx = Float.NaN; var ly = Float.NaN
                while (k + 3 < seg.size) {
                    if (seg[k] != lx || seg[k + 1] != ly) b.append(f(seg[k])).append(' ').append(f(seg[k + 1])).append(" m ")
                    b.append(f(seg[k + 2])).append(' ').append(f(seg[k + 3])).append(" l ")
                    lx = seg[k + 2]; ly = seg[k + 3]; k += 4
                }
                b.append("S\n")
            }
            b.append("Q\n")
        }
        // the ink as one form (its own resources), drawn on the page by two marked streams around the
        // page's own content: "q" before it (so nothing the page leaves set changes the ink) and the ink after
        val form = PDFormXObject(doc)
        form.bBox = PDRectangle(0f, 0f, sw, sh)
        form.resources = res
        form.cosObject.setBoolean(PdfPack.INK, true)
        form.contentStream.createOutputStream(COSName.FLATE_DECODE).use { it.write(b.toString().toByteArray(Charsets.ISO_8859_1)) }
        // the page's own resources (copies: pages may share one dictionary, or inherit it from the page
        // tree -- writing the form into a shared one would put this page's ink on the others)
        val pd0 = page.cosObject
        val had = (pd0.getDictionaryObject(COSName.RESOURCES) as? COSDictionary) ?: page.resources?.cosObject
        val own = if (had != null) COSDictionary(had) else COSDictionary()
        val xo = (own.getDictionaryObject(COSName.XOBJECT) as? COSDictionary)?.let { COSDictionary(it) } ?: COSDictionary()
        xo.setItem(PdfPack.INK, form.cosObject)
        own.setItem(COSName.XOBJECT, xo)
        pd0.setItem(COSName.RESOURCES, own)
        val m = when (rot) {
            90 -> "0 1 -1 0 ${f(crop.lowerLeftX + cw)} ${f(crop.lowerLeftY)}"
            180 -> "-1 0 0 -1 ${f(crop.lowerLeftX + cw)} ${f(crop.lowerLeftY + ch)}"
            270 -> "0 -1 1 0 ${f(crop.lowerLeftX)} ${f(crop.lowerLeftY + ch)}"
            else -> "1 0 0 1 ${f(crop.lowerLeftX)} ${f(crop.lowerLeftY)}"
        }
        fun marked(text: String): COSStream {
            val s = doc.document.createCOSStream()
            s.setBoolean(PdfPack.INK, true)
            s.createOutputStream().use { it.write(text.toByteArray(Charsets.ISO_8859_1)) }
            return s
        }
        val before = marked("q\n")
        val after = marked("Q\nq $m cm /${PdfPack.INK.name} Do Q\n")
        val pd = page.cosObject
        val arr = COSArray()
        arr.add(before)
        when (val c = pd.getDictionaryObject(COSName.CONTENTS)) {
            is COSArray -> for (i in 0 until c.size()) arr.add(c.get(i))
            is COSStream -> arr.add(c)
            else -> {}
        }
        arr.add(after)
        pd.setItem(COSName.CONTENTS, arr)
    }
}
