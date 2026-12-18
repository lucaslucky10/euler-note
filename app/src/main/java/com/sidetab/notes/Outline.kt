package com.sidetab.notes

import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineItem
import com.tom_roush.pdfbox.pdmodel.interactive.documentnavigation.outline.PDOutlineNode
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 목차: the PDF's own table of contents (its bookmarks), read once and kept beside it
 *  (.sidetab/<name>.outline.json). Pressing an entry goes to its page. */
object Outline {
    class Entry(val title: String, val page: Int, val depth: Int)

    private fun file(pdf: File) = File(File(pdf.parentFile, ".sidetab"), pdf.name + ".outline.json")

    /** Does the open PDF have one? (Known once it was read; until then: perhaps.) */
    fun has(act: MainActivity): Boolean {
        val d = act.doc ?: return false
        return try { val f = file(d.file); !f.isFile || JSONObject(f.readText()).let { it.optLong("size") != d.file.length() || (it.optJSONArray("items")?.length() ?: 0) > 0 } } catch (e: Exception) { true }
    }

    /** Off the main thread. Empty: the PDF has no bookmarks. */
    fun read(act: MainActivity, pdf: File): List<Entry> {
        val f = file(pdf)
        try {
            if (f.isFile) {
                val j = JSONObject(f.readText())
                if (j.optLong("size") == pdf.length()) {
                    val a = j.optJSONArray("items") ?: JSONArray()
                    return (0 until a.length()).map { val o = a.getJSONObject(it); Entry(o.optString("t"), o.optInt("p"), o.optInt("d")) }
                }
            }
        } catch (e: Exception) { }
        val out = ArrayList<Entry>()
        var doc: PDDocument? = null
        try {
            PdfPack.init(act)
            doc = PDDocument.load(pdf, PdfPack.mem(act.cacheDir))
            val root = doc.documentCatalog.documentOutline
            if (root != null) {
                val pages = doc.pages
                fun walk(n: PDOutlineNode, depth: Int) {
                    var c: PDOutlineItem? = n.firstChild
                    var guard = 0
                    while (c != null && guard++ < 5000 && out.size < 3000) {
                        val pg = try { c.findDestinationPage(doc)?.let { pages.indexOf(it) } ?: -1 } catch (e: Exception) { -1 }
                        val t = (c.title ?: "").trim()
                        if (t.isNotEmpty()) out.add(Entry(t, pg, depth))
                        if (depth < 6) walk(c, depth + 1)
                        c = c.nextSibling
                    }
                }
                walk(root, 0)
            }
        } catch (e: Throwable) {
            android.util.Log.w("SideTab", "outline of ${pdf.name}: not read", e)
        } finally { try { doc?.close() } catch (e: Throwable) { } }
        try {
            val a = JSONArray(); out.forEach { a.put(JSONObject().put("t", it.title).put("p", it.page).put("d", it.depth)) }
            f.parentFile?.mkdirs(); f.writeText(JSONObject().put("size", pdf.length()).put("items", a).toString())
        } catch (e: Exception) { }
        return out
    }

    /** The list as a card: press an entry to go to its page. */
    fun show(act: MainActivity) {
        val d = act.doc ?: run { act.toast("먼저 PDF를 여세요"); return }
        val pdf = act.store.viewFile(d.file)
        act.toast("목차를 읽는 중…")
        Thread {
            val items = read(act, pdf).filter { it.page in 0 until d.pdf.pageCount }
            act.runOnUiThread {
                if (act.doc !== d) return@runOnUiThread
                if (items.isEmpty()) { act.toast("이 PDF에는 목차(책갈피)가 없어요."); return@runOnUiThread }
                act.dlg.list("목차", items.map { " ".repeat(it.depth.coerceAtMost(4)) + it.title }, items.map { "${it.page + 1}쪽" }) { i ->
                    act.view.scrollToPage(items[i].page)
                }
            }
        }.start()
    }
}
