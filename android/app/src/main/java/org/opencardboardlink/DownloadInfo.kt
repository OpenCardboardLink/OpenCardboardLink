package org.opencardboardlink

import android.app.DownloadManager
import java.util.Locale

/** One row of the browser's downloads list. [status] and [reason] are DownloadManager constants. */
data class DownloadInfo(val id: Long, val name: String, val status: Int, val reason: Int, val done: Long, val total: Long) {
    val finished get() = status == DownloadManager.STATUS_SUCCESSFUL
    val failed get() = status == DownloadManager.STATUS_FAILED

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
