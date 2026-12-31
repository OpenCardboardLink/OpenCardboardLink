package org.opencardboardlink

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class MarketTest {
    private val hash = "ab".repeat(32)

    private fun entry(pkg: String = "com.example.game", change: Map<String, String> = emptyMap()): String {
        val fields = linkedMapOf(
            "package" to "\"$pkg\"", "name" to "\"Space Game\"", "developer" to "\"Ann\"", "kind" to "\"game\"", "vr" to "true",
            "description" to "\"Fly.\"", "version" to "\"1.2\"", "versionCode" to "12", "minSdk" to "21", "abis" to "[\"armeabi-v7a\"]",
            "permissions" to "[\"android.permission.CAMERA\"]", "size" to "5000000", "sha256" to "\"$hash\"",
            "apk" to "\"https://github.com/ann/game/releases/download/v1/game.apk\"", "icon" to "\"icons/$pkg.png\"") + change
        return fields.entries.joinToString(",", "{", "}") { "\"${it.key}\":${it.value}" }
    }

    private fun catalog(vararg entries: String, format: Int = 1) = """{"format":$format,"apps":[${entries.joinToString(",")}]}"""
    private fun app(pkg: String, name: String, game: Boolean = true) = readCatalog(catalog(entry(pkg,
        mapOf("name" to "\"$name\"", "kind" to if (game) "\"game\"" else "\"app\"")))).single()

    @Test fun readsAnEntry() {
        val app = readCatalog(catalog(entry())).single()
        assertEquals("Space Game", app.name)
        assertEquals(12L, app.versionCode)
        assertTrue(app.game && app.vr)
        assertEquals("icons/com.example.game.png", app.icon)
    }

    @Test fun leavesOutOnlyTheBadEntries() {
        val bad = listOf(
            entry("../evil"), entry("nodots"), entry("org.opencardboardlink"), entry("a.b", mapOf("name" to "\" \"")),
            entry("a.c", mapOf("sha256" to "\"12\"")), entry("a.d", mapOf("size" to "0")), entry("a.e", mapOf("versionCode" to "null")),
            entry("a.f", mapOf("apk" to "\"http://github.com/a/b/releases/download/v1/x.apk\"")), "7", "null")
        assertEquals(listOf("com.example.game"), readCatalog(catalog(*bad.toTypedArray(), entry(), entry())).map { it.pkg })
        assertNull(readCatalog(catalog(entry("a.b", mapOf("icon" to "\"https://example.com/a.png\"")))).single().icon)
    }

    @Test fun refusesWhatIsNoCatalog() {
        for (text in listOf("", "[]", "{}", "404: Not Found", catalog(format = 2)))
            assertThrows(IOException::class.java) { readCatalog(text) }
        assertEquals(0, readCatalog(catalog()).size)
    }

    @Test fun downloadsOnlyFromGitHub() {
        assertTrue(isMarketFile("https://github.com/a/b/releases/download/v1/x.apk"))
        assertTrue(isMarketFile("https://raw.githubusercontent.com/OpenCardboardLink/marketplace/0123/apps/a.b/x.apk"))
        for (bad in listOf("http://github.com/a/b/releases/download/v1/x.apk", "https://github.com.evil.com/a/b/releases/download/v1/x.apk",
            "https://github.com@evil.com/a/b/releases/download/v1/x.apk", "https://github.com:8443/a/b/releases/download/v1/x.apk",
            "https://github.com/a/b/raw/main/x.apk", "https://raw.githubusercontent.com/evil/marketplace/0123/x.apk",
            "https://raw.githubusercontent.com/OpenCardboardLink/marketplace/../../evil/repo/x.apk",
            "https://raw.githubusercontent.com/OpenCardboardLink/marketplace/%2e%2e/%2e%2e/evil/x.apk", "file:///sdcard/x.apk", "not an address"))
            assertFalse(bad, isMarketFile(bad))
    }

    @Test fun offersWhatThePhoneCanRun() {
        val app = app("a.b", "Game")
        assertNull(unfit(app, 23, listOf("armeabi-v7a", "armeabi")))
        assertEquals("Needs Android 8.0 or later", unfit(app.copy(minSdk = 26), 23, listOf("armeabi-v7a")))
        assertEquals("Not made for this phone's processor", unfit(app, 23, listOf("arm64-v8a")))
        assertNull(unfit(app.copy(abis = emptyList()), 23, listOf("arm64-v8a")))
        assertEquals(Offer.INSTALL, offer(app, null, true))
        assertEquals(Offer.NONE, offer(app, null, false))
        assertEquals(Offer.UPDATE, offer(app, 11, true))
        assertEquals(Offer.OPEN, offer(app, 11, false))
        assertEquals(Offer.OPEN, offer(app, 12, true))
    }

    @Test fun tellsPermissionsInWordsAndFitsThePage() {
        assertEquals(listOf("camera", "files"), permissionWords(listOf("android.permission.INTERNET", "android.permission.CAMERA",
            "android.permission.READ_EXTERNAL_STORAGE", "android.permission.WRITE_EXTERNAL_STORAGE", "com.evil.CAMERA")))
        val all = listOf("CAMERA", "RECORD_AUDIO", "ACCESS_FINE_LOCATION", "READ_CONTACTS", "READ_SMS", "CALL_PHONE", "READ_CALENDAR", "BODY_SENSORS")
        val text = marketText(app("a.b", "Game").copy(permissions = all.map { "android.permission.$it" }, description = "word ".repeat(32)), "Needs Android 9 or later")
        assertTrue(text.lines().size <= 5)
        assertTrue(text.startsWith("VR game · 1.2 · 5.0 MB\nNeeds Android 9 or later\nCan use: camera, microphone"))
    }

    @Test fun explainsAFailedInstallation() {
        assertTrue("someone else" in installProblem("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: Package a.b signatures do not match]"))
        assertEquals("not enough space", installProblem("Failure [INSTALL_FAILED_INSUFFICIENT_STORAGE]"))
        assertEquals("INSTALL_PARSE_FAILED_NOT_APK", installProblem("Failure [INSTALL_PARSE_FAILED_NOT_APK]"))
        assertEquals("the helper stopped", installProblem("the helper stopped"))
        assertEquals("Android did not say why", installProblem(""))
    }

    @Test fun filtersSearchesAndPages() {
        val market = Market()
        assertEquals("Loading the marketplace", market.emptyText(null))
        market.load(emptyList())
        assertTrue(market.emptyText(null).startsWith("No apps here yet"))
        market.load(listOf(app("a.z", "Zebra"), app("a.t", "Tool", false)) + (1..15).map { app("b.g$it", "Game $it") })
        assertEquals(2, market.pages)
        assertTrue(market.turn(1))
        assertFalse(market.turn(1))
        market.show(MarketFilter.APPS)
        assertEquals(listOf("Tool"), market.onPage.map { it.name })
        market.installed(mapOf("a.t" to 12L, "a.z" to 3L))
        market.show(MarketFilter.INSTALLED)
        assertEquals(listOf("Zebra", "Tool"), market.shown.map { it.name }) // the update first
        assertTrue(market.outdated(market.shown[0]))
        market.startSearch()
        "zeb".forEach(market::type)
        assertEquals(listOf("Zebra"), market.shown.map { it.name })
        assertTrue(market.back())
        assertFalse(market.back())
    }

    @Test fun headerButtonsDoNotOverlap() {
        val market = Market()
        for (searching in listOf(false, true)) {
            if (searching) market.startSearch()
            val tiles = market.header({}, {})
            for (a in tiles) for (b in tiles) if (a !== b) assertFalse(a.covers(b))
        }
    }
}
