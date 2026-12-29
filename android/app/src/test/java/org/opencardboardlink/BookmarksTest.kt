package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class BookmarksTest {
    @Test fun onlyOrdinaryWebAddressesAreSaved() {
        assertEquals("example.com", siteOf("https://example.com/a?b#c"))
        assertEquals("example.com:8080", siteOf("HTTP://example.com:8080"))
        assertEquals("example.com", siteOf("https://example.com?q=me@home"))
        for (bad in listOf("javascript:alert(1)", "file:///sdcard/a", "content://a/b", "data:text/html,x", "about:blank",
            "https://", "https:///path", "https://user:secret@example.com/", "https://a.com/\tb", "https://a.com/\nB",
            "https://a.com/\u202Egpj", "https://a.com/" + "x".repeat(3000))) assertNull(bad, siteOf(bad))
    }

    @Test fun titlesBecomeOneCleanLine() {
        assertEquals("a b c", pageTitle(" a\n\tb \u202E c "))
        assertEquals("", pageTitle(null))
        assertEquals("<b>x</b>", pageTitle("<b>x</b>")) // shown as text, never as HTML
        assertEquals(100, pageTitle("x".repeat(5000)).length)
        assertEquals("x".repeat(99), pageTitle("x".repeat(99) + "\uD83D\uDE00")) // half an emoji is dropped
    }

    @Test fun bookmarksAreAddedOnceAndRemoved() {
        val pages = Pages()
        assertTrue(pages.addBookmark("https://a.com/", "A"))
        assertTrue(pages.addBookmark("https://a.com/", "Other"))
        assertTrue(pages.addBookmark("https://b.com/", " "))
        assertFalse(pages.addBookmark("javascript:x", "Bad"))
        assertEquals(listOf("A", "b.com"), pages.bookmarks.map { it.title })
        pages.removeBookmark("https://a.com/")
        assertFalse(pages.isBookmarked("https://a.com/"))
        assertTrue(pages.isBookmarked("https://b.com/"))
    }

    @Test fun bookmarksAreBoundedWithoutLosingOldOnes() {
        val pages = Pages()
        repeat(MAX_BOOKMARKS) { assertTrue(pages.addBookmark("https://a.com/$it", null)) }
        assertFalse(pages.addBookmark("https://a.com/more", null))
        assertEquals("https://a.com/0", pages.bookmarks.first().url)
    }

    @Test fun historyIsNewestFirstWithoutRepeats() {
        val pages = Pages()
        pages.visit("https://a.com/")
        assertTrue(pages.retitle("https://a.com/", "A"))
        assertFalse(pages.retitle("https://a.com/", "A"))
        assertFalse(pages.retitle("https://unknown.com/", "U"))
        pages.visit("https://b.com/")
        pages.visit("https://a.com/")
        assertFalse(pages.visit("file:///a"))
        assertEquals(listOf("A", "b.com"), pages.history.map { it.title })
        repeat(100) { pages.visit("https://c.com/$it") }
        assertEquals(MAX_HISTORY, pages.history.size)
        assertEquals("https://c.com/99", pages.history.first().url)
        pages.clearHistory()
        assertTrue(pages.history.isEmpty())
    }

    @Test fun listsSurviveSaving() {
        val pages = Pages()
        pages.addBookmark("https://a.com/", "A \t & <b>\n")
        pages.addBookmark("https://b.com/", "B")
        pages.visit("https://a.com/")
        pages.visit("https://c.com/")
        val read = Pages.decode(pages.encode())
        assertEquals(listOf("A & <b>", "B"), read.bookmarks.map { it.title })
        assertEquals(listOf("https://c.com/", "https://a.com/"), read.history.map { it.url })
        assertEquals(pages.encode(), read.encode())
    }

    @Test fun damagedFilesAreRead() {
        val read = Pages.decode("garbage\nB\thttps://a.com/\nB\tfile:///x\tX\nZ\thttps://a.com/\tA\nH\thttps://b.com/\tB\n" +
            (0..99).joinToString("\n") { "H\thttps://c.com/$it\tC" })
        assertTrue(read.bookmarks.isEmpty())
        assertEquals("https://b.com/", read.history.first().url)
        assertEquals(MAX_HISTORY, read.history.size)
        assertTrue(Pages.decode("").history.isEmpty())
    }
}
