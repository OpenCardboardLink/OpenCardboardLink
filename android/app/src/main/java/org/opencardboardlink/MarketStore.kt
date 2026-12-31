package org.opencardboardlink

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.util.LruCache
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.URL
import java.security.KeyStore
import java.security.MessageDigest
import java.security.cert.CertificateFactory
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManagerFactory

private const val SITE_WAIT = 15_000
private const val MAX_ICON = 512 * 1024 // bytes
private const val ICON_PIXELS = 192
private const val ICONS_KEPT = 60
private const val LIST_FRESH = 5 * 60_000L // GitHub itself keeps files for this long
private const val PROGRESS_MILLIS = 500L
private const val SPARE_SPACE = 50_000_000L

enum class MarketStep { DOWNLOADING, INSTALLING }

/** The app that is being downloaded or installed. */
class MarketWork(val app: MarketApp) {
    var step = MarketStep.DOWNLOADING
    var done = 0L // bytes
    val text get() = if (step == MarketStep.INSTALLING) "Installing" else "Downloading ${done * 100 / app.size}%"
}

/**
 * Reads the marketplace's catalog, and downloads and installs its apps, one at a time. Main thread only; the callbacks
 * run there too.
 *
 * With the helper an app is installed at once. Without it Android's own installer asks the user, on the phone's screen.
 *
 * @param byHelper tells the helper to install a file with this SHA-256, and returns false if there is no helper
 * @param installed an app was installed or updated
 */
class MarketStore(
    private val context: Context,
    private val byHelper: (sha256: String, file: File) -> Boolean,
    private val changed: () -> Unit,
    private val message: (String) -> Unit,
    private val installed: (MarketApp) -> Unit,
) {
    val market = Market()
    /** Why the catalog could not be read, or null. */
    var problem: String? = null
        private set
    var work: MarketWork? = null
        private set

    private val main = Handler(Looper.getMainLooper())
    private val lists = Executors.newSingleThreadExecutor()
    private val icons = Executors.newSingleThreadExecutor()
    private val loads = Executors.newSingleThreadExecutor()
    private val kept = LruCache<String, Bitmap>(ICONS_KEPT)
    private val saved = AtomicFile(File(context.filesDir, "market.json"))
    // Android 6 to 7 have no other helper than root, which can read private files. One started with ADB cannot.
    private val folder = File(if (Build.VERSION.SDK_INT < 26) context.cacheDir else context.externalCacheDir ?: context.cacheDir, "market")
    private val sockets: SSLSocketFactory by lazy { trustGitHub() }
    private var listing = false
    private var listedAt = 0L
    private var session = -1 // Android's installer has this one, or -1
    @Volatile private var iconRound = 0
    @Volatile private var loadRound = 0 // a new round abandons the download
    @Volatile private var closed = false

    init { current = this }

    private fun reply(run: () -> Unit) { main.post { if (!closed) run() } }

    private fun ExecutorService.work(failed: (String) -> Unit, run: () -> Unit) {
        if (closed) return
        execute {
            try { run() }
            catch (e: OutOfMemoryError) { reply { failed("not enough memory") } }
            catch (e: Exception) { reply { failed(e.message ?: e.javaClass.simpleName) } }
        }
    }

    /** The marketplace is opened: shows the list from last time until the new one is here. */
    fun open() {
        refreshInstalled()
        val now = SystemClock.elapsedRealtime()
        if (listing || market.all != null && problem == null && now - listedAt < LIST_FRESH) return
        listing = true
        problem = null
        val first = market.all == null
        lists.work({ listing = false; problem = it; if (market.all != null) message("Showing the list from last time: $it"); changed() }) {
            if (first) try {
                val old = readCatalog(String(saved.readFully(), Charsets.UTF_8))
                reply { if (market.all == null) use(old) }
            } catch (_: IOException) {} // the first time, or damaged
            val bytes = fetch(MARKET_BASE + MARKET_LIST, MAX_MARKET_LIST)
            val found = readCatalog(String(bytes, Charsets.UTF_8))
            try {
                val out = saved.startWrite()
                try { out.write(bytes); saved.finishWrite(out) } catch (e: IOException) { saved.failWrite(out) }
            } catch (_: IOException) {} // it is only for when there is no network
            reply { listing = false; listedAt = now; use(found) }
        }
    }

    private fun use(found: List<MarketApp>) { market.load(found); refreshInstalled(); changed() }

    /** After apps may have been installed or removed. */
    fun refreshInstalled() = market.installed(market.all.orEmpty().mapNotNull { app -> version(app.pkg)?.let { app.pkg to it } }.toMap())

    private fun version(pkg: String): Long? = try {
        val info = context.packageManager.getPackageInfo(pkg, 0)
        @Suppress("DEPRECATION")
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()
    } catch (e: PackageManager.NameNotFoundException) { null }

    fun icon(app: MarketApp): Bitmap? = kept.get(app.sha256)
    /** Whether its icon was never asked for. One that cannot be read is not asked for again and again. */
    fun needsIcon(app: MarketApp) = icon(app) == null && app.sha256 !in tried
    private val tried = HashSet<String>()

    /** Reads the icons that are missing, and gives up on those asked for before. */
    fun icons(apps: List<MarketApp>) {
        val round = ++iconRound
        val missing = apps.filter { it.icon != null && icon(it) == null }
        missing.forEachIndexed { i, app ->
            tried.add(app.sha256)
            icons.work({}) {
                if (round != iconRound) return@work
                val image = try { decode(fetch(MARKET_BASE + app.icon, MAX_ICON)) }
                    catch (e: Exception) { null } catch (e: OutOfMemoryError) { null } // keeps the plain icon
                reply {
                    if (image != null) kept.put(app.sha256, image)
                    if (round == iconRound && (i % 5 == 4 || i == missing.size - 1)) changed()
                }
            }
        }
    }

    private fun decode(bytes: ByteArray): Bitmap? {
        val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, size)
        if (size.outWidth <= 0 || size.outHeight <= 0) return null
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sampleSize(size.outWidth, size.outHeight, ICON_PIXELS, ICON_PIXELS) })
    }

    /** Downloads the app and installs it. */
    fun install(app: MarketApp) {
        work?.let { return message("Wait until ${it.app.name} is installed") }
        val mine = MarketWork(app)
        work = mine
        val round = ++loadRound
        val file = File(folder, "${app.pkg}.apk")
        loads.work({ if (work === mine) end("${app.name} was not downloaded: $it") }) {
            folder.deleteRecursively() // what an interrupted one left
            if (!folder.mkdirs() && !folder.isDirectory) throw IOException("no place to save it")
            if (folder.usableSpace < app.size * 2 + SPARE_SPACE) throw IOException("not enough space")
            if (!download(mine, file, round)) { file.delete(); return@work }
            reply { if (work === mine) handOver(mine, file) }
        }
        changed()
    }

    /** Returns false if the user canceled it. */
    private fun download(of: MarketWork, file: File, round: Int): Boolean {
        val app = of.app
        val hash = MessageDigest.getInstance("SHA-256")
        var done = 0L
        var told = 0L
        val connection = open(app.apk)
        try {
            connection.inputStream.use { from -> file.outputStream().use { to ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = from.read(buffer)
                    if (count < 0) break
                    if (closed || round != loadRound) return false
                    done += count
                    if (done > app.size) throw IOException("the file is not the one that was reviewed")
                    hash.update(buffer, 0, count)
                    to.write(buffer, 0, count)
                    val now = SystemClock.elapsedRealtime()
                    if (now - told >= PROGRESS_MILLIS) { told = now; val at = done; reply { of.done = at; if (work === of) changed() } }
                }
            } }
        } finally { connection.disconnect() }
        if (done < app.size) throw IOException("the connection was lost")
        if (hex(hash) != app.sha256) throw IOException("the file is not the one that was reviewed")
        return true
    }

    private fun handOver(of: MarketWork, file: File) {
        of.step = MarketStep.INSTALLING
        if (byHelper(of.app.sha256, file)) return changed()
        loads.work({ if (work === of) end("${of.app.name} was not installed: $it") }) { ask(of, file) }
        changed()
    }

    /** Gives the file to Android's installer, which then asks the user. */
    private fun ask(of: MarketWork, file: File) {
        val installer = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(of.app.pkg)
        params.setSize(of.app.size)
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { open ->
                // On shared storage another app could have changed it since the download.
                val hash = MessageDigest.getInstance("SHA-256")
                file.inputStream().use { from -> open.openWrite("app", 0, of.app.size).use { to ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = from.read(buffer)
                        if (count < 0) break
                        hash.update(buffer, 0, count)
                        to.write(buffer, 0, count)
                    }
                    open.fsync(to)
                } }
                if (hex(hash) != of.app.sha256) throw IOException("the file was changed")
                // The installer adds its answer to the intent, so it must be mutable. It names its receiver.
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                val answer = PendingIntent.getBroadcast(context, id, Intent(context, InstallAnswer::class.java), flags)
                reply { if (work === of) session = id }
                open.commit(answer.intentSender)
            }
        } catch (e: Exception) {
            try { installer.abandonSession(id) } catch (_: RuntimeException) {}
            throw e
        }
    }

    private fun answered(intent: Intent) {
        val of = work ?: return
        if (closed || intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != session) return
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION") val question = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                try {
                    context.startActivity(question!!.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    message("Android asks on the phone's screen whether to install it")
                } catch (e: RuntimeException) { cancel(); message("Android's installer did not open") }
                changed()
            }
            PackageInstaller.STATUS_SUCCESS -> finished("ok")
            PackageInstaller.STATUS_FAILURE_ABORTED -> finished("INSTALL_FAILED_ABORTED")
            else -> finished(intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE).orEmpty())
        }
    }

    /** The helper's answer: "ok", or what Android said. */
    fun finished(answer: String) {
        val of = work ?: return
        if (of.step != MarketStep.INSTALLING) return
        if (answer != "ok") return end("${of.app.name} was not installed: ${installProblem(answer)}")
        end("${of.app.name} is installed")
        installed(of.app)
    }

    /** The connection to the helper ended, maybe before its answer. */
    fun helperGone() {
        val of = work?.takeIf { it.step == MarketStep.INSTALLING && session < 0 } ?: return
        if (version(of.app.pkg) == of.app.versionCode) finished("ok") else finished("the helper stopped")
    }

    /** Ends the download, or takes the app back from Android's installer. The helper cannot be stopped. */
    fun cancel() {
        val of = work ?: return
        if (of.step == MarketStep.INSTALLING && session < 0) return message("It is being installed")
        if (session >= 0) try { context.packageManager.packageInstaller.abandonSession(session) } catch (_: RuntimeException) {} // it has ended
        end("${of.app.name} was canceled")
    }

    private fun end(text: String) {
        loadRound++
        work = null
        session = -1
        loads.work({}) { folder.deleteRecursively() }
        refreshInstalled()
        message(text)
        changed()
    }

    private fun open(address: String): HttpsURLConnection {
        val connection = URL(address).openConnection() as HttpsURLConnection
        connection.sslSocketFactory = sockets
        connection.connectTimeout = SITE_WAIT
        connection.readTimeout = SITE_WAIT
        connection.setRequestProperty("User-Agent", "OpenCardboardLink")
        connection.setRequestProperty("Accept-Encoding", "identity") // else the size is not known
        // Java follows redirects only within HTTPS, which GitHub's downloads need.
        val code = try { connection.responseCode } catch (e: IOException) {
            connection.disconnect()
            throw IOException(if (e is javax.net.ssl.SSLException) "no safe connection to GitHub. Check the phone's date" else "no connection to GitHub")
        }
        if (code != 200) { connection.disconnect(); throw IOException("GitHub answered $code") }
        return connection
    }

    private fun fetch(address: String, max: Int): ByteArray {
        val connection = open(address)
        try { return connection.inputStream.use { it.readAtMost(max) } } finally { connection.disconnect() }
    }

    private fun InputStream.readAtMost(max: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(16 * 1024)
        while (true) {
            val count = read(buffer)
            if (count < 0) return out.toByteArray()
            if (out.size() + count > max) throw IOException("the file is too large")
            out.write(buffer, 0, count)
        }
    }

    /** GitHub's certificates come from authorities that Android 6 does not know yet, so these are added to the phone's own. */
    private fun trustGitHub(): SSLSocketFactory {
        val phone = KeyStore.getInstance("AndroidCAStore").apply { load(null) }
        val all = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null) }
        for (name in phone.aliases()) all.setCertificateEntry(name, phone.getCertificate(name))
        context.resources.openRawResource(R.raw.market_roots).use { file ->
            CertificateFactory.getInstance("X.509").generateCertificates(file).forEachIndexed { i, one -> all.setCertificateEntry("market$i", one) }
        }
        val trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(all) }
        return SSLContext.getInstance("TLS").apply { init(null, trust.trustManagers, null) }.socketFactory
    }

    /** Call when VR ends. Nothing is called back after this. */
    fun close() {
        closed = true
        if (current === this) current = null
        loadRound++
        iconRound++
        lists.shutdown()
        icons.shutdown()
        loads.shutdown()
    }

    companion object {
        private var current: MarketStore? = null // main thread only
        internal fun answer(intent: Intent) { current?.answered(intent) }
    }
}

fun hex(hash: MessageDigest) = hash.digest().joinToString("") { "%02x".format(it) }

/** Gets what Android's installer says. Not exported, as it opens the screen that the installer names. */
class InstallAnswer : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) = MarketStore.answer(intent)
}
