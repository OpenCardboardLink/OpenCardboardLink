package org.opencardboardlink

import android.content.Context
import android.graphics.*
import android.media.ExifInterface
import android.media.MediaPlayer
import android.util.Log
import java.io.File
import java.io.IOException

private const val MAX_WIDTH = 4096
private const val PHOTO_CANVAS = 3072

/** The 360 image around the viewer. [front] is the horizontal position in it that faces the viewer. */
class Backdrop(val image: Bitmap, val front: Float)

/**
 * The background image and sound the user chose, kept as private copies so they survive the original being
 * moved or deleted. The functions that read or write files are slow: call them off the main thread.
 */
class CustomMedia(private val context: Context) {
    private val image = File(context.filesDir, "background.jpg")
    private val audio = File(context.filesDir, "background.mp3")
    val hasImage get() = image.exists()
    val hasAudio get() = audio.exists()

    private val home = File(context.filesDir, "home")
    val hasHome get() = home.exists()

    fun removeHome() { home.deleteRecursively() }

    /** A home that is ready to be shown. */
    class Home(val spec: HomeSpec, val model: HomeModel?, val traveler: Traveler?, val sky: Backdrop?, val sound: File?)

    /** Unpacks a home from a file and opens it. If that fails, the one from before stays. */
    fun importHome(source: File): Home {
        val next = File(context.filesDir, "home.new")
        val before = File(context.filesDir, "home.old")
        next.deleteRecursively()
        before.deleteRecursively()
        try {
            if (!next.mkdirs()) throw IOException("no space for it")
            HomeFiles.unpack(source, next)
            HomeFiles.open(next).sound?.let { sound ->
                try { HomeSound.prepare(sound, next) } catch (e: Exception) { Log.w("CustomMedia", "The home's sound", e) } // perhaps it still plays
            }
            home.renameTo(before)
            if (!next.renameTo(home)) { before.renameTo(home); throw IOException("it cannot be saved") }
            try { return openHome() } catch (e: Throwable) { home.deleteRecursively(); before.renameTo(home); throw e }
        } finally { next.deleteRecursively(); before.deleteRecursively() }
    }

    fun openHome(): Home {
        val spec = HomeFiles.open(home)
        val model = spec.model?.let { Gltf.read(it, home, spec.floor, spec.hidden) }
        val sky = spec.sky?.let { Backdrop(readJpeg(it, MAX_WIDTH, MAX_WIDTH), 0.5f) }
        val sound = File(home, HomeSound.STEREO).takeIf { it.exists() } ?: spec.sound
        return Home(spec, model, model?.let { Traveler(spec, Ground(it.solid, it.walkable)) }, sky, sound)
    }

    fun removeImage() { image.delete() }
    fun removeAudio() { audio.delete() }

    /** The chosen image, or null when there is none or it cannot be read. */
    fun loadImage(): Backdrop? = if (!hasImage) null else BitmapFactory.decodeFile(image.path)?.let { Backdrop(it, 0.5f) }

    // Bundled image: the ocean view faces the viewer.
    fun defaultImage() = Backdrop(context.assets.open("bg.jpg").use { BitmapFactory.decodeStream(it)!! }, 0.8f)

    /** Draws a scene. Only one row is held besides the bitmap. */
    fun sceneImage(scene: Scene): Backdrop {
        val drawing = SceneImage(scene)
        val bitmap = Bitmap.createBitmap(drawing.width, drawing.height, Bitmap.Config.ARGB_8888)
        val row = IntArray(drawing.width)
        for (y in 0 until drawing.height) { drawing.row(y, row); bitmap.setPixels(row, 0, row.size, 0, y, row.size, 1) }
        return Backdrop(bitmap, 0.5f)
    }

    /** Saves a JPG as the background. Ordinary photos are placed ahead of the viewer instead of stretched all around. */
    fun importImage(source: File): Backdrop {
        val (width, height) = jpegSize(source)
        val panorama = isPanorama(width, height)
        val limit = if (panorama) MAX_WIDTH else MAX_WIDTH / 2
        val decoded = readJpeg(source, limit, limit)
        val result = if (panorama) decoded else surround(decoded)
        replaceFile(image) { file ->
            file.outputStream().use {
                if (!result.compress(Bitmap.CompressFormat.JPEG, 92, it)) throw IOException("cannot save the image")
            }
        }
        return Backdrop(result, 0.5f)
    }

    private fun surround(photo: Bitmap): Bitmap {
        val canvas = Bitmap.createBitmap(PHOTO_CANVAS, PHOTO_CANVAS / 2, Bitmap.Config.ARGB_8888)
        val (w, h) = photoSize(photo.width, photo.height, PHOTO_CANVAS)
        val left = (canvas.width - w) / 2
        val top = (canvas.height - h) / 2
        Canvas(canvas).apply {
            drawColor(Color.rgb(14, 15, 18))
            drawBitmap(photo, null, Rect(left, top, left + w, top + h), Paint(Paint.FILTER_BITMAP_FLAG))
        }
        return canvas
    }

    /** Saves an MP3 as the background sound, after checking that this phone can play it. */
    fun importAudio(source: File) = replaceFile(audio) { file ->
        source.copyTo(file, overwrite = true)
        val player = MediaPlayer()
        try { player.setDataSource(file.path); player.prepare() } finally { player.release() }
    }

    /** A prepared looping player for a home's sound, or else the chosen one, or else the bundled one. */
    fun player(custom: Boolean, home: File? = null): MediaPlayer {
        val player = MediaPlayer()
        try {
            if (home != null) player.setDataSource(home.path)
            else if (custom) player.setDataSource(audio.path)
            else context.assets.openFd("bg.mp3").use { player.setDataSource(it.fileDescriptor, it.startOffset, it.length) }
            player.isLooping = true
            player.prepare()
            return player
        } catch (e: Exception) { player.release(); throw e }
    }
}

private fun jpegSize(file: File): Pair<Int, Int> {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, bounds)
    if (bounds.outMimeType != "image/jpeg" || bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("not a JPG image")
    return bounds.outWidth to bounds.outHeight
}

/** Reads a JPG the right way up, shrunk to fit. */
fun readJpeg(file: File, maxWidth: Int, maxHeight: Int): Bitmap {
    val (width, height) = jpegSize(file)
    val options = BitmapFactory.Options().apply { inSampleSize = sampleSize(width, height, maxWidth, maxHeight) }
    val bitmap = BitmapFactory.decodeFile(file.path, options) ?: throw IOException("the image is damaged")
    val degrees = when (ExifInterface(file.path).getAttributeInt(ExifInterface.TAG_ORIENTATION, 0)) {
        ExifInterface.ORIENTATION_ROTATE_90 -> 90f
        ExifInterface.ORIENTATION_ROTATE_180 -> 180f
        ExifInterface.ORIENTATION_ROTATE_270 -> 270f
        else -> return bitmap
    }
    return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { setRotate(degrees) }, true)
}
