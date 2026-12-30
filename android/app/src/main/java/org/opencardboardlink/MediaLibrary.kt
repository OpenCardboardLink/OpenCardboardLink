package org.opencardboardlink

import android.app.ActivityManager
import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.LruCache
import java.io.IOException
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

private const val MAX_ITEMS = 20_000
private const val THUMBNAIL = 320
private const val THUMBNAILS_KEPT = 40

val MediaItem.uri: Uri get() = ContentUris.withAppendedId(
    if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id)

/**
 * A photo ready to be shown, the right way up.
 *
 * @param width of the picture as it is in the file, which may have been shrunk for [image]
 * @param area which part of a 360 image it is
 */
class Photo(val image: Bitmap, val width: Int, val height: Int, val format: ViewFormat, val area: PanoArea?)

/**
 * The phone's photos and videos as Android has listed them, SD cards included. Reads on threads of its own and calls
 * back on the main thread. Needs the permission READ_EXTERNAL_STORAGE. Main thread only.
 */
class MediaLibrary(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val reading = Executors.newSingleThreadExecutor()
    private val previewing = Executors.newSingleThreadExecutor() // opening a photo does not wait for these
    private val kept = LruCache<String, Bitmap>(THUMBNAILS_KEPT)
    @Volatile private var closed = false
    @Volatile private var previewRound = 0
    @Volatile private var photoRound = 0

    private fun reply(run: () -> Unit) { main.post { if (!closed) run() } }

    private fun ExecutorService.work(failed: (String) -> Unit, run: () -> Unit) {
        if (closed) return
        execute {
            try { run() }
            catch (e: OutOfMemoryError) { reply { failed("not enough memory") } }
            catch (e: SecurityException) { reply { failed("Android does not allow it") } }
            catch (e: Exception) { reply { failed(e.message ?: e.javaClass.simpleName) } }
        }
    }

    /** Lists the photos or the videos, in no particular order. */
    fun list(video: Boolean, failed: (String) -> Unit, done: (List<MediaItem>) -> Unit) = reading.work(failed) {
        val found = query(video)
        reply { done(found) }
    }

    @Suppress("DEPRECATION") // the folder columns' newer names are the same
    private fun query(video: Boolean): List<MediaItem> {
        val columns = listOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.Images.Media.BUCKET_ID,
            MediaStore.Images.Media.BUCKET_DISPLAY_NAME, MediaStore.Images.Media.DATE_TAKEN, MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.SIZE, MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT,
            // Videos have no column for how they are turned before Android 10. The player handles that by itself.
            if (video) MediaStore.Video.Media.DURATION else MediaStore.Images.Media.ORIENTATION)
        val table = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val cursor = context.contentResolver.query(table, columns.toTypedArray(), null, null, "${MediaStore.MediaColumns._ID} DESC")
            ?: throw IOException("Android's media list is not available")
        return cursor.use {
            val items = ArrayList<MediaItem>(minOf(it.count, MAX_ITEMS))
            while (items.size < MAX_ITEMS && it.moveToNext()) items.add(item(it, video))
            items
        }
    }

    private fun item(row: Cursor, video: Boolean): MediaItem {
        val last = row.getLong(9)
        val taken = row.getLong(4)
        val folder = row.getString(3)
        return MediaItem(row.getLong(0), video, row.getString(1) ?: "Unnamed", row.getString(2) ?: "",
            if (folder.isNullOrEmpty() || folder == "0") "Phone storage" else folder, // files in no folder
            if (taken > 0) taken else row.getLong(5) * 1000, row.getLong(6), row.getInt(7), row.getInt(8),
            rotation = if (video) 0 else last.toInt(), millis = if (video) last else 0)
    }

    /** A thumbnail that was read before, or null. */
    fun thumbnail(item: MediaItem): Bitmap? = kept.get(name(item))
    private fun name(item: MediaItem) = "${item.video} ${item.id} ${item.key}"

    /** Reads the thumbnails of a page, and gives up on those of the page before. [ready] is called as they arrive. */
    fun thumbnails(items: List<MediaItem>, ready: () -> Unit) {
        val round = ++previewRound
        val missing = items.filter { thumbnail(it) == null }
        missing.forEachIndexed { i, item ->
            previewing.work({}) {
                if (round != previewRound) return@work
                val image = try { preview(item) }
                    catch (e: Exception) { null } catch (e: OutOfMemoryError) { null } // keeps the plain icon
                reply {
                    if (image != null) kept.put(name(item), image)
                    if (round == previewRound && (i % 5 == 4 || i == missing.size - 1)) ready()
                }
            }
        }
    }

    fun stopThumbnails() { previewRound++ }

    @Suppress("DEPRECATION") // loadThumbnail needs Android 10
    private fun preview(item: MediaItem): Bitmap? =
        if (item.video) MediaStore.Video.Thumbnails.getThumbnail(context.contentResolver, item.id, MediaStore.Video.Thumbnails.MINI_KIND, null)
        else size(item).let { (width, height) -> decode(item, sampleSize(width, height, THUMBNAIL, THUMBNAIL)) }

    /** Reads a photo for showing it as [choice], or in the format it seems to have. Gives up on one asked for before. */
    fun photo(item: MediaItem, choice: ViewFormat?, failed: (String) -> Unit, done: (Photo) -> Unit) {
        val round = ++photoRound
        reading.work({ if (round == photoRound) failed(it) }) {
            if (round != photoRound) return@work
            val (across, down) = size(item)
            val turned = item.rotation % 180 != 0
            val width = if (turned) down else across
            val height = if (turned) across else down
            val area = context.contentResolver.openInputStream(item.uri)?.buffered()?.use { readPano(it) }
            val format = choice ?: guessFormat(item.name, width, height, false, area)
            val memory = (context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager).memoryClass
            var sample = photoSample(width, height, format, photoBudget(memory))
            val image = try { decode(item, sample) } catch (e: OutOfMemoryError) { sample *= 2; decode(item, sample) }
            val photo = Photo(image, width, height, format, area)
            main.post { if (closed || round != photoRound) image.recycle() else done(photo) }
        }
    }

    /** Gives up on a photo that is being read. */
    fun stopPhoto() { photoRound++ }

    /** As in the file, before it is turned. */
    private fun size(item: MediaItem): Pair<Int, Int> {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        read(item, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("this phone cannot read the image")
        return bounds.outWidth to bounds.outHeight
    }

    private fun decode(item: MediaItem, sample: Int): Bitmap {
        val read = read(item, BitmapFactory.Options().apply { inSampleSize = sample }) ?: throw IOException("the image is damaged")
        // Some GIFs come with a palette, which OpenGL may not take.
        val image = if (read.config == Bitmap.Config.ARGB_8888) read
            else (read.copy(Bitmap.Config.ARGB_8888, false) ?: throw IOException("the image is damaged")).also { read.recycle() }
        if (item.rotation % 360 == 0) return image
        val turned = Bitmap.createBitmap(image, 0, 0, image.width, image.height,
            Matrix().apply { setRotate(item.rotation.toFloat()) }, true)
        if (turned !== image) image.recycle()
        return turned
    }

    private fun read(item: MediaItem, options: BitmapFactory.Options): Bitmap? =
        (context.contentResolver.openInputStream(item.uri) ?: throw IOException("the file is gone"))
            .use { BitmapFactory.decodeStream(it, null, options) }

    /** Call when VR ends. Nothing is called back after this. */
    fun close() {
        closed = true
        previewRound++
        photoRound++
        reading.shutdown()
        previewing.shutdown()
        kept.evictAll()
    }
}
