package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test

class ViewerTest {
    // From Google's Cardboard SDK: cardboard_v1.cc, and the example link in cardboard.h.
    private val v1 = bytes("0a0c476f6f676c652c20496e632e120c43617264626f6172642076311d31082c3d258fc2753d2a10000020420000204200002042" +
        "0000204235295c0f3d3a08c1cae13e77be1f3e58006001")
    private val v2Code = "CgZHb29nbGUSEkNhcmRib2FyZCBJL08gMjAxNR0rGBU9JQHegj0qEAAASEIAAEhCAABIQgAASEJYADUpXA89OggeZnc-Ej6aPlAAYAM"
    private val v2Link = "https://google.com/cardboard/cfg?p=$v2Code"
    private val header = bytes("35587a2b") + byteArrayOf(0, 0, 0, v1.size.toByte())
    private val screen = ScreenSize(0.126f, 0.071f)

    private fun bytes(hex: String) = hex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    private fun float(tag: Int, value: Float) =
        byteArrayOf(tag.toByte()) + ByteArray(4) { (value.toRawBits() shr 8 * it).toByte() }

    private fun optics(viewer: Viewer, strength: Float = Lens.DEFAULT) = ViewerOptics.of(viewer, screen, strength)!!

    private fun near(expected: Viewer, actual: Viewer?) {
        assertNotNull(actual)
        assertEquals(expected.screenToLens, actual!!.screenToLens, 1e-5f)
        assertEquals(expected.betweenLenses, actual.betweenLenses, 1e-5f)
        assertEquals(expected.trayToLens, actual.trayToLens, 1e-5f)
        assertEquals(expected.alignment, actual.alignment)
        assertEquals(expected.fov, actual.fov)
        assertEquals(expected.distortion.size, actual.distortion.size)
        expected.distortion.zip(actual.distortion).forEach { (a, b) -> assertEquals(a, b, 1e-4f) }
    }

    /** The image position of the mesh's vertex at x, y. */
    private fun uv(mesh: FloatArray, x: Float, y: Float) = (mesh.indices step 5)
        .first { mesh[it] == x && mesh[it + 1] == y }.let { mesh[it + 3] to mesh[it + 4] }

    @Test fun readsGooglesOwnViewers() {
        near(Viewer.CARDBOARD_V1, Viewer.fromParams(v1))
        assertEquals("Google, Inc. Cardboard v1", Viewer.fromParams(v1)!!.name)
        near(Viewer.CARDBOARD_V2, Viewer.fromLink(v2Link))
        assertEquals("Google Cardboard I/O 2015", Viewer.fromLink(v2Link)!!.name)
        assertTrue(Viewer.PRESETS.all { it.valid })
    }

    @Test fun readsTheSavedFile() {
        near(Viewer.CARDBOARD_V1, Viewer.fromFile(header + v1))
        assertNull(Viewer.fromFile(byteArrayOf()))
        assertNull(Viewer.fromFile(header))
        assertNull(Viewer.fromFile(header + v1.copyOf(v1.size - 1)))
        assertNull(Viewer.fromFile(header.reversedArray() + v1))
        assertNull(Viewer.fromFile(bytes("35587a2bffffffff") + v1))
        assertNull(Viewer.fromFile(bytes("35587a2b7fffffff") + v1))
        assertNull(Viewer.fromFile(header + v1 + ByteArray(Viewer.MAX_FILE)))
    }

    @Test fun readsOnlyViewerLinks() {
        for (link in listOf(" http://google.com/cardboard/cfg?p=$v2Code\n", "google.com/cardboard/cfg?a=b&p=$v2Code#x",
            "HTTPS://Google.com/cardboard/cfg?p=$v2Code%3D"))
            near(Viewer.CARDBOARD_V2, Viewer.fromLink(link))
        assertEquals(Viewer.CARDBOARD_V1, Viewer.fromLink("http://g.co/cardboard"))
        for (link in listOf("", "https://goo.gl/cardboard", "https://google.com.evil.org/cardboard/cfg?p=$v2Code",
            "https://google.com/cardboard/cfg", "https://google.com/cardboard/cfg?p=", "https://google.com/cardboard/cfg?p=A",
            "https://google.com/cardboard/cfg?p=!!!!", "$v2Link===", "ftp://google.com/cardboard/cfg?p=$v2Code",
            v2Link + "A".repeat(5000)))
            assertNull(link, Viewer.fromLink(link))
    }

    @Test fun brokenBytesNeverCrash() {
        for (n in v1.indices) Viewer.fromParams(v1.copyOf(n))
        val random = java.util.Random(1)
        repeat(20000) {
            val data = v1.copyOf()
            repeat(1 + random.nextInt(4)) { data[random.nextInt(data.size)] = random.nextInt().toByte() }
            Viewer.fromParams(data)?.let { viewer ->
                assertTrue(viewer.valid)
                ViewerOptics.of(viewer, screen, 1f)?.mesh(0)?.forEach { value -> assertTrue(value.isFinite()) }
            }
        }
        assertNull(Viewer.fromParams(byteArrayOf()))
        assertNull(Viewer.fromParams(v1.copyOf(v1.size / 2)))
        assertNull(Viewer.fromParams(v1 + bytes("ffffffffffffffffffffff")))
        assertNull(Viewer.fromParams(v1 + bytes("7affffffff0f"))) // an unknown field of 4 GB
        assertNull(Viewer.fromParams(v1 + bytes("7b"))) // a group
        assertNull(Viewer.fromParams(v1 + bytes("5809"))) // no such alignment
        assertNull(Viewer.fromParams(v1 + ByteArray(3000)))
    }

    @Test fun refusesImpossibleMeasurements() {
        // A later value replaces an earlier one.
        assertEquals(0.05f, Viewer.fromParams(v1 + float(0x1d, 0.05f))!!.screenToLens, 0f)
        for (bad in listOf(Float.NaN, Float.POSITIVE_INFINITY, 0f, -0.04f, 4f))
            for (tag in listOf(0x1d, 0x25, 0x35)) assertNull(Viewer.fromParams(v1 + float(tag, bad)))
        assertNull(Viewer.fromParams(v1 + float(0x3d, Float.NaN)))
        assertNull(Viewer.fromParams(v1 + float(0x2d, 40f))) // a fifth angle
        var many = v1
        repeat(6) { many += float(0x3d, 0.01f) }
        assertEquals(8, Viewer.fromParams(many)!!.distortion.size)
        assertNull(Viewer.fromParams(many + float(0x3d, 0.01f)))
    }

    @Test fun refusesAViewerThatHidesThePicture() {
        val v1 = Viewer.CARDBOARD_V1
        fun load(viewer: Viewer) = Viewer.load(viewer.save())
        for (side in 0..3) assertNull(load(v1.copy(fov = List(4) { if (it == side) 1f else 40f })))
        // The two pictures would be too near or too far from each other to become one.
        for (apart in listOf(0.03f, 0.1f)) assertNull(load(v1.copy(betweenLenses = apart)))
        assertNull(load(v1.copy(screenToLens = 0.015f)))
        assertNotNull(load(v1.copy(fov = List(4) { 20f })))
        // These depend on the screen: a lens center at its edge, or a view that is only a few degrees wide.
        for (viewer in listOf(v1.copy(trayToLens = 0.005f), v1.copy(trayToLens = 0.073f), v1.copy(screenToLens = 0.15f)))
            assertNull("$viewer", ViewerOptics.of(viewer, screen, Lens.DEFAULT))
    }

    @Test fun everyAcceptedViewerKeepsAPicture() {
        val random = java.util.Random(2)
        fun between(from: Float, to: Float) = from + random.nextFloat() * (to - from)
        var used = 0
        repeat(3000) {
            val viewer = Viewer("", between(0.02f, 0.15f), between(0.045f, 0.085f), Viewer.Alignment.values()[random.nextInt(3)],
                between(0.005f, 0.07f), List(4) { between(1f, 90f).coerceAtLeast(19f) },
                List(random.nextInt(9)) { if (random.nextBoolean()) between(-10f, 10f) else if (random.nextBoolean()) -10f else 10f })
            for (strength in listOf(0.1f, 0.5f, 1f)) {
                val optics = ViewerOptics.of(viewer, screen, strength) ?: continue
                used++
                val mesh = optics.mesh(0)
                val drawn = (mesh.indices step 5).count { mesh[it + 3] in 0f..1f && mesh[it + 4] in 0f..1f }
                assertTrue("$viewer $strength", drawn * 5 / mesh.size.toFloat() > 0.15f)
            }
        }
        assertTrue(used > 100)
        // Google's viewers fit phones of every size, wherever the slider is.
        for (viewer in Viewer.PRESETS) for (size in listOf(ScreenSize(0.1f, 0.056f), screen, ScreenSize(0.16f, 0.074f)))
            for (strength in listOf(0f, 0.5f, 1f)) assertNotNull("$viewer $size", ViewerOptics.of(viewer, size, strength))
    }

    @Test fun skipsUnknownFieldsAndCleansNames() {
        val extra = bytes("7801" + "790000000000000000" + "7a03616263" + "7d00000000")
        near(Viewer.CARDBOARD_V1, Viewer.fromParams(extra + v1))
        val named = Viewer.fromParams(v1 + bytes("0a00") + bytes("1206410a0042ff43"))!!
        assertEquals("ABC", named.name)
        assertEquals("Unnamed viewer", Viewer.fromParams(v1 + bytes("0a001200"))!!.name)
    }

    @Test fun savesAndLoads() {
        val odd = Viewer.CARDBOARD_V2.copy(name = "A; b, c", alignment = Viewer.Alignment.TOP, distortion = listOf())
        for (viewer in Viewer.PRESETS + odd) assertEquals(viewer, Viewer.load(viewer.save()))
        val saved = Viewer.CARDBOARD_V1.save()
        for (bad in listOf(null, "", "1;2", "2" + saved.drop(1), saved.replace("0.042", "NaN"), saved.replace("0.042", "9"),
            saved.replace("40.0,", ""), saved.replace("BOTTOM", "SIDE"), saved.replace("0.441", "x")))
            assertNull(bad, Viewer.load(bad))
    }

    @Test fun screenSizeSurvivesBadDensity() {
        val good = ScreenSize.of(2560, 1440, 518f, 516f, 640)!! // Galaxy Note 4 sized
        assertEquals(0.1255f, good.width, 1e-3f)
        assertEquals(0.0709f, good.height, 1e-3f)
        for (bad in listOf(0f, Float.NaN, -518f, 1e9f, 160f))
            assertEquals(2560f / 640 * 0.0254f, ScreenSize.of(2560, 1440, bad, bad, 640)!!.width, 1e-6f)
        assertNull(ScreenSize.of(2560, 1440, 0f, 0f, 0))
        assertNull(ScreenSize.of(1440, 2560, 518f, 516f, 640))
        assertNull(ScreenSize.of(0, 0, 518f, 516f, 640))
    }

    /** Expected numbers were printed by the SDK's lens_distortion.cc, compiled for the same screen and viewers. */
    @Test fun agreesWithTheCardboardSdk() {
        fun check(viewer: Viewer, left: Float, right: Float, vararg uv: Float) {
            val optics = optics(viewer)
            val view = optics.view(0)
            assertEquals(left, view.left, 1e-4f)
            assertEquals(right, view.right, 1e-4f)
            assertEquals(right, view.bottom, 1e-4f)
            assertEquals(right, view.top, 1e-4f)
            for (eye in 0..1) {
                val (u, v) = uv(optics.mesh(eye), -0.5f, -0.5f)
                assertEquals(uv[eye * 2], u, 1e-4f)
                assertEquals(uv[eye * 2 + 1], v, 1e-4f)
            }
        }
        check(Viewer.CARDBOARD_V1, 0.83910f, 0.83910f, 0.22156f, 0.26998f, 0.27563f, 0.27563f)
        check(Viewer.CARDBOARD_V1.copy(alignment = Viewer.Alignment.TOP, trayToLens = 0.03f), 0.83910f, 0.83910f,
            0.20583f, 0.15467f, 0.26303f, 0.16325f)
        check(Viewer.CARDBOARD_V2, 1.13904f, 1.19175f, 0.28807f, 0.31727f, 0.29705f, 0.31570f)
    }

    @Test fun eyesMirrorEachOther() {
        val optics = optics(Viewer.CARDBOARD_V2)
        val left = optics.view(0)
        val right = optics.view(1)
        assertEquals(ViewerOptics.View(left.right, left.left, left.bottom, left.top), right)
        val meshes = List(2) { optics.mesh(it) }
        for (x in listOf(-1f, -0.5f, 0f, 0.25f)) for (y in listOf(-1f, 0f, 0.75f)) {
            val a = uv(meshes[0], x, y)
            val b = uv(meshes[1], -x, y)
            assertEquals(a.first, 1 - b.first, 1e-5f)
            assertEquals(a.second, b.second, 1e-5f)
        }
    }

    @Test fun lensCenterShowsTheAxis() {
        // The lens center is a quarter of the way in from the outer edge, at the middle of the height: on vertices.
        val viewer = Viewer.CARDBOARD_V1.copy(betweenLenses = 0.0675f, alignment = Viewer.Alignment.CENTER)
        val optics = ViewerOptics.of(viewer, ScreenSize(0.09f, 0.05f), Lens.DEFAULT)!!
        for (eye in 0..1) {
            val (x, y) = optics.lensCenter(eye)
            assertEquals(if (eye == 0) -0.5f else 0.5f, x, 1e-5f)
            assertEquals(0f, y, 1e-5f)
            val view = optics.view(eye)
            val (u, v) = uv(optics.mesh(eye), if (eye == 0) -0.5f else 0.5f, 0f)
            // The axis is where the drawn view's tangents are 0.
            assertEquals(view.left / (view.left + view.right), u, 1e-5f)
            assertEquals(view.bottom / (view.bottom + view.top), v, 1e-5f)
        }
        assertEquals(0.03375f, optics.eyeOffset, 1e-6f)
    }

    @Test fun strengthZeroIsPlain() {
        val optics = optics(Viewer.CARDBOARD_V2, 0f)
        assertTrue(optics.plain)
        assertFalse(optics(Viewer.CARDBOARD_V2).plain)
        assertEquals(0.7f, optics.distort(0.7f), 0f)
        val view = optics.view(0)
        assertEquals(0.126f / 2 / 0.0364f, view.left + view.right, 1e-5f)
        for (eye in 0..1) optics.mesh(eye).let { mesh ->
            for (i in mesh.indices step 5) {
                assertEquals((mesh[i] + 1) / 2, mesh[i + 3], 1e-5f)
                assertEquals((mesh[i + 1] + 1) / 2, mesh[i + 4], 1e-5f)
            }
        }
    }

    @Test fun distortionAlwaysGrows() {
        val turning = Viewer.CARDBOARD_V1.copy(distortion = listOf(-0.5f, 0.02f)) // turns back near a tangent of 0.8
        for (viewer in Viewer.PRESETS + turning) for (strength in listOf(0f, 0.2f, 0.5f, 1f)) {
            val optics = optics(viewer, strength)
            var last = 0f
            for (i in 1..800) {
                val now = optics.distort(i / 100f)
                assertTrue("$viewer $strength $i", now > last && now.isFinite())
                last = now
            }
        }
        assertEquals(Lens.distort(0.6f, 0.8f), optics(Viewer.CARDBOARD_V1, 0.8f).distort(0.6f), 1e-6f)
    }

    @Test fun refusesAViewerThatDoesNotFit() {
        assertNull(ViewerOptics.of(Viewer.CARDBOARD_V1.copy(betweenLenses = 0.08f), ScreenSize(0.09f, 0.05f), 0.5f))
        assertNull(ViewerOptics.of(Viewer.CARDBOARD_V1.copy(trayToLens = 0.1f), screen, 0.5f))
        assertNull(ViewerOptics.of(Viewer.CARDBOARD_V1.copy(screenToLens = 0.015f), ScreenSize(0.22f, 0.13f), 0.5f))
        assertNull(ViewerOptics.of(Viewer.CARDBOARD_V1.copy(screenToLens = Float.NaN), screen, 0.5f))
        assertTrue(optics(Viewer.CARDBOARD_V1, Float.NaN).plain)
        // The widest view that may be drawn is 75 degrees to a side.
        val wide = optics(Viewer.CARDBOARD_V1.copy(screenToLens = 0.025f, fov = List(4) { 90f }), 1f).view(0)
        assertEquals(3.732f, wide.left, 1e-3f)
    }
}
