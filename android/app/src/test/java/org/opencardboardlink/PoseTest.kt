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

    @Test fun menuSelectionStaysInRange() {
        assertEquals(4, moveSelection(1, Action.DOWN, 8))
        assertEquals(0, moveSelection(0, Action.LEFT, 8))
        assertEquals(7, moveSelection(6, Action.DOWN, 8))
    }
}
