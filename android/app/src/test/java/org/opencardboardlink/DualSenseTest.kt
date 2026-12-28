package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class DualSenseTest {
    private fun block(n: Int, product: String, keys: String, abs: String) =
        "add device $n: /dev/input/event$n\n  bus:      0005\n  vendor    054c\n  product   $product\n" +
            "  name:     \"Wireless Controller\"\n  events:\n    KEY (0001): $keys\n    ABS (0003): $abs\n"

    @Test fun faceButtonsMatchForBothDrivers() {
        assertEquals(DualSense.Button.CROSS, DualSense.button(304, false))
        assertEquals(DualSense.Button.CROSS, DualSense.button(305, true))
        assertEquals(DualSense.Button.CIRCLE, DualSense.button(305, false))
        assertEquals(DualSense.Button.CIRCLE, DualSense.button(306, true))
    }

    @Test fun rightStickAxesDependOnDriver() {
        assertEquals(3 to 4, DualSense.rightStick(false))
        assertEquals(2 to 5, DualSense.rightStick(true))
    }

    @Test fun defaultActions() {
        assertEquals(Action.SELECT, DualSense.defaultAction("ds:CROSS"))
        assertEquals(Action.HOME, DualSense.defaultAction("ds:OPTIONS"))
        assertEquals(Action.ROTATE, DualSense.defaultAction("ds:TRIANGLE"))
        assertNull(DualSense.defaultAction("ds:SQUARE"))
        assertNull(DualSense.defaultAction("k:96"))
    }

    @Test fun stickHasHysteresis() {
        assertEquals(0, DualSense.stick(0, 0.5f))
        assertEquals(1, DualSense.stick(0, 0.7f))
        assertEquals(1, DualSense.stick(1, 0.4f))
        assertEquals(0, DualSense.stick(1, 0.2f))
        assertEquals(-1, DualSense.stick(1, -0.9f))
    }

    @Test fun findsOnlyTheGamepadDevice() {
        val output = block(3, "0ce6", "BTN_GAMEPAD BTN_EAST", "ABS_X ABS_HAT0X") +
            block(4, "0ce6", "BTN_LEFT BTN_TOUCH", "ABS_X ABS_Y") +
            block(5, "05c4", "BTN_GAMEPAD", "ABS_HAT0X") // DualShock 4
        val pads = DualSense.parseDevices(output)
        assertEquals(listOf("/dev/input/event3"), pads.map { it.path })
        assertFalse(pads[0].genericDriver)
        assertTrue(DualSense.parseDevices(block(6, "0df2", "BTN_A BTN_B BTN_C", "ABS_HAT0X"))[0].genericDriver)
    }

    @Test fun findsOnlyTheTouchpad() {
        val output = block(3, "0ce6", "BTN_GAMEPAD BTN_EAST", "ABS_X ABS_HAT0X") +
            block(4, "0ce6", "BTN_LEFT BTN_TOUCH", "ABS_X ABS_Y") +
            block(5, "0ce6", "", "ABS_X ABS_RX") // motion sensors
        assertEquals(listOf("/dev/input/event4"), DualSense.parseTouchpads(output))
    }

    @Test fun swipesAreRelativeToEachTouch() {
        val swipe = DualSense.Swipe()
        assertNull(swipe.event(1, 330, 1))
        assertNull(swipe.event(3, 0, 480))
        assertEquals(0.25f, swipe.event(3, 0, 960)!!, 1e-5f)
        assertNull(swipe.event(3, 1, 500)) // vertical
        swipe.event(1, 330, 0)
        swipe.event(1, 330, 1)
        assertNull(swipe.event(3, 0, 100)) // a new touch elsewhere does not jump
        assertEquals(-0.05f, swipe.event(3, 0, 4)!!, 1e-5f)
    }
}
