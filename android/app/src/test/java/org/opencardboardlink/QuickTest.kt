package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class QuickTest {
    private val timer = QuickTimer()
    private val minute = 60_000L

    @Test fun brightnessNeverTurnsTheScreenBlack() {
        assertEquals(LEAST_BRIGHTNESS, screenBrightness(0f), 0f)
        assertEquals(LEAST_BRIGHTNESS, screenBrightness(-1f), 0f)
        assertEquals(1f, screenBrightness(1f), 1e-6f)
        assertTrue(screenBrightness(0.5f) < 0.5f)
    }

    @Test fun volumeSurvivesTheSlider() {
        for (max in listOf(1, 7, 15, 30)) for (volume in 0..max) assertEquals(volume, volumeAt(volumePosition(volume, max), max))
        assertEquals(0f, volumePosition(3, 0), 0f)
        assertEquals(15, volumeAt(2f, 15))
    }

    @Test fun cleansForeignText() {
        assertEquals("a b c", plainLine(" a\n\tb \u202Ec\u0000", 80))
        assertEquals("", plainLine(null, 80))
        assertEquals("abcd…", plainLine("abcdefgh", 5))
        assertEquals("abcde", plainLine("abcde", 5))
        assertEquals("abc…", plainLine("abc\uD83D\uDE00def", 5)) // not half of a character
        assertTrue(plainLine("x".repeat(100_000), 80).length <= 80)
        assertEquals("Unknown title", Music.of("p", "\n", null, true, false).title)
    }

    @Test fun choosesThePlayerThatPlays() {
        assertEquals(-1, Music.choose(emptyList()))
        assertEquals(0, Music.choose(listOf(false, false)))
        assertEquals(1, Music.choose(listOf(false, true, true)))
    }

    @Test fun ringsOnceAndStopsByItself() {
        timer.toggle(1000)
        assertFalse(timer.update(1000 + 5 * minute - 1))
        assertEquals("0:01", timer.text(1000 + 5 * minute - 1))
        assertTrue(timer.update(1000 + 5 * minute))
        assertFalse(timer.update(1001 + 5 * minute))
        assertEquals(QuickTimer.State.RINGING, timer.state)
        timer.update(1000 + 5 * minute + QuickTimer.RING_MILLIS)
        assertEquals(QuickTimer.State.OFF, timer.state)
        assertEquals("5:00", timer.text(0))
    }

    @Test fun ringsInFullWhenNoticedLate() {
        timer.toggle(0)
        assertTrue(timer.update(60 * minute))
        timer.update(60 * minute + 1000)
        assertEquals(QuickTimer.State.RINGING, timer.state)
        timer.toggle(60 * minute + 2000)
        assertEquals(QuickTimer.State.OFF, timer.state)
    }

    @Test fun pausesAndGoesOn() {
        timer.toggle(0)
        timer.toggle(minute)
        assertEquals("4:00", timer.text(50 * minute))
        assertFalse(timer.update(50 * minute))
        timer.toggle(50 * minute)
        assertTrue(timer.update(54 * minute))
    }

    @Test fun changesItsTimeWithinLimits() {
        repeat(9) { timer.add(-1, 0) }
        assertEquals("1:00", timer.text(0))
        repeat(30) { timer.add(10, 0) }
        assertEquals("3:00:00", timer.text(0))
        timer.toggle(0)
        timer.add(-1, minute)
        assertEquals("2:58:00", timer.text(minute))
        assertFalse(timer.update(178 * minute))
        timer.add(-1, 178 * minute + 30_000) // less than a minute is left
        assertEquals("0:30", timer.text(178 * minute + 30_000))
        timer.reset()
        assertEquals("3:00:00", timer.text(0)) // what it was set to
    }

    @Test fun tilesFitAndCanAllBeReached() {
        val music = Music("p", "Song", "Band", true, true)
        val panels = listOf(null, music, music.copy(canSkip = false)).map { quickTiles(0.5f, false, 7, 15, true, it, true, timer, 0) {} }
        for (tiles in panels) {
            for (a in tiles) {
                assertTrue(a.label, a.x >= 0 && a.x + a.w <= PANEL_WIDTH && a.y >= 118 && a.y + a.h <= WINDOW_HEIGHT)
                for (b in tiles) assertTrue("${a.label} ${b.label}", a === b || !a.covers(b))
            }
            assertEquals("the highlight finds its tile by the label", tiles.size, tiles.map { it.label }.toSet().size)
            val rects = tiles.map { floatArrayOf(it.x, it.y, it.w, it.h) } +
                (0..7).map { floatArrayOf(236f + it * 129f, 878f, 125f, 176f) } // the dock
            for (from in rects.indices) {
                val reached = hashSetOf(from)
                val waiting = arrayListOf(from)
                while (waiting.isNotEmpty()) {
                    val at = waiting.removeAt(0)
                    // Left and right move a slider.
                    val ways = if (tiles.getOrNull(at)?.kind == Tile.Kind.SLIDER) listOf(Action.UP, Action.DOWN)
                        else listOf(Action.UP, Action.DOWN, Action.LEFT, Action.RIGHT)
                    for (way in ways) neighbor(rects, at, way).let { if (reached.add(it)) waiting.add(it) }
                }
                assertEquals(rects.size, reached.size)
            }
        }
    }

    @Test fun tilesDoWhatTheySay() {
        val done = ArrayList<QuickAction>()
        fun press(label: String, music: Music? = Music("p", "Song", "Band", false, true)) =
            quickTiles(0.5f, true, 0, 15, false, music, true, timer, 0) { done += it }.first { it.label == label }.run()
        for (label in listOf("Play music", "Next", "Start", "-1 min", "+1 min", "+10 min", "Reset", "Phone's brightness", "Ambient sound: off", "Window layouts")) press(label)
        assertEquals(listOf(QuickAction.PLAY, QuickAction.NEXT, QuickAction.TIMER, QuickAction.LESS, QuickAction.MORE,
            QuickAction.MUCH_MORE, QuickAction.RESET, QuickAction.PHONE_BRIGHTNESS, QuickAction.SOUND, QuickAction.LAYOUTS), done)
        press("No music", null)
        assertEquals(10, done.size)
    }

    @Test fun aVolumePressIsOneStep() {
        for (max in listOf(7, 15, 30)) {
            val slider = Slider(0f, 1f / max)
            for (volume in 1..max) { slider.press(1); slider.release(); assertEquals(volume, volumeAt(slider.value, max)) }
            for (volume in max - 1 downTo 0) { slider.press(-1); assertTrue(slider.moving); slider.release(); assertEquals(volume, volumeAt(slider.value, max)) }
        }
    }
}
