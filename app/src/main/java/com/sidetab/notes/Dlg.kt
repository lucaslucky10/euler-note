package com.sidetab.notes

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.OvershootInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** The app's own windows: rounded cards over a dimmed page, menus that float next to what was
 *  pressed, a callout over the spot that was held, a quiet message pill at the bottom, switches.
 *  (Android's stock dialogs, pop-up menus and check boxes are not used anywhere.) */
class Dlg(private val act: MainActivity, private val root: FrameLayout) {
    private val dp = act.resources.displayMetrics.density
    private val open = ArrayList<View>()
    private val main = Handler(Looper.getMainLooper())
    private var toastView: TextView? = null
    private val toastHide = Runnable { toastView?.let { t -> t.animate().alpha(0f).translationY(10 * dp).setDuration(220).withEndAction { root.removeView(t); if (toastView === t) toastView = null } } }

    val showing get() = open.isNotEmpty()

    fun dismissTop(): Boolean {
        val v = open.lastOrNull() ?: return false
        close(v); return true
    }

    private fun close(layer: View) {
        if (!open.remove(layer)) return
        (act.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(layer.windowToken, 0)
        (layer as? ViewGroup)?.getChildAt(0)?.animate()?.scaleX(0.96f)?.scaleY(0.96f)?.setDuration(130)?.start()
        layer.animate().alpha(0f).setDuration(130).withEndAction { root.removeView(layer) }
    }

    // ------------------------------------------------------------------------------------ pieces
    fun field(hint: String, value: String = "", multi: Boolean = false) = EditText(act).apply {
        this.hint = hint; setText(value); setSelection(text.length)
        setTextColor(Pal.TEXT); setHintTextColor(Pal.FAINT); textSize = 15.5f
        background = Ui.round(Pal.CARD2, 16f, act)
        setPadding((16 * dp).toInt(), (13 * dp).toInt(), (16 * dp).toInt(), (13 * dp).toInt())
        highlightColor = Pal.SEL
        if (android.os.Build.VERSION.SDK_INT >= 29) textCursorDrawable = GradientDrawable().apply { setColor(Pal.ACCENT); setSize((2 * dp).toInt(), 0) }
        if (multi) { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE; gravity = Gravity.TOP } else { isSingleLine = true }
    }

    fun pill(label: String, primary: Boolean, danger: Boolean = false, click: () -> Unit) = TextView(act).apply {
        text = label; textSize = 15f; gravity = Gravity.CENTER; typeface = Ui.MEDIUM; includeFontPadding = false
        setTextColor(if (primary) Color.WHITE else if (danger) Pal.DANGER else Pal.TEXT)
        background = Ui.rippled(if (primary) (if (danger) Pal.DANGER else Pal.ACCENT) else Pal.CARD2, 18f, act)
        setPadding((20 * dp).toInt(), (15 * dp).toInt(), (20 * dp).toInt(), (15 * dp).toInt())
        isClickable = true
        Ui.press(this)
        setOnClickListener { click() }
    }

    /** A card in the middle of the screen. `build` fills it and gets a function that closes it. */
    fun card(title: String?, widthDp: Int = 420, typing: Boolean = false, build: (LinearLayout, () -> Unit) -> Unit) {
        val layer = FrameLayout(act).apply { setBackgroundColor(Pal.DIM); isClickable = true; elevation = 40 * dp; alpha = 0f }
        val card = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.round(Pal.CARD, 28f, act)
            setPadding((24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt(), (22 * dp).toInt())
            isClickable = true; scaleX = 0.92f; scaleY = 0.92f
        }
        Ui.shape(card, 28f, 24f)
        val closeIt = { close(layer) }
        layer.setOnClickListener { closeIt() }
        if (title != null) card.addView(Ui.text(act, title, 20f, Pal.TEXT).apply { typeface = Ui.MEDIUM; setPadding((2 * dp).toInt(), 0, 0, (16 * dp).toInt()) })
        build(card, closeIt)
        val w = minOf((widthDp * dp).toInt(), root.width - (40 * dp).toInt()).coerceAtLeast((240 * dp).toInt())
        // a card with a text field sits in the upper part, clear of the keyboard
        if (typing) layer.addView(card, FrameLayout.LayoutParams(w, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = (root.height * 0.09f).toInt() })
        else layer.addView(card, FrameLayout.LayoutParams(w, -2, Gravity.CENTER))
        root.addView(layer, FrameLayout.LayoutParams(-1, -1))
        open.add(layer)
        layer.animate().alpha(1f).setDuration(160)
        card.animate().scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(OvershootInterpolator(1.4f))
    }

    fun buttons(card: LinearLayout, vararg b: View) {
        val row = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
        for ((i, v) in b.withIndex()) row.addView(v, LinearLayout.LayoutParams(0, -2, 1f).apply { if (i > 0) leftMargin = (10 * dp).toInt() })
        card.addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (22 * dp).toInt() })
    }

    fun message(title: String, msg: String, ok: String = "확인", cancel: String? = null, danger: Boolean = false, onOk: (() -> Unit)? = null) {
        card(title) { c, close ->
            c.addView(Ui.text(act, msg, 15f, Pal.TEXT2).apply { setLineSpacing(0f, 1.45f) })
            val okB = pill(ok, true, danger) { close(); onOk?.invoke() }
            if (cancel != null) buttons(c, pill(cancel, false) { close() }, okB) else buttons(c, okB)
        }
    }

    fun input(title: String, initial: String = "", hint: String = "", ok: String = "확인", onOk: (String) -> Unit) {
        card(title, typing = true) { c, close ->
            val f = field(hint, initial)
            c.addView(f, LinearLayout.LayoutParams(-1, -2))
            buttons(c, pill("취소", false) { close() }, pill(ok, true) { val v = f.text.toString(); close(); onOk(v) })
            f.setOnEditorActionListener { _, _, _ -> val v = f.text.toString(); close(); onOk(v); true }
            f.post { f.requestFocus(); f.selectAll(); (act.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager).showSoftInput(f, 0) }
        }
    }

    /** Several fields at once (connection settings). */
    fun form(title: String, fields: List<Pair<String, String>>, ok: String = "저장", onOk: (List<String>) -> Unit) {
        card(title, 480, typing = true) { c, close ->
            val fs = fields.map { (hint, v) ->
                c.addView(Ui.text(act, hint, 12.5f, Pal.MUTED).apply { setPadding((4 * dp).toInt(), (6 * dp).toInt(), 0, (6 * dp).toInt()) })
                field("", v).also { c.addView(it, LinearLayout.LayoutParams(-1, -2)) }
            }
            buttons(c, pill("취소", false) { close() }, pill(ok, true) { val v = fs.map { it.text.toString().trim() }; close(); onOk(v) })
        }
    }

    /** Pick one of a list. `subs` = a second, quieter line under each entry. */
    fun list(title: String, items: List<String>, subs: List<String>? = null, selected: Int = -1, onPick: (Int) -> Unit) {
        card(title, 460) { c, close ->
            val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL }
            for ((i, s) in items.withIndex()) {
                val row = LinearLayout(act).apply {
                    orientation = LinearLayout.VERTICAL
                    background = Ui.rippled(if (i == selected) Pal.SEL else Pal.CARD2, 16f, act)
                    setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
                    isClickable = true
                    setOnClickListener { close(); onPick(i) }
                }
                row.addView(Ui.text(act, s, 15.5f, if (i == selected) Pal.ACCENT else Pal.TEXT).apply { isSingleLine = true; ellipsize = TextUtils.TruncateAt.END })
                subs?.getOrNull(i)?.takeIf { it.isNotEmpty() }?.let { row.addView(Ui.text(act, it, 12.5f, Pal.MUTED).apply { setPadding(0, (5 * dp).toInt(), 0, 0) }) }
                col.addView(row, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = (8 * dp).toInt() })
            }
            val sc = ScrollView(act).apply { isVerticalScrollBarEnabled = false; addView(col) }
            c.addView(sc, LinearLayout.LayoutParams(-1, -2).apply { height = minOf((items.size * 62 * dp).toInt() + (8 * dp).toInt(), (root.height * 0.55f).toInt()) })
            buttons(c, pill("닫기", false) { close() })
        }
    }

    /** One line of a menu. `icon` = Icons path data shown at the right; `checked` shows a switch;
     *  `sep` = a gap before this line (a new group). */
    class Item(val label: String, val danger: Boolean = false, val checked: Boolean? = null, val icon: String? = null, val sep: Boolean = false, val run: () -> Unit)

    /** A menu floating next to `anchor`. */
    fun menu(anchor: View, items: List<Item>) {
        val loc = IntArray(2); anchor.getLocationInWindow(loc)
        val rl = IntArray(2); root.getLocationInWindow(rl)
        popMenu(loc[0] - rl[0], loc[1] - rl[1], anchor.width, anchor.height, items)
    }

    /** A menu at a point of the screen (where the finger was held). */
    fun menuAt(x: Float, y: Float, items: List<Item>) = popMenu(x.toInt(), y.toInt(), 0, 0, items)

    private fun popMenu(ax: Int, ay: Int, aw: Int, ah: Int, items: List<Item>) {
        val layer = FrameLayout(act).apply { isClickable = true; elevation = 40 * dp; alpha = 0f }
        val card = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            background = Ui.round(Pal.POP, 18f, act)
            isClickable = true
        }
        layer.setOnClickListener { close(layer) }
        var h = 0f
        for ((i, item) in items.withIndex()) {
            if (i > 0) {
                if (item.sep) { card.addView(View(act).apply { setBackgroundColor(Pal.CARD2) }, LinearLayout.LayoutParams(-1, (7 * dp).toInt())); h += 7 * dp }
                else { card.addView(Ui.hline(act).apply { (layoutParams as LinearLayout.LayoutParams).leftMargin = (18 * dp).toInt() }); h += 1 }
            }
            val row = LinearLayout(act).apply {
                orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
                setPadding((18 * dp).toInt(), 0, (14 * dp).toInt(), 0)
                background = Ui.rippled(0, 0f, act)
                isClickable = true
                setOnClickListener { close(layer); item.run() }
            }
            row.addView(Ui.text(act, item.label, 15.5f, if (item.danger) Pal.DANGER else Pal.TEXT), LinearLayout.LayoutParams(0, -2, 1f).apply { rightMargin = (16 * dp).toInt() })
            if (item.checked != null) row.addView(SwitchView(act, item.checked))
            else if (item.icon != null) row.addView(IconView(act, item.icon, 30).apply { padDp = 4.5f; tint = if (item.danger) Pal.DANGER else Pal.MUTED; isClickable = false; setOnTouchListener(null) })
            card.addView(row, LinearLayout.LayoutParams(-1, (50 * dp).toInt()))
            h += 50 * dp
        }
        val w = (290 * dp).toInt()
        val hh = h.toInt()
        var x = ax + aw - w
        if (x < 8 * dp) x = ax
        x = x.coerceIn((8 * dp).toInt(), maxOf((8 * dp).toInt(), root.width - w - (8 * dp).toInt()))
        var y = ay + ah + (6 * dp).toInt()
        val above = y + hh > root.height - 8 * dp
        if (above) y = maxOf((8 * dp).toInt(), ay - hh - (6 * dp).toInt())
        val sc = ScrollView(act).apply { isVerticalScrollBarEnabled = false; addView(card) }
        Ui.shape(sc, 18f, 18f)
        layer.addView(sc, FrameLayout.LayoutParams(w, minOf(hh, root.height - (16 * dp).toInt())).apply { leftMargin = x; topMargin = y })
        root.addView(layer, FrameLayout.LayoutParams(-1, -1))
        open.add(layer)
        sc.pivotX = (ax + aw / 2 - x).toFloat().coerceIn(0f, w.toFloat()); sc.pivotY = if (above) hh.toFloat() else 0f
        sc.scaleX = 0.8f; sc.scaleY = 0.8f
        layer.animate().alpha(1f).setDuration(110)
        sc.animate().scaleX(1f).scaleY(1f).setDuration(300).setInterpolator(OvershootInterpolator(1.6f))
    }

    /** A dark bar of short actions over the spot (x, y) that was held, like the one for text on an iPad. */
    fun callout(x: Float, y: Float, items: List<Pair<String, () -> Unit>>) {
        val layer = FrameLayout(act).apply { isClickable = true; elevation = 40 * dp; alpha = 0f }
        layer.setOnClickListener { close(layer) }
        val bar = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL; background = Ui.round(Pal.CALLOUT, 15f, act); isClickable = true }
        Ui.shape(bar, 15f, 14f)
        for ((i, it) in items.withIndex()) {
            if (i > 0) bar.addView(View(act).apply { setBackgroundColor(0x33FFFFFF) }, LinearLayout.LayoutParams(maxOf(1, (0.8f * dp).toInt()), (20 * dp).toInt()))
            bar.addView(Ui.text(act, it.first, 14.5f, Color.WHITE).apply {
                typeface = Ui.MEDIUM; gravity = Gravity.CENTER
                setPadding((17 * dp).toInt(), 0, (17 * dp).toInt(), 0)
                background = Ui.rippled(0, 0f, act); isClickable = true
                setOnClickListener { _ -> close(layer); it.second() }
            }, LinearLayout.LayoutParams(-2, (46 * dp).toInt()))
        }
        layer.addView(bar, FrameLayout.LayoutParams(-2, -2))
        root.addView(layer, FrameLayout.LayoutParams(-1, -1))
        open.add(layer)
        bar.post {
            val w = bar.width; val h = bar.height
            var by = y - h - 18 * dp
            if (by < 8 * dp) by = y + 26 * dp
            bar.translationX = (x - w / 2).coerceIn(8 * dp, maxOf(8 * dp, root.width - w - 8 * dp)); bar.translationY = by
            bar.pivotX = (x - bar.translationX).coerceIn(0f, w.toFloat()); bar.pivotY = if (by < y) h.toFloat() else 0f
            bar.scaleX = 0.7f; bar.scaleY = 0.7f
            layer.animate().alpha(1f).setDuration(100)
            bar.animate().scaleX(1f).scaleY(1f).setDuration(280).setInterpolator(OvershootInterpolator(1.8f))
        }
    }

    fun hideToast() { main.removeCallbacks(toastHide); toastView?.let { root.removeView(it) }; toastView = null }

    /** A short message at the bottom that goes away by itself; with `action`, a word to press in it ("되돌리기"). */
    fun toast(msg: String, action: String? = null, run: () -> Unit = {}) {
        main.removeCallbacks(toastHide)
        toastView?.let { root.removeView(it) }
        val t = Ui.text(act, msg, 14.5f, Color.WHITE).apply {
            background = Ui.round(0xF02B2D33.toInt(), 22f, act); elevation = 60 * dp
            setPadding((20 * dp).toInt(), (13 * dp).toInt(), (20 * dp).toInt(), (13 * dp).toInt())
            setLineSpacing(0f, 1.3f); alpha = 0f; translationY = 14 * dp; maxWidth = (root.width * 0.8f).toInt().coerceAtLeast((200 * dp).toInt())
        }
        if (action != null) {          // the word is at the end, in a colour of its own; the whole message takes the press
            t.text = android.text.SpannableStringBuilder(msg).append("      ").append(action, android.text.style.ForegroundColorSpan(0xFF8FB8FF.toInt()), android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            t.isClickable = true
            t.setOnClickListener { main.removeCallbacks(toastHide); root.removeView(t); if (toastView === t) toastView = null; run() }
        }
        root.addView(t, FrameLayout.LayoutParams(-2, -2, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = (36 * dp).toInt() })
        toastView = t
        t.animate().alpha(1f).translationY(0f).setDuration(240).setInterpolator(Ui.EASE)
        main.postDelayed(toastHide, if (action != null) 6000L else (1800 + msg.length * 45L).coerceAtMost(6000))
    }
}

/** An on/off switch: a rounded track with a white knob. */
class SwitchView(ctx: Context, checked: Boolean) : View(ctx) {
    private val dp = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private var pos = if (checked) 1f else 0f
    var checked = checked
        set(v) {
            field = v
            android.animation.ValueAnimator.ofFloat(pos, if (v) 1f else 0f).apply { duration = 160; addUpdateListener { pos = it.animatedValue as Float; invalidate() } }.start()
        }
    override fun onMeasure(w: Int, h: Int) = setMeasuredDimension((48 * dp).toInt(), (30 * dp).toInt())
    override fun onDraw(c: Canvas) {
        val h = height.toFloat(); val w = width.toFloat()
        p.color = Pal.mix(Pal.CARD3, Pal.GOOD, pos)
        c.drawRoundRect(0f, 1 * dp, w, h - 1 * dp, h / 2, h / 2, p)
        p.color = Color.WHITE
        val r = h / 2 - 3.5f * dp
        c.drawCircle(h / 2 + (w - h) * pos, h / 2, r, p)
    }
}

/** A line with a label and a switch (replaces check boxes). */
class ToggleRow(ctx: Context, label: String, checked: Boolean) : LinearLayout(ctx) {
    private val sw = SwitchView(ctx, checked)
    var isChecked: Boolean
        get() = sw.checked
        set(v) { sw.checked = v }
    init {
        val dp = resources.displayMetrics.density
        orientation = HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
        background = Ui.round(Pal.CARD2, 16f, ctx)
        setPadding((16 * dp).toInt(), (11 * dp).toInt(), (14 * dp).toInt(), (11 * dp).toInt())
        addView(Ui.text(ctx, label, 14.5f, Pal.TEXT).apply { setLineSpacing(0f, 1.25f) }, LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { rightMargin = (12 * dp).toInt() })
        addView(sw)
        isClickable = true
        setOnClickListener { sw.checked = !sw.checked }
    }
}
