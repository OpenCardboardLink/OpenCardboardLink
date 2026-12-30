package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs

class WorkspaceTest {
    private fun overlap(a: Placement, b: Placement) = abs(wrap(a.yaw - b.yaw)) < (a.shape.arc + b.shape.arc) / 2 - 1e-3f

    @Test fun windowsStandSideBySideAroundTheCenter() {
        val one = Placement()
        arrange(listOf(one), one)
        assertEquals(0f, one.yaw, 1e-4f)
        val two = Placement()
        arrange(listOf(one, two), two)
        assertEquals(-one.yaw, two.yaw, 1e-4f)
        assertTrue(one.yaw < 0f)
        assertFalse(overlap(one, two))
        two.rotate(true)
        arrange(listOf(one, two))
        assertFalse(overlap(one, two))
    }

    @Test fun aDraggedWindowStaysAndNewOnesFindAFreeSpot() {
        val all = arrayListOf(Placement(), Placement())
        arrange(all)
        all[0].drag(0.1f, 0.4f)
        val before = all.map { it.yaw }
        val added = Placement()
        all.add(added)
        arrange(all, added, around = 0.1f)
        assertEquals(before, all.take(2).map { it.yaw })
        assertFalse(overlap(added, all[0]))
        assertFalse(overlap(added, all[1]))
        val behind = Placement()
        all.add(behind)
        arrange(all, behind, around = 3f)
        assertEquals(3f, behind.yaw, 1e-4f)
    }

    @Test fun draggingWrapsAroundAndStaysAboveTheBar() {
        val window = Placement()
        window.drag(PI.toFloat() + 0.5f, -5f)
        assertEquals(-PI.toFloat() + 0.5f, window.yaw, 1e-4f)
        assertEquals(-0.7f, window.y - window.shape.height / 2, 1e-4f)
        assertNotNull(window.hit(PI.toFloat() + 0.45f, window.y))
        window.drag(0f, 9f)
        assertEquals(1.5f, window.y, 1e-4f)
    }

    @Test fun hitsMatchWhereTheWindowIsDrawn() {
        val window = Placement()
        window.drag(1f, 0.5f)
        val (u, v) = window.hit(1f + window.shape.arc / 4, 0.5f + window.shape.height / 4)!!
        assertEquals(0.75f, u, 1e-4f)
        assertEquals(0.25f, v, 1e-4f)
        assertNull(window.hit(0f, 0.5f))
        assertNull(window.hit(1f, window.titleY))
        assertNotNull(window.hitTitle(1f, window.titleY))
        assertEquals(1f to 0f, window.nearest(2f, 3f))
    }

    @Test fun cursorAndAimAgree() {
        val cursor = Cursor()
        cursor.set(-2f, 0.8f)
        val (yaw, y) = aim(cursor.direction())
        assertEquals(-2f, yaw, 1e-4f)
        assertEquals(0.8f, y, 1e-4f)
        cursor.stick(0f, -1f) // up
        cursor.move(0.5f)
        assertEquals(1.5f, cursor.y, 1e-3f)
        cursor.stick(0.1f, 0f)
        assertFalse(cursor.moving)
        aim(floatArrayOf(0f, 1f, 0f)) // straight up must not divide by zero
    }

    @Test fun gatheringBringsDraggedWindowsIntoARowAhead() {
        val all = List(3) { Placement() }
        arrange(all)
        all[0].drag(-3f, 1.4f)
        gather(all, 3f)
        assertEquals("it starts where it was", -3f, all[0].yaw, 1e-4f)
        assertEquals(1.4f, all[0].y, 1e-4f)
        var last = all[0].yaw
        repeat(60) {
            all.forEach { it.update(1 / 60f) }
            assertTrue("no jumps, and the short way around", abs(wrap(all[0].yaw - last)) < 0.05f)
            last = all[0].yaw
        }
        assertFalse(all[0].update(1 / 60f))
        assertEquals(3f, all[1].yaw, 1e-4f)
        assertTrue(all.none { it.moved })
        assertEquals(all[1].y, all[0].y, 0f)
        for (i in 0..1) assertFalse(overlap(all[i], all[i + 1]))
        val added = Placement()
        arrange(all + added, added, center = 3f)
        assertEquals("the row stays around the same place", 3f, wrap((wrap(all[1].yaw - 3f) + wrap(all[2].yaw - 3f)) / 2 + 3f), 1e-4f)
    }

    @Test fun otherChangesEndAGlideCleanly() {
        fun gliding() = Placement().also { it.drag(2f, 1.2f); gather(listOf(it), 0f); it.update(0.1f) }
        val placed = gliding()
        placed.place(1f)
        assertEquals(1f, placed.yaw, 1e-4f)
        assertEquals("the height arrives too", Placement().y, placed.y, 1e-4f)
        assertFalse(placed.update(0.1f))
        val dragged = gliding()
        dragged.drag(1.5f, 1f)
        assertFalse(dragged.update(0.1f))
        assertEquals(1.5f, dragged.yaw, 1e-4f)
    }

    @Test fun aLandscapeWindowIsHitWhereItIsDrawn() {
        val window = Placement()
        window.rotate(true)
        window.drag(1f, 0.5f)
        val p = window.shape.point(0.9f, 0.2f, 1f)
        val (yaw, y) = aim(floatArrayOf(p[0], p[1] + window.y, p[2]))
        val (u, v) = window.hit(yaw, y)!!
        assertEquals(0.9f, u, 1e-4f)
        assertEquals(0.2f, v, 1e-4f)
    }

    private fun Follower.look(yaw: Float, seconds: Float = 2f, y: Float = 0f) =
        repeat((seconds * 60).toInt()) { update(yaw to y, 1 / 60f) }

    @Test fun theBarRestsWhileYouLookAtItAndFollowsBeyond() {
        val bar = Follower(0.44f)
        bar.look(0.4f)
        assertEquals(0f, bar.yaw, 0f)
        bar.look(0.5f)
        assertEquals("it is centered, not left at the limit", 0.5f, bar.yaw, 0.021f)
        val rested = bar.yaw
        bar.look(0.2f)
        assertEquals(rested, bar.yaw, 0f)
    }

    @Test fun theBarGlidesTheShortWayAround() {
        val bar = Follower(0.44f)
        bar.set(3f)
        assertTrue(bar.update(-3f + 0.3f to 0f, 1 / 60f) > 0f)
        bar.look(-2.7f)
        assertEquals(-2.7f, bar.yaw, 0.021f)
    }

    @Test fun lookingSteeplyUpOrDownLeavesTheBar() {
        val bar = Follower(0.44f)
        val (yaw, y) = aim(floatArrayOf(0.1f, 1f, 0.1f))
        bar.look(yaw, y = y)
        assertEquals(0f, bar.yaw, 0f)
    }

    @Test fun aLargeWindowStaysAboveTheBarAndASmallOneKeepsRoomForItsTitle() {
        for (landscape in listOf(false, true)) {
            val window = Placement()
            window.rotate(landscape)
            window.resize(WindowSize.LARGE)
            assertSame(WindowSize.LARGE.shape(landscape), window.shape)
            assertTrue(window.y - window.shape.height / 2 >= -0.701f)
            window.reset()
            assertTrue(window.y - window.shape.height / 2 >= -0.701f)
        }
        val row = List(3) { Placement().apply { resize(WindowSize.SMALL) } }
        arrange(row)
        assertTrue(row[1].yaw - row[0].yaw > TITLE_SHAPE.arc)
        assertEquals(row[2].yaw - row[1].yaw, row[1].yaw - row[0].yaw, 1e-4f)
        row[0].drag(0f, 0.5f)
        val added = Placement().apply { resize(WindowSize.LARGE) }
        arrange(row + added, added)
        for (other in row) assertTrue(kotlin.math.abs(wrap(added.yaw - other.yaw)) > (added.arc + other.arc) / 2)
    }

    @Test fun `a window that was not dragged returns to its height after changing its size`() {
        val at = Placement()
        val y = at.y
        for (size in listOf(WindowSize.LARGE, WindowSize.SMALL, WindowSize.NORMAL)) at.resize(size)
        assertEquals(y, at.y, 0.001f)
    }
}
