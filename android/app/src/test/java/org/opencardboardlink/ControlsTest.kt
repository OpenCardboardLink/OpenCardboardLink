package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class ControlsTest {
    private fun block(n: Int, name: String, abs: String) =
        "add device $n: /dev/input/event$n\n  bus:      0005\n  vendor    057e\n  product   2006\n" +
            "  name:     \"$name\"\n  events:\n    ABS (0003): $abs\n"

    @Test fun findsJoyConsAndTheirKindOfStick() {
        val stick = "ABS_X                 : value 0, min -32767, max 32767, fuzz 250, flat 500, resolution 0"
        val filler = "ABS_X                 : value 0, min 0, max 65535, fuzz 255, flat 4095, resolution 0"
        val pads = Sticks.parseDevices(block(1, "Joy-Con (L)", stick) + block(2, "Joy-Con (L) (IMU)", stick) +
            block(3, "Joy-Con (R)", filler) + block(4, "Touchscreen", stick))
        assertEquals(listOf("/dev/input/event1", "/dev/input/event3"), pads.map { it.path })
        assertTrue(pads[0].analog)
        assertFalse(pads[1].analog)
        assertEquals("Joy-Con (L)", pads[0].name)
    }

    @Test fun recognizesSidewaysSticks() {
        assertEquals(1, Sticks.sideways("Joy-Con_(L):3:16:1"))
        assertEquals(-1, Sticks.sideways("Joy-Con_(R):3:3:-1"))
        assertEquals(-1, Sticks.sideways("x:-1"))
        assertEquals(1, Sticks.sideways("ax:1"))
        assertEquals(0, Sticks.sideways("Joy-Con_(L):3:17:1")) // vertical
        assertEquals(0, Sticks.sideways("Joy-Con_(L):1:304:1")) // a button
        assertEquals(0, Sticks.sideways("ds:LEFT"))
    }
}
