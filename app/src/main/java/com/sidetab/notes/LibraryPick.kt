package com.sidetab.notes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/** Choosing and dragging in the library. A tile is held: it is chosen, and more can be chosen with a tap.
 *  Without letting go it comes along with the finger (with everything else that is chosen) and is dropped
 *  on a folder, on "문서" or "즐겨찾기" in the side bar, or on the arrow back. Held over a folder for a
 *  moment, the folder opens. What was done can be taken back from the message at the bottom. */
class LibraryPick(private val act: MainActivity, private val lib: Library) {
    private val dp = act.resources.displayMetrics.density
    private val folders get() = act.folders
    private val store get() = act.store

    var on = false; private set
    private val picked = LinkedHashSet<String>()

    // ------------------------------------------------------------------------------------ the two bars
    private val count = Ui.text(act, "", 22f, Pal.TEXT).apply { typeface = Typeface.DEFAULT_BOLD; isSingleLine = true }
    private val allBtn = Ui.button(act, "전체 선택", Pal.CARD2, Pal.TEXT) { pickAll() }
    val head = LinearLayout(act).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        setPadding((20 * dp).toInt(), 0, (20 * dp).toInt(), 0)
        setBackgroundColor(Pal.BG); isClickable = true; visibility = View.GONE
        addView(IconView(act, Icons.CLOSE, 44).apply { setOnClickListener { leave() } })
        addView(count, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = (8 * dp).toInt() })
        addView(allBtn)
    }
    private val buttons = ArrayList<View>()
    private val starText = Ui.text(act, "즐겨찾기", 12f, Pal.TEXT2)
    private lateinit var moreBtn: View
    val bar = LinearLayout(act).apply {
        orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER
        background = Ui.round(Pal.POP, 24f, act); setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
        isClickable = true; visibility = View.GONE
        Ui.shape(this, 24f, 14f)
        fun b(icon: String, label: android.widget.TextView, click: (View) -> Unit): View {
            val danger = label.currentTextColor == Pal.DANGER
            val v = LinearLayout(act).apply {
                orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; background = Ui.rippled(0, 18f, act); isClickable = true
                addView(IconView(act, icon, 30).apply { padDp = 4f; tint = if (danger) Pal.DANGER else Pal.TEXT2; isClickable = false; setOnTouchListener(null) })
                addView(label.apply { typeface = Ui.MEDIUM }, LinearLayout.LayoutParams(-2, -2).apply { topMargin = (3 * dp).toInt() })
                setOnClickListener { if (picked.isNotEmpty() && !act.dlg.showing) click(this) }
            }
            addView(v, LinearLayout.LayoutParams((84 * dp).toInt(), (60 * dp).toInt()))
            buttons.add(v); return v
        }
        b(Icons.FOLDER_MOVE, Ui.text(act, "옮기기", 12f, Pal.TEXT2)) { askWhere() }
        b(Icons.STAR, starText) { star() }
        b(Icons.TRASH, Ui.text(act, "삭제", 12f, Pal.DANGER)) { askDelete() }
        moreBtn = b(Icons.MORE, Ui.text(act, "더보기", 12f, Pal.TEXT2)) { v -> one()?.let { c -> leave(); c.menu(v) } }
    }
    private var barRun: Motion.Run? = null

    private fun one() = picked.singleOrNull()?.let { lib.cells[it] }
    private fun docs() = picked.filter { it.startsWith("d:") }.map { it.substring(2) }
    private fun dirs() = picked.filter { it.startsWith("f:") }.map { it.substring(2) }

    private fun enter() {
        if (on) return
        on = true
        act.dlg.hideToast()          // (it would lie over the buttons)
        barRun?.cancel()
        head.visibility = View.VISIBLE; bar.visibility = View.VISIBLE
        barRun = Motion.run(200) { t -> head.alpha = t; bar.alpha = min(1f, t * 1.6f); bar.translationY = (1f - t) * 70 * dp }
    }
    fun leave(now: Boolean = false) {
        if (drag != null) stopDrag()
        held = null
        if (!on) return
        on = false; picked.clear()
        barRun?.cancel()
        val end = { head.visibility = View.GONE; bar.visibility = View.GONE }
        if (now) end() else { val a = bar.alpha; barRun = Motion.run(150, end = end) { t -> head.alpha = 1f - t; bar.alpha = a * (1f - t); bar.translationY = t * 50 * dp } }
        mark(now)
    }
    fun toggle(c: Library.Cell) {
        if (!can(c)) { act.toast("‘노트북’ 폴더는 옮기거나 지울 수 없어요."); return }
        if (!picked.remove(c.key)) picked.add(c.key)
        c.view.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        if (picked.isEmpty()) leave() else mark()
    }
    private fun can(c: Library.Cell) = c.folder != Folders.LAPTOP
    private fun pickAll() {
        val all = lib.cells.values.filter { can(it) }.map { it.key }
        if (picked.containsAll(all)) { leave(); return }
        picked.addAll(all); mark()
    }
    private fun mark(now: Boolean = false) {
        for (c in lib.cells.values) {
            c.mark.set(on && can(c), c.key in picked, now)
            if (drag == null) c.view.alpha = 1f
        }
        if (!on) return
        count.text = "${picked.size}개 선택"
        allBtn.text = if (lib.cells.values.all { !can(it) || it.key in picked }) "선택 해제" else "전체 선택"
        moreBtn.visibility = if (picked.size == 1) View.VISIBLE else View.GONE
        starText.text = if (allStars()) "별 빼기" else "즐겨찾기"
    }
    /** the library was drawn anew: the marks are put back on what is chosen */
    fun drawn() {
        if (!on) return
        if (drag == null) picked.retainAll(lib.cells.keys)
        if (picked.isEmpty()) { leave(now = true); return }
        mark(now = true)
        if (drag != null) for (k in picked) lib.cells[k]?.view?.alpha = GHOST
    }

    // ------------------------------------------------------------------------------------ what can be done
    private fun allStars() = docs().all { folders.isFav(it) } && dirs().all { folders.isFavFolder(it) }
    private fun star(add: Boolean = !allStars()) {
        val v: Any? = if (add) 1 else null
        val ch = HashMap<String, Any?>()
        for (d in docs()) if (folders.isFav(d) != add) ch["S:d:$d"] = v
        for (f in dirs()) if (folders.isFavFolder(f) != add) ch["S:f:$f"] = v
        if (ch.isNotEmpty()) Meta.put(ch)
        val n = picked.size
        leave(); lib.render()
        act.toast(if (add) "${n}개를 즐겨찾기에 넣었어요." else "${n}개를 즐겨찾기에서 뺐어요.")
    }

    private fun askWhere() {
        val ds = dirs()
        val from = docs().map { folders.of(it) }.toSet() + ds.map { folders.parentOf(it) ?: "" }
        lib.pickFolder("${picked.size}개를 어디로 옮길까요?", from.singleOrNull(), ds) { to -> if (picked.isNotEmpty()) move(to) }
    }

    /** can anything of what is chosen go into `to` ("" = outside any folder)? */
    private fun fits(to: String) = docs().any { folders.of(it) != to } || dirs().any { fitsDir(it, to) }
    private fun fitsDir(f: String, to: String) = to != f && !to.startsWith("$f/") && (folders.parentOf(f) ?: "") != to && to != Folders.LAPTOP && !to.startsWith(Folders.LAPTOP + "/")

    private fun move(to: String?) {
        val t = to ?: ""
        val undo = HashMap<String, Any?>(); val ch = HashMap<String, Any?>()
        for (d in docs()) if (folders.of(d) != t) { undo["M:$d"] = Meta["M:$d"]; ch["M:$d"] = t }
        if (ch.isNotEmpty()) Meta.put(ch)
        val moved = ArrayList<Pair<String, String?>>(); var failed = 0
        for (f in dirs()) if (fitsDir(f, t)) { val np = folders.moveFolder(f, to); if (np == null) failed++ else moved.add(np to folders.parentOf(f)) }
        val n = ch.size + moved.size
        leave(); lib.render()
        val where = if (to == null) "‘문서’" else "‘${folders.nameOf(to)}’"
        if (n == 0) { act.toast(if (failed > 0) "그곳에는 같은 이름의 폴더가 이미 있어요." else "이미 $where 안에 있어요."); return }
        act.dlg.toast("${n}개를 $where${ro(where)} 옮겼어요." + (if (failed > 0) " (같은 이름이 있는 폴더 ${failed}개는 그대로예요)" else ""), "되돌리기") {
            for ((np, back) in moved.reversed()) {
                val p = folders.moveFolder(np, back) ?: continue
                lib.folderWent(np, p)                  // (looked into meanwhile)
            }
            if (undo.isNotEmpty()) Meta.put(undo)
            lib.render()
        }
    }

    /** "로" or "으로" after a name (in quotes) */
    private fun ro(name: String): String { val c = name.trimEnd('’').lastOrNull() ?: return "로"; val k = if (c in '가'..'힣') (c - '가') % 28 else 0; return if (k == 0 || k == 8) "로" else "으로" }

    private fun askDelete() {
        val ds = docs(); val fs = dirs()
        val own = ds.count { it.startsWith(Store.NOTES + "/") }
        val what = listOfNotNull(if (ds.isNotEmpty()) "문서 ${ds.size}개" else null, if (fs.isNotEmpty()) "폴더 ${fs.size}개" else null).joinToString("와 ")
        val say = ArrayList<String>()
        if (own > 0) say.add("문서와 필기가 휴지통으로 가고 노트북에서도 함께 지워져요. 30일 동안 ‘새로 만들기 › 휴지통’에서 되살릴 수 있어요.")
        if (own < ds.size) say.add("노트북 폴더에서 온 문서 ${ds.size - own}개는 오일러 노트에서만 빠지고 원본 파일은 그대로 있어요.")
        if (fs.isNotEmpty()) say.add("폴더 안의 문서는 지워지지 않고 ‘문서’에 남아요.")
        act.dlg.message("${what}를 삭제할까요?", say.joinToString("\n"), ok = "삭제", cancel = "취소", danger = true) { delete(ds, fs) }
    }

    private fun delete(ds: List<String>, fs: List<String>) {
        lib.freeze()
        val going = picked.mapNotNull { lib.cells[it] }.filter { c -> Motion.rectIn(c.view, lib.scroll).let { it.bottom > 0 && it.top < lib.scroll.height } }
        val rest = picked.mapNotNull { lib.cells[it] }.filter { it !in going }
        leave()
        val step = if (going.size < 2) 0f else min(0.06f, 0.4f / going.size)
        Motion.run(if (going.size < 2) 170 else 260, ease = android.view.animation.LinearInterpolator(), end = {
            for (c in rest) c.view.alpha = 0f
            remove(ds, fs)
        }) { t ->
            for ((i, c) in going.withIndex()) {
                val q = Ui.EASE.getInterpolation(Motion.part(t, i * step, i * step + 0.6f))
                c.view.alpha = 1f - q; c.view.scaleX = 1f - 0.3f * q; c.view.scaleY = c.view.scaleX
            }
        }
    }

    private fun remove(ds: List<String>, fs: List<String>) {
        val t0 = System.currentTimeMillis()
        val undo = HashMap<String, Any?>()
        for (d in ds) for (k in listOf("M:$d", "S:d:$d")) Meta[k]?.let { undo[k] = it }
        val saved = lib.closeEverywhere(ds)
        // a folder goes, with the ones in it; its documents stay (and go back into it when this is undone)
        val fUndo = HashMap<String, Any?>()
        for (f in fs) {
            for (key in listOf("F:", "C:", "G:", "S:f:")) for ((p, v) in Meta.live(key)) if (p == f || p.startsWith("$f/")) fUndo[key + p] = v
            for ((rel, v) in Meta.live("M:")) { val s = v.toString(); if (s == f || s.startsWith("$f/")) fUndo["M:$rel"] = v }
        }
        for (f in fs) folders.remove(f)
        val marks = ds.associateWith { Meta.takeTest(it) }
        val pages = ds.associateWith { act.sync.pageVersion(it) }
        act.sync.deleting(ds)
        store.ioHandler.post {          // after the last save of a document closed just now
            saved()
            val gone = ds.filter { store.delete(it, marks[it], pages[it] ?: 0L) }
            act.runOnUiThread {
                for (d in ds) if (d in gone) { folders.forget(d); act.sync.deletedLocally(d) } else act.sync.stillHere(d)
                act.afterGone()
                lib.thaw(); lib.render()
                val n = gone.size + fs.size
                if (gone.size < ds.size) act.toast("${ds.size - gone.size}개는 지우지 못했어요.")
                else act.dlg.toast(if (ds.isEmpty()) "폴더 ${n}개를 지웠어요." else if (fs.isEmpty()) "${n}개를 휴지통으로 옮겼어요." else "${n}개를 지웠어요.", "되돌리기") { restore(gone, t0, undo, fUndo) }
            }
        }
    }

    private fun restore(gone: List<String>, t0: Long, undo: Map<String, Any?>, fUndo: Map<String, Any?>) {
        if (fUndo.isNotEmpty()) Meta.put(fUndo)
        store.ioHandler.post {
            val back = ArrayList<Pair<String, String>>()
            if (gone.isNotEmpty()) for (t in store.trashed()) if (t.rel in gone && t.at >= t0 && back.none { it.first == t.rel }) store.restore(t)?.let { back.add(t.rel to it) }
            act.runOnUiThread {
                val ch = HashMap<String, Any?>()
                for ((old, new) in back) { act.sync.localPdfRestored(new); for (k in listOf("M:", "S:d:")) undo[k + old]?.let { ch[k + new] = it } }
                if (ch.isNotEmpty()) Meta.put(ch)
                lib.render()
                if (back.size < gone.size) act.toast("${gone.size - back.size}개는 되살리지 못했어요.")
            }
        }
    }

    // ------------------------------------------------------------------------------------ holding and dragging
    private class Held(val cell: Library.Cell, val x: Float, val y: Float)
    private var held: Held? = null
    private var fx = 0f; private var fy = 0f
    val dragging get() = drag != null

    /** A finger (or the pen) was held on a tile. */
    fun hold(c: Library.Cell) {
        c.view.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
        if (!can(c)) { if (!on) c.menu(c.view); return }
        lib.root.letGo()          // the list and the tile are done with this touch; it is followed here from now on
        held = Held(c, fx, fy)
        enter()
        picked.add(c.key); mark()
    }

    /** Every touch on the library comes through here; true = it was one of a hold or a drag. */
    fun touch(e: MotionEvent): Boolean {
        if (e.actionMasked != MotionEvent.ACTION_POINTER_DOWN && e.actionMasked != MotionEvent.ACTION_POINTER_UP) { fx = e.x; fy = e.y }
        if (e.actionMasked == MotionEvent.ACTION_DOWN && held != null) { stopDrag(); held = null }
        val h = held ?: return false
        when (e.actionMasked) {
            MotionEvent.ACTION_MOVE -> if (drag == null && hypot(e.x - h.x, e.y - h.y) > 14 * dp) startDrag(h.cell)
            MotionEvent.ACTION_UP -> { held = null; drag?.let { drop(it) } }
            MotionEvent.ACTION_CANCEL -> { held = null; drag?.let { giveBack(it) } }
        }
        return true
    }

    private class Card(val key: String, val bmp: Bitmap, var from: RectF, val turn: Float) { var x = from.centerX(); var y = from.centerY() }
    private class Target(val view: View, val cell: Library.Cell?, val path: String, val star: Boolean = false, val up: Boolean = false)

    /** What is being carried: up to three pictures that follow the finger, the rest is a number. */
    private inner class Drag(val main: Library.Cell, val cards: List<Card>, val n: Int, val home: String) : View(act), Choreographer.FrameCallback {
        val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
        var lift = 0f          // 0 = in their places .. 1 = in the hand
        var target: Target? = null
        var since = 0L         // when the finger came over the target
        var quietX = -1e6f; var quietY = -1e6f      // where a folder opened by itself: nothing under the finger counts until it moves on
        var out: RectF? = null; var outT = 0f; var fade = 1f
        private var last = 0L
        private var carry = 0f
        var live = true
        val size = min(1f, 150 * dp / max(1f, cards[0].from.width())) * 0.82f

        override fun doFrame(now: Long) {
            if (!live) return
            val dt = if (last == 0L) 16f else ((now - last) / 1e6f).coerceIn(1f, 40f); last = now
            for ((i, c) in cards.withIndex()) {
                val k = 1f - exp(-dt / (14f + 22f * i))
                c.x += (fx - c.x) * k; c.y += (fy - 26 * dp - c.y) * k
            }
            if (out == null) { scrollAtEdge(dt); look() }
            invalidate()
            Choreographer.getInstance().postFrameCallback(this)
        }
        private fun scrollAtEdge(dt: Float) {
            val r = Motion.rectIn(lib.scroll, lib.root); val z = 70 * dp
            if (fx < r.left || lift < 1f) return
            val v = if (fy < r.top + z && fy > r.top - 20 * dp) -(r.top + z - fy) / z else if (fy > r.bottom - z) (fy - r.bottom + z) / z else 0f
            carry += v.coerceIn(-1f, 1f) * dt * 1.5f * dp
            val px = carry.toInt(); if (px != 0) { carry -= px; lib.scroll.scrollBy(0, px) }
        }
        private fun look() {
            val t = if (hypot(fx - quietX, fy - quietY) < 22 * dp) null else targetAt(fx, fy)
            val o = target
            if (t?.view !== o?.view) {
                o?.let { hover(it, false) }
                target = t; since = android.os.SystemClock.uptimeMillis()
                t?.let { hover(it, true); performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
            } else if (t != null && !t.star && android.os.SystemClock.uptimeMillis() - since > OPEN_MS) {
                // held there: it opens, and what is carried can be put further inside
                if (!t.up && t.cell == null && lib.nav == "docs" && lib.folder == null && !lib.searching) return
                hover(t, false); target = null; quietX = fx; quietY = fy
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                lib.go("docs", t.path.ifEmpty { null })
            }
        }
        override fun onDraw(c: Canvas) {
            val o = out
            for (i in cards.indices.reversed()) {
                val k = cards[i]
                val w0 = k.from.width(); val h0 = k.from.height()
                var cx = Motion.mix(k.from.centerX(), k.x, lift); var cy = Motion.mix(k.from.centerY(), k.y, lift)
                var s = Motion.mix(1f, size, lift); var turn = k.turn * lift
                if (o != null) { cx = Motion.mix(cx, o.centerX(), outT); cy = Motion.mix(cy, o.centerY(), outT); s = Motion.mix(s, o.width() / w0, outT); turn *= 1f - outT }
                c.save(); c.translate(cx, cy); c.rotate(turn); c.scale(s, s)
                p.alpha = (255 * fade).toInt()
                c.drawBitmap(k.bmp, -w0 / 2, -h0 / 2, p)
                c.restore()
            }
            if (n > 1 && o == null) {
                val k = cards[0]; val r = 13 * dp * lift
                val x = Motion.mix(k.from.centerX(), k.x, lift) + k.from.width() * size * 0.36f; val y = Motion.mix(k.from.centerY(), k.y, lift) - k.from.height() * size * 0.4f
                p.color = Pal.ACCENT; p.alpha = 255; c.drawCircle(x, y, r, p)
                p.color = Color.WHITE; p.textSize = 13.5f * dp * lift; p.textAlign = Paint.Align.CENTER; p.typeface = Typeface.DEFAULT_BOLD
                c.drawText("$n", x, y - (p.ascent() + p.descent()) / 2, p); p.color = Color.BLACK
            }
        }
    }
    private var drag: Drag? = null

    private fun picture(v: View): Bitmap = Bitmap.createBitmap(max(1, v.width), max(1, v.height), Bitmap.Config.ARGB_8888).also { b -> val c = Canvas(b); v.draw(c) }

    private fun startDrag(main: Library.Cell) {
        val m = lib.cells[main.key] ?: return
        val others = picked.filter { it != m.key }.mapNotNull { lib.cells[it] }
        fun card(c: Library.Cell, turn: Float) = Card(c.key, picture(c.art), Motion.rectIn(c.art, lib.root), turn)
        val cards = listOf(card(m, 0f)) + others.sortedBy { o -> val a = Motion.rectIn(o.view, lib.root); abs(a.centerX() - fx) + abs(a.centerY() - fy) }.take(2).mapIndexed { i, c -> card(c, if (i == 0) -7f else 6f) }
        val d = Drag(m, cards, picked.size, if (lib.nav == "docs") lib.folder ?: "" else "?")
        drag = d
        d.elevation = 20 * dp
        lib.root.addView(d, FrameLayout.LayoutParams(-1, -1))
        for (k in picked) lib.cells[k]?.view?.alpha = GHOST
        // the buttons make room while something is carried
        Motion.run(190) { t -> d.lift = t; if (on) { bar.alpha = min(bar.alpha, 1f - t); bar.translationY = t * 50 * dp } }
        Choreographer.getInstance().postFrameCallback(d)
    }

    private fun targetAt(x: Float, y: Float): Target? {
        fun over(v: View, pad: Float = 0f): Boolean { if (v.visibility != View.VISIBLE || !v.isAttachedToWindow) return false; val r = Motion.rectIn(v, lib.root); r.inset(-pad, -pad); return r.contains(x, y) }
        lib.navViews["docs"]?.let { v -> if (over(v)) return Target(v, null, "") }
        lib.navViews["fav"]?.let { v -> if (over(v)) return Target(v, null, "", star = true) }
        val f = lib.folder
        if (f != null && over(lib.backBtn, 8 * dp)) return Target(lib.backBtn, null, folders.parentOf(f) ?: "", up = true)
        val s = Motion.rectIn(lib.scroll, lib.root)
        if (!s.contains(x, y)) return null
        for (c in lib.cells.values) if (c.folder != null && c.key !in picked && over(c.view)) return if (fits(c.folder)) Target(c.view, c, c.folder) else null
        return null
    }
    private fun hover(t: Target, on: Boolean) {
        val fv = t.cell?.art as? FolderView
        if (fv != null) {
            val a = fv.open; val b = if (on) 1f else 0f; val s0 = fv.scaleX; val s1 = if (on) 1.09f else 1f
            (fv.tag as? Motion.Run)?.cancel()
            fv.tag = Motion.run(170, ease = if (on) Motion.SPRING else Ui.EASE) { q -> fv.open = Motion.mix(a, b, q).coerceIn(0f, 1.2f); fv.scaleX = Motion.mix(s0, s1, q); fv.scaleY = fv.scaleX }
        } else {
            t.view.foreground = if (on) Ui.roundLine(Pal.SEL, 13f, Pal.ACCENT, act) else null
            t.view.scaleX = if (on) 1.03f else 1f; t.view.scaleY = t.view.scaleX
        }
    }

    private fun drop(d: Drag) {
        val t = d.target
        if (t != null && (t.star || fits(t.path))) {
            lib.freeze()
            val r = Motion.rectIn(t.cell?.art ?: t.view, lib.root)
            val w = if (t.cell != null) r.width() * 0.5f else min(r.width(), r.height()) * 0.6f
            t.view.performHapticFeedback(HapticFeedbackConstants.CONFIRM)
            fly(d, RectF(r.centerX() - w / 2, r.centerY() - w / 2, r.centerX() + w / 2, r.centerY() + w / 2), 180, true, els = { lib.thaw() }) {
                hover(t, false); stopDrag(); barRun?.cancel(); bar.alpha = 0f; lib.thaw()
                if (t.star) star(true) else move(t.path.ifEmpty { null })
            }
            return
        }
        // let go in a folder that opened on the way: it goes in there
        val here = lib.folder ?: ""
        if (lib.nav == "docs" && d.home != here && lib.folder != null && fits(here) && fx > Motion.rectIn(lib.scroll, lib.root).left) {
            fly(d, RectF(d.cards[0].x - 40 * dp, d.cards[0].y - 40 * dp, d.cards[0].x + 40 * dp, d.cards[0].y + 40 * dp), 130, true) { stopDrag(); barRun?.cancel(); bar.alpha = 0f; move(lib.folder) }
            return
        }
        giveBack(d)
    }
    /** nothing to drop it on: it goes back to where it was, still chosen */
    private fun giveBack(d: Drag) {
        d.target?.let { hover(it, false) }; d.target = null
        val c = lib.cells[d.main.key]
        if (c == null) { fly(d, RectF(fx - 20 * dp, fy - 20 * dp, fx + 20 * dp, fy + 20 * dp), 150, true) { leave() }; return }
        d.out = null
        val a = d.lift
        // (every picture to its own place, also when the list was scrolled meanwhile: the way it came, backwards)
        for (k in d.cards) lib.cells[k.key]?.let { k.from = Motion.rectIn(it.art, lib.root) }
        Motion.run(200, end = { if (drag === d) { stopDrag(); mark() } }) { t -> d.lift = a * (1f - t) }
        d.quietX = fx; d.quietY = fy
    }
    private fun fly(d: Drag, to: RectF, ms: Long, fade: Boolean, els: () -> Unit = {}, end: () -> Unit) {
        d.out = to
        Motion.run(ms, end = { if (drag === d) end() else els() }) { t -> d.outT = t; if (fade) d.fade = 1f - Motion.part(t, 0.45f, 1f) }
    }
    private fun stopDrag() {
        val d = drag ?: return
        drag = null; d.live = false
        d.target?.let { hover(it, false) }
        lib.root.removeView(d)
        for (c in lib.cells.values) c.view.alpha = 1f
        if (on) { barRun?.cancel(); barRun = Motion.run(160) { t -> bar.alpha = t; bar.translationY = (1f - t) * 50 * dp } }
    }

    companion object {
        private const val GHOST = 0.28f
        /** held over a folder this long, it opens */
        private const val OPEN_MS = 750L
    }
}
