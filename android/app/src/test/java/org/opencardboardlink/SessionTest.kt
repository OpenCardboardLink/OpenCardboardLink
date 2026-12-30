package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class SessionTest {
    private fun window(pkg: String, dragged: Boolean = false, fails: Int = 0) =
        SavedWindow(pkg, "$pkg/$pkg.Main", false, dragged, 0.5f, 0.2f, fails)

    private val two = Session(listOf(window("a"), window("b", dragged = true)), "a")
    private var stored: String? = null
    private var writes = 0
    private fun keeper(session: Session? = null): SessionKeeper {
        if (session != null) stored = encodeSession(session)
        return SessionKeeper(stored) { stored = it; writes++ }
    }
    private fun SessionKeeper.step(seconds: Float = 0.1f) = update(seconds, helper = true, canOpen = true)
    private fun Reopen.pkg() = (this as Reopen.Open).window.pkg

    @Test fun survivesSaving() {
        val adopted = SavedWindow("c", "", true, true, -3f, 1.25f, 1)
        val session = Session(two.windows + adopted, "c", "b")
        assertEquals(session, decodeSession(encodeSession(session)))
        assertEquals(two, decodeSession(encodeSession(two)))
    }

    @Test fun rejectsWhatIsNotASession() {
        for (text in listOf(null, "", "1", "\n\n", "1 - -", "2 - -\na a/M 0 0 0.0 0.0 0", "x".repeat(9000)))
            assertNull(text, decodeSession(text))
    }

    @Test fun leavesOutBrokenWindows() {
        val bad = listOf("", "a", "a a/M 0 0 NaN 0.0 0", "a a/M 0 0 0.0 Infinity 0", "a a/M 2 0 0.0 0.0 0", "a b/M 0 0 0.0 0.0 0",
            "a a/ 0 0 0.0 0.0 0", "a a 0 0 0.0 0.0 0", "a a/M 0 0 0.0 0.0 -1", "a a/M 0 0 0.0 0.0 99", "- - 0 0 0.0 0.0 0",
            "a a/M 0 0 0.0 0.0 0 0", "a a/${"M".repeat(600)} 0 0 0.0 0.0 0")
        for (line in bad) assertNull(line, decodeSession("1 a -\n$line"))
        val read = decodeSession((listOf("1 a a") + bad + "b b/M 1 0 0.0 99.0 0").joinToString("\n"))!!
        assertEquals(listOf("b"), read.windows.map { it.pkg })
        assertEquals(3f, read.windows[0].y, 0f)
        assertEquals("", read.front + read.trying)
    }

    @Test fun limitsWindowsAndDuplicates() {
        val many = Session((listOf("a", "a") + ('b'..'z').map { it.toString() }).map { window(it) })
        assertEquals(listOf("a", "b", "c", "d", "e", "f"), decodeSession(encodeSession(many))!!.windows.map { it.pkg })
    }

    @Test fun prefersAnAppsOwnWindowOverAnAdoptedOne() {
        val adopted = window("a").copy(component = "")
        assertEquals(listOf(window("a"), window("b")), sessionOf(listOf(adopted, window("b"), window("a")), "b").windows)
        assertEquals(listOf(adopted), sessionOf(listOf(adopted, adopted), "a").windows)
    }

    @Test fun reopensOnlyWhatCanBeStarted() {
        val session = Session(listOf(window("gone"), window("renamed"), window("adopted").copy(component = ""), window("open"), window("a")))
        val launchable = mapOf("renamed" to listOf("renamed/New"), "adopted" to listOf("adopted/One", "adopted/Two"),
            "open" to listOf("open/open.Main"), "a" to listOf("a/Other", "a/a.Main"))
        fun starts(room: Int) = reopenable(session, launchable, setOf("open"), room).map { it.component }
        assertEquals(listOf("renamed/New", "adopted/One", "a/a.Main"), starts(6))
        assertEquals(listOf("renamed/New"), starts(1))
        assertEquals(emptyList<String>(), starts(-1))
    }

    @Test fun savesOnceAfterChangesRest() {
        val keeper = keeper()
        assertFalse(keeper.due(5f))
        keeper.changed()
        assertFalse(keeper.due(0.9f))
        keeper.changed()
        assertFalse(keeper.due(0.9f))
        assertTrue(keeper.due(0.2f))
        keeper.flush(two)
        assertFalse(keeper.due(5f))
        keeper.flush(two)
        assertEquals(1, writes)
        assertEquals(two, keeper().offered)
    }

    @Test fun offersNothingAfterANormalExitOrWithNothingOpen() {
        val left = keeper(two)
        left.changed()
        left.end()
        left.flush(two) // the windows are still there while VR closes
        left.lost(two)
        assertNull(stored)
        assertNull(keeper().offered)
        val empty = keeper(two)
        empty.moveOn()
        empty.changed()
        empty.flush(Session(emptyList()))
        assertNull(stored)
    }

    @Test fun keepsAnUnansweredOffer() {
        assertEquals(two, keeper(two).offered)
        assertEquals(two, keeper().offered)
        keeper().discard()
        assertNull(keeper().offered)
    }

    @Test fun aWindowThatOpensByItselfDoesNotReplaceTheOffer() {
        val call = Session(listOf(window("call")), "call")
        val keeper = keeper(two)
        keeper.changed()
        assertFalse(keeper.due(5f))
        keeper.flush(call)
        keeper.lost(call)
        assertEquals(two, keeper.offered)
        assertEquals(two, keeper().offered)
        keeper.moveOn() // the user opened an app
        assertTrue(keeper.due(5f))
        keeper.flush(call)
        assertEquals(call, keeper().offered)
    }

    @Test fun keepsWaitingIfTheHelperStopsBeforeTheFirstWindow() {
        val keeper = keeper(two)
        keeper.reopen(two.windows)
        assertSame(Reopen.Ask, keeper.update(1f, helper = true, canOpen = false))
        keeper.lost(Session(listOf(window("call"))))
        assertTrue(keeper.reopening)
        assertSame(Reopen.Wait, keeper.update(1f, helper = false, canOpen = true))
        assertEquals("a", keeper.step().pkg())
    }

    @Test fun removesASessionItCannotRead() {
        stored = "nonsense"
        assertNull(keeper().offered)
        assertNull(stored)
    }

    @Test fun reopensOneAtATime() {
        val keeper = keeper(two)
        keeper.reopen(two.windows)
        assertTrue(keeper.placed)
        assertEquals("a", keeper.step().pkg())
        assertSame(Reopen.Wait, keeper.step(5f))
        keeper.opened("b") // not its turn
        assertSame(Reopen.Wait, keeper.step(5f))
        keeper.opened("a")
        assertSame(Reopen.Wait, keeper.step(1f))
        assertEquals("b", keeper.step(1.5f).pkg())
        keeper.opened("b")
        val done = keeper.step(3f) as Reopen.Done
        assertEquals(2 to "a", done.opened to done.front)
        assertFalse(keeper.reopening)
        assertTrue(keeper.due(2f)) // the windows are saved as they are now
    }

    @Test fun waitsForTheHelperThenAsksOnceForCapture() {
        val keeper = keeper(two)
        keeper.reopen(two.windows)
        assertSame(Reopen.Wait, keeper.update(30f, helper = false, canOpen = false))
        assertSame(Reopen.Ask, keeper.update(1f, helper = true, canOpen = false))
        assertSame(Reopen.Wait, keeper.update(500f, helper = true, canOpen = false))
        assertEquals("a", keeper.step().pkg())
    }

    @Test fun offersAgainWithoutHelperOrCapture() {
        val alone = keeper(two)
        alone.reopen(two.windows)
        assertSame(Reopen.GiveUp, alone.update(61f, helper = false, canOpen = true))
        assertEquals(two, alone.offered)
        val denied = keeper(two)
        denied.reopen(two.windows)
        assertSame(Reopen.Ask, denied.update(1f, helper = true, canOpen = false))
        denied.cancel()
        assertFalse(denied.reopening)
        assertEquals(two, denied.offered)
        assertEquals(two, keeper().offered)
    }

    @Test fun skipsAppsThatFailOrTakeTooLong() {
        val keeper = keeper(two)
        keeper.reopen(two.windows)
        keeper.step()
        assertEquals("a", (keeper.step(31f) as Reopen.Drop).window.pkg)
        assertEquals("b", keeper.step().pkg())
        keeper.closed("a") // the dropped window, late
        assertSame(Reopen.Wait, keeper.step())
        keeper.opened("b")
        keeper.closed("b") // it ended right away
        assertEquals(0, (keeper.step() as Reopen.Done).opened)
    }

    @Test fun dropsAWindowThatEndsVrTwice() {
        keeper(two).run { reopen(offered!!.windows); assertEquals("a", step().pkg()) }
        val second = keeper()
        assertEquals(listOf(1, 0), second.offered!!.windows.map { it.fails })
        assertEquals(second.offered, keeper().offered) // starting again without reopening does not count
        second.reopen(second.offered!!.windows)
        second.step()
        val third = keeper().offered!!
        assertEquals(listOf("b"), third.windows.map { it.pkg })
        assertEquals("", third.front)
    }

    @Test fun savesNothingElseWhileReopening() {
        val keeper = keeper(two)
        keeper.reopen(two.windows)
        keeper.step()
        keeper.changed()
        assertFalse(keeper.due(5f))
        keeper.flush(Session(listOf(window("a"))))
        assertEquals(two.windows, decodeSession(stored)!!.windows)
    }

    @Test fun offersTheWindowsAgainWhenTheHelperStops() {
        val keeper = keeper()
        keeper.lost(Session(emptyList()))
        assertNull(keeper.offered)
        keeper.changed() // from removing the windows
        keeper.lost(two)
        assertFalse(keeper.due(5f))
        assertEquals(two, keeper.offered)
        assertEquals(two, keeper().offered)
        keeper.reopen(two.windows)
        keeper.step()
        keeper.lost(Session(listOf(window("a"))))
        assertEquals(listOf("a" to 1, "b" to 0), keeper.offered!!.windows.map { it.pkg to it.fails })
    }

    @Test fun putsWindowsBackAroundTheFront() {
        val dragged = Placement().apply { rotate(true); putBack(window("a", dragged = true), 1f) }
        assertEquals(1.5f, dragged.yaw, 1e-5f)
        assertEquals(0.2f, dragged.y, 1e-5f)
        assertTrue(dragged.moved && dragged.landscape)
        val row = Placement().apply { putBack(window("a"), 0f) }
        assertEquals(0.5f, row.yaw, 1e-5f)
        assertFalse(row.moved)
    }

    @Test fun saysWhatReopeningNeeds() {
        assertTrue("an app was" in reopenNote(1, helper = true, canOpen = true))
        assertTrue("helper" in reopenNote(3, helper = false, canOpen = false))
        assertTrue("screen access" in reopenNote(3, helper = true, canOpen = false))
    }

    @Test fun startsWithThePhoneOnlyWhenAskedAndAllowed() {
        assertEquals(BootStart.NOTHING, bootStart(false, 23, true))
        assertEquals(BootStart.OPEN, bootStart(true, 23, false))
        assertEquals(BootStart.OPEN, bootStart(true, 28, false))
        assertEquals(BootStart.NOTIFY, bootStart(true, 29, false))
        assertEquals(BootStart.OPEN, bootStart(true, 35, true))
    }

    @Test fun aLayoutOpensEachWindowInItsPlace() {
        val row = Session(listOf(window("a"), window("b"), window("c")), "c")
        val keeper = keeper(two)
        keeper.load(row, row.windows.drop(1)) // a is open already
        assertNull(keeper.offered)
        assertTrue(keeper.placed)
        assertTrue(keeper.reopening)
        assertEquals("b", keeper.step().pkg())
        assertEquals("b", decodeSession(stored)!!.trying)
        assertEquals("all of it is saved, in case this ends VR", 3, decodeSession(stored)!!.windows.size)
        keeper.closed("b")
        assertEquals("c", keeper.step().pkg())
        keeper.opened("c")
        assertEquals("c", (keeper.step(3f) as Reopen.Done).front)
        assertFalse(keeper.placed)
    }
}
