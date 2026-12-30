package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class LibraryTest {
    private class Entry(val label: String, val component: String)
    private fun entry(label: String) = Entry(label, "org.${label.filter { it in 'a'..'z' }}/.Main")
    private var saved: Pair<String, String>? = null
    private fun library(apps: List<Entry>, favorites: String? = null, recent: String? = null) =
        Library(Entry::component, Entry::label, favorites, recent) { f, r -> saved = f to r }.also { it.load(apps) { false } }
    private fun Library<Entry>.labels() = shown.map { it.label }
    private fun Library<Entry>.enter(text: String) { startSearch(); text.forEach { type(it) } }
    private fun Library<Entry>.press(label: String) = header({}, {}).first { it.label == label }.run()
    private val apps = listOf("Calendar", "Camera", "Maps", "Open Camera", "Webcam").map { entry(it) }

    @Test fun searchIgnoresCaseAndAccents() {
        assertEquals("cafe creme", searchable("  Café\u00a0 CRÈME "))
        assertEquals("cafe", searchable("Cafe\u0301"))
        assertEquals("lodz strasse", searchable("Łódź Straße"))
        assertEquals("istanbul", searchable("İstanbul"))
        assertEquals("", searchable("\u0301 "))
    }

    @Test fun labelStartBeatsWordStartBeatsInside() {
        assertEquals(0, searchRank("camera", "cam"))
        assertEquals(1, searchRank("open camera", "cam"))
        assertEquals(1, searchRank("webcam-cam", "cam")) // a later word counts too
        assertEquals(2, searchRank("webcam", "cam"))
        assertNull(searchRank("maps", "cam"))
        val library = library(listOf("Webcam", "Open Camera", "Maps", "Camera", "Cámara").map { entry(it) })
        library.enter("CAM")
        assertEquals(listOf("Camera", "Cámara", "Open Camera", "Webcam"), library.labels())
    }

    @Test fun searchFieldTakesOnlySensibleText() {
        val library = library(apps)
        library.enter("  open  ")
        assertEquals("open ", library.query)
        assertEquals(listOf("Open Camera"), library.labels())
        repeat(5) { library.delete() }
        library.delete()
        assertEquals("", library.query)
        assertEquals(apps.size, library.shown.size)
        library.enter("x".repeat(100))
        assertEquals(24, library.query.length)
        assertEquals("No app matches", library.emptyText())
        assertTrue(library.back())
        assertFalse(library.searching)
        assertEquals(apps.size, library.shown.size)
        assertFalse(library.back())
    }

    @Test fun searchLooksInAllAppsAndReturnsToTheFilter() {
        val library = library(apps, favorites = apps[2].component)
        library.show(AppFilter.FAVORITES)
        library.enter("web")
        assertEquals(listOf("Webcam"), library.labels())
        library.press("Cancel")
        assertEquals(listOf("Maps"), library.labels())
    }

    @Test fun favoritesToggleAndCanBeUndone() {
        val library = library(apps)
        assertTrue(library.toggle(apps[4]))
        assertTrue(library.toggle(apps[0]))
        library.show(AppFilter.FAVORITES)
        assertEquals("sorted like the grid", listOf("Calendar", "Webcam"), library.labels())
        assertFalse(library.toggle(apps[0]))
        assertEquals(2, library.shown.size)
        assertFalse(library.isFavorite(apps[0]))
        library.open()
        assertEquals(listOf("Webcam"), library.labels())
        library.toggle(apps[4])
        library.open()
        assertEquals("an empty filter is not opened", AppFilter.ALL, library.filter)
        assertEquals("" to "", saved)
    }

    @Test fun editingFavoritesStartsFromAllApps() {
        val library = library(apps)
        library.show(AppFilter.FAVORITES)
        assertTrue(library.emptyText().isNotEmpty())
        library.press("Edit favorites")
        assertTrue(library.editing)
        assertEquals(apps.size, library.shown.size)
        assertTrue(library.back())
        assertFalse(library.editing)
        library.enter("web")
        library.press("Edit favorites")
        assertEquals("a search is kept", listOf("Webcam"), library.labels())
    }

    @Test fun recentIsBoundedWithTheLatestFirst() {
        val many = (0..19).map { Entry("App $it", "org.a$it/.Main") }
        val library = library(many)
        library.show(AppFilter.RECENT)
        many.forEach { library.opened(it) }
        library.opened(many[10])
        assertEquals(MAX_RECENT, library.shown.size)
        assertEquals(listOf("App 10", "App 19", "App 18"), library.labels().take(3))
        assertEquals(1, library.pages)
        assertEquals("they survive a restart", library.labels(),
            library(many, saved!!.first, saved!!.second).also { it.show(AppFilter.RECENT) }.labels())
    }

    @Test fun damagedDataIsSkipped() {
        assertEquals(emptyList<String>(), readComponents(null, 9))
        assertEquals(listOf("a.b/.C", "d/e.F"),
            readComponents("a.b/.C\n\n/x\ny/\nno\na/b/c\na b/c\nq/\u0000\n${"z".repeat(600)}/z\r\nd/e.F\na.b/.C", 9))
        assertEquals(2, readComponents("a/b\nc/d\ne/f", 2).size)
    }

    @Test fun onlyAppsThatAreReallyGoneAreForgotten() {
        val asked = ArrayList<String>()
        val saved = listOf("on.sd/.Main", "gone/.Main", "here/.Main", "renamed/.Old", "two/.Old")
        val installed = setOf("here/.Main", "renamed/.New", "two/.A", "two/.B")
        assertEquals(listOf("on.sd/.Main", "here/.Main", "renamed/.New", "two/.Old"),
            currentComponents(saved, installed) { asked.add(it); it == "on.sd" })
        assertEquals(listOf("on.sd", "gone"), asked)
        assertEquals(listOf("a/.New"), currentComponents(listOf("a/.Old", "a/.New"), setOf("a/.New")) { true })
    }

    @Test fun appOnAMissingCardIsHiddenButReturns() {
        val library = library(apps, favorites = apps[1].component)
        library.show(AppFilter.FAVORITES)
        library.load(apps - apps[1]) { true }
        assertEquals(emptyList<String>(), library.labels())
        assertNull("nothing changed, so nothing is saved", saved)
        library.load(apps) { true }
        assertEquals(listOf("Camera"), library.labels())
    }

    @Test fun pagesStayInRange() {
        val many = (0..30).map { Entry("App $it", "org.a$it/.Main") }
        val library = library(many)
        assertEquals(3, library.pages)
        assertFalse(library.turn(-1))
        assertTrue(library.turn(1) && library.turn(1))
        assertFalse(library.turn(1))
        assertEquals(listOf(many[30]), library.onPage)
        library.load(many.take(16)) { false } // others were uninstalled
        assertEquals(1, library.page)
        library.load(emptyList()) { false }
        assertEquals(0, library.page)
        assertEquals(1, library.pages)
        library.load(many) { false }
        library.turn(1)
        library.enter("a")
        assertEquals("a new list starts at its first page", 0, library.page)
    }

    @Test fun resetForgetsEverything() {
        val library = library(apps, apps[1].component, apps[2].component)
        library.show(AppFilter.RECENT)
        library.reset()
        assertEquals("" to "", saved)
        assertEquals(AppFilter.ALL, library.filter)
    }

    /** The grid and arrows as MainActivity places them. */
    private val grid = (0 until APPS_PER_PAGE).map { Tile(100f + (it % 5) * 218f, 134f + (it / 5) * 206f, 208f, 190f, "$it") {} } +
        listOf(20f, 1196f).map { Tile(it, 350f, 64f, 150f, "arrow $it") {} }

    private fun headers(): List<List<Tile>> {
        val library = library(apps)
        return listOf(library.header({}, {}), library.also { it.startSearch() }.header({}, {}))
    }

    @Test fun headerFitsWithoutOverlap() {
        for (header in headers()) {
            for (a in header) {
                assertTrue("above the line, also when highlighted", a.y - a.h * 0.03f > 0 && a.y + a.h * 1.03f < 116)
                assertTrue("room for the title and status", a.x >= 190 && a.x + a.w <= 1054)
                assertTrue((header + grid).none { it !== a && it.covers(a) })
            }
        }
    }

    @Test fun dPadReachesEveryHeaderButtonAndReturns() {
        for (header in headers()) {
            val tiles = grid + header
            val rects = tiles.map { floatArrayOf(it.x, it.y, it.w, it.h) }
            var at = 0
            at = neighbor(rects, at, Action.UP)
            assertSame(header.first(), tiles[at])
            for (next in header.drop(1)) { at = neighbor(rects, at, Action.RIGHT); assertSame(next, tiles[at]) }
            for (button in header) assertTrue(neighbor(rects, tiles.indexOf(button), Action.DOWN) < 5)
            for (i in 0 until 5) assertTrue(tiles[neighbor(rects, i, Action.UP)] in header)
        }
    }
}
