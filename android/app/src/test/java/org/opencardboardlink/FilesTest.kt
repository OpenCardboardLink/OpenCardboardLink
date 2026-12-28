package org.opencardboardlink

import java.io.File
import java.io.IOException
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class FilesTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun listsFoldersThenMatchingFiles() {
        for (name in listOf("b.JPG", "a.jpeg", "song.mp3", "notes.txt", ".hidden.jpg", "x.png")) temp.newFile(name)
        temp.newFolder("Zoo.mp3")
        temp.newFolder("camera")
        temp.newFolder(".thumbnails")
        fun names(media: Media) = listFolder(temp.root, media)!!.map { it.file.name }
        assertEquals(listOf("camera", "Zoo.mp3", "a.jpeg", "b.JPG"), names(Media.IMAGE))
        assertEquals(listOf("camera", "Zoo.mp3", "song.mp3"), names(Media.AUDIO))
    }

    @Test fun unreadableFolderIsNull() = assertNull(listFolder(File(temp.root, "missing"), Media.IMAGE))

    @Test fun failedReplacementKeepsTheOldFile() {
        val target = temp.newFile("background.mp3").apply { writeText("old") }
        assertThrows(IOException::class.java) { replaceFile(target) { it.writeText("half"); throw IOException("full") } }
        assertEquals("old", target.readText())
        replaceFile(target) { it.writeText("new") }
        assertEquals("new", target.readText())
        assertEquals(1, temp.root.list()!!.size)
    }

    @Test fun imagesShrinkToFit() {
        assertEquals(1, sampleSize(4096, 2048, 4096, 4096))
        assertEquals(2, sampleSize(4097, 2048, 4096, 4096))
        assertEquals(4, sampleSize(3000, 8000, 2048, 2048))
    }

    @Test fun photosAreNotStretchedAllAround() {
        assertTrue(isPanorama(5376, 2688))
        assertFalse(isPanorama(4000, 3000))
        assertEquals(1024 to 768, photoSize(4000, 3000, 3072))
        assertEquals(576 to 768, photoSize(3000, 4000, 3072)) // portrait: limited by height
        assertEquals(1024 to 102, photoSize(5000, 500, 3072)) // wide: limited by width
    }
}
