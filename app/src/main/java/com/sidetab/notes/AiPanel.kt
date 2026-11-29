package com.sidetab.notes

import android.graphics.Bitmap
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import java.io.ByteArrayOutputStream

/** The side panel: ask Claude about what is on the page (or about anything). Claude is asked
 *  directly with the user's own API key (see Claude.kt); the answer is shown here and can be put
 *  onto the page, where it is kept on the tablet like everything else. */
class AiPanel(private val act: MainActivity) {
    val root = FrameLayout(act)
    private val dp = act.resources.displayMetrics.density
    private val text = act.dlg.field("", "", multi = true)
    private val go = Ui.button(act, "Claude에게 묻기", Pal.VIOLET, Color.WHITE) { run() }
    private val status = Ui.text(act, "", 13f, Pal.MUTED)
    private val optRow = LinearLayout(act)
    private val answerBox = LinearLayout(act)
    private val answer = Ui.text(act, "", 14.5f, Pal.TEXT)
    private var fast = true
    private var busy = false
    /** a picture of the part chosen with the AI lasso (PNG), sent along with the request */
    var attachment: ByteArray? = null
        set(v) { field = v; refresh() }
    var attachAnchor: Triple<Int, Float, Float>? = null
    private val attNote = Ui.text(act, "", 12.5f, Pal.VIOLET)
    private val main = Handler(Looper.getMainLooper())

    init {
        root.background = Ui.round(Pal.POP, 28f, act); root.clipToOutline = true; root.isClickable = true; root.elevation = 14 * dp
        val sc = ScrollView(act)
        val col = LinearLayout(act).apply { orientation = LinearLayout.VERTICAL; setPadding((18 * dp).toInt(), (16 * dp).toInt(), (18 * dp).toInt(), (22 * dp).toInt()) }
        sc.addView(col); root.addView(sc, FrameLayout.LayoutParams(-1, -1))
        val head = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(Ui.text(act, "Claude", 20f, Pal.TEXT).apply { typeface = Ui.MEDIUM; setPadding((4 * dp).toInt(), 0, 0, 0) }, LinearLayout.LayoutParams(0, -2, 1f))
        head.addView(IconView(act, Icons.SETTINGS, 40).apply { tint = Pal.MUTED; setOnClickListener { act.claude.settingsDialog() } })
        head.addView(IconView(act, Icons.CLOSE, 40).apply { setOnClickListener { show(false) } })
        col.addView(head)
        text.apply {
            setTextColor(Pal.TEXT); setHintTextColor(Pal.FAINT); textSize = 15f; gravity = Gravity.TOP
            minLines = 3; maxLines = 8; inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            hint = "예) 이 문제 풀이를 알려줘 / 이 부분 설명해줘 / 이 식을 전개해줘"
            background = Ui.round(Pal.CARD2, 20f, act); setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt())
        }
        col.addView(text, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * dp).toInt() })
        col.addView(attNote, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (6 * dp).toInt() })
        optRow.apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        col.addView(optRow, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * dp).toInt() })
        go.textSize = 15f; go.background = Ui.round(Pal.VIOLET, 24f, act); go.setPadding(0, (14 * dp).toInt(), 0, (14 * dp).toInt())
        col.addView(go, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (14 * dp).toInt() })
        col.addView(status, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (10 * dp).toInt(); leftMargin = (4 * dp).toInt() })
        // the answer, and what to do with it
        answerBox.apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        answer.apply { setLineSpacing(0f, 1.4f); setTextIsSelectable(true); background = Ui.round(Pal.CARD2, 20f, act); setPadding((16 * dp).toInt(), (14 * dp).toInt(), (16 * dp).toInt(), (14 * dp).toInt()) }
        answerBox.addView(answer, LinearLayout.LayoutParams(-1, -2))
        val btns = LinearLayout(act).apply { orientation = LinearLayout.HORIZONTAL }
        btns.addView(Ui.button(act, "노트에 넣기", Pal.SEL, Pal.ACCENT) { toPage() }, LinearLayout.LayoutParams(0, -2, 1f))
        btns.addView(Ui.button(act, "복사", Pal.CARD2) {
            act.getSystemService(android.content.ClipboardManager::class.java)?.setPrimaryClip(android.content.ClipData.newPlainText("Claude", answer.text))
            act.toast("답을 복사했어요.")
        }, LinearLayout.LayoutParams(0, -2, 1f).apply { leftMargin = (8 * dp).toInt() })
        answerBox.addView(btns, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (8 * dp).toInt() })
        col.addView(answerBox, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (4 * dp).toInt() })
        root.visibility = View.GONE
        refresh()
    }

    fun show(on: Boolean) {
        root.visibility = if (on) View.VISIBLE else View.GONE
        if (!on) {
            (act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(text.windowToken, 0)
            attachment = null
        }
    }
    val showing get() = root.visibility == View.VISIBLE

    private fun seg(label: String, on: Boolean, click: () -> Unit) = Ui.button(act, label, if (on) Pal.SEL else Pal.CARD2) { click() }.apply {
        textSize = 13f; setPadding((10 * dp).toInt(), (7 * dp).toInt(), (10 * dp).toInt(), (7 * dp).toInt())
        layoutParams = LinearLayout.LayoutParams(-2, -2).apply { rightMargin = (6 * dp).toInt() }
    }

    private fun refresh() {
        attNote.text = if (attachment != null) "✦ 올가미로 고른 부분을 함께 보내요" else "지금 화면에 보이는 쪽을 함께 보내요 (AI 올가미로 고르면 그 부분만)"
        attNote.setTextColor(if (attachment != null) Pal.VIOLET else Pal.MUTED)
        optRow.removeAllViews()
        optRow.addView(seg("빠르게", fast) { fast = true; refresh() }); optRow.addView(seg("꼼꼼하게", !fast) { fast = false; refresh() })
    }

    private fun run() {
        if (busy) return
        if (act.doc == null) { act.toast("먼저 PDF나 노트를 여세요"); return }
        if (!act.claude.hasKey) { act.claude.settingsDialog { run() }; return }
        val prompt = text.text.toString().trim()
        if (prompt.isEmpty() && attachment == null) { status.text = "물어볼 내용을 적어 주세요."; return }
        busy = true; go.alpha = 0.5f
        answerBox.visibility = View.GONE
        (act.getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(text.windowToken, 0)
        val t0 = System.currentTimeMillis()
        val tick = object : Runnable { override fun run() { if (busy) { status.text = "Claude가 생각하는 중… " + (System.currentTimeMillis() - t0) / 1000 + "초"; main.postDelayed(this, 500) } } }
        main.post(tick)
        withPicture { png ->
            act.claude.ask(Claude.ASK_SYSTEM, prompt.ifEmpty { "이 부분을 설명해줘" }, png, fast) { r ->
                busy = false; go.alpha = 1f; status.text = ""
                if (r.text == null) { status.text = r.error ?: "답을 받지 못했어요."; return@ask }
                answer.text = r.text
                answerBox.visibility = View.VISIBLE
            }
        }
    }

    /** The answer onto the page, as a block of text that can be moved and resized like a picture. */
    private fun toPage() {
        val t = answer.text.toString()
        if (t.isEmpty()) return
        act.pics.insertText(t, msg = "Claude의 답을 넣었어요. 끌어서 옮기고 모서리로 크기를 바꿀 수 있어요.")
        text.setText(""); answerBox.visibility = View.GONE
        show(false)
    }

    /** The AI lasso's picture if there is one, else what is on the screen now. */
    private fun withPicture(cb: (ByteArray?) -> Unit) {
        attachment?.let { cb(it); return }
        act.view.snapshot(null) { bmp -> cb(bmp?.let { png(it) }) }
    }

    companion object {
        fun png(b: Bitmap): ByteArray {
            var bmp = b
            if (bmp.width > 1400) bmp = Bitmap.createScaledBitmap(bmp, 1400, bmp.height * 1400 / bmp.width, true)
            return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }
    }
}
