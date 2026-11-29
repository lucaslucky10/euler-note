package com.sidetab.notes

import android.os.Handler
import android.os.Looper
import java.io.File

/** A PDF that is open for writing: its pages, its notes, undo / redo, and saving. */
class OpenDoc(val store: Store, val file: File) {
    val rel: String = store.rel(file)
    val name: String = Store.title(file.name)
    /** A HWP document: shown through the PDF a computer made of it. It can be written on, but that
     *  ink lives only while it is open: nothing is saved or sent. */
    val hwp: Boolean = store.isHwp(file)
    private val t0 = android.os.SystemClock.elapsedRealtime()
    val pdf = PdfSource(store.viewFile(file))
    private val t1 = android.os.SystemClock.elapsedRealtime()
    val notes: Notes = if (hwp) Notes() else store.loadNotes(file)
    init { android.util.Log.i("SideTab", "open ${file.name}: pdf ${t1 - t0} ms (${pdf.pageCount} pages), notes ${android.os.SystemClock.elapsedRealtime() - t1} ms (${notes.strokes.size} strokes)") }
    val template: String = if (hwp) "" else store.template(file)
    private val undoStack = ArrayDeque<Pair<List<Op>, List<Op>>>()
    private val redoStack = ArrayDeque<Pair<List<Op>, List<Op>>>()
    private val main = Handler(Looper.getMainLooper())
    private var dirty = false
    /** Told which pages' ink changed: every view that shows this document (two, side by side, can). */
    val watchers = ArrayList<(Set<Int>) -> Unit>()
    /** the watcher that made the change itself and does not need to hear about it */
    var quiet: ((Set<Int>) -> Unit)? = null
    /** set while a freshly written pen stroke is being added: the other views draw just that stroke
     *  on top instead of making the page's ink again */
    var hint: Stroke? = null
    private fun changed(pages: Set<Int>) { for (w in watchers.toList()) if (w !== quiet) w(pages) }
    /** every edit made here (for sending to the computers) */
    var onOp: ((Op) -> Unit)? = null
    var onUndoState: (() -> Unit)? = null
    /** true while a pen is writing (in any view): the full notes file is not written then */
    val busyChecks = ArrayList<() -> Boolean>()
    val busy: () -> Boolean = { busyChecks.any { it() } }

    val canUndo get() = undoStack.isNotEmpty()
    val canRedo get() = redoStack.isNotEmpty()

    private val saver = object : Runnable {
        override fun run() {
            if (!dirty) return
            if (busy()) { main.postDelayed(this, 1500); return }
            saveNow()
        }
    }

    private fun exec(ops: List<Op>) {
        val pages = HashSet<Int>()
        for (op in ops) {
            pages.addAll(notes.apply(op))
            if (hwp) continue
            store.journal(file, op)        // on disk at once
            onOp?.invoke(op)
        }
        if (!hwp) {
            dirty = true
            main.removeCallbacks(saver)
            main.postDelayed(saver, 6000)
        }
        android.util.Log.i("SideTab", "edit: ${ops.joinToString { if (it is Op.Add) "+${it.strokes.size}" else "-${(it as Op.Del).ids.size}" }} -> ${notes.strokes.size} strokes")
        changed(pages)
    }

    fun doOps(redo: List<Op>, undo: List<Op>) {
        exec(redo)
        undoStack.addLast(redo to undo)
        if (undoStack.size > 300) undoStack.removeFirst()
        redoStack.clear()
        onUndoState?.invoke()
    }

    fun undo(): Boolean {
        val e = undoStack.removeLastOrNull() ?: return false
        exec(e.second); redoStack.addLast(e); onUndoState?.invoke(); return true
    }

    fun redo(): Boolean {
        val e = redoStack.removeLastOrNull() ?: return false
        exec(e.first); undoStack.addLast(e); onUndoState?.invoke(); return true
    }

    /** The pages of the PDF are about to change: every stroke moves to the page it will be on
     *  (`to(page)` = its new page, or -1 when that page is taken out; those strokes are erased).
     *  Goes out to the computers like any edit. Undo starts over: the steps kept were for the old pages. */
    fun movePages(to: (Int) -> Int) {
        val gone = ArrayList<String>(); val moved = ArrayList<Stroke>()
        for (s in notes.strokes.values) {
            val p = to(s.pg)
            if (p < 0) gone.add(s.id) else if (p != s.pg) moved.add(s.copy().also { it.pg = p })
        }
        val ops = ArrayList<Op>()
        if (gone.isNotEmpty()) ops.add(Op.Del(gone))
        if (moved.isNotEmpty()) ops.add(Op.Add(moved))
        if (ops.isNotEmpty()) exec(ops)
        undoStack.clear(); redoStack.clear(); onUndoState?.invoke()
    }

    /** An edit that came from a computer (someone wrote there, or a merge). */
    fun applyRemote(op: Op) {
        if (hwp) return
        val pages = notes.apply(op)
        store.journal(file, op)
        dirty = true
        main.removeCallbacks(saver); main.postDelayed(saver, 6000)
        changed(pages)
    }

    /** Another copy of these notes joined in. */
    fun mergeRemote(other: Notes): Boolean {
        if (hwp || !notes.merge(other)) return false
        dirty = true
        saveNow()
        changed((0 until pdf.pageCount).toSet())
        return true
    }

    fun saveNow() {
        if (!dirty) return
        dirty = false
        main.removeCallbacks(saver)
        val snap = notes.snapshot(); val n = notes.strokes.size
        store.saveNotes(file) {
            val t = android.os.SystemClock.elapsedRealtime()
            val js = snap().toString()
            android.util.Log.i("SideTab", "save ${file.name}: $n strokes, ${js.length / 1024} KB in ${android.os.SystemClock.elapsedRealtime() - t} ms (off the main thread)")
            js
        }
    }

    fun close() {
        saveNow()
        pdf.close()
    }
}
