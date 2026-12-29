package org.opencardboardlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class AlertsTest {
    private fun text(value: String) = Element(value)
    private fun button(vararg words: String, checked: Boolean = false, click: () -> Unit = {}) =
        Element("", clickable = true, checked = checked, children = words.map { text(it) }, click = click)

    @Test fun aDialogBecomesTextAndButtons() {
        var pressed = ""
        val card = Alerts.read(Element("", children = listOf(
            text("App has stopped"), text("  "),
            Element("", children = listOf(button("Report", click = { pressed = "report" }), Element("OK", clickable = true) { pressed = "ok" })),
        )))
        assertEquals(listOf("App has stopped"), card.lines)
        assertEquals(listOf("Report", "OK"), card.choices.map { it.label })
        card.choices[1].run()
        assertEquals("ok", pressed)
    }

    @Test fun aClickableAreaAroundButtonsIsNotAButton() {
        val card = Alerts.read(Element("", clickable = true, children = listOf(text("Allow?"), button("Yes"), button("No"))))
        assertEquals(listOf("Allow?"), card.lines)
        assertEquals(listOf("Yes", "No"), card.choices.map { it.label })
    }

    @Test fun rowsAreReadAsOneButtonAndEmptyOnesAreLeftOut() {
        val card = Alerts.read(Element("", children = listOf(button("Wi-Fi", "Connected", checked = true), button())))
        assertEquals(listOf("✓ Wi-Fi Connected"), card.choices.map { it.label })
        assertTrue(Alerts.read(Element("", children = listOf(button()))).empty)
    }

    @Test fun onlyForeignWindowsThatNeedTheUserAreWanted() {
        fun wanted(pkg: String, app: Boolean = false, focused: Boolean = true) =
            Alerts.wanted(pkg, app, focused, "vr", homes = setOf("home"), managed = setOf("chat"))
        assertTrue(wanted("android"))
        assertTrue(wanted("dialer", app = true, focused = false))
        assertFalse(wanted("vr"))
        assertFalse(wanted("home", app = true))
        assertFalse(wanted("chat", app = true)) // it is being moved into its window
        assertTrue(wanted("chat")) // but not its system alerts
        assertTrue(wanted("com.android.systemui")) // battery warning
        assertFalse(wanted("com.android.systemui", focused = false)) // status bar
    }

    @Test fun wrapsAtWordsAndMarksWhatIsLeftOut() {
        assertEquals(listOf("one two", "three"), Alerts.wrap("one two three", 8, 3))
        assertEquals(listOf("a", "b"), Alerts.wrap("a\n\nb", 8, 3))
        assertEquals(listOf("abcd", "ef"), Alerts.wrap("abcdef", 4, 3))
        assertEquals(listOf("one", "tw…"), Alerts.wrap("one two three", 3, 2))
        assertEquals(emptyList<String>(), Alerts.wrap("", 8, 3))
    }

    @Test fun decidesWhichNotificationsComeUp() {
        fun up(urgent: Boolean = false, quiet: Boolean = false, important: Boolean = true, ongoing: Boolean = false,
               update: Boolean = false, changed: Boolean = false, once: Boolean = false) =
            Alerts.comesUp(urgent, quiet, important, ongoing, update, changed, once)
        assertTrue(up())
        assertFalse(up(important = false))
        assertFalse(up(ongoing = true)) // music, downloads
        assertTrue(up(urgent = true, ongoing = true)) // a call
        assertFalse(up(urgent = true, quiet = true))
        assertFalse(up(update = true))
        assertTrue(up(update = true, changed = true))
        assertFalse(up(update = true, changed = true, once = true))
    }

    @Test fun editsAListOfServicesOnlyWhenNeeded() {
        val mine = "org.vr/org.vr.Popups"
        assertEquals(mine, Alerts.edit("null\n", mine, true))
        assertEquals("a/.B:$mine", Alerts.edit("a/.B\n", mine, true))
        assertNull(Alerts.edit("a/.B:org.vr/.Popups", mine, true)) // the short form is the same service
        assertEquals("a/.B", Alerts.edit("a/.B:org.vr/.Popups", mine, false))
        assertEquals("", Alerts.edit(mine, mine, false))
        assertNull(Alerts.edit("a/.B", mine, false))
    }

    private val close = Tile(0f, 0f, 64f, 64f, "Close") {}
    private fun choices(n: Int) = (1..n).map { Choice("$it") {} }

    @Test fun aFullDialogFitsItsPanelAndTilesDoNotOverlap() {
        val layout = PopupLayout.dialog(Card(List(9) { "line" }, choices(6)), 0, {}, close)
        assertTrue(layout.top >= 0f)
        assertEquals(6, layout.lines.size)
        for (tile in layout.tiles) {
            assertTrue(tile.x >= 0f && tile.x + tile.w <= POPUP_WIDTH && tile.y >= layout.top && tile.y + tile.h <= POPUP_HEIGHT)
            assertTrue(layout.tiles.none { it !== tile && it.covers(tile) })
        }
    }

    @Test fun manyButtonsAreShownInTurn() {
        fun labels(page: Int) = PopupLayout.dialog(Card(emptyList(), choices(7)), page, {}, close).tiles.map { it.label }
        assertEquals(listOf("1", "2", "3", "4", "5", "More…", "Close"), labels(0))
        assertEquals(listOf("6", "7", "More…", "Close"), labels(1))
        assertEquals(labels(0), labels(2))
    }

    @Test fun aNotificationOnlyTakesTheRoomItNeeds() {
        val layout = PopupLayout.notice("Ann\nHi", choices(1), close)
        assertFalse(layout.covers(0.2f))
        assertTrue(layout.covers(0.9f))
        val button = layout.tiles.first()
        assertSame(button, layout.tileAt((button.x + 5) / POPUP_WIDTH, (button.y + 5) / POPUP_HEIGHT))
    }

    @Test fun tilesAreKeptWhileOnlyTheTextChanges() {
        val old = PopupLayout.notice("Call 0:01", choices(2), close)
        assertSame(old.tiles, PopupLayout.notice("Call 0:02", choices(2), close).keeping(old).tiles)
        assertEquals(4, PopupLayout.notice("Call 0:02", choices(3), close).keeping(old).tiles.size)
    }

    @Test fun thePopupStandsAboveTheBarAndInFrontOfWindows() {
        // Compared as seen from the eyes: height over distance.
        assertTrue((POPUP_SHAPE.centerY - POPUP_SHAPE.height / 2) / POPUP_SHAPE.radius > (DOCK_SHAPE.centerY + DOCK_SHAPE.height / 2) / DOCK_SHAPE.radius)
        assertTrue(POPUP_SHAPE.radius < WORKSPACE_RADIUS)
    }
}
