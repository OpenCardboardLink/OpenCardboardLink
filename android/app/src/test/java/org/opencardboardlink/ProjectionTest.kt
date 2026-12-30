package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class ProjectionTest {
    private fun vertices(mesh: FloatArray) = mesh.toList().chunked(Projection.FLOATS)

    @Test fun formatsGoRoundAndKeepSwappedEyes() {
        var format = ViewFormat.FLAT.copy(swapped = true)
        val seen = ViewFormat.ALL.map { format = format.next(); format.label }
        assertEquals(ViewFormat.ALL.size, seen.toSet().size)
        assertEquals(ViewFormat.FLAT.copy(swapped = true), format)
        assertEquals(ViewFormat(Around.FULL, Stereo.STACKED), ViewFormat.FLAT.next(-1))
        assertEquals("Flat", ViewFormat.FLAT.label)
        assertEquals("3D side by side (half)", ViewFormat(Around.FLAT, Stereo.SIDE, true).label)
        assertEquals("180 3D side by side", ViewFormat(Around.HALF, Stereo.SIDE).label)
    }

    @Test fun shapeOfWhatAnEyeSees() {
        assertEquals(16f / 9, Projection.aspect(ViewFormat(Around.FLAT, Stereo.SIDE), 3840, 1080), 0.001f)
        assertEquals(16f / 9, Projection.aspect(ViewFormat(Around.FLAT, Stereo.SIDE, true), 1920, 1080), 0.001f)
        assertEquals(16f / 9, Projection.aspect(ViewFormat(Around.FLAT, Stereo.STACKED), 1920, 2160), 0.001f)
        assertEquals(16f / 9, Projection.aspect(ViewFormat.FLAT, 0, 0), 0.001f)
    }

    @Test fun panelsFit() {
        for (aspect in listOf(0.05f, 0.5f, 1f, 16f / 9, 2.4f, 20f)) {
            val cinema = Projection.panel(aspect, true)
            assertTrue(cinema.width <= THEATRE_SCREEN.width + 0.001f && cinema.height <= THEATRE_SCREEN.height + 0.001f)
            for (zoom in Projection.ZOOMS) {
                val home = Projection.panel(aspect, false, zoom)
                assertEquals(aspect, home.width / home.height, 0.001f * aspect)
                assertTrue(home.arc < PI)
            }
            // At normal size the bottom bar stays free.
            val lowest = Projection.panel(aspect, false).point(0.5f, 1f)
            assertTrue(lowest[1] / -lowest[2] > DOCK_SHAPE.point(0.5f, 0f)[1] / DOCK_SHAPE.radius)
        }
        // On the same surface as the cinema screen, not before or behind it.
        val whole = Projection.panel(BROWSER_WIDTH.toFloat() / BROWSER_HEIGHT, true)
        assertArrayEquals(THEATRE_SCREEN.point(0f, 0f), whole.point(0f, 0f), 0.001f)
    }

    @Test fun wholeSphere() {
        val mesh = vertices(Projection.sphereMesh(PanoArea.FULL))
        assertEquals(64 * 32 * 6, mesh.size)
        for ((x, y, z, u, v) in mesh) {
            assertEquals(10f, sqrt(x * x + y * y + z * z), 0.001f)
            if (u == 0.5f && v == 0.5f) assertArrayEquals(floatArrayOf(0f, 0f, -10f), floatArrayOf(x, y, z), 0.001f)
            if (u == 0.75f && v == 0.5f) assertArrayEquals(floatArrayOf(10f, 0f, 0f), floatArrayOf(x, y, z), 0.001f)
            if (v == 0f) assertEquals(10f, y, 0.001f)
        }
    }

    @Test fun halfSphereIsAhead() {
        for ((x, _, z, u, v) in vertices(Projection.sphereMesh(PanoArea.HALF))) {
            assertTrue(z < 0.001f)
            if (u == 0f && v == 0.5f) assertEquals(-10f, x, 0.001f)
        }
    }

    @Test fun partOfASphereKeepsItsPlace() {
        // A quarter around, from the horizon down by 45 degrees.
        for ((x, y, z, u, v) in vertices(Projection.sphereMesh(PanoArea(0.5f, 0.5f, 0.25f, 0.25f)))) {
            assertTrue(x > -0.001f && z < 0.001f && y < 0.001f && y > -10 * sin(PI.toFloat() / 4) - 0.001f)
            if (u == 0f && v == 0f) assertEquals(-10f, z, 0.001f)
        }
    }

    @Test fun eyesGetTheirOwnHalf() {
        val out = FloatArray(4)
        fun window(format: ViewFormat, eye: Int) = out.also { Projection.eyeWindow(format, eye, 1000, 500, it) }.toList()
        val side = ViewFormat(Around.FLAT, Stereo.SIDE)
        val stacked = ViewFormat(Around.FULL, Stereo.STACKED)
        for (eye in 0..1) assertEquals(listOf(1f, 1f, 0f, 0f), window(ViewFormat.FLAT, eye))
        assertEquals(listOf(0.4995f, 1f, 0f, 0f), window(side, 0))
        assertEquals(listOf(0.4995f, 1f, 0.5005f, 0f), window(side, 1))
        assertEquals(listOf(1f, 0.499f, 0f, 0f), window(stacked, 0))
        assertEquals(listOf(1f, 0.499f, 0f, 0.501f), window(stacked, 1))
        assertEquals(window(stacked, 1), window(stacked.copy(swapped = true), 0))
        for (eye in 0..1) for (n in Projection.run { window(side, eye); listOf(out[2], out[2] + out[0]) }) assertTrue(n in 0f..1f)
    }
}
