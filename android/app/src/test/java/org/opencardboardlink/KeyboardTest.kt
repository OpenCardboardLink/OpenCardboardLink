package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class KeyboardTest {
    private val typed = StringBuilder()
    private var changes = 0
    private val keyboard = Keyboard({ typed.append(it) }, {}, {}, {}, { changes++ })
    private fun press(label: String) = keyboard.keys.first { it.label == label }.run()

    @Test fun everyPrintableAsciiCharacterCanBeTyped() {
        fun pressAll() = keyboard.keys.filter { it.label.length == 1 || it.label == "Space" }.forEach { it.run() }
        pressAll()
        press("Shift"); pressAll()
        press("#+="); pressAll()
        assertEquals((' '..'~').toSet(), typed.toSet())
    }

    @Test fun shiftStaysOnUntilPressedAgain() {
        press("Shift"); press("A"); press("B")
        press("Shift"); press("c")
        assertEquals("ABc", typed.toString())
        assertEquals(2, changes)
    }

    @Test fun keysKeepTheirPlacesAndDoNotOverlap() {
        fun check() {
            val keys = keyboard.keys
            for (a in keys) {
                assertTrue(a.x >= 0 && a.x + a.w <= PANEL_WIDTH && a.y >= 70 && a.y + a.h <= KEYBOARD_HEIGHT)
                assertTrue(keys.none { it !== a && it.covers(a) })
            }
        }
        check()
        val before = keyboard.keys
        press("#+=")
        check()
        assertEquals(before.map { it.x to it.y }, keyboard.keys.map { it.x to it.y })
    }

    @Test fun startsWhereTheBottomBarStartsAndThePointerReachesAllOfIt() {
        fun top(shape: Curved) = shape.centerY + shape.height / 2
        assertTrue(abs(top(KEYBOARD_SHAPE) - (-0.95f + 2.1f * 260 / PANEL_WIDTH / 2)) < 0.005f)
        val cursor = Cursor()
        cursor.set(0f, -9f)
        val (x, y, z) = cursor.direction()
        assertNull("the pointer can go below it", KEYBOARD_SHAPE.hit(x, y, z))
    }
}
