package org.opencardboardlink

/** The browser's bookmarks and history without Android dependencies, so they are unit tested. */

const val MAX_BOOKMARKS = 60
const val MAX_HISTORY = 40
private const val MAX_URL = 2048
private const val MAX_TITLE = 100

class SavedPage(val url: String, val title: String)

/**
 * The site part of a web address, or null when the address may not be saved: anything but http and https,
 * very long ones, and ones with a user name or password in them.
 */
fun siteOf(url: String): String? {
    if (url.length > MAX_URL || url.any { it <= ' ' || it.isISOControl() || it.category == CharCategory.FORMAT }) return null
    val start = listOf("https://", "http://").firstOrNull { url.startsWith(it, ignoreCase = true) } ?: return null
    val site = url.substring(start.length).takeWhile { it !in "/?#\\" }
    return site.takeIf { it.isNotEmpty() && '@' !in it }
}

/** A title chosen by a web page as one short line, without characters that hide or reorder text. */
fun pageTitle(title: String?): String {
    val clean = title.orEmpty().take(1000).map { if (it.isWhitespace() || it.isISOControl()) ' ' else it }
        .filter { it.category != CharCategory.FORMAT }.joinToString("")
        .replace(Regex(" +"), " ").trim()
    if (clean.length <= MAX_TITLE) return clean
    // Do not cut a character that takes two Chars in half.
    return clean.take(if (clean[MAX_TITLE - 1].isHighSurrogate()) MAX_TITLE - 1 else MAX_TITLE).trim()
}

/** Bookmarks in the order they were added, and history with the newest first. Main thread only. */
class Pages {
    private val marked = ArrayList<SavedPage>()
    private val visited = ArrayList<SavedPage>()
    val bookmarks: List<SavedPage> get() = marked
    val history: List<SavedPage> get() = visited

    fun isBookmarked(url: String?) = marked.any { it.url == url }

    /** False when the page cannot be saved or the list is full. */
    fun addBookmark(url: String, title: String?): Boolean {
        if (isBookmarked(url)) return true
        val site = siteOf(url)
        if (site == null || marked.size >= MAX_BOOKMARKS) return false
        marked.add(SavedPage(url, pageTitle(title).ifEmpty { site }))
        return true
    }

    fun removeBookmark(url: String) { marked.removeAll { it.url == url } }

    /** Puts a page on top of the history. Its title usually follows later, in [retitle]. */
    fun visit(url: String): Boolean {
        val site = siteOf(url) ?: return false
        val old = visited.firstOrNull { it.url == url }
        if (old != null) visited.remove(old)
        visited.add(0, old ?: SavedPage(url, site))
        while (visited.size > MAX_HISTORY) visited.removeAt(visited.size - 1)
        return true
    }

    /** False when nothing changed. */
    fun retitle(url: String, title: String?): Boolean {
        val clean = pageTitle(title)
        val at = visited.indexOfFirst { it.url == url }
        if (at < 0 || clean.isEmpty() || visited[at].title == clean) return false
        visited[at] = SavedPage(url, clean)
        return true
    }

    fun clearHistory() = visited.clear()

    /** One page per line: B or H, address, title, separated by tabs, which neither can contain. */
    fun encode() = buildString {
        for ((kind, list) in listOf("B" to marked, "H" to visited))
            for (page in list) append(kind).append('\t').append(page.url).append('\t').append(page.title).append('\n')
    }

    companion object {
        /** Skips lines that make no sense, such as from a damaged file. */
        fun decode(text: String): Pages {
            val pages = Pages()
            for (line in text.lineSequence()) {
                val parts = line.split('\t')
                if (parts.size != 3) continue
                val (kind, url, title) = parts
                val site = siteOf(url) ?: continue
                if (kind == "B") pages.addBookmark(url, title)
                else if (kind == "H" && pages.visited.size < MAX_HISTORY && pages.visited.none { it.url == url })
                    pages.visited.add(SavedPage(url, pageTitle(title).ifEmpty { site }))
            }
            return pages
        }
    }
}
