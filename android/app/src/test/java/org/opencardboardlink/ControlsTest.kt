package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class ControlsTest {
    private fun block(n: Int, name: String, abs: String) =
        "add device $n: /dev/input/event$n\n  bus:      0005\n  vendor    057e\n  product   2006\n" +
            "  name:     \"$name\"\n  events:\n    ABS (0003): $abs\n"

    @Test fun recognizesSidewaysSticks() {
        assertEquals(1, Sticks.sideways("Joy-Con_(L):3:16:1"))
        assertEquals(-1, Sticks.sideways("Joy-Con_(R):3:3:-1"))
        assertEquals(-1, Sticks.sideways("x:-1"))
        assertEquals(1, Sticks.sideways("ax:1"))
        assertEquals(0, Sticks.sideways("Joy-Con_(L):3:17:1")) // vertical
        assertEquals(0, Sticks.sideways("Joy-Con_(L):1:304:1")) // a button
        assertEquals(0, Sticks.sideways("ds:LEFT"))
    }

    private fun axes(vararg ranges: Pair<String, IntRange>) =
        ranges.joinToString("\n") { (name, r) -> "$name : value 0, min ${r.first}, max ${r.last}, fuzz 0, flat 0, resolution 0" }

    private fun gamepad(vararg ranges: Pair<String, IntRange>, extra: String = "") =
        "add device 9: /dev/input/event9\n  vendor    045e\n  product   028e\n  name:     \"Some Pad\"\n  events:\n" +
            "    KEY (0001): BTN_GAMEPAD BTN_EAST $extra\n    ABS (0003): ${axes(*ranges)}\n"

    private val signed = -32767..32767
    private val byte = 0..255

    @Test fun findsNintendoPads() {
        val pads = Pad.parse(block(1, "Joy-Con (L)", axes("ABS_X" to signed, "ABS_Y" to signed)) +
            block(2, "Joy-Con (R)", axes("ABS_X" to 0..65535, "ABS_Y" to 0..65535, "ABS_RX" to 0..65535, "ABS_RY" to 0..65535)) +
            block(3, "Joy-Con (R)", axes("ABS_RX" to signed, "ABS_RY" to signed)) +
            block(4, "Joy-Con (R) (IMU)", axes("ABS_RX" to signed, "ABS_RY" to signed)))
        assertEquals(listOf(-1, -1, 3), pads.map { it.rightX })
        assertEquals("Joy-Con_(L)", pads[0].name)
        assertTrue(pads[1].ranges.isEmpty())
    }

    @Test fun tellsRightStickFromTriggers() {
        fun right(vararg ranges: Pair<String, IntRange>) = Pad.parse(gamepad(*ranges)).single().let { it.rightX to it.rightY }
        val left = arrayOf("ABS_X" to signed, "ABS_Y" to signed)
        assertEquals(3 to 4, right(*left, "ABS_Z" to byte, "ABS_RX" to signed, "ABS_RY" to signed, "ABS_RZ" to byte))
        assertEquals(-1 to -1, right(*left, "ABS_Z" to byte, "ABS_RZ" to byte))
        assertEquals(2 to 5, right("ABS_X" to byte, "ABS_Y" to byte, "ABS_Z" to byte, "ABS_RX" to byte, "ABS_RY" to byte, "ABS_RZ" to byte))
        assertEquals(-1 to -1, right("ABS_X" to byte, "ABS_Y" to byte))
    }

    @Test fun ignoresWhatIsNotAPad() {
        assertTrue(Pad.parse(block(1, "Touchscreen", axes("ABS_X" to byte))).isEmpty())
        assertTrue(Pad.parse(gamepad("ABS_X" to byte, extra = "BTN_TOUCH")).isEmpty())
        assertTrue(Pad.parse(gamepad("ABS_X" to byte).replace("045e", "054c").replace("028e", "0ce6")).isEmpty()) // DualSense
        assertTrue(Pad.parse(gamepad("ABS_Z" to byte)).isEmpty())
        assertTrue(Pad.parse(gamepad("ABS_X" to 0..0)).isEmpty())
        assertTrue(Pad.parse(gamepad("ABS_X" to byte).replace("max 255", "max 99999999999")).isEmpty())
    }

    @Test fun joyConKeepsItsTokens() {
        val reader = PadReader(Pad("", "Joy-Con_(R)", mapOf(3 to signed, 4 to signed), 3, 4))
        assertEquals("B Joy-Con_(R):1:304:1", reader.event(1, 304, 1))
        assertEquals("U Joy-Con_(R):1:304", reader.event(1, 304, 0))
        assertNull(reader.event(1, 304, 2))
        assertNull(reader.event(0, 0, 0))
        assertEquals("B Joy-Con_(R):3:16:-1", reader.event(3, 16, -1))
        assertEquals("U Joy-Con_(R):3:16", reader.event(3, 16, 0))
        assertEquals("P 0.5 0.0 Joy-Con_(R)", reader.event(3, 3, 16384))
        assertEquals("B Joy-Con_(R):3:3:1\nP 1.0 0.0 Joy-Con_(R)", reader.event(3, 3, 32767))
        assertNull(reader.event(3, 3, 32760))
        assertEquals("U Joy-Con_(R):3:3\nP 0.0 0.0 Joy-Con_(R)", reader.event(3, 3, 900))
        assertNull(reader.event(3, 3, -900)) // rests off center
        assertNull(reader.event(3, 0, 32767)) // not a stick of this one
    }

    @Test fun gamepadUsesAndroidTokens() {
        val reader = PadReader(Pad("", null, mapOf(0 to byte, 1 to byte, 2 to byte, 3 to byte, 5 to byte), 2, 5))
        assertEquals("B k:96", reader.event(1, 304, 1))
        assertEquals("U k:96", reader.event(1, 304, 0))
        assertNull(reader.event(1, 330, 1))
        assertEquals("B y:1", reader.event(3, 17, 1))
        assertEquals("U y", reader.event(3, 17, 0))
        assertEquals("B ax:-1", reader.event(3, 0, 0))
        assertEquals("U ax", reader.event(3, 0, 128))
        assertEquals("P 0.0 1.0", reader.event(3, 5, 255))
        assertEquals("P 0.0 0.0", reader.event(3, 5, 128))
        assertNull(reader.event(3, 3, 255)) // a trigger
        assertEquals(listOf(99, 102, 105, 109, 108, 110, 107, 188, 19),
            listOf(307, 310, 313, 314, 315, 316, 318, 288, 544).map { Pad.keyCode(it) })
    }

    @Test fun stickClicksRecenter() {
        assertTrue(Sticks.recenters("Joy-Con_(L):1:314:1"))
        assertTrue(Sticks.recenters("Joy-Con_(R):1:315:1"))
        for (other in listOf("Joy-Con_(R):1:316:1", "Joy-Con_(R):3:314:1", "k:106", "ds:R3")) assertFalse(Sticks.recenters(other))
    }

    @Test fun rightStickPointsUnlessBound() {
        assertFalse(Sticks.drivesPointer("Joy-Con_(R)", emptySet()))
        assertFalse(Sticks.drivesPointer("Joy-Con_(R)", setOf("Joy-Con_(R):3:4:-1")))
        assertTrue(Sticks.drivesPointer("Joy-Con_(R)", setOf("Joy-Con_(L):3:0:-1", "Joy-Con_(R):1:304:1", "Joy-Con_(R):3:16:1")))
    }

    private fun Steering.run(seconds: Float) { repeat(Math.round(seconds * 60)) { update(1 / 60f) } }

    @Test fun steersOnlyWhenOn() {
        val steering = Steering()
        assertEquals(Steered.NO, steering.press(Action.LEFT, "x:-1"))
        assertFalse(steering.update(0.02f))
        steering.pointer = true
        assertEquals(Steered.DIRECTION, steering.press(Action.LEFT, "x:-1"))
        assertEquals(Steered.NO, steering.press(Action.BACK, "k:97"))
        assertEquals(Steered.NO, steering.press(Action.HOME, "k:108"))
        steering.pointer = false
        steering.update(0.02f)
        assertEquals(0f, steering.x, 0f)
    }

    @Test fun aimedRayTouchesWithSelectOnly() {
        val steering = Steering()
        assertEquals(Steered.NO, steering.press(Action.SELECT, "a:1:304:1"))
        assertEquals(Steered.NO, steering.press(Action.LEFT, "a:3:16:-1", aiming = true))
        assertEquals(Steered.TOUCH, steering.press(Action.SELECT, "a:1:304:1", aiming = true))
        assertTrue(steering.release("a:1:304"))
        steering.grab()
        assertEquals(Steered.DROP, steering.press(Action.SELECT, "a:1:304:1", aiming = true))
    }

    @Test fun speedsUpAndStops() {
        val steering = Steering()
        steering.pointer = true
        steering.press(Action.UP, "y:-1")
        assertTrue(steering.update(0.02f))
        val slow = steering.y
        assertTrue(slow in -0.6f..-0.4f)
        steering.run(1.5f)
        assertEquals(-1f, steering.y, 1e-3f)
        steering.press(Action.RIGHT, "x:1")
        steering.run(1.5f)
        assertEquals(1f, Math.hypot(steering.x.toDouble(), steering.y.toDouble()).toFloat(), 1e-3f)
        steering.release("y")
        steering.update(0.02f)
        assertEquals(0f, steering.y, 0f)
        assertEquals(1f, steering.x, 1e-3f) // the other direction is still held
        steering.release("")
        assertTrue(steering.update(0.02f)) // tells that it is 0 now
        assertEquals(0f, steering.x, 0f)
        assertFalse(steering.update(0.02f))
    }

    @Test fun shortTapStillMoves() {
        val steering = Steering()
        steering.pointer = true
        steering.press(Action.DOWN, "y:1")
        steering.release("y")
        steering.update(0.1f)
        assertTrue(steering.y > 0f)
        steering.update(0.1f)
        assertEquals(0f, steering.y, 0f)
    }

    @Test fun lastDirectionCounts() {
        val steering = Steering()
        steering.pointer = true
        steering.press(Action.LEFT, "k:1")
        steering.run(1f)
        steering.press(Action.RIGHT, "k:19")
        steering.release("k:1") // the start of k:19, but another button
        steering.run(0.1f)
        assertTrue(steering.x > 0f)
    }

    @Test fun missingReleaseEnds() {
        val steering = Steering()
        steering.pointer = true
        steering.press(Action.LEFT, "x:-1")
        steering.run(11f)
        assertEquals(-1f, steering.x, 1e-3f)
        steering.run(2f)
        assertEquals(0f, steering.x, 0f)
    }

    @Test fun selectIsTheFinger() {
        val steering = Steering()
        steering.pointer = true
        assertEquals(Steered.TOUCH, steering.press(Action.SELECT, "Joy-Con_(R):1:304:1"))
        steering.press(Action.DOWN, "Joy-Con_(R):3:17:1")
        assertFalse(steering.release("Joy-Con_(R):3:17")) // dragging goes on
        assertTrue(steering.release("Joy-Con_(R):1:304"))
        assertFalse(steering.release("Joy-Con_(R):1:304"))
        steering.press(Action.SELECT, "ds:CROSS")
        assertTrue(steering.release("")) // disconnected
    }

    @Test fun movesAWindowUntilDropped() {
        for (end in listOf(Action.SELECT, Action.BACK)) {
            val steering = Steering()
            steering.grab()
            assertEquals(Steered.DIRECTION, steering.press(Action.LEFT, "x:-1"))
            steering.run(0.5f)
            assertEquals(Steered.NO, steering.press(Action.ROTATE, "k:100"))
            assertEquals(Steered.DROP, steering.press(end, "k:96"))
            assertFalse(steering.moving)
            steering.update(0.02f)
            assertEquals(0f, steering.x, 0f)
            assertFalse(steering.release("k:96"))
            assertEquals(Steered.NO, steering.press(end, "k:96"))
        }
    }

    private fun LayoutMaker.pressAll(vararg tokens: String) = tokens.map { token -> press(token).also { release(token) } }

    @Test fun aLayoutNeedsAButtonForEachAction() {
        val maker = LayoutMaker()
        assertEquals(List(7) { Made.NEXT } + Made.DONE,
            maker.pressAll("ay:-1", "ay:1", "ax:-1", "ax:1", "k:96", "k:97", "k:110", "k:100"))
        assertEquals(Action.values().toList(), maker.layout.values.toList())
        assertEquals(Action.SELECT, maker.layout["k:96"])
    }

    @Test fun aSidewaysSlipOfAStickTakesNoStep() {
        for ((up, right, axis) in listOf(Triple("ay:-1", "ax:1", "ay"), Triple("y:-1", "x:1", "y"), Triple("ds:UP", "ds:RIGHT", "ds:UP"),
            Triple("Joy-Con_(L):3:1:-1", "Joy-Con_(L):3:0:1", "Joy-Con_(L):3:1"), Triple("P:3:4:-1", "P:3:3:1", "P:3:4"),
            Triple("P:3:17:-1", "P:3:16:1", "P:3:17"))) {
            val maker = LayoutMaker()
            assertEquals(up, Made.NEXT, maker.press(up))
            assertEquals(up, Made.SAME, maker.press(right))
            assertEquals(Action.DOWN, maker.action)
            maker.release(axis)
            assertEquals(up, Made.NEXT, maker.press(right)) // a push of its own
            maker.release("") // the controller dropped out
            assertEquals(up, Made.USED, maker.press(up))
        }
    }

    @Test fun otherSticksAndButtonsCountWhileAStickIsHeld() {
        val maker = LayoutMaker()
        maker.press("P:3:1:-1")
        assertEquals(Made.NEXT, maker.press("P:3:3:1")) // the right stick
        assertEquals(Made.NEXT, maker.press("P:1:304:1"))
        assertEquals(Made.NEXT, maker.press("Q:3:0:1")) // another controller
    }

    @Test fun thePushThatStartedTheLayoutDoesNotCount() {
        val maker = LayoutMaker()
        assertTrue(maker.hold("ay:1"))
        assertEquals(Made.SAME, maker.press("ax:1"))
        assertEquals(Action.UP, maker.action)
        maker.release("ay")
        assertEquals(Made.NEXT, maker.press("ay:-1"))
    }

    @Test fun aUsedButtonKeepsItsActionAndSkipsOnlyWhatIsOptional() {
        val maker = LayoutMaker()
        maker.pressAll("x:1", "x:-1", "y:1", "y:-1")
        assertEquals(listOf(Made.USED, Made.USED, Made.USED), maker.pressAll("x:1", "x:1", "x:1")) // Select is needed
        assertEquals(Made.NEXT, maker.press("k:96"))
        assertEquals(Made.USED, maker.press("k:96")) // pressed twice by accident
        assertEquals(Action.BACK, maker.action)
        assertEquals(Made.NEXT, maker.press("k:96"))
        assertEquals(listOf(Made.USED, Made.NEXT, Made.USED, Made.DONE), maker.pressAll("k:96", "k:96", "k:96", "k:96"))
        assertEquals(setOf(Action.UP, Action.DOWN, Action.LEFT, Action.RIGHT, Action.SELECT), maker.layout.values.toSet())
        assertEquals(Action.SELECT, maker.layout["k:96"])
    }

    @Test fun unfinishedSavedLayoutsAreNotUsable() {
        assertTrue(LayoutMaker.usable(listOf("UP", "DOWN", "LEFT", "RIGHT", "SELECT")))
        assertFalse(LayoutMaker.usable(listOf("UP", "DOWN", "LEFT", "RIGHT", "BACK", "HOME", "ROTATE")))
        assertFalse(LayoutMaker.usable(emptyList<String>()))
    }
}
