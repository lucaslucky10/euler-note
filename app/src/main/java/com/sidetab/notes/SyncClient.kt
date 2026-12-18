package com.sidetab.notes

import android.app.AlertDialog
import android.os.Handler
import android.os.Looper
import android.widget.EditText
import android.widget.LinearLayout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLEncoder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Keeps the tablet's notes and the laptop's notes the same.
 *
 *  The tablet is where everything lives: every stroke is written to the tablet first, and the app
 *  works the same without the laptop. While the laptop is reachable (by the USB cable or over
 *  Tailscale) every edit is sent the moment it is made -- strokes even while they are being written, if
 *  the document is on the laptop's screen -- and edits made there arrive at once, also for documents
 *  that are not open here. After a break, the two copies of each document's notes are compared by a
 *  short stamp and only those that differ are merged, stroke by stroke (later change wins, erased stays
 *  erased). Folders, stars and test results travel too (Meta). Documents go both ways: what was used
 *  here lately is sent by itself, the rest of the tablet's library when it is opened on the laptop. The link is tried again and again for as long as the app is in
 *  front (and at once when the network comes back), so the laptop is connected whenever it is on.
 *
 *  (There used to be a second computer, the home desktop; it is gone: only the laptop now.)
 *
 *  "노트북으로 보내기" (sendToPc): the document with its handwriting drawn in is made on the laptop
 *  and saved there (beside the HWP it came from, or in Downloads). If the laptop is off, it waits in
 *  the outbox and goes when the laptop is reachable again. */
class SyncClient(private val act: MainActivity) {
    class Remote(val rel: String, val size: Long, val notes: Boolean, val stamp: LongArray, val pv: Long, val exam: Long,
                 val pics: List<String> = emptyList(), val lost: List<String> = emptyList())

    private val prefs = act.getSharedPreferences("sidetab", 0)
    private val main = Handler(Looper.getMainLooper())
    // (low priority: what it does -- reading notes files, sending PDFs -- must never take time from the pen)
    private val bg = Executors.newSingleThreadExecutor { r -> Thread({ android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND); r.run() }, "sync") }
    private val http = OkHttpClient.Builder().connectTimeout(6, TimeUnit.SECONDS).readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS).pingInterval(20, TimeUnit.SECONDS).build()
    private var ws: WebSocket? = null
    private var base: String? = null            // the computer we are connected to
    @Volatile private var online = false
    private var stopped = false
    private var tryIdx = 0
    private var opN = 0
    private val unacked = HashMap<Int, String>()   // op number -> rel
    private var remote = HashMap<String, Remote>()
    private val busyRels = HashSet<String>()       // a download / upload / merge is under way
    private var lastErr = ""
    /** PDFs sent to the connected computer since this link began (rel -> size): a computer that does
     *  not list a PDF it got (it skips "…_필기.pdf" copies) is not sent the same file every minute. */
    private val sentThisLink = java.util.concurrent.ConcurrentHashMap<String, Long>()
    /** "rel|my stamp|its stamp" of the notes sent for merging since this link began (see onList). */
    private val askedSubs: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
    /** PDFs deleted on the tablet (rel -> when): not fetched again by themselves, and a notebook among
     *  them is deleted on the computers too (they move it to their trash folder). */
    private val deleted: MutableMap<String, Long> = deletedOf(prefs)
    private fun saveDeleted() { val o = JSONObject(); deleted.forEach { (k, v) -> o.put(k, v) }; prefs.edit().putString("deleted", o.toString()).apply() }

    /** These are about to go to the trash (called before their files are moved): a list from the laptop that
     *  comes in the middle must not fetch them again. Each is followed by deletedLocally or stillHere. */
    fun deleting(rels: List<String>) {
        val now = System.currentTimeMillis()
        for (r in rels) { deleted[r] = now; remote.remove(r) }
        saveDeleted(); going { o -> for (r in rels) o.put(r, now) }
        prefs.edit().commit()                  // (on the disk before the first file moves)
    }
    /** It could not be deleted after all. */
    fun stillHere(rel: String) { undeleted(rel); going { it.remove(rel) } }
    private fun going(f: (JSONObject) -> Unit) { val o = try { JSONObject(prefs.getString("going", "{}")!!) } catch (e: Exception) { JSONObject() }; f(o); prefs.edit().putString("going", o.toString()).apply() }
    /** The app ended in the middle of deleting: what had gone is told to the laptop, the rest is here. */
    private fun finishDeleting() {
        val o = try { JSONObject(prefs.getString("going", "{}")!!) } catch (e: Exception) { return }
        if (o.length() == 0) return
        for (rel in o.keys().asSequence().toList()) if (store.file(rel).isFile) undeleted(rel) else untold { it.put(rel, o.optLong(rel)) }
        prefs.edit().remove("going").apply()
    }

    /** The user deleted this PDF (the files are already gone from the tablet). */
    fun deletedLocally(rel: String) {
        val now = System.currentTimeMillis()
        deleted[rel] = now; saveDeleted()
        remote.remove(rel)
        untold { it.put(rel, now) }
        going { it.remove(rel) }
        if (pageVersion(rel) > 0) setPageVersion(rel, 0)
        send(JSONObject().put("t", "delete").put("rel", rel).put("ts", now))
        tellMine()
    }
    /** Deletions and new names the laptop has not confirmed yet: told again when it is reachable. */
    private fun untold(f: (JSONObject) -> Unit) { val o = try { JSONObject(prefs.getString("untold", "{}")!!) } catch (e: Exception) { JSONObject() }; f(o); prefs.edit().putString("untold", o.toString()).apply() }
    private fun renames(f: (org.json.JSONArray) -> Unit) { val a = try { org.json.JSONArray(prefs.getString("renames", "[]")) } catch (e: Exception) { org.json.JSONArray() }; f(a); prefs.edit().putString("renames", a.toString()).apply() }

    /** A document got another name here (its files are renamed already). */
    fun renamedLocally(rel: String, to: String) {
        undeleted(to)
        pageVersion(rel).let { if (it > 0) { setPageVersion(to, it); setPageVersion(rel, 0) } }
        if (!send(JSONObject().put("t", "rename").put("rel", rel).put("to", to))) renames { it.put(JSONObject().put("rel", rel).put("to", to)) }
        remote.remove(rel)?.let { remote[to] = Remote(to, it.size, it.notes, it.stamp, it.pv, it.exam) }
        tellMine()
    }

    /** A PDF of that name exists again (made, imported or fetched on purpose). */
    private fun undeleted(rel: String) { if (deleted.remove(rel) != null) saveDeleted() }
    /** The laptop's copy is wanted here after all: its deletion is not told any more. (A NEW document with
     *  the name of a deleted one is different: the laptop has to hear of the deletion first, or it would
     *  join the old document's handwriting with the new one's.) */
    private fun wantedBack(rel: String) { undeleted(rel); untold { it.remove(rel) } }

    /** The app before this one did not tell the laptop what was deleted while there was no link. Its trash
     *  still knows: told once. (The laptop keeps what was made or written after that.) */
    private fun tellOldTrash() {
        if (prefs.getBoolean("trashTold", false)) return
        val t = store.trashed()
        untold { o -> for (x in t) if (x.at > o.optLong(x.rel)) o.put(x.rel, x.at) }
        prefs.edit().putBoolean("trashTold", true).apply()
    }
    private val store get() = act.store

    private fun token() = prefs.getString("token", "") ?: ""
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun laptopUrl() = (prefs.getString("laptop", "") ?: "").trim().trimEnd('/')
    /** The cable: the laptop forwards the tablet's own port 8765 to its SideTab while the tablet is
     *  plugged in (`adb reverse`). Tried first -- it needs no network at all, and the Tailscale name
     *  stops resolving whenever the tablet's Tailscale is off. */
    private val USB = "http://127.0.0.1:" + prefs.getInt("usb_port", 8765)
    /** Every way to the laptop, in the order tried: the cable, then Tailscale. */
    private fun routes(): List<String> = listOf(USB, laptopUrl()).filter { it.isNotEmpty() }.distinct()
    /** The address the laptop is reached at right now (the cable while it is the link), else its set one. */
    fun urlOf(pc: String = "laptop"): String? = if (online && base != null) base else laptopUrl().ifEmpty { null }
    fun pcName(pc: String = "laptop") = "노트북"
    /** Is the laptop reachable now? */
    fun isUp(pc: String = "laptop"): Boolean = online && base != null

    /** Of two windows only one does what concerns the whole library (documents that are not open, folders). */
    private val leads get() = MainActivity.leads(act)
    private val sendMeta: (JSONObject) -> Unit = { d -> if (leads) send(JSONObject().put("t", "meta").put("m", d)) }

    fun start() { stopped = false; if (leads) finishDeleting(); Meta.onLocal.add(sendMeta); watchNetwork(); connect() }
    fun stop() { stopped = true; Meta.onLocal.remove(sendMeta); unwatchNetwork(); ws?.cancel(); ws = null; main.removeCallbacksAndMessages(null); bg.shutdown() }
    fun kick() { if (online) send(JSONObject().put("t", "list")) else { ws?.cancel(); ws = null; main.removeCallbacks(reconnect); fails = 0; tryIdx = 0; lastWake = 0; connect() } }

    /** The app is in front again: a link that broke while it was in the background (the tablet slept,
     *  Android paused the app) is made again now instead of at the next retry. */
    fun resumed() {
        if (stopped) return
        if (online) { send(JSONObject().put("t", "list")); return }
        fails = 0
        if (ws == null) { main.removeCallbacks(reconnect); tryIdx = 0; connect() }     // (else an attempt is under way)
    }

    // a network came up (Wi-Fi back, Tailscale's VPN on): try at once instead of at the next retry
    private var netCb: android.net.ConnectivityManager.NetworkCallback? = null
    private fun watchNetwork() {
        if (netCb != null) return
        try {
            val cm = act.getSystemService(android.net.ConnectivityManager::class.java) ?: return
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                // (also called once right away for the network there is: only a link that has failed is started over)
                override fun onAvailable(n: android.net.Network) { main.postDelayed({ if (!online && !stopped && fails > 0) { fails = 0; tryIdx = 0; ws?.cancel(); ws = null; connect() } }, 600) }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCb = cb
        } catch (e: Exception) { }
    }
    private fun unwatchNetwork() {
        val cb = netCb ?: return
        netCb = null
        try { act.getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) } catch (e: Exception) { }
    }

    fun statusText(): String {
        if (token().isEmpty()) return "노트북과 연결하지 않았어요 (⋯ → 설정 → 노트북 → 연결 주소와 키)."
        val waiting = if (outbox.length() > 0) "\n노트북으로 보낼 파일 ${outbox.length()}개가 연결을 기다리는 중" else ""
        if (!online) {
            val why = when {
                noTailscale -> "태블릿의 Tailscale이 꺼져 있어요. 켜는 중이에요 — 안 되면 Tailscale 앱을 열어 켜거나 USB로 노트북에 꽂아 주세요."
                lastErr.isNotEmpty() -> "노트북이 꺼져 있거나 잠자는 중일 수 있어요. ($lastErr)"
                else -> ""
            }
            return "노트북과 연결 안 됨 — 필기는 태블릿에 그대로 저장되고, 연결되면 저절로 맞춰져요." + (if (why.isNotEmpty()) "\n$why" else "") + waiting
        }
        return "노트북과 연결됨" + (if (base == USB) " (USB)" else "") + (if (unacked.isNotEmpty()) " · 보내는 중 ${unacked.size}" else " · 모두 맞춰짐") + waiting
    }

    private fun connect() {
        main.removeCallbacks(reconnect)
        if (stopped || online) return
        // one attempt at a time: an earlier one still under way is dropped (else, once open, it stayed
        // connected unseen next to the new one -- the computer counted two tablet apps)
        ws?.cancel(); ws = null
        val list = routes()
        if (token().isEmpty()) return
        val b = list[tryIdx % list.size]
        val url = b.replaceFirst("http", "ws") + "/ws/tab?k=" + enc(token())
        val req = try { Request.Builder().url(url).build() } catch (e: Exception) { lastErr = "주소가 잘못됐어요: $b"; return }
        ws = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(w: WebSocket, r: Response) {
                main.post {
                    if (ws !== w) return@post
                    base = b; online = true; lastErr = ""; tryIdx = 0; fails = 0; noTailscale = false; linkedAt = System.currentTimeMillis()
                    android.util.Log.i("SideTab", "sync: connected to the laptop ($b)")
                    unacked.clear(); sentThisLink.clear(); askedSubs.clear(); watched = emptySet()
                    send(JSONObject().put("t", "hello").put("v", 2).put("now", System.currentTimeMillis()).put("cid", "tab"))
                    if (leads) {
                        renames { a -> for (i in 0 until a.length()) send(JSONObject(a.getJSONObject(i).toString()).put("t", "rename")); while (a.length() > 0) a.remove(0) }
                        tellOldTrash()
                        untold { o -> for (rel in o.keys()) send(JSONObject().put("t", "delete").put("rel", rel).put("ts", o.optLong(rel))) }
                        send(JSONObject().put("t", "meta").put("full", true).put("m", Meta.full()))
                        send(JSONObject().put("t", "list"))
                    }
                    act.doc?.let { opened(it) }
                    act.setSyncState(true, 0)
                    main.removeCallbacks(poll); main.postDelayed(poll, POLL_MS)
                    flushOutbox("laptop")
                }
            }
            override fun onMessage(w: WebSocket, text: String) {
                // read here, on the socket's thread: the notes of a long document take hundreds of ms
                val m = try { JSONObject(text) } catch (e: Exception) { return }
                val notes = if (m.optString("t") == "notes") try { m.optJSONObject("data")?.let { Notes.fromJson(it) } } catch (e: Exception) { null } else null
                m.remove("data")
                main.post { if (ws === w) try { onMsg(m, notes) } catch (e: Exception) { android.util.Log.w("SideTab", "sync: ${m.optString("t")}", e) } }
            }
            // (the laptop app was closed and says goodbye; not answered, this end would notice only when its pings fail, up to 40 s later)
            override fun onClosing(w: WebSocket, code: Int, reason: String) { w.close(1000, null); lost(w, "닫힘") }
            override fun onClosed(w: WebSocket, code: Int, reason: String) { lost(w, "닫힘") }
            override fun onFailure(w: WebSocket, t: Throwable, r: Response?) {
                // a Tailscale name that does not resolve: the tablet's Tailscale is off (not the computer)
                if (t is java.net.UnknownHostException && b != USB && ".ts.net" in b) main.post { if (ws === w) { noTailscale = true; wakeTailscale() } }
                lost(w, (r?.code?.toString() ?: t.javaClass.simpleName), b == USB)
            }
        })
    }
    private var linkedAt = 0L
    private var fails = 0                        // attempts in a row that reached no computer
    private var noTailscale = false
    private var lastWake = 0L
    /** Asks the Tailscale app to connect (the request it accepts from other apps for automation): its
     *  VPN goes off after a restart of the tablet or when Android stops it, and then neither computer's
     *  name resolves. At most once a minute, and only while this app is in front. */
    private fun wakeTailscale() {
        val now = System.currentTimeMillis()
        if (now - lastWake < 60_000 || !act.hasWindowFocus()) return
        lastWake = now
        try {
            act.sendBroadcast(android.content.Intent("com.tailscale.ipn.CONNECT_VPN").setClassName("com.tailscale.ipn", "com.tailscale.ipn.IPNReceiver"))
            android.util.Log.i("SideTab", "sync: the computers' names do not resolve -- asked Tailscale to connect")
        } catch (e: Exception) { android.util.Log.i("SideTab", "sync: could not ask Tailscale to connect ($e)") }
    }
    private val reconnect = Runnable { connect() }
    private val poll = object : Runnable { override fun run() { if (online) { if (leads) send(JSONObject().put("t", "list")); main.postDelayed(this, POLL_MS) } } }

    private fun lost(w: WebSocket, why: String, cable: Boolean = false) {
        main.post {
            if (ws !== w) return@post
            val was = online
            if (was) android.util.Log.i("SideTab", "sync: lost the laptop after ${(System.currentTimeMillis() - linkedAt) / 1000} s ($why)")
            online = false; ws = null; watched = emptySet()
            if (was || !cable) lastErr = why       // (no cable is the usual case, not the reason)
            main.removeCallbacks(poll)
            if (was) act.setSyncState(false, 0)
            if (!was) { tryIdx++; fails++ }          // this way did not answer: the next one
            main.removeCallbacks(reconnect)
            // the next way at once; between rounds of every way 2 s, after a few rounds 5 s, and while the
            // app is in the background only every 30 s (no battery spent on a laptop that is off)
            val n = routes().size
            val wait = if (was) 800L else if (tryIdx % n != 0) 150L else if (!act.hasWindowFocus() && fails > n * 3) 30_000L else if (fails <= n * 3) 2000L else 5000L
            if (!stopped) main.postDelayed(reconnect, wait)
        }
    }

    private fun send(o: JSONObject): Boolean = online && (ws?.send(o.toString()) ?: false)
    /** The same from another thread, for the link to computer b (a long message is not built on the main thread). */
    private fun sendFrom(b: String, o: JSONObject) { val t = o.toString(); val w = ws; if (online && base == b && w != null) w.send(t) }

    // ---------------------------------------------------------------------------------- outgoing edits
    fun localOp(rel: String, op: Op) {
        if (!online) return                    // merged when a computer is reachable again
        val n = ++opN
        unacked[n] = rel
        val msg = JSONObject().put("t", "op").put("rel", rel).put("op", op.toJson()).put("n", n).put("ts", System.currentTimeMillis())
        act.setSyncState(true, unacked.size)
        // pictures made on the tablet (a lifted part of the PDF, a pasted one) go first, then the edit
        val srcs = if (op is Op.Add) op.strokes.mapNotNull { if (it.tool == "img") it.src else null } else emptyList()
        if (srcs.isEmpty()) { send(msg); return }
        val b = base ?: return
        later {
            for (src in srcs) {
                val f = File(store.imgDir(store.file(rel)), src)
                if (!f.exists()) continue
                try {
                    http.newCall(Request.Builder().url("$b/api/sync/img?rel=${enc(rel)}&src=${enc(src)}&k=${enc(token())}")
                        .put(f.readBytes().toRequestBody("image/png".toMediaType())).build()).execute().close()
                } catch (e: Exception) { }
            }
            main.post { send(msg) }
        }
    }

    // ---- strokes while they are being written
    private var watched: Set<String> = emptySet()
    /** Is this document on the laptop's screen now? */
    fun watching(rel: String) = online && rel in watched
    /** A stroke that grows: its points from `from` on (x, y, pressure ...); null = it ended without becoming writing. */
    fun live(rel: String, id: String, pg: Int, tool: String, color: String, w: Float, dash: Boolean, from: Int, pts: List<Float>?) {
        val socket = ws ?: return
        if (!watching(rel)) return
        if (pts == null) { send(JSONObject().put("t", "live").put("rel", rel).put("id", id).put("end", 1)); return }
        if (socket.queueSize() > 60_000) return                  // (a slow link: the finished stroke is what counts)
        val b = StringBuilder(160 + (pts.size - from) * 7)
        b.append("{\"t\":\"live\",\"rel\":").append(JSONObject.quote(rel)).append(",\"id\":\"").append(id).append("\",\"pg\":").append(pg).append(",\"tool\":\"").append(tool)
            .append("\",\"c\":\"").append(color).append("\",\"w\":").append(w).append(",\"d\":").append(dash).append(",\"i\":").append(from).append(",\"pts\":[")
        for (k in from until pts.size) { if (k > from) b.append(','); b.append(Math.round(pts[k] * 100) / 100.0) }
        socket.send(b.append("]}").toString())
    }

    private fun arr(a: LongArray) = org.json.JSONArray().apply { a.forEach { put(it) } }

    /** What came for a document in the moment it was being opened (too late for the file that was just
     *  read, too early for the open copy). */
    private val waiting = HashMap<String, ArrayList<(OpenDoc) -> Unit>>()

    /** The open document: edits that came while it was being opened, then both copies compared (and
     *  joined if they differ); its edits arrive live from here on. */
    fun opened(d: OpenDoc) {
        waiting.remove(d.rel)?.let { l -> for (f in l) f(d) }
        if (!online) return
        fetchExam(d)
        if (remote.isNotEmpty() && remote[d.rel] == null && sentThisLink[d.rel] != d.file.length()) { uploadThenSub(d.rel); return }
        send(JSONObject().put("t", "sub").put("rel", d.rel).put("have", arr(d.notes.stamp())))
    }

    /** The laptop's copy of these notes came (and was joined in): if it lacks something, ours goes back. */
    private fun settle(rel: String, mine: LongArray, theirs: LongArray, keep: Boolean, notes: () -> JSONObject) {
        if (sameStamp(mine, theirs) || !askedSubs.add("back|$rel|" + mine.joinToString(",") + "|" + theirs.joinToString(","))) return
        val b = base ?: return
        later { sendFrom(b, JSONObject().put("t", "sub").put("rel", rel).put("keep", keep).put("have", arr(mine)).put("notes", notes())) }
    }

    /** 모의고사 모드: asks the computer where this PDF's problems, answers and solutions are (once; the
     *  answer is kept beside the PDF and works offline from then on). `ask` = the user asked for it. */
    fun fetchExam(d: OpenDoc, ask: Boolean = false) {
        val b = base
        val f = d.file
        if (d.hwp) { if (ask) act.toast("모의고사 모드는 PDF에서만 돼요."); return }
        val noneKey = "exam_none_" + d.rel + "_" + f.length()
        if (!ask && (Exam.load(f) != null || prefs.getBoolean(noneKey, false))) return
        if (!online || b == null) { if (ask) act.toast("처음 한 번은 컴퓨터와 연결돼 있어야 해요 (문제와 해설 위치를 컴퓨터가 찾아요)."); return }
        synchronized(busyRels) { if (!busyRels.add("exam:" + d.rel)) return }
        if (ask) act.toast("문제와 해설을 찾는 중…")
        Thread {
            var j: JSONObject? = null
            try {
                val client = http.newBuilder().readTimeout(120, TimeUnit.SECONDS).callTimeout(180, TimeUnit.SECONDS).pingInterval(0, TimeUnit.SECONDS).build()
                fun call(body: okhttp3.RequestBody): JSONObject? = client.newCall(Request.Builder().url("$b/api/exam?rel=${enc(d.rel)}&size=${f.length()}&k=${enc(token())}").post(body).build())
                    .execute().use { r -> if (r.isSuccessful) JSONObject(r.body!!.string()) else null }
                j = call(ByteArray(0).toRequestBody(null))
                if (j != null && j.optBoolean("need")) j = call(f.readBytes().toRequestBody("application/pdf".toMediaType()))
            } catch (e: Throwable) { } finally { synchronized(busyRels) { busyRels.remove("exam:" + d.rel) } }
            val res = j
            main.post {
                if (res != null && res.optBoolean("ok")) {
                    try { Exam.file(f).apply { parentFile?.mkdirs(); writeText(res.put("size", f.length()).toString()) } } catch (e: Exception) { }
                    android.util.Log.i("SideTab", "exam: ${d.rel} has ${res.optJSONArray("problems")?.length()} problems")
                    if (act.doc === d) act.examReady(ask)
                    tellMine()
                } else {
                    if (res != null && res.optBoolean("none")) prefs.edit().putBoolean(noneKey, true).apply()
                    if (ask) act.toast(res?.optString("msg")?.ifEmpty { null } ?: "컴퓨터에서 답을 받지 못했어요. 노트북의 오일러 노트를 다시 켜 보세요.")
                }
            }
        }.start()
    }

    /** A deleted document was put back: the laptop is not told of that deletion any more (and has it back). */
    fun localPdfRestored(rel: String) { wantedBack(rel); localPdfAdded(rel) }
    fun localPdfAdded(rel: String) { undeleted(rel); if (online) uploadThenSub(rel); tellMine() }

    /** Which state of a document's pages this is (rel -> when they were last changed, ms; 0 = never).
     *  The later one is the one both get, also when the pages were changed while there was no link. */
    fun pageVersion(rel: String) = Companion.pageVersion(prefs, rel)
    private fun setPageVersion(rel: String, v: Long) = Companion.setPageVersion(prefs, rel, v)
    fun localPdfChanged(rel: String) {
        setPageVersion(rel, System.currentTimeMillis())
        undeleted(rel)
        if (online) uploadThenSub(rel)
    }

    /** A HWP / HWPX file -> the PDF that is shown for it. A computer with the Hancom word processor does
     *  it (the laptop; the home computer is asked too). Done once per file; after that it opens offline. */
    fun convertHwp(f: File, cb: (Boolean) -> Unit) {
        val all = (listOfNotNull(base) + routes()).distinct()
        if (all.isEmpty()) { act.toast("HWP를 열려면 먼저 컴퓨터 연결을 설정해 주세요."); cb(false); return }
        act.toast("HWP를 여는 중… 컴퓨터의 한글로 쪽을 만들고 있어요")
        Thread {
            var ok = false
            var msg = "HWP는 처음 열 때 한글이 설치된 노트북이 켜져 있어야 해요. 노트북과 연결된 뒤 다시 열어 주세요."
            try {
                val client = http.newBuilder().readTimeout(200, TimeUnit.SECONDS).writeTimeout(200, TimeUnit.SECONDS).callTimeout(260, TimeUnit.SECONDS).pingInterval(0, TimeUnit.SECONDS).build()
                val body = f.readBytes()
                for (b in all) {
                    var final = false
                    try {
                        val req = Request.Builder().url("$b/api/hwp/convert?name=${enc(f.name)}&k=${enc(token())}")
                            .post(body.toRequestBody("application/octet-stream".toMediaType())).build()
                        client.newCall(req).execute().use { r ->
                            if (r.isSuccessful) {
                                val v = store.viewFile(f); v.parentFile?.mkdirs()
                                val tmp = File(v.path + ".part")
                                tmp.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
                                ok = tmp.length() > 200 && (tmp.renameTo(v) || (v.delete() && tmp.renameTo(v)))
                            } else if (r.code == 422) {
                                val j = JSONObject(r.body!!.string())
                                if (j.optBoolean("hancom")) { msg = j.optString("msg").ifEmpty { msg }; final = true }
                            }
                        }
                    } catch (e: Exception) { /* that computer is off: the next one */ }
                    if (ok || final) break
                }
            } catch (e: Throwable) { }
            main.post { if (!ok) act.toast(msg); cb(ok) }
        }.start()
    }

    /** The PDF in the laptop's PDF viewer, or the HWP in Hancom, that is open right now: fetched and opened here. */
    fun openLaptopCurrent() {
        val laptop = urlOf("laptop") ?: run { act.toast("노트북 주소가 설정되지 않았어요."); return }
        act.toast("노트북에 물어보는 중…")
        Thread {
            val j = try {
                http.newCall(Request.Builder().url("$laptop/api/current-for-home?hwp=1&k=${enc(token())}").build()).execute().use { r -> JSONObject(r.body!!.string()) }
            } catch (e: Exception) { null }
            if (j == null) { main.post { act.toast("노트북에 연결하지 못했어요 (꺼져 있거나 잠자는 중).") }; return@Thread }
            if (!j.optBoolean("ok")) { main.post { act.toast(j.optString("msg").ifEmpty { "노트북에 열린 문서가 없어요." }) }; return@Thread }
            if (j.optBoolean("hwp")) { fetchHwp(laptop, j.optString("id"), j.optString("name")); return@Thread }
            downloadNow(laptop, j.optString("rel"), true)
        }.start()
    }

    // ---------------------------------------------------------------------------------- incoming
    private fun onMsg(m: JSONObject, parsed: Notes? = null) {
        when (m.optString("t")) {
            "ack" -> { unacked.remove(m.optInt("n")); act.setSyncState(true, unacked.size) }
            "hello" -> android.util.Log.i("SideTab", "sync: ${m.optString("pc")} says hello (v${m.optInt("v", 1)})")
            "watch" -> { val a = m.optJSONArray("rels"); watched = (0 until (a?.length() ?: 0)).map { a!!.optString(it) }.toSet() }
            "live" -> act.remoteLive(m)
            "meta" -> if (leads) m.optJSONObject("m")?.let { Meta.merge(it) }
            "op" -> {
                val rel = m.optString("rel"); val op = Op.fromJson(m.optJSONObject("op") ?: return) ?: return
                val d = act.doc
                if (d != null && d.rel == rel) { d.applyRemote(op); fetchImages(rel, op) }
                else if (act.openingRel == rel) waiting.getOrPut(rel) { ArrayList() }.add { it.applyRemote(op); fetchImages(rel, op) }
                else if (leads && !MainActivity.openSomewhere(rel)) {
                    val f = store.file(rel)
                    if (!f.isFile) return
                    store.journal(f, op); fetchImages(rel, op)
                    // written in on the laptop for a long time: the journal is folded into the notes file
                    store.ioHandler.post { if (store.opsFile(f).length() > 800_000 && act.openingRel != rel && !MainActivity.openSomewhere(rel)) { val js = store.loadNotes(f).toText(); store.saveNotes(f) { js } } }
                    act.libraryChanged()
                }
            }
            "notes" -> {
                val rel = m.optString("rel")
                if (m.optBoolean("same")) return
                val theirs = parsed ?: return
                val st = theirs.stamp()
                val join: (OpenDoc) -> Unit = { d -> d.mergeRemote(theirs); fetchImages(rel, d.notes); settle(rel, d.notes.stamp(), st, true, d.notes.snapshot()) }
                val d = act.doc
                if (d != null && d.rel == rel) join(d)
                else if (act.openingRel == rel) waiting.getOrPut(rel) { ArrayList() }.add(join)
                else if (leads && !MainActivity.openSomewhere(rel)) mergeClosed(rel, theirs, st)
            }
            "list" -> if (leads) { onGone(m.optJSONObject("gone")) { onList(m.optJSONObject("docs") ?: JSONObject()) }; main.removeCallbacks(viewRun); main.postDelayed(viewRun, 1500) }
            "changed" -> if (leads) send(JSONObject().put("t", "list"))
            "deleted" -> untold { it.remove(m.optString("rel")) }
            "gone" -> if (leads) onGone(JSONObject().put(m.optString("rel"), m.optLong("ts", System.currentTimeMillis()))) { }
            "rename" -> if (leads) {
                val a = m.optString("rel"); val b = m.optString("to")
                act.remoteRename(a, b) { ok -> if (ok) { pageVersion(a).let { if (it > 0) { setPageVersion(b, it); setPageVersion(a, 0) } }; tellMine() } }
            }
            "noimg" -> { val b = base; val l = texts(m.optJSONArray("imgs")); if (b != null) later { sendPictures(b, m.optString("rel"), l) } }
            "pdf" -> if (leads) newPages(m.optString("rel"), m.optLong("pv"))
            "exam" -> if (leads) { val b = base; if (b != null) later { fetchExamFile(b, m.optString("rel")) } }
            "want" -> if (leads) wanted(m.optString("rel"), m.optString("what"))
            "open" -> if (leads) {
                val rel = m.optString("rel"); val pg = m.optInt("page", -1)
                if (store.file(rel).isFile) act.openRel(rel, pg) else { wantedBack(rel); base?.let { b -> later { downloadNow(b, rel, true) } } }
            }
            // "Open with > SideTab" on the laptop (a PDF or a HWP there)
            "open_laptop" -> if (m.optString("id").isNotEmpty()) fetchFromLaptop(m.optString("id"), m.optString("name"), base)
            "error" -> {
                // the computer does not have this PDF (yet): send it
                val rel = m.optString("rel")
                if (rel.isNotEmpty() && m.optString("msg") == "FileNotFoundError" && m.optString("what") in setOf("sub", "op") && rel !in deleted && store.file(rel).isFile) uploadThenSub(rel)
            }
        }
    }

    /** Work for the sync thread; quietly nothing once the client is stopped (a reply that comes in
     *  after the window closed used to crash the app here). */
    private fun later(r: () -> Unit) { if (!bg.isShutdown) try { bg.execute(r) } catch (e: java.util.concurrent.RejectedExecutionException) { } }

    /** The stamp of a closed document's notes, read from disk only when its files changed since the last
     *  look (reading every notes file of the library each time -- tens of MB -- made the pen stutter).
     *  Kept over a restart of the app. */
    private val stampFile = File(act.filesDir, "stamps.txt")
    private val stampCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, LongArray>>().apply {
        try { stampFile.forEachLine { l -> val p = l.split('\t'); if (p.size == 3) put(p[0], p[1] to p[2].split(',').map { it.toLong() }.toLongArray()) } } catch (e: Exception) { }
    }
    @Volatile private var stampsNew = false
    private fun keepStamps() { if (stampsNew) { stampsNew = false; try { stampFile.writeText(stampCache.entries.joinToString("\n") { it.key + "\t" + it.value.first + "\t" + it.value.second.joinToString(",") }) } catch (e: Exception) { } } }
    private fun localStamp(f: File): LongArray {
        val nf = store.notesFile(f); val of = store.opsFile(f)
        val sig = "${nf.length()}/${nf.lastModified()}/${of.length()}/${of.lastModified()}"
        stampCache[f.path]?.let { if (it.first == sig) return it.second }
        val st = store.loadNotes(f).stamp()
        stampCache[f.path] = sig to st; stampsNew = true
        return st
    }

    /** Documents taken out of the library on the laptop: the copies here go to the trash too (unless
     *  written in since). One that is open is closed first. */
    private fun onGone(gone: JSONObject?, then: () -> Unit) {
        gone ?: return then()
        val told = gone.keys().asSequence().map { it to gone.optLong(it) }.toList()
        if (told.isEmpty()) return then()
        // (the files are looked at on the storage thread: a few stats each, for every document the laptop
        // ever let go of, held up the pen when they ran here)
        store.ioHandler.post {
            val go = told.filter { (rel, ts) ->
                val f = store.file(rel)
                f.isFile && maxOf(f.lastModified(), store.notesFile(f).lastModified(), store.opsFile(f).lastModified()) <= ts
            }
            main.post { goneHere(go, then) }
        }
    }

    private fun goneHere(go: List<Pair<String, Long>>, then: () -> Unit) {
        if (go.isEmpty()) return then()
        for ((rel, ts) in go) {
            if (MainActivity.openSomewhere(rel)) act.toast("노트북에서 지워서 휴지통으로 옮겼어요: ${Store.title(rel)}")
            MainActivity.everywhere { it.dropTab(rel) }
            deleted[rel] = ts
        }
        saveDeleted()
        val pages = go.associate { (rel, _) -> rel to pageVersion(rel).also { if (it > 0) setPageVersion(rel, 0) } }
        // (first gone, then compared: a new document of the same name must not meet the old one's handwriting)
        val marks = go.associate { (rel, ts) -> rel to Meta.takeTest(rel, ts) }
        store.ioHandler.post { for ((rel, _) in go) store.delete(rel, marks[rel], pages[rel] ?: 0L); main.post { act.afterGone(); then(); tellMine() } }
    }

    private fun onList(docs: JSONObject) {
        val map = HashMap<String, Remote>()
        val tpls = ArrayList<Pair<String, String>>()
        for (rel in docs.keys()) {
            val o = docs.optJSONObject(rel) ?: continue
            val st = o.optJSONArray("st")
            val tpl = o.optString("tpl")
            if (tpl.isNotEmpty()) tpls.add(rel to tpl)
            map[rel] = Remote(rel, o.optLong("size"), o.optString("nh").isNotEmpty(), LongArray(4) { st?.optLong(it) ?: 0L }, o.optLong("pv"), o.optLong("ex"), texts(o.optJSONArray("imgs")), texts(o.optJSONArray("noimg")))
            // made or put back on the laptop after it was deleted here: it is another document, or wanted again
            deleted[rel]?.let { if (o.optLong("mt") * 1000 + 999 >= it) undeleted(rel) }
        }
        remote = map
        act.libraryChanged()
        if (tpls.isNotEmpty()) store.ioHandler.post { for ((rel, tpl) in tpls) { val f = store.file(rel); if (f.isFile && store.template(f).isEmpty()) store.setTemplate(f, tpl) } }
        val b = base ?: return
        later {
            val local = store.list()
            val have = local.map { it.rel }.toSet()
            val lately = System.currentTimeMillis() - 14L * 86400000
            for (it in local) {
                if (!online || base != b) return@later
                val r = map[it.rel]
                if (r == null) {
                    // not there. What was used in the last two weeks is sent by itself (once per link); the rest
                    // is listed on the laptop and goes when it is opened there, so the laptop's disk stays free
                    if (it.modified > lately && it.size < 40L * 1048576 && it.rel !in deleted && sentThisLink[it.rel] != it.file.length()) main.post { uploadThenSub(it.rel) }
                    continue
                }
                // pages changed on one side: the later state is the one both get
                val mv = pageVersion(it.rel)
                if (r.pv > mv) { main.post { newPages(it.rel, r.pv) }; continue }
                if (mv > r.pv) { main.post { uploadThenSub(it.rel) }; continue }
                if (r.exam > Exam.version(it.file)) fetchExamFile(b, it.rel)
                // pictures whose file did not get across with the notes (the link was cut, or they were made without one)
                if (r.lost.isNotEmpty()) sendPictures(b, it.rel, r.lost)
                if (r.pics.size > r.lost.size) fetchImagesNow(it.rel, r.pics - r.lost.toSet())
                if (MainActivity.openSomewhere(it.rel)) continue                    // the open one is live already
                val mine = localStamp(it.file)
                if (sameStamp(mine, r.stamp)) continue
                // (asked once per link and state: a document whose stamps never agree would be sent back and forth for ever)
                if (!askedSubs.add(it.rel + "|" + mine.joinToString(",") + "|" + r.stamp.joinToString(","))) continue
                android.util.Log.i("SideTab", "sync: notes differ for ${it.rel}: here ${mine.joinToString(",")} there ${r.stamp.joinToString(",")}")
                sendFrom(b, JSONObject().put("t", "sub").put("rel", it.rel).put("keep", false).put("have", arr(mine)))
                Thread.sleep(30)
            }
            keepStamps()
            // only there (downloaded on the laptop, notes made there): fetched
            for (r in map.values.sortedBy { it.size }) {
                if (!online || base != b) return@later
                if (r.rel in have || r.rel in deleted || r.size > 80L * 1048576) continue
                downloadNow(b, r.rel, false)
            }
            main.post { tellMine(300) }
        }
    }

    /** The laptop shows the tablet's whole library, also what is only here: what there is, told after changes. */
    private val mineRun = Runnable {
        val b = base
        if (online && b != null && leads) later {
            val o = JSONObject()
            for (it in store.list()) o.put(it.rel, JSONObject().put("size", it.size).put("mt", it.modified).put("ink", it.hasNotes && localStamp(it.file)[1] > 0)
                .put("tpl", if (it.hwp) "" else store.template(it.file)).put("exam", Exam.file(it.file).length() > 40).put("pv", pageVersion(it.rel)))
            keepStamps()
            sendFrom(b, JSONObject().put("t", "mine").put("full", true).put("docs", o))
        }
    }
    fun tellMine(ms: Long = 1500) { main.removeCallbacks(mineRun); main.postDelayed(mineRun, ms) }

    /** The laptop asks for a document (it is being opened there) or for what is known of its problems. */
    private fun wanted(rel: String, what: String) {
        val f = store.file(rel); val b = base ?: return
        if (!f.isFile) { send(JSONObject().put("t", "nofile").put("rel", rel)); return }
        if (what != "exam") { uploadThenSub(rel); return }
        later {
            val e = Exam.file(f)
            if (e.isFile && Exam.load(f) != null) try {
                http.newCall(Request.Builder().url("$b/api/sync/exam?rel=${enc(rel)}&k=${enc(token())}").put(e.readBytes().toRequestBody("application/json".toMediaType())).build()).execute().close()
            } catch (x: Exception) { }
        }
    }

    /** What the laptop knows of a test's problems now (made, corrected or taken back there). Sync thread. */
    private fun fetchExamFile(b: String, rel: String) {
        val f = store.file(rel)
        if (!f.isFile) return
        try {
            val text = http.newCall(Request.Builder().url("$b/api/sync/exam?rel=${enc(rel)}&k=${enc(token())}").build()).execute().use { r -> if (r.isSuccessful) r.body!!.string() else null } ?: return
            JSONObject(text)                  // (whole)
            Exam.file(f).apply { parentFile?.mkdirs(); writeText(text) }
            main.post { MainActivity.everywhere { if (it.doc?.rel == rel) it.examReady(false) }; act.libraryChanged() }
        } catch (e: Exception) { }
    }

    /** The pages of a document were changed on the laptop: its new PDF takes the place of the one here.
     *  (The handwriting is moved by edits that come on their own.) */
    private fun newPages(rel: String, v: Long) {
        val b = base ?: return
        val f = store.file(rel)
        if (!f.isFile || v <= pageVersion(rel)) return
        later {
            synchronized(busyRels) { if (!busyRels.add(rel)) return@later }
            val tmp = File(f.path + ".new")
            try {
                val got = http.newCall(Request.Builder().url("$b/api/sync/pdf?rel=${enc(rel)}&k=${enc(token())}").build()).execute().use { r ->
                    if (!r.isSuccessful) null else { tmp.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }; r.header("X-Pv")?.toLongOrNull() ?: v }
                }
                if (got != null && PdfPack.pageCount(tmp) > 0) main.post { act.remotePages(rel, tmp) { setPageVersion(rel, got) } } else tmp.delete()
            } catch (e: Exception) { tmp.delete() } finally { synchronized(busyRels) { busyRels.remove(rel) } }
        }
    }

    /** Notes of a document that is not open: joined on disk. */
    private fun mergeClosed(rel: String, theirs: Notes, st: LongArray) {
        val f = store.file(rel)
        if (!f.isFile) return
        // on the storage thread, in line with opening and saving documents (a merge that ran beside the
        // opening of the same document could write over what was just written in it)
        store.ioHandler.post {
            if (MainActivity.openSomewhere(rel) || act.openingRel == rel) return@post               // opened in the meantime: compared again then
            val mine = store.loadNotes(f)
            if (mine.merge(theirs)) { val js = mine.toText(); store.saveNotes(f) { js }; main.post { act.libraryChanged() } }
            settle(rel, mine.stamp(), st, false) { mine.toJson() }
            val pics = mine.strokes.values.mapNotNull { if (it.tool == "img") it.src else null }
            if (pics.isNotEmpty()) later { fetchImagesNow(rel, pics) }
        }
    }

    // ---------------------------------------------------------------------------------- files
    fun remoteOnly(localRels: Set<String>): List<Remote> = remote.values.filter { it.rel !in localRels }.sortedBy { it.rel }

    fun download(rel: String, open: Boolean) {
        val b = base
        if (!online || b == null) { act.toast("컴퓨터와 연결됐을 때 받을 수 있어요."); return }
        wantedBack(rel)
        act.toast("받는 중…")
        later { downloadNow(b, rel, open) }
    }

    /** One document from the laptop: the file (and for a HWP the PDF that is shown for it), then its notes. */
    private fun downloadNow(b: String, rel: String, open: Boolean) {
        synchronized(busyRels) { if (!busyRels.add(rel)) return }
        try {
            val f = store.file(rel)
            if (!f.isFile) {
                fun get(to: File, part: String): Long? = http.newCall(Request.Builder().url("$b/api/sync/pdf?rel=${enc(rel)}$part&k=${enc(token())}").build()).execute().use { r ->
                    if (!r.isSuccessful) { if (open && part.isEmpty()) main.post { act.toast("받지 못했어요 (${r.code}).") }; return@use null }
                    to.parentFile?.mkdirs()
                    val tmp = File(to.path + ".part")
                    tmp.outputStream().use { out -> r.body!!.byteStream().copyTo(out) }
                    if (tmp.renameTo(to)) r.header("X-Pv")?.toLongOrNull() ?: 0L else null
                }
                if (Store.isHwpName(rel)) try { get(store.viewFile(f), "&part=view") } catch (e: java.io.InterruptedIOException) { }     // (made anew on opening, if it did not come)
                val v = get(f, "") ?: return
                setPageVersion(rel, v)
                if (base == b) sentThisLink[rel] = f.length()             // (it came from there: nothing to send back)
                if ((remote[rel]?.exam ?: 0L) > 0) fetchExamFile(b, rel)
            }
            main.post {
                if (open) act.openRel(rel, 0)
                else { send(JSONObject().put("t", "sub").put("rel", rel).put("keep", false)); act.libraryChanged() }
                tellMine()
            }
        } catch (e: Exception) {
            if (open) main.post { act.toast("받지 못했어요. 연결을 확인해 주세요.") }
        } finally { synchronized(busyRels) { busyRels.remove(rel) } }
    }

    private fun uploadThenSub(rel: String) {
        val b = base ?: return
        val f = store.file(rel)
        if (!f.isFile) return
        later {
            synchronized(busyRels) { if (!busyRels.add(rel)) return@later }
            try {
                val v = pageVersion(rel)
                fun put(from: File, part: String): JSONObject? = http.newCall(Request.Builder().url("$b/api/sync/pdf?rel=${enc(rel)}&pv=$v$part&k=${enc(token())}")
                    .put(from.asRequestBody("application/octet-stream".toMediaType())).build()).execute().use { r -> if (r.isSuccessful) JSONObject(r.body!!.string()) else null }
                // (the pages of a HWP go first: the laptop then need not make them again)
                if (Store.isHwpName(rel)) store.viewFile(f).let { if (it.isFile) put(it, "&part=view") }
                val j = put(f, "")
                if (j != null && j.optBoolean("newer")) main.post { send(JSONObject().put("t", "list")) }
                else if (j != null) {
                    if (base == b) sentThisLink[rel] = f.length()
                    main.post {
                        val d = act.doc?.takeIf { it.rel == rel }
                        val mine = d?.notes?.stamp(); val snap = d?.notes?.snapshot()
                        later {
                            val n = if (snap == null) store.loadNotes(f) else null
                            sendFrom(b, JSONObject().put("t", "sub").put("rel", rel).put("keep", d != null).put("have", arr(mine ?: n!!.stamp())).put("notes", snap?.invoke() ?: n!!.toJson()))
                        }
                        if (Exam.version(f) > 0) wanted(rel, "exam")
                        if (d != null) fetchExam(d)
                    }
                }
            } catch (e: Exception) { /* next list round tries again */ } finally { synchronized(busyRels) { busyRels.remove(rel) } }
        }
    }

    private fun texts(a: JSONArray?): List<String> = (0 until (a?.length() ?: 0)).map { a!!.optString(it) }

    /** Picture files of this document that the computer has not got. Sync thread. */
    private fun sendPictures(b: String, rel: String, srcs: List<String>) {
        val dir = store.imgDir(store.file(rel))
        for (src in srcs) {
            val f = File(dir, src)
            if (src.contains('/') || !f.isFile) continue
            try {
                http.newCall(Request.Builder().url("$b/api/sync/img?rel=${enc(rel)}&src=${enc(src)}&k=${enc(token())}")
                    .put(f.readBytes().toRequestBody("image/png".toMediaType())).build()).execute().close()
            } catch (e: Exception) { return }           // asked for again on the next link
        }
    }

    private fun fetchImages(rel: String, op: Op) { if (op is Op.Add) op.strokes.mapNotNull { if (it.tool == "img") it.src else null }.let { if (it.isNotEmpty()) later { fetchImagesNow(rel, it) } } }
    private fun fetchImages(rel: String, n: Notes) { val l = n.strokes.values.mapNotNull { if (it.tool == "img") it.src else null }; if (l.isNotEmpty()) later { fetchImagesNow(rel, l) } }
    private fun fetchImagesNow(rel: String, srcs: List<String>) {
        val b = base ?: return
        val dir = store.imgDir(store.file(rel))
        var got = false
        for (src in srcs.distinct()) {
            val f = File(dir, src)
            if (f.exists() || src.contains('/') || !src.endsWith(".png")) continue
            try {
                http.newCall(Request.Builder().url("$b/api/sync/img?rel=${enc(rel)}&src=${enc(src)}&k=${enc(token())}").build()).execute().use { r ->
                    if (r.isSuccessful) {
                        dir.mkdirs()
                        val tmp = File(dir, "$src.part"); tmp.writeBytes(r.body!!.bytes())
                        if (tmp.renameTo(f)) got = true                // (whole or not at all)
                    }
                }
            } catch (e: Exception) { }
        }
        // the pages that show pictures are drawn again (not the whole view opened anew: that dropped a stroke being written)
        if (got) main.post { if (act.doc?.rel == rel) act.picturesArrived() }
    }

    // ---------------------------------------------------------------------------------- requests
    val isOnline get() = online

    /** POST json to the connected computer; the answer (or null) comes back on the main thread. */
    fun post(path: String, body: JSONObject, timeoutSec: Long = 200, cb: (JSONObject?) -> Unit) {
        val b = base
        if (!online || b == null) { cb(null); return }
        val client = http.newBuilder().readTimeout(timeoutSec, TimeUnit.SECONDS).callTimeout(timeoutSec + 20, TimeUnit.SECONDS).pingInterval(0, TimeUnit.SECONDS).build()
        val req = Request.Builder().url("$b$path${if ('?' in path) "&" else "?"}k=${enc(token())}").post(body.toString().toRequestBody("application/json".toMediaType())).build()
        Thread {
            val res = try { client.newCall(req).execute().use { r -> JSONObject(r.body!!.string()) } } catch (e: Exception) { null }
            main.post { cb(res) }
        }.start()
    }

    // which document and page is on screen: a laptop window that follows the tablet goes there too
    private var lastView: Pair<String, Int>? = null
    private val viewRun = Runnable { lastView?.let { send(JSONObject().put("t", "view").put("rel", it.first).put("page", it.second)) } }
    fun viewing(rel: String, page: Int) {
        if (lastView == rel to page) return
        lastView = rel to page
        main.removeCallbacks(viewRun); main.postDelayed(viewRun, 300)
    }

    fun get(path: String, cb: (JSONObject?) -> Unit) {
        val b = base
        if (!online || b == null) { cb(null); return }
        Thread {
            val res = try { http.newCall(Request.Builder().url("$b$path${if ('?' in path) "&" else "?"}k=${enc(token())}").build()).execute().use { r -> if (r.isSuccessful) JSONObject(r.body!!.string()) else null } } catch (e: Exception) { null }
            main.post { cb(res) }
        }.start()
    }
    fun q(s: String) = enc(s)
    /** An answer that is a picture. */
    fun postRaw(path: String, body: JSONObject, cb: (ByteArray?) -> Unit) {
        val b = base
        if (!online || b == null) { cb(null); return }
        Thread {
            val res = try { http.newCall(Request.Builder().url("$b$path${if ('?' in path) "&" else "?"}k=${enc(token())}").post(body.toString().toRequestBody("application/json".toMediaType())).build()).execute().use { r -> if (r.isSuccessful) r.body!!.bytes() else null } } catch (e: Exception) { null }
            main.post { cb(res) }
        }.start()
    }
    /** What is known of a test was changed here: the laptop gets it. */
    fun examChanged(rel: String) { if (online) wanted(rel, "exam"); tellMine() }
    /** The document could not be opened after all: what came for it meanwhile is compared again later. */
    fun openFailed(rel: String) { waiting.remove(rel) }

    /** A picture the computer just made (a physics figure): into this PDF's picture folder. */
    fun fetchPicture(d: OpenDoc, src: String, cb: (Boolean) -> Unit) {
        val b = base
        if (b == null || src.contains('/') || !src.endsWith(".png")) { cb(false); return }
        Thread {
            var ok = false
            try {
                http.newCall(Request.Builder().url("$b/api/sync/img?rel=${enc(d.rel)}&src=${enc(src)}&k=${enc(token())}").build()).execute().use { r ->
                    if (r.isSuccessful) { val dir = store.imgDir(d.file); dir.mkdirs(); File(dir, src).writeBytes(r.body!!.bytes()); ok = true }
                }
            } catch (e: Exception) { }
            main.post { cb(ok) }
        }.start()
    }

    // ---------------------------------------------------------------------------------- settings
    fun configure(laptop: String?, token: String?) {
        val e = prefs.edit()
        laptop?.let { e.putString("laptop", address(it)) }; token?.let { e.putString("token", it.trim()) }
        e.remove("home")
        e.apply()
        ws?.cancel(); ws = null; online = false; tryIdx = 0
        main.removeCallbacks(reconnect); main.postDelayed(reconnect, 300)
    }

    /** What was typed as the laptop's address, made whole: "192.168.0.5:8765" is a computer on the same
     *  Wi-Fi (plain http), a bare name is its Tailscale name (https). */
    private fun address(typed: String): String {
        val t = typed.trim().trimEnd('/')
        if (t.isEmpty() || t.startsWith("http://") || t.startsWith("https://")) return t
        val host = t.substringBefore(':')
        val lan = host.all { it.isDigit() || it == '.' } || host.endsWith(".local") || ':' in t
        return (if (lan) "http://" else "https://") + t
    }

    fun settingsDialog() {
        act.dlg.form("노트북 연결", listOf(
            "노트북 주소 (노트북 앱의 설정 › 태블릿 연결에 나와요)" to (prefs.getString("laptop", "") ?: ""),
            "연결 키 (같은 곳에 나와요)" to token())) { v -> configure(v[0], v[1]) }
    }

    /** PDFs anywhere on the laptop whose name matches (the laptop's own search index). */
    fun searchLaptop(query: String, cb: (List<JSONObject>) -> Unit) {
        get("/api/search?hwp=1&q=" + enc(query)) { j ->
            val a = j?.optJSONArray("items")
            cb(if (a == null) emptyList() else (0 until minOf(a.length(), 30)).mapNotNull { a.optJSONObject(it) })
        }
    }

    /** A HWP on the laptop (found there by id): copied into 노트/ and opened. Not on the main thread.
     *  The same file fetched again (same name, same bytes) opens the copy already here; a changed one
     *  replaces it (its view PDF is made again), unless something was written on it: then it comes as a
     *  document of its own. */
    private fun fetchHwp(b: String, id: String, name: String) {
        var f: File? = null
        try {
            http.newCall(Request.Builder().url("$b/api/hwp/file?id=${enc(id)}&k=${enc(token())}").build()).execute().use { r ->
                if (r.isSuccessful) {
                    val bytes = r.body!!.bytes()
                    val same = File(File(store.root, Store.NOTES), name)
                    if (same.isFile && !same.readBytes().contentEquals(bytes)) {
                        if (act.doc?.rel == store.rel(same) || store.loadNotes(same).strokes.isNotEmpty()) f = store.uniqueFile(Store.NOTES, name).also { it.writeBytes(bytes) }
                        else { store.viewFile(same).delete(); same.writeBytes(bytes); f = same }
                    } else if (same.isFile) f = same
                    else f = store.uniqueFile(Store.NOTES, name).also { it.writeBytes(bytes) }
                }
            }
        } catch (e: Exception) { }
        main.post {
            val g = f
            if (g == null) act.toast("가져오지 못했어요.")
            else { setOrigin(store.rel(g), "laptop", id); act.openRel(store.rel(g), 0) }
        }
    }

    /** One of those (or a file sent with "태블릿에서 열기" on a computer): that computer (`from`; else the
     *  connected one) makes it available, then it is fetched from there and opened. */
    fun fetchFromLaptop(id: String, name: String = "", from: String? = null) {
        val b = from ?: base ?: run { act.toast("컴퓨터와 연결됐을 때 가져올 수 있어요."); return }
        android.util.Log.i("SideTab", "sync: the laptop sends $name")
        act.toast("노트북에서 가져오는 중…")
        if (Store.isHwpName(name)) { Thread { fetchHwp(b, id, name) }.start(); return }
        Thread {
            val j = try {
                http.newCall(Request.Builder().url("$b/api/want?id=${enc(id)}&k=${enc(token())}").build()).execute()
                    .use { r -> if (r.isSuccessful) JSONObject(r.body!!.string()) else null }
            } catch (e: Exception) { null }
            val rel = j?.optString("rel").orEmpty()
            if (j == null || !j.optBoolean("ok") || rel.isEmpty()) { main.post { act.toast("가져오지 못했어요.") }; return@Thread }
            main.post {
                wantedBack(rel)
                if (store.file(rel).isFile) act.openRel(rel) else later { downloadNow(b, rel, true) }
            }
        }.start()
    }

    // ---------------------------------------------------------------------------------- 컴퓨터로 보내기
    /** Where a document came from (rel -> {pc, id}): a HWP fetched from a computer, and the PDF made of
     *  it. Sent back to that computer, the result goes beside the original file there. */
    private val origins: JSONObject = try { JSONObject(prefs.getString("origins", "{}")!!) } catch (e: Exception) { JSONObject() }
    private fun saveOrigins() {
        while (origins.length() > 300) origins.remove(origins.keys().next())
        prefs.edit().putString("origins", origins.toString()).apply()
    }
    private fun setOrigin(rel: String, pc: String, id: String) { origins.put(rel, JSONObject().put("pc", pc).put("id", id)); saveOrigins() }
    /** A HWP became a PDF (or a notebook was renamed): it comes from the same place. */
    fun copyOrigin(from: String, to: String) { origins.optJSONObject(from)?.let { origins.put(to, it); saveOrigins() } }
    /** "the HWP it came from", "the original PDF" or "Downloads": where a document sent to that computer lands. */
    fun sendPlace(rel: String, pc: String): String = when {
        origins.optJSONObject(rel)?.optString("pc") == pc -> "원래 HWP 파일 옆"
        pc == "laptop" && !rel.startsWith(Store.NOTES + "/") -> "원래 PDF 옆"
        else -> "다운로드 폴더"
    }

    /** Sends waiting for a computer that was off: [{rel, pc, open, ts}] */
    private val outbox: org.json.JSONArray = try { org.json.JSONArray(prefs.getString("outbox", "[]")) } catch (e: Exception) { org.json.JSONArray() }
    private fun saveOutbox() = prefs.edit().putString("outbox", outbox.toString()).apply()
    private fun keepForLater(rel: String, pc: String, open: String) {
        for (i in outbox.length() - 1 downTo 0) outbox.optJSONObject(i)?.let { if (it.optString("rel") == rel && it.optString("pc") == pc) outbox.remove(i) }
        outbox.put(JSONObject().put("rel", rel).put("pc", pc).put("open", open).put("ts", System.currentTimeMillis()))
        saveOutbox()
    }
    private fun flushOutbox(pc: String) {
        if (outbox.length() == 0) return
        val now = System.currentTimeMillis()
        val go = ArrayList<JSONObject>()
        for (i in outbox.length() - 1 downTo 0) {
            val o = outbox.optJSONObject(i) ?: continue
            if (now - o.optLong("ts") > 3 * 86400000L) outbox.remove(i)                // too old: forget it
            else if (o.optString("pc") == pc) { go.add(o); outbox.remove(i) }
        }
        saveOutbox()
        for (o in go.reversed()) if (store.file(o.optString("rel")).isFile) sendToPc(o.optString("rel"), pc, o.optString("open"))
    }

    /** The document with its handwriting drawn in, made and saved on the laptop.
     *  open = "file": opened there at once, "": only saved (and announced there). */
    fun sendToPc(rel: String, pc: String, open: String) {
        val b = urlOf(pc) ?: run { act.toast("${pcName(pc)} 주소가 설정되지 않았어요 (⋯ → 컴퓨터 연결 설정)."); return }
        val f = store.file(rel)
        if (!f.isFile || Store.isHwpName(rel)) return
        val d = act.doc?.takeIf { it.rel == rel }
        d?.saveNow()
        val notes = d?.notes?.toJson()?.toString()
        val origin = origins.optJSONObject(rel)?.takeIf { it.optString("pc") == pc }?.optString("id").orEmpty()
        act.toast("노트북으로 보내는 중…")
        Thread {
            var res: JSONObject? = null
            var err: String? = null
            var away = false
            try {
                val nj = JSONObject(notes ?: store.loadNotes(f).toJson().toString())
                val client = http.newBuilder().readTimeout(180, TimeUnit.SECONDS).writeTimeout(180, TimeUnit.SECONDS)
                    .callTimeout(240, TimeUnit.SECONDS).pingInterval(0, TimeUnit.SECONDS).build()
                fun ok(r: Response) { if (!r.isSuccessful) throw java.io.IOException("HTTP ${r.code}") }
                var skipImgs = false
                for (round in 0 until 4) {
                    val url = "$b/api/tab/send?rel=${enc(rel)}&size=${f.length()}&open=$open" +
                        (if (origin.isNotEmpty()) "&origin=${enc(origin)}" else "") + (if (skipImgs) "&skip_imgs=1" else "") + "&k=${enc(token())}"
                    val j = client.newCall(Request.Builder().url(url).post(JSONObject().put("notes", nj).toString().toRequestBody("application/json".toMediaType())).build())
                        .execute().use { r -> if (r.code == 404) null else { ok(r); JSONObject(r.body!!.string()) } }
                    if (j == null) { err = "${pcName(pc)}의 오일러 노트가 예전 버전이에요. 그 컴퓨터에서 오일러 노트를 다시 켜 주세요."; break }
                    when (j.optString("need")) {
                        "pdf" -> client.newCall(Request.Builder().url("$b/api/sync/pdf?rel=${enc(rel)}&pv=${pageVersion(rel)}&k=${enc(token())}")
                            .put(f.readBytes().toRequestBody("application/pdf".toMediaType())).build()).execute().use { ok(it) }
                        "imgs" -> {
                            var sent = 0
                            val a = j.optJSONArray("imgs")
                            for (i in 0 until (a?.length() ?: 0)) {
                                val src = a!!.optString(i)
                                val p = File(store.imgDir(f), src)
                                if (src.contains('/') || !p.isFile) continue
                                client.newCall(Request.Builder().url("$b/api/sync/img?rel=${enc(rel)}&src=${enc(src)}&k=${enc(token())}")
                                    .put(p.readBytes().toRequestBody("image/png".toMediaType())).build()).execute().use { ok(it) }
                                sent++
                            }
                            if (sent == 0) skipImgs = true          // not here either: the PDF goes without them
                        }
                        else -> { res = j; break }
                    }
                }
            } catch (e: java.io.IOException) { away = true } catch (e: Exception) { err = e.message }
            main.post {
                val r = res
                android.util.Log.i("SideTab", "send to $pc: " + (r?.toString() ?: if (away) "unreachable (kept)" else "failed: $err"))
                when {
                    r != null && r.optBoolean("ok") -> act.toast("노트북으로 보냈어요" + (if (open == "file") " · 노트북에서 열었어요" else "") + "\n" + r.optString("path"))
                    away -> { keepForLater(rel, pc, open); act.toast("노트북에 연결하지 못했어요. 노트북이 켜지면 저절로 보낼게요.") }
                    else -> act.toast(r?.optString("msg")?.ifEmpty { null } ?: err ?: "보내지 못했어요.")
                }
            }
        }.start()
    }

    companion object {
        private const val POLL_MS = 240_000L

        // of the whole app, not of one window: two windows with copies of their own wrote over each other's
        private val pv = HashMap<String, Long>()
        private var pvRead = false
        private fun readPv(prefs: android.content.SharedPreferences) {
            if (pvRead) return
            pvRead = true
            try { val o = JSONObject(prefs.getString("pv", "{}")!!); for (k in o.keys()) pv[k] = o.getLong(k) } catch (e: Exception) { }
            // (what an older version of the app noted as changed but not sent yet)
            prefs.getStringSet("pdfDirty", null)?.let { for (r in it) pv[r] = System.currentTimeMillis(); prefs.edit().remove("pdfDirty").apply() }
        }
        fun pageVersion(prefs: android.content.SharedPreferences, rel: String) = synchronized(pv) { readPv(prefs); pv[rel] ?: 0L }
        fun setPageVersion(prefs: android.content.SharedPreferences, rel: String, v: Long) = synchronized(pv) {
            readPv(prefs)
            if (v > 0) pv[rel] = v else pv.remove(rel)
            val o = JSONObject(); pv.forEach { (k, t) -> o.put(k, t) }; prefs.edit().putString("pv", o.toString()).apply()
        }
        private var gone: java.util.concurrent.ConcurrentHashMap<String, Long>? = null
        @Synchronized private fun deletedOf(prefs: android.content.SharedPreferences) = gone ?: java.util.concurrent.ConcurrentHashMap<String, Long>().also { m ->
            try { val o = JSONObject(prefs.getString("deleted", "{}")!!); for (k in o.keys()) m[k] = o.getLong(k) } catch (e: Exception) { }
            gone = m
        }
    }
}
