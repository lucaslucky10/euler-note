package com.sidetab.notes

import android.graphics.Rect
import android.graphics.RectF
import android.view.Choreographer
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.animation.Interpolator
import android.view.animation.OvershootInterpolator

/** Movement that shows where something went (a page into its tile, a document into a folder). It runs on
 *  its own clock: the tablet's "animation scale" in the developer options is set to off here, for quicker
 *  windows, and would turn these into jumps. They are kept short for the same reason. */
object Motion {
    val SPRING = OvershootInterpolator(1.7f)

    class Run internal constructor(private val ms: Long, private val delay: Long, private val ease: Interpolator, private val end: () -> Unit, private val frame: (Float) -> Unit) : Choreographer.FrameCallback {
        private var last = 0L
        private var at = 0f
        var running = true; private set
        internal fun start(): Run { if (delay == 0L) frame(0f); Choreographer.getInstance().postFrameCallback(this); return this }
        override fun doFrame(now: Long) {
            if (!running) return
            // a frame that came late (the list was just laid out) does not make it skip ahead
            if (last != 0L) at += ((now - last) / 1e6f).coerceIn(0f, 25f)
            last = now
            val t = ((at - delay) / ms).coerceIn(0f, 1f)
            if (at >= delay) frame(if (t >= 1f) 1f else ease.getInterpolation(t))
            if (t >= 1f) { running = false; end() } else if (running) Choreographer.getInstance().postFrameCallback(this)
        }
        /** stops where it is; what was to happen at the end does not */
        fun cancel() { running = false; Choreographer.getInstance().removeFrameCallback(this) }
        /** to the end at once */
        fun finish() { if (!running) return; cancel(); frame(1f); end() }
    }

    fun run(ms: Long, delay: Long = 0, ease: Interpolator = Ui.EASE, end: () -> Unit = {}, frame: (Float) -> Unit) = Run(ms, delay, ease, end, frame).start()

    fun mix(a: Float, b: Float, t: Float) = a + (b - a) * t
    /** 0..1 over the part from..to of t */
    fun part(t: Float, from: Float, to: Float) = ((t - from) / (to - from)).coerceIn(0f, 1f)
    fun mix(a: RectF, b: RectF, t: Float, out: RectF) { out.set(mix(a.left, b.left, t), mix(a.top, b.top, t), mix(a.right, b.right, t), mix(a.bottom, b.bottom, t)) }

    /** where `v` is inside `anc` (scrolling counted, its own translation not) */
    fun rectIn(v: View, anc: ViewGroup): RectF {
        val r = Rect(0, 0, v.width, v.height)
        return try { anc.offsetDescendantRectToMyCoords(v, r); RectF(r) } catch (e: IllegalArgumentException) { RectF() }
    }

    /** once `v` has its places: now when it has them already, else right before it is drawn */
    fun laidOut(v: View, f: () -> Unit) {
        if (v.width > 0 && !v.isLayoutRequested) { f(); return }
        v.viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean { v.viewTreeObserver.removeOnPreDrawListener(this); f(); return true }
        })
        v.invalidate()
    }
}
