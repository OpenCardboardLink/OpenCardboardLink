package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AdBlockTest {
    private fun hosts(vararg lines: String) = AdHosts.parse(lines.asSequence())
    private fun blocker(vararg lines: String) = AdBlock().apply { hosts = hosts(*lines) }

    @Test fun aHostCoversEverythingBelowIt() {
        val list = hosts("ads.com", "x.site.org")
        for (host in listOf("ads.com", "a.ads.com", "a.b.ADS.com", "ads.com.", "x.site.org", "y.x.site.org"))
            assertNotEquals(host, 0L, list.rule(host))
        for (host in listOf("com", "badads.com", "ads.com.evil.net", "site.org", "xx.site.org", "", ".", "ads", "1.2.3.4", "[::1]"))
            assertEquals(host, 0L, list.rule(host))
        assertEquals(list.rule("ads.com"), list.rule("a.ads.com"))
        assertEquals(0L, AdHosts.NONE.rule("ads.com"))
    }

    @Test fun listsAreReadTolerantly() {
        val list = hosts("# comment", "", "  a.com  # why", "0.0.0.0 b.com", "127.0.0.1\tc.com\r", "a.com", "0.0.0.0 localhost", "com",
            ".d.com", "d..com", "0.0.0.0", "1.2.3.4", "||e.com^", "f.com/path", "g.com h.com", "\u00e4.com", "x".repeat(300) + ".com")
        assertEquals(3, list.size)
        for (host in listOf("a.com", "b.com", "c.com")) assertNotEquals(host, 0L, list.rule(host))
    }

    @Test fun adsAreBlockedAndCountedPerPage() {
        val ads = blocker("ads.com")
        ads.open("https://news.org/")
        assertTrue(ads.isAd("https://x.ads.com/a.js?u=https://news.org/"))
        assertFalse(ads.isAd("https://news.org/ads.com/a.js"))
        assertFalse(ads.isAd("https://ads.com@news.org/"))
        ads.countBlocked()
        assertEquals(1, ads.blocked)
        ads.showing("https://news.org/next")
        assertEquals(1, ads.blocked)
        ads.showing("https://other.org/")
        assertEquals(0, ads.blocked)
    }

    @Test fun aListedSiteThatTheUserOpensWorks() {
        val ads = blocker("ads.com", "track.net")
        ads.open("https://www.ads.com/login")
        assertFalse(ads.isAd("https://api.ads.com/a.js"))
        assertTrue(ads.isAd("https://track.net/a.js"))
    }

    @Test fun adsCanBeAllowedOnASite() {
        val ads = blocker("ads.com")
        ads.open("https://www.news.org/")
        ads.allow(listOf("news.org"))
        assertTrue(ads.allowed)
        assertFalse(ads.isAd("https://ads.com/a.js"))
        ads.open("https://badnews.org/")
        assertFalse(ads.allowed)
        assertTrue(ads.isAd("https://ads.com/a.js"))
        assertTrue(ads.isAd("https://ads.com/a.js", "https://badnews.org/"))
        assertFalse(ads.isAd("https://ads.com/a.js", "https://news.org/")) // redirected there a moment ago
        ads.open("https://news.org/")
        ads.allow(listOf())
        assertTrue(ads.isAd("https://ads.com/a.js"))
    }

    @Test fun answersFitTheRequest() {
        assertEquals("image/gif", blockedType("https://a.com/pixel?x", "image/webp,image/*,*/*;q=0.8"))
        assertEquals("image/gif", blockedType("https://a.com/A.PNG?x=1", "*/*"))
        assertEquals("text/css", blockedType("https://a.com/x", "text/css,*/*;q=0.1"))
        assertEquals("text/html", blockedType("https://a.com/x", "text/html,application/xhtml+xml"))
        assertEquals("application/javascript", blockedType("https://a.com/x.js?a=b.png", "*/*"))
        assertEquals("text/plain", blockedType("https://a.com/x", null))
    }

    @Test fun theBundledListBlocksAdsAndNotSites() {
        val list = File("src/main/assets/adblock.txt").useLines { AdHosts.parse(it) }
        assertTrue("${list.size}", list.size > 15_000)
        for (host in listOf("securepubads.g.doubleclick.net", "pagead2.googlesyndication.com", "www.google-analytics.com",
            "ib.adnxs.com", "cdn.taboola.com", "static.criteo.net", "c.amazon-adsystem.com", "static.hotjar.com"))
            assertNotEquals(host, 0L, list.rule(host))
        for (host in listOf("www.google.com", "m.youtube.com", "i.ytimg.com", "rr1---sn-4g5e6nz7.googlevideo.com", "duckduckgo.com",
            "en.wikipedia.org", "upload.wikimedia.org", "github.com", "github.githubassets.com", "fonts.gstatic.com",
            "cdn.jsdelivr.net", "cdnjs.cloudflare.com", "ajax.googleapis.com", "www.amazon.com", "www.reddit.com", "vimeo.com",
            "www.paypal.com", "js.stripe.com", "www.apple.com", "login.microsoftonline.com", "www.bbc.co.uk", "client.perimeterx.net"))
            assertEquals(host, 0L, list.rule(host))
    }

    @Test fun `asks once for a chain of ad links`() {
        val ads = blocker("ads.com", "track.net")
        ads.open("https://news.org/")
        assertTrue(ads.isAdLink("https://ads.com/go"))
        ads.open("https://ads.com/go") // the user agreed
        assertFalse(ads.isAdLink("https://track.net/next"))
        assertTrue(ads.isAd("https://track.net/pixel.gif"))
    }

    @Test fun `a listed site keeps its own files just after a redirect`() {
        val ads = blocker("ads.com", "track.net")
        ads.open("https://a.org/")
        assertFalse(ads.isAd("https://x.ads.com/a.css", "https://www.ads.com/"))
        assertTrue(ads.isAd("https://track.net/a.js", "https://www.ads.com/"))
    }
}
