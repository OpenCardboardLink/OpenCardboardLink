package org.opencardboardlink

/** What the helper lays over a window so that it does not get the keys. The names are those of activities. */
enum class Cover(val activity: String) {
    CLEAR("org.opencardboardlink.ClearCover"), OPAQUE("org.opencardboardlink.OpaqueCover")
}

/** Decides which Android tasks need a VR window. No Android dependencies, so it is unit tested. */
object Tasks {
    /** The app whose window has the keyboard focus, from `dumpsys window windows`, or null. */
    fun focusedPackage(dump: String): String? =
        Regex("mCurrentFocus=Window\\{\\S+ (?:\\S+ )*?([\\w.]+)/").find(dump)?.groupValues?.get(1)

    /**
     * The covers needed, by display, for keys to reach [target]. Before Android 8 they go to the lowest display with
     * a window that takes keys. Android also passes over a display whose windows are all below the focused app, but
     * there is only one focused app. So one invisible cover can be used, and any other must hide its window.
     */
    fun covers(displays: Collection<Int>, target: Int): Map<Int, Cover> =
        displays.filter { it < target }.sorted()
            .mapIndexed { i, display -> display to if (i == 0) Cover.CLEAR else Cover.OPAQUE }.toMap()

    private const val HOME_STACK = 0 // the launcher and the recent apps screen

    /**
     * Tasks that should get a window of their own: those that are new, and older ones that now cover VR on the
     * phone's screen.
     *
     * @param running package of each task that has an activity, by task id
     * @param stacks task ids by stack id, each from bottom to top
     * @param known tasks that already have a window, or are about to
     * @param before tasks that were there before the first window opened
     */
    fun wanted(running: Map<Int, String>, stacks: Map<Int, List<Int>>, known: Set<Int>, before: Set<Int>, vr: String): List<Int> =
        stacks.filterKeys { it != HOME_STACK }.values.flatMap { tasks ->
            val vrAt = tasks.indexOfFirst { running[it] == vr }
            tasks.filterIndexed { i, task ->
                val name = running[task]
                name != null && name != vr && task !in known && (task !in before || (vrAt >= 0 && i > vrAt))
            }
        }.distinct()
}
