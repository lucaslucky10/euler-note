package com.sidetab.notes

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import java.io.File
import java.security.MessageDigest
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** A picture with a frame over it: drag the frame's corners and sides to choose the part to keep. */
class CropView(ctx: Context, private val bmp: Bitmap) : View(ctx) {
    /** the part kept, as fractions of the picture (0..1) */
    val crop = RectF(0f, 0f, 1f, 1f)
    private val dp = resources.displayMetrics.density
    private val img = RectF()
    private val p = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private var grab = 0            // bits: 1 left, 2 top, 4 right, 8 bottom; 15 = the whole frame
    private var lx = 0f; private var ly = 0f

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        val pad = 22 * dp
        val k = min((w - 2 * pad) / bmp.width, (h - 2 * pad) / bmp.height)
        val bw = bmp.width * k; val bh = bmp.height * k
        img.set((w - bw) / 2, (h - bh) / 2, (w + bw) / 2, (h + bh) / 2)
    }

    private fun frame() = RectF(img.left + crop.left * img.width(), img.top + crop.top * img.height(), img.left + crop.right * img.width(), img.top + crop.bottom * img.height())

    override fun onDraw(c: Canvas) {
        p.style = Paint.Style.FILL; p.color = Color.WHITE; c.drawRect(img, p)
        c.drawBitmap(bmp, null, img, p)
        val f = frame()
        // what is cut away: dimmed
        p.color = 0x99101216.toInt()
        c.drawRect(img.left, img.top, img.right, f.top, p); c.drawRect(img.left, f.bottom, img.right, img.bottom, p)
        c.drawRect(img.left, f.top, f.left, f.bottom, p); c.drawRect(f.right, f.top, img.right, f.bottom, p)
        p.style = Paint.Style.STROKE; p.color = Color.WHITE; p.strokeWidth = 1.5f * dp; c.drawRect(f, p)
        p.color = 0x66FFFFFF; p.strokeWidth = 1f * dp
        for (i in 1..2) { c.drawLine(f.left + f.width() * i / 3, f.top, f.left + f.width() * i / 3, f.bottom, p); c.drawLine(f.left, f.top + f.height() * i / 3, f.right, f.top + f.height() * i / 3, p) }
        // corners and the middle of each side: thick marks to take hold of
        p.color = Pal.ACCENT; p.strokeWidth = 4.5f * dp; p.strokeCap = Paint.Cap.ROUND
        val a = min(22 * dp, min(f.width(), f.height()) / 3)
        for ((x, sx) in listOf(f.left to 1f, f.right to -1f)) for ((y, sy) in listOf(f.top to 1f, f.bottom to -1f)) { c.drawLine(x, y, x + a * sx, y, p); c.drawLine(x, y, x, y + a * sy, p) }
        c.drawLine(f.centerX() - a / 2, f.top, f.centerX() + a / 2, f.top, p); c.drawLine(f.centerX() - a / 2, f.bottom, f.centerX() + a / 2, f.bottom, p)
        c.drawLine(f.left, f.centerY() - a / 2, f.left, f.centerY() + a / 2, p); c.drawLine(f.right, f.centerY() - a / 2, f.right, f.centerY() + a / 2, p)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        val f = frame()
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                val r = 30 * dp
                grab = 0
                if (abs(ev.x - f.left) < r && ev.y > f.top - r && ev.y < f.bottom + r) grab = grab or 1
                if (abs(ev.x - f.right) < r && ev.y > f.top - r && ev.y < f.bottom + r) grab = grab or 4
                if (abs(ev.y - f.top) < r && ev.x > f.left - r && ev.x < f.right + r) grab = grab or 2
                if (abs(ev.y - f.bottom) < r && ev.x > f.left - r && ev.x < f.right + r) grab = grab or 8
                // a narrow frame: both sides are within reach, take the nearer one
                if (grab and 5 == 5) grab = grab and (if (abs(ev.x - f.left) < abs(ev.x - f.right)) 4.inv() else 1.inv())
                if (grab and 10 == 10) grab = grab and (if (abs(ev.y - f.top) < abs(ev.y - f.bottom)) 8.inv() else 2.inv())
                if (grab == 0 && f.contains(ev.x, ev.y)) grab = 15
                lx = ev.x; ly = ev.y
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = (ev.x - lx) / img.width(); val dy = (ev.y - ly) / img.height()
                lx = ev.x; ly = ev.y
                val least = 0.04f
                if (grab == 15) {
                    val mx = dx.coerceIn(-crop.left, 1f - crop.right); val my = dy.coerceIn(-crop.top, 1f - crop.bottom)
                    crop.offset(mx, my)
                } else {
                    if (grab and 1 != 0) crop.left = (crop.left + dx).coerceIn(0f, crop.right - least)
                    if (grab and 4 != 0) crop.right = (crop.right + dx).coerceIn(crop.left + least, 1f)
                    if (grab and 2 != 0) crop.top = (crop.top + dy).coerceIn(0f, crop.bottom - least)
                    if (grab and 8 != 0) crop.bottom = (crop.bottom + dy).coerceIn(crop.top + least, 1f)
                }
                invalidate()
            }
        }
        return true
    }
}

/** "자르기" for a picture on the page (a graph, a pasted or lifted picture): keeps the chosen part. */
class CropPanel(private val act: MainActivity, private val root: FrameLayout) {
    private val dp = act.resources.displayMetrics.density
    private var layer: View? = null
    val showing get() = layer != null

    fun close() { val l = layer ?: return; layer = null; l.animate().alpha(0f).setDuration(130).withEndAction { root.removeView(l) } }

    fun show(d: OpenDoc, pic: Stroke) {
        if (layer != null) return
        val src = pic.src ?: return
        val file = Pictures.file(d, src)
        val bmp = try { BitmapFactory.decodeFile(file.path) } catch (e: Throwable) { null }
        if (bmp == null) { act.toast("그림을 아직 받지 못했어요. 잠시 뒤 다시 해 주세요."); return }
        val l = FrameLayout(act).apply { setBackgroundColor(0xE614161A.toInt()); isClickable = true; elevation = 40 * dp; alpha = 0f }
        val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
        val cv = CropView(act, bmp)
        col.addView(cv, LinearLayout.LayoutParams(-1, 0, 1f))
        val row = LinearLayout(act).apply { gravity = Gravity.CENTER; setPadding((16 * dp).toInt(), (8 * dp).toInt(), (16 * dp).toInt(), (18 * dp).toInt()) }
        row.addView(act.dlg.pill("취소", false) { close() }, LinearLayout.LayoutParams((150 * dp).toInt(), -2))
        row.addView(act.dlg.pill("자르기", true) {
            val c = cv.crop
            if (c.width() > 0.995f && c.height() > 0.995f) { close(); return@pill }
            val x = (c.left * bmp.width).toInt().coerceIn(0, bmp.width - 1); val y = (c.top * bmp.height).toInt().coerceIn(0, bmp.height - 1)
            val w = max(1, min(bmp.width - x, (c.width() * bmp.width).toInt())); val h = max(1, min(bmp.height - y, (c.height() * bmp.height).toInt()))
            try {
                val cut = Bitmap.createBitmap(bmp, x, y, w, h)
                val bytes = java.io.ByteArrayOutputStream().also { cut.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
                val name = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) } + ".png"
                val dir = d.store.imgDir(d.file); dir.mkdirs()
                File(dir, name).writeBytes(bytes)
                close()
                if (act.doc === d) act.view.cropPicture(pic.id, c, name)
            } catch (e: Throwable) { act.toast("자르지 못했어요.") }
        }, LinearLayout.LayoutParams((150 * dp).toInt(), -2).apply { leftMargin = (12 * dp).toInt() })
        col.addView(row)
        l.addView(col, FrameLayout.LayoutParams(-1, -1))
        root.addView(l, FrameLayout.LayoutParams(-1, -1))
        layer = l
        l.animate().alpha(1f).setDuration(150)
    }
}
