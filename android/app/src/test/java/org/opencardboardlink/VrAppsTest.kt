package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class VrAppsTest {
    @Test fun recognizesVrManifests() {
        assertTrue(VrApps.declared(listOf("android.hardware.vr.high_performance"), emptyList()))
        assertTrue(VrApps.declared(emptyList(), listOf("com.samsung.android.vr.application.mode")))
        assertFalse(VrApps.declared(listOf("android.hardware.sensor.gyroscope"), listOf("com.google.android.gms.version")))
    }

    @Test fun psHomeAndTheBoundButtonLeave() {
        val bound = setOf("Joy-Con_(L):1:309:1")
        assertTrue(VrApps.leaves("B ds:PS", emptySet()))
        assertTrue(VrApps.leaves("B Joy-Con_(R):1:316:1", emptySet()))
        assertTrue(VrApps.leaves("B Joy-Con_(L):1:309:1", bound))
        assertTrue(VrApps.leaves("B k:110", emptySet()))
    }

    @Test fun otherInputStaysInTheApp() {
        for (line in listOf("B ds:OPTIONS", "B ds:CROSS", "B Joy-Con_(L):1:309:1", "B k:108", "U k:110", "U", "R 1", "P 0.5 0.0", "ds:PS"))
            assertFalse(line, VrApps.leaves(line, emptySet()))
    }

    private fun watch() = VrApps.Watch("vr", setOf("launcher"))

    @Test fun returnsWhenTheAppIsGoneTwiceInARow() {
        for (after in listOf("launcher", "vr")) {
            val watch = watch()
            assertFalse(watch.ended("game", 500))
            assertFalse(watch.ended(after, 1000))
            assertTrue(watch.ended(after, 1500))
        }
    }

    @Test fun aShortGapOrAnotherAppDoesNotReturn() {
        val watch = watch()
        assertFalse(watch.ended("game", 500))
        assertFalse(watch.ended("vr", 1000))
        assertFalse(watch.ended("store", 1500))
        assertFalse(watch.ended("launcher", 2000))
        assertFalse(watch.ended(null, 2500))
    }

    @Test fun waitsForASlowStartButNotForever() {
        val watch = watch()
        assertFalse(watch.ended("vr", 500))
        assertFalse(watch.ended("vr", 9000))
        assertTrue(watch.ended("vr", 10_500))
    }
}
