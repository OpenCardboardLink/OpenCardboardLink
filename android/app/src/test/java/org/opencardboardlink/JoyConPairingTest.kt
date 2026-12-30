package org.opencardboardlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class JoyConPairingTest {
    private val other = "[Adapter]\nName = Phone\n\n[00:11:22:33:44:55]\nName = Mouse\nHidAttrMask = 1\nHidSSRMaxLatency = 65535\n\n"
    private fun joyCon(latency: String) =
        "[00:11:22:33:44:66]\nName = Joy-Con (L)\nHidAttrMask = 33205\nHidAppId = 5\n${latency}LinkKey = 00ff\n"

    @Test fun changesOnlyTheJoyCon() {
        assertEquals(other + joyCon("HidSSRMaxLatency = 0\n"), JoyConPairing.fixed(other + joyCon("HidSSRMaxLatency = 65535\n")))
        val both = joyCon("HidSSRMaxLatency = 65535\n") + "\n" + other
        assertEquals(joyCon("HidSSRMaxLatency = 0\n") + "\n" + other, JoyConPairing.fixed(both))
    }

    @Test fun addsAMissingLine() {
        assertEquals(joyCon("").replace("33205\n", "33205\nHidSSRMaxLatency = 0\n"), JoyConPairing.fixed(joyCon("")))
    }

    @Test fun fixedStaysTheSame() {
        val done = other + joyCon("HidSSRMaxLatency = 0\n")
        assertEquals(done, JoyConPairing.fixed(done))
    }

    @Test fun neededUntilFixed() {
        assertTrue(JoyConPairing.needed(other + joyCon("HidSSRMaxLatency = 65535\n")))
        assertFalse(JoyConPairing.needed(other + joyCon("HidSSRMaxLatency = 0\n")))
        assertFalse(JoyConPairing.needed(other))
    }

    @Test fun automaticOnlyOnTheNote4() {
        for (model in listOf("SM-N910F", "SM-N910C", "SM-N9100", "SM-N916S", "sm-n910v")) assertTrue(JoyConPairing.automatic(23, model))
        assertFalse(JoyConPairing.automatic(23, "SM-N920F"))
        assertFalse(JoyConPairing.automatic(23, "SM-G900F"))
        assertFalse(JoyConPairing.automatic(25, "SM-N910F"))
    }

    @Test fun nothingToFix() {
        assertNull(JoyConPairing.fixed(""))
        assertNull(JoyConPairing.fixed(other))
        assertNull(JoyConPairing.fixed(joyCon("").replace("HidAttrMask = 33205\n", ""))) // never connected
    }
}
