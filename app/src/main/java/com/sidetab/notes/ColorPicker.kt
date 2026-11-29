package com.sidetab.notes

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.SweepGradient
import android.text.InputFilter
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONArray
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.sin

/** "Select Color": presets, any colour (a hue ring around a brightness / saturation field, or its
 *  HEX code), and the colours picked lately. Used for folders and for the pens. */
class ColorPicker(ctx: Context, initial: Int, private val onChange: (Int) -> Unit) : LinearLayout(ctx) {
    private val dp = resources.displayMetrics.density
    private val prefs = ctx.getSharedPreferences("sidetab", 0)
    var color = initial or 0xFF000000.toInt()
        private set
    private val tabs = ArrayList<TextView>()
    private val pages = FrameLayout(ctx)
    private val wheel = Wheel(ctx)
    private val hex = EditText(ctx)
    private val swatch = View(ctx)
    private var settingHex = false
    private val presetDots = ArrayList<DotView>()

    init {
        orientation = VERTICAL
        val seg = LinearLayout(ctx).apply { orientation = HORIZONTAL; background = Ui.round(Pal.CARD2, 12f, ctx); setPadding((3 * dp).toInt(), (3 * dp).toInt(), (3 * dp).toInt(), (3 * dp).toInt()) }
        for ((i, name) in listOf("프리셋", "커스텀", "기록").withIndex()) {
            val t = Ui.text(ctx, name, 13.5f, Pal.TEXT).apply { gravity = Gravity.CENTER; typeface = Ui.MEDIUM; isClickable = true; setOnClickListener { show(i) } }
            tabs.add(t); seg.addView(t, LayoutParams(0, (34 * dp).toInt(), 1f))
        }
        addView(seg, LayoutParams(-1, -2))
        addView(pages, LayoutParams(-1, (268 * dp).toInt()).apply { topMargin = (14 * dp).toInt() })

        // presets
        pages.addView(dotGrid(PRESETS.map { Color.parseColor(it) }, presetDots))
        // custom
        val custom = LinearLayout(ctx).apply { orientation = VERTICAL; gravity = Gravity.CENTER_HORIZONTAL }
        custom.addView(wheel, LayoutParams((206 * dp).toInt(), (206 * dp).toInt()))
        val row = LinearLayout(ctx).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER }
        row.addView(Ui.text(ctx, "HEX", 12.5f, Pal.MUTED).apply { typeface = Ui.MEDIUM })
        hex.apply {
            setTextColor(Pal.TEXT); textSize = 15f; isSingleLine = true; gravity = Gravity.CENTER; typeface = android.graphics.Typeface.MONOSPACE
            background = Ui.round(Pal.CARD2, 12f, ctx); setPadding((10 * dp).toInt(), (9 * dp).toInt(), (10 * dp).toInt(), (9 * dp).toInt())
            filters = arrayOf(InputFilter.LengthFilter(6), InputFilter.AllCaps())
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS or android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            imeOptions = android.view.inputmethod.EditorInfo.IME_ACTION_DONE
            addTextChangedListener(object : android.text.TextWatcher {
                override fun afterTextChanged(e: android.text.Editable?) {
                    if (settingHex) return
                    val s = e.toString()
                    if (s.length == 6) try { set(Color.parseColor("#$s"), fromHex = true) } catch (x: Exception) { }
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }
        row.addView(hex, LayoutParams((104 * dp).toInt(), -2).apply { leftMargin = (10 * dp).toInt(); rightMargin = (10 * dp).toInt() })
        row.addView(swatch, LayoutParams((34 * dp).toInt(), (34 * dp).toInt()))
        custom.addView(row, LayoutParams(-2, -2).apply { topMargin = (14 * dp).toInt() })
        pages.addView(custom)
        // history
        pages.addView(FrameLayout(ctx))
        wheel.onPick = { c -> set(c, fromWheel = true) }
        set(color)
        show(prefs.getInt("colorTab", 0).coerceIn(0, 2))
    }

    private fun dotGrid(colors: List<Int>, keep: ArrayList<DotView>?): View {
        val col = LinearLayout(context).apply { orientation = VERTICAL; gravity = Gravity.CENTER }
        val per = 6
        for (r in 0 until (colors.size + per - 1) / per) {
            val row = LinearLayout(context).apply { orientation = HORIZONTAL; gravity = Gravity.CENTER }
            for (i in r * per until min(colors.size, (r + 1) * per)) {
                val c = colors[i]
                val d = DotView(context, c, 34f, 50).apply { on = c == color; setOnClickListener { set(c) } }
                keep?.add(d); row.addView(d)
            }
            col.addView(row)
        }
        return col
    }

    private fun show(i: Int) {
        prefs.edit().putInt("colorTab", i).apply()
        for ((k, t) in tabs.withIndex()) {
            t.background = if (k == i) Ui.round(Pal.CARD, 9f, context) else null
            t.elevation = if (k == i) 1.5f * dp else 0f
            t.setTextColor(if (k == i) Pal.TEXT else Pal.MUTED)
        }
        if (i == 2) {
            val box = pages.getChildAt(2) as FrameLayout
            box.removeAllViews()
            val h = history(context)
            if (h.isEmpty()) box.addView(Ui.text(context, "아직 고른 색이 없어요.\n색을 고르면 여기에 모여요.", 14f, Pal.MUTED).apply { gravity = Gravity.CENTER; setLineSpacing(0f, 1.4f) }, FrameLayout.LayoutParams(-1, -1))
            else box.addView(dotGrid(h, null))
        }
        for (k in 0 until pages.childCount) {
            val v = pages.getChildAt(k)
            if (k == i) { v.visibility = View.VISIBLE; v.alpha = 0f; v.animate().alpha(1f).setDuration(160).start() } else v.visibility = View.GONE
        }
    }

    private fun set(c: Int, fromWheel: Boolean = false, fromHex: Boolean = false) {
        color = c or 0xFF000000.toInt()
        if (!fromWheel) wheel.setColor(color)
        if (!fromHex) { settingHex = true; hex.setText(String.format("%06X", color and 0xFFFFFF)); settingHex = false }
        swatch.background = Ui.roundLine(color, 10f, Pal.LINE, context)
        for (d in presetDots) d.on = d.color == color
        onChange(color)
    }

    /** Remember the colour that was finally chosen (shown under "기록"). */
    fun commit() {
        val h = history(context).toMutableList()
        h.remove(color); h.add(0, color)
        val a = JSONArray(); for (c in h.take(24)) a.put(c)
        prefs.edit().putString("colorHistory", a.toString()).apply()
    }

    /** The hue ring with the saturation / brightness field inside it. */
    private class Wheel(ctx: Context) : View(ctx) {
        private val dp = resources.displayMetrics.density
        private val p = Paint(Paint.ANTI_ALIAS_FLAG)
        private val hsv = floatArrayOf(0f, 1f, 1f)
        private var drag = 0          // 1 = ring, 2 = field
        private val box = RectF()
        var onPick: ((Int) -> Unit)? = null
        private val ringW get() = 15 * dp

        fun setColor(c: Int) {
            val h = FloatArray(3); Color.colorToHSV(c, h)
            if (h[1] < 0.02f || h[2] < 0.02f) h[0] = hsv[0]        // grey has no hue of its own: keep the ring where it is
            hsv[0] = h[0]; hsv[1] = h[1]; hsv[2] = h[2]
            invalidate()
        }

        override fun onDraw(c: Canvas) {
            val cx = width / 2f; val cy = height / 2f; val ro = min(cx, cy) - 6 * dp; val rm = ro - ringW / 2
            val cols = IntArray(13) { Color.HSVToColor(floatArrayOf(it * 30f % 360f, 1f, 1f)) }
            p.shader = SweepGradient(cx, cy, cols, null); p.style = Paint.Style.STROKE; p.strokeWidth = ringW
            c.drawCircle(cx, cy, rm, p)
            // the field
            val half = (ro - ringW - 14 * dp) * 0.74f
            box.set(cx - half, cy - half, cx + half, cy + half)
            val r = 16 * dp
            p.style = Paint.Style.FILL
            p.shader = LinearGradient(box.left, 0f, box.right, 0f, Color.WHITE, Color.HSVToColor(floatArrayOf(hsv[0], 1f, 1f)), Shader.TileMode.CLAMP)
            c.drawRoundRect(box, r, r, p)
            p.shader = LinearGradient(0f, box.top, 0f, box.bottom, 0x00000000, 0xFF000000.toInt(), Shader.TileMode.CLAMP)
            c.drawRoundRect(box, r, r, p)
            p.shader = null
            // knobs
            val a = Math.toRadians(hsv[0].toDouble()).toFloat()
            knob(c, cx + rm * cos(a), cy + rm * sin(a), ringW / 2 + 3 * dp, Color.HSVToColor(floatArrayOf(hsv[0], 1f, 1f)))
            knob(c, box.left + box.width() * hsv[1], box.top + box.height() * (1 - hsv[2]), 10 * dp, Color.HSVToColor(hsv))
        }

        private fun knob(c: Canvas, x: Float, y: Float, r: Float, col: Int) {
            p.style = Paint.Style.FILL; p.color = Color.WHITE
            p.setShadowLayer(4 * dp, 0f, 1.5f * dp, 0x55000000)
            c.drawCircle(x, y, r, p)
            p.clearShadowLayer()
            p.color = col; c.drawCircle(x, y, r - 3 * dp, p)
        }

        override fun onTouchEvent(e: MotionEvent): Boolean {
            val cx = width / 2f; val cy = height / 2f
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    val d = hypot(e.x - cx, e.y - cy); val ro = min(cx, cy) - 6 * dp
                    drag = if (d > ro - ringW - 9 * dp) 1 else 2
                    move(e)
                }
                MotionEvent.ACTION_MOVE -> move(e)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> drag = 0
            }
            return true
        }

        private fun move(e: MotionEvent) {
            val cx = width / 2f; val cy = height / 2f
            if (drag == 1) hsv[0] = ((Math.toDegrees(atan2(e.y - cy, e.x - cx).toDouble()).toFloat() % 360f) + 360f) % 360f
            else if (drag == 2) {
                hsv[1] = ((e.x - box.left) / box.width()).coerceIn(0f, 1f)
                hsv[2] = 1 - ((e.y - box.top) / box.height()).coerceIn(0f, 1f)
            }
            invalidate()
            onPick?.invoke(Color.HSVToColor(hsv))
        }
    }

    companion object {
        val PRESETS = listOf(
            "#F08A7B", "#F2A65A", "#F2C94C", "#7BC8A4", "#6FA8F5", "#A99BDD",
            "#E5484D", "#F76B15", "#E8B004", "#30A46C", "#2F6FED", "#7A5CFA",
            "#E58FB1", "#C98B6B", "#8FBF5A", "#3CB4C4", "#5B6ACB", "#B061C9",
            "#8A4B5C", "#6B4F3A", "#3F6B4F", "#2E5E73", "#3B3F52", "#1F2023",
        )
        fun history(ctx: Context): List<Int> = try {
            val a = JSONArray(ctx.getSharedPreferences("sidetab", 0).getString("colorHistory", "[]"))
            (0 until a.length()).map { a.getInt(it) }
        } catch (e: Exception) { emptyList() }
        fun hex(c: Int) = String.format("#%06x", c and 0xFFFFFF)
    }
}
