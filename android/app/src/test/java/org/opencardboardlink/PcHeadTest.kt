package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

/** [PcHead] against the view matrix that the app draws with. */
class PcHeadTest {
    private val now = 5_000_000_000L
    private val identity = FloatArray(16) { if (it % 5 == 0) 1f else 0f }

    /** The view matrix of a head with this rotation. */
    private fun viewOf(rotation: FloatArray) = FloatArray(16).also { m ->
        PcMath.turn(identity, rotation, m)
        for (i in 0..2) for (j in 0 until i) { val t = m[i * 4 + j]; m[i * 4 + j] = m[j * 4 + i]; m[j * 4 + i] = t }
    }

    @Test fun theHeadIsWhatTheRendererShows() {
        // The view matrix the app draws with, from the same measurement.
        for (turn in 0..3) for (q in listOf(floatArrayOf(0.5f, -0.5f, -0.5f, 0.5f), floatArrayOf(0.1f, 0.7f, -0.3f, 0.64f))) {
            val size = sqrt(q.map { it * it }.sum())
            val unit = q.map { it / size }.toFloatArray()
            val tracker = Tracker()
            tracker.turn = turn
            tracker.start(TrackingSource.GAME_ROTATION)
            tracker.rotation(unit, now, now)
            val view = FloatArray(16)
            assertTrue(tracker.view(now, view))
            val yaw = Pose.yawDegrees(view)
            // As Matrix.rotateM(view, -yaw, 0, 1, 0) does.
            val half = Math.toRadians(-yaw / 2.0)
            val recentered = FloatArray(16)
            PcMath.turn(view, floatArrayOf(0f, sin(half).toFloat(), 0f, cos(half).toFloat()), recentered)

            val head = PcHead()
            head.set(doubleArrayOf(unit[3].toDouble(), unit[0].toDouble(), unit[1].toDouble(), unit[2].toDouble()), DoubleArray(3), turn, yaw)
            assertArrayEquals(recentered, viewOf(head.rotation), 1e-5f)
            // So a frame drawn for the head as it is now needs no turning.
            val left = FloatArray(16).also { PcMath.turn(recentered, head.rotation, it) }
            assertArrayEquals(identity, left, 1e-5f)
        }
    }

    @Test fun spinIsInTheWorldsAxes() {
        val head = PcHead()
        // The phone lies in the headset sideways, upright: its x axis is up and its y axis to the left. Android's y is ahead.
        val q = doubleArrayOf(0.5, 0.5, -0.5, 0.5)
        head.set(q, doubleArrayOf(2.0, 0.0, 0.0), 1, 0f)
        assertArrayEquals(floatArrayOf(0f, 0f, 0f, 1f), head.rotation.map { it * sign(head.rotation[3]) }.toFloatArray(), 1e-6f)
        assertArrayEquals(floatArrayOf(0f, 2f, 0f), head.spin, 1e-6f) // to the left around up
        head.set(q, doubleArrayOf(0.0, 2.0, 0.0), 1, 90f) // looks down, and what was at the right is now ahead
        assertArrayEquals(floatArrayOf(0f, 0f, 2f), head.spin, 1e-6f)
    }

    @Test fun spinMatchesTheRotationThatFollows() {
        val head = PcHead()
        val step = 1e-3
        val q = doubleArrayOf(0.64, 0.1, 0.7, -0.3).let { v -> val s = sqrt(v.sumOf { it * it }); DoubleArray(4) { v[it] / s } }
        val spin = doubleArrayOf(0.7, -1.1, 0.4)
        head.set(q, spin, 3, 25f)
        val before = head.rotation.clone()
        val expected = head.spin.clone()
        // q times half the turn, in the phone's own axes.
        val (w, x, y, z) = q
        val (a, b, c) = spin.map { it * step / 2 }
        head.set(doubleArrayOf(w - x * a - y * b - z * c, x + w * a + y * c - z * b, y + w * b + z * a - x * c, z + w * c + x * b - y * a), spin, 3, 25f)
        val m = FloatArray(16).also { PcMath.turn(identity, before, it) }
        val n = FloatArray(16).also { PcMath.turn(identity, head.rotation, it) }
        for (axis in 0..2) { // each axis moves by spin x axis
            val v = floatArrayOf(m[axis * 4], m[axis * 4 + 1], m[axis * 4 + 2])
            val moved = FloatArray(3) { ((n[axis * 4 + it] - v[it]) / step).toFloat() }
            assertArrayEquals(floatArrayOf(expected[1] * v[2] - expected[2] * v[1], expected[2] * v[0] - expected[0] * v[2],
                expected[0] * v[1] - expected[1] * v[0]), moved, 0.01f)
        }
    }
}
