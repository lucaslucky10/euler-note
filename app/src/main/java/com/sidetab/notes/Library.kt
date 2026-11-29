package com.sidetab.notes

import android.graphics.Color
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
    val root = FrameLayout(act)
    private val dp = act.resources.displayMetrics.density
    private val prefs = act.getSharedPreferences("sidetab", 0)
    private val folders get() = act.folders
    private val store get() = act.store
    private val dlg get() = act.dlg

    private var nav = "docs"                 // docs | fav | recent
    var folder: String? = null               // the folder shown under "문서"; null = the top
        private set
    private var query = ""
    private var grid = prefs.getBoolean("libGrid", true)
    private var searchGen = 0
    private var animateNext = false
    private var wide = false

    private val sidebar = LinearLayout(act)
    private val sideNav = LinearLayout(act)
    private val backBtn = IconView(act, Icons.BACK, 44)
    private val title = Ui.text(act, "문서", 28f, Pal.TEXT)
    private val crumbs = Ui.text(act, "", 12.5f, Pal.MUTED)
    private val segRow = LinearLayout(act)
    private val searchField: EditText = act.dlg.field("검색")
    private val toggle = IconView(act, Icons.LIST, 44)
    private val closeBtn = IconView(act, Icons.CLOSE, 44)
    private val scroll = ScrollView(act)
    private val content = LinearLayout(act)

    val showing get() = root.visibility == View.VISIBLE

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
        val typing = Runnable { query = searchField.text.toString().trim(); animateNext = true; render() }
        searchField.setOnEditorActionListener { v, _, _ -> (act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0); true }
        searchField.addTextChangedListener(object : android.text.TextWatcher {
            override fun afterTextChanged(e: android.text.Editable?) { searchField.removeCallbacks(typing); searchField.postDelayed(typing, 260) }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })
        val newBtn = Ui.button(act, "＋  새로 만들기", Pal.ACCENT, Color.WHITE) { }
        newBtn.setOnClickListener { newMenu(newBtn) }
        head.addView(newBtn)
        toggle.setOnClickListener { grid = !grid; prefs.edit().putBoolean("libGrid", grid).apply(); animateNext = true; render() }
        head.addView(toggle, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = (4 * dp).toInt() })
        closeBtn.setOnClickListener { if (act.doc != null) act.showLibrary(false) }
        head.addView(closeBtn)
        main.addView(head, LinearLayout.LayoutParams(-1, (64 * dp).toInt()).apply { topMargin = (14 * dp).toInt() })
        main.addView(crumbs.apply { setPadding((32 * dp).toInt(), 0, (20 * dp).toInt(), (4 * dp).toInt()); isSingleLine = true; ellipsize = TextUtils.TruncateAt.START })
        segRow.apply { orientation = LinearLayout.HORIZONTAL; setPadding((24 * dp).toInt(), (4 * dp).toInt(), (20 * dp).toInt(), (6 * dp).toInt()) }
        main.addView(segRow)
        scroll.isVerticalScrollBarEnabled = false
        content.apply { orientation = LinearLayout.VERTICAL; setPadding((22 * dp).toInt(), (10 * dp).toInt(), (22 * dp).toInt(), (70 * dp).toInt()) }
        scroll.addView(content, ViewGroup.LayoutParams(-1, -2))
        main.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        // the window changed its width (turned, or put side by side): columns are counted again
        root.addOnLayoutChangeListener { _, l, _, r, _, ol, _, or2, _ -> if (r - l != or2 - ol && showing) root.post { render() } }
    }

    // ------------------------------------------------------------------------------------ show / hide
    fun show(on: Boolean) {
        if (on == showing) { if (on) render(); return }
        if (on) {
            act.doc?.saveNow()
            root.visibility = View.VISIBLE; root.alpha = 0f; root.scaleX = 1.015f; root.scaleY = 1.015f
            root.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(200).setInterpolator(Ui.EASE).withEndAction(null).start()
            animateNext = true
            render()
        } else {
            (act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(root.windowToken, 0)
            root.animate().alpha(0f).scaleX(1.015f).scaleY(1.015f).setDuration(160).setInterpolator(Ui.EASE).withEndAction { root.visibility = View.GONE }.start()
        }
    }

    /** One step back (search off, or up one folder); false when there is nothing to go back from. */
    fun back(): Boolean {
        if (query.isNotEmpty()) { searchField.setText(""); query = ""; animateNext = true; render(); return true }
        val f = folder
        if (nav == "docs" && f != null) { folder = folders.parentOf(f); animateNext = true; scroll.scrollTo(0, 0); render(); return true }
        return false
    }

    private fun go(n: String, f: String? = null) {
        nav = n; folder = f
        if (query.isNotEmpty()) { query = ""; searchField.setText("") }
        animateNext = true; scroll.scrollTo(0, 0); render()
    }

    // ------------------------------------------------------------------------------------ drawing it
    fun render() {
        if (!showing) return
        if (root.width == 0) { root.post { render() }; return }
        act.index.build()
        wide = root.width >= 900 * dp
        sidebar.visibility = if (wide) View.VISIBLE else View.GONE
        segRow.visibility = if (wide) View.GONE else View.VISIBLE
        closeBtn.visibility = if (act.doc != null) View.VISIBLE else View.GONE
        toggle.setIcon(if (grid) Icons.LIST else Icons.GRID)
        // navigation
        val navs = listOf(Triple("docs", "문서", Icons.FOLDER), Triple("fav", "즐겨찾기", Icons.STAR), Triple("recent", "최근", Icons.CLOCK))
        sideNav.removeAllViews(); segRow.removeAllViews()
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
                sideNav.addView(r, LinearLayout.LayoutParams(-1, (46 * dp).toInt()).apply { bottomMargin = (4 * dp).toInt() })
            } else {
                segRow.addView(Ui.button(act, name, if (on) Pal.SEL else Pal.CARD2, if (on) Pal.ACCENT else Pal.TEXT2) { go(k) }.apply {
                    setPadding((16 * dp).toInt(), (9 * dp).toInt(), (16 * dp).toInt(), (9 * dp).toInt())
                    layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = (8 * dp).toInt() }
                })
            }
        }
        // heading
        val f = folder
        backBtn.visibility = if (query.isEmpty() && nav == "docs" && f != null) View.VISIBLE else View.GONE
        title.text = when { query.isNotEmpty() -> "검색"; nav == "fav" -> "즐겨찾기"; nav == "recent" -> "최근"; f != null -> folders.nameOf(f); else -> "문서" }
        (title.layoutParams as LinearLayout.LayoutParams).leftMargin = ((if (backBtn.visibility == View.VISIBLE) 0 else 12) * dp).toInt()
        val par = if (query.isEmpty() && nav == "docs" && f != null) folders.parentOf(f) else null
        crumbs.visibility = if (par != null) View.VISIBLE else View.GONE
        if (par != null) crumbs.text = "문서  ›  " + par.replace("/", "  ›  ")

        if (query.isNotEmpty()) { renderSearch(); return }
        searchGen++
        val all = store.list()
        val rels = all.map { it.rel }
        val fl: List<String>; val docs: List<Store.Item>
        when (nav) {
            "fav" -> { fl = folders.favFolders(); docs = all.filter { folders.isFav(it.rel) } }
            "recent" -> { fl = emptyList(); docs = all.take(30) }
            else -> {
                fl = folders.children(f); docs = all.filter { folders.of(it.rel) == (f ?: "") }
            }
        }
        content.removeAllViews()
        if (fl.isEmpty() && docs.isEmpty()) {
            empty(when {
                nav == "fav" -> "즐겨찾기가 없어요" to "폴더나 문서를 길게 눌러 ‘즐겨찾기’를 고르면 여기에 모여요."
                nav == "recent" || f == null -> "아직 문서가 없어요" to "‘새로 만들기’로 노트를 만들거나 PDF를 가져오세요."
                else -> "빈 폴더예요" to "문서를 길게 눌러 ‘폴더로 옮기기’를 고르면 여기에 넣을 수 있어요."
            })
            return
        }
        val tiles = ArrayList<View>()
        val cellW = cellWidth()
        for (p in fl) tiles.add(if (grid) folderTile(p, rels, cellW) else folderRow(p, rels))
        for (it in docs) tiles.add(if (grid) docTile(it, cellW, nav != "docs") else docRow(it, nav != "docs"))
        place(tiles, cellW)
        animateNext = false
    }

    private val gap get() = (10 * dp).toInt()
    private fun cellWidth(): Int {
        val avail = root.width - (if (wide) (244 * dp).toInt() else 0) - (44 * dp).toInt()
        val cols = maxOf(2, ((avail + gap) / (150 * dp + gap)).toInt())
        return (avail - gap * (cols - 1)) / cols
    }

    /** Puts tiles into rows of the grid (or one under the other for the list). */
    private fun place(tiles: List<View>, cellW: Int) {
        if (!grid) { for ((i, t) in tiles.withIndex()) { content.addView(t); enter(t, i) }; return }
        val avail = root.width - (if (wide) (244 * dp).toInt() else 0) - (44 * dp).toInt()
        val cols = maxOf(1, (avail + gap) / (cellW + gap))
        var row: LinearLayout? = null
        for ((i, t) in tiles.withIndex()) {
            if (i % cols == 0) { row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }; content.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (6 * dp).toInt() }) }
            row!!.addView(t, LinearLayout.LayoutParams(cellW, -2).apply { if (i % cols != cols - 1) rightMargin = gap })
            enter(t, i)
        }
    }

    private fun enter(v: View, i: Int) {
        if (!animateNext || i > 40) return
        v.alpha = 0f; v.translationY = 14 * dp
        v.animate().alpha(1f).translationY(0f).setStartDelay(i * 13L).setDuration(260).setInterpolator(Ui.EASE).start()
    }

    private fun empty(t: Pair<String, String>) {
        val box = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_HORIZONTAL; setPadding(0, (90 * dp).toInt(), 0, 0) }
        box.addView(FolderView(act).apply { color = Pal.CARD3; fill = 0.9f }, LinearLayout.LayoutParams((120 * dp).toInt(), (100 * dp).toInt()))
        box.addView(Ui.text(act, t.first, 18f, Pal.TEXT).apply { typeface = Ui.MEDIUM; setPadding(0, (18 * dp).toInt(), 0, (8 * dp).toInt()) })
        box.addView(Ui.text(act, t.second, 14f, Pal.MUTED).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.45f) })
        content.addView(box, LinearLayout.LayoutParams(-1, -2))
        enter(box, 0); animateNext = false
    }

    private fun section(label: String) = Ui.text(act, label, 13f, Pal.MUTED).apply { typeface = Ui.MEDIUM; setPadding((8 * dp).toInt(), (22 * dp).toInt(), 0, (10 * dp).toInt()) }

    // ---- grid tiles
    private fun tile(art: View, cellW: Int, name: String, sub: String, click: () -> Unit, menu: ((View) -> Unit)?): View {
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
        if (menu != null) {
            nameRow.addView(IconView(act, Icons.DOWN, 22).apply { padDp = 5f; tint = Pal.FAINT; setOnClickListener { menu(nameRow) } })
            t.setOnLongClickListener { v -> v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); menu(nameRow); true }
        }
        t.addView(nameRow, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (8 * dp).toInt() })
        t.addView(Ui.text(act, sub, 11.5f, Pal.MUTED).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END; gravity = Gravity.CENTER }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (4 * dp).toInt() })
        return t
    }

    private fun folderArt(p: String) = FolderView(act).apply { color = folders.colorOf(p); glyph = folders.glyphOf(p); star = folders.isFavFolder(p) }
    private fun folderSub(p: String, rels: List<String>): String {
        val n = folders.count(p, rels); val sub = folders.all().count { it.startsWith("$p/") && '/' !in it.substring(p.length + 1) }
        return (if (sub > 0) "폴더 $sub · " else "") + "문서 $n"
    }
    private fun folderTile(p: String, rels: List<String>, cellW: Int) =
        tile(folderArt(p), cellW, folders.nameOf(p), folderSub(p, rels), { go("docs", p) }, { v -> folderMenu(v, p) })

    private fun thumb(it: Store.Item) = ThumbView(act).apply {
        star = folders.isFav(it.rel)
        val c = Thumbs.cached(it)
        if (c != null) setNow(c) else Thumbs.load(act, store, it) { b -> if (b != null) bitmap = b }
    }
    private fun docSub(it: Store.Item, where: Boolean): String {
        val fo = folders.of(it.rel)
        return (if (it.hwp) "HWP · " else "") + (if (where && fo.isNotEmpty()) folders.nameOf(fo) + " · " else "") + DateUtils.getRelativeTimeSpanString(it.modified)
    }
    private fun docTile(it: Store.Item, cellW: Int, where: Boolean) =
        tile(thumb(it), cellW, Store.title(it.rel), docSub(it, where), { act.openRel(it.rel) }, { v -> docMenu(v, it) })
    // ---- list rows
    private fun row(art: View?, name: String, sub: String, quiet: Boolean, menu: ((View) -> Unit)?, click: () -> Unit): View {
        val r = LinearLayout(act).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding((12 * dp).toInt(), (9 * dp).toInt(), (8 * dp).toInt(), (9 * dp).toInt())
            background = Ui.rippled(if (quiet) 0 else Pal.CARD2, 18f, act)
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (8 * dp).toInt() }
            isClickable = true
            setOnClickListener { click() }
            if (menu != null) setOnLongClickListener { v -> v.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS); menu(v); true }
        }
        r.addView(art ?: ThumbView(act).apply { remote = true }, LinearLayout.LayoutParams((52 * dp).toInt(), (52 * dp).toInt()).apply { rightMargin = (14 * dp).toInt() })
        val t = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        t.addView(Ui.text(act, name, 15.5f, Pal.TEXT).apply { typeface = Ui.MEDIUM; isSingleLine = true; ellipsize = TextUtils.TruncateAt.END })
        t.addView(Ui.text(act, sub, 12.5f, Pal.MUTED).apply { setPadding(0, (6 * dp).toInt(), 0, 0); maxLines = 2; ellipsize = TextUtils.TruncateAt.END })
        r.addView(t, LinearLayout.LayoutParams(0, -2, 1f))
        if (menu != null) r.addView(IconView(act, Icons.MORE, 40).apply { tint = Pal.MUTED; setOnClickListener { menu(r) } })
        return r
    }
    private fun folderRow(p: String, rels: List<String>) = row(folderArt(p).apply { fill = 0.96f }, folders.nameOf(p), folderSub(p, rels), false, { v -> folderMenu(v, p) }) { go("docs", p) }
    private fun docRow(it: Store.Item, where: Boolean, page: Int = -1, extra: String? = null) =
        row(thumb(it).apply { fill = 0.9f }, Store.title(it.rel), extra ?: (docSub(it, where) + " · " + sizeText(it.size) + (if (it.hasNotes) " · 필기 있음" else "")), false, { v -> docMenu(v, it) }) { act.openRel(it.rel, page) }

    private fun sizeText(n: Long) = if (n > 1048576) "%.1f MB".format(n / 1048576.0) else "${maxOf(1, n / 1024)} KB"

    // ------------------------------------------------------------------------------------ search
    /** What the search box found: names here, text inside the PDFs here, names on the whole laptop. */
    private fun renderSearch() {
        val q = query
        val g = ++searchGen
        content.removeAllViews()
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
        animateNext = false
    }

    // ------------------------------------------------------------------------------------ menus
    private fun newMenu(anchor: View) {
        val here = if (nav == "docs") folder else null
        dlg.menu(anchor, listOf(
            Dlg.Item("노트", icon = Icons.NOTE_PLUS) { act.newNoteDialog(here) },
            Dlg.Item("폴더", icon = Icons.FOLDER_PLUS) { folderDialog(null, here) },
            Dlg.Item("PDF 가져오기", icon = Icons.IMPORT) { act.pickPdf(here) },
        ))
    }

    private fun docMenu(anchor: View, it: Store.Item) {
        val rel = it.rel
        val name = Store.title(rel)
        val own = rel.startsWith(Store.NOTES + "/")
        dlg.menu(anchor, listOfNotNull(
            Dlg.Item(if (folders.isFav(rel)) "즐겨찾기 해제" else "즐겨찾기", icon = Icons.STAR) { folders.toggleFav(rel); render() },
            Dlg.Item("이름 바꾸기", icon = Icons.EDIT) {
                dlg.input("이름 바꾸기", name, "문서 이름") { n ->
                    if (n.trim() == name || n.isBlank()) return@input
                    val at = act.dropTab(rel)
                    val nr = store.rename(rel, n)
                    if (nr == null) { act.toast("그 이름은 쓸 수 없어요 (같은 이름이 이미 있어요)."); if (at >= 0) act.addTab(rel, at) }
                    else {
                        folders.rekey(rel, nr)
                        if (at >= 0) act.addTab(nr, at)
                    }
                    render()
                }
            },
            Dlg.Item("폴더로 옮기기", icon = Icons.FOLDER_MOVE) { pickFolder("어느 폴더로 옮길까요?", folders.of(rel), null) { to -> folders.move(rel, to ?: ""); render() } },
            Dlg.Item("나란히 열기 (새 창)", icon = Icons.SPLIT) { act.openBeside(rel) },
            Dlg.Item("삭제", danger = true, icon = Icons.TRASH, sep = true) {
                dlg.message("‘$name’을(를) 삭제할까요?",
                    "이 문서와 필기가 태블릿에서 지워져요. 되돌릴 수 없어요.",
                    ok = "삭제", cancel = "취소", danger = true) {
                    act.dropTab(rel)
                    if (store.delete(rel)) { folders.forget(rel); act.toast("삭제했어요.") } else act.toast("지우지 못했어요.")
                    render()
                }
            },
        ))
    }

    private fun folderMenu(anchor: View, path: String) {
        val sys = false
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
    private fun pickFolder(titleText: String, current: String, skip: String?, done: (String?) -> Unit) {
        val paths = folders.all().filter { skip == null || (it != skip && !it.startsWith("$skip/")) }
        val names = listOf("문서 (폴더 밖)") + paths.map { "      ".repeat(it.count { c -> c == '/' }) + folders.nameOf(it) }
        dlg.list(titleText, names, selected = paths.indexOf(current) + 1) { i -> done(if (i == 0) null else paths[i - 1]) }
    }

    /** New folder (path == null, made inside `parent`) or the look of an existing one: name, colour, glyph. */
    private fun folderDialog(path: String?, parent: String?) {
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
                close(); animateNext = isNew; render()
            })
        }
    }
}
