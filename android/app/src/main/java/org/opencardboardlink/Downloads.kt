package org.opencardboardlink

import android.Manifest
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import java.io.File
import java.util.concurrent.Executors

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
        val cookies = CookieManager.getInstance().getCookie(url)
        work {
            val type = Environment.DIRECTORY_DOWNLOADS
            val shared = public
            @Suppress("DEPRECATION")
            val folder = if (shared) Environment.getExternalStoragePublicDirectory(type) else context.getExternalFilesDir(type)
            val pending = query().filter { !it.finished && !it.failed }.map { it.name }
            val free = uniqueFileName(name) { it in pending || File(folder, it).exists() }
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(free)
                .setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
            if (mimeType != null) request.setMimeType(mimeType)
            if (userAgent != null) request.addRequestHeader("User-Agent", userAgent)
            if (cookies != null) request.addRequestHeader("Cookie", cookies) // for files behind a sign-in
            if (shared) {
                @Suppress("DEPRECATION") request.allowScanningByMediaScanner()
                request.setDestinationInExternalPublicDir(type, free)
            } else request.setDestinationInExternalFilesDir(context, type, free)
            manager.enqueue(request)
            post { onMessage("Downloading $free") }
            list()
        }
    }

    /** Cancels a running download, or deletes a finished one and its file. */
    fun remove(id: Long) = work { manager.remove(id); list() }

    fun refresh() = work { list() }

    fun close() {
        closed = true
        context.unregisterReceiver(finished)
        worker.shutdown()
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

    private fun work(run: () -> Unit) {
        if (closed) return
        worker.execute {
            // DownloadManager may be disabled, or storage unavailable.
            try { run() } catch (e: RuntimeException) { post { onMessage("Downloads unavailable: ${e.message}") } }
        }
    }
}
