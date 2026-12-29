package org.opencardboardlink

import android.Manifest
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.media.MediaPlayer
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.webkit.CookieManager
import android.widget.*
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private const val MAX_TEXT = 64 * 1024 // bytes of a text file that are shown
private const val SKIP_MILLIS = 10_000
private const val SITE_MILLIS = 10_000 // to wait for a site's answer
private const val MAX_REDIRECTS = 5

/** A finished download, read and ready for [DownloadView]. */
sealed class OpenedFile {
    class Image(val bitmap: Bitmap) : OpenedFile()
    class Text(val text: String) : OpenedFile()
    class Playable(val player: MediaPlayer, val video: Boolean) : OpenedFile()

    /** For a file that will not be shown after all. */
    fun discard() { if (this is Playable) player.release() }
}

/**
 * The browser's downloads, run by Android's DownloadManager so they continue when the browser or the app closes.
 * Call from the main thread. DownloadManager is used on a worker thread; the callbacks run on the main thread.
 */
class Downloads(
    private val context: Context,
    private val onList: (List<DownloadInfo>) -> Unit,
    private val onMessage: (String) -> Unit,
) {
    private val manager = context.getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val starter = Executors.newSingleThreadExecutor() // so that a slow site does not hold up the list
    private var closed = false

    private val finished = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1)
            work {
                val done = query().firstOrNull { it.id == id } ?: return@work // canceled
                post { onMessage(if (done.finished) "Downloaded ${done.name}" else "${done.name}: ${done.describe()}") }
            }
        }
    }

    init { context.registerReceiver(finished, IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)) }

    /** Without the storage permission, files go to the app's own folder, which needs none. */
    private val public get() =
        context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    val place get() = if (public) "Saved in the phone's Download folder"
        else "Saved in Android/data/${context.packageName}/files/Download"

    fun start(url: String, name: String, mimeType: String?, userAgent: String?) {
        work(starter) {
            val (address, cookies) = try { signedIn(url, userAgent) } catch (e: IOException) {
                return@work post { onMessage("$name cannot be downloaded: ${e.message}") }
            }
            val type = Environment.DIRECTORY_DOWNLOADS
            val shared = public
            @Suppress("DEPRECATION")
            val folder = if (shared) Environment.getExternalStoragePublicDirectory(type) else context.getExternalFilesDir(type)
            val pending = query().filter { !it.finished && !it.failed }.map { it.name }
            val free = uniqueFileName(name) { it in pending || File(folder, it).exists() }
            val request = DownloadManager.Request(Uri.parse(address))
                .setTitle(free)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            if (mimeType != null) request.setMimeType(mimeType)
            if (userAgent != null) request.addRequestHeader("User-Agent", userAgent)
            if (cookies != null) request.addRequestHeader("Cookie", cookies)
            if (shared) {
                @Suppress("DEPRECATION") request.allowScanningByMediaScanner()
                request.setDestinationInExternalPublicDir(type, free)
            } else request.setDestinationInExternalFilesDir(context, type, free)
            manager.enqueue(request)
            post { onMessage("Downloading $free") }
            list()
        }
    }

    /**
     * The address to download from and the cookies to send there, for files behind a sign-in. DownloadManager sends them
     * to every site it is redirected to as well, so with cookies the redirects are followed here first.
     */
    private fun signedIn(url: String, userAgent: String?): Pair<String, String?> {
        var at = URL(url)
        if (isLoopback(at.host)) return url to null
        for (hop in 0..MAX_REDIRECTS) {
            val cookies = CookieManager.getInstance().getCookie(at.toString())
            if (hop == 0 && cookies == null) return url to null
            if (InetAddress.getAllByName(at.host).any { it.isLoopbackAddress || it.isAnyLocalAddress })
                throw IOException("the site leads to an address that is not allowed")
            val connection = at.openConnection() as HttpURLConnection
            try {
                connection.instanceFollowRedirects = false
                connection.connectTimeout = SITE_MILLIS
                connection.readTimeout = SITE_MILLIS
                if (cookies != null) connection.setRequestProperty("Cookie", cookies)
                if (userAgent != null) connection.setRequestProperty("User-Agent", userAgent)
                if (connection.responseCode !in setOf(301, 302, 303, 307, 308)) return at.toString() to cookies
                at = redirectTarget(at, connection.getHeaderField("Location"))
            } finally { connection.disconnect() }
        }
        throw IOException("too many redirects")
    }

    /** Cancels a running download, or deletes a finished one and its file. */
    fun remove(id: Long) = work { manager.remove(id); list() }

    fun refresh() = work { list() }

    /** Reads a file the browser can show. [done] gets null after a message when that failed. */
    fun open(item: DownloadInfo, done: (OpenedFile?) -> Unit) {
        val kind = item.kind ?: return
        work {
            var problem = "${item.name} cannot be shown"
            val file = try {
                manager.openDownloadedFile(item.id).use { read(it, kind) }
            } catch (e: FileNotFoundException) {
                problem = "${item.name} is gone or cannot be read"
                null
            } catch (e: IOException) { null } catch (e: RuntimeException) { null }
            main.post {
                if (closed) file?.discard()
                else { if (file == null) onMessage(problem); done(file) }
            }
        }
    }

    private fun read(from: ParcelFileDescriptor, kind: FileKind): OpenedFile? = when (kind) {
        FileKind.IMAGE -> {
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFileDescriptor(from.fileDescriptor, null, size)
            if (size.outWidth <= 0 || size.outHeight <= 0) null
            else BitmapFactory.decodeFileDescriptor(from.fileDescriptor, null, BitmapFactory.Options().apply {
                inSampleSize = sampleSize(size.outWidth, size.outHeight, 2 * BROWSER_WIDTH, 2 * BROWSER_HEIGHT)
            })?.let { OpenedFile.Image(it) }
        }
        FileKind.TEXT -> {
            val bytes = ByteArray(MAX_TEXT + 1) // one more shows whether there is more
            var length = 0
            val input = FileInputStream(from.fileDescriptor)
            while (length < bytes.size) {
                val count = input.read(bytes, length, bytes.size - length)
                if (count < 0) break
                length += count
            }
            decodeText(bytes, minOf(length, MAX_TEXT))?.let {
                OpenedFile.Text(if (length > MAX_TEXT) "$it\n\n(Only the first part is shown.)" else it)
            }
        }
        FileKind.VIDEO, FileKind.AUDIO -> {
            val player = MediaPlayer() // calls back on the main thread, because this thread has no Looper
            try { player.setDataSource(from.fileDescriptor) } catch (e: Exception) { player.release(); throw e }
            OpenedFile.Playable(player, kind == FileKind.VIDEO)
        }
    }

    fun close() {
        closed = true
        context.unregisterReceiver(finished)
        worker.shutdown()
        starter.shutdown() // what was started still finishes
    }

    private fun list() { val all = query(); post { onList(all) } }

    private fun query(): List<DownloadInfo> {
        val rows = ArrayList<DownloadInfo>()
        manager.query(DownloadManager.Query())?.use { c ->
            fun column(name: String) = c.getColumnIndexOrThrow(name)
            val id = column(DownloadManager.COLUMN_ID)
            val title = column(DownloadManager.COLUMN_TITLE)
            val status = column(DownloadManager.COLUMN_STATUS)
            val reason = column(DownloadManager.COLUMN_REASON)
            val done = column(DownloadManager.COLUMN_BYTES_DOWNLOADED_SO_FAR)
            val total = column(DownloadManager.COLUMN_TOTAL_SIZE_BYTES)
            while (c.moveToNext()) rows.add(DownloadInfo(c.getLong(id), c.getString(title) ?: "download", c.getInt(status),
                c.getInt(reason), c.getLong(done), c.getLong(total)))
        }
        return rows.sortedByDescending { it.id }
    }

    private fun post(run: () -> Unit) { main.post { if (!closed) run() } }

    private fun work(on: ExecutorService = worker, run: () -> Unit) {
        if (closed) return
        on.execute {
            // DownloadManager may be disabled, or storage unavailable.
            try { run() } catch (e: RuntimeException) { post { onMessage("Downloads unavailable: ${e.message}") } }
        }
    }
}

/**
 * Shows one downloaded file with Android's own views. It never goes through a WebView, so nothing in the file can run
 * as a page and web pages get no way to reach it. [onFailed] is called when playing fails. Main thread only.
 */
class DownloadView(context: Context, private val onFailed: () -> Unit) : FrameLayout(context) {
    private var player: MediaPlayer? = null
    private var ready = false
    private var held = false // while true, a file that finishes loading waits for the Play button
    private var scroller: ScrollView? = null
    private var playButton: Button? = null
    private var time: TextView? = null
    private val tick: Runnable = object : Runnable {
        override fun run() {
            showState()
            if (ready && player?.isPlaying == true) postDelayed(this, 500)
        }
    }

    init {
        setBackgroundColor(Color.rgb(16, 17, 20))
        isClickable = true // keeps touches from reaching what is underneath
        visibility = GONE
    }

    fun show(name: String, file: OpenedFile) {
        close()
        when (file) {
            is OpenedFile.Image -> addView(ImageView(context).apply {
                setImageBitmap(file.bitmap)
                contentDescription = name
                scaleType = ImageView.ScaleType.FIT_CENTER
            })
            is OpenedFile.Text -> scroller = ScrollView(context).also { scroll ->
                scroll.addView(text(file.text, 13f).apply { setPadding(40, 20, 40, 20) })
                addView(scroll)
            }
            is OpenedFile.Playable -> play(name, file)
        }
        visibility = VISIBLE
    }

    fun close() {
        removeCallbacks(tick)
        player?.release()
        player = null
        ready = false
        scroller = null
        playButton = null
        time = null
        removeAllViews()
        visibility = GONE
    }

    fun pause() {
        held = true
        if (ready && player?.isPlaying == true) player?.pause()
        tick.run()
    }

    fun resume() { held = false }

    fun scroll(screens: Float) { scroller?.let { it.smoothScrollBy(0, (it.height * screens).toInt()) } }

    private fun play(name: String, file: OpenedFile.Playable) {
        val player = file.player
        this.player = player
        val picture = PictureFrame(context)
        if (file.video) picture.addView(TextureView(context).apply {
            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                private var surface: Surface? = null
                override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
                    surface = Surface(texture)
                    if (this@DownloadView.player === player) player.setSurface(surface)
                }
                override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
                    if (this@DownloadView.player === player) player.setSurface(null)
                    surface?.release()
                    surface = null
                    return true
                }
                override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {}
                override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
            }
        }) else picture.addView(text(name, 18f).apply { gravity = Gravity.CENTER })

        val controls = LinearLayout(context).apply { gravity = Gravity.CENTER; setPadding(0, 10, 0, 10) }
        fun button(label: String, run: () -> Unit) = Button(context).apply {
            text = label
            isAllCaps = false
            textSize = 14f
            setTextColor(Color.WHITE)
            setPadding(0, 0, 0, 0)
            background = GradientDrawable().apply { setColor(Color.rgb(70, 75, 88)); cornerRadius = 14f }
            setOnClickListener { if (ready) run() }
            controls.addView(this, LinearLayout.LayoutParams(190, 76).apply { setMargins(8, 0, 8, 0) })
        }
        button("Back 10 s") { skip(-SKIP_MILLIS) }
        playButton = button("Loading") {
            if (player.isPlaying) player.pause() else player.start()
            restartTick()
        }
        button("Ahead 10 s") { skip(SKIP_MILLIS) }
        time = text("", 14f).also { controls.addView(it, LinearLayout.LayoutParams(330, ViewGroup.LayoutParams.WRAP_CONTENT)) }

        addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(picture, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(controls)
        })
        player.setOnVideoSizeChangedListener { _, width, height -> picture.shape(width, height) }
        player.setOnPreparedListener {
            if (this.player === player) {
                ready = true
                // Leaving the browser while the file loads must not start it in the background.
                if (!held) player.start()
                restartTick()
            }
        }
        player.setOnCompletionListener { showState() }
        player.setOnErrorListener { _, _, _ -> if (this.player === player) onFailed(); true }
        player.prepareAsync()
    }

    private fun restartTick() { removeCallbacks(tick); tick.run() }

    private fun skip(millis: Int) {
        val player = player ?: return
        player.seekTo((player.currentPosition + millis).coerceIn(0, maxOf(0, player.duration)))
        showState()
    }

    private fun showState() {
        val player = player ?: return
        if (!ready) return
        playButton?.text = if (player.isPlaying) "Pause" else "Play"
        time?.text = "${playTime(player.currentPosition)} / ${playTime(player.duration)}"
    }

    private fun text(value: String, size: Float) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(Color.WHITE)
        setPadding(20, 0, 20, 0)
    }
}

/** Centers its one child, at the shape of the video once that is known. */
private class PictureFrame(context: Context) : FrameLayout(context) {
    private var pictureWidth = 0
    private var pictureHeight = 0

    fun shape(width: Int, height: Int) { pictureWidth = width; pictureHeight = height; requestLayout() }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val child = getChildAt(0) ?: return
        (child.layoutParams as LayoutParams).gravity = Gravity.CENTER
        if (pictureWidth <= 0 || pictureHeight <= 0) return
        val scale = minOf(measuredWidth.toFloat() / pictureWidth, measuredHeight.toFloat() / pictureHeight)
        fun size(pixels: Int) = MeasureSpec.makeMeasureSpec(Math.round(pixels * scale), MeasureSpec.EXACTLY)
        child.measure(size(pictureWidth), size(pictureHeight))
    }
}
