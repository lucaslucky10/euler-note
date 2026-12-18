package com.sidetab.notes

/** Folders of the library, with folders inside folders ("학교/수학/기출"). They are labels, not real
 *  directories: a PDF keeps its name towards the laptop wherever it is filed. The same folders, colours
 *  and stars show on the laptop (kept in Meta). PDFs that come from the laptop's own folders start in
 *  "노트북"; everything made on the tablet starts outside any folder. */
class Folders {
    private fun paths() = Meta.live("F:").keys
    private fun inside(p: String, path: String) = p == path || p.startsWith("$path/")

    /** the folder path a PDF is in; "" = not in a folder */
    fun of(rel: String): String = (Meta.str("M:$rel") ?: if (rel.startsWith(Store.NOTES + "/")) "" else LAPTOP).let { if (it.isEmpty() || exists(it)) it else "" }
    /** every folder path, parents before children */
    fun all(): List<String> = (paths() + LAPTOP).sortedWith(compareBy({ if (inside(it, LAPTOP)) 0 else 1 }, { it }))
    /** folders directly inside `parent` (null = the top level) */
    fun children(parent: String?): List<String> =
        if (parent == null) all().filter { '/' !in it } else all().filter { it.startsWith("$parent/") && '/' !in it.substring(parent.length + 1) }
    fun parentOf(path: String): String? = if ('/' in path) path.substringBeforeLast('/') else null
    fun nameOf(path: String) = path.substringAfterLast('/')
    fun exists(path: String) = path == LAPTOP || Meta["F:$path"] != null

    fun add(parent: String?, name: String): String? {
        val n = name.trim().replace('/', ' ')
        if (n.isEmpty()) return null
        val p = if (parent == null) n else "$parent/$n"
        if (exists(p)) return null
        Meta.put("F:$p" to 1); return p
    }

    fun rename(path: String, newName: String): String? {
        val n = newName.trim().replace('/', ' ')
        if (n.isEmpty() || path == LAPTOP || !exists(path)) return null
        return to(path, parentOf(path)?.let { "$it/$n" } ?: n)
    }

    /** a folder into another folder (null = the top); returns its new path, or null when that cannot be */
    fun moveFolder(path: String, into: String?): String? {
        if (path == LAPTOP || !exists(path) || (into != null && inside(into, path))) return null
        val np = if (into == null) nameOf(path) else "$into/${nameOf(path)}"
        return if (np == path) path else to(path, np)
    }

    private fun to(path: String, np: String): String? {
        if (exists(np)) return null
        val ch = HashMap<String, Any?>()
        for (key in listOf("F:", "C:", "G:", "S:f:")) for ((p, v) in Meta.live(key)) if (inside(p, path)) { ch[key + p] = null; ch[key + np + p.substring(path.length)] = v }
        for ((rel, f) in Meta.live("M:")) { val v = f.toString(); if (inside(v, path)) ch["M:$rel"] = np + v.substring(path.length) }
        Meta.put(ch); return np
    }

    /** Removes a folder and the folders inside it; the PDFs stay in the library, outside any folder. */
    fun remove(path: String) {
        if (path == LAPTOP) return
        val ch = HashMap<String, Any?>()
        for (key in listOf("F:", "C:", "G:", "S:f:")) for (p in Meta.live(key).keys) if (inside(p, path)) ch[key + p] = null
        for ((rel, f) in Meta.live("M:")) if (inside(f.toString(), path)) ch["M:$rel"] = ""
        Meta.put(ch)
    }

    fun move(rel: String, folder: String) = Meta.put("M:$rel" to folder)

    fun colorOf(path: String): Int = try { android.graphics.Color.parseColor(Meta.str("C:$path") ?: DEFAULT_COLORS[(path.hashCode() and 0x7fffffff) % DEFAULT_COLORS.size]) } catch (e: Exception) { 0xFF6FA8F5.toInt() }
    fun setColor(path: String, hex: String) = Meta.put("C:$path" to hex)
    fun glyphOf(path: String): String = Meta.str("G:$path") ?: ""
    fun setGlyph(path: String, name: String) = Meta.put("G:$path" to name)
    fun isFavFolder(path: String) = Meta["S:f:$path"] != null
    fun isFav(rel: String) = Meta["S:d:$rel"] != null
    fun toggleFavFolder(path: String) = Meta.put("S:f:$path" to if (isFavFolder(path)) null else 1)
    fun toggleFav(rel: String) = Meta.put("S:d:$rel" to if (isFav(rel)) null else 1)
    fun favFolders() = Meta.live("S:f:").keys.filter { exists(it) }.sorted()

    /** a PDF got another name: its folder, star and test go along */
    fun rekey(old: String, new: String) {
        val ch = HashMap<String, Any?>()
        for (key in listOf("M:", "S:d:", "E:")) Meta[key + old]?.let { ch[key + new] = it; ch[key + old] = null }
        for (key in listOf("X:", "Y:", "N:", "H:")) for ((n, v) in Meta.live("$key$old#")) { ch["$key$new#$n"] = v; ch["$key$old#$n"] = null }
        Meta.put(ch)
    }
    /** a PDF is gone */
    fun forget(rel: String) = Meta.put("S:d:$rel" to null)
    fun count(path: String, rels: Collection<String>) = rels.count { inside(of(it), path) }

    companion object {
        const val LAPTOP = "노트북"
        val DEFAULT_COLORS = listOf("#6FA8F5", "#F2C94C", "#7BC8A4", "#E58FB1", "#A99BDD", "#F08A7B")
    }
}
