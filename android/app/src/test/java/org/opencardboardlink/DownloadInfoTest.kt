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

    @Test fun onlyFinishedHarmlessFilesCanBeOpened() {
        fun kind(name: String, status: Int = DownloadManager.STATUS_SUCCESSFUL) = DownloadInfo(1, name, status, 0, 0, 0).kind
        assertEquals(FileKind.IMAGE, kind("a.b.JPG"))
        assertEquals(FileKind.TEXT, kind("notes (1).txt"))
        assertEquals(FileKind.VIDEO, kind("a.mp4"))
        assertEquals(FileKind.AUDIO, kind("a.mp3"))
        for (name in listOf("a.html", "a.svg", "a.xhtml", "a.xml", "a.apk", "jpg", "a.")) assertNull(name, kind(name))
        assertNull(kind("a.jpg", DownloadManager.STATUS_RUNNING))
        assertNull(kind("a.jpg", DownloadManager.STATUS_FAILED))
    }

    @Test fun textFilesAreDecoded() {
        fun text(bytes: ByteArray, length: Int = bytes.size) = decodeText(bytes, length)
        assertEquals("", text(ByteArray(0)))
        assertEquals("h\u00e9\n<b>\t", text("h\u00e9\r\n<b>\t\u0007".toByteArray()))
        assertEquals("ab", text("ab\u00e9".toByteArray(), 3)) // cut inside the last character
        assertEquals("h\u00e9", text("h\u00e9".toByteArray(Charsets.ISO_8859_1) + 'x'.code.toByte())?.dropLast(1))
        assertEquals("a", text("\uFEFFa".toByteArray()))
        assertEquals("a\u00e9", text("\uFEFFa\u00e9".toByteArray(Charsets.UTF_16LE)))
        assertEquals("a\u00e9", text("\uFEFFa\u00e9".toByteArray(Charsets.UTF_16BE)))
        assertNull(text(byteArrayOf(80, 75, 3, 0, 5)))
    }

    @Test fun redirectsStayOnTheWeb() {
        val from = java.net.URL("https://a.example/files/1?x=y")
        fun to(location: String?) = try { redirectTarget(from, location).toString() } catch (e: java.io.IOException) { null }
        assertEquals("https://a.example/files/2", to("2"))
        assertEquals("https://a.example/3", to("/3"))
        assertEquals("https://cdn.example/4", to("//cdn.example/4"))
        assertEquals("http://b.example/5", to("http://b.example/5"))
        for (bad in listOf(null, "ftp://b.example/", "file:///sdcard/a", "javascript:1", "https:///a", "http://127.0.0.1/", "//localhost:80/",
            "http://[::1]:38917/", "http://a@127.1/", "http://b.example\\@127.0.0.1/")) assertNull(bad, to(bad))
    }

    @Test fun playTimesAreReadable() {
        assertEquals("0:00", playTime(-1))
        assertEquals("1:05", playTime(65_900))
        assertEquals("1:02:03", playTime(3_723_000))
    }
}
