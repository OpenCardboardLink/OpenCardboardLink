package org.opencardboardlink

/** Named sets of app windows, and the sizes a window can have. No Android dependencies, so it is unit tested. */

/** An app's display in pixels, when its window has the normal size. */
private const val SHORT_PIXELS = 720
private const val LONG_PIXELS = 1280

/**
 * How large a window is. Its display gets more or fewer pixels in the same measure while its density stays, so text keeps
 * its size and the app shows more or less, as when a window is turned. SMALL leaves 360 dp of width, which phone apps are
 * made for. LARGE needs 1.56 times the memory of NORMAL; anything larger would reach from the bottom bar to far overhead.
 */
enum class WindowSize(val percent: Int, val label: String) {
    SMALL(75, "Small"), NORMAL(100, "Normal"), LARGE(125, "Large");

    // Made once, as the renderer keeps a mesh for each.
    private val landscapeShape = scaled(LANDSCAPE_SHAPE, WIDE_BEND)
    private val portraitShape = scaled(PORTRAIT_SHAPE, WORKSPACE_RADIUS)

    private fun scaled(shape: Curved, bend: Float) = if (percent == 100) shape
        else Curved(shape.radius, shape.width * percent / 100, shape.centerY, shape.height * percent / 100, bend)

    fun shape(landscape: Boolean) = if (landscape) landscapeShape else portraitShape

    /** The width to keep free in a row, in radians. The title above a small portrait window is wider than the window. */
    fun arc(landscape: Boolean) = maxOf(shape(landscape).arc, TITLE_SHAPE.arc)

    fun width(landscape: Boolean) = (if (landscape) LONG_PIXELS else SHORT_PIXELS) * percent / 100
    fun height(landscape: Boolean) = width(!landscape)

    /** The one after this, and after the largest the smallest again. */
    fun next() = entries[(ordinal + 1) % entries.size]

    companion object {
        fun of(percent: Int?) = entries.firstOrNull { it.percent == percent } ?: NORMAL
    }
}

/**
 * A saved set of windows. Their yaws count from the middle of the row, so that it opens in front of the user.
 *
 * @param sizes by package, only those that are not NORMAL
 */
data class Layout(val name: String, val session: Session, val sizes: Map<String, WindowSize>) {
    fun size(pkg: String) = sizes[pkg] ?: WindowSize.NORMAL
}

const val MAX_LAYOUTS = 12
private const val LAYOUTS_VERSION = "layouts 1"
private const val MAX_LAYOUTS_TEXT = 110_000
private const val MAX_LAYOUT_NAME = 64
private const val MAX_LABEL = 20

/** Three lines or more for each layout, with an empty line before it: the name, the sizes, and the windows as in a [Session]. */
fun encodeLayouts(layouts: List<Layout>) = (listOf(LAYOUTS_VERSION) + layouts.map { layout ->
    val sizes = layout.sizes.entries.joinToString(" ") { "${it.key} ${it.value.percent}" }.ifEmpty { "-" }
    "${layout.name}\n$sizes\n${encodeSession(layout.session)}"
}).joinToString("\n\n")

/** Reads what [encodeLayouts] wrote, and leaves out what makes no sense. */
fun decodeLayouts(text: String?): List<Layout> {
    if (text == null || text.length > MAX_LAYOUTS_TEXT) return emptyList()
    val parts = text.split("\n\n")
    if (parts[0] != LAYOUTS_VERSION) return emptyList()
    return parts.drop(1).mapNotNull(::decodeLayout).distinctBy { it.name }.take(MAX_LAYOUTS)
}

private fun decodeLayout(text: String): Layout? {
    val lines = text.split("\n", limit = 3)
    if (lines.size != 3) return null
    val name = plainLine(lines[0], MAX_LAYOUT_NAME).ifEmpty { return null }
    val session = decodeSession(lines[2]) ?: return null
    val sizes = lines[1].split(' ').chunked(2).filter { it.size == 2 }.associate { it[0] to WindowSize.of(it[1].toIntOrNull()) }
    return layoutOf(name, session, sizes)
}

private fun layoutOf(name: String, session: Session, sizes: Map<String, WindowSize>) =
    Layout(name, Session(session.windows.map { it.copy(fails = 0) }, session.front),
        sizes.filter { (pkg, size) -> size != WindowSize.NORMAL && session.windows.any { it.pkg == pkg } })

/** A name from the [labels] of the apps, unlike those already [used]. */
fun layoutName(labels: List<String>, used: Collection<String>): String {
    val apps = labels.map { plainLine(it, MAX_LABEL).ifEmpty { "App" } }
    val name = when (apps.size) {
        0 -> "Empty"
        1 -> apps[0]
        2 -> "${apps[0]} and ${apps[1]}"
        else -> "${apps[0]}, ${apps[1]} and ${apps.size - 2} more"
    }
    return if (name !in used) name else generateSequence(2) { it + 1 }.map { "$name ($it)" }.first { it !in used }
}

/**
 * The saved layouts, the newest first. Main thread only.
 *
 * @param stored what was last given to [write], or null
 */
class LayoutBook(stored: String?, private val write: (String) -> Unit) {
    var all = decodeLayouts(stored)
        private set
    val full get() = all.size >= MAX_LAYOUTS

    /**
     * Saves the open windows. Returns the layout, one that was there if nothing is different, or null if there are no
     * windows or [full] is true.
     *
     * @param open from [sessionOf]
     * @param center the yaw that the row of windows has as its middle
     * @param label the name of an app, by package
     */
    fun save(open: Session, sizes: Map<String, WindowSize>, center: Float, label: (String) -> String): Layout? {
        if (open.windows.isEmpty()) return null
        val turned = open.copy(windows = open.windows.map { it.copy(yaw = wrap(it.yaw - center)) })
        val name = layoutName(turned.windows.map { label(it.pkg) }, all.map { it.name })
        val added = layoutOf(name, turned, sizes)
        all.firstOrNull { it.session == added.session && it.sizes == added.sizes }?.let { return it }
        if (full) return null
        change(listOf(added) + all)
        return added
    }

    fun delete(layout: Layout) = change(all - layout)

    private fun change(to: List<Layout>) { all = to; write(encodeLayouts(to)) }
}

/**
 * What to do to get a layout.
 *
 * @param close packages whose windows are not part of it. Ask before closing them, as that ends their apps.
 * @param move windows that are open already, with their places in the layout
 * @param open windows to open, each with something to start
 * @param missing how many cannot be opened, as their app is gone or is a VR app now
 */
class LayoutPlan(val close: List<String>, val move: List<SavedWindow>, val open: List<SavedWindow>, val missing: Int) {
    /** Without this the layout has nothing to show, so nothing should be closed either. */
    val possible get() = move.isNotEmpty() || open.isNotEmpty()
}

/** @param launchable as for [reopenable] */
fun planLayout(layout: Layout, launchable: Map<String, List<String>>, open: Collection<String>): LayoutPlan {
    val wanted = layout.session.windows
    val move = wanted.filter { it.pkg in open }
    val start = reopenable(layout.session, launchable, open.toSet(), MAX_WINDOWS - move.size)
    return LayoutPlan(open.distinct().filter { pkg -> wanted.none { it.pkg == pkg } }, move, start, wanted.size - move.size - start.size)
}

/** One page of saved layouts, each as a row that says which apps it has. [label] names an app by its package. */
fun layoutRows(onPage: List<Layout>, label: (String) -> String, choose: (Layout) -> Unit): List<Tile> = onPage.mapIndexed { i, layout ->
    Tile(100f, 136f + i * 152f, 1080f, 138f, layout.name, kind = Tile.Kind.ROW) { choose(layout) }
        .also { it.detail = layout.session.windows.joinToString(", ") { window -> plainLine(label(window.pkg), MAX_LABEL) } }
}

/** What opening a layout will do that the user may not expect. */
fun layoutNote(plan: LayoutPlan, label: (String) -> String): String {
    if (!plan.possible) return "None of its apps can be opened now."
    return listOfNotNull(
        if (plan.close.isEmpty()) null else "Opening it closes " + plan.close.joinToString(", ") { plainLine(label(it), MAX_LABEL) } + ".",
        if (plan.missing == 0) null else if (plan.missing == 1) "1 app cannot be opened now." else "${plan.missing} apps cannot be opened now.")
        .joinToString("\n").ifEmpty { "Opens these apps where they were." }
}
