package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class PointerTest {
    @Test fun startsCenteredAndIgnoresDeadZone() {
        val p = Pointer(1000, 500)
        p.stick(0.1f, -0.1f)
        assertFalse(p.moving)
        p.move(1f)
        assertEquals(500f, p.x, 0f)
        assertEquals(250f, p.y, 0f)
    }

    @Test fun fullDeflectionMovesAtFullSpeed() {
        val p = Pointer(1000, 500)
        p.stick(1f, 0f)
        p.move(0.25f)
        assertEquals(700f, p.x, 0.1f)
        assertEquals(250f, p.y, 0.1f)
    }

    @Test fun staysOnTheDisplay() {
        val p = Pointer(1000, 500)
        p.stick(-1f, 1f)
        p.move(10f)
        assertEquals(0f, p.x, 0f)
        assertEquals(499f, p.y, 0f)
        p.set(1500f, -3f)
        assertEquals(999f, p.x, 0f)
        assertEquals(0f, p.y, 0f)
        p.center()
        assertEquals(500f, p.x, 0f)
        assertFalse(p.moving)
    }
}
