package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test
import java.util.Random
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

class PcInputTest {
    private val h = sqrt(0.5)
    private val still = DoubleArray(3)

    /** [v] in device axes, in the world. */
    private fun turn(q: FloatArray, x: Float, y: Float, z: Float): FloatArray {
        val (a, b, c, w) = q
        val ux = b * z - c * y + w * x
        val uy = c * x - a * z + w * y
        val uz = a * y - b * x + w * z
        return floatArrayOf(x + 2 * (b * uz - c * uy), y + 2 * (c * ux - a * uz), z + 2 * (a * uy - b * ux))
    }

    private fun assertSameTurn(expected: FloatArray, actual: FloatArray) {
        val sign = if (expected.indices.sumOf { (expected[it] * actual[it]).toDouble() } < 0) -1 else 1
        assertArrayEquals(expected, FloatArray(4) { actual[it] * sign }, 1e-5f)
    }

    /** Android's w x y z for a phone held upright (top up), screen to the south, turned [yaw] to the left. */
    private fun upright(yaw: Double): DoubleArray {
        val c = cos(yaw / 2) * h
        val s = sin(yaw / 2) * h
        return doubleArrayOf(c, c, s, s) // around z after 90 degrees around x
    }

    @Test fun uprightPhoneLooksAhead() {
        val head = PcHead()
        head.set(upright(0.0), still, 0, 0f)
        assertSameTurn(floatArrayOf(0f, 0f, 0f, 1f), head.rotation)
    }

    @Test fun turningLeftIsPositiveAroundUp() {
        val head = PcHead()
        // As in the protocol's example: 60 degrees left, turning on at 0.5 rad/s. The phone's y is up here.
        head.set(upright(PI / 3), doubleArrayOf(0.0, 0.5, 0.0), 0, 0f)
        assertSameTurn(floatArrayOf(0f, 0.5f, 0f, 0.8660254f), head.rotation)
        assertArrayEquals(floatArrayOf(0f, 0.5f, 0f), head.spin, 1e-6f)
        assertTrue(turn(head.rotation, 0f, 0f, -1f)[0] < -0.8f) // it looks to -x
        head.set(upright(PI / 3), still, 0, -60f) // recentered there: 60 degrees left is ahead
        assertSameTurn(floatArrayOf(0f, 0f, 0f, 1f), head.rotation)
    }

    @Test fun lyingPhoneLooksDown() {
        val head = PcHead()
        head.set(doubleArrayOf(1.0, 0.0, 0.0, 0.0), doubleArrayOf(0.0, 0.0, 1.0), 0, 0f)
        assertArrayEquals(floatArrayOf(0f, -1f, 0f), turn(head.rotation, 0f, 0f, -1f), 1e-6f)
        assertArrayEquals(floatArrayOf(0f, 1f, 0f), head.spin, 1e-6f)
    }

    @Test fun sidewaysPhoneSeesTheScreensAxes() {
        val head = PcHead()
        // Turned a quarter to the left, as for landscape: the phone's x is up, and its y points to the left.
        val q = doubleArrayOf(0.5, 0.5, -0.5, 0.5) // upright(0), then 90 degrees around its own z
        val x = doubleArrayOf(h * h, h * h, -h * h, h * h)
        assertArrayEquals(q, x, 1e-9)
        head.set(q, doubleArrayOf(1.0, 0.0, 0.0), 1, 0f)
        assertSameTurn(floatArrayOf(0f, 0f, 0f, 1f), head.rotation)
        assertArrayEquals(floatArrayOf(0f, 1f, 0f), head.spin, 1e-6f) // around up
    }

    /** The PC must draw for the same view as this phone's own scene. */
    @Test fun agreesWithTheViewThatThePhoneDraws() {
        val random = Random(3)
        val head = PcHead()
        repeat(200) {
            val q = DoubleArray(4) { random.nextGaussian() }
            val size = sqrt(q.sumOf { it * it })
            for (i in 0..3) q[i] /= size
            for (turn in 0..3) {
                val tracker = Tracker()
                tracker.turn = turn
                tracker.start(TrackingSource.ROTATION)
                tracker.rotation(floatArrayOf(q[1].toFloat(), q[2].toFloat(), q[3].toFloat(), q[0].toFloat()), 1_000_000, 1_000_000)
                val view = FloatArray(16)
                assertTrue(tracker.view(0, view))
                val yaw = Pose.yawDegrees(view)
                for (offset in floatArrayOf(0f, yaw)) {
                    head.set(q, still, turn, offset)
                    // Rows of the view matrix are the eye's axes in the world, before recentering. Recentering turns those left by the offset.
                    val a = Math.toRadians(offset.toDouble())
                    for (axis in 0..2) {
                        val x = view[axis].toDouble()
                        val z = view[8 + axis].toDouble()
                        val expected = floatArrayOf((x * cos(a) + z * sin(a)).toFloat(), view[4 + axis], (z * cos(a) - x * sin(a)).toFloat())
                        val got = turn(head.rotation, if (axis == 0) 1f else 0f, if (axis == 1) 1f else 0f, if (axis == 2) 1f else 0f)
                        assertArrayEquals(expected, got, 2e-4f)
                    }
                }
            }
        }
    }

    /** What the angular velocity says must be where the rotation goes. */
    @Test fun spinPointsWhereTheRotationGoes() {
        val head = PcHead()
        val q = doubleArrayOf(0.5, 0.1, -0.7, 0.5)
        val norm = sqrt(q.sumOf { it * it })
        for (i in 0..3) q[i] /= norm
        val rates = doubleArrayOf(0.3, -0.8, 0.5)
        val dt = 1e-3
        val (w, x, y, z) = q
        val (a, b, c) = rates.map { it * dt / 2 }
        val later = doubleArrayOf(w - x * a - y * b - z * c, x + w * a + y * c - z * b, y + w * b + z * a - x * c, z + w * c + x * b - y * a)
        for (turn in 0..3) {
            head.set(q, rates, turn, 33f)
            val before = turn(head.rotation, 0f, 0f, -1f)
            val spin = head.spin.copyOf()
            head.set(later, rates, turn, 33f)
            val after = turn(head.rotation, 0f, 0f, -1f)
            val expected = floatArrayOf(spin[1] * before[2] - spin[2] * before[1], spin[2] * before[0] - spin[0] * before[2],
                spin[0] * before[1] - spin[1] * before[0])
            assertArrayEquals(expected, FloatArray(3) { ((after[it] - before[it]) / dt).toFloat() }, 3e-3f)
        }
    }

    // Controllers

    private var time = 1_000_000_000L
    private val left = HandPose(true)
    private val right = HandPose(false)
    private val hands = PcHands({ time }) { (if (it.left) left else right).set(it) }

    @Test fun dualSenseIsBothHands() {
        assertTrue(hands.line("B ds:CROSS"))
        assertTrue(left.connected && right.connected)
        assertEquals(HandPose.A, right.buttons)
        hands.line("U ds:CROSS")
        hands.line("R 1"); hands.line("G 1"); hands.line("B ds:L1"); hands.line("B ds:TRIANGLE")
        assertEquals(HandPose.TRIGGER, right.buttons)
        assertEquals(1f, right.trigger)
        assertEquals(HandPose.TRIGGER or HandPose.GRIP or HandPose.B, left.buttons)
        assertEquals(1f, left.grip)
        hands.line("B ds:UP")
        assertEquals(1f, left.y)
        hands.line("B ds:LEFT")
        assertEquals(-0.7071f, left.x)
        hands.line("P 0.5 1.0") // right and down
        assertEquals(0.5f, right.x)
        assertEquals(-1f, right.y)
        hands.line("R 0"); hands.line("G 0"); hands.line("P 0 0"); hands.line("U")
        assertEquals(0, left.buttons or right.buttons)
        assertEquals(0f, left.x + left.y + right.x + right.y + left.trigger + right.trigger)
        assertTrue(left.connected)
        assertFalse(hands.line("N 1"))
    }

    @Test fun gamepadFromAndroid() {
        hands.press("k:97")
        hands.press("k:108")
        assertEquals(HandPose.B, right.buttons)
        assertEquals(HandPose.MENU, left.buttons)
        hands.press("ay:-1")
        assertEquals(1f, left.y)
        hands.stick(true, 0.1f, -0.3f)
        assertEquals(0.3f, left.y)
        hands.release("ay")
        hands.stick(true, 0f, 0f)
        assertEquals(0f, left.y)
        hands.trigger(false, 0.4f)
        assertEquals(0.4f, right.trigger)
        assertEquals(HandPose.B, right.buttons)
        hands.trigger(false, 0.8f)
        assertEquals(HandPose.B or HandPose.TRIGGER, right.buttons)
    }

    @Test fun joyConsAreOneHandEach() {
        hands.line("B Joy-Con_(L):1:319:1")
        assertTrue(left.connected)
        assertFalse(right.connected)
        assertEquals(HandPose.TRIGGER, left.buttons)
        hands.line("B Joy-Con_(R):1:304:1")
        assertEquals(HandPose.A, right.buttons)
        hands.line("U Joy-Con_(R):1:304")
        assertEquals(0, right.buttons)
        hands.line("B Nintendo_Switch_Left_Joy-Con:1:544:1") // the same hand from another driver
        assertEquals(HandPose.B, left.buttons)
        hands.line("B Nintendo_Switch_Left_Joy-Con:3:1:-1")
        assertEquals(1f, left.y)
    }

    /** From raw reports, so that turning the stick for holding a Joy-Con sideways and turning it back are tested together. */
    @Test fun joyConSticksAreUpright() {
        for ((kind, name) in listOf(JoyCon.LEFT to "Joy-Con_(L)", JoyCon.RIGHT to "Joy-Con_(R)")) {
            val pose = if (kind == JoyCon.LEFT) left else right
            fun push(x: Int, y: Int): Pair<Float, Float> {
                hands.clear()
                val buttons = JoyConButtons(kind, Pad("", name, emptyMap(), -1, -1))
                fun report(x: Int, y: Int) = ByteArray(12).also {
                    val at = if (kind == JoyCon.LEFT) 6 else 9
                    it[at] = x.toByte(); it[at + 1] = (x shr 8 or (y and 0xf shl 4)).toByte(); it[at + 2] = (y shr 4).toByte()
                }
                buttons.read(report(2000, 2000)) { hands.line(it) }
                buttons.read(report(x, y)) { hands.line(it) }
                return pose.x to pose.y
            }
            assertEquals(0f to 1f, push(2000, 3500))
            assertEquals(0f to -1f, push(2000, 500))
            assertEquals(1f to 0f, push(3500, 2000))
            assertEquals(-1f to 0f, push(500, 2000))
        }
    }

    @Test fun handsPointWhereTheHeadLooksWithoutARay() {
        val q = floatArrayOf(0f, 0.5f, 0f, 0.8660254f)
        hands.head(5, q, floatArrayOf(0f, 1f, 0f))
        assertFalse(left.connected) // no controller yet
        hands.press("ds:CROSS")
        assertArrayEquals(q, right.rotation, 0f)
        hands.head(7, floatArrayOf(0f, 0f, 0f, 1f), floatArrayOf(0f, 1f, 0f))
        assertEquals(1f, left.rotation[3])
        assertEquals(1f, right.spin[1])
        assertEquals(7L, right.time)
    }

    @Test fun raysPointTheirHand() {
        hands.head(1, floatArrayOf(0f, 0.5f, 0f, 0.8660254f), FloatArray(3)) // 60 degrees left
        hands.line("Z Joy-Con_(R) 1.0 0.0")
        assertTrue(right.connected)
        assertArrayEquals(turn(floatArrayOf(0f, 0.5f, 0f, 0.8660254f), 0f, 0f, -1f), turn(right.rotation, 0f, 0f, -1f), 1e-5f)
        hands.recenter()
        assertArrayEquals(floatArrayOf(0f, 0f, -1f), turn(right.rotation, 0f, 0f, -1f), 1e-5f)
        hands.line("Z Joy-Con_(R) 1.5 0.3")
        val to = turn(right.rotation, 0f, 0f, -1f)
        assertArrayEquals(floatArrayOf((sin(0.5) * cos(0.3)).toFloat(), sin(0.3).toFloat(), -(cos(0.5) * cos(0.3)).toFloat()), to, 1e-5f)
        assertEquals(0f, turn(right.rotation, 1f, 0f, 0f)[1], 1e-5f) // level
        hands.line("Z Joy-Con_(R) 1.0 0.3 0.5") // tilted to the right, and still pointing the same way up
        assertEquals(sin(0.3).toFloat(), turn(right.rotation, 0f, 0f, -1f)[1], 1e-5f)
        assertEquals((-sin(0.5) * cos(0.3)).toFloat(), turn(right.rotation, 1f, 0f, 0f)[1], 1e-5f)
        val before = right.rotation.copyOf()
        hands.head(2, floatArrayOf(0f, 0f, 0f, 1f), FloatArray(3))
        assertArrayEquals(before, right.rotation, 0f)
        hands.line("Z Joy-Con_(R) NaN 0")
        hands.line("Z Joy-Con_(R)")
        assertArrayEquals(floatArrayOf(0f, 0f, 0f, 1f), right.rotation, 0f)
    }

    @Test fun aRestingStickLeavesTheDirectionsAlone() {
        hands.press("ax:-1")
        hands.stick(true, 0.004f, -0.004f)
        assertEquals(-1f, left.x)
        hands.stick(true, 0.6f, 0f)
        assertEquals(0.6f, left.x)
    }

    @Test fun aHeldSelectButtonLeavesToo() {
        hands.press("ds:CREATE")
        assertFalse(hands.leaves())
        time += 2_000_000_000
        assertTrue(hands.leaves())
    }

    @Test fun leavesWithHomeOrAHeldMenuButton() {
        assertFalse(hands.leaves())
        hands.press("ds:PS")
        assertTrue(hands.leaves())
        assertFalse(hands.leaves())
        hands.press("ds:OPTIONS")
        time += 1_000_000_000
        assertFalse(hands.leaves())
        time += 1_000_000_000
        assertTrue(hands.leaves())
        time += 5_000_000_000
        assertFalse(hands.leaves())
        hands.release("ds:OPTIONS")
        hands.press("Joy-Con_(R):1:316:1")
        assertTrue(hands.leaves())
    }

    @Test fun clearingDisconnectsOnce() {
        hands.press("ds:CROSS")
        hands.clear()
        assertFalse(left.connected || right.connected)
        assertEquals(0, right.buttons)
        for (line in listOf("B", "B ", "P", "P x", "P 1", "Z ", "Z a b", "B :::", "B a:1:x:1", "B a:3:0:9", "U :")) hands.line(line)
        hands.press("x".repeat(1000))
    }
}
