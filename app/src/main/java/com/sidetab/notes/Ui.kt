package com.sidetab.notes

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.animation.OvershootInterpolator
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.graphics.PathParser

/** 24 x 24 outline icons, one path per "|" (drawn with a round 1.8 pt stroke). */
object Icons {
    const val PEN = "M4 20l4-1 11-11-3-3L5 16z|M14 6l3 3"
    const val HL = "M5 19h6|M8 16l-2-2 9-9 4 4-9 9z"
    const val PENCIL = "M4 20l1.3-4.6L15.6 5.1a1.5 1.5 0 0 1 2.1 0l1.2 1.2a1.5 1.5 0 0 1 0 2.1L8.6 18.7z|M13.6 7.1l3.3 3.3|M5.3 15.4l3.3 3.3|M4 20l2-.6"
    const val LASER = "M12 9.6a2.4 2.4 0 1 0 0 4.8a2.4 2.4 0 0 0 0-4.8z|M12 3v3|M12 18v3|M3 12h3|M18 12h3|M5.6 5.6l2.1 2.1|M16.3 16.3l2.1 2.1|M18.4 5.6l-2.1 2.1|M7.7 16.3l-2.1 2.1"
    const val ERASER = "M7 19h12|M5 15l8-9 6 6-6 7H9z"
    const val LASSO = "M12 5c4.5 0 8 2.2 8 5s-3.5 5-8 5-8-2.2-8-5 3.5-5 8-5z|M7 14c-1 2 0 4 2 5"
    /** a dashed box: a part of the page, as it looks */
    const val REGION = "M4 7V4h3|M10.5 4h3|M17 4h3v3|M20 10.5v3|M20 17v3h-3|M13.5 20h-3|M7 20H4v-3|M4 13.5v-3"
    const val SEARCH = "M10.5 4a6.5 6.5 0 1 0 0 13a6.5 6.5 0 0 0 0-13z|M15.5 15.5L20 20"
    const val UNDO = "M8 7L4 11l4 4|M4 11h10a5 5 0 0 1 0 10h-3"
    const val REDO = "M16 7l4 4-4 4|M20 11H10a5 5 0 0 0 0 10h3"
    const val FILES = "M3.5 6.5h6l2 2h9v10h-17z"
    const val PLUS = "M12 5v14|M5 12h14"
    const val CLOSE = "M6 6l12 12|M18 6L6 18"
    const val MORE = "M5 12h.01|M12 12h.01|M19 12h.01"
    const val SPARK = "M12 4.5l2 5.5 5.5 2-5.5 2-2 5.5-2-5.5-5.5-2 5.5-2z"
    const val SYNC_OK = "M5 12a7 7 0 0 1 12-5l2 2|M19 5v4h-4|M19 12a7 7 0 0 1-12 5l-2-2|M5 19v-4h4"
    const val CLOUD = "M7 18h10a4 4 0 0 0 .5-8A6 6 0 0 0 6 9.5 4.3 4.3 0 0 0 7 18z"
    const val CLOUD_OFF = "M7 18h10a4 4 0 0 0 .5-8A6 6 0 0 0 6 9.5 4.3 4.3 0 0 0 7 18z|M4 4l16 16"
    const val GRID = "M4.5 4.5h6v6h-6z|M13.5 4.5h6v6h-6z|M4.5 13.5h6v6h-6z|M13.5 13.5h6v6h-6z"
    const val LIST = "M4 6.5h.01|M8 6.5h12|M4 12h.01|M8 12h12|M4 17.5h.01|M8 17.5h12"
    const val BACK = "M14.5 5.5L8 12l6.5 6.5"
    const val DOWN = "M6 9.5l6 6 6-6"
    const val STAR = "M12 4l2.5 5.1 5.6.8-4 3.9.9 5.6-5-2.7-5 2.7.9-5.6-4-3.9 5.6-.8z"
    const val FOLDER = "M3.5 7.5a2 2 0 0 1 2-2h3.6l2 2.2h7.4a2 2 0 0 1 2 2v7.8a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2z"
    const val FOLDER_PLUS = "M3.5 7.5a2 2 0 0 1 2-2h3.6l2 2.2h7.4a2 2 0 0 1 2 2v7.8a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2z|M12 11v5|M9.5 13.5h5"
    const val FOLDER_MOVE = "M3.5 7.5a2 2 0 0 1 2-2h3.6l2 2.2h7.4a2 2 0 0 1 2 2v7.8a2 2 0 0 1-2 2h-13a2 2 0 0 1-2-2z|M9 13.5h6|M13 11.5l2 2-2 2"
    const val DOC = "M6.5 3.5h7.5l4 4v13h-11.500z|M14 3.500v4h4"
    const val NOTE_PLUS = "M6.5 3.5h7.5l4 4v13h-11.500z|M14 3.500v4h4|M12.250 11v5.500|M9.500 13.750h5.500"
    const val TRASH = "M5 7h14|M9.5 7V5h5v2|M7 7l.8 12.500h8.400L17 7|M10.250 10.500v5.500|M13.750 10.500v5.500"
    const val EDIT = "M5 19h3.500L18.700 8.800a1.800 1.800 0 0 0 0-2.500l-1-1a1.800 1.800 0 0 0-2.500 0L5 15.500z|M13.500 7l3.500 3.500"
    const val PALETTE = "M12 4a8 8 0 1 0 0 16c1.200 0 1.800-.800 1.800-1.700 0-1-.900-1.300-.900-2.300 0-1 .800-1.600 1.800-1.600H17a3 3 0 0 0 3-3C20 7 16.400 4 12 4z|M8 12h.01|M10 8.500h.01|M14.500 8.500h.01"
    const val COPY = "M9 9h10v10H9z|M5 15V5h10"
    const val PICTURE = "M4.500 5.500h15v13h-15z|M4.500 16l4.500-4.500 3.500 3.500 2.500-2.500 4.500 4.500|M15.500 9.500h.010"
    const val PASTE = "M7 5.500h10v14.500H7z|M9.500 5.500V4h5v1.500|M10 11h4|M10 14.500h4"
    const val SPLIT = "M4 5.500h16v13H4z|M12 5.500v13"
    const val FIT = "M4 12h16|M7 9l-3 3 3 3|M17 9l3 3-3 3"
    const val EXPORT = "M12 15V4.500|M8.500 8L12 4.500 15.500 8|M5 13v6.500h14V13"
    const val IMPORT = "M12 4.500V15|M8.500 11.500L12 15l3.500-3.500|M5 13v6.500h14V13"
    const val LAPTOP = "M5.500 6h13v9h-13z|M3 18.500h18"
    const val CLOCK = "M12 4a8 8 0 1 0 0 16a8 8 0 0 0 0-16z|M12 8v4.500l3 1.800"
    const val SETTINGS = "M12 9a3 3 0 1 0 0 6a3 3 0 0 0 0-6z|M12 3.500v2.500|M12 18v2.500|M3.500 12H6|M18 12h2.500|M6 6l1.800 1.800|M16.200 16.200L18 18|M18 6l-1.800 1.800|M7.800 16.200L6 18"
    const val SELECT_ALL = "M5 5h14v14H5z|M8.500 12l2.500 2.500 4.500-5"
    const val CHECK = "M5.500 12.500l4.500 4.500 8.500-10"
    const val MATH = "M5 8.500h6|M8 5.500v6|M13.500 8.500h5.500|M5.500 15l5 5|M10.500 15l-5 5|M13.500 16h5.500|M13.500 19h5.500"
    const val SHAPES = "M4.500 12.500h8v7h-8z|M16.500 4.500a3.500 3.500 0 1 0 0 7a3.500 3.500 0 0 0 0-7z|M8.500 4l3.500 5.500H5z"
    const val ZIGZAG = "M4 15l3-6 3.500 6 3.500-6 3 6 3-6"
    const val PAGE_PLUS = "M6.500 3.500h11v17h-11z|M12 9v6|M9 12h6"
    const val GRAPH = "M4.500 4v15.500H20|M6.500 16.500c3-9 5-9 7-3.500s3.500 3 5.500-6"
    const val TRANSLATE = "M4 6.500h9|M8.500 4.500v2|M11 6.500c-.800 3.500-3 6-6.500 7.500|M6.500 9.500c1 2 2.800 3.500 5 4.300|M12.500 19.500l3.750-9 3.750 9|M13.800 16.500h4.900"
    const val EXAM = "M6.500 3.500h11v17h-11z|M9.200 12.300l2 2 3.700-4.600"
    const val PAGES = "M4 5.500h16v13H4z|M9.500 5.500v13|M6.200 9h1.300|M6.200 12h1.300|M6.200 15h1.300"
    const val FULL = "M4.500 9V4.500H9|M15 4.500h4.500V9|M19.500 15v4.500H15|M9 19.500H4.500V15"
    const val FULL_EXIT = "M9 4.500V9H4.500|M15 4.500V9h4.500|M19.500 15H15v4.500|M4.500 15H9v4.500"
    const val HAND = "M5 17c2-5 4-9 5.500-9 1.500 0 .500 5 2 5s1.500-3 3-3 1 4.500 3.500 4.500"
    // small glyphs for folders
    const val G_FLASK = "M9.500 4h5|M10.500 4v5L6.500 17a2 2 0 0 0 1.800 3h7.400a2 2 0 0 0 1.800-3L13.500 9V4"
    const val G_BANK = "M4 9.500L12 5l8 4.500|M5 19h14|M7 11.500v5.500|M10.500 11.500v5.500|M13.500 11.500v5.500|M17 11.500v5.500"
    const val G_CODE = "M9 8l-4 4 4 4|M15 8l4 4-4 4|M13 6l-2 12"
    const val G_CALC = "M6 4h12v16H6z|M9 8h6|M9 12h.01|M12 12h.01|M15 12h.01|M9 16h.01|M12 16h.01|M15 16h.01"
    const val G_BOOK = "M5 5.500c2.500-1 5-1 7 .500 2-1.500 4.500-1.500 7-.500v13c-2.500-1-5-1-7 .500-2-1.500-4.500-1.500-7-.500z|M12 6v13"
    const val G_GLOBE = "M12 4a8 8 0 1 0 0 16a8 8 0 0 0 0-16z|M4 12h16|M12 4c2.500 2.500 2.500 13.500 0 16|M12 4c-2.500 2.500-2.500 13.500 0 16"
    const val G_MUSIC = "M9 17.500V6l9-2v11.500|M9 17.500a2.200 2.200 0 1 1-4.400 0a2.200 2.200 0 0 1 4.400 0z|M18 15.500a2.200 2.200 0 1 1-4.400 0a2.200 2.200 0 0 1 4.400 0z"
    const val G_HEART = "M12 19s-7-4.300-7-9.200A3.800 3.800 0 0 1 12 7.500a3.800 3.800 0 0 1 7 2.300C19 14.700 12 19 12 19z"
    const val G_ATOM = "M12 11.500a.500.500 0 1 0 0 1a.500.500 0 0 0 0-1z|M12 4c2.200 0 4 3.600 4 8s-1.800 8-4 8-4-3.600-4-8 1.800-8 4-8z|M5.100 8c1.100-1.900 5.100-1.700 8.900.500s6 5.600 4.900 7.500-5.100 1.700-8.900-.500S4 9.900 5.100 8z"
    const val G_PEN = PEN
    val FOLDER_GLYPHS = listOf("" to "", "book" to G_BOOK, "calc" to G_CALC, "flask" to G_FLASK, "atom" to G_ATOM, "globe" to G_GLOBE, "bank" to G_BANK,
        "code" to G_CODE, "pen" to G_PEN, "music" to G_MUSIC, "heart" to G_HEART, "star" to STAR)
    fun glyph(name: String) = FOLDER_GLYPHS.firstOrNull { it.first == name }?.second ?: ""
}

/** The colours of the app. Light like paper by day, dark when the tablet is in dark mode. */
object Pal {
    var dark = false; private set
    var BG = 0; var SIDEBAR = 0; var BAR = 0; var CARD = 0; var CARD2 = 0; var CARD3 = 0
    var TEXT = 0; var TEXT2 = 0; var MUTED = 0; var FAINT = 0; var LINE = 0
    var ACCENT = 0; var SEL = 0; var VIOLET = 0; var DANGER = 0; var GOOD = 0; var WARN = 0
    var CANVAS = 0; var POP = 0; var DIM = 0; var PRESS = 0; var CALLOUT = 0

    fun use(dark: Boolean) {
        this.dark = dark
        if (dark) {
            BG = c(0xFF0F0F11); SIDEBAR = c(0xFF151517); BAR = c(0xFF18181B); CARD = c(0xFF202126); CARD2 = c(0xFF2A2B31); CARD3 = c(0xFF34363D)
            TEXT = c(0xFFF2F3F5); TEXT2 = c(0xFFC9CED8); MUTED = c(0xFF9BA1AC); FAINT = c(0xFF5E636E); LINE = c(0xFF2C2D33)
            ACCENT = c(0xFF4C93FF); SEL = c(0x384C93FF); VIOLET = c(0xFF9B87FF); DANGER = c(0xFFFF6B6B); GOOD = c(0xFF57D08A); WARN = c(0xFFFFC857)
            CANVAS = c(0xFF26272C); POP = c(0xFF2A2B31); DIM = c(0x99000000); PRESS = c(0x1FFFFFFF); CALLOUT = c(0xFF3A3C44)
        } else {
            BG = c(0xFFFFFFFF); SIDEBAR = c(0xFFF4F4F8); BAR = c(0xFFFBFBFD); CARD = c(0xFFFFFFFF); CARD2 = c(0xFFF1F2F6); CARD3 = c(0xFFE6E8EE)
            TEXT = c(0xFF1B1C20); TEXT2 = c(0xFF3C3F47); MUTED = c(0xFF868A94); FAINT = c(0xFFB8BBC4); LINE = c(0xFFE4E5EB)
            ACCENT = c(0xFF2F6FED); SEL = c(0x1F2F6FED); VIOLET = c(0xFF7A5CFA); DANGER = c(0xFFE5484D); GOOD = c(0xFF22A565); WARN = c(0xFFE39A0B)
            CANVAS = c(0xFFE9EAEF); POP = c(0xFFFFFFFF); DIM = c(0x4D000000); PRESS = c(0x14000000); CALLOUT = c(0xFF2B2D33)
        }
    }
    private fun c(v: Long) = v.toInt()
    init { use(false) }

    /** black or white, whichever reads better on `bg` */
    fun on(bg: Int): Int {
        val l = (0.299 * Color.red(bg) + 0.587 * Color.green(bg) + 0.114 * Color.blue(bg)) / 255
        return if (l > 0.62) 0xFF1B1C20.toInt() else Color.WHITE
    }
    fun mix(a: Int, b: Int, t: Float): Int = Color.argb(
        (Color.alpha(a) + (Color.alpha(b) - Color.alpha(a)) * t).toInt(), (Color.red(a) + (Color.red(b) - Color.red(a)) * t).toInt(),
        (Color.green(a) + (Color.green(b) - Color.green(a)) * t).toInt(), (Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t).toInt())
}

/** A button drawn from 24 x 24 path data. `on` = the chosen tool. */
class IconView(ctx: Context, data: String, private val sizeDp: Int = 44) : View(ctx) {
    private val dp = resources.displayMetrics.density
    private var paths = data.split("|").map { PathParser.createPathFromPathData(it) }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND }
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val m = Matrix()
    private val p2 = Path()
    var on = false
        set(v) { field = v; invalidate() }
    var tint = Pal.TEXT2
        set(v) { field = v; invalidate() }
    /** the icon filled in (a star that is set) */
    var filled = false
        set(v) { field = v; invalidate() }
    var dim = false
        set(v) { field = v; animate().alpha(if (v) 0.3f else 1f).setDuration(120).start() }
    /** chosen = a soft round patch behind the icon (the tools), not the rounded square */
    var round = false
    /** how much of the button the icon takes (24 units = sizeDp - 2 * pad) */
    var padDp = 11f
    fun setIcon(data: String) { paths = data.split("|").map { PathParser.createPathFromPathData(it) }; invalidate() }

    init { isClickable = true; Ui.press(this, 0.86f) }
    override fun onMeasure(w: Int, h: Int) { val s = (sizeDp * dp).toInt(); setMeasuredDimension(s, s) }
    override fun onDraw(c: Canvas) {
        val s = width.toFloat()
        if (on && round) { bgPaint.color = Pal.SEL; c.drawCircle(s / 2, s / 2, s / 2 - 2 * dp, bgPaint) }
        else if (on) { bgPaint.color = Pal.SEL; val r = 11 * dp; c.drawRoundRect(3 * dp, 3 * dp, s - 3 * dp, s - 3 * dp, r, r, bgPaint) }
        val k = (s - 2 * padDp * dp) / 24f
        m.setScale(k, k); m.postTranslate(padDp * dp, padDp * dp)
        paint.color = if (on) Pal.ACCENT else tint
        paint.strokeWidth = 1.8f * dp
        paint.style = if (filled) Paint.Style.FILL_AND_STROKE else Paint.Style.STROKE
        for (p in paths) { p2.rewind(); p.transform(m, p2); c.drawPath(p2, paint) }
    }
}

/** A colour or pen-width choice. */
class DotView(ctx: Context, var color: Int, dotDp: Float, private val sizeDp: Int = 36) : View(ctx) {
    var dotDp = dotDp
        set(v) { field = v; invalidate() }
    private val dp = resources.displayMetrics.density
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var on = false
        set(v) { field = v; invalidate() }
    /** a rainbow ring instead of one colour ("pick any colour") */
    var rainbow = false
    init { isClickable = true; Ui.press(this, 0.84f) }
    override fun onMeasure(w: Int, h: Int) { val s = (sizeDp * dp).toInt(); setMeasuredDimension(s, s) }
    override fun onDraw(c: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        if (on) { paint.shader = null; paint.style = Paint.Style.STROKE; paint.strokeWidth = 2 * dp; paint.color = Pal.ACCENT; c.drawCircle(cx, cy, width / 2f - 3 * dp, paint) }
        paint.style = Paint.Style.FILL
        if (rainbow) {
            paint.shader = android.graphics.SweepGradient(cx, cy, intArrayOf(0xFFFF4D4D.toInt(), 0xFFFFD43B.toInt(), 0xFF51CF66.toInt(), 0xFF339AF0.toInt(), 0xFFB061FF.toInt(), 0xFFFF4D4D.toInt()), null)
            c.drawCircle(cx, cy, dotDp * dp / 2, paint); paint.shader = null
            paint.color = Pal.BAR; c.drawCircle(cx, cy, dotDp * dp / 2 - 4.5f * dp, paint)
            return
        }
        paint.color = color
        c.drawCircle(cx, cy, dotDp * dp / 2, paint)
        // a pale colour on a pale bar still needs an edge
        fun lum(v: Int) = (0.299f * Color.red(v) + 0.587f * Color.green(v) + 0.114f * Color.blue(v)) / 255f
        if (kotlin.math.abs(lum(color) - lum(Pal.BAR)) < 0.16f) {
            paint.style = Paint.Style.STROKE; paint.strokeWidth = 1 * dp; paint.color = Pal.FAINT; c.drawCircle(cx, cy, dotDp * dp / 2, paint)
        }
    }
}

object Ui {
    val EASE = PathInterpolator(0.2f, 0f, 0f, 1f)
    val MEDIUM: Typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)

    fun round(color: Int, radiusDp: Float, ctx: Context) = GradientDrawable().apply { setColor(color); cornerRadius = radiusDp * ctx.resources.displayMetrics.density }
    fun roundLine(color: Int, radiusDp: Float, line: Int, ctx: Context) = round(color, radiusDp, ctx).apply { setStroke(maxOf(1, (ctx.resources.displayMetrics.density).toInt()), line) }

    /** A rounded surface that shows a ripple where it is pressed. */
    fun rippled(color: Int, radiusDp: Float, ctx: Context) = RippleDrawable(ColorStateList.valueOf(Pal.PRESS), round(color, radiusDp, ctx), round(Color.WHITE, radiusDp, ctx))

    /** Rounded corners that also clip what is inside, with a soft shadow of `elevDp`. */
    fun shape(v: View, radiusDp: Float, elevDp: Float = 0f) {
        val dp = v.resources.displayMetrics.density
        v.outlineProvider = object : ViewOutlineProvider() { override fun getOutline(view: View, o: Outline) { o.setRoundRect(0, 0, view.width, view.height, radiusDp * dp) } }
        v.clipToOutline = true
        v.elevation = elevDp * dp
    }

    /** Pressing makes it a little smaller; letting go springs it back. Does not take the touch. */
    fun press(v: View, scale: Float = 0.96f) {
        v.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> v.animate().scaleX(scale).scaleY(scale).setDuration(90).setInterpolator(EASE).start()
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> v.animate().scaleX(1f).scaleY(1f).setDuration(260).setInterpolator(OvershootInterpolator(3f)).start()
            }
            false
        }
    }

    fun text(ctx: Context, s: String, sizeSp: Float = 14f, color: Int = Pal.TEXT) = TextView(ctx).apply {
        text = s; textSize = sizeSp; setTextColor(color); includeFontPadding = false
    }

    /** A pill button. bg 0 = no background (a quiet text button). */
    fun button(ctx: Context, s: String, bg: Int = Pal.CARD2, fg: Int = Pal.TEXT, click: () -> Unit) = TextView(ctx).apply {
        val dp = ctx.resources.displayMetrics.density
        text = s; textSize = 14f; setTextColor(fg); gravity = Gravity.CENTER; includeFontPadding = false; typeface = MEDIUM
        setPadding((16 * dp).toInt(), (11 * dp).toInt(), (16 * dp).toInt(), (11 * dp).toInt())
        background = rippled(bg, 20f, ctx)
        isClickable = true
        press(this)
        setOnClickListener { click() }
    }

    fun space(ctx: Context, wDp: Int) = View(ctx).apply { layoutParams = LinearLayout.LayoutParams((wDp * ctx.resources.displayMetrics.density).toInt(), 1) }
    fun sep(ctx: Context) = View(ctx).apply {
        val dp = ctx.resources.displayMetrics.density
        layoutParams = LinearLayout.LayoutParams(maxOf(1, (1 * dp).toInt()), (22 * dp).toInt()).apply { leftMargin = (8 * dp).toInt(); rightMargin = (8 * dp).toInt() }
        setBackgroundColor(Pal.LINE)
    }
    fun hline(ctx: Context) = View(ctx).apply { setBackgroundColor(Pal.LINE); layoutParams = LinearLayout.LayoutParams(-1, maxOf(1, (ctx.resources.displayMetrics.density * 0.8f).toInt())) }
}
