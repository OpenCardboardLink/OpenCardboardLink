package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class SetupTest {
    private val broken = "opening any app in VR is broken"

    @Test fun onlyUidZeroIsRoot() {
        assertTrue(isRootId("uid=0(root) gid=0(root) context=u:r:su:s0\n"))
        assertFalse(isRootId("uid=2000(shell) gid=2000(shell)"))
        assertFalse(isRootId("uid=01"))
        assertFalse(isRootId("Permission denied"))
        assertFalse(isRootId(""))
    }

    @Test fun warnsUntilAppsCanBeOpened() {
        assertTrue(broken in rootMessage(Root.MISSING, false, 23))
        assertTrue(broken in rootMessage(Root.CHECKING, false, 23))
        assertTrue(broken in rootMessage(Root.MISSING, true, 23)) // ADB is not enough before Android 8
        assertFalse(broken in rootMessage(Root.MISSING, true, 26))
        assertFalse(broken in rootMessage(Root.GRANTED, false, 23))
    }

    @Test fun backStopsAtTheFirstStep() {
        assertEquals(SetupStep.CONTROLLER, SetupStep.LAYOUT.previous())
        assertNull(SetupStep.WELCOME.previous())
    }

    @Test fun tilesCoverOnlyTheSamePanelArea() {
        fun tile(x: Float, kind: Tile.Kind = Tile.Kind.BUTTON) = Tile(x, 640f, 300f, 80f, "", kind = kind) {}
        assertTrue(tile(320f).covers(tile(490f)))
        assertFalse(tile(320f).covers(tile(660f)))
        assertFalse(tile(490f, Tile.Kind.DOCK).covers(tile(490f)))
    }
}
