package org.opencardboardlink

import android.app.DownloadManager
import java.io.IOException
import java.net.URL
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.Locale

/** How the browser shows a finished download itself. */
enum class FileKind(vararg val extensions: String) {
    IMAGE("jpg", "jpeg", "png", "gif", "webp", "bmp"),
    TEXT("txt", "log", "md", "csv", "json", "srt"),
    VIDEO("mp4", "m4v", "webm", "mkv", "3gp"),
    AUDIO("mp3", "m4a", "aac", "ogg", "wav", "flac"),
}

/** One row of the browser's downloads list. [status] and [reason] are DownloadManager constants. */
data class DownloadInfo(val id: Long, val name: String, val status: Int, val reason: Int, val done: Long, val total: Long) {
    val finished get() = status == DownloadManager.STATUS_SUCCESSFUL
    val failed get() = status == DownloadManager.STATUS_FAILED
    /** Null when it is not finished or the browser cannot show it. Web pages and SVG are left out on purpose. */
    val kind get() = name.substringAfterLast('.', "").lowercase(Locale.ROOT).let { extension ->
        if (finished) FileKind.values().firstOrNull { extension in it.extensions } else null
    }

    fun describe(): String = when (status) {
        DownloadManager.STATUS_SUCCESSFUL -> if (total > 0) fileSize(total) else "Done"
        DownloadManager.STATUS_FAILED -> "Failed: " + when (reason) {
            DownloadManager.ERROR_INSUFFICIENT_SPACE -> "not enough space"
            DownloadManager.ERROR_DEVICE_NOT_FOUND -> "storage not available"
            DownloadManager.ERROR_HTTP_DATA_ERROR -> "connection lost"
            in 400..599 -> "the site answered $reason"
            else -> "error $reason"
        }
        DownloadManager.STATUS_PAUSED -> "Waiting for the network"
        DownloadManager.STATUS_RUNNING ->
            if (total > 0) "${done * 100 / total}% of ${fileSize(total)}" else fileSize(done)
        else -> "Waiting to start"
    }
}

fun fileSize(bytes: Long): String {
    if (bytes < 1000) return "$bytes B"
    var size = bytes / 1000.0
    var unit = 0
    while (size >= 999.95 && unit < 2) { size /= 1000; unit++ }
    return String.format(Locale.ROOT, "%.1f %s", size, listOf("KB", "MB", "GB")[unit])
}

/** Makes a file name chosen by a web site safe to save and to show: no paths, hidden files or invisible characters. */
fun safeFileName(name: String): String {
    val clean = name.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
        .replace(Regex("[\\\\/:*?\"<>|]"), "_").trim().trimStart('.').trim()
    if (clean.isEmpty()) return "download"
    if (clean.length <= 100) return clean
    val extension = clean.substringAfterLast('.', "").take(10)
    return if (extension.isEmpty()) clean.take(100) else clean.take(99 - extension.length) + "." + extension
}

/** Adds a number to [name] when it is [taken], so a download never replaces another file. */
fun uniqueFileName(name: String, taken: (String) -> Boolean): String {
    if (!taken(name)) return name
    val dot = name.lastIndexOf('.').takeIf { it > 0 } ?: name.length
    return generateSequence(1) { it + 1 }.map { "${name.substring(0, dot)} ($it)${name.substring(dot)}" }.first { !taken(it) }
}

/**
 * The first [length] of [bytes] as text, or null when they are not text. They may end in the middle of a character.
 * Text that is not Unicode is read as Latin-1.
 */
fun decodeText(bytes: ByteArray, length: Int): String? {
    fun at(i: Int) = if (i < length) bytes[i].toInt() and 0xff else -1
    val (charset, skip) = when {
        at(0) == 0xef && at(1) == 0xbb && at(2) == 0xbf -> Charsets.UTF_8 to 3
        at(0) == 0xff && at(1) == 0xfe -> Charsets.UTF_16LE to 2
        at(0) == 0xfe && at(1) == 0xff -> Charsets.UTF_16BE to 2
        else -> Charsets.UTF_8 to 0
    }
    if (charset == Charsets.UTF_8 && (0 until length).any { bytes[it].toInt() == 0 }) return null
    val out = CharBuffer.allocate(length + 1)
    val result = charset.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
        .decode(ByteBuffer.wrap(bytes, skip, length - skip), out, false)
    val text = if (result.isError) String(bytes, 0, length, Charsets.ISO_8859_1) else { out.flip(); out.toString() }
    return text.replace("\r\n", "\n").replace('\r', '\n').filter { it == '\n' || it == '\t' || !it.isISOControl() }
}

/** Where a site redirects a download from [url] to. Throws if that is no web address, or on this phone. */
fun redirectTarget(url: URL, location: String?): URL {
    val next = URL(url, location ?: throw IOException("the site did not say where the file is"))
    if (next.protocol != "http" && next.protocol != "https" || next.host.isNullOrEmpty() || isLoopback(next.host))
        throw IOException("the site leads to an address that is not allowed")
    return next
}

/** Milliseconds as 1:05 or 1:02:03. */
fun playTime(millis: Int): String {
    val seconds = maxOf(0, millis) / 1000
    val short = String.format(Locale.ROOT, "%d:%02d", seconds / 60 % 60, seconds % 60)
    return if (seconds < 3600) short else String.format(Locale.ROOT, "%d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60)
}
