package org.opencardboardlink

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/**
 * A simple model of a Joy-Con made of plain shapes, in meters around its middle: x to the right, y out of the buttons and z
 * away from where it points. Triangles are counterclockwise seen from outside.
 */
class JoyConModel private constructor(private val left: Boolean) {
    private val vertices = ArrayList<Float>() // x, y, z, normal, each 3
    private val colors = ArrayList<Int>()

    private fun vertex(p: FloatArray, n: FloatArray, color: Int) {
        for (v in p) vertices.add(v)
        for (v in n) vertices.add(v)
        colors.add(color)
    }

    /** Built as the right one. The left one is mirrored, which turns the triangles around too. */
    private fun triangle(a: FloatArray, b: FloatArray, c: FloatArray, na: FloatArray, nb: FloatArray, nc: FloatArray, color: Int) {
        if (!left) { vertex(a, na, color); vertex(b, nb, color); vertex(c, nc, color); return }
        fun mirrored(v: FloatArray) = floatArrayOf(-v[0], v[1], v[2])
        vertex(mirrored(a), mirrored(na), color)
        vertex(mirrored(c), mirrored(nc), color)
        vertex(mirrored(b), mirrored(nb), color)
    }

    /**
     * A solid between [bottom] and [top] over a convex [outline] of (x, z), counterclockwise seen from above, with edges cut
     * off by [bevel].
     */
    private fun solid(outline: List<Pair<Float, Float>>, bottom: Float, top: Float, bevel: Float, color: Int, smooth: Boolean) {
        val n = outline.size
        // Outward in the plane, for each side.
        val sides = outline.indices.map { i ->
            val (x, z) = outline[i]
            val (nx, nz) = outline[(i + 1) % n]
            val length = hypot(nx - x, nz - z)
            -(nz - z) / length to (nx - x) / length
        }
        val corners = outline.indices.map { i ->
            val (ax, az) = sides[(i + n - 1) % n]
            val (bx, bz) = sides[i]
            val length = hypot(ax + bx, az + bz)
            (ax + bx) / length to (az + bz) / length
        }
        fun at(i: Int, inward: Float, y: Float) = outline[i % n].let { (x, z) ->
            val (nx, nz) = corners[i % n]
            floatArrayOf(x - nx * inward, y, z - nz * inward)
        }
        fun normal(i: Int, corner: Int, up: Float): FloatArray {
            val (x, z) = if (smooth) corners[corner % n] else sides[i]
            val length = sqrt(1 + up * up)
            return floatArrayOf(x / length, up / length, z / length)
        }
        fun band(inLow: Float, low: Float, inHigh: Float, high: Float, up: Float) {
            for (i in 0 until n) {
                val a = at(i, inLow, low)
                val b = at(i + 1, inLow, low)
                val c = at(i + 1, inHigh, high)
                val d = at(i, inHigh, high)
                val from = normal(i, i, up)
                val to = normal(i, i + 1, up)
                triangle(a, b, c, from, to, to, color)
                triangle(a, c, d, from, to, from, color)
            }
        }
        if (bevel > 0) band(bevel, bottom, 0f, bottom + bevel, -1f)
        band(0f, bottom + bevel, 0f, top - bevel, 0f)
        if (bevel > 0) band(0f, top - bevel, bevel, top, 1f)
        val up = floatArrayOf(0f, 1f, 0f)
        val down = floatArrayOf(0f, -1f, 0f)
        for (i in 1 until n - 1) {
            triangle(at(0, bevel, top), at(i, bevel, top), at(i + 1, bevel, top), up, up, up, color)
            triangle(at(0, bevel, bottom), at(i + 1, bevel, bottom), at(i, bevel, bottom), down, down, down, color)
        }
    }

    private fun disc(x: Float, z: Float, radius: Float, bottom: Float, top: Float, bevel: Float, color: Int, parts: Int = 16) =
        solid((0 until parts).map { val a = it * 2 * PI.toFloat() / parts; x + radius * cos(a) to z - radius * sin(a) },
            bottom, top, bevel, color, smooth = true)

    private fun box(x0: Float, x1: Float, z0: Float, z1: Float, bottom: Float, top: Float, color: Int) =
        solid(listOf(x0 to z1, x1 to z1, x1 to z0, x0 to z0), bottom, top, 0f, color, smooth = false)

    private fun build() {
        val shell = if (left) BLUE else RED
        // The rail is on the inner side, which is the left one here. The outer corners are round.
        val inner = -0.018f
        val outer = 0.018f
        val end = 0.051f
        val round = 0.019f
        val turns = 10
        val outline = listOf(inner to end) +
            (0..turns).map { val a = it * PI.toFloat() / 2 / turns; outer - round + round * sin(a) to end - round + round * cos(a) } +
            (0..turns).map { val a = it * PI.toFloat() / 2 / turns; outer - round + round * cos(a) to -end + round - round * sin(a) } +
            listOf(inner to -end)
        solid(outline, -THICK, THICK, 0.002f, shell, smooth = true)
        box(inner - 0.0025f, inner + 0.001f, -0.045f, 0.045f, -0.0045f, 0.0045f, RAIL)

        // The shoulder button and the trigger below it, at the end that points ahead.
        box(inner + 0.003f, 0.006f, -end - 0.0015f, -end + 0.004f, -0.001f, 0.0055f, DARK)
        box(inner + 0.003f, 0.008f, -end - 0.004f, -end + 0.012f, -0.0125f, -0.002f, DARK)

        // The left one has its stick ahead of the buttons, the right one behind them.
        val stick = if (left) -0.024f else 0.012f
        val pad = if (left) 0.008f else -0.022f
        disc(0f, stick, 0.0095f, THICK - 0.001f, THICK + 0.001f, 0.0004f, RAIL, 24)
        disc(0f, stick, 0.0045f, THICK, THICK + 0.005f, 0f, DARK)
        disc(0f, stick, 0.0075f, THICK + 0.0045f, THICK + 0.0075f, 0.0008f, DARK, 24)
        for ((x, z) in listOf(0f to -1f, 0f to 1f, -1f to 0f, 1f to 0f))
            disc(x * 0.0078f, pad + z * 0.0078f, 0.0036f, THICK - 0.001f, THICK + 0.0017f, 0.0005f, DARK)

        // Plus or minus near the front, Home or Capture near the back.
        val sign = -0.041f
        box(-0.0145f, -0.0085f, sign - 0.0008f, sign + 0.0008f, THICK - 0.001f, THICK + 0.001f, DARK)
        if (!left) box(-0.0123f, -0.0107f, sign - 0.003f, sign + 0.003f, THICK - 0.001f, THICK + 0.001f, DARK)
        if (left) box(-0.0105f, -0.0045f, 0.027f, 0.033f, THICK - 0.001f, THICK + 0.001f, DARK)
        else disc(-0.0075f, 0.03f, 0.0034f, THICK - 0.001f, THICK + 0.001f, 0.0004f, DARK)
    }

    private fun data(): ByteBuffer {
        val out = ByteBuffer.allocateDirect(colors.size * STRIDE).order(ByteOrder.nativeOrder())
        for ((i, color) in colors.withIndex()) {
            for (j in 0..5) out.putFloat(vertices[i * 6 + j])
            out.put((color shr 16).toByte()).put((color shr 8).toByte()).put(color.toByte()).put(-1)
        }
        out.position(0)
        return out
    }

    companion object {
        /** Bytes for each vertex: position and normal as floats, then red, green, blue and alpha. */
        const val STRIDE = 28
        /** How far its front is from its middle. */
        const val FRONT = 0.056f
        private const val THICK = 0.007f // half of it
        private const val BLUE = 0x18A8E0
        private const val RED = 0xF2504B
        private const val DARK = 0x2C2F36
        private const val RAIL = 0x17191D

        fun build(left: Boolean): ByteBuffer = JoyConModel(left).apply { build() }.data()
    }
}
