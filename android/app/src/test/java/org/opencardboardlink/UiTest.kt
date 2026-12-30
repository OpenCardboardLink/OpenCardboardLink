package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class UiTest {
    private val panel = Curved(2.5f, 2.5f, 0.1f, 1.6f)

    @Test fun rayToAPointOnThePanelHitsIt() {
        for ((u, v) in listOf(0.5f to 0.5f, 0.1f to 0.9f, 0.95f to 0.05f)) {
            val p = panel.point(u, v)
            val hit = panel.hit(p[0], p[1], p[2])!!
            assertEquals(u, hit.first, 1e-4f)
            assertEquals(v, hit.second, 1e-4f)
        }
    }

    @Test fun aTurnedPanelIsHitWhereItIsDrawn() {
        for (turned in listOf(1f, -2f, 3.1f)) { // the last one reaches past straight behind
            val p = panel.point(0.9f, 0.2f, turned)
            val hit = panel.hit(p[0], p[1], p[2], turned)!!
            assertEquals(0.9f, hit.first, 1e-4f)
            assertEquals(0.2f, hit.second, 1e-4f)
        }
        assertNull(panel.hit(0f, 0f, -1f, 1f))
    }

    @Test fun aBentPanelIsHitWhereItIsDrawnAndItsSidesComeCloser() {
        val bent = Curved(2.5f, 2.56f, 0.1f, 1.6f, WIDE_BEND)
        for ((u, v) in listOf(0.5f to 0.5f, 0f to 0.1f, 0.3f to 1f, 0.98f to 0.4f)) for (turned in listOf(0f, -2.9f)) {
            val p = bent.point(u, v, turned)
            val (hitU, hitV) = bent.locate(wrap(kotlin.math.atan2(p[0], -p[2]) - turned), p[1] / kotlin.math.hypot(p[0], p[2]))
            assertEquals(u, hitU, 1e-4f)
            assertEquals(v, hitV, 1e-4f)
        }
        assertEquals(2.5f, bent.distance(0f), 1e-4f)
        assertTrue(bent.distance(bent.arc / 2) < 2.3f)
        assertEquals("it looks about as wide as before", 2.56f / 2.5f, bent.arc, 0.02f)
        assertNull(bent.hit(0f, 0f, 1f))
        val edge = bent.point(1f, 0.5f)
        assertEquals(bent.arc / 2, kotlin.math.atan2(edge[0], -edge[2]), 1e-4f)
    }

    @Test fun raysOutsideThePanelMiss() {
        assertNull(panel.hit(0f, 0f, 1f)) // behind
        assertNull(panel.hit(0f, 1f, -1f)) // above
        assertNull(panel.hit(1f, 0f, -0.2f)) // far to the side
        assertNull(panel.hit(0f, 1f, 0f)) // straight up
    }

    // Two rows of three tiles and a dock of two below them.
    private val rects = (0..5).map { floatArrayOf(it % 3 * 100f, it / 3 * 100f, 90f, 90f) } +
        listOf(floatArrayOf(40f, 300f, 90f, 90f), floatArrayOf(160f, 300f, 90f, 90f))

    @Test fun dpadMovesAcrossTheGrid() {
        assertEquals(1, neighbor(rects, 0, Action.RIGHT))
        assertEquals(3, neighbor(rects, 0, Action.DOWN))
        assertEquals(1, neighbor(rects, 4, Action.UP))
        assertEquals(6, neighbor(rects, 3, Action.DOWN))
        assertEquals(3, neighbor(rects, 6, Action.UP))
    }

    @Test fun dpadStaysPutAtAnEdge() {
        assertEquals(2, neighbor(rects, 2, Action.RIGHT)) // does not jump to the next row
        assertEquals(0, neighbor(rects, 0, Action.UP))
        assertEquals(0, neighbor(rects, -1, Action.DOWN))
        assertEquals(-1, neighbor(emptyList(), -1, Action.DOWN))
    }

    /** What the D-pad gets to, starting at [from], where left and right do something else on the [slider]. */
    private fun reachable(rects: List<FloatArray>, from: Int, slider: Int = -1): Set<Int> {
        val reached = mutableSetOf(from)
        do {
            val before = reached.size
            for (at in reached.toList()) for (way in listOf(Action.LEFT, Action.RIGHT, Action.UP, Action.DOWN))
                if (at != slider || way == Action.UP || way == Action.DOWN) reached += neighbor(rects, at, way)
        } while (reached.size > before)
        return reached
    }

    private val dock = (0..7).map { floatArrayOf(236f + it * 129f, 878f, 125f, 176f) }

    @Test fun dpadReachesAllControllerSettings() {
        val page = listOf(220f, 510f, 800f).map { floatArrayOf(it, 250f, 260f, 260f) } +
            listOf(floatArrayOf(490f, 640f, 300f, 80f)) + dock
        for (from in page.indices) assertEquals(page.indices.toSet(), reachable(page, from))
        for (card in 0..2) assertEquals(3, neighbor(page, card, Action.DOWN))
    }

    @Test fun dpadStopsAtAWideTileBelow() {
        val settings = listOf(220f, 510f, 800f).map { floatArrayOf(it, 150f, 260f, 220f) } +
            listOf(floatArrayOf(220f, 392f, 840f, 140f)) + // the slider
            listOf(90f, 462f, 834f).map { floatArrayOf(it, 564f, 356f, 76f) } + // the viewer, start with phone and theatre
            listOf(90f, 648f).map { floatArrayOf(it, 666f, 542f, 76f) } + // VR apps and reset
            dock
        for (card in 0..2) assertEquals(3, neighbor(settings, card, Action.DOWN))
        assertEquals(5, neighbor(settings, 3, Action.DOWN))
        for (button in 4..6) assertEquals(3, neighbor(settings, button, Action.UP))
        for (button in 7..8) assertTrue(neighbor(settings, button, Action.UP) in 4..6)
        for (button in 9..16) assertTrue(neighbor(settings, button, Action.UP) in 7..8)
        assertEquals(settings.indices.toSet(), reachable(settings, 3, slider = 3))
    }

    @Test fun dwellActivatesOnceUntilTheGazeMoves() {
        val dwell = Dwell(1000)
        assertFalse(dwell.update("a", 0))
        assertFalse(dwell.update("a", 500))
        assertEquals(0.5f, dwell.progress, 1e-4f)
        assertTrue(dwell.update("a", 1000))
        assertFalse(dwell.update("a", 5000))
        assertFalse(dwell.update("b", 5100))
        assertTrue(dwell.update("b", 6100))
        assertFalse(dwell.update("a", 6200))
        dwell.consume()
        assertFalse(dwell.update("a", 9000))
        assertFalse(dwell.update(null, 9100))
    }

    @Test fun addressBarAcceptsAddressesAndSearches() {
        assertEquals("http://example.com", toUrl("http://example.com"))
        assertEquals("https://example.com/a?b=c", toUrl(" example.com/a?b=c "))
        assertEquals("https://localhost:8080", toUrl("localhost:8080"))
        assertEquals("https://duckduckgo.com/?q=vr+headset", toUrl("vr headset"))
        assertEquals("https://duckduckgo.com/?q=cardboard", toUrl("cardboard"))
        assertEquals("https://duckduckgo.com/?q=javascript%3Aalert%281%29", toUrl("javascript:alert(1)"))
    }

    @Test fun pagesAreScaledToTheWantedDensity() {
        assertEquals(1f, pageZoom("1.75", 1.75f), 1e-4f) // the WebView already uses it
        assertEquals(0.4375f, pageZoom("4", 1.75f), 1e-4f) // a WebView using a 640 dpi phone screen's density
        for (bad in listOf(null, "null", "", "0", "NaN", "1000")) assertEquals(1f, pageZoom(bad, 1.75f), 0f)
    }
}
