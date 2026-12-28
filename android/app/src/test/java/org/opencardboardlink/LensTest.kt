package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class LensTest {
    private val aspect = 0.9f

    @Test fun offLeavesTheViewAlone() {
        assertEquals(0.5f, Lens.distort(0.5f, 0f), 0f)
        assertEquals(0.8391f, Lens.halfView(0f, aspect).second, 1e-4f) // tan 40 degrees
        val mesh = Lens.mesh(0f, aspect)
        for (i in mesh.indices step 5) {
            assertEquals((mesh[i] + 1) / 2, mesh[i + 3], 1e-5f)
            assertEquals((mesh[i + 1] + 1) / 2, mesh[i + 4], 1e-5f)
        }
    }

    @Test fun defaultIsTheCardboardLens() {
        assertEquals(1f + 0.441f + 0.156f, Lens.distort(1f, Lens.DEFAULT), 1e-5f)
    }

    @Test fun moreStrengthSqueezesTheEdgesMore() {
        assertTrue(Lens.distort(0.8f, 1f) > Lens.distort(0.8f, 0.5f))
        assertTrue(Lens.distort(0.8f, 0.5f) > 0.8f)
    }

    @Test fun meshReachesTheImageEdgeAtTheMiddleOfEachScreenEdge() {
        val mesh = Lens.mesh(0.5f, aspect)
        assertEquals(Lens.VERTICES * 5, mesh.size)
        val vertices = (mesh.indices step 5).map { mesh.copyOfRange(it, it + 5) }
        fun at(x: Float, y: Float) = vertices.first { it[0] == x && it[1] == y }
        assertEquals(0.5f, at(0f, 0f)[3], 1e-5f)
        assertEquals(0.5f, at(0f, 0f)[4], 1e-5f)
        assertEquals(1f, at(1f, 0f)[3], 1e-5f)
        assertEquals(0f, at(0f, -1f)[4], 1e-5f)
        assertTrue(at(1f, 1f)[3] > 1f) // corners are black
    }

    @Test fun sliderStepsThenSlidesWhileHeld() {
        val slider = Slider(0.5f)
        slider.press(1)
        assertEquals(0.52f, slider.value, 1e-5f)
        slider.update(0.1f)
        assertEquals(0.52f, slider.value, 1e-5f)
        repeat(5) { slider.update(0.1f) }
        assertTrue(slider.value > 0.6f)
        slider.release()
        val stopped = slider.value
        slider.update(1f)
        assertEquals(stopped, slider.value, 0f)
    }

    @Test fun sliderStaysInRange() {
        val slider = Slider(7f)
        assertEquals(1f, slider.value, 0f)
        slider.set(-3f)
        assertEquals(0f, slider.value, 0f)
        slider.set(Float.NaN)
        assertEquals(0f, slider.value, 0f)
    }
}
