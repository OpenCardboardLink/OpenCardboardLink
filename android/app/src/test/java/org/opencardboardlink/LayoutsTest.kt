package org.opencardboardlink

import kotlin.math.PI
import org.junit.Assert.*
import org.junit.Test

class LayoutsTest {
    private fun window(pkg: String, yaw: Float = 0.5f) = SavedWindow(pkg, "$pkg/$pkg.Main", false, true, yaw, 0.25f)
    private fun session(vararg pkgs: String) = Session(pkgs.map { window(it) }, pkgs.firstOrNull() ?: "")
    private var stored: String? = null
    private fun book() = LayoutBook(stored) { stored = it }
    private fun LayoutBook.keep(open: Session, sizes: Map<String, WindowSize> = emptyMap(), center: Float = 0f) =
        save(open, sizes, center) { it.uppercase() }

    @Test fun survivesSaving() {
        val first = book().keep(session("a", "b"), mapOf("b" to WindowSize.LARGE, "a" to WindowSize.NORMAL, "z" to WindowSize.SMALL))!!
        assertEquals("A and B", first.name)
        assertEquals(mapOf("b" to WindowSize.LARGE), first.sizes)
        assertEquals(WindowSize.NORMAL, first.size("a"))
        val second = book().keep(session("c"))!!
        assertEquals(listOf(second, first), book().all)
        book().delete(first)
        assertEquals(listOf(second), book().all)
        book().delete(second)
        assertEquals(emptyList<Layout>(), book().all)
    }

    @Test fun placesCountFromTheRow() {
        val saved = book().keep(Session(listOf(window("a", 3f))), center = -3f)!!
        assertEquals((6 - 2 * PI).toFloat(), saved.session.windows[0].yaw, 1e-5f)
    }

    @Test fun savesNothingTwiceAndNoEmptyOnes() {
        val book = book()
        assertNull(book.keep(Session(emptyList())))
        val first = book.keep(session("a"))
        assertSame(first, book.keep(session("a")))
        assertEquals("A (2)", book.keep(session("a"), mapOf("a" to WindowSize.SMALL))!!.name)
        assertEquals(2, book.all.size)
    }

    @Test fun stopsAtTheLimit() {
        val book = book()
        for (i in 1..MAX_LAYOUTS) assertNotNull(book.keep(session("p$i")))
        assertTrue(book.full)
        assertNull(book.keep(session("more")))
        assertNotNull(book.keep(session("p1"))) // is there already
        assertEquals(MAX_LAYOUTS, book().all.size)
    }

    @Test fun namesComeFromTheApps() {
        assertEquals("Maps", layoutName(listOf("Maps"), emptyList()))
        assertEquals("Maps (3)", layoutName(listOf("Maps"), listOf("Maps", "Maps (2)")))
        assertEquals("Maps, Clock and 2 more", layoutName(listOf("Maps", "Clock", "Mail", "Notes"), emptyList()))
        assertEquals("a b and App", layoutName(listOf("a\n\nb", ""), emptyList()))
    }

    @Test fun longestNamesSurvive() {
        val long = session("a", "b", "c")
        repeat(3) { i -> book().save(long.copy(front = long.windows[i].pkg), emptyMap(), 0f) { "W".repeat(500) } }
        assertEquals(3, book().all.size)
        assertEquals(book().all, decodeLayouts(encodeLayouts(book().all)))
    }

    @Test fun leavesOutWhatIsBroken() {
        for (text in listOf(null, "", "layouts 2", "x".repeat(200_000), "\n\n\n\n")) assertEquals(emptyList<Layout>(), decodeLayouts(text))
        val good = "Good\na 125 b\n1 a -\na a/M 0 0 0.0 0.0 1"
        val read = decodeLayouts(listOf("layouts 1", "", "Only a name", "No windows\n-\n1 - -", "\n-\n1 - -\na a/M 0 0 0.0 0.0 0",
            "Bad\n-\n1 - -\na a/M 0 0 NaN 0.0 0", good, good).joinToString("\n\n"))
        assertEquals(listOf("Good"), read.map { it.name })
        assertEquals(WindowSize.LARGE, read[0].size("a"))
        assertEquals(0, read[0].session.windows[0].fails)
        assertEquals(WindowSize.NORMAL, decodeLayouts("layouts 1\n\nN\na 9999\n1 - -\na a/M 0 0 0.0 0.0 0")[0].size("a"))
    }

    @Test fun plansWhatToCloseMoveAndOpen() {
        val layout = book().keep(session("a", "b", "gone"))!!
        val launchable = mapOf("a" to listOf("a/a.Main"), "b" to listOf("b/b.New"), "x" to listOf("x/x.Main"))
        val plan = planLayout(layout, launchable, listOf("x", "a"))
        assertEquals(listOf("x"), plan.close)
        assertEquals(listOf("a"), plan.move.map { it.pkg })
        assertEquals(listOf("b/b.New"), plan.open.map { it.component })
        assertEquals(1, plan.missing)
        assertTrue(plan.possible)
        assertFalse(planLayout(layout, emptyMap(), listOf("x")).possible)
    }

    @Test fun aFullLayoutReplacesOtherWindows() {
        val pkgs = ('a'..'f').map { it.toString() }
        val layout = book().keep(session(*pkgs.toTypedArray()))!!
        val plan = planLayout(layout, pkgs.associateWith { listOf("$it/$it.Main") }, listOf("u", "v", "w", "x", "y", "a"))
        assertEquals(5, plan.close.size)
        assertEquals(5, plan.open.size)
    }

    @Test fun displaysMatchTheirWindows() {
        for (size in WindowSize.entries) for (landscape in listOf(true, false)) {
            val shape = size.shape(landscape)
            assertSame(shape, size.shape(landscape))
            val width = size.width(landscape)
            val height = size.height(landscape)
            assertEquals(0, width % 4 + height % 4)
            assertTrue(minOf(width, height) * 160 / 240 >= 360) // dp
            // Text is as large as in a window of the normal size.
            val normal = WindowSize.NORMAL
            assertEquals(normal.width(landscape) / normal.shape(landscape).width, width / shape.width, 0.5f)
            assertEquals(normal.height(landscape) / normal.shape(landscape).height, height / shape.height, 0.5f)
            assertTrue(shape.arc < PI / 2)
            assertTrue(size.arc(landscape) >= TITLE_SHAPE.arc)
            // The point in the middle of the right edge lies where a ray to it is said to hit.
            val (x, y, z) = shape.point(0.99f, 0.25f).toList()
            val (u, v) = shape.hit(x, y, z)!!
            assertEquals(0.99f, u, 1e-3f)
            assertEquals(0.25f, v, 1e-3f)
        }
        assertSame(LANDSCAPE_SHAPE, WindowSize.NORMAL.shape(true))
        assertSame(PORTRAIT_SHAPE, WindowSize.NORMAL.shape(false))
    }

    @Test fun sizesGoRound() {
        assertEquals(WindowSize.LARGE, WindowSize.NORMAL.next())
        assertEquals(WindowSize.SMALL, WindowSize.LARGE.next())
        assertEquals(WindowSize.NORMAL, WindowSize.of(null))
        assertEquals(WindowSize.SMALL, WindowSize.of(75))
    }

    @Test fun rowsNameTheirAppsAndCanAllBeReached() {
        val book = book()
        for (name in listOf("a", "b", "c", "d")) book.keep(session(name, "x"))
        var chosen: Layout? = null
        val rows = layoutRows(book.all, { "App $it" }) { chosen = it }
        assertEquals("App d, App x", rows[0].detail)
        rows[2].run()
        assertSame(book.all[2], chosen)
        // With both arrows, the button that saves, and the dock.
        val rects = rows.map { floatArrayOf(it.x, it.y, it.w, it.h) } + listOf(floatArrayOf(20f, 350f, 64f, 150f),
            floatArrayOf(1196f, 350f, 64f, 150f), floatArrayOf(530f, 28f, 260f, 72f)) + (0..7).map { floatArrayOf(236f + it * 129f, 878f, 125f, 176f) }
        for (from in rects.indices) {
            val reached = linkedSetOf(from)
            do {
                val before = reached.size
                for (at in reached.toList()) for (way in listOf(Action.UP, Action.DOWN, Action.LEFT, Action.RIGHT)) reached += neighbor(rects, at, way)
            } while (reached.size > before)
            assertEquals(rects.indices.toSet(), reached)
        }
    }

    @Test fun saysWhatOpeningCosts() {
        assertEquals("Opens these apps where they were.", layoutNote(LayoutPlan(emptyList(), listOf(window("a")), emptyList(), 0)) { it })
        assertEquals("Opening it closes X, Y.\n1 app cannot be opened now.",
            layoutNote(LayoutPlan(listOf("x", "y"), listOf(window("a")), emptyList(), 1)) { it.uppercase() })
        assertEquals("None of its apps can be opened now.", layoutNote(LayoutPlan(listOf("x"), emptyList(), emptyList(), 2)) { it })
    }
}
