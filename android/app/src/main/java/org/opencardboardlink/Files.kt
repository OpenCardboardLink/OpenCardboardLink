package org.opencardboardlink

import java.io.File
import java.io.IOException

/** File picker logic without Android dependencies, so it is unit tested. */

enum class Media(val label: String, val extensions: Set<String>) {
    IMAGE("JPG", setOf("jpg", "jpeg")),
    AUDIO("MP3", setOf("mp3")),
    HOME("3D home", setOf("oclhome", "zip", "glb", "ovrscene", "apk")),
}

class Entry(val file: File, val folder: Boolean)

/** The visible folders, then the files of the wanted type, each by name. Null when the folder cannot be read. */
fun listFolder(folder: File, media: Media): List<Entry>? {
    val files = folder.listFiles() ?: return null
    return files.filter { !it.name.startsWith(".") }
        .map { Entry(it, it.isDirectory) }
        .filter { it.folder || it.file.extension.lowercase() in media.extensions }
        .sortedWith(compareBy({ !it.folder }, { it.file.name.lowercase() }))
}

/** Writes [target] through a temporary file, so a failure keeps the old one. */
fun replaceFile(target: File, write: (File) -> Unit) {
    val temporary = File(target.path + ".tmp")
    try {
        write(temporary)
        if (!temporary.renameTo(target)) throw IOException("cannot save the file")
    } finally { temporary.delete() }
}

/** The power of two to shrink an image by so that it fits. */
fun sampleSize(width: Int, height: Int, maxWidth: Int, maxHeight: Int): Int {
    var sample = 1
    while (width / sample > maxWidth || height / sample > maxHeight) sample *= 2
    return sample
}

/** A 360 image covers twice as many degrees across as down. */
fun isPanorama(width: Int, height: Int) = width.toFloat() / height in 1.9f..2.1f

/** Size of an ordinary photo on a 360 image [canvas] pixels wide: at most 120 degrees across and 90 down. */
fun photoSize(width: Int, height: Int, canvas: Int): Pair<Int, Int> {
    val scale = minOf(canvas / 3f / width, canvas / 4f / height)
    return maxOf(1, Math.round(width * scale)) to maxOf(1, Math.round(height * scale))
}
