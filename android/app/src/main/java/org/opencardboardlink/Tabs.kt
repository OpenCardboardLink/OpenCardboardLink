package org.opencardboardlink

/** The browser's tabs without Android dependencies, so they are unit tested. */

const val MAX_TABS = 12
/** Tabs whose page stays loaded. A page can take 100 MB and more, so the others load again when they are shown. */
const val MAX_LIVE_TABS = 3
/** The file is far smaller than this unless it is damaged. */
const val MAX_TABS_FILE = 100_000L
private const val TABS_VERSION = "1"
private const val POPUP_GAP_MILLIS = 1000L

/**
 * @param opener the tab whose page opened this one, or 0 if the user did
 * @param url empty for the start page, and for pages whose address may not be saved
 * @param title empty for the start page
 * @param unused whether a page opened it and nothing has been shown in it yet
 */
data class Tab(val id: Int, val opener: Int = 0, val url: String = "", val title: String = "", val unused: Boolean = false)

/** What to do with a page's wish for a new tab. */
enum class NewTab { OPENED, BLOCKED, FULL }

/** The open tabs, of which there is always at least one, and the one that is showing. Main thread only. */
class Tabs {
    private val tabs = ArrayList<Tab>()
    private val recent = ArrayList<Int>() // ids, the one that is showing first
    private var lastId = 0
    private var lastPopup: Long? = null
    private var restoring = false
    val list: List<Tab> get() = tabs
    val current: Tab get() = tabs.first { it.id == recent[0] }
    val full get() = tabs.size >= MAX_TABS
    /**
     * The app ended while it loaded the current tab after a restart, so the page may be why. Show the list of tabs then,
     * and load nothing until the user has chosen a tab.
     */
    var held = false
        private set

    init { add(Tab(++lastId)) }

    private fun add(tab: Tab, at: Int = tabs.size) { tabs.add(at, tab); recent.add(0, tab.id) }

    operator fun get(id: Int): Tab? = tabs.firstOrNull { it.id == id }

    private fun change(id: Int, edit: (Tab) -> Tab): Boolean {
        val at = tabs.indexOfFirst { it.id == id }
        if (at < 0) return false
        val old = tabs[at]
        tabs[at] = edit(old)
        return tabs[at] != old
    }

    /** The user opens a tab with the start page, and it is shown. False when there are too many. */
    fun open(): Boolean {
        if (full) return false
        held = false
        add(Tab(++lastId))
        return true
    }

    /**
     * The page in tab [from] wants a new tab, by a link with a target or window.open. It is shown at once if the user
     * pressed something in the page that is showing. [now] is a monotonic time in milliseconds.
     */
    fun openFrom(from: Int, gesture: Boolean, fullScreen: Boolean, now: Long): NewTab {
        val at = tabs.indexOfFirst { it.id == from }
        if (at < 0 || from != current.id || held || !gesture || fullScreen) return NewTab.BLOCKED
        if (lastPopup.let { it != null && now - it < POPUP_GAP_MILLIS }) return NewTab.BLOCKED // one for each press
        lastPopup = now
        if (full) return NewTab.FULL
        add(Tab(++lastId, from, unused = true), at + 1)
        return NewTab.OPENED
    }

    /** False when the tab is gone. */
    fun show(id: Int): Boolean {
        if (!recent.remove(id)) return false
        recent.add(0, id)
        held = false
        return true
    }

    /** Closes a tab. If it was showing, the one that opened it is next, or else the one that was used last. */
    fun close(id: Int) {
        val tab = get(id) ?: return
        val showing = tab.id == current.id
        tabs.remove(tab)
        recent.remove(id)
        if (showing) held = false
        if (tabs.isEmpty()) add(Tab(++lastId))
        else if (showing && recent.remove(tab.opener)) recent.add(0, tab.opener)
    }

    fun closeAll() {
        tabs.clear()
        recent.clear()
        held = false
        add(Tab(++lastId))
    }

    /** For Back when the page has no history left: returns to the tab that opened this one. False if there is none. */
    fun closeToOpener(): Boolean {
        val tab = current
        if (get(tab.opener) == null) return false
        close(tab.id)
        return true
    }

    /** A tab shows another page. [url] is empty for the start page. Returns whether something changed. */
    fun moved(id: Int, url: String, title: String?): Boolean {
        if (url.isEmpty()) return change(id) { it.copy(url = "", title = "", unused = false) }
        val site = siteOf(url)
        return change(id) {
            // An empty page of a new tab, which its opener may fill or send elsewhere, does not count as used.
            it.copy(url = if (site == null) "" else url, title = pageTitle(title).ifEmpty { site ?: "Page" }, unused = it.unused && !url.startsWith("http"))
        }
    }

    /** False when nothing changed. */
    fun retitle(id: Int, title: String?): Boolean {
        val clean = pageTitle(title)
        return clean.isNotEmpty() && change(id) { if (it.title.isEmpty()) it else it.copy(title = clean) } // the start page has none
    }

    /** Which of the tabs with a [live] WebView to take it from, so that at most [limit] stay. Never the one that is showing. */
    fun toFree(live: Collection<Int>, limit: Int = MAX_LIVE_TABS): List<Int> {
        val keep = recent.filter { it == recent[0] || it in live }.take(maxOf(1, limit))
        return live.filter { it !in keep }
    }

    /** The current tab's saved page is about to load after a restart. Save the tabs before it does. */
    fun restoring() { restoring = true; held = false }

    /** That page has been open for a while, or the user left the browser in the normal way. */
    fun settled(): Boolean = restoring.also { restoring = false }

    /**
     * The version, which tab is showing (-1 for the start page) and whether its page may have ended the app. Then one tab
     * per line: address and title. Separated by tab characters, which neither can contain. Start pages are not saved.
     */
    fun encode(): String {
        val saved = tabs.filter { it.url.isNotEmpty() }
        return "$TABS_VERSION\t${saved.indexOf(current)}\t${if (restoring || held) 1 else 0}\n" +
            saved.joinToString("") { "${it.url}\t${it.title}\n" }
    }

    companion object {
        /** Skips lines that make no sense, such as from a damaged file. */
        fun decode(text: String): Tabs {
            val tabs = Tabs()
            val lines = text.split('\n')
            val head = lines[0].split('\t')
            if (head.size != 3 || head[0] != TABS_VERSION) return tabs
            val showing = head[1].toIntOrNull() ?: -1
            var chosen = 0
            for ((i, line) in lines.drop(1).withIndex()) {
                val parts = line.split('\t')
                if (parts.size != 2 || tabs.tabs.size > MAX_TABS) continue
                val site = siteOf(parts[0])
                if (site == null || isHelperAddress(parts[0])) continue
                val tab = Tab(++tabs.lastId, url = parts[0], title = pageTitle(parts[1]).ifEmpty { site })
                tabs.tabs.add(tab)
                tabs.recent.add(tab.id)
                if (i == showing) chosen = tab.id
            }
            // The first tab is the start page, which is only needed if it was showing.
            if (chosen != 0) {
                tabs.close(tabs.tabs[0].id)
                tabs.show(chosen)
                tabs.held = head[2] == "1"
            }
            while (tabs.tabs.size > MAX_TABS) tabs.close(tabs.tabs.last { it.id != tabs.current.id }.id)
            return tabs
        }
    }
}

/** One line of the list of tabs: pressing it shows the tab [id]. */
data class TabRow(val id: Int, val title: String, val detail: String)

fun tabRow(tab: Tab, showing: Boolean): TabRow {
    val detail = when {
        tab.url.isNotEmpty() -> tab.url
        tab.unused -> "Nothing loaded yet"
        tab.title.isNotEmpty() -> "Has no address that can be saved"
        else -> "Bookmarks and history"
    }
    return TabRow(tab.id, tab.title.ifEmpty { if (tab.unused) "New tab" else "Start page" }, if (showing) "Showing now: $detail" else detail)
}

fun tabsHeading(count: Int) = "Tabs ($count of $MAX_TABS)"

/** What the list says below its heading, or null. */
fun tabsNote(tabs: Tabs) = when {
    tabs.held -> "The browser ended while it loaded \"${tabs.current.title}\". Choose a tab to go on"
    tabs.full -> TABS_FULL
    else -> null
}

const val TABS_FULL = "Close a tab first: $MAX_TABS is the most"
