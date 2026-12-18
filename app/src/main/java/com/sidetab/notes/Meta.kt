package com.sidetab.notes

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors

/** What is neither a PDF nor handwriting, kept the same on the tablet and the laptop: folders, stars, and
 *  everything about a test (marks, answers given, how long it took). One flat map, key -> value with the
 *  time it was last set; of two versions the later one wins, and "taken away" is a value too (null), so
 *  both sides can be changed while they are apart.
 *
 *  Keys:  F:<folder path> = 1     C:<path> = "#rrggbb"     G:<path> = glyph name
 *         M:<rel> = folder path   S:f:<path> / S:d:<rel> = 1
 *         X:<rel>#<n> = "o" | "x"   Y:<rel>#<n> = the answer given   N:<rel>#<n> = {read, why}
 *         E:<rel> = {s, u, lim, done, only}   H:<rel>#<ms> = {o, x, n, u}
 *  (the laptop's side: sidetab/host/desk.py, class Meta)
 *
 *  One for the whole app (both windows). Main thread only; written to files/meta.json in the background. */
object Meta {
    private class V(val v: Any?, val t: Long)
    private val m = HashMap<String, V>()
    private var file: File? = null
    private val io by lazy { Executors.newSingleThreadExecutor { r -> Thread(r, "meta") } }
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    /** changes made here (to be sent) */
    val onLocal = ArrayList<(JSONObject) -> Unit>()
    /** any change, from here or from the laptop: the keys */
    val onChange = ArrayList<(Set<String>) -> Unit>()

    fun init(ctx: Context) {
        if (file != null) return
        val f = File(ctx.applicationContext.filesDir, "meta.json"); file = f
        for (g in listOf(f, File(f.path + ".bak"))) {
            if (!g.isFile) continue
            try { read(JSONObject(g.readText())); return } catch (e: Exception) { m.clear() }
        }
        importFolders(File(ctx.filesDir, "folders.json"))
    }

    private fun read(o: JSONObject) { for (k in o.keys()) o.optJSONArray(k)?.let { a -> if (a.length() == 2) m[k] = V(a.opt(0).takeIf { it != JSONObject.NULL }, a.optLong(1)) } }

    /** The folders as the app kept them before (the file stays where it is). */
    private fun importFolders(f: File) {
        try {
            if (!f.isFile) return
            val o = JSONObject(f.readText()); val t = f.lastModified()
            fun each(name: String, key: String) { o.optJSONObject(name)?.let { c -> for (k in c.keys()) m[key + k] = V(c.getString(k), t) } }
            o.optJSONArray("folders")?.let { a -> for (i in 0 until a.length()) m["F:" + a.getString(i)] = V(1, t) }
            each("map", "M:"); each("colors", "C:"); each("glyphs", "G:")
            o.optJSONArray("favs")?.let { a -> for (i in 0 until a.length()) m["S:" + a.getString(i)] = V(1, t) }
            save()
        } catch (e: Exception) { android.util.Log.w("SideTab", "meta: old folders not read", e) }
    }

    operator fun get(k: String): Any? = m[k]?.v
    fun str(k: String): String? = m[k]?.v?.toString()
    /** every key that starts so and has a value: what follows the prefix -> value */
    fun live(prefix: String): Map<String, Any> { val out = HashMap<String, Any>(); for ((k, v) in m) if (v.v != null && k.startsWith(prefix)) out[k.substring(prefix.length)] = v.v; return out }

    fun put(vararg c: Pair<String, Any?>) = put(c.toMap())
    /** Changes made here, now. `at`: when they were really made (marks kept in a file of their own before). */
    fun put(changes: Map<String, Any?>, at: Long = System.currentTimeMillis()) {
        val d = JSONObject()
        for ((k, v) in changes) {
            val old = m[k]
            if (old?.v?.toString() == v?.toString() && (old != null || v == null)) continue
            // (never older than what it replaces: the laptop's clock may be a little ahead)
            val t = maxOf(at, (old?.t ?: 0L) + 1)
            m[k] = V(v, t); d.put(k, JSONArray().put(v ?: JSONObject.NULL).put(t))
        }
        if (d.length() == 0) return
        save()
        for (f in onLocal.toList()) f(d)
        val ks = d.keys().asSequence().toSet(); for (f in onChange.toList()) f(ks)
    }

    /** A document is deleted: marks, answers and times of its test, set before `ts`, are taken away ("X#3" -> "o",
     *  "E" -> …) and go to the trash with it; a new document of that name starts without them. */
    fun takeTest(rel: String, ts: Long = System.currentTimeMillis()): JSONObject? {
        val out = JSONObject(); val ch = HashMap<String, Any?>()
        for ((k, v) in m) {
            if (v.v == null || v.t > ts + 5000 || k.length < 3 || k[1] != ':' || k[0] !in "XYNHE") continue
            val r = k.substring(2)
            if (if (k[0] == 'E') r == rel else r.substringBeforeLast('#', "") == rel) { out.put(k[0] + r.substring(rel.length), v.v); ch[k] = null }
        }
        if (ch.isEmpty()) return null
        put(ch, ts)
        return out
    }
    fun putTest(rel: String, o: JSONObject) { val ch = HashMap<String, Any?>(); for (k in o.keys()) ch["${k[0]}:$rel${k.substring(1)}"] = o.get(k); put(ch) }

    /** The laptop's version joined in. */
    fun merge(o: JSONObject) {
        val ks = HashSet<String>()
        var any = false
        for (k in o.keys()) {
            val a = o.optJSONArray(k) ?: continue
            if (a.length() != 2) continue
            val v = a.opt(0).takeIf { it != JSONObject.NULL }; val t = a.optLong(1); val mine = m[k]
            if (mine != null && t <= mine.t) continue
            if (mine?.v?.toString() != v?.toString()) ks.add(k)
            m[k] = V(v, t); any = true
        }
        if (any) save()
        if (ks.isNotEmpty()) for (f in onChange.toList()) f(ks)
    }

    fun full(): JSONObject { val o = JSONObject(); for ((k, v) in m) o.put(k, JSONArray().put(v.v ?: JSONObject.NULL).put(v.t)); return o }

    private val saver = Runnable { write() }
    private fun save() { main.removeCallbacks(saver); main.postDelayed(saver, 400) }
    /** At once (the app is going to the background). */
    fun flush() { if (main.hasCallbacks(saver)) { main.removeCallbacks(saver); write() } }
    private fun write() {
        val f = file ?: return
        val old = System.currentTimeMillis() - 180L * 86400000
        m.entries.removeAll { it.value.v == null && it.value.t < old }
        val snap = HashMap(m)
        io.execute {
            try {
                val o = JSONObject(); for ((k, v) in snap) o.put(k, JSONArray().put(v.v ?: JSONObject.NULL).put(v.t))
                val tmp = File(f.path + ".part")
                java.io.FileOutputStream(tmp).use { it.write(o.toString().toByteArray()); it.fd.sync() }
                if (f.exists()) { val b = File(f.path + ".bak"); b.delete(); f.renameTo(b) }
                tmp.renameTo(f)
            } catch (e: Exception) { android.util.Log.w("SideTab", "meta not saved", e) }
        }
    }
}
