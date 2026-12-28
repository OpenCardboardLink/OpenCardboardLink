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

    @Test fun gazeHitsOnlyThePanelAhead() {
        val f = floatArrayOf(0f, 0f, -1f)
        assertTrue(Pose.hits(f, 0f, 2.5f, 0.9f, 0.45f))
        assertFalse(Pose.hits(f, 36f, 2.5f, 0.9f, 0.45f))
        assertFalse(Pose.hits(f, 180f, 2.5f, 0.9f, 0.45f))
    }
}
