package org.opencardboardlink

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Test

class HomeTest {
    private val folder = File.createTempFile("home", "").also { it.delete(); it.mkdirs() }
    @After fun clean() { folder.deleteRecursively() }

    private fun fails(part: String, run: () -> Unit) =
        try { run(); fail("should fail with: $part") } catch (e: IOException) { assertTrue(e.message, part in e.message!!) }

    private fun zip(vararg files: Pair<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { for ((name, data) in files) { it.putNextEntry(ZipEntry(name)); it.write(data); it.closeEntry() } }
        return out.toByteArray()
    }

    private fun file(name: String, data: ByteArray) = File(folder, name).also { it.parentFile!!.mkdirs(); it.writeBytes(data) }
    private fun home() = File(folder, "home").also { it.deleteRecursively(); it.mkdirs() }

    /** A square of 2 by 2 meters, level at height 0, as 4 corners with places, normals and pictures' places, then 6 numbers. */
    private val square = ByteBuffer.allocate(4 * 32 + 12).order(ByteOrder.LITTLE_ENDIAN).apply {
        for ((x, z) in listOf(-1f to -1f, -1f to 1f, 1f to 1f, 1f to -1f)) for (v in listOf(x, 0f, z, 0f, 1f, 0f, (x + 1) / 2, (z + 1) / 2)) putFloat(v)
        for (i in listOf(0, 1, 2, 0, 2, 3)) putShort(i.toShort())
    }.array()

    private fun gltf(nodes: String, more: String = "", material: String = "{}", uri: String = "a%20b.bin") = """{"asset":{"version":"2.0"},
        "scene":0,"scenes":[{"nodes":[0]}],"nodes":$nodes,$more "materials":[$material],
        "meshes":[{"primitives":[{"attributes":{"POSITION":0,"NORMAL":1,"TEXCOORD_0":2},"indices":3,"material":0}]}],
        "buffers":[{"uri":"$uri","byteLength":${square.size}}],
        "bufferViews":[{"buffer":0,"byteLength":128,"byteStride":32},{"buffer":0,"byteOffset":128,"byteLength":12}],
        "accessors":[{"bufferView":0,"componentType":5126,"count":4,"type":"VEC3"},
          {"bufferView":0,"byteOffset":12,"componentType":5126,"count":4,"type":"VEC3"},
          {"bufferView":0,"byteOffset":24,"componentType":5126,"count":4,"type":"VEC2"},
          {"bufferView":1,"componentType":5123,"count":6,"type":"SCALAR"}]}"""

    private fun read(text: String, floor: Set<String> = emptySet(), hidden: Set<String> = emptySet()): HomeModel {
        val home = home()
        File(home, "a b.bin").writeBytes(square)
        return Gltf.read(File(home, "m.gltf").also { it.writeText(text) }, home, floor, hidden)
    }

    @Test fun json() {
        val all = Json.parseObject("\uFEFF{ \"a\\u0041\\n\": [1, -2.5e1, true, null, \"x\\\"\"], \"b\": {}, \"c\": [] }")
        assertEquals(listOf(1.0, -25.0, true, null, "x\""), all.list("aA\n"))
        assertEquals(emptyMap<Any, Any>(), all.obj("b"))
        for (bad in listOf("", "{", "[1,]", "{\"a\" 1}", "[1] 2", "\"a", "nul", "[--]", "[".repeat(1000), "\"\\u12", "\"\\q\""))
            fails("damaged JSON") { Json.parse(bad) }
    }

    @Test fun placesAModel() {
        val model = read(gltf("""[{"children":[1],"translation":[0,1,-5]},{"mesh":0,"scale":[2,2,2],"name":"rug"}]"""))
        val part = model.parts.single()
        assertEquals(6, part.count)
        assertArrayEquals(floatArrayOf(0f, 1f, -5f), part.center, 1e-5f)
        assertEquals(sqrt(8f), part.radius, 1e-4f)
        assertArrayEquals(floatArrayOf(-2f, 1f, -7f, 0f, 0f), FloatArray(5) { part.vertices.getFloat(it * 4) }, 1e-5f)
        assertEquals(2, model.walkable.count { it })
        assertNull(model.mover)
        assertFalse(part.surface.flipped)
        assertTrue(read(gltf("""[{"mesh":0,"scale":[-1,1,1]}]""")).parts.single().surface.flipped)
        assertEquals(0, read(gltf("""[{"mesh":0,"name":"a"}]""", material = """{"alphaMode":"BLEND"}""")).walkable.size)
    }

    @Test fun colorsAreForTheScreen() {
        fun color(material: String) = read(gltf("""[{"mesh":0}]""", material = material)).parts.single().vertices.let { v -> List(4) { v.get(20 + it).toInt() and 255 } }
        val half = """"pbrMetallicRoughness":{"baseColorFactor":[0.5,0,1,0.5]}"""
        assertEquals(listOf(186, 0, 255, 128), color("""{$half,"extensions":{"KHR_materials_unlit":{}}}"""))
        assertTrue(color("""{$half}""")[2] in 230..250) // lit from above
        assertEquals(255, color("""{"emissiveFactor":[1,0,0],"pbrMetallicRoughness":{"baseColorFactor":[0,0,0,1]}}""")[0])
    }

    @Test fun movesWhatIsAnimated() {
        // Times 0 and 2, then two moves.
        val numbers = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).apply { for (v in listOf(0f, 2f, 0f, 0f, 0f, 4f, 0f, 0f)) putFloat(v) }.array()
        val home = home()
        File(home, "a b.bin").writeBytes(square)
        File(home, "t.bin").writeBytes(numbers)
        val text = gltf("""[{"children":[1],"translation":[0,0,0]},{"mesh":0,"translation":[0,3,0]}]""",
            """"animations":[{"samplers":[{"input":4,"output":5}],"channels":[{"sampler":0,"target":{"node":0,"path":"translation"}}]}],""")
            .replace("""}],
        "bufferViews":[""", """},{"uri":"t.bin","byteLength":32}],"bufferViews":[""")
            .replace("""byteLength":12}]""", """byteLength":12},{"buffer":1,"byteLength":32}]""")
            .replace("""SCALAR"}]""", """SCALAR"},{"bufferView":2,"componentType":5126,"count":2,"type":"SCALAR"},
              {"bufferView":2,"byteOffset":8,"componentType":5126,"count":2,"type":"VEC3"}]""")
        val model = Gltf.read(File(home, "m.gltf").also { it.writeText(text) }, home)
        assertEquals(1, model.parts.single().node)
        assertEquals(0, model.walkable.size)
        val mover = model.mover!!
        for ((time, x) in listOf(0.0 to 0f, 0.5 to 1f, 1.5 to 3f, 2.5 to 1f)) {
            mover.update(time)
            assertEquals(x, mover.world(1)[12], 1e-4f)
            assertEquals(3f, mover.world(1)[13], 1e-4f)
        }
    }

    @Test fun refusesDamagedModels() {
        fails("nothing") { read(gltf("[{}]")) }
        fails("damaged") { read(gltf("""[{"mesh":0,"children":[0]}]""")) }
        fails("damaged") { read(gltf("""[{"mesh":0},{"children":[2]},{"children":[1]}]""")) }
        fails("cut off") { read(gltf("""[{"mesh":0}]""").replace("\"count\":4", "\"count\":5")) }
        fails("damaged") { read(gltf("""[{"mesh":0}]""").replace("\"count\":4", "\"count\":2")) } // corners that are not there
        fails("missing") { read(gltf("""[{"mesh":0}]""", uri = "../../etc/passwd")) }
        fails("draco") { read(gltf("""[{"mesh":0}]""", """"extensionsRequired":["KHR_draco_mesh_compression"],""")) }
        fails("called attic") { read(gltf("""[{"mesh":0}]"""), floor = setOf("attic")) }
        fails("glTF 2.0") { read("""{"asset":{"version":"1.0"}}""") }
    }

    @Test fun floorsAndHiddenNodes() {
        val two = """[{"children":[1,2]},{"mesh":0,"name":"floor"},{"mesh":0,"name":"table","translation":[0,1,0]}]"""
        val model = read(gltf(two), floor = setOf("floor"), hidden = setOf("floor"))
        assertEquals(1, model.parts.size)
        assertEquals(listOf(true, true, false, false), model.walkable.toList())
    }

    @Test fun glbAndBuiltInData() {
        assertArrayEquals("any carnal pleas".toByteArray(), Gltf.base64("YW55IGNhcm5hbCBwbGVhcw=="))
        val uri = "data:application/octet-stream;base64," + java.util.Base64.getEncoder().encodeToString(square)
        assertEquals(1, read(gltf("""[{"mesh":0}]""", uri = uri)).parts.size)
        val text = gltf("""[{"mesh":0}]""").replace("\"uri\":\"a%20b.bin\",", "").let { it.padEnd((it.length + 3) / 4 * 4) }.toByteArray()
        val glb = ByteBuffer.allocate(28 + text.size + square.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(0x46546C67); putInt(2); putInt(capacity()); putInt(text.size); putInt(0x4E4F534A); put(text); putInt(square.size); putInt(0x004E4942); put(square)
        }.array()
        val home = home()
        HomeFiles.unpack(file("x.glb", glb), home)
        val spec = HomeFiles.open(home)
        assertEquals(1, Gltf.read(spec.model!!, home).parts.size)
        File(home, "model.glb").writeBytes(glb.copyOf(glb.size - 40))
        fails("cut off") { Gltf.read(spec.model!!, home) }
    }

    @Test fun questHomes() {
        val text = gltf("""[{"mesh":0}]""").toByteArray()
        val scene = zip("_WORLD_MODEL.gltf.ovrscene" to zip("home.gltf" to text, "a b.bin" to square), "_BACKGROUND_LOOP.ogg" to byteArrayOf(1))
        for (source in listOf(scene, zip("classes.dex" to byteArrayOf(1), "assets/scene.zip" to scene))) {
            val home = home()
            HomeFiles.unpack(file("scene.zip", source), home)
            assertEquals(setOf("home.gltf", "a b.bin", "_BACKGROUND_LOOP.ogg"), home.list()!!.toSet())
            val spec = HomeFiles.open(home)
            assertEquals("_BACKGROUND_LOOP.ogg", spec.sound!!.name)
            assertEquals(1, Gltf.read(spec.model!!, home).parts.size)
        }
    }

    @Test fun ownHomes() {
        fun open(manifest: String, vararg more: Pair<String, ByteArray>): HomeSpec {
            val home = home()
            HomeFiles.unpack(file("a.oclhome", zip("Cabin/home.json" to manifest.toByteArray(), *more)), home)
            return HomeFiles.open(home)
        }
        val sky = "Cabin/sky.jpg" to byteArrayOf(1)
        val spec = open("""{"home":1,"name":" Cabin ","sky":"sky.jpg","start":[1,0,2],"turn":90,"floor":["a"]}""", sky)
        assertEquals("Cabin", spec.name)
        assertNull(spec.model)
        assertArrayEquals(floatArrayOf(1f, 0f, 2f), spec.start, 0f)
        assertEquals(setOf("a"), spec.floor)
        fails("neither") { open("""{"home":1}""") }
        fails("newer") { open("""{"home":2,"sky":"sky.jpg"}""", sky) }
        fails("missing") { open("""{"home":1,"sky":"../../x.jpg"}""", sky) }
        fails("missing") { open("""{"home":1,"model":"m.glb"}""") }
        fails("does not say") { open("{}", sky) }
        fails("outside") { HomeFiles.unpack(file("b.zip", zip("../evil.json" to byteArrayOf(1))), home()) }
        assertFalse(File(folder, "evil.json").exists())
        fails("no home") { HomeFiles.unpack(file("c.zip", "hello".toByteArray()), home()) }
        fails("no model") { HomeFiles.unpack(file("d.zip", zip("a.txt" to byteArrayOf(1))), home()); HomeFiles.open(File(folder, "home")) }
    }

    private fun ktx(format: Int, width: Int, height: Int, vararg sizes: Int) = ByteBuffer.allocate(64 + sizes.sumOf { 4 + (it + 3) / 4 * 4 }).order(ByteOrder.LITTLE_ENDIAN).apply {
        put(byteArrayOf(0xAB.toByte(), 0x4B, 0x54, 0x58, 0x20, 0x31, 0x31, 0xBB.toByte(), 0x0D, 0x0A, 0x1A, 0x0A))
        for (v in intArrayOf(0x04030201, 0, 1, 0, format, 0x1908, width, height, 0, 0, 1, sizes.size, 0)) putInt(v)
        for (size in sizes) { putInt(size); position(position() + (size + 3) / 4 * 4) }
        (this as java.nio.Buffer).rewind()
    }

    @Test fun ktx() {
        val picture = Ktx.parse(ktx(0x93D7, 16, 16, 64, 16, 16, 16, 16))
        assertEquals(0x93B7, picture.format)
        assertTrue(picture.compressed)
        assertEquals(listOf(64, 16, 16, 16, 16), picture.levels.map { it.remaining() })
        assertTrue(Ktx.isKtx(ktx(1, 4, 4, 16)))
        assertFalse(Ktx.isKtx(ByteBuffer.allocate(100)))
        val cut = ktx(0x93B7, 16, 16, 64)
        cut.putInt(64, 6400)
        fails("damaged") { Ktx.parse(cut) }
        fails("does not work") { Ktx.parse(ktx(0x93B7, 0, 16, 64)) }
        val raw = ktx(0x1908, 16, 16, 64) // far less than 16 * 16 * 4
        raw.putInt(16, 0x1401); raw.putInt(24, 0x1908)
        fails("damaged") { Ktx.parse(raw) }
    }

    private fun quad(y: Float, size: Float, x: Float = 0f) = floatArrayOf(x - size, y, -size, x - size, y, size, x + size, y, size, x - size, y, -size, x + size, y, size, x + size, y, -size)
    private fun ground(vararg quads: FloatArray, walk: Boolean = true) =
        quads.fold(FloatArray(0)) { a, b -> a + b }.let { Ground(it, BooleanArray(it.size / 9) { walk }) }
    private fun spec(turn: Float = 0f) = HomeSpec("", null, null, null, null, turn, 1.6f, emptySet(), emptySet())
    private fun place(m: FloatArray, x: Float, y: Float, z: Float) = FloatArray(3) { m[it] * x + m[4 + it] * y + m[8 + it] * z + m[12 + it] }

    @Test fun beginsOnTheFloor() {
        assertArrayEquals(floatArrayOf(0f, -1.6f, 0f), place(Traveler(spec(), ground(quad(-3f, 5f))).matrix(), 0f, -3f, 0f), 1e-4f)
        assertArrayEquals(floatArrayOf(0f, -1.6f, 0f), place(Traveler(spec(), ground()).matrix(), 0f, 0f, 0f), 1e-4f)
    }

    @Test fun teleports() {
        for (size in listOf(10f, 500f)) { // in cells, and too large for them
            val traveler = Traveler(spec(turn = 90f), ground(quad(0f, size)))
            assertArrayEquals(floatArrayOf(0f, -1.6f, -3f), place(traveler.matrix(), 3f, 0f, 0f), 1e-4f) // the right of the home is ahead
            traveler.begin()
            val arc = traveler.aim(floatArrayOf(0.2f, -0.3f, -0.3f), floatArrayOf(0f, 0f, -1f))
            assertTrue(arc.good)
            val end = arc.points.copyOfRange(arc.points.size - 3, arc.points.size)
            assertEquals(-1.6f, end[1], 0.02f)
            assertEquals(-4.68f, end[2], 0.1f) // 1.3 m down take 0.515 s
            assertTrue(traveler.go())
            assertFalse(traveler.aiming)
            // What was at the end of the beam is under the feet now: 4.68 m along the home's x, and 0.2 m to the right.
            assertArrayEquals(floatArrayOf(0f, -1.6f, 0f), place(traveler.matrix(), -end[2], 0f, 0.2f), 0.02f)
        }
    }

    @Test fun cannotStandEverywhere() {
        fun tries(ground: Ground, y: Float = -0.3f): Boolean {
            val traveler = Traveler(spec(), ground)
            traveler.begin()
            val good = traveler.aim(floatArrayOf(0f, -0.3f, -0.3f), floatArrayOf(0f, y, -sqrt(1 - y * y))).good
            assertEquals(good, traveler.go())
            return good
        }
        assertTrue(tries(ground(quad(0f, 20f))))
        assertFalse(tries(ground())) // nothing there
        assertFalse(tries(ground(quad(0f, 20f), walk = false)))
        assertFalse(tries(ground(quad(0f, 20f), quad(1.4f, 1f, 0f).also { for (i in it.indices step 3) it[i + 2] -= 3f }))) // under a low shelf
        val wall = floatArrayOf(-5f, -5f, -1.5f, 5f, -5f, -1.5f, 0f, 9f, -1.5f)
        assertFalse(tries(ground(quad(0f, 20f), wall)))
        assertFalse(tries(ground(quad(3f, 20f)), y = 0.95f)) // a ceiling
    }

    @Test fun turnsInSteps() {
        val traveler = Traveler(spec(), ground())
        traveler.snap(1)
        assertArrayEquals(floatArrayOf(0f, 0f, -sqrt(2f)), place(traveler.matrix(), 1f, 1.6f, -1f), 1e-4f)
        repeat(7) { traveler.snap(1) }
        assertArrayEquals(floatArrayOf(1f, 0f, -1f), place(traveler.matrix(), 1f, 1.6f, -1f), 1e-3f)
    }

    @Test fun pushesOfTheRightStick() {
        assertEquals(Travel.UP to 1, Travel.push("Joy-Con_(R):3:16:1"))
        assertEquals(Travel.SIDEWAYS to -1, Travel.push("Joy-Con_(R):3:17:-1"))
        assertNull(Travel.push("Joy-Con_(L):3:16:1"))
        assertNull(Travel.push("Joy-Con_(R):1:304:1"))
        assertTrue(Travel.released("Joy-Con_(R):3:16"))
        assertFalse(Travel.released("Joy-Con_(R):3:17"))
        // The stick's place in a report, up and to the right, gives those.
        fun lines(x: Int, y: Int): List<String> {
            val buttons = JoyConButtons(JoyCon.RIGHT, Pad("/dev/input/event1", "Joy-Con_(R)", emptyMap(), -1, -1))
            val out = ArrayList<String>()
            fun report(x: Int, y: Int) = ByteArray(12).also { it[9] = x.toByte(); it[10] = (x shr 8 or (y and 15 shl 4)).toByte(); it[11] = (y shr 4).toByte() }
            buttons.read(report(2048, 2048)) {}
            buttons.read(report(x, y)) { out.add(it) }
            return out
        }
        assertEquals(listOf("B Joy-Con_(R):3:16:1"), lines(2048, 3600))
        assertEquals(listOf("B Joy-Con_(R):3:17:1"), lines(3600, 2048))
    }

    @Test fun arcsAndViews() {
        val out = FloatArray(100)
        assertEquals(6, arcStrip(floatArrayOf(0f, -1f, -1f, 0f, -1f, -2f, 0f, -1.5f, -3f), out))
        assertTrue(out.none { it.isNaN() })
        assertEquals(0f, out[0] + out[5], 1e-6f)
        // An ordinary projection of 90 degrees, from 0.1 to 100 meters.
        val m = FloatArray(16).also { it[0] = 1f; it[5] = 1f; it[10] = -100.1f / 99.9f; it[11] = -1f; it[14] = -20f / 99.9f }
        assertTrue(inView(m, floatArrayOf(0f, 0f, -5f), 1f))
        assertTrue(inView(m, floatArrayOf(6f, 0f, -5f), 1f))
        assertFalse(inView(m, floatArrayOf(7f, 0f, -5f), 1f))
        assertFalse(inView(m, floatArrayOf(0f, 0f, 5f), 1f))
        assertFalse(inView(m, floatArrayOf(0f, 0f, -105f), 1f))
    }

    @Test fun stereoOfSoundFromAllAround() {
        val four = ByteBuffer.allocate(16).order(ByteOrder.nativeOrder())
        for (v in intArrayOf(100, 60, 5, 5, 32000, 32000, 0, 0)) four.putShort(v.toShort())
        (four as java.nio.Buffer).rewind()
        val out = ByteBuffer.wrap(HomeSound.stereo(four)).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(listOf(130, 70, 32767, 16000), List(4) { out.getShort(it * 2).toInt() })
        assertEquals(44, HomeSound.wavHeader(8, 48000).size)
    }

    /** With HOME_IN, the path of a home, this writes what would be drawn to HOME_OUT, to look at it on a computer. */
    @Test fun realHome() {
        val source = System.getenv("HOME_IN") ?: return
        val home = home()
        val from = System.nanoTime()
        HomeFiles.unpack(File(source), home)
        val spec = HomeFiles.open(home)
        val read = System.nanoTime()
        val model = Gltf.read(spec.model!!, home)
        val traveler = Traveler(spec, Ground(model.solid, model.walkable))
        println("unpacked in ${(read - from) / 1000000} ms, read in ${(System.nanoTime() - read) / 1000000} ms: ${model.parts.size} parts, " +
            "${model.parts.sumOf { it.count } / 3} triangles, ${model.textures.size} pictures, reach ${model.reach}, " +
            "${model.walkable.size} solid, sound ${spec.sound?.name}, moving ${model.parts.count { it.node >= 0 }}")
        var good = 0
        for (i in 0 until 72) { traveler.begin(); if (traveler.aim(floatArrayOf(0f, -0.3f, -0.3f), pointing(i * 0.0872f, 0.1f)).good) good++ }
        println("can stand at $good of 72, at ${traveler.matrix().toList().drop(12)}")
        val out = File(System.getenv("HOME_OUT") ?: return).also { it.mkdirs() }
        fun dump(name: String, data: ByteBuffer) = File(out, name).writeBytes(ByteArray(data.capacity()).also { (data.duplicate() as java.nio.Buffer).rewind(); val d = data.duplicate(); (d as java.nio.Buffer).rewind(); d.get(it) })
        model.mover?.update(3.0)
        model.textures.forEachIndexed { i, t -> dump("t$i", t.data) }
        File(out, "home.json").writeText("""{"start":${traveler.matrix().toList()},"textures":[${model.textures.joinToString { "[${Ktx.isKtx(it.data)},${it.repeatX},${it.repeatY}]" }}],"parts":[""" +
            model.parts.mapIndexed { i, p ->
                dump("v$i", p.vertices); dump("i$i", p.indices)
                """{"wide":${p.wide},"count":${p.count},"texture":${p.texture},"skin":"${p.surface.skin}","cut":${p.surface.cutoff},"two":${p.surface.twoSided},"flip":${p.surface.flipped},"world":${if (p.node < 0) "null" else model.mover!!.world(p.node).toList()}}"""
            }.joinToString() + "]}")
    }
}
