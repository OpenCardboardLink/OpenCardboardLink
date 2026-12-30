package org.opencardboardlink

import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class TrackingTest {
    private val ms = 1_000_000L
    private val start = 5_000 * ms

    /** A rotation vector sample: [angle] radians around a unit axis. */
    private fun turned(angle: Double, x: Double, y: Double, z: Double) = floatArrayOf(
        (x * sin(angle / 2)).toFloat(), (y * sin(angle / 2)).toFloat(), (z * sin(angle / 2)).toFloat(), cos(angle / 2).toFloat())

    /** What Android's getRotationMatrixFromVector gives, copied from its source. */
    private fun androidMatrix(v: FloatArray): FloatArray {
        val (x, y, z, w) = v
        return floatArrayOf(
            1 - 2 * y * y - 2 * z * z, 2 * x * y - 2 * z * w, 2 * x * z + 2 * y * w,
            2 * x * y + 2 * z * w, 1 - 2 * x * x - 2 * z * z, 2 * y * z - 2 * x * w,
            2 * x * z - 2 * y * w, 2 * y * z + 2 * x * w, 1 - 2 * x * x - 2 * y * y)
    }

    /** Android's remapCoordinateSystem for landscape: (Y, -X), or (-Y, X) when flipped. */
    private fun remap(r: FloatArray, flipped: Boolean) = FloatArray(9) {
        val row = it / 3 * 3
        val sign = if (flipped) 1 else -1
        when (it % 3) { 0 -> sign * r[row + 1]; 1 -> -sign * r[row]; else -> r[row + 2] }
    }

    private fun expected(v: FloatArray, flipped: Boolean = false) = Pose.viewFromSensor(remap(androidMatrix(v), flipped))

    private fun Tracker.at(time: Long) = FloatArray(16).also { assertTrue(view(time, it)) }

    private fun tracker(source: TrackingSource = TrackingSource.GAME_ROTATION) = Tracker().also { it.start(source) }

    private val still = floatArrayOf(0f, 0f, 0f)
    private val tilted = turned(1.1, 0.6, 0.0, 0.8)

    @Test fun nothingBeforeTheFirstSample() {
        val out = FloatArray(16) { 7f }
        assertFalse(tracker().view(start, out))
        assertEquals(7f, out[0], 0f)
    }

    @Test fun agreesWithAndroidInBothLandscapes() {
        for (flipped in listOf(false, true)) {
            val t = tracker()
            t.turn = if (flipped) 3 else 1
            t.rotation(tilted, start, start)
            assertArrayEquals(expected(tilted, flipped), t.at(start), 1e-6f)
        }
    }

    @Test fun naturalOrientationsAreNotRemapped() {
        val t = tracker()
        t.rotation(tilted, start, start)
        t.turn = 0
        val upright = t.at(start)
        assertArrayEquals(Pose.viewFromSensor(androidMatrix(tilted)), upright, 1e-6f)
        t.turn = 2
        val upsideDown = t.at(start)
        for (i in 0..2) { // the screen's x and y axes both point the other way
            assertEquals(-upright[4 * i], upsideDown[4 * i], 1e-6f)
            assertEquals(-upright[4 * i + 1], upsideDown[4 * i + 1], 1e-6f)
            assertEquals(upright[4 * i + 2], upsideDown[4 * i + 2], 1e-6f)
        }
    }

    @Test fun predictsConstantRotationExactly() {
        val axis = doubleArrayOf(2.0 / 3, -1.0 / 3, 2.0 / 3)
        val speed = 3.0
        val spin = FloatArray(3) { (axis[it] * speed).toFloat() }
        for (turn in listOf(1, 3)) {
            val t = tracker()
            t.turn = turn
            for (i in 0..20) {
                val time = start + i * 5 * ms
                t.gyro(spin, time, time + ms)
                t.rotation(turned(speed * i * 0.005, axis[0], axis[1], axis[2]), time, time + ms)
            }
            // 30 ms after the last sample, which was at 100 ms
            assertArrayEquals(expected(turned(speed * 0.13, axis[0], axis[1], axis[2]), turn == 3), t.at(start + 130 * ms), 1e-5f)
        }
    }

    /** The spin is around the device's own axes, also when these are not the world's. */
    @Test fun turningTheHeadLeftIsPredictedToTheLeft() {
        // Landscape with the top at the left, looking level: the device's x axis points up.
        val level = floatArrayOf(0.5f, -0.5f, 0.5f, 0.5f)
        for (turn in listOf(1, 3)) {
            val t = tracker()
            t.turn = turn
            // The other landscape is half a turn around the device's z axis.
            val sample = if (turn == 1) level else floatArrayOf(-0.5f, -0.5f, 0.5f, -0.5f)
            t.gyro(floatArrayOf(if (turn == 1) 2f else -2f, 0f, 0f), start, start)
            t.rotation(sample, start, start)
            val now = t.at(start)
            assertEquals("level", 0f, Pose.forward(now)[1], 1e-5f)
            assertEquals("upright", 1f, now[5], 1e-5f)
            val later = t.at(start + 40 * ms)
            val moved = Math.toRadians((Pose.yawDegrees(later) - Pose.yawDegrees(now)).toDouble())
            assertEquals(-0.08, Math.IEEEremainder(moved, 2 * PI), 1e-4)
        }
    }

    @Test fun predictionIsBounded() {
        val t = tracker()
        t.gyro(floatArrayOf(0f, 0f, 4f), start, start)
        t.rotation(turned(0.0, 0.0, 0.0, 1.0), start, start)
        val furthest = expected(turned(4 * 0.05, 0.0, 0.0, 1.0))
        assertArrayEquals(furthest, t.at(start + 50 * ms), 1e-6f)
        assertArrayEquals(furthest, t.at(start + 5_000 * ms), 1e-6f)
        assertArrayEquals(expected(turned(0.0, 0.0, 0.0, 1.0)), t.at(start - 20 * ms), 1e-6f)
    }

    @Test fun aStillHeadDoesNotShake() {
        val t = tracker()
        t.rotation(tilted, start, start)
        for (i in 1..20) {
            t.gyro(floatArrayOf(0.01f * (-1f).pow(i), 0.02f, -0.01f), start + i, start + i)
            assertArrayEquals(expected(tilted), t.at(start + 30 * ms), 1e-6f)
        }
    }

    @Test fun predictionFadesInWithSpeed() {
        var last = 0.0
        for (speed in listOf(0.05f, 0.09f, 0.13f, 0.2f)) {
            val t = tracker()
            t.gyro(floatArrayOf(0f, 0f, speed), start, start)
            t.rotation(floatArrayOf(0f, 0f, 0f, 1f), start, start)
            val from = expected(floatArrayOf(0f, 0f, 0f, 1f))
            val to = t.at(start + 50 * ms)
            val moved = sqrt((0..15).sumOf { ((to[it] - from[it]).toDouble()).pow(2) })
            assertTrue(moved > last)
            last = moved
        }
    }

    @Test fun oldSpinIsNotUsed() {
        val t = tracker()
        t.gyro(floatArrayOf(0f, 3f, 0f), start, start)
        t.rotation(tilted, start + 60 * ms, start + 60 * ms)
        assertArrayEquals(expected(tilted), t.at(start + 90 * ms), 1e-6f)
    }

    @Test fun thePcGetsWhatWasMeasured() {
        val t = tracker()
        val q = DoubleArray(4)
        val rates = DoubleArray(3)
        assertEquals(0L, t.measured(q, rates))
        t.gyro(floatArrayOf(0f, 3f, 0f), start, start)
        t.rotation(tilted, start, start)
        assertEquals(start, t.measured(q, rates))
        for (i in 0..2) assertEquals(tilted[i].toDouble(), q[i + 1], 1e-6) // not predicted
        assertArrayEquals(doubleArrayOf(0.0, 3.0, 0.0), rates, 0.0)
        t.rotation(tilted, start + 60 * ms, start + 60 * ms)
        assertEquals(start + 60 * ms, t.measured(q, rates))
        assertArrayEquals(DoubleArray(3), rates, 0.0) // too old by now
    }

    @Test fun spinIsForgottenAtStart() {
        val t = tracker()
        t.gyro(floatArrayOf(0f, 3f, 0f), start, start)
        t.rotation(tilted, start, start)
        t.start(TrackingSource.GAME_ROTATION)
        assertEquals(0L, t.lastArrival)
        assertArrayEquals(expected(tilted), t.at(start + 30 * ms), 1e-6f)
    }

    @Test fun ignoresBrokenSamples() {
        val t = tracker()
        t.rotation(tilted, start, start)
        val before = t.at(start + 20 * ms)
        val later = start + 10 * ms
        t.rotation(floatArrayOf(Float.NaN, 0f, 0f, 1f), later, later)
        t.rotation(floatArrayOf(1f, 1f, 1f, 1f), later, later)
        t.rotation(floatArrayOf(0f, 0f), later, later)
        t.gyro(floatArrayOf(0f, Float.NaN, 0f), later, later)
        t.gyro(floatArrayOf(Float.POSITIVE_INFINITY, 0f, 0f), later, later)
        t.gyro(floatArrayOf(500f, 0f, 0f), later, later)
        t.rotation(turned(0.3, 1.0, 0.0, 0.0), start, later) // repeated timestamp
        t.rotation(turned(0.3, 1.0, 0.0, 0.0), start - 5 * ms, later) // out of order
        assertArrayEquals(before, t.at(start + 20 * ms), 0f)
        assertEquals(start, t.lastArrival)
    }

    @Test fun worksOutAMissingFourthValue() {
        for (w in listOf(floatArrayOf(), floatArrayOf(0f), floatArrayOf(Float.NaN))) {
            val t = tracker()
            t.rotation(tilted.copyOf(3) + w, start, start)
            assertArrayEquals(expected(tilted), t.at(start), 1e-5f)
        }
    }

    @Test fun otherSensorClockPredictsTheSame() {
        val speed = 2.0
        for (offset in listOf(-4_000 * ms, 0L, 3_600_000 * ms)) {
            val t = tracker()
            for (i in 0..20) {
                val time = start + i * 5 * ms
                t.gyro(floatArrayOf(0f, 0f, 2f), time + offset, time)
                t.rotation(turned(speed * i * 0.005, 0.0, 0.0, 1.0), time + offset, time)
            }
            assertArrayEquals(expected(turned(speed * 0.13, 0.0, 0.0, 1.0)), t.at(start + 130 * ms), 1e-5f)
        }
    }

    @Test fun clockKeepsRealDelaysAndSmoothsOthers() {
        val same = SampleClock()
        assertEquals(start, same.time(start, start + 8 * ms))
        assertEquals(start + 5 * ms, same.time(start + 5 * ms, start + 30 * ms))
        assertEquals(0.005, same.step, 1e-9)

        val other = SampleClock() // counts from 4 seconds later
        val ahead = 4_000 * ms
        assertEquals(start, other.time(start - ahead, start))
        assertEquals("arrived 20 ms late", start + 5 * ms, other.time(start - ahead + 5 * ms, start + 25 * ms))
    }

    @Test fun clockSurvivesJumps() {
        val clock = SampleClock()
        clock.time(start, start)
        assertEquals(SampleClock.DROP, clock.time(start, start + ms))
        assertEquals(SampleClock.DROP, clock.time(start - 500 * ms, start + ms))
        assertEquals("set back", start + 5 * ms, clock.time(1_000 * ms, start + 5 * ms))
        assertEquals(0.0, clock.step, 0.0)
        assertEquals("set ahead", start + 10 * ms, clock.time(90_000 * ms, start + 10 * ms))
        assertEquals("a gap", start + 2_010 * ms, clock.time(92_000 * ms, start + 2_010 * ms))
        assertEquals(2.0, clock.step, 1e-9)
    }

    @Test fun clockFollowsDrift() {
        val clock = SampleClock()
        var error = 0L
        for (i in 1..4_000) { // 20 s in which the sensor's clock loses 1 ms each second
            val now = start + i * 5 * ms
            error = max(error, abs(clock.time(1_000 * ms + i * 4_995_000L, now) - now))
        }
        assertTrue("$error", error < 5 * ms)
    }

    @Test fun timestampsThatStandStillAreReplacedByArrival() {
        for (stuck in listOf(0L, 777L)) {
            val t = tracker()
            for (i in 0..15) t.rotation(turned(i * 0.01, 0.0, 0.0, 1.0), stuck, start + i * 5 * ms)
            assertArrayEquals(expected(turned(0.15, 0.0, 0.0, 1.0)), t.at(start + 75 * ms), 1e-6f)
            assertEquals(start + 75 * ms, t.lastArrival)
        }
    }

    // --- Our own fusion ---

    /** What a sensor measures of a world vector when the phone is held as [v] says. */
    private fun measured(v: FloatArray, x: Float, y: Float, z: Float): FloatArray {
        val r = androidMatrix(v)
        return FloatArray(3) { r[it] * x + r[3 + it] * y + r[6 + it] * z }
    }

    private fun upInView(view: FloatArray) = floatArrayOf(view[4], view[5], view[6])

    @Test fun gravityLevelsAndTheGyroscopeTurns() {
        val t = tracker(TrackingSource.GYRO_GRAVITY)
        t.gyro(still, start, start)
        assertFalse("not level yet", t.view(start, FloatArray(16)))
        t.gravity(measured(tilted, 0f, 0f, 9.81f), start, start)
        t.gyro(still, start + ms, start + ms)
        val from = t.at(start + ms)
        assertArrayEquals(upInView(expected(tilted)), upInView(from), 1e-5f)
        // One radian to the left around the world's up, seen in the phone's axes
        val spin = measured(tilted, 0f, 0f, 2f)
        for (i in 1..100) {
            val time = start + ms + i * 5 * ms
            t.gyro(spin, time, time)
            t.gravity(measured(tilted, 0f, 0f, 9.81f), time, time)
        }
        val to = t.at(start + 501 * ms)
        assertArrayEquals(upInView(from), upInView(to), 1e-4f)
        val moved = Math.toRadians((Pose.yawDegrees(to) - Pose.yawDegrees(from)).toDouble())
        assertEquals(-1.0, Math.IEEEremainder(moved, 2 * PI), 1e-3)
    }

    @Test fun gravityCorrectsSlowlyAndIgnoresShaking() {
        val t = tracker(TrackingSource.GYRO_GRAVITY)
        t.gravity(floatArrayOf(0f, 0f, 9.81f), start, start)
        t.gyro(still, start, start)
        val from = t.at(start)
        t.gravity(floatArrayOf(15f, 0f, 9.81f), start + 5 * ms, start + 5 * ms)
        assertArrayEquals(from, t.at(start), 0f)
        for (i in 2..1_000) t.gravity(measured(tilted, 0f, 0f, 9.81f), start + i * 5 * ms, start + i * 5 * ms)
        assertArrayEquals(upInView(expected(tilted)), upInView(t.at(start)), 0.02f)
    }

    @Test fun upsideDownIsLevelled() {
        val t = tracker(TrackingSource.GYRO_GRAVITY)
        t.gravity(floatArrayOf(0f, 0f, -9.81f), start, start)
        t.gyro(still, start, start)
        assertArrayEquals(floatArrayOf(0f, 0f, -1f), upInView(t.at(start)), 1e-5f)
    }

    @Test fun aGapIsNotFilledWithSpin() {
        val t = tracker(TrackingSource.GYRO_GRAVITY)
        t.gravity(floatArrayOf(0f, 0f, 9.81f), start, start)
        t.gyro(floatArrayOf(0f, 0f, 5f), start, start)
        val from = t.at(start)
        t.gyro(floatArrayOf(0f, 0f, 5f), start + 800 * ms, start + 800 * ms)
        assertArrayEquals(from, t.at(start + 800 * ms), 1e-6f)
    }

    @Test fun gravityAndMagnetGiveTheWholeRotation() {
        val t = tracker(TrackingSource.GRAVITY_MAGNET)
        val field = measured(tilted, 0f, 20f, -40f) // north and down
        t.magnet(field, start, start)
        t.gravity(measured(tilted, 0f, 0f, 9.81f), start, start)
        assertFalse("north is unknown", t.view(start, FloatArray(16)))
        t.magnet(field, start + ms, start + ms)
        assertArrayEquals(expected(tilted), t.at(start + ms), 1e-5f)
        assertEquals(start, t.lastArrival)

        val other = turned(0.7, 0.0, 0.6, 0.8)
        for (i in 1..600) {
            val time = start + i * 10 * ms
            t.gravity(measured(other, 0f, 0f, 9.81f), time, time)
            t.magnet(measured(other, 0f, 20f, -40f), time, time)
        }
        assertArrayEquals(expected(other), t.at(start + 6_000 * ms), 1e-4f)
    }

    @Test fun samplesOfOtherSourcesAreIgnored() {
        val t = tracker(TrackingSource.GYRO_GRAVITY)
        t.rotation(tilted, start, start)
        t.magnet(floatArrayOf(0f, 20f, -40f), start, start)
        assertFalse(t.view(start, FloatArray(16)))
        assertEquals(0L, t.lastArrival)
    }

    // --- Choice, delay and quality ---

    @Test fun picksTheBestSensors() {
        fun pick(names: String) =
            TrackingSource.choose('G' in names, 'R' in names, 'g' in names, 'a' in names, 'm' in names)
        assertEquals(TrackingSource.GAME_ROTATION, pick("GRgam"))
        assertEquals(TrackingSource.ROTATION, pick("Rgam"))
        assertEquals(TrackingSource.GYRO_GRAVITY, pick("gam"))
        assertEquals(TrackingSource.GRAVITY_MAGNET, pick("am"))
        for (names in listOf("", "g", "a", "m", "gm")) assertEquals(TrackingSource.NONE, pick(names))
    }

    @Test fun leadIsTwoFrames() {
        assertEquals(33_333_333L, Tracker.displayLead(60f))
        assertEquals(16_666_666L, Tracker.displayLead(120f))
        assertEquals(40_000_000L, Tracker.displayLead(30f))
        for (odd in listOf(0f, -1f, Float.NaN)) assertEquals(33_333_333L, Tracker.displayLead(odd))
    }

    private val s = 1_000 * ms

    @Test fun noSensorIsReportedOnce() {
        val h = TrackingHealth()
        h.start(TrackingSource.NONE, start)
        assertTrue(h.update(start, 0))
        assertEquals(TrackingState.NONE, h.state)
        assertFalse(h.update(start + s, 0))
    }

    @Test fun lostAndBack() {
        val h = TrackingHealth()
        h.start(TrackingSource.GAME_ROTATION, start)
        assertFalse(h.update(start + s, 0)) // still starting
        assertFalse(h.update(start + s, start + s))
        assertFalse(h.update(start + s + 500 * ms, start + s))
        assertTrue(h.update(start + s + 501 * ms, start + s))
        assertEquals(TrackingState.LOST, h.state)
        // Back only after two seconds without another loss
        assertFalse(h.update(start + 3 * s, start + 3 * s))
        assertFalse(h.update(start + 4 * s, start + 3 * s))
        assertFalse(h.update(start + 5 * s, start + 5 * s))
        assertFalse(h.update(start + 6 * s, start + 6 * s))
        assertTrue(h.update(start + 7 * s, start + 7 * s))
        assertEquals(TrackingState.GOOD, h.state)
    }

    @Test fun lostWhenNothingEverArrives() {
        val h = TrackingHealth()
        h.start(TrackingSource.ROTATION, start)
        assertFalse(h.update(start + 2 * s, 0))
        assertTrue(h.update(start + 2 * s + ms, 0))
        assertEquals(TrackingState.LOST, h.state)
    }

    @Test fun samplesMissedOutOfSightDoNotCount() {
        val h = TrackingHealth()
        h.start(TrackingSource.GAME_ROTATION, start)
        assertFalse(h.update(start + s, start + s))
        h.hold(start + 60 * s)
        assertFalse(h.update(start + 60 * s + 400 * ms, start + s))
        assertTrue(h.update(start + 60 * s + 501 * ms, start + s))
    }

    @Test fun poorOnlyWhenItLasts() {
        val h = TrackingHealth()
        fun at(seconds: Int) = h.update(start + seconds * s, start + seconds * s)
        h.start(TrackingSource.ROTATION, start)
        h.accuracy(3)
        assertFalse(at(1))
        h.accuracy(0)
        assertFalse(at(2))
        h.accuracy(2)
        assertFalse(at(4))
        h.accuracy(0)
        assertFalse(at(5))
        assertFalse(at(7))
        assertTrue(at(8))
        assertEquals(TrackingState.POOR, h.state)
        h.accuracy(1)
        assertFalse(at(9))
        assertTrue(at(11))
        assertEquals(TrackingState.GOOD, h.state)
    }

    @Test fun aPhoneThatNeverRatesItsSensorIsNotPoor() {
        val h = TrackingHealth()
        h.start(TrackingSource.GAME_ROTATION, start)
        h.accuracy(0)
        for (i in 1..20) assertFalse(h.update(start + i * s, start + i * s))
    }

    @Test fun withoutAGyroscopeItIsAlwaysPoor() {
        val h = TrackingHealth()
        h.start(TrackingSource.GRAVITY_MAGNET, start)
        for (i in 1..3) assertFalse(h.update(start + i * s, start + i * s))
        assertTrue(h.update(start + 4 * s, start + 4 * s))
        assertTrue(h.message().startsWith("No gyroscope"))
    }

    @Test fun silentSensorsAreStartedAgainEverMoreRarely() {
        val restart = SensorRestart()
        val second = 1000 * ms
        fun starts(from: Int, to: Int, state: TrackingState, arrival: (Long) -> Long = { 0 }) =
            (from until to).filter { restart.due(it * second, state, arrival(it * second)) }
        assertEquals(emptyList<Int>(), starts(1, 100, TrackingState.GOOD))
        assertEquals(emptyList<Int>(), starts(100, 200, TrackingState.NONE))
        assertEquals(listOf(202, 206, 214, 230, 262, 322, 382), starts(200, 400, TrackingState.LOST))
        assertEquals("samples come again", emptyList<Int>(), starts(400, 500, TrackingState.LOST) { it - 5 * ms })
        starts(500, 501, TrackingState.GOOD)
        assertEquals("from the beginning", listOf(503, 507), starts(501, 510, TrackingState.LOST) { 400 * second })
    }
}
