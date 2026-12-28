package org.opencardboardlink

import android.app.DownloadManager
import org.junit.Assert.*
import org.junit.Test

class DownloadInfoTest {
    @Test fun namesFromSitesAreMadeSafe() {
        assertEquals("photo 1.jpg", safeFileName("photo 1.jpg"))
        assertEquals("_.._etc_passwd", safeFileName("../../etc/passwd"))
        assertEquals("a_b.txt", safeFileName("a\\b.txt"))
        assertEquals("nomedia", safeFileName(".nomedia"))
        assertEquals("codgpj.exe", safeFileName("cod\u202Egpj\n.exe")) // hidden text direction change
        assertEquals("download", safeFileName(" .. "))
        val long = safeFileName("x".repeat(300) + ".mp3")
        assertEquals(100, long.length)
        assertTrue(long.endsWith(".mp3"))
    }

    @Test fun takenNamesGetANumber() {
        val taken = setOf("a.zip", "a (1).zip", "readme")
        assertEquals("b.zip", uniqueFileName("b.zip") { it in taken })
        assertEquals("a (2).zip", uniqueFileName("a.zip") { it in taken })
        assertEquals("readme (1)", uniqueFileName("readme") { it in taken })
    }

    @Test fun sizesAreReadable() {
        assertEquals("999 B", fileSize(999))
        assertEquals("1.5 KB", fileSize(1500))
        assertEquals("1.0 MB", fileSize(999_999))
        assertEquals("2500.0 GB", fileSize(2_500_000_000_000))
    }

    @Test fun statusIsDescribed() {
        fun text(status: Int, reason: Int = 0, done: Long = 0, total: Long = -1) =
            DownloadInfo(1, "a", status, reason, done, total).describe()
        assertEquals("25% of 4.0 MB", text(DownloadManager.STATUS_RUNNING, done = 1_000_000, total = 4_000_000))
        assertEquals("1.0 MB", text(DownloadManager.STATUS_RUNNING, done = 1_000_000)) // size unknown
        assertEquals("Failed: the site answered 404", text(DownloadManager.STATUS_FAILED, 404))
        assertEquals("Failed: not enough space", text(DownloadManager.STATUS_FAILED, DownloadManager.ERROR_INSUFFICIENT_SPACE))
        assertEquals("Waiting to start", text(DownloadManager.STATUS_PENDING))
    }
}
