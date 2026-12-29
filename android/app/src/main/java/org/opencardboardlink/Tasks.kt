package org.opencardboardlink

/** Decides which Android tasks need a VR window. No Android dependencies, so it is unit tested. */
object Tasks {
    /** The app whose window has the keyboard focus, from `dumpsys window windows`, or null. */
    fun focusedPackage(dump: String): String? =
        Regex("mCurrentFocus=Window\\{\\S+ (?:\\S+ )*?([\\w.]+)/").find(dump)?.groupValues?.get(1)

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
