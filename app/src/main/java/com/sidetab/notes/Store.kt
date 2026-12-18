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
 *    library/<folder>/<name>.pdf                the PDFs (folders mirror the computers' names: 노트, 다운로드, 태블릿 ...)
 *    library/<folder>/.sidetab/<name>.pdf.json  the notes of that PDF
 *    library/<folder>/.sidetab/<name>.pdf.ops   edits since the notes file was last written (so a
 *                                               crash or an empty battery loses nothing)
 *  "rel" = the path below library/ with forward slashes; the computers know a PDF by the same name. */
class Store(val ctx: Context) {
    val root: File = File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "library").apply { mkdirs() }
    private val io = HandlerThread("store", android.os.Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
    val ioHandler = Handler(io.looper)
    /** The window is going away: the thread ends once what is queued (the last save) is done. */
    fun close() { io.quitSafely() }

    /** hwp: a HWP / HWPX document (its text stays as it is; it can be written on). view: the PDF that is drawn (for a HWP, the one a computer made of it). */
    class Item(val rel: String, val file: File, val modified: Long, val size: Long, val hasNotes: Boolean, val hwp: Boolean = false, val view: File = file, val viewSize: Long = 0L, val exam: Boolean = false)

    fun isHwp(f: File) = isHwpName(f.name)
    fun viewFile(f: File): File = if (isHwp(f)) File(File(f.parentFile, ".sidetab"), f.name + ".view.pdf") else f

    fun file(rel: String) = File(root, rel)
    fun rel(f: File): String = f.relativeTo(root).path.replace(File.separatorChar, '/')
    fun notesFile(pdf: File) = File(File(pdf.parentFile, ".sidetab"), pdf.name + ".json")
    fun opsFile(pdf: File) = File(File(pdf.parentFile, ".sidetab"), pdf.name + ".ops")
    fun imgDir(pdf: File) = File(File(pdf.parentFile, ".sidetab"), "img")

    /** Every document. Asking about one file takes half a millisecond here (shared storage), so each is
     *  asked about once, and what lies in ".sidetab" is known from the list of its names. */
    fun list(): List<Item> {
        val out = ArrayList<Item>()
        fun stat(f: File): android.system.StructStat? = try { android.system.Os.stat(f.path) } catch (e: Exception) { null }
        fun ms(s: android.system.StructStat) = s.st_mtim.tv_sec * 1000L + s.st_mtim.tv_nsec / 1000000L
        fun walk(dir: File) {
            val names = dir.list() ?: return
            val side = File(dir, ".sidetab")
            val has = if (".sidetab" in names) side.list()?.toHashSet() ?: hashSetOf() else hashSetOf()
            for (n in names) {
                if (n == ".sidetab" || n == TRASH) continue
                val f = File(dir, n); val hwp = isHwpName(n)
                if (!hwp && !n.lowercase(Locale.ROOT).endsWith(".pdf")) { if (stat(f)?.let { android.system.OsConstants.S_ISDIR(it.st_mode) } == true) walk(f); continue }
                val s = stat(f) ?: continue
                if (!android.system.OsConstants.S_ISREG(s.st_mode)) { walk(f); continue }
                val ink = if ("$n.json" in has) stat(File(side, "$n.json")) else null
                val view = viewFile(f)
                out.add(Item(rel(f), f, maxOf(ms(s), if (ink != null) ms(ink) else 0L), s.st_size, ink != null || "$n.ops" in has, hwp, view,
                    if (hwp && view.name in has) stat(view)?.st_size ?: 0L else 0L, !hwp && "$n.exam.json" in has && Exam.version(f) > 0))
            }
        }
        walk(root)
        return out.sortedByDescending { it.modified }
    }

    fun loadNotes(pdf: File): Notes {
        var notes = Notes()
        val nf = notesFile(pdf)
        for (f in listOf(nf, File(nf.path + ".bak"))) {
            if (!f.exists()) continue
            try {
                val text = f.readText().toCharArray()
                notes = try { FastNotesReader(text).read() } catch (e: Exception) { NotesCodec.read(java.io.CharArrayReader(text)) }
                break
            } catch (e: Exception) { /* damaged: try the backup */ }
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
        ioHandler.post {
            try {
                val line = NotesCodec.op(op) + "\n"          // (made here, off the main thread: an edit can hold thousands of strokes)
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
            // what it is, by its first bytes: a PDF, a HWP (an OLE file) or a HWPX (a zip named so)
            val pdf = bytes.size > 5 && String(bytes, 0, 5, Charsets.ISO_8859_1) == "%PDF-"
            val ole = bytes.size > 8 && bytes[0] == 0xD0.toByte() && bytes[1] == 0xCF.toByte() && bytes[2] == 0x11.toByte() && bytes[3] == 0xE0.toByte()
            val zip = bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
            val lower = name.lowercase(Locale.ROOT)
            if (pdf) { if (!lower.endsWith(".pdf")) name = title(name) + ".pdf" }
            else if (lower.endsWith(".hwpx") && zip) { }
            else if (ole && (lower.endsWith(".hwp") || '.' !in name || lower.endsWith(".bin"))) { if (!lower.endsWith(".hwp")) name = name.substringBeforeLast('.') + ".hwp" }
            else if (lower.endsWith(".hwp") && bytes.size > 17 && String(bytes, 0, 17, Charsets.ISO_8859_1) == "HWP Document File") { }
            else return null
            // the same file imported before (same name, same size): open that one instead of a copy
            val dir = File(root, TABLET).apply { mkdirs() }
            val same = File(dir, name)
            if (same.exists() && (same.length() == bytes.size.toLong() || pkgMarkSize(same) == bytes.size.toLong())) return same
            val f = uniqueFile(TABLET, name)
            // written whole under another name first: a half-copied PDF never sits in the library
            val tmp = File(f.path + ".part")
            FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
            if (!tmp.renameTo(f)) { tmp.delete(); return null }
            if (pdf) checkPackage(f)
            f
        } catch (e: Exception) { null }
    }

    /** The size a PDF had when it was looked at for an Euler Note package (it may have become its clean
     *  version since: smaller). -1 = never looked at. */
    private fun pkgMarkFile(pdf: File) = File(File(pdf.parentFile, ".sidetab"), pdf.name + ".pkg")
    private fun pkgMarkSize(pdf: File): Long = try { pkgMarkFile(pdf).readText().trim().substringBefore(' ').toLong() } catch (e: Exception) { -1L }

    /** A PDF that came into the library by any way (imported, from the laptop, pushed by a tool): if it is
     *  an Euler Note package, its strokes / problem book are unpacked (PdfPack). Looked at once per
     *  version of the file. Not on the main thread. */
    fun checkPackage(pdf: File): PdfPack.Unpacked? {
        if (!pdf.isFile || isHwp(pdf)) return null
        val len = pdf.length()
        val mark = pkgMarkFile(pdf)
        try { if (mark.isFile && mark.readText().trim().split(' ').any { it == len.toString() }) return null } catch (e: Exception) { }
        val r = PdfPack.unpack(ctx, this, pdf)
        try { mark.parentFile?.mkdirs(); mark.writeText("$len ${pdf.length()}") } catch (e: Exception) { }
        return r
    }

    /** A new notebook; tpl = its paper ("lined:22.68", "grid:14.17", "dot:…", "cornell:…", "blank"; see Paper). */
    fun newNote(tpl: String, pages: Int = 3): File {
        val f = uniqueFile(NOTES, SimpleDateFormat("'노트' yyyy-MM-dd HHmm", Locale.KOREA).format(Date()) + ".pdf")
        writePaper(f, tpl, pages)
        setTemplate(f, tpl)
        return f
    }

    private fun sidecars(pdf: File): List<File> { val d = File(pdf.parentFile, ".sidetab"); return listOf(File(d, pdf.name + ".json"), File(d, pdf.name + ".json.bak"), File(d, pdf.name + ".ops"), File(d, pdf.name + ".tpl"), File(d, pdf.name + ".txt"), originalFile(pdf),
        File(d, pdf.name + ".exam.json"), File(d, pdf.name + ".exam.marks.json"), File(d, pdf.name + ".pkg"), File(d, pdf.name + ".broken"), File(d, pdf.name + ".bm.json"), File(d, pdf.name + ".sizes"), File(d, pdf.name + ".outline.json")) }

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
     *  (its text for searching, where the exam problems are) is thrown away. */
    fun swapPdf(pdf: File, made: File): Boolean {
        val side = File(pdf.parentFile, ".sidetab").apply { mkdirs() }
        if (!made.renameTo(pdf)) return false
        File(side, pdf.name + ".txt").delete()
        File(side, pdf.name + ".exam.json").delete()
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

    /** Takes a PDF with its handwriting out of the library: into the trash (library/.trash), where it
     *  stays 30 days and can be put back (휴지통). (Pictures pasted into it stay in the folder's picture
     *  store: another note may use the same picture.) */
    fun delete(rel: String, marks: org.json.JSONObject? = null, pages: Long = 0L): Boolean {
        val f = file(rel)
        if (!f.exists()) return true
        return try {
            val dir = File(File(root, TRASH), "${System.currentTimeMillis()}_${f.name.take(60)}").apply { mkdirs() }
            val side = File(dir, ".sidetab").apply { mkdirs() }
            File(dir, ORIGIN).writeText(rel)
            if (pages > 0) File(dir, PAGES).writeText(pages.toString())
            if (marks != null) File(dir, MARKS).writeText(marks.toString())
            if (!moveFile(f, File(dir, f.name))) { dir.deleteRecursively(); return false }
            for (s in sidecars(f) + listOfNotNull(if (isHwp(f)) viewFile(f) else null)) if (s.exists()) moveFile(s, File(side, s.name))
            true
        } catch (e: Exception) { false }
    }

    private fun moveFile(from: File, to: File): Boolean = from.renameTo(to) || (try { from.copyRecursively(to, overwrite = true) && from.deleteRecursively() } catch (e: Exception) { false })

    /** Once a day: every notes file (and paper, problem-book marks, folder tags) into one zip in
     *  files/backup, the last 7 days kept. The PDFs themselves are not copied (they do not change
     *  by writing on them); the handwriting is what cannot be made again. Runs on its own low-priority
     *  thread. */
    fun dailyBackup() {
        val dir = File(root.parentFile, "backup").apply { mkdirs() }
        val day = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date())
        val out = File(dir, "notes-$day.zip")
        if (out.exists()) return
        Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            val tmp = File(out.path + ".part")
            try {
                java.util.zip.ZipOutputStream(java.io.BufferedOutputStream(FileOutputStream(tmp))).use { z ->
                    root.walkTopDown().onEnter { it.name != TRASH }.forEach { f ->
                        val n = f.name
                        if (!f.isFile || f.parentFile?.name != ".sidetab") return@forEach
                        if (!(n.endsWith(".pdf.json") || n.endsWith(".hwp.json") || n.endsWith(".hwpx.json") || n.endsWith(".ops") || n.endsWith(".tpl") || n.endsWith(".exam.json"))) return@forEach
                        z.putNextEntry(java.util.zip.ZipEntry("library/" + rel(f)))
                        f.inputStream().use { it.copyTo(z) }
                        z.closeEntry()
                    }
                    for (f in ctx.filesDir.listFiles() ?: emptyArray()) if (f.isFile && f.name.endsWith(".json")) {
                        z.putNextEntry(java.util.zip.ZipEntry(f.name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry()
                    }
                }
                if (tmp.renameTo(out)) {
                    val all = dir.listFiles { f -> f.name.startsWith("notes-") && f.name.endsWith(".zip") }?.sortedByDescending { it.name } ?: emptyList()
                    all.drop(7).forEach { it.delete() }
                    android.util.Log.i("SideTab", "backup: ${out.name} ${out.length() / 1024} KB")
                }
            } catch (e: Exception) { tmp.delete(); android.util.Log.w("SideTab", "backup failed", e) }
        }.start()
    }

    class Trashed(val dir: File, val rel: String, val at: Long)

    /** What is in the trash, newest first. Things older than 30 days are thrown away for good here. */
    fun trashed(): List<Trashed> {
        val t = File(root, TRASH)
        val out = ArrayList<Trashed>()
        val old = System.currentTimeMillis() - 30L * 86400000
        for (d in t.listFiles() ?: emptyArray()) {
            if (!d.isDirectory) continue
            val at = d.name.substringBefore('_').toLongOrNull() ?: 0L
            if (at < old) { d.deleteRecursively(); continue }
            val rel = try { File(d, ORIGIN).readText().trim() } catch (e: Exception) { continue }
            out.add(Trashed(d, rel, at))
        }
        return out.sortedByDescending { it.at }
    }

    /** The file counts as changed now. (setLastModified does nothing in this folder and says so to nobody:
     *  then one byte is written over with itself.) */
    private fun touch(f: File) {
        val now = System.currentTimeMillis()
        f.setLastModified(now)
        if (f.lastModified() < now - 1500 && f.length() > 0) try {
            java.io.RandomAccessFile(f, "rw").use { val b = it.read(); it.seek(0); it.write(b) }
        } catch (e: Exception) { }
        if (f.lastModified() < now - 1500) android.util.Log.w("SideTab", "restore: the time of ${f.name} stayed ${f.lastModified()}")
    }

    /** Puts a trashed document back where it was (another name if that is taken now). Its new rel, or null. */
    fun restore(t: Trashed): String? {
        // which state of its pages this is (SyncClient.pageVersion): without it the laptop's older pages would win
        val pages = try { File(t.dir, PAGES).readText().trim().toLong() } catch (e: Exception) { 0L }
        val name = t.rel.substringAfterLast('/')
        val src = File(t.dir, name)
        if (!src.isFile) return null
        val folder = t.rel.substringBeforeLast('/', "")
        val target = uniqueFile(folder, name)
        if (!moveFile(src, target)) return null
        if (pages > 0) SyncClient.setPageVersion(ctx.getSharedPreferences("sidetab", 0), rel(target), pages)
        touch(target)                                               // (later than its deletion, which the laptop may have noted)
        try { File(t.dir, MARKS).let { if (it.isFile) { val o = org.json.JSONObject(it.readText()); val nr = rel(target); android.os.Handler(android.os.Looper.getMainLooper()).post { Meta.putTest(nr, o) } } } } catch (e: Exception) { }
        val side = File(t.dir, ".sidetab")
        for (s in side.listFiles() ?: emptyArray()) {
            // sidecars are named after the file: "<name>.json", "<name>.tpl" ... -> the restored name
            val n = if (s.name.startsWith(name)) target.name + s.name.removePrefix(name) else s.name
            moveFile(s, File(File(target.parentFile, ".sidetab").apply { mkdirs() }, n))
        }
        t.dir.deleteRecursively()
        return rel(target)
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

    fun template(pdf: File): String {
        val own = try { File(File(pdf.parentFile, ".sidetab"), pdf.name + ".tpl").readText().trim() } catch (e: Exception) { "" }
        if (own.isNotEmpty()) return own
        // "노트 …_필기.pdf" (a notebook sent somewhere with its ink drawn in, come back as a copy): the
        // paper of the notebook it was made from, so a page added to it is ruled the same way
        val m = Regex("^(.+?)_필기(?: \\(\\d+\\))?\\.pdf$", RegexOption.IGNORE_CASE).find(pdf.name) ?: return ""
        val from = File(pdf.parentFile, m.groupValues[1] + ".pdf")
        return try { File(File(from.parentFile, ".sidetab"), from.name + ".tpl").readText().trim() } catch (e: Exception) { "" }
    }

    companion object {
        fun isHwpName(name: String) = name.lowercase(Locale.ROOT).let { it.endsWith(".hwp") || it.endsWith(".hwpx") }
        /** a document's name as shown: without folder and without .pdf / .hwp / .hwpx */
        fun title(relOrName: String): String = relOrName.substringAfterLast('/').replace(Regex("\\.(pdf|hwpx|hwp)$", RegexOption.IGNORE_CASE), "")
        const val NOTES = "노트"
        const val TRASH = ".trash"
        const val MARKS = "marks.json"
        const val PAGES = "pages.txt"
        private const val ORIGIN = "origin.txt"
        const val TABLET = "노트"       // PDFs opened on the tablet live with the notebooks (the computers' "노트" folder)
    }
}
