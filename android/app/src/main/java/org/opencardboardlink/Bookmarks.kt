package org.opencardboardlink

import java.util.Locale

/** The browser's bookmarks and history without Android dependencies, so they are unit tested. */

const val MAX_BOOKMARKS = 60
const val MAX_HISTORY = 40
const val MAX_AD_SITES = 100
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

/** The host and port in a web address, read as browsers do. The port is null if it is not given. */
private fun hostAndPort(url: String): Pair<String, Int?> {
    val site = url.substringAfter("://", "").takeWhile { it !in "/?#\\" }.substringAfterLast('@')
    val end = if (site.startsWith("[")) site.indexOf(']') + 1 else site.indexOf(':').let { if (it < 0) site.length else it }
    return site.substring(0, end) to site.substring(end).removePrefix(":").toIntOrNull()
}

/** The host in a web address in lower case, or nothing when there is none. */
fun webHost(url: String) = hostAndPort(url).first.lowercase(Locale.ROOT).removeSuffix(".")

/** Whether [host] is one of [sites] or below one. */
fun adsAllowed(host: String, sites: List<String>) =
    sites.any { host.endsWith(it) && (host.length == it.length || host[host.length - it.length - 1] == '.') }

/** Whether a page wants to reach the [Helper]. It would refuse, but web pages have no business there. */
fun isHelperAddress(url: String) = hostAndPort(url).let { (host, port) -> port == PORT && isLoopback(host) }

/** Whether a host name or address, IPv6 in brackets or not, is this phone itself. Names are not looked up. */
fun isLoopback(host: String): Boolean {
    val name = host.lowercase(Locale.ROOT).removeSurrounding("[", "]").removeSuffix(".")
    if (name == "localhost" || name.endsWith(".localhost")) return true
    if (':' !in name) return isLoopback(ipv4(name) ?: return false)
    // The last 32 bits may be written as an IPv4 address.
    val tail = name.substringAfterLast(':')
    val last = if ('.' in tail) ipv4(tail) ?: return false else null
    val text = if (last == null) name.substringBefore('%')
        else name.dropLast(tail.length) + (last shr 16).toString(16) + ":" + (last and 0xffff).toString(16)
    val halves = text.split("::").map { half -> if (half.isEmpty()) listOf() else half.split(':').map { it.toIntOrNull(16) ?: return false } }
    val groups = if (halves.size == 1) halves[0] else halves[0] + List(maxOf(0, 8 - halves[0].size - halves[1].size)) { 0 } + halves[1]
    if (halves.size > 2 || groups.size != 8 || groups.take(5).any { it != 0 }) return false
    val low = groups[6].toLong() shl 16 or groups[7].toLong()
    return if (groups[5] == 0xffff) isLoopback(low) else groups[5] == 0 && low in 0..1 // ::ffff:127.0.0.1, or :: and ::1
}

/** Linux takes 0.0.0.0 for the phone itself too. */
private fun isLoopback(ipv4: Long) = ipv4 shr 24 == 127L || ipv4 == 0L

/** An IPv4 address in any form that browsers take: 127.0.0.1, 127.1, 0x7f000001, 017700000001. */
private fun ipv4(text: String): Long? {
    val parts = text.split('.').map { part ->
        if (part.isEmpty() || !part.all { it.isLetterOrDigit() }) return null
        val hex = part.startsWith("0x")
        val digits = if (hex) part.drop(2).ifEmpty { "0" } else part
        digits.toLongOrNull(if (hex) 16 else if (part.length > 1 && part[0] == '0') 8 else 10) ?: return null
    }
    if (parts.size > 4 || parts.dropLast(1).any { it > 255 } || parts.last() >= 1L shl 8 * (5 - parts.size)) return null
    return parts.dropLast(1).foldIndexed(parts.last()) { i, sum, part -> sum + (part shl 24 - 8 * i) }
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
    private val withAds = ArrayList<String>()
    /** Hosts where the user allows ads, which also goes for hosts below them. */
    val adSites: List<String> get() = withAds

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

    /** Allows ads on the site of [url], or blocks them there again. False when it cannot be saved or the list is full. */
    fun setAds(url: String, allow: Boolean): Boolean {
        siteOf(url) ?: return false
        val host = webHost(url)
        if (!allow) { withAds.removeAll { adsAllowed(host, listOf(it)) }; return true }
        if (adsAllowed(host, withAds)) return true
        if (host.isEmpty() || withAds.size >= MAX_AD_SITES) return false
        withAds.add(host.removePrefix("www.").takeIf { '.' in it } ?: host) // www.com is a site, com is not
        return true
    }

    /** One page per line: B, H or A (ads allowed, by host), address, title, separated by tabs, which neither can contain. */
    fun encode() = buildString {
        for ((kind, list) in listOf("B" to marked, "H" to visited))
            for (page in list) append(kind).append('\t').append(page.url).append('\t').append(page.title).append('\n')
        for (host in withAds) append("A\thttps://").append(host).append("/\t\n")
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
                else if (kind == "A") pages.setAds(url, true)
                else if (kind == "H" && pages.visited.size < MAX_HISTORY && pages.visited.none { it.url == url })
                    pages.visited.add(SavedPage(url, pageTitle(title).ifEmpty { site }))
            }
            return pages
        }
    }
}
