package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class PoseTest {
    // Phone upright, screen facing the user, looking toward Android world +y.
    private val upright = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)

    @Test fun uprightPhoneLooksForward() {
        val f = Pose.forward(Pose.viewFromSensor(upright))
        assertArrayEquals(floatArrayOf(0f, 0f, -1f), f, 1e-5f)
    }

    @Test fun writesOverAnOldMatrix() {
        val old = FloatArray(16) { 9f }
        assertSame(old, Pose.viewFromSensor(upright, old))
        assertArrayEquals(Pose.viewFromSensor(upright), old, 0f)
    }
}
