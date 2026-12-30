package org.opencardboardlink

import java.util.concurrent.atomic.AtomicInteger

/** The browser's ad blocker without Android dependencies, so it is unit tested. */

private const val MAX_AD_HOSTS = 200_000
private const val HASH_START = -0x340d631b7bdddcdbL // 64-bit FNV-1a
private const val HASH_STEP = 0x100000001b3L

/**
 * Hosts of ads and trackers. Only a 64-bit hash of each is kept, so tens of thousands take a few hundred kilobytes
 * and a lookup creates no objects. Never changes, so any thread may use it.
 */
class AdHosts private constructor(private val hashes: LongArray) {
    val size get() = hashes.size

    /** A number for the listed host that is [host] or a parent of it, or 0 if there is none. */
    fun rule(host: String): Long {
        var hash = HASH_START
        for (i in (if (host.endsWith('.')) host.length - 2 else host.length - 1) downTo 0) { // from the end, so parents come first
            val c = host[i]
            if (c == '.' && hashes.binarySearch(hash) >= 0) return hash
            hash = step(hash, c)
        }
        return if (hashes.binarySearch(hash) >= 0) hash else 0
    }

    companion object {
        val NONE = AdHosts(LongArray(0))

        private fun step(hash: Long, c: Char) = (hash xor (if (c in 'A'..'Z') c + 32 else c).code.toLong()) * HASH_STEP

        /** Reads one host per line, also in the form of a hosts file, and skips comments and what is not a host. */
        fun parse(lines: Sequence<String>): AdHosts {
            val hashes = LongArray(MAX_AD_HOSTS)
            var count = 0
            for (line in lines) {
                val words = line.substringBefore('#').trim().split(' ', '\t').filter { it.isNotEmpty() }
                val host = (if (words.size == 2 && words[0] in listOf("0.0.0.0", "127.0.0.1")) words[1] else words.singleOrNull()) ?: continue
                if (!isHostName(host)) continue
                if (count == hashes.size) break
                hashes[count++] = host.reversed().fold(HASH_START, ::step)
            }
            hashes.sort(0, count)
            var kept = 0
            for (i in 0 until count) if (i == 0 || hashes[i] != hashes[i - 1]) hashes[kept++] = hashes[i]
            return AdHosts(hashes.copyOf(kept))
        }

        /** At least two parts, so that a damaged line cannot block all of .com, and no numeric address. */
        private fun isHostName(host: String) = host.length <= 253 && '.' in host && host.substringAfterLast('.').any { it.isLetter() } &&
            host.split('.').all { part -> part.isNotEmpty() && part.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' } }
    }
}

/**
 * Decides what the page that is open may load. Requests are checked on threads of the WebView; everything else is
 * called on the main thread, except [open]. Nothing here waits for a lock.
 */
class AdBlock {
    private class Page(val host: String, val allowed: Boolean) { val blocked = AtomicInteger() }

    /** Set when the list has been read. Until then nothing is blocked. */
    @Volatile var hosts = AdHosts.NONE
    @Volatile private var sites = listOf<String>()
    @Volatile private var page = Page("", false)

    /** How many requests of this page were blocked. */
    val blocked get() = page.blocked.get()
    /** Whether the user allows ads on this page. */
    val allowed get() = page.allowed

    /** The [sites] on which the user allows ads, from [Pages.adSites]. */
    fun allow(sites: List<String>) {
        this.sites = sites.toList()
        page = Page(page.host, adsAllowed(page.host, this.sites))
    }

    /** A page starts to load. */
    fun open(url: String) { val host = webHost(url); page = Page(host, adsAllowed(host, sites)) }

    /** The page that is really showing, which is another one after a redirect or a download. */
    fun showing(url: String) { if (webHost(url) != page.host) open(url) }

    /**
     * Whether [url] is an ad or a tracker here. Not if the user opened a site of the same listed host, which could not
     * work otherwise. [referer] is the address that asks for it, if known: just after a redirect it is right sooner.
     */
    fun isAd(url: String, referer: String? = null): Boolean {
        val page = page
        if (page.allowed) return false
        val rule = hosts.rule(webHost(url))
        if (rule == 0L || rule == hosts.rule(page.host)) return false
        val from = webHost(referer ?: return true)
        return hosts.rule(from) != rule && !adsAllowed(from, sites)
    }

    /**
     * Whether to ask before the page is replaced by [url]. Not while a listed host is open: the user agreed to that one,
     * and ad links often lead through several.
     */
    fun isAdLink(url: String) = hosts.rule(page.host) == 0L && isAd(url)

    fun countBlocked() { page.blocked.incrementAndGet() }
}

/** The type to answer a blocked request with, from what the page [accept]s there and the address. The answer is empty. */
fun blockedType(url: String, accept: String?): String {
    val wanted = accept.orEmpty().substringBefore(',').substringBefore(';').trim().lowercase()
    val file = url.substringBefore('#').substringBefore('?').lowercase()
    return when {
        wanted.startsWith("image/") || listOf(".gif", ".png", ".jpg", ".jpeg", ".webp").any { file.endsWith(it) } -> "image/gif"
        wanted == "text/css" || file.endsWith(".css") -> "text/css"
        wanted == "text/html" -> "text/html"
        file.endsWith(".js") -> "application/javascript"
        else -> "text/plain"
    }
}

/** A transparent image of one pixel, so that no broken image is drawn. */
val EMPTY_GIF = byteArrayOf(71, 73, 70, 56, 57, 97, 1, 0, 1, 0, -128, 0, 0, 0, 0, 0, 0, 0, 0, 33, -7, 4, 1, 0, 0, 0, 0,
    44, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 68, 1, 0, 59)

/** Takes away the boxes that common ad scripts would have filled. Only names that nothing but ads use. */
const val HIDE_AD_BOXES = """(function() {
    if (window.oclAdBoxes || !document.documentElement) return;
    window.oclAdBoxes = true;
    var style = document.createElement('style');
    style.textContent = 'ins.adsbygoogle, amp-ad, div[id^="div-gpt-ad"], div[id^="google_ads_iframe"], ' +
        'iframe[id^="google_ads_iframe"], div[id^="taboola-"], div.OUTBRAIN { display: none !important; }';
    document.documentElement.appendChild(style);
})()"""
