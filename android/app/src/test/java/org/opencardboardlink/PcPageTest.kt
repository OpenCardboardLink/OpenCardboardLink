package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class PcPageTest {
    private val status = PcStatus()
    private fun tiles(step: PcStep, pressed: MutableList<PcButton> = ArrayList()) = pcTiles(step, 0, 0, "Set up Wi-Fi") { pressed.add(it) }

    @Test fun leadsFromTheCableToThePicture() {
        assertEquals(PcStep.CHECKING, status.step(false))
        status.fast = true
        assertEquals(PcStep.NO_PC, status.step(false))
        status.cable = PcUsb.State.ASKING
        assertEquals(PcStep.ASKING, status.step(false))
        status.cable = PcUsb.State.REFUSED
        assertEquals(PcStep.REFUSED, status.step(false))
        status.cable = PcUsb.State.FAILED
        assertEquals(PcStep.NOT_OPENED, status.step(false))
        status.cable = PcUsb.State.OPEN
        assertEquals(PcStep.CONNECTING, status.step(false))
        status.connected("desk")
        assertEquals(PcStep.WAITING, status.step(false))
        status.told(0, "Start SteamVR on the PC")
        assertEquals(PcStep.NO_STEAMVR, status.step(false))
        status.told(2, "")
        assertEquals(PcStep.WAITING, status.step(false))
        assertEquals(PcStep.PLAYING, status.step(true))
        status.ended()
        assertEquals(PcStep.CONNECTING, status.step(false))
        status.cable = PcUsb.State.NOTHING
        assertEquals(PcStep.NO_PC, status.step(false))
    }

    @Test fun aSlowPhoneConnectsToNothing() {
        status.fast = false
        status.cable = PcUsb.State.OPEN
        assertEquals(PcStep.SLOW_PHONE, status.step(false))
    }

    @Test fun anotherVersionStaysUntilItFits() {
        status.fast = true
        status.cable = PcUsb.State.OPEN
        status.refusedVersion()
        assertEquals(PcStep.OTHER_VERSION, status.step(false))
        status.connected("desk")
        assertEquals(PcStep.WAITING, status.step(false))
    }

    @Test fun showsWhatThePcSaysWithinTheWindow() {
        status.fast = true
        status.cable = PcUsb.State.OPEN
        status.connected("\u202E" + "x".repeat(500))
        assertTrue(status.pc!!.length <= 40)
        status.told(3, "The PC cannot encode video.\nSee its messages. " + "word ".repeat(500))
        val step = status.step(false)
        assertEquals(PcStep.PROBLEM, step)
        val lines = status.text(step).lines()
        assertTrue(lines.size <= 4 && lines.all { it.length <= 58 })
        assertTrue("The PC cannot encode video. See its messages." in status.text(step))
        status.connected("")
        assertEquals("PC", status.pc)
        assertEquals(PcStep.WAITING, status.step(false))
    }

    @Test fun tellsAboutTheDecoderUntilItWorks() {
        status.fast = true
        status.cable = PcUsb.State.OPEN
        status.connected("desk")
        status.told(2, "")
        status.trouble = "The phone's video decoder stopped"
        assertEquals(PcStep.NO_PICTURE, status.step(false))
        assertTrue("decoder stopped" in status.text(PcStep.NO_PICTURE))
        assertEquals(PcStep.PLAYING, status.step(true))
        status.told(2, "")
        assertEquals(PcStep.WAITING, status.step(false))
    }

    @Test fun everyStateFitsAndHasAWayOut() {
        for (step in PcStep.values()) {
            assertTrue(step.name, step.text.lines().size <= 3 && step.text.lines().all { it.length <= 58 })
            val pressed = ArrayList<PcButton>()
            val tiles = tiles(step, pressed)
            tiles.forEach { it.run() }
            assertTrue(step.name, PcButton.LEAVE in pressed)
            assertEquals(step == PcStep.ASKING || step == PcStep.REFUSED || step == PcStep.REPLACED, PcButton.ASK in pressed)
            assertEquals(step == PcStep.PLAYING, PcButton.CONTINUE in pressed)
            for ((i, tile) in tiles.withIndex()) {
                assertTrue(tile.x >= 0 && tile.x + tile.w <= PANEL_WIDTH && tile.y + tile.h <= WINDOW_HEIGHT)
                assertTrue(tiles.drop(i + 1).none { it.covers(tile) })
            }
        }
    }

    @Test fun theDPadReachesEveryButton() {
        for (step in PcStep.values()) {
            val dock = (0..7).map { dockTile(it, "", 0) {} }
            val tiles = tiles(step)
            val rects = (tiles + dock).map { floatArrayOf(it.x, it.y + if (it.kind == Tile.Kind.DOCK) WINDOW_HEIGHT else 0, it.w, it.h) }
            var at = 0
            for (i in 1 until tiles.size) { at = neighbor(rects, at, Action.RIGHT); assertEquals(i, at) }
            for (start in tiles.indices) assertTrue(neighbor(rects, start, Action.DOWN) >= tiles.size)
            for (start in tiles.size until rects.size) assertTrue(neighbor(rects, start, Action.UP) < tiles.size)
        }
    }

    @Test fun bitratesGoAround() {
        var at = 0
        repeat(PC_BITRATES.size) { at = nextBitrate(at) }
        assertEquals(0, at)
        assertEquals(0, nextBitrate(12345)) // a setting from another version
        assertEquals("Bitrate: auto", bitrateLabel(0))
    }

    @Test fun videoSizesGoAroundAndTheSizeIsShown() {
        var at = 0
        repeat(PC_SIZES.size) { at = nextSize(at) }
        assertEquals(0, at)
        assertEquals(0, nextSize(12345))
        status.video = "1920 x 1080 at 60"
        assertTrue("1920 x 1080 at 60" in status.text(PcStep.PLAYING))
        assertFalse("1920" in status.text(PcStep.NO_PC))
    }

    @Test fun wifiTakesOverWithoutACable() {
        status.fast = true
        assertEquals(PcStep.NO_PC, status.step(false))
        assertNull(wifiLabel(status, true)) // it is set up over the cable
        status.cable = PcUsb.State.OPEN
        status.connected("desk")
        assertEquals("Set up Wi-Fi", wifiLabel(status, true))
        status.pairedPc = "desk"
        status.air = PcAir.SEARCHING
        assertFalse(status.onAir)
        status.ended()
        status.cable = PcUsb.State.NOTHING
        assertTrue(status.onAir)
        assertEquals("Wi-Fi: on", wifiLabel(status, true))
        assertEquals("Wi-Fi: off", wifiLabel(status, false))
        for ((air, step) in listOf(PcAir.OFF to PcStep.NO_PC, PcAir.SEARCHING to PcStep.SEARCHING, PcAir.NO_NETWORK to PcStep.NO_WIFI,
            PcAir.UNPAIRED to PcStep.UNPAIRED, PcAir.REPLACED to PcStep.REPLACED, PcAir.OPEN to PcStep.CONNECTING)) {
            status.air = air
            assertEquals(step, status.step(false))
        }
        status.connected("desk")
        status.video = "1920"
        status.airVideo = "1280"
        assertTrue("1280" in status.text(status.step(true)))
    }

    @Test fun theLastPictureDoesNotStayWithoutSteamVr() {
        status.told(2, "")
        assertFalse(status.over)
        for (state in listOf(0, 3)) { status.told(state, ""); assertTrue(status.over) }
        status.told(1, "")
        assertFalse(status.over)
    }

    @Test fun thePictureHidesThePage() {
        val focus = PcFocus()
        assertFalse(focus.update(false, 100_000))
        assertFalse(focus.immersed)
        assertTrue(focus.update(true, 100_016))
        assertTrue(focus.immersed)
        assertFalse(focus.update(false, 101_000)) // between two streams
        assertTrue(focus.immersed)
        assertFalse(focus.update(true, 101_016))
        assertTrue(focus.update(false, 103_000))
        assertFalse(focus.playing)
    }

    @Test fun theMenuStaysUntilItIsLeftOrThePictureIsGone() {
        val focus = PcFocus()
        focus.openMenu()
        assertFalse(focus.menu) // there is nothing to be in front of
        focus.update(true, 1000)
        focus.openMenu()
        focus.update(true, 1016)
        assertTrue(focus.playing && !focus.immersed)
        focus.closeMenu()
        assertTrue(focus.immersed)
        focus.openMenu()
        focus.update(false, 9000)
        focus.update(true, 9016)
        assertTrue(focus.immersed)
        focus.reset()
        assertFalse(focus.playing)
    }
}
