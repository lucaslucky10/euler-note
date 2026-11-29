package com.sidetab.notes

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.graphics.RectF
import android.net.Uri
import android.os.Bundle
import android.text.TextUtils
import android.text.format.DateUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import java.io.File

/** The second window ("나란히 열기"): the same app with its own tabs, in a task of its own. */
class SecondWindow : MainActivity()

/** The page view, or two of them next to each other (above each other in an upright window). */
class SplitLayout(ctx: android.content.Context) : LinearLayout(ctx) {
    var divider: View? = null
    override fun onMeasure(w: Int, h: Int) {
        val wide = MeasureSpec.getSize(w) >= MeasureSpec.getSize(h)
        val o = if (wide) HORIZONTAL else VERTICAL
        if (orientation != o) orientation = o
        val t = (5 * resources.displayMetrics.density).toInt()
        divider?.layoutParams?.let { lp -> lp.width = if (wide) t else -1; lp.height = if (wide) -1 else t }
        for (i in 0 until childCount) {
            val c = getChildAt(i); if (c === divider) continue
            (c.layoutParams as LayoutParams).apply { width = if (wide) 0 else -1; height = if (wide) -1 else 0; weight = 1f }
        }
        super.onMeasure(w, h)
    }
}

open class MainActivity : Activity() {
    lateinit var store: Store
    /** the page view in use: the only one, or of two side by side the one touched last */
    lateinit var view: NoteView
    private lateinit var viewA: NoteView
    private var viewB: NoteView? = null
    private lateinit var panes: SplitLayout
    private lateinit var splitBtn: IconView
    private lateinit var root: FrameLayout
    lateinit var dlg: Dlg
    lateinit var index: TextIndex
    lateinit var lib: Library
    private var importInto: String? = null       // the folder a PDF being picked goes into
    private lateinit var findBar: LinearLayout
    private lateinit var findField: android.widget.EditText
    private lateinit var findCount: TextView
    private var findHits: List<Pair<Int, RectF>> = emptyList()
    private var findAt = 0
    private lateinit var tabRow: LinearLayout
    private lateinit var pageInd: TextView
    private lateinit var colorRow: LinearLayout
    private lateinit var widthRow: LinearLayout
    private lateinit var selBar: LinearLayout
    private lateinit var selMain: LinearLayout
    private lateinit var selStyle: LinearLayout
    private lateinit var topBar: LinearLayout
    private lateinit var topLine: View
    private lateinit var fullExit: IconView
    private lateinit var pagesBtn: IconView
    lateinit var pages: PagePanel
    private var full = false
    private lateinit var regBar: LinearLayout
    private val toolBtns = HashMap<String, IconView>()
    private lateinit var undoBtn: IconView
    private lateinit var redoBtn: IconView
    private val prefs by lazy { getSharedPreferences("sidetab", MODE_PRIVATE) }
    private var tabs = ArrayList<String>()          // rels of the open PDFs
    var doc: OpenDoc? = null
    lateinit var claude: Claude
    lateinit var ai: AiPanel
    lateinit var math: MathMemo
    lateinit var graph: GraphPanel
    private var sfx = ""                 // the second window keeps its own open tabs
    private lateinit var pasteBtn: View
    lateinit var folders: Folders
    private lateinit var dropHint: TextView
    private lateinit var cropBtn: View
    lateinit var crop: CropPanel
    val pics by lazy { PictureImport(this) }
    private val dp get() = resources.displayMetrics.density

    private val penColors = listOf("#111111", "#1f4fd8", "#e03131", "#2b8a3e")
    private val hlColors = listOf("#ffd43b", "#8ce99a", "#faa2c1", "#74c0fc")
    private val penWidths = listOf(0.6f, 1.0f, 1.6f, 2.6f)
    private val hlWidths = listOf(6f, 10f, 16f)
    private val pencilColors = listOf("#333333", "#1f4fd8", "#e03131", "#2b8a3e")
    private val pencilWidths = listOf(1.0f, 1.8f, 3.0f, 4.6f)

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val night = (resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES
        Pal.use(when (prefs.getString("theme", "auto")) { "dark" -> true; "light" -> false; else -> night })
        window.decorView.setBackgroundColor(Pal.BG); window.statusBarColor = Pal.BAR; window.navigationBarColor = Pal.BAR
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        try {
            val dsp = display
            val now = dsp?.mode
            val best = dsp?.supportedModes?.filter { it.physicalWidth == now?.physicalWidth && it.physicalHeight == now?.physicalHeight }?.maxByOrNull { it.refreshRate }
            if (best != null) window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
        } catch (e: Exception) { }
        store = Store(this)
        if (this is SecondWindow) sfx = "2"
        // opened from another app (Files, a browser) inside THEIR window: hand over to our own window
        if (!isTaskRoot && (intent?.action == Intent.ACTION_VIEW || intent?.action == Intent.ACTION_SEND)) {
            val u = if (intent.action == Intent.ACTION_VIEW) intent.data else if (android.os.Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            val pic = if (pics.isImageUri(u, intent.type)) u?.let { pics.stash(it) } else null
            val f = if (pic == null) u?.let { store.importUri(it) } else null
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP).apply {
                if (f != null) putExtra("open_rel", store.rel(f))
                if (pic != null) putExtra("insert_img", pic.path)
            })
            finish(); return
        }
        view = NoteView(this)
        viewA = view
        folders = Folders(this)
        claude = Claude(this)
        math = MathMemo(this)
        view.onStroke = { s -> math.onStroke(s) }
        // the open tabs are read before the toolbar is built: building it saves the settings, tabs included
        try { tabs = ArrayList(JSONArray(prefs.getString("tabs$sfx", "[]")).let { a -> (0 until a.length()).map { a.getString(it) } }.filter { store.file(it).isFile }) } catch (e: Exception) { }
        loadPrefs()
        buildUi()
        setContentView(root)
        hideBars()
        val last = prefs.getString("open$sfx", null)
        if (!handleIntent(intent)) {
            if (last != null && store.file(last).isFile) openRel(last, prefs.getInt("page_$last", 0)) else showLibrary(true)
        }
        if (prefs.getBoolean("split$sfx", false)) { if (doc != null) root.post { if (doc != null) setSplit(true, quiet = true) } else splitWanted = true }
    }

    override fun onNewIntent(i: Intent) { super.onNewIntent(i); handleIntent(i) }
    override fun onWindowFocusChanged(has: Boolean) { super.onWindowFocusChanged(has); if (has) hideBars() }
    override fun onPause() { super.onPause(); doc?.saveNow(); savePrefs() }
    override fun onDestroy() { doc?.close(); super.onDestroy() }

    private fun hideBars() {
        window.setDecorFitsSystemWindows(false)
        window.insetsController?.let {
            it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun handleIntent(i: Intent?): Boolean {
        i ?: return false
        i.getStringExtra("open_rel")?.let { if (store.file(it).isFile) { openRel(it, 0); return true } }
        i.getStringExtra("insert_img")?.let { p -> i.removeExtra("insert_img"); if (File(p).isFile) { sharedPicture(Uri.fromFile(File(p))); return true } }
        val uri: Uri? = when (i.action) {
            Intent.ACTION_VIEW -> i.data
            Intent.ACTION_SEND -> if (android.os.Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM)
            else -> null
        }
        uri ?: return false
        if (i.action == Intent.ACTION_SEND && pics.isImageUri(uri, i.type)) { i.action = Intent.ACTION_MAIN; sharedPicture(uri); return true }
        val f = store.importUri(uri)
        if (f == null) { toast("열 수 없는 파일이에요 (PDF만 열 수 있어요)."); return false }
        openRel(store.rel(f), 0)

        return true
    }

    // ------------------------------------------------------------------------------------ documents
    fun openRel(rel: String, page: Int = -1) {
        val f = store.file(rel)
        if (!f.isFile) { toast("파일이 없어요: $rel"); tabs.remove(rel); renderTabs(); return }
        if (store.isHwp(f)) { toast("HWP 파일은 열 수 없어요. PDF로 바꿔서 가져와 주세요."); return }
        val my = ++opening
        if (doc?.rel == rel) {
            // the same document again (its file was replaced): at once, after closing it
            doc?.let { prefs.edit().putInt("page_" + it.rel, view.cur).apply(); it.close() }
            doc = null
            val d = try { OpenDoc(store, f) } catch (e: Throwable) { toast("이 PDF를 열 수 없어요 (손상됐거나 암호가 걸려 있어요)."); return }
            attach(d, rel, page)
            return
        }
        // opened on the storage thread (reading the PDF and a long notes file takes up to a second); what is
        // open stays on the screen until then
        val t0 = android.os.SystemClock.elapsedRealtime()
        store.ioHandler.post {
            val d = try { OpenDoc(store, f) } catch (e: Throwable) { null }
            runOnUiThread {
                if (my != opening || isDestroyed) { d?.close(); return@runOnUiThread }
                if (d == null) { toast("이 PDF를 열 수 없어요 (손상됐거나 암호가 걸려 있어요)."); return@runOnUiThread }
                doc?.let { prefs.edit().putInt("page_" + it.rel, view.cur).apply(); it.close() }
                attach(d, rel, page)
                android.util.Log.i("SideTab", "open: on the screen after ${android.os.SystemClock.elapsedRealtime() - t0} ms")
            }
        }
    }

    private var opening = 0
    private var splitWanted = false

    private fun attach(d: OpenDoc, rel: String, page: Int) {
        doc = d
        d.onUndoState = { undoBtn.dim = !d.canUndo; redoBtn.dim = !d.canRedo }
        undoBtn.dim = true; redoBtn.dim = true
        val pg = if (page >= 0) page else prefs.getInt("page_$rel", 0)
        view.open(d, pg)
        otherView()?.open(d, pg)
        if (rel !in tabs) tabs.add(rel)
        prefs.edit().putString("open$sfx", rel).apply()
        renderTabs(); savePrefs()
        showLibrary(false)
        pages.docChanged(d); pages.follow(pg.coerceIn(0, d.pdf.pageCount - 1))
        keepZoom?.let { z -> keepZoom = null; view.zoomTo(z[0], z[1], pg) }
        afterOpen?.let { f -> afterOpen = null; if (afterOpenRel == rel) root.post { f() } }
        if (splitWanted) { splitWanted = false; root.post { if (doc != null && viewB == null) setSplit(true, quiet = true) } }
    }

    private fun closeTab(rel: String) {
        val i = tabs.indexOf(rel); if (i < 0) return
        tabs.removeAt(i)
        if (doc?.rel == rel) {
            doc?.close(); doc = null
            if (tabs.isNotEmpty()) openRel(tabs[minOf(i, tabs.size - 1)]) else { view.open(null); otherView()?.open(null); pages.docChanged(null); prefs.edit().remove("open$sfx").apply(); showLibrary(true) }
        }
        renderTabs(); savePrefs()
    }

    private fun renderTabs() {
        tabRow.removeAllViews()
        for (rel in tabs) {
            val on = rel == doc?.rel
            val chip = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding((14 * dp).toInt(), 0, (4 * dp).toInt(), 0)
                background = Ui.rippled(if (on) Pal.CARD2 else 0, 12f, this@MainActivity)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, (34 * dp).toInt()).apply { rightMargin = (6 * dp).toInt() }
                setOnClickListener { if (!on) openRel(rel) }
                // press and hold, then drag to the right half: this PDF opens in a second window next to this one
                setOnLongClickListener { v ->
                    v.startDragAndDrop(android.content.ClipData.newPlainText("rel", rel), View.DragShadowBuilder(v), rel, 0); true
                }
            }
            chip.addView(Ui.text(this, Store.title(rel), 13.5f, if (on) Pal.TEXT else Pal.MUTED).apply { if (on) typeface = Ui.MEDIUM; maxWidth = (190 * dp).toInt(); isSingleLine = true; ellipsize = TextUtils.TruncateAt.END })
            chip.addView(IconView(this, Icons.CLOSE, 30).apply { padDp = 9.5f; tint = Pal.MUTED; setOnClickListener { closeTab(rel) } })
            tabRow.addView(chip)
            // the open document's tab is in sight (a narrow window shows two or three tabs at most)
            if (on) tabRow.post { (tabRow.parent as? HorizontalScrollView)?.let { sc -> if (chip.left < sc.scrollX || chip.right > sc.scrollX + sc.width) sc.smoothScrollTo(maxOf(0, chip.left - (12 * dp).toInt()), 0) } }
        }
    }

    // ------------------------------------------------------------------------------------ interface
    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(Pal.BG) }
        dlg = Dlg(this, root)
        graph = GraphPanel(this, root)
        crop = CropPanel(this, root)
        index = TextIndex(store)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(col, FrameLayout.LayoutParams(-1, -1))

        // ---- row 1: the library, the open PDFs as tabs, undo / redo and the rest
        topBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(Pal.BAR); setPadding((8 * dp).toInt(), 0, (8 * dp).toInt(), 0) }
        col.addView(topBar, LinearLayout.LayoutParams(-1, (50 * dp).toInt()))
        topBar.addView(IconView(this, Icons.GRID).apply { setOnClickListener { showLibrary(!lib.showing) } })
        val tabScroll = HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false }
        tabRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding((6 * dp).toInt(), 0, (8 * dp).toInt(), 0) }
        tabScroll.addView(tabRow, ViewGroup.LayoutParams(-2, -1))
        topBar.addView(tabScroll, LinearLayout.LayoutParams(0, -1, 1f))
        pagesBtn = IconView(this, Icons.PAGES).apply { setOnClickListener { showPages(!pages.showing) } }
        topBar.addView(pagesBtn)
        splitBtn = IconView(this, Icons.SPLIT).apply { setOnClickListener { setSplit(viewB == null) } }
        topBar.addView(splitBtn)
        topBar.addView(IconView(this, Icons.SEARCH).apply { setOnClickListener { showFind(findBar.visibility != View.VISIBLE) } })
        topBar.addView(IconView(this, Icons.SPARK).apply { tint = Pal.VIOLET; setOnClickListener { ai.show(!ai.showing) } })
        topBar.addView(IconView(this, Icons.FULL).apply { setOnClickListener { setFull(true) } })
        topBar.addView(IconView(this, Icons.MORE).apply { setOnClickListener { moreMenu(it) } })

        // ---- row 2: the tools, then the chosen tool's colours and widths (scrolls sideways in a narrow window)
        topLine = Ui.hline(this)
        col.addView(topLine)
        val toolBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setBackgroundColor(Pal.BAR) }
        col.addView(toolBar, LinearLayout.LayoutParams(-1, (52 * dp).toInt()))
        val bar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding((8 * dp).toInt(), 0, (6 * dp).toInt(), 0) }
        toolBar.addView(HorizontalScrollView(this).apply { isHorizontalScrollBarEnabled = false; addView(bar, ViewGroup.LayoutParams(-2, -1)) }, LinearLayout.LayoutParams(0, -1, 1f))
        val fixed = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; setPadding(0, 0, (6 * dp).toInt(), 0) }
        undoBtn = IconView(this, Icons.UNDO, 40).apply { setOnClickListener { doc?.undo() } }
        redoBtn = IconView(this, Icons.REDO, 40).apply { setOnClickListener { doc?.redo() } }
        fullExit = IconView(this, Icons.FULL_EXIT, 40).apply { visibility = View.GONE; setOnClickListener { setFull(false) } }
        fixed.addView(Ui.sep(this)); fixed.addView(undoBtn); fixed.addView(redoBtn); fixed.addView(fullExit)
        toolBar.addView(fixed, LinearLayout.LayoutParams(-2, -1))
        val tools = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        for ((name, icon) in listOf("pen" to Icons.PEN, "pencil" to Icons.PENCIL, "hl" to Icons.HL, "eraser" to Icons.ERASER,
                "laser" to Icons.LASER, "lasso" to Icons.LASSO, "ailasso" to Icons.AILASSO)) {
            val b = IconView(this, icon, 42)
            b.round = true
            b.setOnClickListener {
                if (view.tool == name && name == "eraser") view.eraserMode = if (view.eraserMode == "stroke") "area" else "stroke"
                // the pen button again: which pen; the highlighter again: straight lines or not
                if (view.tool == name && name == "pen") penMenu(b)
                if (view.tool == name && name == "hl") hlMenu(b)
                setTool(name)
            }
            toolBtns[name] = b; tools.addView(b)
        }
        bar.addView(tools, LinearLayout.LayoutParams(-2, (44 * dp).toInt()))
        bar.addView(Ui.sep(this))
        colorRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        bar.addView(colorRow)
        bar.addView(Ui.sep(this))
        widthRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        bar.addView(widthRow)
        col.addView(Ui.hline(this))

        // pages
        val stage = FrameLayout(this)
        val body = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        col.addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        pages = PagePanel(this)
        body.addView(pages.root, LinearLayout.LayoutParams(-2, -1))
        body.addView(stage, LinearLayout.LayoutParams(0, -1, 1f))
        panes = SplitLayout(this)
        panes.addView(view, LinearLayout.LayoutParams(0, -1, 1f))
        stage.addView(panes, FrameLayout.LayoutParams(-1, -1))
        pageInd = Ui.text(this, "", 13f, Color.WHITE).apply { background = Ui.round(0xB3141619.toInt(), 12f, this@MainActivity); setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt()) }
        stage.addView(pageInd, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.END).apply { rightMargin = (14 * dp).toInt(); bottomMargin = (14 * dp).toInt() })
        view.onPage = { c, n -> pageInd.text = "${c + 1} / $n" }
        pageInd.setOnClickListener { goToPageDialog() }

        // find text in this PDF
        findBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = Ui.round(Pal.POP, 26f, this@MainActivity); elevation = 10 * dp; visibility = View.GONE; setPadding((8 * dp).toInt(), (6 * dp).toInt(), (8 * dp).toInt(), (6 * dp).toInt()) }
        findField = dlg.field("이 PDF에서 찾을 글자").apply { background = null; imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH }
        findCount = Ui.text(this, "", 13f, Pal.MUTED)
        findBar.addView(findField, LinearLayout.LayoutParams((240 * dp).toInt(), -2))
        findBar.addView(findCount, LinearLayout.LayoutParams(-2, -2).apply { leftMargin = (4 * dp).toInt(); rightMargin = (4 * dp).toInt() })
        findBar.addView(Ui.button(this, "‹", 0) { findStep(-1) }.apply { textSize = 20f })
        findBar.addView(Ui.button(this, "›", 0) { findStep(1) }.apply { textSize = 20f })
        findBar.addView(IconView(this, Icons.CLOSE, 40).apply { setOnClickListener { showFind(false) } })
        stage.addView(findBar, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = (10 * dp).toInt() })
        findField.setOnEditorActionListener { _, _, _ -> runFind(); true }

        // selection bar
        selBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = Ui.round(Pal.POP, 22f, this@MainActivity); setPadding((6 * dp).toInt(), (2 * dp).toInt(), (6 * dp).toInt(), (2 * dp).toInt()); visibility = View.GONE; elevation = 10 * dp }
        selMain = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        selStyle = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; visibility = View.GONE }
        fun selBtn(label: String, fg: Int = Pal.TEXT, click: () -> Unit) = Ui.button(this, label, 0, fg) { click() }.apply { setPadding((13 * dp).toInt(), (11 * dp).toInt(), (13 * dp).toInt(), (11 * dp).toInt()) }
        selMain.addView(selBtn("잘라내기") { view.cutSelection() })
        selMain.addView(selBtn("복사") { if (view.copySelection()) toast("복사했어요 (다른 쪽·다른 PDF에도 붙여넣을 수 있어요)") })
        selMain.addView(selBtn("복제") { view.duplicateSelection() })
        cropBtn = selBtn("자르기") { val d = doc; val pic = view.selectedPicture(); if (d != null && pic != null) crop.show(d, pic) }
        selMain.addView(cropBtn)
        selMain.addView(selBtn("삭제", Pal.DANGER) { view.deleteSelection() })
        selMain.addView(Ui.sep(this))
        selMain.addView(selBtn("스타일") { selStyle.visibility = View.VISIBLE; selMain.visibility = View.GONE; placeSelBar(view.selectionRect()) })
        selStyle.addView(IconView(this, Icons.BACK, 40).apply { padDp = 11f; setOnClickListener { selStyle.visibility = View.GONE; selMain.visibility = View.VISIBLE; placeSelBar(view.selectionRect()) } })
        for (c in penColors) selStyle.addView(DotView(this, Color.parseColor(c), 22f, 38).apply { setOnClickListener { view.restyleSelection(c, 1f) } })
        selStyle.addView(DotView(this, 0, 24f, 38).apply { rainbow = true; setOnClickListener { pickColor(Color.parseColor(view.penColor)) { picked -> view.restyleSelection(ColorPicker.hex(picked), 1f) } } })
        selStyle.addView(Ui.sep(this))
        selStyle.addView(selBtn("−") { view.restyleSelection(null, 1 / 1.25f) }.apply { textSize = 18f })
        selStyle.addView(Ui.text(this, "굵기", 12.5f, Pal.MUTED))
        selStyle.addView(selBtn("+") { view.restyleSelection(null, 1.25f) }.apply { textSize = 18f })
        selBar.addView(selMain); selBar.addView(selStyle)
        stage.addView(selBar, FrameLayout.LayoutParams(-2, -2))
        view.onSelection = { r -> placeSelBar(r) }
        regBar = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = Ui.round(Pal.POP, 24f, this@MainActivity); setPadding((8 * dp).toInt(), (4 * dp).toInt(), (8 * dp).toInt(), (4 * dp).toInt()); visibility = View.GONE; elevation = 8 * dp }
        regBar.addView(Ui.button(this, "✦ Claude에게", Pal.VIOLET, Color.WHITE) { askRegion("claude") })
        regBar.addView(Ui.space(this, 6))
        regBar.addView(Ui.button(this, "그래프", 0) { askRegion("graph") })
        regBar.addView(Ui.sep(this))
        regBar.addView(Ui.button(this, "떼어 옮기기", 0) { view.regionLift(false) { ok -> if (ok) setTool("lasso") else toast("떼어내지 못했어요.") } })
        regBar.addView(Ui.button(this, "지우기", 0, Pal.DANGER) { view.regionLift(true) { } })
        regBar.addView(Ui.button(this, "닫기", 0, Pal.MUTED) { view.clearRegion() })
        stage.addView(regBar, FrameLayout.LayoutParams(-2, -2))
        view.onRegion = { r ->
            if (r == null) regBar.visibility = View.GONE else {
                regBar.visibility = View.VISIBLE
                regBar.post {
                    val x = (r.left + r.right) / 2 - regBar.width / 2; var y = r.top - regBar.height - 14 * dp
                    if (y < 4 * dp) y = r.bottom + 14 * dp
                    regBar.translationX = view.left + x.coerceIn(4 * dp, maxOf(4 * dp, view.width - regBar.width - 4 * dp)); regBar.translationY = view.top + y.coerceIn(4 * dp, maxOf(4 * dp, view.height - regBar.height - 4 * dp))
                }
            }
        }

        ai = AiPanel(this)
        stage.addView(ai.root, FrameLayout.LayoutParams((400 * dp).toInt(), -2, Gravity.END or Gravity.TOP).apply { topMargin = (10 * dp).toInt(); rightMargin = (10 * dp).toInt(); bottomMargin = (10 * dp).toInt() })


        lib = Library(this)
        root.addView(lib.root, FrameLayout.LayoutParams(-1, -1))

        // dragging a tab: where to let go for side-by-side
        dropHint = Ui.text(this, "여기에 놓으면\n나란히 열려요", 18f, Color.WHITE).apply {
            gravity = Gravity.CENTER; background = Ui.round(0xCC2B5FB5.toInt(), 28f, this@MainActivity); visibility = View.GONE; setLineSpacing(0f, 1.3f)
        }
        root.addView(dropHint, FrameLayout.LayoutParams(-1, -1).apply { setMargins((12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt(), (12 * dp).toInt()) })
        root.setOnDragListener { _, e ->
            when (e.action) {
                android.view.DragEvent.ACTION_DRAG_STARTED -> if (e.localState !is String) {
                    // from another app's window: pictures (and text) can be dropped onto the page
                    val cd = e.clipDescription
                    return@setOnDragListener doc != null && !lib.showing && cd != null && (cd.hasMimeType("image/*") || cd.hasMimeType("text/plain") || cd.hasMimeType("text/uri-list"))
                } else {
                    (dropHint.layoutParams as FrameLayout.LayoutParams).apply { leftMargin = root.width / 2 + (6 * dp).toInt() }
                    dropHint.requestLayout(); dropHint.visibility = View.VISIBLE; dropHint.alpha = 0.55f
                }
                android.view.DragEvent.ACTION_DRAG_LOCATION -> if (e.localState is String) dropHint.alpha = if (e.x > root.width / 2f) 1f else 0.55f
                android.view.DragEvent.ACTION_DROP -> {
                    val rel = e.localState as? String
                    if (rel != null) { if (e.x > root.width / 2f) openBeside(rel) }
                    else dropped(e)
                }
                android.view.DragEvent.ACTION_DRAG_ENDED -> dropHint.visibility = View.GONE
            }
            true
        }

        setTool(view.tool)
        view.onLongPress = { x, y -> pageMenu(x, y) }
        wire(viewA)
        if (prefs.getBoolean("full$sfx", false)) setFull(true)
        if (prefs.getBoolean("pages$sfx", false)) { pages.show(true); pagesBtn.on = true }
    }

    /** Something let go over the pages that was dragged out of another app. */
    private fun dropped(e: android.view.DragEvent) {
        val c = e.clipData ?: return
        requestDragAndDropPermissions(e)
        val rl = IntArray(2); root.getLocationInWindow(rl)
        var v = view
        val b = viewB
        if (b != null) {          // the pane it was dropped on
            val lb = IntArray(2); b.getLocationInWindow(lb)
            val over = e.x + rl[0] >= lb[0] && e.x + rl[0] < lb[0] + b.width && e.y + rl[1] >= lb[1] && e.y + rl[1] < lb[1] + b.height
            v = if (over) b else viewA
            activate(v)
        }
        val loc = IntArray(2); v.getLocationInWindow(loc)
        val x = (e.x + rl[0] - loc[0]).coerceIn(1f, maxOf(1f, v.width - 1f)); val y = (e.y + rl[1] - loc[1]).coerceIn(1f, maxOf(1f, v.height - 1f))
        for (k in 0 until c.itemCount) {
            val u = c.getItemAt(k).uri
            if (u != null && pics.isImageUri(u, null)) { pics.insert(u, x, y); return }
        }
        val t = (0 until c.itemCount).mapNotNull { c.getItemAt(it).text?.toString() }.joinToString("\n").trim()
        if (t.isNotEmpty()) pics.insertText(t, x, y) else toast("여기에는 그림과 글자만 놓을 수 있어요.")
    }

    // ------------------------------------------------------------------- two panes of one document
    private fun otherView(): NoteView? = if (view === viewA) viewB else viewA

    private class Cb(val st: ((Stroke) -> Unit)?, val pg: ((Int, Int) -> Unit)?, val sel: ((RectF?) -> Unit)?, val er: ((Boolean) -> Unit)?,
                     val rg: ((RectF?) -> Unit)?, val lp: ((Float, Float) -> Unit)?)
    private var cb: Cb? = null

    /** Gives a page view the toolbar's callbacks, heard only while that view is the one in use. */
    private fun wire(v: NoteView) {
        val c = cb ?: Cb(viewA.onStroke, viewA.onPage, viewA.onSelection, viewA.onPenButtonEraser, viewA.onRegion, viewA.onLongPress).also { cb = it }
        v.onStroke = { s -> if (view === v) c.st?.invoke(s) }
        v.onPage = { n, t -> if (view === v) { c.pg?.invoke(n, t); if (::pages.isInitialized) pages.follow(n) } }
        v.onSelection = { r -> if (view === v) c.sel?.invoke(r) }
        v.onPenButtonEraser = { on -> if (view === v) c.er?.invoke(on) }
        v.onRegion = { r -> if (view === v) c.rg?.invoke(r) }
        v.onLongPress = { x, y -> if (view === v) c.lp?.invoke(x, y) }
        v.onActivate = { activate(v) }
    }

    private fun activate(v: NoteView) {
        if (view === v) return
        val old = view
        old.clearSelection(); old.clearRegion()
        v.copyToolsFrom(old)
        view = v
        old.paneMark = false; v.paneMark = viewB != null
        doc?.let { pageInd.text = "${v.cur + 1} / ${it.pdf.pageCount}" }
    }

    /** The open document twice, side by side: e.g. the text on one side and its figures, or its
     *  translation, on the other. Both can be written on; what is written shows in both. */
    fun setSplit(on: Boolean, quiet: Boolean = false) {
        if (on == (viewB != null)) return
        if (on) {
            if (doc == null) { toast("먼저 PDF나 노트를 여세요"); return }
            val b = NoteView(this)
            b.copyToolsFrom(viewA)
            wire(b)
            val div = View(this).apply { setBackgroundColor(Pal.LINE) }
            panes.divider = div
            panes.addView(div, LinearLayout.LayoutParams(1, -1))
            panes.addView(b, LinearLayout.LayoutParams(0, -1, 1f))
            viewB = b
            b.open(doc, viewA.cur)
            view.paneMark = true
            if (!quiet) toast("같은 문서를 양쪽에 열었어요. 쓰는 쪽을 누르면 그쪽이 선택돼요.")
        } else {
            val b = viewB ?: return
            if (view === b) activate(viewA)
            viewB = null
            b.open(null)
            panes.removeView(b); panes.divider?.let { panes.removeView(it) }; panes.divider = null
            viewA.paneMark = false
        }
        splitBtn.on = on
        prefs.edit().putBoolean("split$sfx", on).apply()
        placeSelBar(null)
    }

    fun reopenDoc() { viewA.open(doc, viewA.cur); viewB?.let { it.open(doc, it.cur) } }

    /** The bar of a selection: above the box, clear of the turning handle; under the box (clear of the
     *  corner handles) when there is no room above. Not shown while the selection is off the screen. */
    private fun placeSelBar(r: RectF?) {
        if (r == null || view.selIds.isEmpty()) {
            selBar.visibility = View.GONE
            if (view.selIds.isEmpty()) { selStyle.visibility = View.GONE; selMain.visibility = View.VISIBLE }
            return
        }
        if (r.bottom < 0 || r.top > view.height || r.right < 0 || r.left > view.width) { selBar.visibility = View.INVISIBLE; return }
        val pic = if (view.selectedPicture() != null) View.VISIBLE else View.GONE
        if (cropBtn.visibility != pic) cropBtn.visibility = pic
        selBar.visibility = View.VISIBLE
        val place = Runnable {
            val w = selBar.width; val h = selBar.height
            val x = ((r.left + r.right) / 2 - w / 2).coerceIn(4 * dp, maxOf(4 * dp, view.width - w - 4 * dp))
            var y = r.top - view.selReach - 12 * dp - h
            if (y < 4 * dp) y = r.bottom + 30 * dp
            if (y + h > view.height - 4 * dp) y = if (r.top - view.selReach - 12 * dp - h >= 4 * dp) r.top - view.selReach - 12 * dp - h else view.height - h - 4 * dp
            selBar.translationX = view.left + x; selBar.translationY = view.top + y
        }
        if (selBar.width > 0 && !selBar.isLayoutRequested) place.run() else selBar.post(place)
    }

    // ------------------------------------------------------------------- full screen, the page list
    /** Full screen: the top bar (tabs, search ...) goes away; the tools stay. The button at the right end
     *  of the tool row brings it back. */
    fun setFull(on: Boolean) {
        full = on
        topBar.visibility = if (on) View.GONE else View.VISIBLE
        topLine.visibility = topBar.visibility
        fullExit.visibility = if (on) View.VISIBLE else View.GONE
        prefs.edit().putBoolean("full$sfx", on).apply()
        if (on && !prefs.getBoolean("fullTip", false)) { prefs.edit().putBoolean("fullTip", true).apply(); toast("전체 화면이에요. 도구 줄 오른쪽 끝의 버튼으로 돌아와요.") }
    }

    fun showPages(on: Boolean) {
        if (on && doc == null) { toast("먼저 PDF나 노트를 여세요"); return }
        pages.show(on)
        pagesBtn.on = on
        prefs.edit().putBoolean("pages$sfx", on).apply()
        placeSelBar(null); view.clearSelection()
    }

    // ------------------------------------------------------------------- pages of the PDF: add, copy, remove
    private var pagesBusy = false
    private var afterOpen: (() -> Unit)? = null
    private var afterOpenRel = ""
    private var keepZoom: FloatArray? = null

    /** kind: "above" / "below" (an empty page next to page pg), "dup" (page pg again, with what is
     *  written on it), "del". */
    fun editPages(kind: String, pg: Int) {
        val d = doc ?: return
        if (pagesBusy) return
        if (d.hwp) { toast("HWP는 먼저 ‘PDF로 바꾸기’를 하면 쪽을 바꿀 수 있어요."); return }
        val n = d.pdf.pageCount
        if (pg !in 0 until n) return
        if (kind == "del" && n <= 1) { toast("한 쪽뿐인 문서의 쪽은 지울 수 없어요."); return }
        if (!d.rel.startsWith(Store.NOTES + "/")) {
            // a PDF of a computer's own folder: that file is not ours to rewrite
            dlg.message("사본에서 쪽 바꾸기", "이 PDF는 컴퓨터 폴더에 있는 원본이라 그대로 둘게요.\n필기까지 옮긴 사본을 ‘노트’에 만들고 그 사본의 쪽을 바꿔요.", "사본 만들기", "취소") { copyThenEdit(d, kind, pg) }
            return
        }
        if (kind == "del") {
            val cnt = d.notes.page(pg).size
            dlg.message("${pg + 1}쪽 삭제", if (cnt > 0) "이 쪽과 여기에 쓴 필기가 함께 지워져요.\n실행 취소(↶)로는 되살릴 수 없어요." else "이 쪽을 문서에서 빼요.\n실행 취소(↶)로는 되살릴 수 없어요.", "삭제", "취소", danger = true) { runPageEdit(d, kind, pg) }
            return
        }
        runPageEdit(d, kind, pg)
    }

    private fun copyThenEdit(d: OpenDoc, kind: String, pg: Int) {
        if (doc !== d) return
        val json = d.notes.toJson().toString()
        val pictures = d.notes.strokes.values.mapNotNull { if (it.tool == "img") it.src else null }
        val from = d.rel
        store.ioHandler.post {
            val out = store.copyToNotes(d.file, json, pictures)
            runOnUiThread {
                if (out == null) { toast("사본을 만들지 못했어요 (저장 공간을 확인해 주세요)."); return@runOnUiThread }
                val nr = store.rel(out)
                folders.of(from).let { if (it.isNotEmpty()) folders.move(nr, it) }
                afterOpenRel = nr; afterOpen = { editPages(kind, pg) }
                openRel(nr, pg)
            }
        }
    }

    private fun runPageEdit(d: OpenDoc, kind: String, pg: Int) {
        if (doc !== d || pagesBusy) return
        pagesBusy = true
        val n = d.pdf.pageCount
        val sz = d.pdf.sizes[pg]
        val ruled = d.template.isNotEmpty()          // a notebook: the new page gets the same paper
        val what = when (kind) {
            "above" -> PdfEdit.What.Insert(pg, if (ruled) pg else -1, sz[0], sz[1])
            "below" -> PdfEdit.What.Insert(pg + 1, if (ruled) pg else -1, sz[0], sz[1])
            "dup" -> PdfEdit.What.Duplicate(pg)
            else -> PdfEdit.What.Delete(pg)
        }
        val file = d.file; val rel = d.rel
        val tmp = File(file.path + ".pages")
        if (file.length() > 6L * 1048576) toast("쪽을 바꾸는 중…")
        Thread {
            val err = try {
                com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(applicationContext)
                PdfEdit.apply(file, tmp, what, cacheDir)
                if (!store.keepOriginal(file)) "쪽을 바꾸지 못했어요 (저장 공간을 확인해 주세요)." else null
            } catch (e: PdfEdit.Failed) { e.message ?: "쪽을 바꾸지 못했어요." } catch (e: Throwable) { "쪽을 바꾸지 못했어요." }
            runOnUiThread {
                pagesBusy = false
                if (err != null || doc !== d || isDestroyed) { tmp.delete(); if (err != null) toast(err); return@runOnUiThread }
                if (!store.swapPdf(file, tmp)) { tmp.delete(); toast("쪽을 바꾸지 못했어요. 문서는 그대로예요."); return@runOnUiThread }
                // the handwriting goes to the pages it is on now (also what was written in the meantime)
                val show: Int
                when (kind) {
                    "above" -> { d.movePages { p -> if (p >= pg) p + 1 else p }; show = pg }
                    "below" -> { d.movePages { p -> if (p > pg) p + 1 else p }; show = pg + 1 }
                    "dup" -> {
                        d.movePages { p -> if (p > pg) p + 1 else p }
                        val copies = d.notes.page(pg).map { o -> o.copy(Ids.stroke()).also { c -> c.pg = pg + 1; c.z = Ids.z() } }
                        if (copies.isNotEmpty()) d.doOps(listOf(Op.Add(copies)), listOf(Op.Del(copies.map { it.id })))
                        show = pg + 1
                    }
                    else -> { d.movePages { p -> if (p == pg) -1 else if (p > pg) p - 1 else p }; show = minOf(pg, n - 2) }
                }
                android.util.Log.i("SideTab", "pages: $kind at ${pg + 1} of $n -> ${store.file(rel).length() / 1024} KB")
                keepZoom = floatArrayOf(view.zoom, view.scrollX0)
                prefs.edit().putInt("page_$rel", show).apply()
                d.close(); doc = null          // (opened again on the storage thread: after the notes are written)
                openRel(rel, show)
                index.build()
            }
        }.start()
    }

    /** What the AI lasso chose: to Claude with a question, or (a function written by hand) to the graph. */
    private fun askRegion(mode: String) {
        regBar.visibility = View.GONE
        view.regionPicture { bmp, anchor ->
            if (bmp == null) { toast("고른 부분이 화면 밖이에요."); return@regionPicture }
            if (mode != "graph") { ai.show(true); ai.attachAnchor = anchor; ai.attachment = AiPanel.png(bmp); return@regionPicture }
            // the function is only READ by Claude; the graph is worked out and drawn here
            view.clearRegion()
            if (!claude.hasKey) { toast("Claude API 키가 없어서 식을 읽지 못해요. 직접 적어 주세요."); graph.show(); return@regionPicture }
            toast("식을 읽는 중…")
            claude.ask(Claude.FUNC_SYSTEM, "Read the function(s) of x.", AiPanel.png(bmp), quick = true) { r ->
                val fns = r.text?.lines()?.map { it.trim() }?.filter { it.isNotEmpty() && !it.equals("NONE", true) }?.take(6).orEmpty()
                if (fns.isNotEmpty()) graph.show(fns) else { toast(r.error ?: "식을 읽지 못했어요. 직접 적어 주세요."); graph.show() }
            }
        }
    }

    private fun addPage() { doc?.let { d -> editPages("below", d.pdf.pageCount - 1) } }

    /** The colour dots of a tool: its fixed colours and "any colour". A colour picked there shows as a
     *  dot only while it is the one in use (the bar stays short; the picker keeps a history). */
    private fun colorDots(tool: String, fixed: List<String>, cur: String, set: (String) -> Unit) {
        val shown = if (fixed.any { it.equals(cur, true) }) fixed else fixed + listOf(cur)
        for (c in shown) colorRow.addView(DotView(this, Color.parseColor(c), 24f, 36).apply {
            on = c.equals(cur, true)
            setOnClickListener { set(c); setTool(tool) }
        })
        colorRow.addView(DotView(this, 0, 25f, 36).apply {
            rainbow = true
            setOnClickListener {
                pickColor(Color.parseColor(cur)) { picked ->
                    set(ColorPicker.hex(picked)); setTool(tool)
                }
            }
        })
    }

    /** "Select Color" as a card; `done` gets the colour that was chosen. */
    fun pickColor(initial: Int, done: (Int) -> Unit) {
        dlg.card("색 선택", 400) { c, close ->
            val picker = ColorPicker(this, initial) { }
            c.addView(picker, LinearLayout.LayoutParams(-1, -2))
            dlg.buttons(c, dlg.pill("취소", false) { close() }, dlg.pill("선택", true) { picker.commit(); close(); done(picker.color) })
        }
    }

    fun setTool(t: String) {
        view.tool = t
        for ((k, b) in toolBtns) b.on = k == t
        colorRow.removeAllViews(); widthRow.removeAllViews()
        fun widths(ws: List<Float>, cur: Float, size: (Float) -> Float, lo: Float = 0f, hi: Float = 0f, set: (Float) -> Unit) {
            val dots = ArrayList<DotView>()
            if (hi <= lo) {
                for (w in ws) widthRow.addView(DotView(this, Pal.TEXT2, size(w)).apply { on = w == cur; setOnClickListener { set(w); setTool(t) } }.also { dots.add(it) })
                return
            }
            // any width: a slider (even steps of ratio, so thin widths are as easy to hit as thick ones).
            // Near one of the usual widths the knob catches on it, with a tick.
            fun pos(w: Float) = Math.round(SLIDER_MAX * Math.log((w.coerceIn(lo, hi) / lo).toDouble()) / Math.log((hi / lo).toDouble())).toInt()
            val stops = ws.map { pos(it) }
            var caught = ws.indexOf(cur)
            val shown = DotView(this, Pal.TEXT, size(cur), 26).apply { isClickable = false }
            val label = Ui.text(this, widthLabel(cur), 12f, if (caught >= 0) Pal.ACCENT else Pal.MUTED).apply { isSingleLine = true }
            val seek = android.widget.SeekBar(this).apply {
                progressTintList = android.content.res.ColorStateList.valueOf(Pal.ACCENT)
                thumbTintList = android.content.res.ColorStateList.valueOf(Pal.ACCENT)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Pal.CARD3)
                max = SLIDER_MAX
                progress = pos(cur)
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, fromUser: Boolean) {
                        if (!fromUser) return
                        val k = stops.indices.minByOrNull { Math.abs(stops[it] - p) } ?: -1
                        val hit = if (k >= 0 && Math.abs(stops[k] - p) <= SLIDER_CATCH) k else -1
                        val v = if (hit >= 0) ws[hit] else Math.round(lo * Math.pow((hi / lo).toDouble(), p / SLIDER_MAX.toDouble()).toFloat() * 20f) / 20f
                        if (hit >= 0) {
                            if (sb.progress != stops[hit]) sb.progress = stops[hit]          // the knob stays on the stop
                            if (hit != caught) sb.performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
                        }
                        caught = hit
                        set(v); shown.dotDp = size(v)
                        label.text = widthLabel(v); label.setTextColor(if (hit >= 0) Pal.ACCENT else Pal.MUTED)
                    }
                    override fun onStartTrackingTouch(sb: android.widget.SeekBar) { sb.parent?.requestDisallowInterceptTouchEvent(true) }
                    override fun onStopTrackingTouch(sb: android.widget.SeekBar) { savePrefs() }
                })
            }
            // the slider has the touch from the first moment: the bar it sits in scrolls sideways when
            // the window is narrow, and took the drag away from it
            seek.setOnTouchListener { v, e -> if (e.actionMasked == android.view.MotionEvent.ACTION_DOWN) v.parent?.requestDisallowInterceptTouchEvent(true); false }
            widthRow.addView(seek, LinearLayout.LayoutParams((118 * dp).toInt(), -2))
            widthRow.addView(shown)
            widthRow.addView(label, LinearLayout.LayoutParams((30 * dp).toInt(), -2))
        }
        fun chip(label: String, on: Boolean, click: () -> Unit) = Ui.button(this, label, if (on) Pal.SEL else 0, if (on) Pal.ACCENT else Pal.TEXT2) { click() }.apply {
            textSize = 13f; setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
        }
        when (t) {
            "pen" -> {
                colorDots(t, penColors, view.penColor) { view.penColor = it }
                widths(penWidths, view.penWidth, { 3f + it * 4.5f }, 0.3f, 5f) { view.penWidth = it }
            }
            "hl" -> {
                colorDots(t, hlColors, view.hlColor) { view.hlColor = it }
                widths(hlWidths, view.hlWidth, { 5f + it * 0.9f }, 4f, 24f) { view.hlWidth = it }
            }
            "pencil" -> {
                colorDots(t, pencilColors, view.pencilColor) { view.pencilColor = it }
                widths(pencilWidths, view.pencilWidth, { 3f + it * 3.2f }, 0.6f, 6f) { view.pencilWidth = it }
            }
            "laser" -> { }
            "eraser" -> {
                colorRow.addView(chip("획 지우개", view.eraserMode == "stroke") { view.eraserMode = "stroke"; setTool(t) })
                colorRow.addView(chip("부분 지우개", view.eraserMode != "stroke") { view.eraserMode = "area"; setTool(t) })
                widths(listOf(6f, 12f, 24f), view.eraserR, { 6f + it * 0.7f }) { view.eraserR = it }
            }
            "lasso", "ailasso" -> { }
        }
        (widthRow.parent as? ViewGroup)?.let { p -> val i = p.indexOfChild(widthRow); if (i > 0) p.getChildAt(i - 1).visibility = if (widthRow.childCount > 0) View.VISIBLE else View.GONE }
        savePrefs()
    }

    private fun moreMenu(anchor: View) {
        dlg.menu(anchor, listOf(
            Dlg.Item("붙여넣기", icon = Icons.PASTE) { pasteHere() },
            Dlg.Item("사진·그림 넣기", icon = Icons.PICTURE) { pickPicture() },
            Dlg.Item("화면 폭에 맞추기", icon = Icons.FIT) { view.fitWidth() },
            Dlg.Item("쪽 목록 (쪽 추가·복제·삭제)", icon = Icons.PAGES) { showPages(true) },
            Dlg.Item("맨 뒤에 쪽 추가", icon = Icons.PAGE_PLUS) { addPage() },
            Dlg.Item("전체 화면", icon = Icons.FULL) { setFull(!full) },
            Dlg.Item("그래프 그리기", icon = Icons.GRAPH) { graph.show() },
            Dlg.Item("PDF로 내보내기 (필기 포함)", icon = Icons.EXPORT, sep = true) { doc?.let { d -> PdfExport.run(this, d, view) } },
            Dlg.Item("나란히 열기 (새 창)", icon = Icons.SPLIT) {
                startActivity(Intent(this, if (sfx.isEmpty()) SecondWindow::class.java else MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT))
            },
            Dlg.Item("수학 메모 (= 쓰면 답)", checked = math.enabled, sep = true) { math.enabled = !math.enabled; savePrefs(); toast(if (math.enabled) "수학 메모 켬: 식을 쓰고 = 를 쓴 뒤 펜을 떼면 답이 써져요." else "수학 메모를 껐어요.") },
            Dlg.Item("도형 자동완성 (긋고 멈추기)", checked = view.snapShapes) { view.snapShapes = !view.snapShapes; savePrefs() },
            Dlg.Item("지그재그로 지우기", checked = view.gestures) { view.gestures = !view.gestures; savePrefs() },
            Dlg.Item("화면 테마", icon = Icons.PALETTE, sep = true) {
                val keys = listOf("auto", "light", "dark")
                dlg.list("화면 테마", listOf("태블릿 설정 따르기", "밝게", "어둡게"), selected = keys.indexOf(prefs.getString("theme", "auto"))) { i ->
                    doc?.saveNow(); savePrefs()
                    prefs.edit().putString("theme", keys[i]).apply()
                    recreate()
                }
            },
            Dlg.Item("Claude API 연결 (키·모델)", icon = Icons.SETTINGS, sep = true) { claude.settingsDialog() },
        ))
    }

    // ------------------------------------------------------------------------------------ library
    fun showLibrary(on: Boolean) = lib.show(on)
    fun renderLibrary() = lib.render()

    /** This PDF in the other window, side by side with this one. */
    fun openBeside(rel: String) {
        if (doc?.rel == rel || rel in tabs) closeTab(rel)          // one PDF, one window
        startActivity(Intent(this, if (sfx.isEmpty()) SecondWindow::class.java else MainActivity::class.java).putExtra("open_rel", rel)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT))
    }

    /** Takes a PDF out of the open tabs (it is being renamed or deleted); returns where it was, or -1. */
    fun dropTab(rel: String): Int {
        val i = tabs.indexOf(rel); if (i < 0) return -1
        tabs.removeAt(i)
        if (doc?.rel == rel) { doc?.close(); doc = null; view.open(null); otherView()?.open(null); pages.docChanged(null); prefs.edit().remove("open$sfx").apply() }
        renderTabs(); savePrefs()
        return i
    }
    fun addTab(rel: String, at: Int) { if (rel !in tabs) tabs.add(at.coerceIn(0, tabs.size), rel); renderTabs(); savePrefs() }
    /** A PDF went away without the user doing it here (deleted on another device). */
    fun forgetTab(rel: String) { dropTab(rel); if (doc == null) showLibrary(true) else if (lib.showing) lib.render() }

    /** A finger was held on the page: what can be done right there. */
    private fun pageMenu(x: Float, y: Float) {
        val d = doc ?: return
        val loc = IntArray(2); view.getLocationInWindow(loc)
        val rl = IntArray(2); root.getLocationInWindow(rl)
        val items = ArrayList<Pair<String, () -> Unit>>()
        if (view.canPaste() || pics.clipKind() != null) items.add("붙여넣기" to { pasteHere(x, y) })
        items.add("사진 넣기" to { pickPicture(x, y) })
        items.add("전체 선택" to { if (view.selectAllAt(y)) setTool("lasso") else toast("이 쪽에는 필기가 없어요.") })
        items.add("Claude에게 묻기" to { ai.show(true) })
        items.add("그래프" to { graph.show() })
        if (!d.hwp) view.pageUnder(y).let { pg -> if (pg >= 0) items.add("쪽 추가" to { editPages("below", pg) }) }
        items.add("폭 맞춤" to { view.fitWidth() })
        dlg.callout(x + loc[0] - rl[0], y + loc[1] - rl[1], items)
    }

    /** The two pens: width by pressure, or one width (and with that one, 획 다듬기). */
    private fun penMenu(anchor: View) {
        fun pick(even: Boolean) { view.penEven = even; otherView()?.penEven = even; savePrefs() }
        val items = arrayListOf(
            Dlg.Item("필압 펜", checked = !view.penEven) { pick(false) },
            Dlg.Item("굵기 일정한 펜", checked = view.penEven) { pick(true) },
            Dlg.Item("점선으로 긋기", checked = view.penDash, sep = true) { view.penDash = !view.penDash; otherView()?.penDash = view.penDash; setTool("pen") },
            Dlg.Item("펜 끝 앞서 그리기 (반응 빠르게)", checked = view.predict) { view.predict = !view.predict; otherView()?.predict = view.predict; savePrefs() })
        if (view.penEven) items.add(Dlg.Item("획 다듬기 · " + (if (view.stabilize > 0.005f) "${Math.round(view.stabilize * 100)}%" else "끔"), sep = true) { stabilizeDialog() })
        dlg.menu(anchor, items)
    }

    private fun hlMenu(anchor: View) {
        dlg.menu(anchor, listOf(Dlg.Item("직선으로 긋기", checked = view.hlStraight) { view.hlStraight = !view.hlStraight; otherView()?.hlStraight = view.hlStraight; savePrefs() }))
    }

    /** 획 다듬기: how much of the hand's tremble is taken out of a stroke (0 = as written). */
    private fun stabilizeDialog() {
        var v = Math.round(view.stabilize * 100)
        dlg.card("획 다듬기", 460) { c, close ->
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val value = Ui.text(this, "", 15f, Pal.TEXT).apply { typeface = Ui.MEDIUM }
            head.addView(Ui.text(this, "강도", 14f, Pal.MUTED), LinearLayout.LayoutParams(0, -2, 1f)); head.addView(value)
            val note = Ui.text(this, "", 12.5f, Pal.MUTED)
            fun refresh() {
                value.text = if (v == 0) "끔" else "$v%"
                note.text = when { v == 0 -> "쓴 그대로 남겨요."; v <= 30 -> "글씨에 알맞아요. 작은 떨림만 펴요."; v <= 60 -> "선이 더 매끈해져요. 빨리 쓰는 작은 글씨는 둥글어질 수 있어요."; else -> "도표·긴 선에 알맞아요. 선이 펜을 조금 늦게 따라와요." }
            }
            val seek = android.widget.SeekBar(this).apply {
                progressTintList = android.content.res.ColorStateList.valueOf(Pal.ACCENT)
                thumbTintList = android.content.res.ColorStateList.valueOf(Pal.ACCENT)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Pal.CARD3)
                setPadding((12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt())
                max = 20; progress = v / 5
                setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, fromUser: Boolean) { v = p * 5; refresh() }
                    override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                    override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
                })
            }
            c.addView(head); c.addView(seek, LinearLayout.LayoutParams(-1, -2)); c.addView(note)
            dlg.buttons(c, dlg.pill("취소", false) { close() }, dlg.pill("확인", true) {
                close()
                view.stabilize = v / 100f; otherView()?.stabilize = view.stabilize; savePrefs()
            })
            refresh()
        }
    }

    /** New notebook: pick the paper (lined, squared, dotted, Cornell, blank) and slide its line / square size. */
    fun newNoteDialog(folder: String?) {
        fun make(tpl: String) { val f = store.newNote(tpl); folder?.let { folders.move(store.rel(f), it) }; openRel(store.rel(f), 0) }
        var kind = prefs.getString("paperKind", "lined")!!.takeIf { k -> Paper.KINDS.any { it.first == k } } ?: "lined"
        val mm = HashMap<String, Float>()
        for ((k, _) in Paper.KINDS) mm[k] = prefs.getFloat("paperMm_$k", Paper.defaultMm(k)).coerceIn(Paper.rangeMm(k))
        fun paper() = Paper(kind, mm[kind]!! * Paper.MM)
        fun mmText(v: Float) = String.format(java.util.Locale.US, "%.1f mm", v)
        dlg.card("새 노트", 500) { c, close ->
            val chips = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val chipViews = LinkedHashMap<String, TextView>()
            val preview = PaperPreview(this)
            val sliderBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
            val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
            val label = Ui.text(this, "", 14f, Pal.MUTED)
            val value = Ui.text(this, "", 15f, Pal.TEXT).apply { typeface = Ui.MEDIUM }
            head.addView(label, LinearLayout.LayoutParams(0, -2, 1f)); head.addView(value)
            val seek = android.widget.SeekBar(this).apply {
                progressTintList = android.content.res.ColorStateList.valueOf(Pal.ACCENT)
                thumbTintList = android.content.res.ColorStateList.valueOf(Pal.ACCENT)
                progressBackgroundTintList = android.content.res.ColorStateList.valueOf(Pal.CARD3)
                setPadding((12 * dp).toInt(), (14 * dp).toInt(), (12 * dp).toInt(), (14 * dp).toInt())
            }
            val ends = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            val lo = Ui.text(this, "", 12f, Pal.MUTED); val hi = Ui.text(this, "", 12f, Pal.MUTED)
            ends.addView(lo, LinearLayout.LayoutParams(0, -2, 1f)); ends.addView(hi)
            sliderBox.addView(head); sliderBox.addView(seek, LinearLayout.LayoutParams(-1, -2)); sliderBox.addView(ends)
            fun refresh() {
                for ((k, v) in chipViews) {
                    v.background = Ui.rippled(if (k == kind) Pal.ACCENT else Pal.CARD2, 14f, this)
                    v.setTextColor(if (k == kind) Color.WHITE else Pal.TEXT)
                }
                preview.paper = paper()
                if (kind == "blank") { sliderBox.visibility = View.INVISIBLE; return }
                sliderBox.visibility = View.VISIBLE
                label.text = when (kind) { "grid" -> "모눈 한 칸 크기"; "dot" -> "점 사이 간격"; else -> "줄 간격" }
                value.text = mmText(mm[kind]!!)
                val r = Paper.rangeMm(kind)
                lo.text = mmText(r.start) + (if (kind == "grid" || kind == "dot") " (촘촘)" else " (좁게)")
                hi.text = mmText(r.endInclusive) + (if (kind == "grid" || kind == "dot") " (크게)" else " (넓게)")
                seek.max = Math.round((r.endInclusive - r.start) / 0.5f)
                seek.progress = Math.round((mm[kind]!! - r.start) / 0.5f)
            }
            for ((k, name) in Paper.KINDS) {
                val t = Ui.text(this, name, 14f, Pal.TEXT).apply {
                    gravity = Gravity.CENTER; isSingleLine = true
                    setOnClickListener { kind = k; refresh() }
                }
                chipViews[k] = t
                chips.addView(t, LinearLayout.LayoutParams(0, (40 * dp).toInt(), 1f).apply { if (chipViews.size > 1) leftMargin = (6 * dp).toInt() })
            }
            seek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: android.widget.SeekBar, p: Int, fromUser: Boolean) {
                    if (!fromUser || kind == "blank") return
                    mm[kind] = Paper.rangeMm(kind).start + p * 0.5f
                    value.text = mmText(mm[kind]!!); preview.paper = paper()
                }
                override fun onStartTrackingTouch(sb: android.widget.SeekBar) {}
                override fun onStopTrackingTouch(sb: android.widget.SeekBar) {}
            })
            c.addView(chips, LinearLayout.LayoutParams(-1, -2))
            c.addView(preview, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (16 * dp).toInt() })
            c.addView(sliderBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (14 * dp).toInt() })
            dlg.buttons(c, dlg.pill("취소", false) { close() }, dlg.pill("만들기", true) {
                close()
                prefs.edit().putString("paperKind", kind).also { e -> for ((k, v) in mm) e.putFloat("paperMm_$k", v) }.apply()
                make(paper().toString())
            })
            refresh()
        }
    }

    // ------------------------------------------------------------------- pictures from outside the app
    /** 붙여넣기: whichever was copied last, here (ink, pictures) or in another app (a picture, text). */
    fun pasteHere(x: Float = -1f, y: Float = -1f) {
        if (doc == null) { toast("먼저 PDF나 노트를 여세요."); return }
        val outside = pics.clipKind() != null
        if (outside && pics.clipTime() > view.clipTime() && pics.pasteClipboard(x, y)) return
        if (view.paste(x, y)) { setTool("lasso"); return }
        if (!(outside && pics.pasteClipboard(x, y))) toast("붙여넣을 것이 없어요.")
    }

    private var pickAt: Pair<Float, Float>? = null
    /** A picture from the tablet's photos or files onto the page. */
    fun pickPicture(x: Float = -1f, y: Float = -1f) {
        if (doc == null) { toast("먼저 PDF나 노트를 여세요."); return }
        pickAt = if (x < 0) null else x to y
        val pick = if (android.os.Build.VERSION.SDK_INT >= 33) Intent(android.provider.MediaStore.ACTION_PICK_IMAGES).setType("image/*")
            else Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*")
        try { startActivityForResult(pick, 8) }
        catch (e: Exception) {
            try { startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).addCategory(Intent.CATEGORY_OPENABLE).setType("image/*"), 8) }
            catch (e2: Exception) { toast("사진을 고르는 앱을 열지 못했어요.") }
        }
    }

    /** A picture shared to the app: onto the open document, or onto a new blank note. */
    private fun sharedPicture(u: Uri) {
        if (doc == null) {
            val f = store.newNote("blank")
            openRel(store.rel(f), 0)
        }
        showLibrary(false)
        view.post { pics.insert(u) }
    }

    private fun goToPageDialog() {
        val d = doc ?: return
        val n = d.pdf.pageCount
        dlg.input("쪽 이동 (1 ~ $n)", "${view.cur + 1}", "쪽 번호", "이동") { s ->
            val p = s.trim().toIntOrNull()
            if (p == null || p < 1 || p > n) toast("1부터 $n 사이의 쪽 번호를 적어 주세요.") else view.scrollToPage(p - 1)
        }
    }

    /** With a keyboard: Ctrl+Z / Y (or Shift+Z), C, X, V, A, D and Delete. A text field that is being typed in gets the key first. */
    override fun onKeyDown(code: Int, e: android.view.KeyEvent): Boolean {
        val busy = lib.showing || graph.showing || crop.showing || doc == null || currentFocus is android.widget.EditText
        if (!busy) {
            val k0 = android.view.KeyEvent.KEYCODE_A - 'A'.code
            fun key(c: Char) = code == k0 + c.code
            if (e.isCtrlPressed) {
                when {
                    key('Z') && e.isShiftPressed || key('Y') -> { doc?.redo(); return true }
                    key('Z') -> { doc?.undo(); return true }
                    key('V') -> { pasteHere(); return true }
                    key('C') -> { if (view.copySelection()) toast("복사했어요"); return true }
                    key('X') -> { view.cutSelection(); return true }
                    key('D') -> { view.duplicateSelection(); return true }
                    key('A') -> { if (view.selectAllAt(view.height / 2f)) setTool("lasso"); return true }
                }
            } else if ((code == android.view.KeyEvent.KEYCODE_FORWARD_DEL || code == android.view.KeyEvent.KEYCODE_DEL) && view.selIds.isNotEmpty()) {
                view.deleteSelection(); return true
            }
        }
        return super.onKeyDown(code, e)
    }

    fun pickPdf(folder: String? = null) {
        importInto = folder
        startActivityForResult(Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE); type = "*/*"
            putExtra(Intent.EXTRA_MIME_TYPES, arrayOf("application/pdf", "application/octet-stream"))
        }, 7)
    }
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(req: Int, res: Int, data: Intent?) {
        super.onActivityResult(req, res, data)
        if (req == 8 && res == RESULT_OK) { val at = pickAt; data?.data?.let { u -> pics.insert(u, at?.first ?: -1f, at?.second ?: -1f) }; return }
        if (req == 7 && res == RESULT_OK) data?.data?.let { u ->
            val f = store.importUri(u)
            if (f != null) { importInto?.let { folders.move(store.rel(f), it) }; openRel(store.rel(f), 0) } else toast("열 수 없는 파일이에요 (PDF만 열 수 있어요).")
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (dlg.dismissTop()) return
        if (graph.showing) { graph.close(); return }
        if (crop.showing) { crop.close(); return }
        if (findBar.visibility == View.VISIBLE) { showFind(false); return }
        if (ai.showing) ai.show(false)
        else if (lib.showing) { if (lib.back()) return; if (doc != null) showLibrary(false) else moveTaskToBack(true) }
        else if (view.selIds.isNotEmpty()) view.clearSelection()
        else if (full) setFull(false)
        else { doc?.saveNow(); moveTaskToBack(true) }
    }

    // ------------------------------------------------------------------------------------ misc
    private fun widthLabel(w: Float) = if (w >= 10f) Math.round(w).toString() else String.format(java.util.Locale.US, "%.2f", w).trimEnd('0').trimEnd('.')

    fun toast(s: String) = dlg.toast(s)

    // ------------------------------------------------------------------------------------ find in the PDF
    private fun showFind(on: Boolean) {
        findBar.visibility = if (on) View.VISIBLE else View.GONE
        val imm = getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager
        if (on) { findField.requestFocus(); imm.showSoftInput(findField, 0) }
        else { imm.hideSoftInputFromWindow(findField.windowToken, 0); view.found = emptyMap(); view.foundNow = null; findHits = emptyList(); findCount.text = "" }
    }
    private fun runFind() {
        val d = doc ?: return
        val q = findField.text.toString().trim()
        if (q.isEmpty()) return
        if (android.os.Build.VERSION.SDK_INT < 35) { toast("이 태블릿의 안드로이드 버전에서는 PDF 안 글자 찾기를 쓸 수 없어요."); return }
        (getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).hideSoftInputFromWindow(findField.windowToken, 0)
        findCount.text = "찾는 중…"
        d.pdf.search(q) { hits ->
            if (doc !== d) return@search
            findHits = hits; findAt = 0
            view.found = hits.groupBy({ it.first }, { it.second })
            if (hits.isEmpty()) { findCount.text = "없음"; view.foundNow = null; toast("이 PDF의 글자에는 없어요 (스캔본·필기는 글자로 찾을 수 없어요).") }
            else { findAt = hits.indexOfFirst { it.first >= view.cur }.coerceAtLeast(0); findStep(0) }
        }
    }
    private fun findStep(dir: Int) {
        if (findHits.isEmpty()) { if (dir == 0) return; runFind(); return }
        findAt = ((findAt + dir) % findHits.size + findHits.size) % findHits.size
        val h = findHits[findAt]
        view.foundNow = h
        view.showPlace(h.first, h.second)
        findCount.text = "${findAt + 1} / ${findHits.size}"
    }

    private fun loadPrefs() {
        view.tool = prefs.getString("tool", "pen")!!
        view.penColor = prefs.getString("penColor", "#111111")!!; view.penWidth = prefs.getFloat("penWidth", 1.0f)
        view.hlColor = prefs.getString("hlColor", "#ffd43b")!!; view.hlWidth = prefs.getFloat("hlWidth", 10f)
        view.pencilColor = prefs.getString("pencilColor", "#e03131")!!; view.pencilWidth = prefs.getFloat("pencilWidth", 1.8f)
        view.eraserMode = prefs.getString("eraserMode", "stroke")!!; view.eraserR = prefs.getFloat("eraserR", 12f)
        view.penDash = prefs.getBoolean("penDash", false); view.snapShapes = prefs.getBoolean("snap", true); view.gestures = prefs.getBoolean("gest", false)
        math.enabled = prefs.getBoolean("math", true)
        view.stabilize = prefs.getInt("stab", 20) / 100f; view.penEven = prefs.getBoolean("penEven", false)
        view.hlStraight = prefs.getBoolean("hlStraight", true)
        view.predict = prefs.getBoolean("predict", true)
    }
    private fun savePrefs() {
        prefs.edit().putString("tool", view.tool).putString("penColor", view.penColor).putFloat("penWidth", view.penWidth)
            .putString("hlColor", view.hlColor).putFloat("hlWidth", view.hlWidth).putString("eraserMode", view.eraserMode).putFloat("eraserR", view.eraserR)
            .putString("pencilColor", view.pencilColor).putFloat("pencilWidth", view.pencilWidth)
            .putInt("stab", Math.round(view.stabilize * 100)).putBoolean("penEven", view.penEven).putBoolean("hlStraight", view.hlStraight).putBoolean("predict", view.predict).putBoolean("penDash", view.penDash).putBoolean("snap", view.snapShapes).putBoolean("gest", view.gestures).putBoolean("math", math.enabled)
            .putString("tabs$sfx", JSONArray(tabs).toString()).apply()
        doc?.let { prefs.edit().putInt("page_" + it.rel, view.cur).apply() }
    }
}

/** The width slider: its steps, and how near (in steps) a usual width catches the knob. */
private const val SLIDER_MAX = 200
private const val SLIDER_CATCH = 8
