package com.sidetab.notes

import android.graphics.pdf.PdfRenderer
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import java.io.File
import java.text.Normalizer
import java.util.concurrent.Executors

/** Search inside the PDFs of the library. The text of every PDF is read once in the background
 *  (kept next to it as .sidetab/<name>.pdf.txt, one entry per page) and searched from there.
 *  Scanned pages and handwriting have no text, so they are found by file name only. */
class TextIndex(private val store: Store) {
    class Hit(val rel: String, val page: Int, val snippet: String)

    private val exec = Executors.newSingleThreadExecutor { r -> Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "index") }
    fun close() { exec.shutdownNow() }
    private val main = Handler(Looper.getMainLooper())
    private val cache = HashMap<String, List<String>>()
    @Volatile private var gen = 0

    private fun file(pdf: File) = File(File(pdf.parentFile, ".sidetab"), pdf.name + ".txt")

    /** Reads the text of PDFs that are new or changed. Call whenever the library may have grown. */
    fun build() {
        if (Build.VERSION.SDK_INT < 35) return
        if (!exec.isShutdown) exec.execute { for (it in store.list()) try { pages(it) } catch (e: Throwable) { } }
    }

    private fun pages(it: Store.Item): List<String> {
        cache[it.rel]?.let { c -> return c }
        val f = file(it.file)
        if (f.exists() && f.lastModified() >= it.file.lastModified()) {
            try {
                val a = JSONArray(f.readText())
                return (0 until a.length()).map { i -> a.getString(i) }.also { l -> cache[it.rel] = l }
            } catch (e: Exception) { }
        }
        val out = ArrayList<String>()
        if (it.hwp && !it.view.isFile) return out          // not turned into pages yet: looked at again later
        if (Build.VERSION.SDK_INT >= 35 && it.size < 150L * 1048576) {
            try {
                ParcelFileDescriptor.open(it.view, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
                    PdfRenderer(fd).use { r ->
                        for (i in 0 until minOf(r.pageCount, 800)) {
                            val t = try { r.openPage(i).use { p -> p.textContents.joinToString(" ") { c -> c.text } } } catch (e: Throwable) { "" }
                            out.add(t.replace(Regex("\\s+"), " ").trim())
                        }
                    }
                }
            } catch (e: Throwable) { /* damaged or locked: found by name only */ }
        }
        try { f.parentFile?.mkdirs(); f.writeText(JSONArray(out).toString()) } catch (e: Exception) { }
        cache[it.rel] = out
        return out
    }

    /** Pages that contain every word of the query. Results arrive on the main thread; a newer
     *  search makes an older one stop. */
    fun search(query: String, cb: (List<Hit>) -> Unit) {
        val g = ++gen
        val words = norm(query).split(' ').filter { it.isNotEmpty() }
        if (words.isEmpty() || words.joinToString("").length < 2) { cb(emptyList()); return }
        if (!exec.isShutdown) exec.execute {
            val hits = ArrayList<Hit>()
            for (it in store.list()) {
                if (g != gen || hits.size >= 60) break
                val pg = try { pages(it) } catch (e: Throwable) { continue }
                var per = 0
                for ((i, raw) in pg.withIndex()) {
                    if (raw.isEmpty()) continue
                    val low = norm(raw)
                    if (!words.all { w -> low.contains(w) }) continue
                    val at = low.indexOf(words[0]).coerceAtLeast(0)
                    val a = (at - 28).coerceAtLeast(0); val b = (at + 70).coerceAtMost(raw.length)
                    hits.add(Hit(it.rel, i, (if (a > 0) "…" else "") + raw.substring(a.coerceAtMost(raw.length), b) + (if (b < raw.length) "…" else "")))
                    if (++per >= 4) break
                }
            }
            if (g == gen) main.post { if (g == gen) cb(hits) }
        }
    }

    companion object {
        /** Ⅱ, ㎏-like signs, full-width letters and 𝑅: found by what one types for them (II, R). Only these --
         *  the same done to ㄱㄴㄷ would turn them into other letters, and the search by initials needs them. */
        private val SIGNS = Regex("[\\u2100-\\u2188\\u2460-\\u24FF\\u3380-\\u33DF\\uFF01-\\uFF5E\\x{1D400}-\\x{1D7FF}]+")
        fun norm(s: String): String = SIGNS.replace(Normalizer.normalize(s, Normalizer.Form.NFC)) { Normalizer.normalize(it.value, Normalizer.Form.NFKC) }.lowercase().replace(Regex("\\s+"), " ").trim()

        private const val CHO = "ㄱㄲㄴㄷㄸㄹㅁㅂㅃㅅㅆㅇㅈㅉㅊㅋㅌㅍㅎ"
        /** 한글 -> 초성만 ("기말고사" -> "ㄱㅁㄱㅅ"); other characters stay. */
        fun cho(s: String): String {
            val sb = StringBuilder(s.length)
            for (c in s) sb.append(if (c in '가'..'힣') CHO[(c - '가') / 588] else c)
            return sb.toString()
        }

        /** Does a file name match the query? Every word must be in the name (spaces, _ and case do
         *  not matter); a query of initial consonants only ("ㄱㅁㄱㅅ") matches by initials. */
        fun nameMatches(name: String, query: String): Boolean {
            val n = norm(name); val squeezed = n.replace(" ", "").replace("_", "").replace("-", "")
            val words = norm(query).split(' ').filter { it.isNotEmpty() }
            if (words.isEmpty()) return false
            val initials = cho(squeezed)
            return words.all { w ->
                n.contains(w) || squeezed.contains(w) || (w.all { it in CHO } && initials.contains(w))
            }
        }
    }
}
