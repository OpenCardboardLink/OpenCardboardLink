package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.InputStream

class MediaTest {
    private fun item(id: Long, name: String = "$id.jpg", folder: String = "a", time: Long = id) =
        MediaItem(id, false, name, folder, "Folder $folder", time, size = 1000 + id)
    private fun Gallery.names() = onPage.map { it.label }

    @Test fun namesAreInNaturalOrder() {
        val sorted = listOf("Part 10", "part 2", "Part 02b", "Part", "a", "B").sortedWith(::compareNames)
        assertEquals(listOf("a", "B", "Part", "part 2", "Part 02b", "Part 10"), sorted)
        assertTrue(compareNames("1" + "0".repeat(30), "9") > 0) // longer than any number type
        assertEquals(0, compareNames("", ""))
    }

    @Test fun foldersThenTheirItems() {
        val gallery = Gallery(2)
        assertTrue(gallery.empty)
        assertFalse(gallery.back())
        gallery.load(listOf(item(1), item(2, folder = "b"), item(3), item(4)))
        assertEquals(listOf("All", "Folder a"), gallery.names())
        assertEquals(2, gallery.pages)
        assertTrue(gallery.turn(1))
        assertFalse(gallery.turn(1))
        gallery.open(gallery.onPage[0].folder!!)
        assertEquals(listOf("2.jpg"), gallery.names())
        assertTrue(gallery.back())
        assertEquals(1, gallery.page)
        gallery.turn(-1)
        gallery.open(gallery.onPage[1].folder!!)
        assertEquals(listOf("4.jpg", "3.jpg"), gallery.names())
        assertNull(gallery.beside(1))
        gallery.show(item(3))
        assertEquals(1L, gallery.beside(1)?.id)
        assertEquals(4L, gallery.beside(-1)?.id)
        gallery.show(item(1))
        assertEquals(1, gallery.page)
        assertNull(gallery.beside(1))
        gallery.sort(MediaOrder.OLDEST)
        assertEquals(listOf("1.jpg", "3.jpg"), gallery.names())
    }

    @Test fun oneFolderNeedsNoList() {
        val gallery = Gallery(2)
        gallery.load(listOf(item(1), item(2)))
        assertEquals(listOf("2.jpg", "1.jpg"), gallery.names())
        assertFalse(gallery.back())
    }

    @Test fun reloadingKeepsThePlace() {
        val gallery = Gallery(1)
        val items = listOf(item(1), item(2), item(3, folder = "b"))
        gallery.load(items)
        gallery.open(gallery.folders[1])
        gallery.show(items[0])
        assertEquals(1, gallery.page)
        gallery.load(items.drop(1))
        assertEquals("a", gallery.folder?.id)
        assertEquals(0, gallery.page)
        assertNull(gallery.current)
        gallery.load(listOf(item(3, folder = "b"), item(4, folder = "c")))
        assertNull(gallery.folder)
        gallery.load(emptyList())
        assertEquals(1, gallery.pages)
        assertTrue(gallery.onPage.isEmpty())
    }

    private fun guess(name: String, width: Int = 1920, height: Int = 1080, video: Boolean = true, pano: PanoArea? = null) =
        guessFormat(name, width, height, video, pano)

    @Test fun formatsFromNames() {
        val side = ViewFormat(Around.FLAT, Stereo.SIDE)
        val stacked = ViewFormat(Around.FLAT, Stereo.STACKED)
        assertEquals(ViewFormat(Around.FULL, Stereo.STACKED), guess("Dive_360_TB.mp4", 3840, 3840))
        assertEquals(ViewFormat(Around.FULL, Stereo.SIDE), guess("coaster 360x180_3dh.mp4"))
        assertEquals(ViewFormat(Around.FULL, Stereo.STACKED), guess("coaster-360_3dv.mp4"))
        assertEquals(ViewFormat(Around.HALF, Stereo.SIDE), guess("trip_180x180_3dh_LR.mp4"))
        assertEquals(ViewFormat(Around.HALF, Stereo.SIDE), guess("clip.vr180.mp4", 5760, 2880))
        assertEquals(ViewFormat(Around.HALF, Stereo.SIDE, swapped = true), guess("VR180_RL.mp4"))
        assertEquals(ViewFormat(Around.HALF), guess("dome 180.mp4", 2048, 2048))
        assertEquals(side.copy(squeezed = true), guess("Movie.2010.3D.HSBS.1080p.mkv", 1920, 800))
        assertEquals(side.copy(squeezed = true), guess("Movie.3D.Half-SBS.mkv", 3840, 1080))
        assertEquals(side.copy(squeezed = true), guess("Movie SBS H.264.mkv"))
        assertEquals(side, guess("Movie Full SBS.mkv"))
        assertEquals(side, guess("Movie_SBS.mkv", 3840, 1080))
        assertEquals(stacked.copy(squeezed = true), guess("Movie.3D.OU.mkv"))
        assertEquals(stacked, guess("Movie.3D.TAB.mkv", 1920, 2160))
        assertEquals(stacked.copy(swapped = true), guess("3D_BT.mkv", 1920, 2160))
        assertEquals(side, guess("garden_3D_LR.jpg", 6000, 2000, false))
    }

    @Test fun ordinaryNamesStayFlat() {
        for (name in listOf("IMG_360.jpg", "IMG_0180.jpg", "photo-LR.jpg", "mer ou montagne.jpg", "36012.jpg", "clip 360p.mp4", "h.jpg", "", ".", "..."))
            for (video in listOf(true, false)) assertEquals(name, ViewFormat.FLAT, guess(name, 4000, 3000, video))
    }

    @Test fun formatsFromSizes() {
        assertEquals(ViewFormat(Around.FULL), guess("VID_1.mp4", 3840, 1920))
        assertEquals(ViewFormat.FLAT, guess("VID_1.mp4", 2160, 1080)) // a phone
        assertEquals(ViewFormat(Around.FULL, Stereo.STACKED), guess("VID_1.mp4", 4096, 4096))
        assertEquals(ViewFormat(Around.FLAT, Stereo.SIDE), guess("VID_1.mp4", 3840, 1080))
        assertEquals(ViewFormat(Around.FULL), guess("R0010.jpg", 5376, 2688, false))
        assertEquals(ViewFormat.FLAT, guess("pano.jpg", 9000, 2000, false))
        assertEquals(ViewFormat.FLAT, guess("x.jpg", 0, 0, false))
    }

    @Test fun formatsFromPanoramaData() {
        assertEquals(ViewFormat(Around.FULL), guess("a.jpg", 5000, 1000, false, PanoArea(0f, 0.3f, 1f, 0.4f)))
        assertEquals(ViewFormat(Around.FULL, Stereo.STACKED), guess("a.jpg", 4000, 4000, false, PanoArea.FULL))
    }

    private fun jpeg(vararg segments: Pair<Int, ByteArray>, end: Boolean = true): InputStream {
        val out = ByteArrayOutputStream()
        out.write(0xFF); out.write(0xD8)
        for ((marker, data) in segments) {
            out.write(0xFF); out.write(marker)
            out.write((data.size + 2) shr 8); out.write((data.size + 2) and 255)
            out.write(data)
        }
        if (end) { out.write(0xFF); out.write(0xDA); out.write(ByteArray(100) { -1 }) }
        return out.toByteArray().inputStream()
    }
    private fun xmp(text: String) = 0xE1 to ("http://ns.adobe.com/xap/1.0/\u0000$text").toByteArray()

    @Test fun readsPanoramaData() {
        val attributes = """<rdf:Description GPano:ProjectionType="equirectangular" GPano:FullPanoWidthPixels="4000"
            GPano:FullPanoHeightPixels='2000' GPano:CroppedAreaImageWidthPixels="2000" GPano:CroppedAreaImageHeightPixels="1000"
            GPano:CroppedAreaLeftPixels="1000" GPano:CroppedAreaTopPixels="500"/>"""
        val area = PanoArea(0.25f, 0.25f, 0.5f, 0.5f)
        assertEquals(area, readPano(jpeg(0xE0 to ByteArray(14), 0xE1 to "Exif\u0000\u0000".toByteArray(), xmp(attributes))))
        val elements = Regex("GPano:(\\w+)=[\"'](\\w+)[\"']").findAll(attributes).joinToString("") {
            "<GPano:${it.groupValues[1]}>${it.groupValues[2]}</GPano:${it.groupValues[1]}>" }
        assertEquals(area, readPano(jpeg(xmp(elements))))
        assertEquals(PanoArea.FULL, readPano(jpeg(xmp("GPano:ProjectionType=\"equirectangular\""))))
    }

    @Test fun badPanoramaDataIsHarmless() {
        assertNull(readPano(ByteArray(0).inputStream()))
        assertNull(readPano("not a picture".toByteArray().inputStream()))
        assertNull(readPano(jpeg(0xE0 to ByteArray(14), end = false)))
        assertNull(readPano(jpeg(xmp("GPano:ProjectionType=\"cylindrical\" GPano:FullPanoWidthPixels=\"9\""))))
        assertNull(readPano(jpeg(xmp("nothing here"))))
        assertNull(readPano(jpeg(*Array(100) { 0xE2 to ByteArray(10) }, xmp("GPano:ProjectionType=\"equirectangular\""))))
        assertNull(readPano(byteArrayOf(-1, -40, -1, -31, 0, 0).inputStream())) // a length below its own size
        assertNull(readPano(byteArrayOf(-1, -40, -1, -31, -1, -1, 1).inputStream())) // cut off
        for (text in listOf("GPano:", "GPano:ProjectionType", "GPano:ProjectionType=", "GPano:ProjectionType=\"")) parsePano(text)
        fun crop(value: String) = parsePano("GPano:FullPanoWidthPixels=\"100\" GPano:FullPanoHeightPixels=\"50\" GPano:CroppedAreaLeftPixels=\"$value\"")
        for (value in listOf("NaN", "-5", "1e30", "Infinity", "60", "x")) assertEquals(PanoArea.FULL, crop(value))
    }

    @Test fun photosFitIntoMemory() {
        val around = ViewFormat(Around.FULL)
        assertEquals(2, photoSample(4000, 3000, ViewFormat.FLAT, 16_000_000))
        assertEquals(1, photoSample(4000, 2000, ViewFormat(Around.FLAT, Stereo.SIDE), 16_000_000))
        assertEquals(1, photoSample(5376, 2688, around, 16_000_000))
        assertEquals(2, photoSample(7776, 3888, around, 16_000_000))
        assertEquals(4, photoSample(20000, 100, around, 16_000_000))
        assertTrue(photoSample(Int.MAX_VALUE, Int.MAX_VALUE, around, 4_000_000) > 1)
        assertEquals(12_582_912, photoBudget(192))
        assertEquals(16_000_000, photoBudget(512))
    }

    @Test fun remembersFormatsAndPlaces() {
        var text = ""
        val memory = MediaMemory(null) { text = it }
        val film = item(1, "a film.mp4")
        val format = ViewFormat(Around.HALF, Stereo.SIDE, swapped = true)
        memory.choose(film, format)
        memory.stopped(film, 600_000, 3_600_000)
        val again = MediaMemory(text) {}
        assertEquals(format, again.format(film))
        assertEquals(600_000L, again.resume(film))
        assertNull(again.format(item(2)))
        assertEquals(600_000L, again.resume(film.copy(id = 99))) // Android numbered it again
        memory.stopped(film, 3_590_000, 3_600_000) // the credits
        assertEquals(0L, memory.resume(film))
        assertEquals(format, memory.format(film))
        memory.stopped(film, 5_000, 3_600_000)
        assertEquals(0L, memory.resume(film))
        memory.clear()
        assertEquals("", text)
    }

    @Test fun forgetsTheOldest() {
        var text = ""
        val memory = MediaMemory(null) { text = it }
        for (i in 1L..301) memory.stopped(item(i), 20_000, 100_000)
        assertEquals(0L, memory.resume(item(1)))
        assertEquals(20_000L, memory.resume(item(2)))
        assertEquals(300, text.lines().size)
        assertEquals(20_000L, MediaMemory(text) {}.resume(item(301)))
    }

    @Test fun damagedMemoryIsLeftOut() {
        val key = item(1).key
        for (line in listOf("", "x", "$key - -5", "$key FULL,NONE,0,0 9x", "$key - 9 9", "$key a b c", " - 5"))
            assertEquals(line, 0L, MediaMemory(line) {}.resume(item(1)))
        assertNull(MediaMemory("$key FULL,MONO,1,0 20000") {}.format(item(1))) // no such format
        assertEquals(20_000L, MediaMemory("$key FULL,MONO,1,0 20000") {}.resume(item(1)))
    }

    @Test fun seekPressesAddUp() {
        val aim = SeekAim()
        assertTrue(aim.by(10_000, 50_000, 100_000, 0))
        assertEquals(60_000L, aim.shown(50_000, 10))
        assertFalse(aim.by(10_000, 50_000, 100_000, 100))
        assertEquals(70_000L, aim.target)
        assertTrue(aim.arrived()) // goes on to the newer target
        assertFalse(aim.arrived())
        assertEquals(65_000L, aim.shown(65_000, 200)) // where the player stopped short
        assertTrue(aim.by(10_000, 65_000, 100_000, 1000))
        assertEquals(80_000L, aim.target)
        aim.arrived()
        assertTrue(aim.by(-10_000, 79_000, 100_000, 9000))
        assertEquals(69_000L, aim.target)
        aim.arrived()
        aim.to(200_000, 100_000, 20_000)
        assertEquals(99_500L, aim.target)
        assertEquals(40_000L, aim.shown(40_000, 30_000)) // the player never answered
        assertTrue(aim.to(-5, 100_000, 30_000))
        assertEquals(0L, aim.target)
    }

    @Test fun timesAndErrors() {
        assertEquals("0:00", playClock(-1))
        assertEquals("4:05", playClock(245_999))
        assertEquals("1:02:09", playClock(3_729_000))
        assertTrue("cannot play this kind" in playError(1, -1010))
        assertTrue("(1, -99)" in playError(1, -99))
    }

    @Test fun windingGetsFasterInARow() {
        val winding = Winding()
        assertEquals(10_000L, winding.press(1))
        winding.release()
        assertEquals(0L, winding.update(1f))
        assertEquals(-10_000L, winding.press(-1))
        winding.release()
        winding.update(2f)
        val row = (1..11).map { winding.press(1).also { winding.release(); winding.update(0.2f) } }
        assertEquals(List(4) { 10_000L } + List(6) { 30_000L } + 60_000L, row)
        winding.update(2f)
        assertEquals(10_000L, winding.press(1)) // after a pause it starts small again
    }

    @Test fun windingGoesOnWhileHeldButNotForever() {
        val winding = Winding()
        winding.press(-1)
        fun hold(seconds: Int) = (1..seconds * 50).map { winding.update(0.02f) }.filter { it != 0L }
        val first = hold(1)
        assertTrue(first.size in 2..3 && first.all { it < 0 })
        assertTrue(hold(20).size in 30..60)
        assertTrue(hold(5).isEmpty()) // its release never came
    }

    @Test fun buttonsWhileWatching() {
        for (action in Action.values()) assertNotEquals(action.name, MediaMove.PRESS_BAR, mediaMove(action, false))
        assertEquals(MediaMove.PRESS_PICTURE, mediaMove(Action.SELECT, false))
        assertEquals(MediaMove.SHOW_BAR, mediaMove(Action.DOWN, false))
        assertEquals(MediaMove.LATER, mediaMove(Action.RIGHT, false))
        assertEquals(MediaMove.ALONG_BAR, mediaMove(Action.RIGHT, true))
        assertEquals(MediaMove.LEAVE_BAR, mediaMove(Action.BACK, true))
        assertEquals(MediaMove.CLOSE, mediaMove(Action.BACK, false))
        for (onBar in listOf(true, false)) assertEquals(MediaMove.HOME, mediaMove(Action.HOME, onBar))
    }

    private fun rects(tiles: List<Tile>) =
        tiles.map { floatArrayOf(it.x, it.y + if (it.kind == Tile.Kind.DOCK) 800f else 0f, it.w, it.h) }
    private val fullDock = (0..7).map { dockTile(it, "$it", 0) {} }

    private fun assertUsable(tiles: List<Tile>) {
        for (a in tiles) for (b in tiles) if (a !== b) assertFalse("${a.label} ${b.label}", a.covers(b))
        for (tile in tiles) if (tile.kind != Tile.Kind.DOCK)
            assertTrue(tile.label, tile.x >= 0 && tile.y >= 0 && tile.x + tile.w <= 1280 && tile.y + tile.h <= 780)
        val all = rects(tiles)
        for (from in all.indices) {
            val reached = mutableSetOf(from)
            do {
                val before = reached.size
                for (at in reached.toList()) for (way in listOf(Action.LEFT, Action.RIGHT, Action.UP, Action.DOWN)) reached += neighbor(all, at, way)
            } while (reached.size > before)
            assertEquals("from ${tiles[from].label}", tiles.indices.toSet(), reached)
        }
    }

    @Test fun dpadReachesEverythingInTheGrid() {
        for (count in listOf(0, 1, 3, 7, 15)) for (inFolder in listOf(true, false)) for (order in MediaOrder.entries) {
            val grid = (0 until count).map { gridTile(it, "photo $it", Tile.Kind.FILE) {} }
            assertUsable(grid + galleryHeader(order, inFolder, {}, {}) + fullDock)
        }
    }

    @Test fun dpadReachesAllFormats() {
        var picked: ViewFormat? = ViewFormat.FLAT
        val now = ViewFormat(Around.FULL, Stereo.SIDE, swapped = true)
        val tiles = formatTiles(now, true, { picked = it }, {}, {})
        assertUsable(tiles + fullDock)
        assertEquals(tiles.size, tiles.map { it.label }.toSet().size)
        assertEquals(listOf("360 3D side by side"), tiles.filter { it.active }.map { it.label })
        tiles[0].run()
        assertNull(picked)
        tiles.first { it.label == "180" }.run()
        assertEquals(ViewFormat(Around.HALF, swapped = true), picked)
        assertEquals("Automatic", formatTiles(now, false, {}, {}, {}).single { it.active }.label)
    }

    @Test fun barWhileWatching() {
        for (video in listOf(true, false)) for (playing in listOf(true, false)) {
            val pressed = ArrayList<MediaButton>()
            val tiles = mediaDock(video, playing) { pressed += it }
            assertUsable(tiles + fullDock.takeLast(3))
            tiles.forEach { it.run() }
            assertEquals(MediaButton.entries, pressed)
        }
        assertEquals("Pause", mediaDock(true, true) {}[2].label)
    }
}
