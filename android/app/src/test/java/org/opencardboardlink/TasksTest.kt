package org.opencardboardlink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TasksTest {
    private val vr = "vr"
    // 1: launcher, 2: an app from before, 3: VR, 10: an app with a window on its own stack
    private val running = mapOf(1 to "launcher", 2 to "old", 3 to vr, 10 to "browser")
    private val stacks = mapOf(0 to listOf(1), 1 to listOf(2, 3), 5 to listOf(10))
    private fun wanted(running: Map<Int, String>, stacks: Map<Int, List<Int>>) =
        Tasks.wanted(running, stacks, known = setOf(10), before = setOf(1, 2, 3), vr = vr)

    @Test fun nothingToDoWhileOnlyKnownTasksRun() = assertEquals(emptyList<Int>(), wanted(running, stacks))

    @Test fun aNewTaskOverVrGetsAWindow() =
        assertEquals(listOf(11), wanted(running + (11 to "browser"), stacks + (1 to listOf(2, 3, 11))))

    @Test fun aNewTaskGetsAWindowEvenBelowVrOrOnAnotherStack() {
        assertEquals(listOf(11), wanted(running + (11 to "browser"), stacks + (1 to listOf(2, 11, 3))))
        assertEquals(listOf(11), wanted(running + (11 to "browser"), stacks + (5 to listOf(10, 11))))
    }

    @Test fun anOldTaskGetsAWindowOnlyWhenItCoversVr() =
        assertEquals(listOf(2), wanted(running, stacks + (1 to listOf(3, 2))))

    @Test fun finishedLauncherAndVrTasksAreIgnored() {
        assertEquals(emptyList<Int>(), wanted(running, stacks + (1 to listOf(2, 3, 12)))) // 12 has no activity left
        assertEquals(emptyList<Int>(), wanted(running + (13 to "recents"), stacks + (0 to listOf(1, 13))))
        assertEquals(emptyList<Int>(), wanted(running + (14 to vr), stacks + (1 to listOf(2, 3, 14))))
    }

    @Test fun findsTheAppThatHasTheKeyboardFocus() {
        fun focused(line: String) = Tasks.focusedPackage("  mLastFocus=Window{1 u0 a.b/a.b.C}\n  $line\n  mFocusedApp=x")
        assertEquals("com.app.one", focused("mCurrentFocus=Window{41f0a2c u0 com.app.one/com.app.one.Main}"))
        assertEquals("com.app", focused("mCurrentFocus=Window{41f0a2c u0 d0 com.app/com.app.Main t12}"))
        assertNull(focused("mCurrentFocus=null"))
        assertNull(focused("mCurrentFocus=Window{41f0a2c u0 PopupWindow:3f2}"))
    }

    @Test fun windowsOnLowerDisplaysAreCoveredAndOnlyOneCoverIsClear() {
        assertEquals(emptyMap<Int, Cover>(), Tasks.covers(listOf(9, 4, 7), target = 4))
        assertEquals(mapOf(4 to Cover.CLEAR), Tasks.covers(listOf(9, 4, 7), target = 7))
        assertEquals(mapOf(4 to Cover.CLEAR, 7 to Cover.OPAQUE), Tasks.covers(listOf(9, 4, 7), target = 9))
    }

    @Test fun coverNamesAreThoseOfTheActivities() =
        assertEquals(listOf(ClearCover::class.java.name, OpaqueCover::class.java.name), Cover.values().map { it.activity })
}
