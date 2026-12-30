package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.*

class TheatreTest {
    private val ahead = 0f to 0.2f

    private fun Theatre.run(seconds: Float, look: (Int) -> Pair<Float, Float> = { ahead }, busy: Boolean = false, message: Boolean = false) =
        repeat((seconds * 50).roundToInt()) { update(0.02f, look(it), busy, message, Theatre.inside(time)) }

    @Test fun barHidesOverAPictureOutsideOfTheTheatreToo() {
        val theatre = Theatre()
        repeat(100) { theatre.update(0.02f, ahead, false, false, true) }
        assertEquals(0f, theatre.time, 0f)
        assertEquals(0f, theatre.bar, 0f)
        theatre.showBar()
        repeat(50) { theatre.update(0.02f, ahead, false, false, true) }
        assertEquals(1f, theatre.bar, 0f)
        repeat(150) { theatre.update(0.02f, ahead, false, false, true) }
        assertEquals(0f, theatre.bar, 0f)
        repeat(50) { theatre.update(0.02f, ahead, false, false, false) }
        assertEquals(1f, theatre.bar, 0f)
    }

    @Test fun lightsGoDownAndComeBack() {
        val theatre = Theatre()
        assertFalse(theatre.active)
        theatre.enter()
        assertFalse(Theatre.inside(theatre.time))
        theatre.run(1f)
        assertTrue(Theatre.inside(theatre.time))
        assertEquals(1f, Theatre.shade(theatre.time), 0f)
        assertTrue(Theatre.lights(theatre.time) > 0.9f)
        theatre.run(4f)
        assertEquals(0f, Theatre.lights(theatre.time), 0f)
        theatre.leave()
        theatre.run(0.5f)
        assertTrue(Theatre.lights(theatre.time) > 0.1f)
        assertTrue(theatre.active)
        theatre.run(1.5f)
        assertFalse(theatre.active)
        assertEquals(1f, Theatre.shade(theatre.time), 0f)
    }

    @Test fun nothingJumpsWhileTheSceneChanges() {
        var last = 0f
        for (i in 1..400) {
            val now = i / 100f
            if (Theatre.inside(last) != Theatre.inside(now)) assertTrue(Theatre.shade(last) < 0.05f && Theatre.shade(now) < 0.05f)
            assertEquals(Theatre.shade(last), Theatre.shade(now), 0.05f)
            assertEquals(Theatre.lights(last), Theatre.lights(now), 0.05f)
            last = now
        }
    }

    @Test fun closingIsImmediate() {
        val theatre = Theatre()
        theatre.enter()
        theatre.run(8f)
        assertEquals(0f, theatre.bar, 0f)
        assertTrue(theatre.still)
        theatre.close()
        assertFalse(theatre.active)
        assertFalse(theatre.still)
        assertEquals(1f, theatre.bar, 0f)
    }

    @Test fun barShowsWhenLookedAtOrForAMessage() {
        val theatre = Theatre()
        theatre.enter()
        theatre.run(5f)
        assertEquals(0f, theatre.bar, 0f)
        theatre.run(0.5f, message = true)
        assertEquals(1f, theatre.bar, 0f)
        theatre.run(3f)
        assertEquals(0f, theatre.bar, 0f)
        theatre.run(0.5f, { 0f to -0.9f })
        assertEquals(1f, theatre.bar, 0f)
        theatre.run(3f, { 0f to -0.5f }) // looking at its upper edge does not lose it
        assertEquals(1f, theatre.bar, 0f)
        theatre.run(3f)
        assertEquals(0f, theatre.bar, 0f)
        // The lowest part of the picture is above the height that brings up the bar.
        val lowest = aim(THEATRE_SCREEN.point(0.5f, 1f)).second
        theatre.run(3f, { 0f to lowest })
        assertEquals(0f, theatre.bar, 0f)
        assertTrue(aim(DOCK_SHAPE.point(0.5f, 0f)).second < lowest)
    }

    @Test fun dotsGoWhenNothingMoves() {
        val theatre = Theatre()
        theatre.enter()
        theatre.run(3f)
        assertFalse(theatre.still)
        theatre.run(3f, { 0.01f * (it % 2) to 0.2f }) // a head is never quite still
        assertTrue(theatre.still)
        theatre.wake()
        assertFalse(theatre.still)
        theatre.run(6f, { it * 0.01f to 0.2f })
        assertFalse(theatre.still)
        theatre.run(6f, busy = true)
        assertFalse(theatre.still)
    }

    @Test fun screenIsLikeInACinema() {
        assertEquals(55f, Math.toDegrees(THEATRE_SCREEN.arc.toDouble()).toFloat(), 2f)
        assertEquals(1.6f, THEATRE_SCREEN.width / THEATRE_SCREEN.height, 1e-4f)
        for ((u, v) in listOf(0.5f to 0.5f, 0.02f to 0.03f, 0.98f to 0.9f)) for (turned in listOf(0f, 2.5f)) {
            val p = THEATRE_SCREEN.point(u, v, turned)
            val hit = THEATRE_SCREEN.hit(p[0], p[1], p[2], turned)
            assertNotNull(hit)
            assertEquals(u, hit!!.first, 1e-3f)
            assertEquals(v, hit.second, 1e-3f)
        }
    }

    // Nine numbers per triangle.
    private fun triangles(data: ByteBuffer): FloatArray {
        val count = data.remaining() / TheatreRoom.STRIDE
        assertEquals(0, count % 3)
        return FloatArray(count * 3) { data.getFloat(it / 3 * TheatreRoom.STRIDE + it % 3 * 4) }
    }

    /** How far along the ray from [eye] triangle [n] is, or infinity. */
    private fun distance(t: FloatArray, n: Int, eye: FloatArray, ray: FloatArray): Float {
        val o = n * 9
        val ax = t[o + 3] - t[o]; val ay = t[o + 4] - t[o + 1]; val az = t[o + 5] - t[o + 2]
        val bx = t[o + 6] - t[o]; val by = t[o + 7] - t[o + 1]; val bz = t[o + 8] - t[o + 2]
        val px = ray[1] * bz - ray[2] * by; val py = ray[2] * bx - ray[0] * bz; val pz = ray[0] * by - ray[1] * bx
        val det = ax * px + ay * py + az * pz
        if (abs(det) < 1e-9f) return Float.POSITIVE_INFINITY
        val sx = eye[0] - t[o]; val sy = eye[1] - t[o + 1]; val sz = eye[2] - t[o + 2]
        val u = (sx * px + sy * py + sz * pz) / det
        if (u < 0f || u > 1f) return Float.POSITIVE_INFINITY
        val qx = sy * az - sz * ay; val qy = sz * ax - sx * az; val qz = sx * ay - sy * ax
        val v = (ray[0] * qx + ray[1] * qy + ray[2] * qz) / det
        if (v < 0f || u + v > 1f) return Float.POSITIVE_INFINITY
        val away = (bx * qx + by * qy + bz * qz) / det
        return if (away > 1e-4f) away else Float.POSITIVE_INFINITY
    }

    @Test fun drawingOrderNeedsNoDepthBuffer() {
        val room = triangles(TheatreRoom.build())
        val count = room.size / 9
        val random = java.util.Random(1)
        val range = TheatreRoom.EYE_RANGE
        val eyes = listOf(floatArrayOf(0f, 0f, 0f), floatArrayOf(range, 0f, 0f), floatArrayOf(-range, 0f, 0f),
            floatArrayOf(0f, 0f, range), floatArrayOf(0f, 0f, -range), floatArrayOf(0f, range, 0f), floatArrayOf(0f, -range, 0f))
        repeat(4000) {
            val eye = eyes[it % eyes.size]
            // More of them downward, where the seats are.
            val ray = floatArrayOf(random.nextGaussian().toFloat(), random.nextGaussian().toFloat() - 0.6f, random.nextGaussian().toFloat())
            var nearest = Float.POSITIVE_INFINITY
            var drawn = Float.POSITIVE_INFINITY // what is left on the screen: the last one
            for (n in 0 until count) {
                val away = distance(room, n, eye, ray)
                if (away.isInfinite()) continue
                drawn = away
                if (away < nearest) nearest = away
            }
            assertTrue("a hole at ${ray.toList()}", nearest.isFinite())
            assertEquals("from ${eye.toList()} to ${ray.toList()}", nearest, drawn, 1e-3f)
        }
    }

    @Test fun nothingStandsBeforeTheScreen() {
        val room = triangles(TheatreRoom.build())
        val eye = FloatArray(3)
        for (i in 0..12) for (j in 0..12) {
            val ray = THEATRE_SCREEN.point(i / 12f, j / 12f)
            for (n in 0 until room.size / 9) assertTrue("$i $j", distance(room, n, eye, ray) > 1f)
        }
    }

    @Test fun roomIsCheapAndLit() {
        val data = TheatreRoom.build()
        val vertices = data.remaining() / TheatreRoom.STRIDE
        assertTrue("$vertices", vertices in 3000..16000)
        var lamps = 0L
        var screen = 0L
        for (i in 0 until vertices) for (part in 0..2) {
            lamps += data.get(i * TheatreRoom.STRIDE + 12 + part).toInt() and 0xff
            screen += data.get(i * TheatreRoom.STRIDE + 16 + part).toInt() and 0xff
        }
        assertTrue("darker with the lamps off", screen in 1 until lamps / 2)
    }
}
