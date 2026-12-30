package org.opencardboardlink

import java.text.Normalizer

/** Search, favorites and recently opened apps for the app grid. No Android dependencies, so it is unit tested. */

enum class AppFilter(val label: String) { ALL("All"), FAVORITES("Favorites"), RECENT("Recent") }

const val APPS_PER_PAGE = 15
/** One page, so the recent apps never need turning. */
const val MAX_RECENT = APPS_PER_PAGE
private const val MAX_FAVORITES = 500 // only a limit for damaged data
private const val MAX_QUERY = 24 // what the search field has room for

/** Letters that Unicode does not take apart into a base letter and an accent. */
private val PLAIN = mapOf('ß' to "ss", 'æ' to "ae", 'œ' to "oe", 'ø' to "o", 'đ' to "d", 'ð' to "d", 'ł' to "l", 'ı' to "i", 'þ' to "th")
private val ACCENTS = Regex("\\p{Mn}+")
private val SPACES = Regex("\\s+")

/** Text as it is compared in a search: without case, accents or extra spaces. */
fun searchable(text: String): String {
    val bare = Normalizer.normalize(text.lowercase(), Normalizer.Form.NFKD).replace(ACCENTS, "")
    return buildString { for (c in bare) append(PLAIN[c] ?: c) }.replace(SPACES, " ").trim()
}

/** How well a label matches: 0 it starts with the query, 1 one of its words does, 2 it contains it. Null if not at all. */
fun searchRank(label: String, query: String): Int? {
    var at = label.indexOf(query)
    if (at < 0) return null
    while (at >= 0) {
        if (at == 0) return 0
        if (!label[at - 1].isLetterOrDigit()) return 1
        at = label.indexOf(query, at + 1)
    }
    return 2
}

/** Reads a saved list of components ("package/class", one per line), without lines that cannot be one. */
fun readComponents(saved: String?, limit: Int): List<String> = saved.orEmpty().lineSequence()
    .filter { line -> line.length in 3..500 && line.count { it == '/' } == 1 && line.first() != '/' && line.last() != '/' &&
        line.none { it.isWhitespace() || it.isISOControl() } }
    .distinct().take(limit).toList()

/**
 * A saved list after apps were installed or removed. An app that cannot be opened now but whose package Android still
 * [known]s, because it is disabled or on a missing SD card, keeps its place. One that only renamed its starting
 * activity, as apps with changeable icons do, is followed to the new name.
 */
fun currentComponents(saved: List<String>, installed: Set<String>, known: (String) -> Boolean): List<String> {
    if (installed.containsAll(saved)) return saved
    val byPackage = installed.groupBy { it.substringBefore('/') }
    return saved.mapNotNull { component ->
        val pkg = component.substringBefore('/')
        if (component in installed) component
        else byPackage[pkg]?.let { it.singleOrNull() ?: component } ?: component.takeIf { known(pkg) }
    }.distinct()
}

/**
 * What the app grid shows. Used on the main thread only.
 *
 * The saved favorites and recent apps are given back as [save] last got them, or null.
 */
class Library<T>(
    private val component: (T) -> String,
    private val label: (T) -> String,
    favorites: String?,
    recent: String?,
    private val save: (favorites: String, recent: String) -> Unit,
) {
    private var favorites = readComponents(favorites, MAX_FAVORITES)
    private var recent = readComponents(recent, MAX_RECENT)
    private var apps = listOf<T>()
    private var names = listOf<String>() // of the apps, as compared in a search

    var filter = AppFilter.ALL
        private set
    /** The search field takes the place of the filters. It searches all apps. */
    var searching = false
        private set
    var query = ""
        private set
    /** Selecting an app changes whether it is a favorite, instead of opening it. */
    var editing = false
        private set
    /** The apps on all pages. An app that stops being a favorite stays until the list is built again, so it can be undone. */
    var shown = listOf<T>()
        private set
    var page = 0
        private set
    val pages get() = maxOf(1, (shown.size + APPS_PER_PAGE - 1) / APPS_PER_PAGE)
    val onPage get() = shown.drop(page * APPS_PER_PAGE).take(APPS_PER_PAGE)

    fun isFavorite(app: T) = component(app) in favorites

    /** Takes the installed [found] apps, in the order to show them. [known] is asked about packages without one. */
    fun load(found: List<T>, known: (String) -> Boolean) {
        apps = found
        names = found.map { searchable(label(it)) }
        val installed = found.mapTo(HashSet()) { component(it) }
        change(currentComponents(favorites, installed, known), currentComponents(recent, installed, known))
        refresh()
    }

    /** The grid is opened from another page: the last filter if it has any apps, from its first page. */
    fun open() {
        editing = false
        show(filter)
        if (shown.isEmpty()) show(AppFilter.ALL)
    }

    /** Shows a filter's first page, and ends a search. */
    fun show(next: AppFilter) {
        filter = next
        searching = false
        query = ""
        list()
    }

    fun startSearch() {
        if (searching) return
        searching = true
        list()
    }

    fun type(c: Char) {
        if (query.length >= MAX_QUERY || c == ' ' && (query.isEmpty() || query.last() == ' ')) return
        query += c
        list()
    }

    fun delete() {
        if (query.isEmpty()) return
        query = query.dropLast(1)
        list()
    }

    /** Turns the page, if there is one that way. */
    fun turn(by: Int): Boolean {
        if (page + by !in 0 until pages) return false
        page += by
        return true
    }

    /** Starts or ends editing the favorites. From the favorites themselves it goes to all apps, to have some to add. */
    fun edit() {
        editing = !editing
        if (editing && !searching && filter == AppFilter.FAVORITES) show(AppFilter.ALL)
    }

    /** Adds or removes a favorite. Returns whether it is one now. */
    fun toggle(app: T): Boolean {
        val id = component(app)
        val on = id !in favorites
        change(if (on) (favorites + id).takeLast(MAX_FAVORITES) else favorites - id, recent)
        return on
    }

    /** An app was opened, so it becomes the most recent. */
    fun opened(app: T) {
        val id = component(app)
        change(favorites, (listOf(id) + (recent - id)).take(MAX_RECENT))
        if (filter == AppFilter.RECENT) refresh()
    }

    /** Back: ends editing, then the search. Returns false if there is neither, so the grid closes. */
    fun back(): Boolean {
        if (editing) editing = false
        else if (searching) show(filter)
        else return false
        return true
    }

    /** Forgets favorites and recent apps. */
    fun reset() {
        change(emptyList(), emptyList())
        editing = false
        show(AppFilter.ALL)
    }

    private fun change(newFavorites: List<String>, newRecent: List<String>) {
        if (newFavorites == favorites && newRecent == recent) return
        favorites = newFavorites
        recent = newRecent
        save(favorites.joinToString("\n"), recent.joinToString("\n"))
    }

    private fun list() { page = 0; refresh() }

    private fun refresh() {
        val wanted = searchable(query)
        shown = when {
            searching && wanted.isEmpty() -> apps
            searching -> apps.indices.mapNotNull { i -> searchRank(names[i], wanted)?.let { it to apps[i] } }
                .sortedBy { it.first }.map { it.second } // keeps the order among equals
            filter == AppFilter.FAVORITES -> favorites.toSet().let { ids -> apps.filter { component(it) in ids } }
            filter == AppFilter.RECENT -> apps.associateBy(component).let { byId -> recent.mapNotNull { byId[it] } }
            else -> apps
        }
        page = page.coerceIn(0, pages - 1)
    }

    /** The right end of the header. It must stay short, as the buttons leave little room. */
    fun status() = when {
        editing -> "Select apps"
        searching && query.isNotBlank() -> "${shown.size} found"
        else -> if (shown.size == 1) "1 app" else "${shown.size} apps"
    }

    /** What to say in an empty grid, or "". */
    fun emptyText() = when {
        shown.isNotEmpty() -> ""
        apps.isEmpty() -> "No apps found"
        searching -> "No app matches"
        filter == AppFilter.FAVORITES -> "No favorites yet\nSelect Edit favorites, then the apps to add"
        else -> "Apps you open will appear here"
    }

    /**
     * The buttons between the title and the status. [type] opens the keyboard for the search field, and [changed]
     * shows the grid again.
     */
    fun header(type: () -> Unit, changed: () -> Unit): List<Tile> {
        fun button(x: Float, w: Float, label: String, active: Boolean = false, run: () -> Unit) =
            Tile(x, 28f, w, 72f, label, kind = Tile.Kind.BUTTON, active = active, run = run)
        val tiles = ArrayList<Tile>()
        if (searching) {
            tiles.add(button(190f, 420f, query.ifEmpty { "Type a name" }, true, type))
            tiles.add(button(620f, 154f, "Cancel") { show(filter); changed() })
        } else {
            fun filter(x: Float, w: Float, to: AppFilter) =
                tiles.add(button(x, w, to.label, filter == to) { show(to); changed() })
            filter(190f, 90f, AppFilter.ALL)
            filter(290f, 180f, AppFilter.FAVORITES)
            filter(480f, 140f, AppFilter.RECENT)
            tiles.add(button(630f, 144f, "Search") { startSearch(); type() })
        }
        tiles.add(button(794f, 260f, "Edit favorites", editing) { edit(); changed() })
        return tiles
    }
}
