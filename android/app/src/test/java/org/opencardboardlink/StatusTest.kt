package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class StatusTest {
    private fun battery(percent: Int? = 80, tenths: Int? = 300, plugged: Boolean = false) =
        BatteryReading(percent, tenths, plugged, plugged)

    @Test fun batteryReadingChecksWhatThePhoneSays() {
        assertEquals(BatteryReading(57, 312, true, true), BatteryReading.of(57, 100, 312, 2, true))
        assertEquals(50, BatteryReading.of(100, 200, 0, 0, false).percent)
        assertEquals(BatteryReading.UNKNOWN, BatteryReading.of(-1, -1, Int.MIN_VALUE, -1, false))
        assertNull(BatteryReading.of(5, 0, 5000, 0, false).percent)
        assertNull(BatteryReading.of(120, 100, 5000, 0, false).percent)
        assertNull(BatteryReading.of(5, 100, 5000, 0, false).tenths)
    }

    @Test fun heatWarnsOncePerLevel() {
        val heat = HeatWatch()
        assertNull(heat.update(0, 379, 0, false))
        assertEquals(Heat.NORMAL, heat.state)
        assertNull("warm is not worth a message", heat.update(1000, 380, 0, false))
        assertEquals(Heat.WARM, heat.state)
        assertEquals("The phone is hot: take a break soon", heat.update(2000, 420, 0, false))
        assertNull(heat.update(3000, 425, 0, false))
        assertEquals("The phone is too hot: unplug the charger and take a break", heat.update(4000, 450, 0, true))
        assertNull(heat.update(5000, 500, 0, true))
        assertEquals(Heat.VERY_HOT, heat.state)
    }

    @Test fun heatStaysUntilClearlyCoolerForAWhile() {
        val heat = HeatWatch()
        assertNotNull(heat.update(0, 420, 0, false))
        heat.update(1_000, 401, 0, false)
        heat.update(100_000, 401, 0, false)
        assertEquals("within the margin", Heat.HOT, heat.state)
        heat.update(101_000, 399, 0, false)
        heat.update(130_000, 399, 0, false)
        assertEquals(Heat.HOT, heat.state)
        heat.update(130_500, 405, 0, false) // starts the wait again
        heat.update(131_000, 399, 0, false)
        heat.update(160_999, 399, 0, false)
        assertEquals(Heat.HOT, heat.state)
        heat.update(161_000, 399, 0, false)
        assertEquals(Heat.WARM, heat.state)
        assertNull("told less than ten minutes ago", heat.update(162_000, 420, 0, false))
        assertEquals(Heat.HOT, heat.state)
        heat.update(200_000, 300, 0, false)
        heat.update(230_000, 300, 0, false)
        assertEquals(Heat.NORMAL, heat.state)
        assertNotNull(heat.update(600_000, 420, 0, false))
    }

    @Test fun thermalStatusCountsAsMuchAsTheTemperature() {
        val heat = HeatWatch()
        heat.update(0, 300, 1, false)
        assertEquals(Heat.WARM, heat.state)
        assertNotNull(heat.update(1, null, 2, false))
        assertEquals("The phone is too hot: take it out of the viewer to cool down", heat.update(2, 300, 6, false))
        heat.update(3, 385, 0, false)
        heat.update(30_003, 385, 0, false)
        assertEquals(Heat.WARM, heat.state)
        heat.update(30_004, null, 0, false)
        heat.update(60_004, null, 0, false)
        assertEquals("nothing known", Heat.NORMAL, heat.state)
    }

    @Test fun lowBatteryWarnsAtEachLevelOnce() {
        val charge = ChargeWatch()
        assertNull(charge.update(0, 16, false))
        assertEquals("Battery low: 15% left", charge.update(1, 15, false))
        for (percent in listOf(14, 16, 19, 15, 6)) assertNull(charge.update(2, percent, false))
        assertNull(charge.update(3, null, false))
        assertEquals(Charge.LOW, charge.state)
        assertEquals("Battery almost empty: 5% left", charge.update(4, 5, false))
        assertNull(charge.update(5, 4, false))
    }

    @Test fun noLowBatteryWarningWhilePluggedIn() {
        val charge = ChargeWatch()
        assertNull(charge.update(0, 3, true))
        assertEquals(Charge.OK, charge.state)
        assertNotNull(charge.update(1, 3, false))
        assertNull(charge.update(2, 3, true))
        assertNull("a loose cable", charge.update(3, 3, false))
        assertEquals(Charge.CRITICAL, charge.state)
        charge.update(4, 3, true)
        assertNotNull(charge.update(600_001, 3, false))
    }

    @Test fun presenceIsPatient() {
        val presence = Presence(2000)
        assertEquals("was never there", Presence.Change.NONE, presence.update(0, false))
        assertEquals(Presence.Change.NONE, presence.update(9000, false))
        presence.update(10_000, true)
        presence.update(11_000, false)
        assertEquals("a short gap", Presence.Change.NONE, presence.update(12_000, true))
        presence.update(13_000, false)
        assertEquals(Presence.Change.NONE, presence.update(14_999, false))
        assertEquals(Presence.Change.LOST, presence.update(15_000, false))
        assertEquals(Presence.Change.NONE, presence.update(20_000, false))
        assertEquals(Presence.Change.BACK, presence.update(21_000, true))
        assertEquals(Presence.Change.NONE, presence.update(22_000, true))
    }

    @Test fun messagesWaitForTheirTurn() {
        val status = PhoneStatus()
        status.update(0, battery(), 0, true, 1)
        assertNull(status.next())
        status.update(1000, battery(10, 460), 0, false, 1)
        status.update(4000, battery(10, 460), 0, false, 1)
        status.note(PhoneStatus.Topic.TRACKING, "Head tracking stopped")
        assertEquals("Head tracking stopped", status.next())
        assertTrue(status.next()!!.startsWith("The phone is too hot"))
        assertEquals("Battery low: 10% left", status.next())
        assertEquals("The helper stopped: trying to connect again", status.next())
        assertNull(status.next())
    }

    @Test fun messagesThatNoLongerHoldAreDropped() {
        val status = PhoneStatus()
        status.update(0, battery(10), 0, true, 1)
        status.update(1000, battery(10, plugged = true), 0, false, 1)
        status.update(4000, battery(10, plugged = true), 0, false, 1)
        status.update(5000, battery(10, plugged = true), 0, true, 1)
        assertEquals("The helper works again", status.next())
        assertNull(status.next())
    }

    @Test fun controllerLossIsToldOnlyWhenKnown() {
        val status = PhoneStatus()
        status.update(0, battery(), 0, true, 2)
        status.update(1000, battery(), 0, true, 0)
        status.update(3000, battery(), 0, true, 0)
        assertEquals("Controller disconnected: turn it on again", status.next())
        status.update(4000, battery(), 0, true, 1)
        assertEquals("Controller connected again", status.next())
        status.update(5000, battery(), 0, true, null)
        status.update(6000, battery(), 0, true, 0)
        status.update(9000, battery(), 0, true, 0)
        assertNull(status.next())
    }

    @Test fun restartIsNotALoss() {
        val status = PhoneStatus()
        status.update(0, battery(), 0, true, 1)
        status.restart()
        status.update(60_000, battery(), 0, false, null)
        status.update(70_000, battery(), 0, false, null)
        assertNull(status.next())
        status.update(71_000, battery(), 0, true, 1)
        assertNull(status.next())
    }

    private fun line(battery: BatteryReading = battery(), charge: Charge = Charge.OK, heat: Heat = Heat.NORMAL,
                     tracking: TrackingState = TrackingState.GOOD, helper: Boolean? = true, controllers: Int? = 1,
                     online: Boolean? = true) = statusLine(battery, charge, heat, tracking, helper, controllers, online)

    @Test fun statusLineIsQuietWhenAllIsWell() {
        assertEquals(StatusLine("Battery 80%", Concern.NONE, "", Concern.NONE), line())
        assertEquals("Charging 80%", line(battery(plugged = true)).battery)
        assertEquals("", line(BatteryReading.UNKNOWN).battery)
        assertEquals("warm is normal in VR", "", line(heat = Heat.WARM).problem)
        assertEquals("unknown is not a problem", "", line(helper = null, controllers = null, online = null).problem)
        assertEquals(Concern.WARN, line(charge = Charge.LOW).batteryConcern)
        assertEquals(Concern.ALERT, line(charge = Charge.CRITICAL).batteryConcern)
    }

    @Test fun statusLineShowsTheWorstProblem() {
        assertEquals("No tracking", line(tracking = TrackingState.LOST, heat = Heat.VERY_HOT, helper = false).problem)
        assertEquals("No tracking", line(tracking = TrackingState.NONE).problem)
        assertEquals("Too hot", line(heat = Heat.VERY_HOT, helper = false).problem)
        assertEquals("No helper", line(helper = false, controllers = 0).problem)
        assertEquals("No controller", line(controllers = 0, heat = Heat.HOT).problem)
        assertEquals("Hot", line(heat = Heat.HOT, online = false).problem)
        assertEquals("Poor tracking", line(tracking = TrackingState.POOR, online = false).problem)
        assertEquals("Offline", line(online = false).problem)
    }

    @Test fun controllerLine() {
        assertEquals(0, controllerCount("J 0"))
        assertEquals(2, controllerCount("J 2"))
        for (bad in listOf("J", "J ", "J x", "J -1", "J 100", "J 1 2", "B 1", "")) assertNull(bad, controllerCount(bad))
    }

    @Test fun eyeImageShrinksWithHeatAndSlowFrames() {
        assertEquals(listOf(1.25f, 1f, 0.8f, 0.8f), Heat.entries.map { eyeImageScale(it, false) })
        assertEquals(listOf(1f, 0.8f, 0.8f, 0.8f), Heat.entries.map { eyeImageScale(it, true) })
    }

    private val period = 1_000_000_000L / 60
    private inner class Frames(val pace: FramePace = FramePace()) {
        var now = 1L
        /** Draws for a time, each frame taking [periods] display periods. Returns how often the answer changed. */
        fun run(seconds: Int, periods: (slow: Boolean) -> Int): Int {
            val end = now + seconds * 1_000_000_000L
            var changes = 0
            while (now < end) {
                val before = pace.slow
                now += period * periods(before)
                pace.frame(now, period)
                if (pace.slow != before) changes++
            }
            return changes
        }
    }

    @Test fun smoothFramesStaySharp() {
        val frames = Frames()
        var i = 0
        assertEquals(0, frames.run(600) { if (i++ % 10 == 0) 2 else 1 }) // a late frame now and then
        assertFalse(frames.pace.slow)
    }

    @Test fun oneSlowMomentChangesNothing() {
        val frames = Frames()
        frames.run(20) { 1 }
        frames.run(5) { 2 }
        assertEquals(0, frames.run(60) { 1 })
    }

    @Test fun fewerPixelsStayWhileTheyHelpWithoutFlapping() {
        val frames = Frames()
        frames.run(15) { if (it) 1 else 2 }
        assertTrue(frames.pace.slow)
        // Each try to go back is slow again, so the tries become rare: at most every 16 minutes.
        val changes = frames.run(4 * 3600) { if (it) 1 else 2 }
        assertTrue("$changes changes", changes in 2..40)
    }

    @Test fun sharpAgainWhenTheLoadIsGone() {
        val frames = Frames()
        frames.run(15) { 2 }
        assertTrue(frames.pace.slow)
        frames.run(90) { 1 }
        assertFalse(frames.pace.slow)
        assertEquals(0, frames.run(600) { 1 })
    }

    @Test fun sharpAgainWhenFewerPixelsDoNotHelp() {
        val frames = Frames()
        frames.run(15) { 2 }
        assertTrue(frames.pace.slow)
        frames.run(15) { 2 }
        assertFalse(frames.pace.slow)
        assertEquals("rests for ten minutes", 0, frames.run(500) { 2 })
    }

    @Test fun pausesAreNotSlowFrames() {
        val frames = Frames()
        assertEquals(0, frames.run(600) { 60 })
        // On a 120 Hz display 60 frames per second are enough.
        val pace = FramePace()
        for (i in 1L..60_000L) pace.frame(i * period, period / 2)
        assertFalse(pace.slow)
    }
}
