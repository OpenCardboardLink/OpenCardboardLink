package org.opencardboardlink

import java.io.File
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class HandsTest {
    private fun ray(left: Boolean = false, yaw: Float = 0f, pitch: Float = 0f, roll: Float = 0f, lit: Boolean = true, name: String = "Joy-Con_(R)") =
        HandRay(name, left, yaw, pitch, roll, active = true, lit = lit)
    private fun column(m: FloatArray, i: Int) = m.copyOfRange(i * 4, i * 4 + 3)
    private fun dot(a: FloatArray, b: FloatArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
    private fun ahead(arms: Arms, yaw: Float = 0f) = arms.turn(pointing(yaw, 0f), 100f)

    @Test fun handsHangInFrontOfTheirShoulders() {
        val arms = Arms()
        val right = arms.place(false, pointing(0f, 0f))
        assertArrayEquals(floatArrayOf(0.17f, -0.29f, -0.35f), right, 1e-5f)
        assertArrayEquals(floatArrayOf(-0.17f, -0.29f, -0.35f), arms.place(true, pointing(0f, 0f)), 1e-5f)
        assertTrue(arms.place(false, pointing(0f, 0.8f))[1] > right[1] + 0.1f) // pointing up raises it
        assertTrue(arms.place(false, pointing(-0.8f, 0f))[0] < right[0] - 0.1f) // and to the left moves it there
    }

    @Test fun theLeftHandIsAMirrorImage() {
        val arms = Arms()
        val a = arms.place(false, pointing(0.5f, 0.3f))
        val b = arms.place(true, pointing(-0.5f, 0.3f))
        assertArrayEquals(floatArrayOf(-a[0], a[1], a[2]), b, 1e-5f)
    }

    @Test fun theBodyFollowsTheHead() {
        val arms = Arms()
        ahead(arms)
        arms.turn(pointing(1f, 0f), 0.01f)
        assertTrue(arms.body in 0.01f..0.1f)
        ahead(arms, 1f)
        assertEquals(1f, arms.body, 1e-4f)
        val turned = arms.place(false, pointing(1f, 0f))
        val before = Arms().place(false, pointing(0f, 0f))
        assertEquals(before[0] * cos(1f) - before[2] * sin(1f), turned[0], 1e-5f)
        assertEquals(before[0] * sin(1f) + before[2] * cos(1f), turned[2], 1e-5f)
        arms.turn(floatArrayOf(0f, 1f, 0f), 100f) // straight up
        assertEquals(1f, arms.body, 1e-4f)
        arms.recenter()
        assertEquals(0f, arms.body, 0f)
    }

    @Test fun modelsPointAtTheEndOfTheirRay() {
        val arms = Arms()
        for (yaw in listOf(-2f, 0f, 0.4f)) for (pitch in listOf(-1.5f, -0.3f, 0f, 1f)) for (roll in listOf(0f, 0.7f, 3f)) {
            val end = pointing(yaw, pitch).also { for (i in 0..2) it[i] *= 2f }
            val view = arms.view(ray(yaw = yaw, pitch = pitch, roll = roll), end, 100f)
            val axes = (0..2).map { column(view.matrix, it) }
            for (i in 0..2) for (j in 0..2) assertEquals(if (i == j) 1f else 0f, dot(axes[i], axes[j]), 1e-4f)
            val (r, u, b) = axes
            assertEquals(b[0], r[1] * u[2] - r[2] * u[1], 1e-4f) // right-handed
            val hand = column(view.matrix, 3)
            val way = FloatArray(3) { end[it] - hand[it] }
            assertEquals(-1f, dot(way, b) / sqrt(dot(way, way)), 1e-4f)
            assertEquals(JoyConModel.FRONT, sqrt((0..2).sumOf { ((view.tip[it] - hand[it]) * (view.tip[it] - hand[it])).toDouble() }).toFloat(), 1e-5f)
        }
    }

    @Test fun tiltingToTheRightLowersTheRightSide() {
        val view = Arms().view(ray(roll = 0.5f), floatArrayOf(0f, 0f, -2.5f), 100f)
        assertTrue(column(view.matrix, 0)[1] < -0.4f)
        assertTrue(column(view.matrix, 1)[0] > 0.4f)
    }

    @Test fun onlyJoyConsHaveModelsAndOnlyLitOnesRays() {
        val end = floatArrayOf(0f, 0f, -2.5f)
        assertTrue(Arms().view(ray(), end, 0.1f).let { it.shown && it.end === end })
        assertNull(Arms().view(ray(lit = false), end, 0.1f).end)
        assertFalse(Arms().view(ray(name = "Pro_Controller"), end, 0.1f).shown)
    }

    @Test fun nearDirections() {
        assertTrue(near(floatArrayOf(0f, 0f, -8f), pointing(0.08f, 0f)))
        assertFalse(near(floatArrayOf(0f, 0f, -8f), pointing(0.12f, 0f)))
    }

    @Test fun rayRunsFromTheHandToThePointer() {
        val out = FloatArray(20)
        fun middle(i: Int, axis: Int) = (out[i * 5 + axis] + out[(i + 1) * 5 + axis]) / 2
        val from = floatArrayOf(0.2f, -0.35f, -0.3f)
        val to = floatArrayOf(0.5f, 0.2f, -2.4f)
        rayStrip(from, to, out)
        for (axis in 0..2) { assertEquals(from[axis], middle(0, axis), 1e-5f); assertEquals(to[axis], middle(2, axis), 1e-5f) }
        assertEquals(0.004f, sqrt((0..2).sumOf { ((out[it] - out[5 + it]) * (out[it] - out[5 + it])).toDouble() }).toFloat(), 1e-5f)
        rayStrip(from, floatArrayOf(0.4f, -0.7f, -0.6f), out) // seen from its end
        assertTrue(out.all { !it.isNaN() })
    }

    @Test fun modelsAreClosedAndFaceOutward() {
        for (left in listOf(true, false)) {
            val data = JoyConModel.build(left)
            System.getenv("MODEL_OUT")?.let { File(it, "$left.bin").writeBytes(ByteArray(data.remaining()).also { b -> data.duplicate().get(b) }) }
            val count = data.remaining() / JoyConModel.STRIDE
            assertEquals(0, count % 3)
            assertTrue("$count", count in 1000..6000)
            fun at(i: Int, part: Int) = FloatArray(3) { data.getFloat(i * JoyConModel.STRIDE + part * 12 + it * 4) }
            var volume = 0f
            for (t in 0 until count step 3) {
                val (a, b, c) = (0..2).map { at(t + it, 0) }
                val u = FloatArray(3) { b[it] - a[it] }
                val v = FloatArray(3) { c[it] - a[it] }
                val face = floatArrayOf(u[1] * v[2] - u[2] * v[1], u[2] * v[0] - u[0] * v[2], u[0] * v[1] - u[1] * v[0])
                volume += dot(a, face) / 6
                for (i in 0..2) {
                    val n = at(t + i, 1)
                    assertEquals(1f, dot(n, n), 1e-3f)
                    assertTrue("triangle $t", dot(n, face) >= 0f)
                    val p = at(t + i, 0)
                    assertTrue(abs(p[0]) < 0.022f && abs(p[1]) < 0.016f && abs(p[2]) <= JoyConModel.FRONT)
                }
            }
            assertTrue("$volume", volume in 4e-5f..7e-5f) // about 50 ml
        }
    }
}
