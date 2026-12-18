package com.sidetab.notes

import android.content.Context
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.tom_roush.pdfbox.cos.COSArray
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSDictionary
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSObject
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDDocumentNameDictionary
import com.tom_roush.pdfbox.pdmodel.PDEmbeddedFilesNameTreeNode
import com.tom_roush.pdfbox.pdmodel.common.filespecification.PDComplexFileSpecification
import com.tom_roush.pdfbox.pdmodel.common.filespecification.PDEmbeddedFile
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.RandomAccessFile

/** "Euler Note packages": PDFs that carry what this app needs as attachments (docs/pdf-package-format.md).
 *
 *  - `eulernote-notes.json` (+ `eulernote-img/<src>`): the handwriting as live strokes. Made by this
 *    app's "PDF로 내보내기" and by the laptop's handwriting tools. Other PDF apps see the ink drawn in;
 *    opened here, the strokes are strokes again (lasso, eraser, colours).
 *  - `eulernote-base.pdf`: the PDF without the drawn-in ink (the laptop's tools). This app's own export
 *    instead marks the content streams it adds (/EulerNoteInk) and takes them out again.
 *  - `eulernote-exam.json`: a problem book with the answer and solution of every problem.
 *
 *  Also: making a PDF that Android's renderer cannot open readable again (repair). */
object PdfPack {
    const val NOTES = "eulernote-notes.json"
    const val BASE = "eulernote-base.pdf"
    const val EXAM = "eulernote-exam.json"
    const val IMG = "eulernote-img/"
    /** marks a content stream (and the form it draws) that this app added to a page: the ink */
    val INK: COSName = COSName.getPDFName("EulerNoteInk")
    private val MARK = "eulernote-".toByteArray(Charsets.ISO_8859_1)

    @Volatile private var inited = false
    fun init(ctx: Context) { if (!inited) { com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(ctx.applicationContext); inited = true } }

    fun mem(cache: File): MemoryUsageSetting = MemoryUsageSetting.setupMixed(48L * 1024 * 1024).setTempDir(cache)

    /** Does the file say "eulernote-" anywhere (an attachment name)? A quick look at the raw bytes, so a
     *  plain PDF costs one read and no parsing. */
    fun quickHas(f: File): Boolean = try {
        RandomAccessFile(f, "r").use { raf ->
            val buf = ByteArray(1 shl 16)
            val keep = MARK.size - 1
            var carry = 0
            var found = false
            while (!found) {
                val n = raf.read(buf, carry, buf.size - carry)
                if (n <= 0) break
                val end = carry + n
                found = indexOf(buf, end, MARK) >= 0
                // the last bytes go to the front, so a mark across two reads is still found
                val k = minOf(keep, end); System.arraycopy(buf, end - k, buf, 0, k); carry = k
            }
            found
        }
    } catch (e: Exception) { false }

    private fun indexOf(a: ByteArray, len: Int, m: ByteArray): Int {
        var i = 0
        outer@ while (i <= len - m.size) {
            for (j in m.indices) if (a[i + j] != m[j]) { i++; continue@outer }
            return i
        }
        return -1
    }

    /** The attachments of a loaded PDF whose names start with "eulernote-": name -> bytes. */
    fun attachments(doc: PDDocument): Map<String, ByteArray> {
        val out = HashMap<String, ByteArray>()
        val tree = doc.documentCatalog.names?.embeddedFiles ?: return out
        fun walk(n: com.tom_roush.pdfbox.pdmodel.common.PDNameTreeNode<PDComplexFileSpecification>, depth: Int) {
            if (depth > 12) return
            n.names?.forEach { (k, spec) ->
                if (k.startsWith("eulernote-")) {
                    val ef = spec.embeddedFileUnicode ?: spec.embeddedFile
                    try { ef?.toByteArray()?.let { out[k] = it } } catch (e: Exception) { }
                }
            }
            n.kids?.forEach { walk(it, depth + 1) }
        }
        walk(tree, 0)
        return out
    }

    /** Puts files into a PDF as attachments (named as given). */
    fun attach(doc: PDDocument, files: Map<String, ByteArray>) {
        if (files.isEmpty()) return
        val names = HashMap<String, PDComplexFileSpecification>()
        for ((name, bytes) in files) {
            // (compressed: a notes file is mostly digits and shrinks to a quarter)
            val ef = if (name.endsWith(".png")) PDEmbeddedFile(doc, ByteArrayInputStream(bytes)) else PDEmbeddedFile(doc, ByteArrayInputStream(bytes), COSName.FLATE_DECODE)
            ef.subtype = if (name.endsWith(".json")) "application/json" else if (name.endsWith(".png")) "image/png" else "application/pdf"
            ef.size = bytes.size
            val spec = PDComplexFileSpecification()
            spec.file = name; spec.fileUnicode = name
            spec.embeddedFile = ef; spec.embeddedFileUnicode = ef
            names[name] = spec
        }
        val catalog = doc.documentCatalog
        val nd = catalog.names ?: PDDocumentNameDictionary(catalog).also { catalog.names = it }
        val tree = PDEmbeddedFilesNameTreeNode()
        // keep attachments the PDF already had (not ours)
        nd.embeddedFiles?.names?.forEach { (k, v) -> if (!k.startsWith("eulernote-")) names[k] = v }
        tree.names = names
        nd.embeddedFiles = tree
    }

    /** Takes out of every page what this app's export added (the marked content streams and the ink
     *  form). Returns true if anything was there. */
    fun stripInk(doc: PDDocument): Boolean {
        var any = false
        for (page in doc.pages) {
            val pd = page.cosObject
            val c = pd.getDictionaryObject(COSName.CONTENTS)
            if (c is COSArray) {
                val keep = COSArray()
                for (i in 0 until c.size()) {
                    val item: COSBase = c.get(i)
                    val s = (if (item is COSObject) item.`object` else item) as? COSStream
                    if (s != null && s.getBoolean(INK, false)) { any = true; continue }
                    keep.add(item)
                }
                if (keep.size() != c.size()) pd.setItem(COSName.CONTENTS, if (keep.size() == 1) keep.get(0) else keep)
            }
            val res = pd.getDictionaryObject(COSName.RESOURCES) as? COSDictionary
            val xo = res?.getDictionaryObject(COSName.XOBJECT) as? COSDictionary
            if (xo != null && xo.containsKey(INK)) { xo.removeItem(INK); any = true }
        }
        return any
    }

    /** Can Android's renderer open this PDF? (pages, or -1) */
    fun pageCount(f: File): Int = try {
        ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY).use { fd -> PdfRenderer(fd).use { it.pageCount } }
    } catch (e: Throwable) { -1 }

    class Unpacked(val notes: Boolean, val exam: Boolean, val ink: Boolean)

    /** A PDF just put in the library (imported, received, pushed): if it is a package, the PDF becomes
     *  its clean version and its handwriting / problem book go beside it. Runs off the main thread.
     *  Null = it was a plain PDF (nothing changed). */
    fun unpack(ctx: Context, store: Store, pdf: File): Unpacked? {
        if (!quickHas(pdf)) return null
        init(ctx)
        var doc: PDDocument? = null
        try {
            doc = PDDocument.load(pdf, mem(ctx.cacheDir))
            if (doc.isEncrypted) return null
            val att = attachments(doc)
            if (att.isEmpty()) return null
            val notesBytes = att[NOTES]
            val base = att[BASE]
            var ink = false
            val tmp = File(pdf.path + ".clean")
            if (base != null && base.size > 8 && String(base, 0, 5, Charsets.ISO_8859_1) == "%PDF-") {
                tmp.writeBytes(base); ink = true
            } else if (notesBytes != null && stripInk(doc)) {
                // the clean pages, without the attachments (they are kept beside the PDF instead)
                doc.documentCatalog.names?.embeddedFiles = null
                doc.save(tmp); ink = true
            }
            doc.close(); doc = null
            if (ink) {
                if (pageCount(tmp) > 0 && (tmp.renameTo(pdf) || (pdf.delete() && tmp.renameTo(pdf)))) {
                    File(File(pdf.parentFile, ".sidetab"), pdf.name + ".txt").delete()
                } else { tmp.delete(); ink = false }
            }
            var notesDone = false
            if (notesBytes != null && (ink || base == null)) {
                val j = JSONObject(String(notesBytes, Charsets.UTF_8))
                val nf = store.notesFile(pdf)
                if (!nf.exists() || !ink) {
                    // a package's strokes join whatever is there already (normally nothing)
                    val mine = store.loadNotes(pdf)
                    mine.merge(Notes.fromJson(j))
                    nf.parentFile?.mkdirs()
                    nf.writeText(mine.toText())
                    store.opsFile(pdf).delete()
                }
                j.optString("tpl").takeIf { it.isNotEmpty() && store.template(pdf).isEmpty() }?.let { store.setTemplate(pdf, it) }
                notesDone = true
            }
            for ((k, v) in att) if (k.startsWith(IMG)) {
                val src = k.removePrefix(IMG)
                if (src.contains('/') || !src.endsWith(".png")) continue
                val f = File(store.imgDir(pdf), src)
                if (!f.exists()) { f.parentFile?.mkdirs(); f.writeBytes(v) }
            }
            var examDone = false
            att[EXAM]?.let { e ->
                val j = JSONObject(String(e, Charsets.UTF_8)).put("size", pdf.length())
                Exam.file(pdf).apply { parentFile?.mkdirs(); writeText(j.toString()) }
                examDone = true
            }
            android.util.Log.i("SideTab", "package ${pdf.name}: notes $notesDone, ink taken out $ink, exam $examDone")
            return Unpacked(notesDone, examDone, ink)
        } catch (e: Throwable) {
            android.util.Log.w("SideTab", "package ${pdf.name}: not read", e)
            return null
        } finally { try { doc?.close() } catch (e: Throwable) { } }
    }

    /** A PDF Android's renderer cannot open (cut short while it was being written, a broken table at
     *  its end): read leniently and written out anew. The broken file is kept in .sidetab. True if the
     *  PDF opens now. */
    fun repair(ctx: Context, pdf: File): Boolean {
        init(ctx)
        val tmp = File(pdf.path + ".fixed")
        var doc: PDDocument? = null
        return try {
            doc = PDDocument.load(pdf, mem(ctx.cacheDir))
            if (doc.isEncrypted || doc.numberOfPages == 0) return false
            doc.save(tmp); doc.close(); doc = null
            if (pageCount(tmp) <= 0) { tmp.delete(); return false }
            val keep = File(File(pdf.parentFile, ".sidetab").apply { mkdirs() }, pdf.name + ".broken")
            keep.delete(); pdf.renameTo(keep)
            val ok = tmp.renameTo(pdf)
            if (!ok) { keep.renameTo(pdf); tmp.delete() }
            android.util.Log.i("SideTab", "repair ${pdf.name}: ${if (ok) "fixed" else "could not swap"}")
            ok
        } catch (e: Throwable) {
            android.util.Log.w("SideTab", "repair ${pdf.name}: failed", e)
            tmp.delete(); false
        } finally { try { doc?.close() } catch (e: Throwable) { } }
    }
}
