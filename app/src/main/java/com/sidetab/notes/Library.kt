package com.sidetab.notes

import android.graphics.Color
import android.graphics.RectF
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import java.io.File

/** The library: folders and PDFs as a grid (or a list), a side bar on a wide screen, search, and
 *  everything one does to a folder or a PDF (new, rename, colour, move, favourite, delete). */
class Library(private val act: MainActivity) {
    val root = Root()
    inner class Root : FrameLayout(act) {
        // (once it is on its way out, the note under it takes the pen already)
        override fun dispatchTouchEvent(e: android.view.MotionEvent): Boolean = showing && (pick.touch(e) || super.dispatchTouchEvent(e))
        /** the views in it are told that this touch is over for them */
        fun letGo() { val c = android.view.MotionEvent.obtain(0, android.os.SystemClock.uptimeMillis(), android.view.MotionEvent.ACTION_CANCEL, 0f, 0f, 0); super.dispatchTouchEvent(c); c.recycle() }
    }
    private val dp = act.resources.displayMetrics.density
    private val prefs = act.getSharedPreferences("sidetab", 0)
    private val folders get() = act.folders
    private val store get() = act.store
    private val dlg get() = act.dlg

    var nav = "docs"                         // docs | fav | recent | exam
        private set
    var folder: String? = null               // the folder shown under "문서"; null = the top
        private set
    private var query = ""
    private var grid = prefs.getBoolean("libGrid", true)
    private var searchGen = 0
    /** how the next drawing comes in: null = things slide to their new places, 0 = it fades in,
     *  1 / -1 = from the right (into a folder) / from the left (out of it) */
    private var entering: Int? = null
    private var wide = false

    private val sidebar = LinearLayout(act)
    private val sideNav = LinearLayout(act)
    private val syncText = Ui.text(act, "", 12f, Pal.MUTED)
    private val syncIcon = IconView(act, Icons.CLOUD_OFF, 34)
    val backBtn = IconView(act, Icons.BACK, 44)
    private val title = Ui.text(act, "문서", 28f, Pal.TEXT)
    private val crumbs = Ui.text(act, "", 12.5f, Pal.MUTED)
    private val segRow = LinearLayout(act)
    private val searchField: EditText = act.dlg.field("검색")
    private val toggle = IconView(act, Icons.LIST, 44)
    private val closeBtn = IconView(act, Icons.CLOSE, 44)
    val scroll = ScrollView(act)
    private val content = LinearLayout(act)

    var showing = false; private set
    private var typing = Runnable { }
    /** A folder was moved while it may be the one shown. */
    fun folderWent(from: String, to: String) { folder?.let { f -> if (f == from || f.startsWith("$from/")) folder = to + f.substring(from.length) } }
    val searching get() = query.isNotEmpty()
    /** The search field is emptied by us, not typed in. */
    private fun noQuery() { query = ""; searchField.setText(""); searchField.removeCallbacks(typing) }

    /** These documents are closed in every window. The returned function waits (on another thread) until
     *  the other windows have saved what was written in them last. */
    fun closeEverywhere(rels: List<String>): () -> Unit {
        MainActivity.everywhere { w -> for (r in rels) w.dropTab(r) }
        val others = ArrayList<java.util.concurrent.CountDownLatch>()
        MainActivity.everywhere { w -> if (w !== act) { val l = java.util.concurrent.CountDownLatch(1); if (w.store.ioHandler.post { l.countDown() }) others.add(l) } }
        return { for (l in others) l.await(4, java.util.concurrent.TimeUnit.SECONDS) }
    }
    /** one thing in the library that can be pressed, held, chosen and dragged */
    class Cell(val key: String, val view: View, val art: View, val item: Store.Item?, val folder: String?, val mark: PickMark, val sub: TextView, val menu: (View) -> Unit)
    /** tiles made before, with what they looked like: one that still looks so is used again (making the
     *  views of a hundred tiles takes a third of a second, and the library is drawn often) */
    private val made = HashMap<String, Pair<String, Cell>>()
    /** what is drawn now: "d:<rel>" and "f:<folder path>" */
    val cells = LinkedHashMap<String, Cell>()
    /** the places of the side bar ("docs", "fav", ...) */
    val navViews = HashMap<String, View>()
    val pick = LibraryPick(act, this)

    init {
        root.setBackgroundColor(Pal.BG); root.visibility = View.GONE; root.isClickable = true
        val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        root.addView(row, FrameLayout.LayoutParams(-1, -1))

        // ---- side bar (wide screens)
        sidebar.apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(Pal.SIDEBAR); setPadding((16 * dp).toInt(), (30 * dp).toInt(), (16 * dp).toInt(), (16 * dp).toInt()) }
        sidebar.addView(Ui.text(act, "오일러 노트", 25f, Pal.TEXT).apply { typeface = android.graphics.Typeface.DEFAULT_BOLD; setPadding((10 * dp).toInt(), 0, 0, (22 * dp).toInt()) })
        sideNav.orientation = LinearLayout.VERTICAL
        sidebar.addView(sideNav)
        sidebar.addView(View(act), LinearLayout.LayoutParams(-1, 0, 1f))
        val syncRow = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = Ui.rippled(0, 14f, act)
            setPadding((6 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt()); isClickable = true
            setOnClickListener { act.sync.kick(); act.toast(act.sync.statusText()) }
            setOnLongClickListener { act.sync.settingsDialog(); true }
        }
        syncIcon.isClickable = false; syncIcon.setOnTouchListener(null); syncIcon.padDp = 7f
        syncRow.addView(syncIcon); syncRow.addView(syncText.apply { setLineSpacing(0f, 1.25f); maxLines = 2 }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = (4 * dp).toInt() })
        sidebar.addView(syncRow)
        row.addView(sidebar, LinearLayout.LayoutParams((244 * dp).toInt(), -1))

        // ---- the main part
        val main = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        row.addView(main, LinearLayout.LayoutParams(0, -1, 1f))
        val head = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding((20 * dp).toInt(), 0, (14 * dp).toInt(), 0) }
        backBtn.tint = Pal.ACCENT
        backBtn.setOnClickListener { back() }
        head.addView(backBtn)
        title.apply { typeface = android.graphics.Typeface.DEFAULT_BOLD; isSingleLine = true; ellipsize = TextUtils.TruncateAt.END }
        head.addView(title, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = (8 * dp).toInt(); rightMargin = (12 * dp).toInt() })
        // search: names (also by initial consonants), the text inside the PDFs, and the whole laptop
        val searchBox = FrameLayout(act)
        searchField.apply {
            textSize = 14.5f; background = Ui.round(Pal.CARD2, 20f, act)
            setPadding((40 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH
        }
        searchBox.addView(searchField, FrameLayout.LayoutParams(-1, -2, Gravity.CENTER_VERTICAL))
        searchBox.addView(IconView(act, Icons.SEARCH, 36).apply { tint = Pal.MUTED; padDp = 9f; isClickable = false; setOnTouchListener(null) }, FrameLayout.LayoutParams(-2, -2, Gravity.CENTER_VERTICAL or Gravity.START).apply { leftMargin = (4 * dp).toInt() })
        head.addView(searchBox, LinearLayout.LayoutParams((210 * dp).toInt(), -2).apply { rightMargin = (10 * dp).toInt() })
        typing = Runnable { query = searchField.text.toString().trim(); pick.leave(); entering = 0; render() }
        searchField.setOnEditorActionListener { v, _, _ -> (act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0); true }
        searchField.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) { searchField.removeCallbacks(typing); searchField.postDelayed(typing, 260) }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        val newBtn = Ui.button(act, "＋  새로 만들기", Pal.ACCENT, Color.WHITE) { }
        newBtn.setOnClickListener { newMenu(newBtn) }
        head.addView(newBtn)
        toggle.setOnClickListener { grid = !grid; prefs.edit().putBoolean("libGrid", grid).apply(); entering = 0; render() }
        head.addView(toggle, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = (4 * dp).toInt() })
        closeBtn.setOnClickListener { if (act.doc != null) act.showLibrary(false) }
        head.addView(closeBtn)
        val heads = FrameLayout(act)
        heads.addView(head, FrameLayout.LayoutParams(-1, -1)); heads.addView(pick.head, FrameLayout.LayoutParams(-1, -1))
        main.addView(heads, LinearLayout.LayoutParams(-1, (64 * dp).toInt()).apply { topMargin = (14 * dp).toInt() })
        main.addView(crumbs.apply { setPadding((32 * dp).toInt(), 0, (20 * dp).toInt(), (4 * dp).toInt()); isSingleLine = true; ellipsize = TextUtils.TruncateAt.START })
        segRow.apply { orientation = LinearLayout.HORIZONTAL; setPadding((24 * dp).toInt(), (4 * dp).toInt(), (20 * dp).toInt(), (6 * dp).toInt()) }
        main.addView(segRow)
        scroll.isVerticalScrollBarEnabled = false
        content.apply { orientation = LinearLayout.VERTICAL; setPadding((22 * dp).toInt(), (10 * dp).toInt(), (22 * dp).toInt(), (100 * dp).toInt()); clipChildren = false; clipToPadding = false }
        scroll.addView(content, ViewGroup.LayoutParams(-1, -2))
        main.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(pick.bar, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = (22 * dp).toInt() })

        // the window changed its width (turned, or put side by side): columns are counted again
        root.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or2, _ -> if (r - l != or2 - ol && showing) root.post { render() } }
    }

    // ------------------------------------------------------------------------------------ show / hide
    private var flight: Motion.Run? = null
    private var showGen = 0
    /** the note as it looked when it was left (it grows back from that picture), and what it was */
    private var leftAs: Pair<String, android.graphics.Bitmap>? = null
    private fun look(rel: String?, p: RectF) = "$rel ${act.view.cur} ${p.width().toInt()}x${p.height().toInt()}"
    /** drawings asked for while something moves wait until it has arrived */
    private var still = 0
    private var again = false
    fun freeze() { still++ }
    fun thaw() { still = maxOf(0, still - 1); if (still == 0 && again) { again = false; render() } }

    /** The library comes: the page that was written on shrinks into its place in it. It goes: the document
     *  grows out of its place. (When that place is not in view, one simply fades into the other.) */
    fun show(on: Boolean) {
        if (on == showing) { if (on) render(); return }
        flight?.finish(); flight = null
        val g = ++showGen
        showing = on
        val rel = act.doc?.rel
        if (on) {
            act.doc?.saveNow()
            root.visibility = View.VISIBLE; root.alpha = 0f
            again = false; still = 0
            entering = null
            val paper = if (rel != null) act.view.paperOnScreen() else null
            // (asked for before the list is built: what is on the screen is copied meanwhile)
            var shot: android.graphics.Bitmap? = null; var come: (() -> Unit)? = null; var got = paper == null
            if (paper != null) act.view.snapshot(android.graphics.Rect(paper.left.toInt(), paper.top.toInt(), paper.right.toInt(), paper.bottom.toInt()), 0.5f) { b -> shot = b; got = true; come?.invoke() }
            leftAs = null
            cells.clear(); quick = true; render(); quick = false
            freeze()
            Motion.laidOut(root) {
                if (g != showGen) return@laidOut
                val f = { if (g == showGen) arrive(rel, paper, shot) }
                if (got) f() else come = f
            }
        } else {
            pick.leave(now = true)
            (act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(root.windowToken, 0)
            depart(rel)
        }
    }

    /** the tile of a document, or the folder in view that holds it; null when neither is on the screen */
    private fun placeOf(rel: String?, reveal: Boolean): Cell? {
        if (rel == null) return null
        val f = folders.of(rel)
        val c = cells["d:$rel"] ?: cells.values.firstOrNull { it.folder != null && (f == it.folder || f.startsWith(it.folder + "/")) } ?: return null
        val r = Motion.rectIn(c.view, scroll)
        if (r.top >= 0 && r.bottom <= scroll.height) return c
        if (!reveal) return if (r.bottom > scroll.height * 0.1f && r.top < scroll.height * 0.9f) c else null
        scroll.scrollBy(0, (r.centerY() - scroll.height / 2f).toInt())
        return c
    }
    /** where the picture of a tile is, in the window's root */
    fun artRect(c: Cell): RectF = Motion.rectIn(c.art, root).also { r -> (c.art as? ThumbView)?.let { t -> val q = t.page(); r.set(r.left + q.left, r.top + q.top, r.left + q.right, r.top + q.bottom) } }

    private fun paperRect(p: RectF): RectF { val v = act.view; val a = IntArray(2); val b = IntArray(2); v.getLocationInWindow(a); root.getLocationInWindow(b); return RectF(p).apply { offset((a[0] - b[0]).toFloat(), (a[1] - b[1]).toFloat()) } }

    private fun arrive(rel: String?, paper: RectF?, shot: android.graphics.Bitmap?) {
        val end = { root.setLayerType(View.LAYER_TYPE_NONE, null); flight = null; thaw(); afterSave() }
        root.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        if (paper == null || shot == null) { flight = Motion.run(130, end = end) { t -> root.alpha = t }; return }
        leftAs = look(rel, paper) to shot
        val c = placeOf(rel, true)
        val from = paperRect(paper)
        val card = PageCard(act).apply { page = shot; elevation = 1f }
        val to: RectF
        val intoFolder = c?.folder != null
        if (c == null) to = RectF(from).apply { inset(width() * 0.06f, height() * 0.06f) }
        else { to = artRect(c); if (intoFolder) to.set(to.centerX() - to.width() * 0.2f, to.centerY() - to.height() * 0.1f, to.centerX() + to.width() * 0.2f, to.centerY() + to.height() * 0.35f) else card.small = (c.art as? ThumbView)?.bitmap }
        val host = root.parent as FrameLayout
        host.addView(card, FrameLayout.LayoutParams(-1, -1))
        if (c != null && !intoFolder) c.art.alpha = 0f
        flight = Motion.run(250, end = { host.removeView(card); c?.art?.alpha = 1f; (c?.art as? FolderView)?.let { fv -> Motion.run(160) { t -> fv.open = 1f - t } }; end() }) { t ->
            root.alpha = Motion.part(t, 0f, 0.45f)
            Motion.mix(from, to, t, card.at)
            card.radius = Motion.mix(2f, 7f, t) * dp
            card.mix = Motion.part(t, 0.35f, 0.95f)
            if (c == null) card.alpha = 1f - Motion.part(t, 0.2f, 1f)
            else if (intoFolder) { card.alpha = 1f - Motion.part(t, 0.8f, 1f); (c.art as? FolderView)?.open = Motion.part(t, 0.3f, 0.8f) }
            card.invalidate()
        }
    }

    private fun depart(rel: String?) {
        val g = showGen
        freeze()
        root.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        val c = placeOf(rel, false)
        val paper = act.view.paperOnScreen()
        val end = { root.visibility = View.GONE; root.alpha = 1f; root.setLayerType(View.LAYER_TYPE_NONE, null); flight = null; thaw() }
        val pic = (c?.art as? ThumbView)?.bitmap
        if (c == null || pic == null || paper == null || g != showGen) { flight = Motion.run(130, end = end) { t -> root.alpha = 1f - t }; return }
        val from = artRect(c); val to = paperRect(paper)
        val card = PageCard(act).apply { small = pic; mix = 1f; elevation = 1f; page = leftAs?.takeIf { it.first == look(rel, paper) }?.second }
        val host = root.parent as FrameLayout
        host.addView(card, FrameLayout.LayoutParams(-1, -1))
        c.art.alpha = 0f
        flight = Motion.run(250, end = { host.removeView(card); c.art.alpha = 1f; end() }) { t ->
            // the library stays behind it until it is nearly full size: two copies of a page never show at once
            root.alpha = 1f - Motion.part(t, 0.72f, 0.97f)
            card.mix = 1f - Motion.part(t, 0.3f, 0.8f)
            Motion.mix(from, to, t, card.at)
            card.radius = Motion.mix(7f, 2f, t) * dp
            card.alpha = 1f - Motion.part(t, 0.98f, 1f)
            card.invalidate()
        }
    }
    /** the note just left is being saved on the storage thread: then its picture and its time are new */
    private fun afterSave() {
        store.ioHandler.post { val now = stamp(store.list()); act.runOnUiThread { if (showing && now != drawnStamp) render() } }
    }
    private var listed: List<Store.Item>? = null
    private var quick = false
    private var drawnStamp = 0L
    private fun stamp(l: List<Store.Item>): Long { var h = 0L; for (it in l) h = h * 31 + it.rel.hashCode() + it.modified; return h }

    /** One step back (search off, or up one folder); false when there is nothing to go back from. */
    fun back(): Boolean {
        if (pick.on) { pick.leave(); return true }
        if (query.isNotEmpty()) { noQuery(); entering = 0; render(); return true }
        val f = folder
        if (nav == "docs" && f != null) { folder = folders.parentOf(f); entering = -1; scroll.scrollTo(0, 0); render(); return true }
        return false
    }

    fun go(n: String, f: String? = null) {
        if (!pick.dragging) pick.leave(now = true)
        val old = folder
        entering = if (n != "docs" || nav != "docs" || f == old) 0 else if (f != null && (old == null || f.startsWith("$old/"))) 1 else -1
        nav = n; folder = f
        if (query.isNotEmpty()) noQuery()
        scroll.scrollTo(0, 0); render()
    }

    // ------------------------------------------------------------------------------------ drawing it
    fun render() {
        if (!showing) return
        if (still > 0) { again = true; return }
        if (width == 0) { root.post { render() }; return }
        val t0 = android.os.SystemClock.elapsedRealtime()
        val inNow = entering; entering = null
        moving?.cancel(); moving = null
        val before = if (inNow == null && shownAs == drawnAs()) places() else emptyMap()
        content.alpha = 1f; content.translationX = 0f
        act.index.build()
        wide = width >= 900 * dp
        sidebar.visibility = if (wide) View.VISIBLE else View.GONE
        segRow.visibility = if (wide) View.GONE else View.VISIBLE
        closeBtn.visibility = if (act.doc != null) View.VISIBLE else View.GONE
        toggle.setIcon(if (grid) Icons.LIST else Icons.GRID)
        // navigation
        // (coming from a note, what was there the last time is drawn at once; what changed since follows)
        val all = (if (quick) listed else null) ?: store.list()
        listed = all
        val t1 = android.os.SystemClock.elapsedRealtime()
        drawnStamp = stamp(all)
        val exams = all.filter { it.exam }.map { it.rel }.toSet()
        if (nav == "exam" && exams.isEmpty()) nav = "docs"
        val navs = listOfNotNull(Triple("docs", "문서", Icons.FOLDER), Triple("recent", "최근", Icons.CLOCK), Triple("fav", "즐겨찾기", Icons.STAR), if (exams.isNotEmpty()) Triple("exam", "모의고사", Icons.EXAM) else null)
        sideNav.removeAllViews(); segRow.removeAllViews(); navViews.clear()
        for ((k, name, icon) in navs) {
            val on = k == nav
            if (wide) {
                val r = LinearLayout(act).apply {
                    orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                    background = Ui.rippled(if (on) Pal.SEL else 0, 13f, act); isClickable = true
                    setPadding((6 * dp).toInt(), 0, (10 * dp).toInt(), 0)
                    setOnClickListener { go(k) }
                }
                r.addView(IconView(act, icon, 38).apply { tint = if (on) Pal.ACCENT else Pal.TEXT2; padDp = 9f; isClickable = false; setOnTouchListener(null) })
                r.addView(Ui.text(act, name, 15.5f, if (on) Pal.ACCENT else Pal.TEXT).apply { typeface = Ui.MEDIUM }, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = (4 * dp).toInt() })
                navViews[k] = r
                sideNav.addView(r, LinearLayout.LayoutParams(-1, (46 * dp).toInt()).apply { bottomMargin = (4 * dp).toInt() })
            } else {
                segRow.addView(Ui.button(act, name, if (on) Pal.SEL else Pal.CARD2, if (on) Pal.ACCENT else Pal.TEXT2) { go(k) }.apply {
                    setPadding((16 * dp).toInt(), (9 * dp).toInt(), (16 * dp).toInt(), (9 * dp).toInt())
                    layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = (8 * dp).toInt() }
                    navViews[k] = this
                })
            }
        }
        val st = act.sync.statusText().lineSequence().first().substringBefore(" — ")
        syncText.text = st
        syncIcon.setIcon(if (act.sync.isOnline) Icons.CLOUD else Icons.CLOUD_OFF); syncIcon.tint = if (act.sync.isOnline) Pal.GOOD else Pal.MUTED
        // heading
        val f = folder
        backBtn.visibility = if (query.isEmpty() && nav == "docs" && f != null) View.VISIBLE else View.GONE
        title.text = when { query.isNotEmpty() -> "검색"; nav == "fav" -> "즐겨찾기"; nav == "recent" -> "최근"; nav == "exam" -> "모의고사"; f != null -> folders.nameOf(f); else -> "문서" }
        (title.layoutParams as LinearLayout.LayoutParams).leftMargin = ((if (backBtn.visibility == View.VISIBLE) 0 else 12) * dp).toInt()
        val par = if (query.isEmpty() && nav == "docs" && f != null) folders.parentOf(f) else null
        crumbs.visibility = if (par != null) View.VISIBLE else View.GONE
        if (par != null) crumbs.text = "문서  ›  " + par.replace("/", "  ›  ")

        shownAs = drawnAs()
        if (made.size > cells.size + 220) made.keys.retainAll(cells.keys)         // (each holds a picture)
        if (query.isNotEmpty()) { renderSearch(); arrange(before, inNow); return }
        searchGen++
        val rels = all.map { it.rel }
        val fl: List<String>; val docs: List<Store.Item>; var remote: List<SyncClient.Remote> = emptyList()
        when (nav) {
            "fav" -> { fl = folders.favFolders(); docs = all.filter { folders.isFav(it.rel) } }
            "recent" -> { fl = emptyList(); docs = all.take(30) }
            "exam" -> { fl = emptyList(); docs = all.filter { it.rel in exams } }
            else -> {
                fl = folders.children(f); docs = all.filter { folders.of(it.rel) == (f ?: "") }
                if (f == Folders.LAPTOP) remote = act.sync.remoteOnly(rels.toSet())
            }
        }
        content.removeAllViews(); cells.clear()
        if (fl.isEmpty() && docs.isEmpty() && remote.isEmpty()) {
            empty(when {
                nav == "fav" -> "즐겨찾기가 없어요" to "폴더나 문서를 꾹 눌러 ‘즐겨찾기’를 고르거나 여기로 끌어다 놓으면 모여요."
                nav == "recent" || f == null -> "아직 문서가 없어요" to "‘새로 만들기’로 노트를 만들거나 PDF를 가져오세요.\n컴퓨터와 연결되면 노트북의 PDF가 ‘노트북’ 폴더에 나타나요."
                else -> "빈 폴더예요" to "문서를 꾹 눌러 끌어다 놓으면 폴더에 넣을 수 있어요."
            })
            pick.drawn(); arrange(emptyMap(), inNow ?: if (before.isEmpty()) null else 0)
            return
        }
        val tiles = ArrayList<View>()
        val cellW = cellWidth()
        for (p in fl) tiles.add(if (grid) folderTile(p, rels, cellW) else folderRow(p, rels))
        for (it in docs) tiles.add(if (grid) docTile(it, cellW, nav != "docs") else docRow(it, nav != "docs"))
        place(tiles, cellW)
        if (remote.isNotEmpty()) {
            content.addView(section("노트북에 있는 PDF · 누르면 받아서 열어요"))
            val more = ArrayList<View>()
            for (r in remote) more.add(if (grid) remoteTile(r, cellW) else row(null, Store.title(r.rel), sizeText(r.size) + (if (r.notes) " · 필기 있음" else ""), true, null) { act.sync.download(r.rel, open = true) })
            place(more, cellW)
        }
        pick.drawn()
        arrange(before, inNow)
        val ms = android.os.SystemClock.elapsedRealtime() - t0
        if (ms > 40) android.util.Log.i("SideTab", "library: ${cells.size} drawn in $ms ms (files ${t1 - t0})")
    }

    /** Ahead of the first time the library is opened: what it reads from files is read, and its tiles are
     *  made, a few at a time and only while nobody touches the screen. */
    fun warm() = store.ioHandler.post {
        val all = store.list()
        val f = folder ?: ""
        act.runOnUiThread {
            if (listed == null) listed = all
            if (showing || !grid || nav != "docs") return@runOnUiThread
            val q = ArrayDeque(all.filter { d -> folders.of(d.rel) == f })
            for (it in q.take(30)) Thumbs.load(act, store, it) { }
            lateinit var step: Runnable
            step = Runnable {
                if (showing || act.isDestroyed || q.isEmpty() || width == 0) return@Runnable
                if (android.os.SystemClock.uptimeMillis() - act.touchedAt < 1500) { root.postDelayed(step, 700); return@Runnable }
                wide = width >= 900 * dp
                docTile(q.removeFirst(), cellWidth(), false)
                cells.clear()
                root.postDelayed(step, 24)
            }
            root.postDelayed(step, 400)
        }
    }

    // ---- things move to where they are now
    private var shownAs = ""
    private var moving: Motion.Run? = null
    private fun drawnAs() = "$nav|$folder|$query|$grid|$width"
    private fun places(): Map<String, RectF> = cells.mapValues { (_, c) -> Motion.rectIn(c.view, content).apply { offset(c.view.translationX, c.view.translationY) } }

    /** (that of the window: the library itself has none, or an old one, until it is shown) */
    private val width get() = (root.parent as? View)?.width ?: root.width

    /** After a drawing: what was there before slides from its old place, what is new grows in. */
    private fun arrange(before: Map<String, RectF>, inNow: Int?) {
        if (inNow != null) {
            content.alpha = 0f
            moving = Motion.run(170) { t -> content.alpha = t; content.translationX = inNow * 34 * dp * (1f - t) }
            return
        }
        if (before.isEmpty()) return
        Motion.laidOut(content) {
            class M(val v: View, val dx: Float, val dy: Float)
            val top = scroll.scrollY - scroll.height * 0.3f; val bottom = scroll.scrollY + scroll.height * 1.3f
            val ms = ArrayList<M>(); val fresh = ArrayList<View>()
            for ((k, c) in cells) {
                val r = Motion.rectIn(c.view, content); val o = before[k]
                if (o == null) { if (r.bottom > top && r.top < bottom) fresh.add(c.view); continue }
                val dx = o.left - r.left; val dy = o.top - r.top
                if ((dx != 0f || dy != 0f) && (maxOf(r.bottom, o.bottom) > top && minOf(r.top, o.top) < bottom)) ms.add(M(c.view, dx, dy))
            }
            if (ms.isEmpty() && fresh.isEmpty()) return@laidOut
            moving = Motion.run(230) { t ->
                for (m in ms) { m.v.translationX = m.dx * (1f - t); m.v.translationY = m.dy * (1f - t) }
                for (v in fresh) { v.alpha = t; v.scaleX = 0.88f + 0.12f * t; v.scaleY = v.scaleX }
            }
        }
    }

    private val gap get() = (10 * dp).toInt()
    private fun cellWidth(): Int {
        val avail = width - (if (wide) (244 * dp).toInt() else 0) - (44 * dp).toInt()
        val cols = maxOf(2, ((avail + gap) / (150 * dp + gap)).toInt())
        return (avail - gap * (cols - 1)) / cols
    }

    /** Puts tiles into rows of the grid (or one under the other for the list). */
    private fun place(tiles: List<View>, cellW: Int) {
        if (!grid) { for (t in tiles) content.addView(t); return }
        val avail = width - (if (wide) (244 * dp).toInt() else 0) - (44 * dp).toInt()
        val cols = maxOf(1, (avail + gap) / (cellW + gap))
        var row: LinearLayout? = null
        for ((i, t) in tiles.withIndex()) {
            if (i % cols == 0) { row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; clipChildren = false }; content.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (6 * dp).toInt() }) }
            row!!.addView(t, LinearLayout.LayoutParams(cellW, -2).apply { if (i % cols != cols - 1) rightMargin = gap })
        }
    }

    private fun empty(t: Pair<String, String>) {
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, (90 * dp).toInt(), 0, 0) }
        box.addView(FolderView(act).apply { color = Pal.CARD3; fill = 0.9f }, LinearLayout.LayoutParams((120 * dp).toInt(), (100 * dp).toInt()))
        box.addView(Ui.text(act, t.first, 18f, Pal.TEXT).apply { typeface = Ui.MEDIUM; gravity = Gravity.CENTER; setPadding(0, (18 * dp).toInt(), 0, (8 * dp).toInt()) })
        box.addView(Ui.text(act, t.second, 14f, Pal.MUTED).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.45f) })
        content.addView(box, LinearLayout.LayoutParams(-1, -2))
    }

    private fun section(label: String) = Ui.text(act, label, 13f, Pal.MUTED).apply { typeface = Ui.MEDIUM; setPadding((8 * dp).toInt(), (22 * dp).toInt(), 0, (10 * dp).toInt()) }

    private fun again(key: String, looks: String, sub: String, fresh: () -> View): View {
        val l = "$looks|$grid|${cellWidth()}|${query.isNotEmpty()}"
        val old = made[key]
        if (old != null && old.first == l && !cells.containsKey(key)) {
            val c = old.second; val v = c.view
            (v.parent as? ViewGroup)?.removeView(v)
            v.alpha = 1f; v.translationX = 0f; v.translationY = 0f; v.scaleX = 1f; v.scaleY = 1f; c.art.alpha = 1f
            c.mark.set(false, false, true)
            if (c.sub.text.toString() != sub) c.sub.text = sub
            cells[key] = c
            return v
        }
        val had = cells.containsKey(key)
        val v = fresh()
        if (!had) cells[key]?.let { made[key] = l to it }
        return v
    }

    /** a tile or a row that can be chosen and dragged (the same document found twice: only the first) */
    private fun cell(v: View, art: View, item: Store.Item?, folder: String?, sub: TextView, menu: (View) -> Unit, click: () -> Unit) {
        val key = if (item != null) "d:${item.rel}" else "f:$folder"
        if (cells.containsKey(key)) { v.setOnLongClickListener { menu(v); true }; return }
        val c = Cell(key, v, art, item, folder, PickMark(art, !grid || query.isNotEmpty()), sub, menu)
        cells[key] = c
        v.foreground = c.mark
        v.setOnClickListener { if (pick.on) pick.toggle(c) else click() }
        v.setOnLongClickListener { pick.hold(c); true }
    }

    // ---- grid tiles
    private fun tile(art: View, cellW: Int, name: String, sub: String, click: () -> Unit, item: Store.Item? = null, folder: String? = null, menu: ((View) -> Unit)? = null): View {
        val t = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL
            setPadding((4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt(), (10 * dp).toInt())
            background = Ui.rippled(0, 18f, act); isClickable = true
            setOnClickListener { click() }
        }
        Ui.press(t, 0.965f)
        t.addView(art, LinearLayout.LayoutParams(-1, (cellW * 0.92f).toInt()))
        val nameRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER }
        nameRow.addView(Ui.text(act, name, 13.5f, Pal.TEXT).apply { typeface = Ui.MEDIUM; maxLines = 2; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER; setLineSpacing(0f, 1.15f); maxWidth = cellW - (36 * dp).toInt() })
        val subText = Ui.text(act, sub, 11.5f, Pal.MUTED).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER }
        if (menu != null) {
            nameRow.addView(IconView(act, Icons.DOWN, 22).apply { padDp = 5f; tint = Pal.FAINT; setOnClickListener { menu(nameRow) } })
            cell(t, art, item, folder, subText, menu, click)
        }
        t.addView(nameRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (8 * dp).toInt() })
        t.addView(subText, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (4 * dp).toInt() })
        return t
    }

    private fun folderArt(p: String) = FolderView(act).apply { color = folders.colorOf(p); glyph = if (p == Folders.LAPTOP && folders.glyphOf(p).isEmpty()) "laptop" else folders.glyphOf(p); star = folders.isFavFolder(p) }
    private fun folderSub(p: String, rels: List<String>): String {
        val n = folders.count(p, rels); val sub = folders.all().count { it.startsWith("$p/") && '/' !in it.substring(p.length + 1) }
        return (if (sub > 0) "폴더 $sub · " else "") + "문서 $n"
    }
    private fun folderLooks(p: String) = "$p|${folders.colorOf(p)}|${folders.glyphOf(p)}|${folders.isFavFolder(p)}"
    private fun folderTile(p: String, rels: List<String>, cellW: Int): View { val sub = folderSub(p, rels); return again("f:$p", folderLooks(p), sub) {
        tile(folderArt(p), cellW, folders.nameOf(p), sub, { go("docs", p) }, folder = p) { v -> folderMenu(v, p) } } }

    private fun thumb(it: Store.Item) = ThumbView(act).apply {
        star = folders.isFav(it.rel)
        val c = Thumbs.cached(it)
        if (c != null) setNow(c) else {          // (the picture it had until now stays until the new one is there)
            val old = Thumbs.older(it); if (old != null) setNow(old)
            Thumbs.load(act, store, it) { b -> if (b != null) { if (old != null) setNow(b) else bitmap = b } }
        }
    }
    private fun docSub(it: Store.Item, where: Boolean): String {
        val fo = folders.of(it.rel)
        if (nav == "exam") {
            val o = Meta.live("X:${it.rel}#").values.groupingBy { v -> v.toString() }.eachCount()
            val run = (Meta["E:${it.rel}"] as? org.json.JSONObject)?.optLong("done") == 0L
            return if (run) "시험 보는 중" else if (o.isEmpty()) "아직 안 풀었어요" else "맞음 ${o["o"] ?: 0} · 틀림 ${o["x"] ?: 0}"
        }
        return (if (it.hwp) "HWP · " else if (it.exam) "모의고사 · " else "") + (if (where && fo.isNotEmpty()) folders.nameOf(fo) + " · " else "") + DateUtils.getRelativeTimeSpanString(it.modified)
    }
    private fun docLooks(it: Store.Item) = "${it.rel}|${it.modified}|${it.size}|${it.viewSize}|${it.exam}|${folders.isFav(it.rel)}"
    private fun docTile(it: Store.Item, cellW: Int, where: Boolean): View { val sub = docSub(it, where); return again("d:${it.rel}", docLooks(it), sub) {
        tile(thumb(it), cellW, Store.title(it.rel), sub, { act.openRel(it.rel) }, item = it) { v -> docMenu(v, it) } } }
    private fun remoteTile(r: SyncClient.Remote, cellW: Int) =
        tile(ThumbView(act).apply { remote = true }, cellW, Store.title(r.rel), sizeText(r.size) + (if (r.notes) " · 필기 있음" else ""), { act.sync.download(r.rel, open = true) })

    // ---- list rows
    private fun row(art: View?, name: String, sub: String, quiet: Boolean, menu: ((View) -> Unit)?, item: Store.Item? = null, folder: String? = null, click: () -> Unit): View {
        val pic = art ?: ThumbView(act).apply { remote = true }
        val subText = Ui.text(act, sub, 12.5f, Pal.MUTED).apply { setPadding(0, (6 * dp).toInt(), 0, 0); maxLines = 2; ellipsize = TextUtils.TruncateAt.END }
        val r = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding((12 * dp).toInt(), (9 * dp).toInt(), (8 * dp).toInt(), (9 * dp).toInt())
            background = Ui.rippled(if (quiet) 0 else Pal.CARD2, 18f, act)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (8 * dp).toInt() }
            isClickable = true
            setOnClickListener { click() }
            if (menu != null) cell(this, pic, item, folder, subText, menu, click)
        }
        r.addView(pic, LinearLayout.LayoutParams((52 * dp).toInt(), (52 * dp).toInt()).apply { rightMargin = (14 * dp).toInt() })
        val t = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        t.addView(Ui.text(act, name, 15.5f, Pal.TEXT).apply { typeface = Ui.MEDIUM; isSingleLine = true; ellipsize = TextUtils.TruncateAt.END })
        t.addView(subText)
        r.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        if (menu != null) r.addView(IconView(act, Icons.MORE, 40).apply { tint = Pal.MUTED; setOnClickListener { menu(r) } })
        return r
    }
    private fun folderRow(p: String, rels: List<String>): View { val sub = folderSub(p, rels); return again("f:$p", folderLooks(p), sub) { folderRow(p, sub) } }
    private fun folderRow(p: String, sub: String) = row(folderArt(p).apply { fill = 0.96f }, folders.nameOf(p), sub, false, { v -> folderMenu(v, p) }, folder = p) { go("docs", p) }
    private fun docRow(it: Store.Item, where: Boolean, page: Int = -1, extra: String? = null) =
        row(thumb(it).apply { fill = 0.9f }, Store.title(it.rel), extra ?: (docSub(it, where) + " · " + sizeText(it.size) + (if (it.hasNotes) " · 필기 있음" else "")), false, { v -> docMenu(v, it) }, item = it) { act.openRel(it.rel, page) }

    private fun sizeText(n: Long) = if (n > 1048576) "%.1f MB".format(n / 1048576.0) else "${maxOf(1, n / 1024)} KB"

    // ------------------------------------------------------------------------------------ search
    /** What the search box found: names here, text inside the PDFs here, names on the whole laptop. */
    private fun renderSearch() {
        val q = query
        val g = ++searchGen
        content.removeAllViews(); cells.clear()
        val all = store.list()
        val byName = all.filter { TextIndex.nameMatches(Store.title(it.rel), q) }
        val nameBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val textBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val laptopBox = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        content.addView(nameBox); content.addView(textBox); content.addView(laptopBox)
        if (byName.isNotEmpty()) { nameBox.addView(section("이름이 맞는 문서  ${byName.size}")); for (it in byName.take(40)) nameBox.addView(docRow(it, true)) }
        textBox.addView(Ui.text(act, "내용에서 찾는 중…", 13f, Pal.MUTED).apply { setPadding((8 * dp).toInt(), (20 * dp).toInt(), 0, 0) })
        act.index.search(q) { hits ->
            if (g != searchGen) return@search
            textBox.removeAllViews()
            if (hits.isNotEmpty()) {
                textBox.addView(section("안에 적힌 내용에서 찾음  ${hits.size}"))
                val byRel = all.associateBy { it.rel }
                for (h in hits) byRel[h.rel]?.let { textBox.addView(docRow(it, false, h.page, "${h.page + 1}쪽 · ${h.snippet}")) }
            }
            if (byName.isEmpty() && hits.isEmpty() && laptopBox.childCount == 0) textBox.addView(Ui.text(act, "태블릿에는 ‘$q’에 맞는 문서가 없어요.", 15f, Pal.MUTED).apply { setPadding((8 * dp).toInt(), (26 * dp).toInt(), 0, 0) })
        }
        if (act.sync.isOnline && q.length >= 2) act.sync.searchLaptop(q) { items ->
            if (g != searchGen) return@searchLaptop
            val names = all.map { File(it.rel).name }.toSet()
            val fresh = items.filter { it.optString("name") !in names && !it.optBoolean("exported") }
            if (fresh.isNotEmpty()) {
                laptopBox.addView(section("노트북에서 찾음  ${fresh.size} · 누르면 가져와요"))
                for (o in fresh) {
                    val where = o.optString("folder").replace('\\', '/').split('/').takeLast(2).joinToString(" › ")
                    val id = o.optString("id")
                    laptopBox.addView(row(null, Store.title(o.optString("name")), where + " · " + sizeText(o.optLong("size")) + (if (o.optBoolean("annotated")) " · 필기 있음" else ""), true, null) { act.sync.fetchFromLaptop(id, o.optString("name")) })
                }
            }
        }
        pick.drawn()
    }

    // ------------------------------------------------------------------------------------ menus
    private fun newMenu(anchor: View) {
        val here = if (nav == "docs") folder else null
        dlg.menu(anchor, listOf(
            Dlg.Item("노트", icon = Icons.NOTE_PLUS) { act.newNoteDialog(here) },
            Dlg.Item("폴더", icon = Icons.FOLDER_PLUS) { folderDialog(null, here) },
            Dlg.Item("PDF·HWP 가져오기", icon = Icons.IMPORT) { act.pickPdf(here) },
            Dlg.Item("노트북에 열린 문서 열기", icon = Icons.LAPTOP, sep = true) { act.sync.openLaptopCurrent() },
            Dlg.Item("휴지통 (지운 문서 되살리기)", icon = Icons.TRASH) { trashDialog() },
        ))
    }

    /** The trash: documents deleted in the last 30 days, put back with a press. */
    private fun trashDialog() {
        store.ioHandler.post {
            val items = store.trashed()
            act.runOnUiThread {
                if (items.isEmpty()) { act.toast("휴지통이 비어 있어요."); return@runOnUiThread }
                val fmt = java.text.SimpleDateFormat("M월 d일 HH:mm", java.util.Locale.KOREA)
                dlg.list("휴지통 · 누르면 되살려요", items.map { Store.title(it.rel) }, items.map { fmt.format(java.util.Date(it.at)) + " 지움 · " + it.rel.substringBeforeLast('/', "") }) { i ->
                    val t = items[i]
                    store.ioHandler.post {
                        val nr = store.restore(t)
                        act.runOnUiThread {
                            if (nr == null) act.toast("되살리지 못했어요.")
                            else { act.sync.localPdfRestored(nr); act.toast("되살렸어요: ${Store.title(nr)}"); render() }
                        }
                    }
                }
            }
        }
    }

    private fun docMenu(anchor: View, it: Store.Item) {
        val rel = it.rel
        val name = Store.title(rel)
        val own = rel.startsWith(Store.NOTES + "/")
        dlg.menu(anchor, listOfNotNull(
            Dlg.Item(if (folders.isFav(rel)) "즐겨찾기 해제" else "즐겨찾기", icon = Icons.STAR) { folders.toggleFav(rel); render() },
            if (it.hwp) Dlg.Item("PDF 노트로 복사", icon = Icons.DOC) { act.hwpToPdf(rel) }
            else if (Exam.version(it.file) == 0L) Dlg.Item("모의고사로 만들기", icon = Icons.EXAM) { ExamMaker.show(act, rel) } else null,
            Dlg.Item("노트북에 PDF로 보내기", icon = Icons.LAPTOP) { act.sendToPcDialog(rel) },
            Dlg.Item("이름 바꾸기", icon = Icons.EDIT) {
                if (!own) { act.toast("노트북 폴더에 있는 PDF라 이름은 노트북에서 바꿔 주세요."); return@Item }
                dlg.input("이름 바꾸기", name, "문서 이름") { n ->
                    if (n.trim() == name || n.isBlank()) return@input
                    val at = act.dropTab(rel)
                    store.ioHandler.post {          // (after the last save of the document, closed just now)
                        val nr = store.rename(rel, n)
                        act.runOnUiThread {
                            if (nr == null) { act.toast("그 이름은 쓸 수 없어요 (같은 이름이 이미 있어요)."); if (at >= 0) act.addTab(rel, at) }
                            else {
                                folders.rekey(rel, nr)
                                act.sync.renamedLocally(rel, nr)
                                if (at >= 0) act.addTab(nr, at)
                            }
                            render()
                        }
                    }
                }
            },
            Dlg.Item("폴더로 옮기기", icon = Icons.FOLDER_MOVE) { pickFolder("어느 폴더로 옮길까요?", folders.of(rel), null) { to -> folders.move(rel, to ?: ""); render() } },
            Dlg.Item("나란히 열기 (새 창)", icon = Icons.SPLIT) { act.openBeside(rel) },
            Dlg.Item("삭제", danger = true, icon = Icons.TRASH, sep = true) {
                dlg.message("‘$name’을(를) 삭제할까요?",
                    if (own) "문서와 필기가 휴지통으로 가요. 노트북에서도 함께 지워져요.\n30일 동안 ‘새로 만들기 › 휴지통’에서 되살릴 수 있어요."
                    else "문서와 필기가 태블릿의 휴지통으로 가고, 노트북의 오일러 노트 목록에서도 빠져요.\n노트북 폴더에 있는 원본 파일은 그대로 있어요.",
                    ok = "삭제", cancel = "취소", danger = true) {
                    val saved = closeEverywhere(listOf(rel))
                    val marks = Meta.takeTest(rel); val pages = act.sync.pageVersion(rel)
                    act.sync.deleting(listOf(rel))
                    // on the storage thread, after the last save of the document (closed just now)
                    store.ioHandler.post {
                        saved()
                        val ok = store.delete(rel, marks, pages)
                        act.runOnUiThread {
                            if (ok) { folders.forget(rel); act.sync.deletedLocally(rel); act.toast("휴지통으로 옮겼어요.") } else { act.sync.stillHere(rel); act.toast("지우지 못했어요.") }
                            act.afterGone(); render()
                        }
                    }
                }
            },
        ))
    }

    private fun folderMenu(anchor: View, path: String) {
        val sys = path == Folders.LAPTOP
        val items = arrayListOf(
            Dlg.Item(if (folders.isFavFolder(path)) "즐겨찾기 해제" else "즐겨찾기", icon = Icons.STAR) { folders.toggleFavFolder(path); render() },
            Dlg.Item("색·아이콘 바꾸기", icon = Icons.PALETTE) { folderDialog(path, null) },
        )
        if (!sys) {
            items.add(Dlg.Item("이름 바꾸기", icon = Icons.EDIT) {
                dlg.input("폴더 이름", folders.nameOf(path), "폴더 이름") { n ->
                    val np = folders.rename(path, n)
                    if (np != null) { if (folder == path) folder = np; render() } else act.toast("그 이름은 쓸 수 없어요.")
                }
            })
            items.add(Dlg.Item("폴더로 옮기기", icon = Icons.FOLDER_MOVE) {
                pickFolder("어느 폴더 안으로 옮길까요?", folders.parentOf(path) ?: "", path) { to ->
                    val np = folders.moveFolder(path, to)
                    if (np == null) act.toast("그곳으로는 옮길 수 없어요 (같은 이름의 폴더가 있어요).") else { if (folder == path) folder = np; render() }
                }
            })
            items.add(Dlg.Item("폴더 삭제", danger = true, icon = Icons.TRASH, sep = true) {
                dlg.message("‘${folders.nameOf(path)}’ 폴더를 삭제할까요?", "안에 있는 폴더도 함께 없어져요.\n문서와 필기는 지워지지 않고 ‘문서’에 그대로 남아요.", ok = "삭제", cancel = "취소", danger = true) {
                    folders.remove(path)
                    val cur = folder
                    if (cur != null && (cur == path || cur.startsWith("$path/"))) folder = folders.parentOf(path)
                    render()
                }
            })
        }
        dlg.menu(anchor, items)
    }

    /** Choose a folder (or "문서" = outside any folder). `skip` = a folder that cannot be chosen (itself and what is in it). */
    private fun pickFolder(titleText: String, current: String, skip: String?, done: (String?) -> Unit) = pickFolder(titleText, current, listOfNotNull(skip), done)
    /** (the last line makes a new folder, which is then the one chosen) */
    fun pickFolder(titleText: String, current: String?, skip: List<String>, done: (String?) -> Unit) {
        val paths = folders.all().filter { p -> skip.isEmpty() || (skip.none { p == it || p.startsWith("$it/") } && p != Folders.LAPTOP && !p.startsWith(Folders.LAPTOP + "/")) }
        val names = listOf("문서 (폴더 밖)") + paths.map { "      ".repeat(it.count { c -> c == '/' }) + folders.nameOf(it) } + "＋ 새 폴더"
        dlg.list(titleText, names, selected = if (current == null) -1 else paths.indexOf(current) + 1) { i ->
            if (i == names.size - 1) folderDialog(null, if (nav == "docs" && folder != Folders.LAPTOP) folder else null) { p -> done(p) }
            else done(if (i == 0) null else paths[i - 1])
        }
    }

    /** New folder (path == null, made inside `parent`) or the look of an existing one: name, colour, glyph. */
    private fun folderDialog(path: String?, parent: String?, made: ((String) -> Unit)? = null) {
        val isNew = path == null
        var color = if (isNew) android.graphics.Color.parseColor(Folders.DEFAULT_COLORS[(System.currentTimeMillis() % Folders.DEFAULT_COLORS.size).toInt()]) else folders.colorOf(path!!)
        var glyph = if (isNew) "" else folders.glyphOf(path!!)
        dlg.card(if (isNew) "새 폴더" else "폴더 꾸미기", 430, typing = false) { c, close ->
            val preview = FolderView(act).apply { this.color = color; this.glyph = glyph; fill = 0.92f }
            c.addView(preview, LinearLayout.LayoutParams((132 * dp).toInt(), (104 * dp).toInt()).apply { gravity = Gravity.CENTER_HORIZONTAL; bottomMargin = (12 * dp).toInt() })
            var name: EditText? = null
            if (isNew) {
                name = dlg.field("폴더 이름")
                name.imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
                name.setOnEditorActionListener { v, _, _ -> (act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0); v.clearFocus(); true }
            }
            if (isNew) { c.addView(name, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (12 * dp).toInt() }) }
            // glyphs
            val gRow = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
            val gViews = ArrayList<Pair<String, View>>()
            fun markGlyphs() { for ((k, v) in gViews) v.background = Ui.round(if (k == glyph) Pal.SEL else Pal.CARD2, 12f, act) }
            for ((k, data) in Icons.FOLDER_GLYPHS) {
                val v: View = if (k.isEmpty()) Ui.text(act, "없음", 11.5f, Pal.MUTED).apply { gravity = Gravity.CENTER; isClickable = true }
                else IconView(act, data, 40).apply { padDp = 10f }
                v.setOnClickListener { glyph = k; preview.glyph = k; markGlyphs() }
                gViews.add(k to v)
                gRow.addView(v, LinearLayout.LayoutParams((40 * dp).toInt(), (40 * dp).toInt()).apply { rightMargin = (6 * dp).toInt() })
            }
            markGlyphs()
            c.addView(HorizontalScrollView(act).apply { isHorizontalScrollBarEnabled = false; addView(gRow) }, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (14 * dp).toInt() })
            val picker = ColorPicker(act, color) { col -> color = col; preview.color = col }
            c.addView(picker, LinearLayout.LayoutParams(-1, -2))
            dlg.buttons(c, dlg.pill("취소", false) { close() }, dlg.pill(if (isNew) "만들기" else "완료", true) {
                var p = path
                if (isNew) {
                    p = folders.add(parent, name!!.text.toString().ifBlank { "새 폴더" })
                    if (p == null) { act.toast("그 이름의 폴더가 이미 있어요."); return@pill }
                }
                picker.commit()
                folders.setColor(p!!, ColorPicker.hex(color)); folders.setGlyph(p, glyph)
                close(); render(); if (isNew) made?.invoke(p)
            })
        }
    }
}
