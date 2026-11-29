package com.sidetab.notes

import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.Base64
import android.widget.LinearLayout
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Claude, asked directly from the tablet with the user's own API key.
 *  The key is typed into the app (⋯ › Claude API 연결) and kept only on this tablet, in a settings
 *  file of its own that is left out of backups. Nothing is sent anywhere but api.anthropic.com, and
 *  only when the user asks Claude something.
 *  The Messages API is called over HTTPS directly (POST /v1/messages): Anthropic's Java SDK works
 *  too, but it made the app three times as large (22 MB -> 66 MB). */
class Claude(private val act: MainActivity) {
    private val prefs = act.getSharedPreferences(PREFS, 0)
    private val pool = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val http = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).readTimeout(300, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS).callTimeout(320, TimeUnit.SECONDS).build()

    val hasKey get() = key().isNotEmpty()
    private fun key() = (prefs.getString("key", "") ?: "").trim()
    var model: String
        get() = (prefs.getString("model", null) ?: MODELS[0].first).takeIf { m -> MODELS.any { it.first == m } } ?: MODELS[0].first
        set(v) { prefs.edit().putString("model", v).apply() }

    /** text = what Claude said; error = words for the user when there is no answer */
    class Reply(val text: String?, val error: String?)

    /** One question, one answer. `png` = a picture that goes with it. `quick` = little thinking
     *  (reading a line of handwriting); otherwise Claude takes the time the question needs. */
    fun ask(system: String, prompt: String, png: ByteArray?, quick: Boolean, cb: (Reply) -> Unit) {
        val k = key()
        if (k.isEmpty()) { cb(Reply(null, NO_KEY)); return }
        val m = model
        pool.execute {
            val r = try {
                val content = JSONArray()
                if (png != null) content.put(JSONObject().put("type", "image").put("source",
                    JSONObject().put("type", "base64").put("media_type", "image/png").put("data", Base64.encodeToString(png, Base64.NO_WRAP))))
                content.put(JSONObject().put("type", "text").put("text", prompt))
                // (thinking is left to the model: adaptive on the current models; effort says how much)
                val body = JSONObject()
                    .put("model", m)
                    .put("max_tokens", 16000)
                    .put("system", system)
                    .put("output_config", JSONObject().put("effort", if (quick) "low" else "high"))
                    .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", content)))
                val req = Request.Builder().url(URL)
                    .header("x-api-key", k).header("anthropic-version", API_VERSION)
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build()
                http.newCall(req).execute().use { res ->
                    val raw = res.body?.string().orEmpty()
                    val j = try { JSONObject(raw) } catch (e: Exception) { JSONObject() }
                    if (!res.isSuccessful) return@use Reply(null, errorWords(res.code, j.optJSONObject("error")))
                    val stop = j.optString("stop_reason")
                    val blocks = j.optJSONArray("content") ?: JSONArray()
                    val text = (0 until blocks.length()).mapNotNull { blocks.optJSONObject(it) }.filter { it.optString("type") == "text" }.joinToString("") { it.optString("text") }.trim()
                    when {
                        stop == "refusal" -> Reply(null, "Claude가 이 요청에는 답하지 않았어요.")
                        text.isEmpty() -> Reply(null, "Claude가 빈 답을 보냈어요. 다시 해 보세요.")
                        else -> Reply(text + if (stop == "max_tokens") "\n…(답이 길어서 여기서 끊겼어요)" else "", null)
                    }
                }
            } catch (e: java.io.IOException) { Reply(null, "Claude에 닿지 못했어요. 인터넷(Wi-Fi) 연결을 확인해 주세요.")
            } catch (e: Throwable) {
                android.util.Log.w("EulerNote", "claude: " + e.javaClass.simpleName)
                Reply(null, "Claude에게 묻지 못했어요. 다시 해 보세요.")
            }
            main.post { if (!act.isDestroyed) cb(r) }
        }
    }

    private fun errorWords(code: Int, err: JSONObject?): String {
        val type = err?.optString("type").orEmpty(); val msg = err?.optString("message").orEmpty()
        return when {
            code == 401 || type == "authentication_error" -> "API 키가 맞지 않아요. ⋯ › Claude API 연결에서 키를 다시 넣어 주세요."
            code == 402 || type == "billing_error" || msg.contains("credit balance", true) -> "API 계정의 크레딧이 부족해요. console.anthropic.com › Billing에서 확인해 주세요."
            code == 403 || type == "permission_error" -> "이 API 키로는 이 모델을 쓸 수 없어요 (권한 없음)."
            code == 404 || type == "not_found_error" -> "이 계정에서는 고른 모델을 찾을 수 없어요. ⋯ › Claude API 연결에서 다른 모델을 골라 보세요."
            code == 413 || type == "request_too_large" -> "보낸 그림이 너무 커요. 더 작은 부분을 골라 보세요."
            code == 429 || type == "rate_limit_error" -> "요청이 너무 잦아요. 잠시 뒤에 다시 해 보세요."
            code >= 500 || type == "overloaded_error" -> "Claude 서버가 잠시 바빠요. 조금 뒤에 다시 해 보세요."
            else -> "요청이 받아들여지지 않았어요 ($code): " + msg.take(160)
        }
    }

    // ------------------------------------------------------------------------------------ settings
    /** Key, model, removing the key. `then` runs after a key was saved (the request that needed it). */
    fun settingsDialog(then: (() -> Unit)? = null) {
        val dp = act.resources.displayMetrics.density
        act.dlg.card("Claude API 연결", 500, typing = true) { c, close ->
            c.addView(Ui.text(act, "Claude 기능(질문하기, 수학 메모, 손으로 쓴 식의 그래프)은 내 Claude API 키로 동작해요.\n" +
                "· 키는 console.anthropic.com › API Keys 에서 만들어요 (sk-ant-…).\n" +
                "· 쓴 만큼 그 계정에 요금이 나와요. 키는 이 태블릿에만 저장되고, 질문할 때 Anthropic 서버로만 보내요.\n" +
                "· 키가 없어도 필기·PDF 기능은 전부 쓸 수 있어요.", 13.5f, Pal.TEXT2).apply { setLineSpacing(0f, 1.4f) })
            val f = act.dlg.field(if (hasKey) "저장된 키가 있어요 · 바꾸려면 새 키를 넣으세요" else "API 키 (sk-ant-…)")
            f.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            c.addView(f, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (14 * dp).toInt() })
            val modelBtn = Ui.button(act, "", Pal.CARD2) { }
            fun label() { modelBtn.text = "모델: " + (MODELS.firstOrNull { it.first == model }?.second ?: model) }
            label()
            modelBtn.setOnClickListener {
                act.dlg.list("Claude 모델", MODELS.map { it.second }, MODELS.map { it.third }, MODELS.indexOfFirst { it.first == model }) { i -> model = MODELS[i].first; label() }
            }
            c.addView(modelBtn, LinearLayout.LayoutParams(-1, -2).apply { topMargin = (10 * dp).toInt() })
            val save = act.dlg.pill("저장", true) {
                val v = f.text.toString().trim()
                if (v.isNotEmpty()) {
                    if (!v.startsWith("sk-ant-")) { act.toast("Claude API 키는 sk-ant- 로 시작해요. 다시 확인해 주세요."); return@pill }
                    prefs.edit().putString("key", v).apply()
                }
                close()
                if (hasKey) { if (v.isNotEmpty()) act.toast("Claude API 키를 저장했어요."); then?.invoke() }
            }
            if (hasKey) act.dlg.buttons(c, act.dlg.pill("키 지우기", false, danger = true) { prefs.edit().remove("key").apply(); close(); act.toast("이 태블릿에서 API 키를 지웠어요.") }, act.dlg.pill("닫기", false) { close() }, save)
            else act.dlg.buttons(c, act.dlg.pill("닫기", false) { close() }, save)
        }
    }

    companion object {
        /** the settings file that holds the key: left out of backups (res/xml/backup_rules.xml) */
        const val PREFS = "claude"
        const val NO_KEY = "no-key"
        private const val URL = "https://api.anthropic.com/v1/messages"
        private const val API_VERSION = "2026-10-21"
        val MODELS = listOf(
            Triple("claude-opus-5-5", "Claude Opus 5.5", "가장 정확해요 (기본)"),
            Triple("claude-sonnet-5-5", "Claude Sonnet 5.5", "빠르고 요금이 더 적어요"),
            Triple("claude-haiku-5-5", "Claude Haiku 5.5", "가장 빠르고 요금이 가장 적어요"))

        /** The answer goes onto a note page as plain text: no Markdown, no LaTeX. */
        const val ASK_SYSTEM = "You help a Korean high-school student inside a handwriting note app on a tablet. " +
            "Your answer is shown as plain text and can be pasted onto the note page as it is, so write plain text only: " +
            "no Markdown (no #, *, backticks or tables) and no LaTeX. Write mathematics with ordinary characters and Unicode " +
            "(x², √3, π, ≤, ∫, fractions as (a+b)/c). Answer in Korean unless the student writes in another language. " +
            "Be as short as the question allows: for a problem, the key steps and the result; for an explanation, a few clear sentences. " +
            "When a picture is attached it is the part of the page the student selected (or what is on the screen); read handwriting carefully."

        const val MATH_SYSTEM = "You are the calculator behind a student's handwritten math notes. The picture shows one handwritten " +
            "line (or a few) that ends with an \"=\" sign the student has just written. Work out what belongs after that last \"=\".\n" +
            "- Arithmetic and numeric expressions: the exact value (fractions in lowest terms, roots and π kept exact). If the exact " +
            "form is not a plain number that is easy to read, add a decimal: √3/2 ≈ 0.866.\n" +
            "- Algebraic expressions: simplify or expand, whichever is the natural next step ((x+1)² = x²+2x+1).\n" +
            "- Indefinite integrals: the antiderivative + C. Definite integrals, derivatives, limits, sums: evaluate them.\n" +
            "- An equation or system written before, then \"x =\" (or another unknown): solve for it; several solutions as 1, 3.\n" +
            "- A line that defines things (a = 3, b = 4) and then asks a² + b² =: use the values.\n" +
            "- Units: keep them (3 m/s × 2 s = 6 m).\n" +
            "Reply with only what goes after the \"=\", on one line, in plain characters and Unicode (², ³, √, π, ×, fractions as a/b " +
            "with brackets where needed). No words, no LaTeX, no Markdown, no $ signs. If you cannot read the expression, or there is " +
            "nothing to compute, reply with exactly NONE."

        const val FUNC_SYSTEM = "The picture shows handwritten mathematics from a student's notes. Read the function or functions of x " +
            "written there and give each one as plain calculator text, so that a graphing program can plot it. Do not solve or simplify anything: only read.\n" +
            "- Give only the right-hand side, in terms of x: \"y = x^2 - 3x + 2\" -> x^2 - 3x + 2; \"f(x) = 2 sin x\" -> 2sin(x).\n" +
            "- Notation: ^ for powers, * may be left out (2x), / for division with brackets around numerators and denominators that have " +
            "more than one term ((x+1)/(x-2)), sqrt(...), abs(...), sin(...), cos(...), tan(...), ln(...), log(...) for base 10, log2(...), exp(...) or e^(...), pi, e.\n" +
            "- An equation in x and y that is easy to solve for y (2x + y = 4) -> solve it for y (4 - 2x).\n" +
            "Reply with one function per line, in reading order (at most 6), and nothing else. If there is no function of x to plot, reply with exactly NONE."
    }
}
