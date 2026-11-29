package com.sidetab.notes

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.provider.OpenableColumns
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Where everything lives on the tablet:
 *    library/<folder>/<name>.pdf                the PDFs (folders mirror the computers' names: 노트, 내 파일, 태블릿 ...)
 *    library/<folder>/.sidetab/<name>.pdf.json  the notes of that PDF
 *    library/<folder>/.sidetab/<name>.pdf.ops   edits since the notes file was last written (so a
 *                                               crash or an empty battery loses nothing)
 *  "rel" = the path below library/ with forward slashes; the computers know a PDF by the same name. */
class Store(val ctx: Context) {
    val root: File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "library").apply { mkdirs() }
    private val io = HandlerThread("store").apply { start() }
    val ioHandler = Handler(io.looper)

    /** hwp: a HWP / HWPX document (read only). view: the PDF that is drawn (for a HWP, the one a computer made of it). */
    class Item(val rel: String, val file: File, val modified: Long, val size: Long, val hasNotes: Boolean, val hwp: Boolean = false, val view: File = file)

    fun isHwp(f: File) = isHwpName(f.name)
    fun viewFile(f: File): File = if (isHwp(f)) File(File(f.parentFile, ".sidetab"), f.name + ".view.pdf") else f

    fun file(rel: String) = File(root, rel)
    fun rel(f: File): String = f.relativeTo(root).path.replace(File.separatorChar, '/')
    fun notesFile(pdf: File) = File(File(pdf.parentFile, ".sidetab"), pdf.name + ".json")
    fun opsFile(pdf: File) = File(File(pdf.parentFile, ".sidetab"), pdf.name + ".ops")
    fun imgDir(pdf: File) = File(File(pdf.parentFile, ".sidetab"), "img")

    fun list(): List<Item> {
        val out = ArrayList<Item>()
        root.walkTopDown().onEnter { it.name != ".sidetab" }.forEach { f ->
            if (f.isFile && f.name.lowercase(Locale.ROOT).endsWith(".pdf")) {
                val n = notesFile(f)
                out.add(Item(rel(f), f, maxOf(f.lastModified(), n.lastModified()), f.length(), n.exists() || opsFile(f).exists()))
            } else if (f.isFile && isHwp(f)) out.add(Item(rel(f), f, f.lastModified(), f.length(), false, true, viewFile(f)))
        }
        return out.sortedByDescending { it.modified }
    }

    fun loadNotes(pdf: File): Notes {
        var notes = Notes()
        val nf = notesFile(pdf)
        for (f in listOf(nf, File(nf.path + ".bak"))) {
            if (!f.exists()) continue
            try { notes = Notes.fromJson(JSONObject(f.readText())); break } catch (e: Exception) { /* damaged: try the backup */ }
        }
        val of = opsFile(pdf)
        if (of.exists()) {
            try {
                of.forEachLine { line ->
                    if (line.isNotBlank()) try { Op.fromJson(JSONObject(line))?.let { notes.apply(it, stamp = false) } } catch (e: Exception) { /* a half-written last line */ }
                }
            } catch (e: Exception) { /* unreadable journal: the notes file stands */ }
        }
        return notes
    }

    /** Called for every edit, at once: one line appended to the journal. */
    fun journal(pdf: File, op: Op) {
        val line = op.toJson().toString() + "\n"
        ioHandler.post {
            try {
                val f = opsFile(pdf); f.parentFile?.mkdirs()
                FileOutputStream(f, true).use { it.write(line.toByteArray()); it.fd.sync() }
            } catch (e: Exception) { /* storage full: the edit is still in memory and saved with the next full write */ }
        }
    }

    /** The whole notes file, written safely (new file first, then swapped in); the journal starts over. */
    fun saveNotes(pdf: File, make: () -> String) {
        ioHandler.post {
            try {
                val json = make()
                val f = notesFile(pdf); f.parentFile?.mkdirs()
                val tmp = File(f.path + ".tmp")
                FileOutputStream(tmp).use { it.write(json.toByteArray()); it.fd.sync() }
                if (f.exists()) { val bak = File(f.path + ".bak"); bak.delete(); f.renameTo(bak) }
                if (tmp.renameTo(f)) opsFile(pdf).delete()
            } catch (e: Exception) { /* keep the journal */ }
        }
    }

    fun uniqueFile(folder: String, name: String): File {
        val dir = File(root, folder).apply { mkdirs() }
        val clean = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "문서.pdf" }
        val ext = if (isHwpName(clean)) "." + clean.substringAfterLast('.').lowercase(Locale.ROOT) else ".pdf"
        val base = title(clean)
        var f = File(dir, "$base$ext"); var k = 2
        while (f.exists()) { f = File(dir, "$base ($k)$ext"); k++ }
        return f
    }

    /** A PDF handed over by another app (Downloads, "open with", share): copied into the library. */
    fun importUri(uri: Uri): File? {
        var name = "문서.pdf"
        try {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { name = it }
            }
        } catch (e: Exception) { uri.lastPathSegment?.let { name = it.substringAfterLast('/') } }
        return try {
            val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
            // only PDFs, told by their first bytes
            val pdf = bytes.size > 5 && String(bytes, 0, 5, Charsets.ISO_8859_1) == "%PDF-"
            val lower = name.lowercase(Locale.ROOT)
            if (pdf) { if (!lower.endsWith(".pdf")) name = title(name) + ".pdf" }
            else return null
            // the same file imported before (same name, same size): open that one instead of a copy
            val dir = File(root, TABLET).apply { mkdirs() }
            val same = File(dir, name)
            if (same.exists() && same.length() == bytes.size.toLong()) return same
            val f = uniqueFile(TABLET, name)
            f.writeBytes(bytes); f
        } catch (e: Exception) { null }
    }

    /** A new notebook; tpl = its paper ("lined:22.68", "grid:14.17", "dot:…", "cornell:…", "blank"; see Paper). */
    fun newNote(tpl: String, pages: Int = 3): File {
        val f = uniqueFile(NOTES, SimpleDateFormat("'노트' yyyy-MM-dd HHmm", Locale.KOREA).format(Date()) + ".pdf")
        writePaper(f, tpl, pages)
        setTemplate(f, tpl)
        return f
    }

    private fun sidecars(pdf: File): List<File> { val d = File(pdf.parentFile, ".sidetab"); return listOf(File(d, pdf.name + ".json"), File(d, pdf.name + ".json.bak"), File(d, pdf.name + ".ops"), File(d, pdf.name + ".tpl"), File(d, pdf.name + ".txt"), originalFile(pdf)) }

    /** The PDF as it was before its pages were first changed here (kept once, never written again). */
    fun originalFile(pdf: File) = File(File(pdf.parentFile, ".sidetab"), pdf.name + ".orig")

    /** Keeps the PDF as it is now, if no earlier state of it is kept yet. False = it could not be kept. */
    fun keepOriginal(pdf: File): Boolean {
        val orig = originalFile(pdf)
        if (orig.exists()) return true
        return try { orig.parentFile?.mkdirs(); val tmp = File(orig.path + ".part"); pdf.copyTo(tmp, overwrite = true); tmp.renameTo(orig) } catch (e: Exception) { false }
    }

    /** Puts a PDF with changed pages (`made`, see PdfEdit) in the place of `pdf` (keepOriginal comes
     *  first). What was worked out page by page for the old PDF
     *  (its text for searching, translations, where the exam problems are) is thrown away. */
    fun swapPdf(pdf: File, made: File): Boolean {
        val side = File(pdf.parentFile, ".sidetab").apply { mkdirs() }
        if (!made.renameTo(pdf)) return false
        File(side, pdf.name + ".txt").delete()
        File(side, pdf.name + ".exam.json").delete()
        File(side, pdf.name + ".tr").deleteRecursively()
        return true
    }

    /** A copy of a document in the notebooks' folder, with its handwriting (`notesJson`), paper and
     *  pasted pictures: for changing the pages of a PDF that belongs to a computer's own folder. */
    fun copyToNotes(pdf: File, notesJson: String?, pictures: Collection<String>): File? {
        val out = uniqueFile(NOTES, title(pdf.name) + ".pdf")
        return try {
            pdf.copyTo(out, overwrite = true)
            if (notesJson != null) notesFile(out).apply { parentFile?.mkdirs(); writeText(notesJson) }
            template(pdf).let { if (it.isNotEmpty()) setTemplate(out, it) }
            val from = imgDir(pdf); val to = imgDir(out)
            if (from.canonicalPath != to.canonicalPath) for (src in pictures) { val f = File(from, src); val t = File(to, src); if (f.isFile && !t.exists()) { to.mkdirs(); f.copyTo(t) } }
            out
        } catch (e: Exception) { out.delete(); null }
    }

    /** Removes a PDF with its handwriting from the tablet. (Pictures pasted into it stay in the
     *  folder's picture store: another note may use the same picture.) */
    fun delete(rel: String): Boolean {
        val f = file(rel)
        for (s in sidecars(f)) s.delete()
        if (isHwp(f)) viewFile(f).delete()
        return f.delete() || !f.exists()
    }

    /** Gives a PDF another name (same folder); returns the new rel, or null when that cannot be. */
    fun rename(rel: String, newName: String): String? {
        val f = file(rel)
        val clean = title(newName.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")).trim()
        if (clean.isEmpty() || !f.isFile) return null
        val nf = File(f.parentFile, clean + if (isHwp(f)) "." + f.extension else ".pdf")
        if (nf.exists()) return null
        val olds = sidecars(f) + viewFile(f).let { if (isHwp(f)) listOf(it) else emptyList() }
        val news = sidecars(nf) + viewFile(nf).let { if (isHwp(nf)) listOf(it) else emptyList() }
        if (!f.renameTo(nf)) return null
        for (i in olds.indices) if (olds[i].exists()) olds[i].renameTo(news[i])
        return rel(nf)
    }

    fun setTemplate(pdf: File, tpl: String) { File(File(pdf.parentFile, ".sidetab"), pdf.name + ".tpl").apply { parentFile?.mkdirs(); writeText(tpl) } }

    /** One more page at the end of a notebook (the paper is drawn again with one page more; the
     *  handwriting is kept separately, so nothing moves). */
    fun addPage(pdf: File, pagesNow: Int): Boolean {
        val tpl = template(pdf)
        if (tpl.isEmpty()) return false
        val tmp = File(pdf.path + ".new")
        writePaper(tmp, tpl, pagesNow + 1)
        return tmp.renameTo(pdf) || (pdf.delete() && tmp.renameTo(pdf))
    }

    private fun writePaper(f: File, tpl: String, pages: Int) {
        val doc = PdfDocument()
        val paper = Paper.parse(tpl)
        for (i in 0 until pages) {
            val page = doc.startPage(PdfDocument.PageInfo.Builder(595, 842, i + 1).create())
            val c: Canvas = page.canvas
            c.drawColor(Color.WHITE)
            paper?.draw(c, 595f, 842f)
            doc.finishPage(page)
        }
        FileOutputStream(f).use { doc.writeTo(it) }
        doc.close()
    }

    fun template(pdf: File): String = try { File(File(pdf.parentFile, ".sidetab"), pdf.name + ".tpl").readText().trim() } catch (e: Exception) { "" }

    companion object {
        fun isHwpName(name: String) = name.lowercase(Locale.ROOT).let { it.endsWith(".hwp") || it.endsWith(".hwpx") }
        /** a document's name as shown: without folder and without .pdf / .hwp / .hwpx */
        fun title(relOrName: String): String = relOrName.substringAfterLast('/').replace(Regex("\\.(pdf|hwpx|hwp)$", RegexOption.IGNORE_CASE), "")
        const val NOTES = "노트"
        const val TABLET = "노트"       // PDFs opened on the tablet live with the notebooks (the computers' "노트" folder)
    }
}
