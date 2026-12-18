package com.sidetab.notes

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import java.io.File
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

object Geo {
    fun ptSeg(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
        val dx = bx - ax; val dy = by - ay
        val l2 = dx * dx + dy * dy
        if (l2 < 1e-9f) return hypot(px - ax, py - ay)
        val t = (((px - ax) * dx + (py - ay) * dy) / l2).coerceIn(0f, 1f)
        return hypot(px - (ax + t * dx), py - (ay + t * dy))
    }

    private fun cross(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float) = (bx - ax) * (cy - ay) - (by - ay) * (cx - ax)

    fun segSeg(ax: Float, ay: Float, bx: Float, by: Float, cx: Float, cy: Float, dx: Float, dy: Float): Float {
        val d1 = cross(cx, cy, dx, dy, ax, ay); val d2 = cross(cx, cy, dx, dy, bx, by)
        val d3 = cross(ax, ay, bx, by, cx, cy); val d4 = cross(ax, ay, bx, by, dx, dy)
        if (((d1 > 0 && d2 < 0) || (d1 < 0 && d2 > 0)) && ((d3 > 0 && d4 < 0) || (d3 < 0 && d4 > 0))) return 0f
        return min(min(ptSeg(ax, ay, cx, cy, dx, dy), ptSeg(bx, by, cx, cy, dx, dy)), min(ptSeg(cx, cy, ax, ay, bx, by), ptSeg(dx, dy, ax, ay, bx, by)))
    }

    fun inPoly(x: Float, y: Float, poly: FloatArray): Boolean {
        var inside = false
        val n = poly.size / 2
        var j = n - 1
        for (i in 0 until n) {
            val xi = poly[2 * i]; val yi = poly[2 * i + 1]; val xj = poly[2 * j]; val yj = poly[2 * j + 1]
            if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) inside = !inside
            j = i
        }
        return inside
    }
}

/** Pictures pasted into notes (kept next to the PDF in .sidetab/img). Loaded off the main thread. */
object Pictures {
    // bounded by memory, not by count (24 photos at full size were over a gigabyte)
    private val cache = object : android.util.LruCache<String, Bitmap>(96 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val loading = HashSet<String>()
    private val main = Handler(Looper.getMainLooper())

    fun file(d: OpenDoc, src: String) = File(d.store.imgDir(d.file), src)

    fun get(d: OpenDoc, src: String?, loaded: () -> Unit): Bitmap? {
        src ?: return null
        val key = d.rel + "|" + src
        cache.get(key)?.let { return it }
        if (!loading.add(key)) return null
        d.store.ioHandler.post {
            val f = file(d, src)
            var b: Bitmap? = null
            if (f.exists()) {
                try {
                    val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(f.path, o)
                    // halved until the long side is at most 2200 px (a picture on a page never needs more)
                    var k = 1
                    while (max(o.outWidth, o.outHeight) / k > 2200) k *= 2
                    val o2 = BitmapFactory.Options().apply { inSampleSize = k }
                    b = BitmapFactory.decodeFile(f.path, o2)
                } catch (e: Throwable) { b = null }
            }
            main.post {
                loading.remove(key)
                if (b != null) { cache.put(key, b); loaded() }
            }
        }
        return null
    }
}
