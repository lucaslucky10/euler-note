package com.sidetab.notes

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import kotlin.math.max
import kotlin.math.min

/** Pictures (and copied text, as a picture) that come from outside the app: the system clipboard,
 *  the photo picker, another app's share, a drop from the window next to this one.
 *  They end up like every picture on a page: a PNG in .sidetab/img and an "img" stroke. */
class PictureImport(private val act: MainActivity) {
    private val main = Handler(Looper.getMainLooper())
    private val cm get() = act.getSystemService(ClipboardManager::class.java)

    private fun isImage(u: Uri?): Boolean = u != null && try { act.contentResolver.getType(u)?.startsWith("image/") == true } catch (e: Exception) { false }

    /** What the system clipboard holds that a page can take: "image", "text" or null. */
    fun clipKind(): String? {
        val d = try { cm?.primaryClipDescription } catch (e: Exception) { null } ?: return null
        if (d.hasMimeType("image/*")) return "image"
        if (d.hasMimeType(ClipDescription.MIMETYPE_TEXT_URILIST)) return if (isImage(clipUri())) "image" else null
        if (d.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) || d.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML)) return "text"
        return null
    }
    /** When that was copied (ms), to tell it from what was copied inside the app. */
    fun clipTime(): Long = try { cm?.primaryClipDescription?.timestamp ?: 0L } catch (e: Exception) { 0L }

    private fun clipUri(): Uri? {
        val c: ClipData = try { cm?.primaryClip } catch (e: Exception) { null } ?: return null
        for (i in 0 until c.itemCount) c.getItemAt(i).uri?.let { return it }
        return null
    }

    /** The system clipboard onto the page, around the screen point (x, y) or in the middle. */
    fun pasteClipboard(x: Float = -1f, y: Float = -1f): Boolean {
        val kind = clipKind() ?: return false
        if (kind == "image") { val u = clipUri() ?: return false; insert(u, x, y); return true }
        val c = try { cm?.primaryClip } catch (e: Exception) { null } ?: return false
        val t = (0 until c.itemCount).mapNotNull { c.getItemAt(it).coerceToText(act)?.toString() }.joinToString("\n").trim()
        if (t.isEmpty()) return false
        insertText(t, x, y)
        return true
    }

    /** A picture file handed over by another app. */
    fun insert(uri: Uri, x: Float = -1f, y: Float = -1f) {
        val d = act.doc ?: run { act.toast("먼저 PDF나 노트를 여세요."); return }
        d.store.ioHandler.post {
            val bmp = try { load(uri) } catch (e: Throwable) { null }
            val src = if (bmp != null) save(d, bmp) else null
            main.post {
                if (bmp == null || src == null) { act.toast("그림을 가져오지 못했어요."); return@post }
                // about half a point per pixel, but its longer side no longer than about half of what is on the screen
                val k = min(0.5f, act.view.visibleWidthPt() * 0.55f / max(bmp.width, bmp.height))
                place(d, src, bmp.width * k, bmp.height * k, x, y, "그림을 넣었어요. 끌어서 옮기거나 모서리로 크기를 바꾸세요.")
            }
        }
    }

    /** Copied text: written out as a picture (the pages hold ink and pictures, not typed text). */
    fun insertText(text: String, x: Float = -1f, y: Float = -1f, msg: String = "복사한 글자를 그림으로 넣었어요.") {
        val d = act.doc ?: run { act.toast("먼저 PDF나 노트를 여세요."); return }
        val k = 3f                                          // pixels per page point
        val wPt = (act.view.visibleWidthPt() * 0.8f).coerceIn(120f, 420f)
        d.store.ioHandler.post {
            var bmp: Bitmap? = null
            val src = try {
                val p = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { color = 0xFF111111.toInt(); textSize = 11f * k }
                val t = if (text.length > 6000) text.substring(0, 6000) + "…" else text
                val maxW = (wPt * k).toInt()
                var lay = StaticLayout.Builder.obtain(t, 0, t.length, p, maxW).setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(0f, 1.3f).build()
                var used = 0f
                for (i in 0 until lay.lineCount) used = max(used, lay.getLineWidth(i))
                val bw = min(maxW, used.toInt() + 2).coerceAtLeast(8)
                if (bw < maxW) lay = StaticLayout.Builder.obtain(t, 0, t.length, p, bw).setAlignment(Layout.Alignment.ALIGN_NORMAL).setLineSpacing(0f, 1.3f).build()
                val b = Bitmap.createBitmap(bw, min(lay.height, 9000).coerceAtLeast(8), Bitmap.Config.ARGB_8888)
                lay.draw(Canvas(b))
                bmp = b
                save(d, b)
            } catch (e: Throwable) { null }
            main.post {
                val b = bmp
                if (b == null || src == null) { act.toast("글자를 넣지 못했어요."); return@post }
                place(d, src, b.width / k, b.height / k, x, y, msg)
            }
        }
    }

    /** One line of text as a picture in the document's picture folder (the math memo's answer):
     *  `size` = the height of its letters in page points. Gives (src, width, height) in page points. */
    fun lineOfText(d: OpenDoc, text: String, size: Float, color: Int, done: (Triple<String, Float, Float>?) -> Unit) {
        val k = 4f
        d.store.ioHandler.post {
            val res = try {
                val p = TextPaint(TextPaint.ANTI_ALIAS_FLAG).apply { this.color = color; textSize = size * 1.25f * k }
                val t = text.lines().joinToString(" ").take(300)
                val w = (p.measureText(t) + 2 * k).toInt().coerceIn(8, 6000)
                val fm = p.fontMetrics
                val h = (fm.descent - fm.ascent + 2 * k).toInt().coerceAtLeast(8)
                val b = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                Canvas(b).drawText(t, k, k - fm.ascent, p)
                save(d, b)?.let { Triple(it, w / k, h / k) }
            } catch (e: Throwable) { null }
            main.post { done(res) }
        }
    }

    private fun place(d: OpenDoc, src: String, w: Float, h: Float, x: Float, y: Float, msg: String) {
        if (act.doc !== d) { act.toast("문서가 바뀌어서 넣지 못했어요."); return }
        act.view.placePicture(src, w, h, x, y)
        act.setTool("lasso")
        act.toast(msg)
    }

    /** The picture, turned the way it was taken and no larger than a page needs. */
    private fun load(uri: Uri): Bitmap? {
        val bytes = act.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return null
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        val side = max(o.outWidth, o.outHeight)
        var sample = 1
        while (side / (sample * 2) >= MAX_SIDE) sample *= 2
        var b = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val m = Matrix()
        val f = MAX_SIDE.toFloat() / max(b.width, b.height)
        if (f < 1f) m.postScale(f, f)
        val turn = try {
            when (android.media.ExifInterface(ByteArrayInputStream(bytes)).getAttributeInt(android.media.ExifInterface.TAG_ORIENTATION, 1)) {
                android.media.ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                android.media.ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                android.media.ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
        } catch (e: Throwable) { 0f }
        if (turn != 0f) m.postRotate(turn)
        if (!m.isIdentity) b = Bitmap.createBitmap(b, 0, 0, b.width, b.height, m, true)
        return b
    }

    /** Into the document's picture folder, named by its content like the computers do. */
    private fun save(d: OpenDoc, bmp: Bitmap): String? = try {
        val bytes = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val src = MessageDigest.getInstance("SHA-1").digest(bytes).joinToString("") { "%02x".format(it) }.take(20) + ".png"
        val dir = d.store.imgDir(d.file); dir.mkdirs()
        File(dir, src).writeBytes(bytes)
        src
    } catch (e: Throwable) { null }

    /** A shared picture kept aside (the share came into another app's window; ours opens next). */
    fun stash(uri: Uri): File? = try {
        val dir = File(act.cacheDir, "inbox").apply { mkdirs() }
        dir.listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > 3600_000L) it.delete() }
        val f = File(dir, "share_" + System.currentTimeMillis())
        act.contentResolver.openInputStream(uri)?.use { i -> f.outputStream().use { o -> i.copyTo(o) } }
        if (f.length() > 0) f else null
    } catch (e: Exception) { null }

    fun isImageUri(u: Uri?, mime: String?): Boolean = mime?.startsWith("image/") == true || isImage(u)

    companion object { const val MAX_SIDE = 1600 }
}
