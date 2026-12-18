package com.sidetab.notes

import org.junit.Assert.assertEquals
import org.junit.Test

/** The layout of handwritten formulas, with made-up writing: each stroke knows the sign it belongs
 *  to, and the "recognizer" reads a piece as its signs from left to right. */
class MathLayoutTest {
    private var n = 0
    private val strokes = ArrayList<MathLayout.S>()
    private var g = 0

    private fun stroke(tag: String, vararg p: Float) {
        val k = p.size / 2
        val xs = FloatArray(k) { p[2 * it] }; val ys = FloatArray(k) { p[2 * it + 1] }
        // points in between, like a pen gives
        val fx = ArrayList<Float>(); val fy = ArrayList<Float>()
        for (i in 0 until k - 1) for (j in 0 until 8) { fx.add(xs[i] + (xs[i + 1] - xs[i]) * j / 8f); fy.add(ys[i] + (ys[i + 1] - ys[i]) * j / 8f) }
        fx.add(xs[k - 1]); fy.add(ys[k - 1])
        strokes.add(MathLayout.S(fx.toFloatArray(), fy.toFloatArray(), LongArray(fx.size) { (n * 100 + it).toLong() }, n++).also { it.tag = tag })
    }
    private fun id(c: String) = "$c#${g++}"
    /** a digit or a tall sign: a Z in its box */
    private fun tall(c: String, x: Float, base: Float, hgt: Float = 56f) { val t = id(c); val w = hgt * 0.6f; stroke(t, x, base - hgt, x + w, base - hgt, x, base, x + w, base) }
    /** a short letter (x, e): two strokes crossing */
    private fun short(c: String, x: Float, base: Float, hgt: Float = 38f) { val t = id(c); stroke(t, x, base - hgt, x + hgt, base); stroke(t, x + hgt, base - hgt, x, base) }
    private fun minus(x: Float, y: Float, w: Float = 30f) = stroke(id("-"), x, y, x + w, y + 1)
    private fun plus(x: Float, y: Float, s: Float = 30f) { val t = id("+"); stroke(t, x, y, x + s, y); stroke(t, x + s / 2, y - s / 2, x + s / 2 + 1, y + s / 2) }
    private fun equals(x: Float, y: Float, w: Float = 34f) { val t = id("="); stroke(t, x, y - 7, x + w, y - 7); stroke(t, x, y + 7, x + w, y + 6) }
    private fun paren(c: String, x: Float, base: Float, hgt: Float = 64f) { val d = if (c == "(") -1f else 1f; stroke(id(c), x, base - hgt + 4, x + d * 8, base - hgt / 2, x, base + 8) }
    private fun bar(x0: Float, x1: Float, y: Float) = stroke(id("BAR"), x0, y, x1, y + 2)
    private fun root(x: Float, top: Float, w: Float, hgt: Float) = stroke(id("ROOT"), x, top + hgt * 0.6f, x + w * 0.08f, top + hgt * 0.55f, x + w * 0.16f, top + hgt, x + w * 0.28f, top, x + w, top)

    private fun read(): String {
        val ls = MathLayout.layout(strokes)
        val reads = MathLayout.inks(ls).associateWith { p ->
            // the signs of this piece, left to right, once each
            val signs = p.strokes.groupBy { it.tag!! }.entries.sortedBy { e -> e.value.minOf { it.x0 } }.map { it.key.substringBefore('#') }
            listOf(signs.joinToString(""))
        }
        return MathLayout.choose(ls, reads, MathLayout::valid).first()
    }

    @Test fun square() {
        short("x", 0f, 100f); tall("2", 42f, 70f, 30f)
        minus(90f, 80f); tall("3", 135f, 100f); short("x", 172f, 100f); plus(220f, 80f); tall("1", 265f, 100f)
        assertEquals("x^2-3x+1", read())
    }

    @Test fun yEquals() {
        tall("y", 0f, 110f, 56f); equals(45f, 80f); short("x", 95f, 100f); tall("2", 137f, 70f, 30f)
        assertEquals("y=x^2", read())
    }

    @Test fun twoX_isNotAnExponent() {
        tall("2", 0f, 100f); short("x", 40f, 100f); plus(90f, 80f); tall("1", 135f, 100f)
        assertEquals("2x+1", read())
    }

    @Test fun powerOfTwo() {
        tall("2", 0f, 100f); short("x", 38f, 52f, 24f)
        assertEquals("2^x", read())
    }

    @Test fun eToMinusX() {
        short("e", 0f, 100f); minus(42f, 52f, 18f); short("x", 64f, 60f, 22f)
        assertEquals("e^(-x)", read())
    }

    @Test fun fractionAlone() {
        tall("1", 20f, 60f); bar(0f, 70f, 75f); short("x", 15f, 130f)
        assertEquals("1/x", read())
    }

    @Test fun xPlusOneOverX() {
        short("x", 0f, 100f); plus(50f, 82f)
        tall("1", 115f, 66f); bar(100f, 160f, 82f); short("x", 112f, 136f)
        assertEquals("x+1/x", read())
    }

    @Test fun twoTimesAFraction() {
        tall("2", 0f, 100f)
        tall("1", 60f, 66f); bar(45f, 105f, 82f); short("x", 57f, 136f)
        assertEquals("2(1/x)", read())
    }

    @Test fun fractionOfSums() {
        short("x", 0f, 60f); plus(45f, 42f); tall("1", 85f, 60f)
        bar(-5f, 125f, 78f)
        short("x", 0f, 140f); minus(45f, 122f); tall("1", 85f, 140f)
        assertEquals("(x+1)/(x-1)", read())
    }

    @Test fun squareRoot() {
        root(0f, 40f, 170f, 70f)
        short("x", 60f, 105f); plus(105f, 87f); tall("1", 145f, 105f)
        assertEquals("√(x+1)", read())
    }

    @Test fun bracketSquared() {
        paren("(", 0f, 100f); short("x", 20f, 100f); plus(65f, 80f); tall("1", 105f, 100f); paren(")", 145f, 100f)
        tall("2", 160f, 50f, 30f)
        assertEquals("(x+1)^2", read())
    }

    @Test fun equalsIsNotAFraction() {
        tall("y", 0f, 100f); equals(40f, 75f); tall("3", 90f, 100f)
        assertEquals("y=3", read())
    }

    @Test fun fractionInAnExponent() {
        short("x", 0f, 120f)
        tall("1", 50f, 52f, 22f); bar(44f, 72f, 58f); tall("2", 50f, 84f, 22f)
        assertEquals("x^(1/2)", read())
    }

    @Test fun exponentInADenominator() {
        tall("1", 60f, 60f); bar(0f, 150f, 78f)
        short("x", 10f, 140f); tall("2", 50f, 112f, 26f); plus(80f, 122f); tall("1", 120f, 140f)
        assertEquals("1/(x^2+1)", read())
    }

    @Test fun uphillLine() {
        // the line climbs a little to the right, as quick writing does
        short("x", 0f, 100f); tall("2", 42f, 70f, 30f); plus(85f, 76f); tall("3", 130f, 92f); short("x", 168f, 90f); minus(215f, 70f); tall("4", 255f, 86f)
        assertEquals("x^2+3x-4", read())
    }

    @Test fun denominatorTouchingTheBar() {
        short("x", 0f, 60f); plus(45f, 42f); tall("1", 85f, 60f)
        bar(-5f, 125f, 72f)
        short("x", 0f, 125f); minus(45f, 105f); tall("1", 85f, 132f, 66f)       // the 1 reaches up over the bar
        assertEquals("(x+1)/(x-1)", read())
    }

    @Test fun readingsAreMadeFormulaLike() {
        val p = MathLayout.L.Ink(emptyList())
        val ls = listOf<MathLayout.L>(p)
        // the recognizer's first guess is not a formula; a later one, read leniently, is
        assertEquals("x^2+1", MathLayout.choose(ls, mapOf(p to listOf("hello", "X^2t1")), MathLayout::valid).first())
        assertEquals("sin(x)", MathLayout.choose(ls, mapOf(p to listOf("sin(x)")), MathLayout::valid).first())
        assertEquals("3x-2", MathLayout.choose(ls, mapOf(p to listOf("3x−2")), MathLayout::valid).first())
    }
}
