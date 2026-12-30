package org.opencardboardlink

import kotlin.math.abs
import org.junit.Assert.*
import org.junit.Test

class ScenesTest {
    private fun picture(scene: Scene, width: Int = scene.width, seed: Long = 20): List<IntArray> {
        val image = SceneImage(scene, width, seed)
        return List(image.height) { y -> IntArray(width).also { image.row(y, it) } }
    }

    private val pictures by lazy { Scene.values().associateWith { picture(it) } }

    private fun parts(color: Int) = listOf(color shr 16 and 255, color shr 8 and 255, color and 255)
    private fun difference(a: Int, b: Int) = parts(a).zip(parts(b)).maxOf { (p, q) -> abs(p - q) }
    private fun List<IntArray>.column(x: Int) = map { it[x] }
    /** The mean difference between neighbors in two columns. */
    private fun List<IntArray>.step(a: Int, b: Int) = column(a).zip(column(b)).map { (p, q) -> difference(p, q) }.average()

    @Test fun storedChoiceIsFoundAgain() {
        for (scene in Scene.values()) assertEquals(scene, Scene.load(scene.key))
        assertEquals(listOf("night", "dusk", "room", "dark"), Scene.values().map { it.key }) // stored on phones
    }

    @Test fun unknownChoiceMeansThePicture() {
        for (saved in listOf(null, "", "NIGHT", "beach")) assertNull(Scene.load(saved))
    }

    @Test fun picturesArePanoramasOfBoundedSize() {
        for ((scene, rows) in pictures) {
            assertTrue(isPanorama(scene.width, rows.size))
            assertTrue(scene.width <= 2048)
            assertTrue(rows.all { row -> row.all { it ushr 24 == 255 } })
        }
    }

    @Test fun sameSeedGivesTheSamePicture() {
        for (scene in Scene.values()) {
            val again = picture(scene, 256)
            picture(scene, 256).forEachIndexed { y, row -> assertArrayEquals(row, again[y]) }
        }
        assertFalse(picture(Scene.NIGHT, 256, 1).zip(picture(Scene.NIGHT, 256, 2)).all { (a, b) -> a.contentEquals(b) })
    }

    @Test fun rowsDoNotDependOnTheirOrder() {
        for (scene in Scene.values()) {
            val image = SceneImage(scene, 256)
            val row = IntArray(256)
            for (y in image.height - 1 downTo 0) {
                image.row(y, row)
                if (y % 16 == 0) assertArrayEquals(picture(scene, 256)[y], row)
            }
        }
    }

    @Test fun endsMeetBehindTheViewer() {
        for ((scene, rows) in pictures) {
            val w = scene.width
            val ordinary = (1..20).maxOf { rows.step(it, it + 1) }
            assertTrue("$scene", rows.step(w - 1, 0) <= ordinary + 0.2)
        }
    }

    @Test fun oneColorRightAboveAndBelow() {
        for ((scene, rows) in pictures) for (y in listOf(0, rows.size - 1))
            assertTrue("$scene", rows[y].all { difference(it, rows[y][0]) <= 1 })
    }

    @Test fun darkEnoughBehindMenus() {
        for ((scene, rows) in pictures) {
            val light = rows.flatMap { row -> row.map { parts(it).max() } }
            assertTrue("$scene", light.average() < 60)
            assertTrue("$scene", light.count { it > 110 } < light.size / 500) // stars only
            assertTrue("$scene", light.min() >= 8) // pure black smears on OLED screens when the head turns
        }
    }

    @Test fun starsStayAboveTheHills() {
        val rows = pictures.getValue(Scene.NIGHT)
        fun bright(from: Int, to: Int) = (from until to).sumOf { y -> rows[y].count { parts(it).max() > 90 } }
        assertTrue(bright(0, rows.size / 2) > 100)
        assertEquals(0, bright(rows.size / 2, rows.size))
    }
}
