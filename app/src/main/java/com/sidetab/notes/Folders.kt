package com.sidetab.notes

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Folders of the library, with folders inside folders ("학교/수학/기출"). They are labels kept on
 *  the tablet, not real directories: a PDF stays where it is on the disk wherever it is filed here.
 *  Everything starts outside any folder. */
class Folders(ctx: Context) {
    private val file = File(ctx.filesDir, "folders.json")
    /** full paths of the user's folders (not "노트북" itself) */
    private val paths = ArrayList<String>()
    private val map = HashMap<String, String>()
    /** how a folder looks: path -> "#rrggbb" and path -> glyph name (see Icons.FOLDER_GLYPHS) */
    private val colors = HashMap<String, String>()
    private val glyphs = HashMap<String, String>()
    /** starred: "f:" + folder path, "d:" + rel of a PDF */
    private val favs = LinkedHashSet<String>()

    init {
        try {
            val o = JSONObject(file.readText())
            val a = o.optJSONArray("folders") ?: JSONArray()
            for (i in 0 until a.length()) paths.add(a.getString(i))
            val m = o.optJSONObject("map") ?: JSONObject()
            for (k in m.keys()) map[k] = m.getString(k)
            o.optJSONObject("colors")?.let { c -> for (k in c.keys()) colors[k] = c.getString(k) }
            o.optJSONObject("glyphs")?.let { c -> for (k in c.keys()) glyphs[k] = c.getString(k) }
            o.optJSONArray("favs")?.let { a2 -> for (i in 0 until a2.length()) favs.add(a2.getString(i)) }
        } catch (e: Exception) { }
    }

    private fun save() {
        try {
            val m = JSONObject(); map.forEach { (k, v) -> m.put(k, v) }
            val c = JSONObject(); colors.forEach { (k, v) -> c.put(k, v) }
            val g = JSONObject(); glyphs.forEach { (k, v) -> g.put(k, v) }
            file.writeText(JSONObject().put("folders", JSONArray(paths)).put("map", m).put("colors", c).put("glyphs", g).put("favs", JSONArray(favs.toList())).toString())
        } catch (e: Exception) { }
    }

    /** the folder path a PDF is in; "" = not in a folder */
    fun of(rel: String): String = map[rel] ?: ""
    /** every folder path, parents before children */
    fun all(): List<String> = paths.sorted()
    /** folders directly inside `parent` (null = the top level) */
    fun children(parent: String?): List<String> =
        if (parent == null) all().filter { '/' !in it } else all().filter { it.startsWith("$parent/") && '/' !in it.substring(parent.length + 1) }
    fun parentOf(path: String): String? = if ('/' in path) path.substringBeforeLast('/') else null
    fun nameOf(path: String) = path.substringAfterLast('/')
    fun exists(path: String) = path in paths

    fun add(parent: String?, name: String): String? {
        val n = name.trim().replace('/', ' ')
        if (n.isEmpty()) return null
        val p = if (parent == null) n else "$parent/$n"
        if (exists(p)) return null
        paths.add(p); save(); return p
    }

    fun rename(path: String, newName: String): String? {
        val n = newName.trim().replace('/', ' ')
        if (n.isEmpty() || path !in paths) return null
        val parent = parentOf(path)
        val np = if (parent == null) n else "$parent/$n"
        if (exists(np)) return null
        fun moved(p: String) = if (p == path) np else if (p.startsWith("$path/")) np + p.substring(path.length) else p
        for (i in paths.indices) paths[i] = moved(paths[i])
        for (k in map.keys.toList()) map[k] = moved(map[k]!!)
        for (m2 in listOf(colors, glyphs)) for (k in m2.keys.toList()) { val nk = moved(k); if (nk != k) { m2[nk] = m2.remove(k)!! } }
        for (f in favs.toList()) if (f.startsWith("f:")) { val nk = "f:" + moved(f.substring(2)); if (nk != f) { favs.remove(f); favs.add(nk) } }
        save(); return np
    }

    /** Removes a folder and the folders inside it; the PDFs stay in the library, outside any folder. */
    fun remove(path: String) {
        paths.removeAll { it == path || it.startsWith("$path/") }
        for (k in map.keys.toList()) { val v = map[k]!!; if (v == path || v.startsWith("$path/")) map[k] = "" }
        for (m2 in listOf(colors, glyphs)) m2.keys.removeAll { it == path || it.startsWith("$path/") }
        favs.removeAll { it.startsWith("f:") && (it.substring(2) == path || it.substring(2).startsWith("$path/")) }
        save()
    }

    fun move(rel: String, folder: String) { map[rel] = folder; save() }
    /** a folder into another folder (null = the top); returns its new path, or null when that cannot be */
    fun moveFolder(path: String, into: String?): String? {
        if (path !in paths || into == path || (into != null && into.startsWith("$path/"))) return null
        val np = if (into == null) nameOf(path) else "$into/${nameOf(path)}"
        if (np == path) return path
        if (exists(np)) return null
        fun moved(p: String) = if (p == path) np else if (p.startsWith("$path/")) np + p.substring(path.length) else p
        for (i in paths.indices) paths[i] = moved(paths[i])
        for (k in map.keys.toList()) map[k] = moved(map[k]!!)
        for (m2 in listOf(colors, glyphs)) for (k in m2.keys.toList()) { val nk = moved(k); if (nk != k) { m2[nk] = m2.remove(k)!! } }
        for (f in favs.toList()) if (f.startsWith("f:")) { val nk = "f:" + moved(f.substring(2)); if (nk != f) { favs.remove(f); favs.add(nk) } }
        save(); return np
    }

    fun colorOf(path: String): Int = try { android.graphics.Color.parseColor(colors[path] ?: DEFAULT_COLORS[(path.hashCode() and 0x7fffffff) % DEFAULT_COLORS.size]) } catch (e: Exception) { 0xFF6FA8F5.toInt() }
    fun setColor(path: String, hex: String) { colors[path] = hex; save() }
    fun glyphOf(path: String): String = glyphs[path] ?: ""
    fun setGlyph(path: String, name: String) { glyphs[path] = name; save() }
    fun isFavFolder(path: String) = "f:$path" in favs
    fun isFav(rel: String) = "d:$rel" in favs
    fun toggleFavFolder(path: String) { if (!favs.remove("f:$path")) favs.add("f:$path"); save() }
    fun toggleFav(rel: String) { if (!favs.remove("d:$rel")) favs.add("d:$rel"); save() }
    fun favFolders() = favs.filter { it.startsWith("f:") }.map { it.substring(2) }.filter { exists(it) }
    /** a PDF got another name */
    fun rekey(old: String, new: String) {
        map.remove(old)?.let { map[new] = it }
        if (favs.remove("d:$old")) favs.add("d:$new")
        save()
    }
    /** a PDF is gone */
    fun forget(rel: String) { map.remove(rel); favs.remove("d:$rel"); save() }
    fun count(path: String, rels: Collection<String>) = rels.count { val f = of(it); f == path || f.startsWith("$path/") }

    companion object {
        /** (a folder name earlier versions gave a meaning of its own; an ordinary name now) */
        val DEFAULT_COLORS = listOf("#6FA8F5", "#F2C94C", "#7BC8A4", "#E58FB1", "#A99BDD", "#F08A7B")
    }
}
