package org.opencardboardlink

import java.io.IOException
import java.net.URI
import java.net.URISyntaxException

/** The marketplace's catalog and what its pages show. No Android dependencies, so it is unit tested. */

const val MARKET_REPO = "OpenCardboardLink/marketplace"
/** The branch that the repository's workflow writes after it has checked every app. */
const val MARKET_BASE = "https://raw.githubusercontent.com/$MARKET_REPO/published/"
const val MARKET_LIST = "catalog.json"
const val MAX_MARKET_LIST = 4 * 1024 * 1024 // bytes
private const val MARKET_FORMAT = 1
private const val MAX_MARKET_APPS = 5000
private const val MAX_APK = 2_000_000_000.0
private const val MAX_MARKET_QUERY = 24
private const val OWN_PACKAGE = "org.opencardboardlink"
private val PACKAGE = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
private val HASH = Regex("[0-9a-f]{64}")

/**
 * One app in the catalog. What is about the APK was read from the file by the repository's checks.
 *
 * @param sha256 of the APK, so that nobody can exchange it after it was reviewed
 * @param abis the processors it has native code for, or empty if it runs on all
 * @param vr it draws its own VR and needs the whole screen
 */
data class MarketApp(
    val pkg: String, val name: String, val developer: String, val game: Boolean, val vr: Boolean, val description: String,
    val version: String, val versionCode: Long, val minSdk: Int, val abis: List<String>, val permissions: List<String>,
    val size: Long, val sha256: String, val apk: String, val icon: String?,
)

/**
 * Reads the catalog. An entry that makes no sense is left out, so that one bad app does not hide the others.
 * Throws when it is no catalog, or one that only a newer version of this app can read.
 */
fun readCatalog(text: String): List<MarketApp> {
    val root = Json.parseObject(text)
    val format = root.int("format") ?: throw IOException("this is no catalog")
    if (format > MARKET_FORMAT) throw IOException("update OpenCardboardLink to read it")
    return root.list("apps").take(MAX_MARKET_APPS).mapNotNull { (it as? Map<*, *>)?.let(::marketApp) }.distinctBy { it.pkg }
}

private fun marketApp(from: Map<*, *>): MarketApp? {
    fun line(key: String, max: Int) = plainLine(from.text(key), max)
    val pkg = from.text("package")?.takeIf { it.length <= 200 && PACKAGE.matches(it) && it != OWN_PACKAGE } ?: return null
    return MarketApp(
        pkg, line("name", 40).ifEmpty { return null }, line("developer", 40), from.text("kind") == "game", from["vr"] == true,
        line("description", 160), line("version", 30), from.number("versionCode")?.toLong() ?: return null,
        from.int("minSdk") ?: 1, from.list("abis").filterIsInstance<String>(), from.list("permissions").filterIsInstance<String>(),
        from.number("size")?.takeIf { it in 1.0..MAX_APK }?.toLong() ?: return null,
        from.text("sha256")?.takeIf { HASH.matches(it) } ?: return null,
        from.text("apk")?.takeIf(::isMarketFile) ?: return null,
        "icons/$pkg.png".takeIf { from.text("icon") == it })
}

/** Whether the marketplace may download an APK from here: its own repository, or a release on GitHub. */
fun isMarketFile(address: String): Boolean {
    val at = try { URI(address) } catch (e: URISyntaxException) { return false }
    if (at.scheme != "https" || at.port != -1 || at.rawUserInfo != null || at.rawQuery != null || at.rawFragment != null) return false
    val path = at.path.orEmpty().split('/').drop(1)
    if (path.any { it.isEmpty() || it == "." || it == ".." }) return false
    return when (at.host) {
        "raw.githubusercontent.com" -> path.size > 3 && path.take(2).joinToString("/") == MARKET_REPO
        "github.com" -> path.size == 6 && path[2] == "releases" && path[3] == "download"
        else -> false
    }
}

/** Why this phone cannot run it, or null. */
fun unfit(app: MarketApp, sdk: Int, abis: List<String>): String? = when {
    app.minSdk > sdk -> "Needs Android ${androidName(app.minSdk)} or later"
    app.abis.isNotEmpty() && app.abis.none { it in abis } -> "Not made for this phone's processor"
    else -> null
}

fun androidName(sdk: Int) = when (sdk) {
    23 -> "6"; 24 -> "7.0"; 25 -> "7.1"; 26 -> "8.0"; 27 -> "8.1"; 28 -> "9"; 29 -> "10"; 30 -> "11"; 31 -> "12"; 32 -> "12L"
    in 33..99 -> "${sdk - 20}"
    else -> "API $sdk"
}

enum class Offer(val label: String) { INSTALL("Install"), UPDATE("Update"), OPEN("Open"), NONE("") }

/** What the main button does. [installed] is the version on the phone, or null. */
fun offer(app: MarketApp, installed: Long?, fits: Boolean) = when {
    installed == null -> if (fits) Offer.INSTALL else Offer.NONE
    installed < app.versionCode && fits -> Offer.UPDATE
    else -> Offer.OPEN
}

private val PERMISSION_WORDS = listOf(
    "camera" to listOf("CAMERA"),
    "microphone" to listOf("RECORD_AUDIO"),
    "location" to listOf("ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION"),
    "files" to listOf("READ_EXTERNAL_STORAGE", "WRITE_EXTERNAL_STORAGE", "MANAGE_EXTERNAL_STORAGE", "READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "READ_MEDIA_AUDIO"),
    "contacts" to listOf("READ_CONTACTS", "WRITE_CONTACTS", "GET_ACCOUNTS"),
    "calendar" to listOf("READ_CALENDAR", "WRITE_CALENDAR"),
    "messages" to listOf("SEND_SMS", "RECEIVE_SMS", "READ_SMS", "RECEIVE_MMS"),
    "calls" to listOf("CALL_PHONE", "READ_PHONE_STATE", "READ_CALL_LOG", "WRITE_CALL_LOG", "PROCESS_OUTGOING_CALLS"),
    "body sensors" to listOf("BODY_SENSORS"),
    "showing over other apps" to listOf("SYSTEM_ALERT_WINDOW"),
    "installing apps" to listOf("REQUEST_INSTALL_PACKAGES"),
)

/** The permissions that concern the user, in words. The helper installs without Android's own list of them. */
fun permissionWords(permissions: List<String>): List<String> {
    val asked = permissions.filter { it.startsWith("android.permission.") }.map { it.substringAfterLast('.') }.toSet()
    return PERMISSION_WORDS.filter { (_, names) -> names.any { it in asked } }.map { it.first }
}

/** The text of an app's page, in at most five lines. */
fun marketText(app: MarketApp, problem: String?): String {
    val facts = listOf(if (app.vr) "VR" else "2D", if (app.game) "game" else "app").joinToString(" ") +
        " · ${app.version.ifEmpty { app.versionCode.toString() }} · ${fileSize(app.size)}"
    val uses = permissionWords(app.permissions)
    val lines = listOfNotNull(facts, problem) + (if (uses.isEmpty()) emptyList() else Alerts.wrap("Can use: " + uses.joinToString(", "), 58, 2))
    return (lines + Alerts.wrap(app.description, 58, maxOf(1, 5 - lines.size))).joinToString("\n")
}

/** What Android's installer said, for people. */
fun installProblem(message: String): String {
    val code = Regex("INSTALL_[A-Z_]+").find(message)?.value ?: ""
    return when {
        "UPDATE_INCOMPATIBLE" in code || "SHARED_USER" in code -> "remove the one on the phone first, it is from someone else"
        "DOWNGRADE" in code -> "a newer version is on the phone"
        "STORAGE" in code -> "not enough space"
        "ABI" in code -> "it is not made for this phone's processor"
        "OLDER_SDK" in code -> "it needs a newer Android"
        "DEPRECATED_SDK" in code -> "this Android refuses apps that are this old"
        "USER_RESTRICTED" in code -> "Android does not allow it"
        "ABORTED" in code -> "it was canceled"
        code.isNotEmpty() -> code
        else -> plainLine(message, 80).ifEmpty { "Android did not say why" }
    }
}

enum class MarketFilter(val label: String, val x: Float, val w: Float) {
    ALL("All", 370f, 80f), GAMES("Games", 460f, 130f), APPS("Apps", 600f, 110f), INSTALLED("Installed", 720f, 170f)
}

/** What the marketplace's grid shows. Used on the main thread only. */
class Market {
    /** Everything in the catalog, or null before it was read. */
    var all: List<MarketApp>? = null
        private set
    private var names = listOf<String>() // as compared in a search
    /** Versions on the phone by package, of the apps in the catalog. */
    private var installed = mapOf<String, Long>()
    var filter = MarketFilter.ALL
        private set
    var searching = false
        private set
    var query = ""
        private set
    var shown = listOf<MarketApp>()
        private set
    var page = 0
        private set
    val pages get() = maxOf(1, (shown.size + APPS_PER_PAGE - 1) / APPS_PER_PAGE)
    val onPage get() = shown.drop(page * APPS_PER_PAGE).take(APPS_PER_PAGE)

    fun load(found: List<MarketApp>) {
        all = found.sortedBy { searchable(it.name) }.also { sorted -> names = sorted.map { searchable(it.name + " " + it.developer) } }
        refresh()
    }

    fun installed(versions: Map<String, Long>) { installed = versions; refresh() }
    fun installed(app: MarketApp) = installed[app.pkg]
    fun outdated(app: MarketApp) = (installed[app.pkg] ?: Long.MAX_VALUE) < app.versionCode

    fun show(next: MarketFilter) { filter = next; searching = false; query = ""; list() }
    fun startSearch() { if (!searching) { searching = true; list() } }

    fun type(c: Char) {
        if (query.length >= MAX_MARKET_QUERY || c == ' ' && (query.isEmpty() || query.last() == ' ')) return
        query += c
        list()
    }

    fun delete() { if (query.isNotEmpty()) { query = query.dropLast(1); list() } }

    fun turn(by: Int): Boolean {
        if (page + by !in 0 until pages) return false
        page += by
        return true
    }

    /** Ends the search. Returns false if there is none, so the marketplace closes. */
    fun back(): Boolean = searching.also { if (it) show(filter) }

    private fun list() { page = 0; refresh() }

    private fun refresh() {
        val apps = all.orEmpty()
        val wanted = searchable(query)
        shown = when {
            searching && wanted.isNotEmpty() -> apps.indices.mapNotNull { i -> searchRank(names[i], wanted)?.let { it to apps[i] } }
                .sortedBy { it.first }.map { it.second }
            searching || filter == MarketFilter.ALL -> apps
            filter == MarketFilter.INSTALLED -> apps.filter { it.pkg in installed }.sortedBy { !outdated(it) } // updates first
            else -> apps.filter { it.game == (filter == MarketFilter.GAMES) }
        }
        page = page.coerceIn(0, pages - 1)
    }

    fun status() = if (all == null) "" else if (searching && query.isNotBlank()) "${shown.size} found"
        else if (shown.size == 1) "1 app" else "${shown.size} apps"

    /** What to say in an empty grid, or "". [problem] is why the catalog could not be read, or null. */
    fun emptyText(problem: String?) = when {
        shown.isNotEmpty() -> ""
        all == null -> if (problem == null) "Loading the marketplace" else "The marketplace cannot be read\n$problem"
        all!!.isEmpty() -> "No apps here yet\nAdd yours at github.com/$MARKET_REPO"
        searching -> "No app matches"
        filter == MarketFilter.INSTALLED -> "Nothing from the marketplace is installed"
        else -> "Nothing here yet"
    }

    /** The buttons between the title and the status. [type] opens the keyboard, and [changed] shows the grid again. */
    fun header(type: () -> Unit, changed: () -> Unit): List<Tile> {
        fun button(x: Float, w: Float, label: String, active: Boolean = false, run: () -> Unit) =
            Tile(x, 28f, w, 72f, label, kind = Tile.Kind.BUTTON, active = active, run = run)
        if (searching) return listOf(button(370f, 420f, query.ifEmpty { "Type a name" }, true, type),
            button(800f, 154f, "Cancel") { show(filter); changed() })
        return MarketFilter.entries.map { button(it.x, it.w, it.label, it == filter) { show(it); changed() } } +
            button(900f, 144f, "Search") { startSearch(); type() }
    }
}
