package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class TabsTest {
    /** Tabs a.com, b.com and so on, the last one showing. */
    private fun tabs(count: Int) = Tabs().apply {
        for (i in 0 until count) {
            if (i > 0) assertTrue(open())
            moved(current.id, "https://${'a' + i}.com/", "${'A' + i}")
        }
    }
    private val Tabs.titles get() = list.map { it.title }
    private fun Tabs.id(title: String) = list.first { it.title == title }.id
    private fun Tabs.popup(now: Long = 0) = openFrom(current.id, true, false, now)

    @Test fun startsWithOneStartPage() {
        val tabs = Tabs()
        assertEquals(1, tabs.list.size)
        assertEquals(TabRow(tabs.current.id, "Start page", "Showing now: Bookmarks and history"), tabRow(tabs.current, true))
    }

    @Test fun tabsAreBounded() {
        val tabs = tabs(MAX_TABS)
        assertTrue(tabs.full)
        assertFalse(tabs.open())
        assertEquals(NewTab.FULL, tabs.popup())
        assertEquals(MAX_TABS, tabs.list.size)
        assertEquals("Close a tab first: 12 is the most", tabsNote(tabs))
    }

    @Test fun closingShowsTheTabUsedLast() {
        val tabs = tabs(4)
        assertTrue(tabs.show(tabs.id("B")))
        assertTrue(tabs.show(tabs.id("D")))
        tabs.close(tabs.id("A")) // not showing, so nothing else changes
        assertEquals("D", tabs.current.title)
        tabs.close(tabs.current.id)
        assertEquals("B", tabs.current.title)
        assertFalse(tabs.show(999))
        tabs.close(999)
        assertEquals(listOf("B", "C"), tabs.titles)
    }

    @Test fun closingTheLastTabLeavesAStartPage() {
        val tabs = tabs(1)
        val old = tabs.current.id
        tabs.close(old)
        assertEquals("", tabs.current.url)
        assertNotEquals(old, tabs.current.id) // so late answers of the old page do not reach it
        val many = tabs(5)
        many.closeAll()
        assertEquals(listOf(""), many.titles)
    }

    @Test fun pagesOpenATabOnlyWhenPressed() {
        val tabs = tabs(2)
        val page = tabs.current.id
        assertEquals(NewTab.BLOCKED, tabs.openFrom(page, false, false, 0))
        assertEquals(NewTab.BLOCKED, tabs.openFrom(page, true, true, 0)) // over a full-screen video
        assertEquals(NewTab.BLOCKED, tabs.openFrom(tabs.id("A"), true, false, 0)) // a hidden page
        assertEquals(NewTab.BLOCKED, tabs.openFrom(999, true, false, 0))
        assertEquals(2, tabs.list.size)
        assertEquals(NewTab.OPENED, tabs.openFrom(page, true, false, 0))
        assertEquals(page, tabs.current.opener)
        assertTrue(tabs.current.unused)
    }

    @Test fun onePressOpensOneTab() {
        val tabs = tabs(1)
        val page = tabs.current.id
        assertEquals(NewTab.OPENED, tabs.popup(5000))
        assertEquals(NewTab.BLOCKED, tabs.popup(5100)) // the new page at once opens another
        tabs.show(page)
        assertEquals(NewTab.BLOCKED, tabs.popup(5999))
        assertEquals(NewTab.OPENED, tabs.popup(6000))
    }

    @Test fun newTabsStandBesideTheirOpenerAndReturnToIt() {
        val tabs = tabs(3)
        tabs.show(tabs.id("A"))
        tabs.popup()
        tabs.moved(tabs.current.id, "https://x.com/", "X")
        assertFalse(tabs.current.unused)
        assertEquals(listOf("A", "X", "B", "C"), tabs.titles)
        val x = tabs.current.id
        tabs.show(tabs.id("C"))
        assertFalse(tabs.closeToOpener()) // the user opened this one
        tabs.show(x)
        assertTrue(tabs.closeToOpener())
        assertEquals("A", tabs.current.title)
        tabs.popup(5000)
        tabs.close(tabs.id("A"))
        assertFalse(tabs.closeToOpener()) // the opener is gone
    }

    @Test fun anEmptyPageDoesNotUseUpANewTab() {
        val tabs = tabs(1)
        tabs.popup()
        val id = tabs.current.id
        assertEquals("New tab", tabRow(tabs.current, false).title)
        tabs.moved(id, "about:blank", "about:blank")
        assertTrue(tabs.current.unused)
        tabs.moved(id, "https://x.com/", null)
        tabs.moved(id, "about:blank", null)
        assertFalse(tabs.current.unused)
        tabs.popup(5000)
        tabs.moved(tabs.current.id, "https://x.com/?login=" + "a".repeat(5000), null) // too long to save, but a page
        assertFalse(tabs.current.unused)
    }

    @Test fun addressesAndTitlesFollowThePage() {
        val tabs = tabs(1)
        val id = tabs.current.id
        assertTrue(tabs.moved(id, "https://x.com/1", null))
        assertEquals("x.com", tabs.current.title)
        assertTrue(tabs.retitle(id, " X\n\u202Ey "))
        assertFalse(tabs.retitle(id, "X y"))
        assertFalse(tabs.retitle(id, " "))
        assertFalse(tabs.moved(id, "https://x.com/1", "X y"))
        assertEquals(TabRow(id, "X y", "https://x.com/1"), tabRow(tabs.current, false))
        assertFalse(tabs.moved(999, "https://y.com/", "Y")) // a tab closed meanwhile
        tabs.moved(id, "https://me:secret@x.com/", "Private")
        assertEquals("", tabs.current.url)
        assertEquals("Has no address that can be saved", tabRow(tabs.current, false).detail)
        tabs.moved(id, "", "Start")
        assertFalse(tabs.retitle(id, "Start"))
        assertEquals("Start page", tabRow(tabs.current, false).title)
    }

    @Test fun onlyTheTabsUsedLastKeepTheirPage() {
        val tabs = tabs(5)
        val ids = tabs.list.map { it.id }
        assertEquals(ids.take(2), tabs.toFree(ids))
        tabs.show(ids[0])
        assertEquals(listOf(ids[1], ids[2]), tabs.toFree(ids))
        assertEquals(ids.drop(1), tabs.toFree(ids, 1))
        assertEquals(ids.drop(1), tabs.toFree(ids, 0)) // never the one that is showing
        // The one about to get a WebView counts already.
        assertEquals(listOf(ids[2]), tabs.toFree(listOf(ids[2], ids[3], ids[4])))
        tabs.close(ids[4])
        assertEquals(listOf(ids[4]), tabs.toFree(listOf(ids[0], ids[4])))
    }

    @Test fun tabsSurviveARestart() {
        val tabs = tabs(3)
        tabs.show(tabs.id("B"))
        val read = Tabs.decode(tabs.encode())
        assertEquals(listOf("A", "B", "C"), read.titles)
        assertEquals("https://b.com/", read.current.url)
        assertFalse(read.held)
        assertEquals(tabs.encode(), read.encode())
        assertTrue(read.open()) // ids go on
        assertEquals(4, read.list.map { it.id }.toSet().size)
    }

    @Test fun startPagesAreNotSaved() {
        val tabs = tabs(MAX_TABS - 1)
        tabs.open()
        val read = Tabs.decode(tabs.encode())
        assertEquals(MAX_TABS, read.list.size)
        assertEquals("", read.current.url)
        tabs.show(tabs.id("A"))
        assertEquals(MAX_TABS - 1, Tabs.decode(tabs.encode()).list.size)
        assertEquals(1, Tabs.decode(Tabs().encode()).list.size)
    }

    @Test fun aPageThatEndsTheAppIsNotLoadedAgainByItself() {
        val first = Tabs.decode(tabs(2).encode())
        assertFalse(first.held)
        first.restoring()
        val second = Tabs.decode(first.encode()) // ended before settled
        assertTrue(second.held)
        assertEquals("The browser ended while it loaded \"B\". Choose a tab to go on", tabsNote(second))
        assertEquals(NewTab.BLOCKED, second.popup())
        assertTrue(Tabs.decode(second.encode()).held) // still not chosen
        second.close(second.id("A"))
        assertTrue(second.held)
        val third = Tabs.decode(first.encode())
        third.close(third.current.id)
        assertFalse(third.held) // the page at fault is gone
        second.show(second.current.id)
        assertFalse(Tabs.decode(second.encode()).held)
        assertTrue(first.settled())
        assertFalse(first.settled())
        assertFalse(Tabs.decode(first.encode()).held)
    }

    @Test fun damagedFilesAreRead() {
        for (bad in listOf("", "garbage", "2\t0\t0\nhttps://a.com/\tA", "1\t0\nhttps://a.com/\tA"))
            assertEquals(bad, listOf(""), Tabs.decode(bad).titles)
        val read = Tabs.decode("1\t4\t0\nfile:///x\tX\nhttps://a.com/\nhttp://localhost:$PORT/\tHelper\n\nhttps://b.com/\t \u202E\nhttps://c.com/\tC\n")
        assertEquals(listOf("b.com", "C"), read.titles)
        assertEquals("b.com", read.current.title)
        for (showing in listOf("0", "99", "-5", "x")) {
            val many = Tabs.decode("1\t$showing\t1\n" + (0..99).joinToString("\n") { "https://a.com/$it\tA$it" })
            assertEquals(MAX_TABS, many.list.size)
            assertEquals(showing == "0", many.held) // the start page cannot be at fault
            assertEquals(if (showing == "0") "https://a.com/0" else "", many.current.url)
        }
    }

    @Test fun theLargestFileCanBeRead() {
        val tabs = Tabs()
        repeat(MAX_TABS) { i ->
            if (i > 0) tabs.open()
            tabs.moved(tabs.current.id, "https://a.com/$i" + "\u4e00".repeat(2000), "\u4e00".repeat(100))
        }
        assertTrue(tabs.encode().toByteArray().size < MAX_TABS_FILE)
        assertEquals(MAX_TABS, Tabs.decode(tabs.encode()).list.size)
        assertEquals("Tabs (12 of 12)", tabsHeading(tabs.list.size))
    }
}
