package org.opencardboardlink

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.*

/** Reads glTF 2.0 models for custom homes, without Android dependencies. docs/HOMES.md says what works. */

/** A picture of a model as it is in its file: JPG or PNG, or KTX. */
class HomeTexture(
    val data: ByteBuffer,
    /** Repeats outside of the picture, sideways and downwards; the alternative is that its edge goes on. */
    val repeatX: Boolean, val repeatY: Boolean,
    val smooth: Boolean,
)

enum class Skin { SOLID, HOLES, GLASS }

/** What is drawn at once. */
class HomePart(
    /** [HomeModel.STRIDE] bytes for each vertex: x, y, z, u, v as floats, then the color as 4 bytes. */
    val vertices: ByteBuffer,
    /** Triangles, as 16 bit numbers, or 32 bit ones if [wide]. */
    val indices: ByteBuffer, val wide: Boolean, val count: Int,
    /** Of [HomeModel.textures], or -1 for the plain color. */
    val texture: Int,
    val surface: Surface,
    /** The moving node that it hangs on, or -1 if it stays where it is. */
    val node: Int,
    /** A ball around it, before the node moves it. */
    val center: FloatArray, val radius: Float,
) {
    class Surface(val skin: Skin, val cutoff: Float, val twoSided: Boolean, /** Seen from the front it turns to the right. */ val flipped: Boolean)
}

/** Everything of a home that is drawn or walked on. Not changed after it was read, apart from [Mover]'s work. */
class HomeModel(
    val parts: List<HomePart>, val textures: List<HomeTexture>, val mover: Mover?,
    /** Corners of triangles that stop a teleport beam, 9 numbers each. */
    val solid: FloatArray,
    /** Which of those may be walked on where they are level. */
    val walkable: BooleanArray,
    /** How far it reaches from the middle, in meters. */
    val reach: Float,
) {
    companion object { const val STRIDE = 24 }
}

/** Moves the nodes of a model by its animations, which all run at once and start over at their end. */
class Mover(private val nodes: List<Node>, private val clips: List<Clip>) {
    class Node(val parent: Int, val fixed: FloatArray?, val move: FloatArray, val turn: FloatArray, val scale: FloatArray)
    enum class Path(val size: Int) { MOVE(3), TURN(4), SCALE(3) }
    class Track(val node: Int, val path: Path, val times: FloatArray, val values: FloatArray, val steps: Boolean)
    class Clip(val length: Float, val tracks: List<Track>)

    private val moves = nodes.map { it.move.copyOf() }
    private val turns = nodes.map { it.turn.copyOf() }
    private val scales = nodes.map { it.scale.copyOf() }
    private val worlds = List(nodes.size) { FloatArray(16) }
    private val done = BooleanArray(nodes.size)

    /** Where a node is after the last [update], column by column. */
    fun world(node: Int) = worlds[node]

    fun update(seconds: Double) {
        for (clip in clips) {
            val at = if (clip.length > 0) (seconds % clip.length).toFloat() else 0f
            for (track in clip.tracks) sample(track, at, when (track.path) {
                Path.MOVE -> moves; Path.TURN -> turns; Path.SCALE -> scales
            }[track.node])
        }
        done.fill(false)
        for (i in nodes.indices) place(i)
    }

    private fun sample(track: Track, at: Float, out: FloatArray) {
        val times = track.times
        val size = track.path.size
        var low = 0
        var high = times.size - 1
        while (low < high) { val middle = (low + high + 1) / 2; if (times[middle] <= at) low = middle else high = middle - 1 }
        val next = min(low + 1, times.size - 1)
        val span = times[next] - times[low]
        val part = if (track.steps || span <= 0f) 0f else ((at - times[low]) / span).coerceIn(0f, 1f)
        val a = low * size
        val b = next * size
        var sign = 1f
        if (track.path == Path.TURN) { // the shorter way
            var dot = 0f
            for (i in 0..3) dot += track.values[a + i] * track.values[b + i]
            if (dot < 0) sign = -1f
        }
        for (i in 0 until size) out[i] = track.values[a + i] * (1 - part) + track.values[b + i] * part * sign
        if (track.path == Path.TURN) normalize4(out)
    }

    private fun place(i: Int) {
        if (done[i]) return
        done[i] = true
        val node = nodes[i]
        val own = node.fixed ?: compose(moves[i], turns[i], scales[i])
        if (node.parent < 0) own.copyInto(worlds[i])
        else { place(node.parent); multiply(worlds[node.parent], own).copyInto(worlds[i]) }
    }
}

private fun normalize4(q: FloatArray) {
    val length = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
    if (length > 1e-6f) for (i in 0..3) q[i] /= length else { q.fill(0f); q[3] = 1f }
}

/** The matrix of a move, a turn (a quaternion x, y, z, w) and a scale, column by column. */
fun compose(move: FloatArray, turn: FloatArray, scale: FloatArray): FloatArray {
    val (x, y, z, w) = turn
    return floatArrayOf(
        (1 - 2 * (y * y + z * z)) * scale[0], 2 * (x * y + z * w) * scale[0], 2 * (x * z - y * w) * scale[0], 0f,
        2 * (x * y - z * w) * scale[1], (1 - 2 * (x * x + z * z)) * scale[1], 2 * (y * z + x * w) * scale[1], 0f,
        2 * (x * z + y * w) * scale[2], 2 * (y * z - x * w) * scale[2], (1 - 2 * (x * x + y * y)) * scale[2], 0f,
        move[0], move[1], move[2], 1f)
}

fun multiply(a: FloatArray, b: FloatArray) = FloatArray(16) { i ->
    val column = i / 4 * 4
    val row = i % 4
    a[row] * b[column] + a[row + 4] * b[column + 1] + a[row + 8] * b[column + 2] + a[row + 12] * b[column + 3]
}

private fun FloatArray.mirrors() = this[0] * (this[5] * this[10] - this[6] * this[9]) -
    this[4] * (this[1] * this[10] - this[2] * this[9]) + this[8] * (this[1] * this[6] - this[2] * this[5]) < 0

/** [files] finds what the model refers to, or null if that is outside of the home. */
class Gltf private constructor(private val json: Map<*, *>, private val body: ByteBuffer?, private val files: (String) -> File?) {
    private val buffers = json.objects("buffers")
    private val views = json.objects("bufferViews")
    private val accessors = json.objects("accessors")
    private val nodes = json.objects("nodes")
    private val meshes = json.objects("meshes")
    private val materials = json.objects("materials")
    private val opened = HashMap<Int, ByteBuffer>()
    private val textures = ArrayList<HomeTexture>()
    private val textureOf = HashMap<Int, Int>() // from the model's textures to those
    private var total = 0

    private fun fail(what: String): Nothing = throw IOException("the model $what")

    private fun buffer(i: Int): ByteBuffer = opened.getOrPut(i) {
        val uri = buffers.getOrNull(i)?.let { it.text("uri") ?: return@getOrPut body ?: fail("has no data") } ?: fail("is damaged")
        load(uri)
    }

    private fun load(uri: String): ByteBuffer {
        if (uri.startsWith("data:")) return ByteBuffer.wrap(base64(uri.substringAfter("base64,", ""))).order(ByteOrder.LITTLE_ENDIAN)
        val file = files(unescape(uri))?.takeIf { it.isFile } ?: fail("needs $uri, which is missing")
        return map(file)
    }

    private fun view(i: Int): ByteBuffer {
        val view = views.getOrNull(i) ?: fail("is damaged")
        val whole = buffer(view.int("buffer") ?: fail("is damaged"))
        val from = view.int("byteOffset") ?: 0
        val size = view.int("byteLength") ?: fail("is damaged")
        if (from < 0 || size < 0 || from.toLong() + size > whole.capacity()) fail("is cut off")
        return whole.part(from, size)
    }

    /** Numbers of a model, [parts] for each of [count] things. */
    private inner class Numbers(index: Int, private val parts: Int) {
        private val at = accessors.getOrNull(index) ?: fail("is damaged")
        val count = at.int("count")?.takeIf { it in 0..MOST_VERTICES * 3 } ?: fail("is damaged")
        private val kind = at.int("componentType") ?: 0
        private val size = when (kind) { 5120, 5121 -> 1; 5122, 5123 -> 2; 5125, 5126 -> 4; else -> fail("is damaged") }
        private val scaled = at["normalized"] == true
        private val data: ByteBuffer?
        private val stride: Int
        private val from = at.int("byteOffset") ?: 0

        init {
            val has = when (at.text("type")) { "SCALAR" -> 1; "VEC2" -> 2; "VEC3" -> 3; "VEC4" -> 4; "MAT4" -> 16; else -> 0 }
            if (has < parts) fail("is damaged")
            if (at.obj("sparse") != null) fail("uses sparse numbers, which do not work here")
            val view = at.int("bufferView")
            data = view?.let { view(it) }
            stride = view?.let { views[it].int("byteStride") } ?: (has * size)
            if (data != null && count > 0 && (from < 0 || stride < parts * size || from + stride.toLong() * (count - 1) + parts * size > data.capacity()))
                fail("is cut off")
        }

        fun int(i: Int): Int {
            val data = data ?: return 0
            val p = from + i * stride
            return when (kind) {
                5120 -> data.get(p).toInt(); 5121 -> data.get(p).toInt() and 255
                5122 -> data.getShort(p).toInt(); 5123 -> data.getShort(p).toInt() and 0xffff
                5125 -> data.getInt(p); else -> fail("is damaged")
            }
        }

        fun float(i: Int, part: Int): Float {
            val data = data ?: return 0f
            val p = from + i * stride + part * size
            val value = when (kind) {
                5126 -> data.getFloat(p).let { if (it.isNaN() || it.isInfinite()) 0f else it }
                5120 -> data.get(p) * if (scaled) 1 / 127f else 1f
                5121 -> (data.get(p).toInt() and 255) * if (scaled) 1 / 255f else 1f
                5122 -> data.getShort(p) * if (scaled) 1 / 32767f else 1f
                5123 -> (data.getShort(p).toInt() and 0xffff) * if (scaled) 1 / 65535f else 1f
                else -> data.getInt(p).toFloat()
            }
            return if (scaled) max(-1f, value) else value
        }

        val hasAlpha get() = at.text("type") == "VEC4"
    }

    private fun imageOf(texture: Map<*, *>?): Int? = texture?.int("index")?.let { json.objects("textures").getOrNull(it)?.int("source") }

    private fun texture(index: Int): Int = textureOf.getOrPut(index) {
        val texture = json.objects("textures").getOrNull(index) ?: return@getOrPut -1
        val image = texture.int("source")?.let { json.objects("images").getOrNull(it) } ?: return@getOrPut -1
        val data = image.text("uri")?.let { load(it) } ?: view(image.int("bufferView") ?: return@getOrPut -1)
        val sampler = texture.int("sampler")?.let { json.objects("samplers").getOrNull(it) } ?: emptyMap<String, Any?>()
        fun repeats(key: String) = sampler.int(key) != 33071
        textures.add(HomeTexture(data, repeats("wrapS"), repeats("wrapT"), sampler.int("magFilter") != 9728))
        textures.size - 1
    }

    /** How a surface looks, with one picture and a color that is the same everywhere. */
    private class Look(val texture: Map<*, *>?, val color: FloatArray, /** Whether light falls on it. */ val lit: Boolean, val glow: Float)

    private fun look(material: Map<*, *>): Look {
        val pbr = material.obj("pbrMetallicRoughness") ?: emptyMap<String, Any?>()
        val base = pbr.obj("baseColorTexture")
        val color = pbr.floats("baseColorFactor", 4) ?: floatArrayOf(1f, 1f, 1f, 1f)
        if (material.obj("extensions")?.obj("KHR_materials_unlit") != null) return Look(base, color, false, 0f)
        val glows = material.obj("emissiveTexture")
        val glow = material.floats("emissiveFactor", 3) ?: FloatArray(3)
        val most = glow.max()
        // Homes mostly have their light in the picture, which then glows by itself. A picture of only some lamps does not
        // make up for the color, so it is left out.
        if (glows != null && most > 0 && (base == null || imageOf(base) == imageOf(glows)))
            return Look(glows, floatArrayOf(glow[0], glow[1], glow[2], color[3]), false, 0f)
        if (glows == null && most > 0 && base == null && color[0] + color[1] + color[2] < 0.01f)
            return Look(null, floatArrayOf(glow[0], glow[1], glow[2], color[3]), false, 0f)
        return Look(base, color, true, if (glows == null) most else 0f)
    }

    private fun local(node: Map<*, *>) = node.floats("matrix", 16) ?: compose(move(node), turn(node), scale(node))
    private fun move(node: Map<*, *>) = node.floats("translation", 3) ?: FloatArray(3)
    private fun turn(node: Map<*, *>) = (node.floats("rotation", 4) ?: floatArrayOf(0f, 0f, 0f, 1f)).also { normalize4(it) }
    private fun scale(node: Map<*, *>) = node.floats("scale", 3) ?: floatArrayOf(1f, 1f, 1f)

    private fun read(floor: Set<String>, hidden: Set<String>): HomeModel {
        val required = json.list("extensionsRequired").filterIsInstance<String>().filter { it in IMPOSSIBLE }
        if (required.isNotEmpty()) fail("needs ${required.joinToString()}, which does not work here")
        if (nodes.size > MOST_NODES) fail("has too many nodes")
        val parents = IntArray(nodes.size) { -1 }
        for ((i, node) in nodes.withIndex()) for (child in node.list("children")) {
            val c = (child as? Double)?.toInt() ?: fail("is damaged")
            if (c !in nodes.indices || parents[c] >= 0 || c == i) fail("is damaged")
            parents[c] = i
        }
        // From the parents down. What this does not reach hangs in a circle.
        val order = ArrayList<Int>()
        parents.indices.filterTo(order) { parents[it] < 0 }
        val children = parents.indices.groupBy { parents[it] }
        var next = 0
        while (next < order.size) children[order[next++]]?.let { order.addAll(it) }
        if (order.size != nodes.size) fail("is damaged")

        val clips = json.objects("animations").mapNotNull { clip(it) }
        val moving = BooleanArray(nodes.size)
        for (clip in clips) for (track in clip.tracks) moving[track.node] = true
        val worlds = arrayOfNulls<FloatArray>(nodes.size)
        val shown = BooleanArray(nodes.size)
        val scenes = json.objects("scenes")
        val roots = scenes.getOrNull(json.int("scene") ?: 0)?.list("nodes")?.mapNotNull { (it as? Double)?.toInt() }?.toSet()
        val walks = BooleanArray(nodes.size)
        val unseen = BooleanArray(nodes.size)
        for (i in order) {
            val parent = parents[i]
            val name = nodes[i].text("name")
            val own = local(nodes[i])
            worlds[i] = if (parent < 0) own else multiply(worlds[parent]!!, own)
            shown[i] = if (parent < 0) roots == null || i in roots else shown[parent]
            if (parent >= 0) {
                if (moving[parent]) moving[i] = true
                walks[i] = walks[parent]
                unseen[i] = unseen[parent]
            }
            if (name in floor) walks[i] = true
            if (name in hidden) unseen[i] = true
        }
        val known = nodes.map { it.text("name") }.toSet()
        (floor + hidden).firstOrNull { it !in known }?.let { fail("has no node called $it") }

        val parts = ArrayList<HomePart>()
        val ground = Triangles()
        var reach = 0f
        for (i in order) {
            val mesh = nodes[i].int("mesh")?.let { meshes.getOrNull(it) } ?: continue
            if (!shown[i]) continue
            // A skin takes the place of its bones, here as they are at rest.
            val skin = nodes[i].int("skin")?.let { json.objects("skins").getOrNull(it) }
            val bone = (skin?.list("joints")?.firstOrNull() as? Double)?.toInt()?.takeIf { it in nodes.indices }
            val world = if (bone == null) worlds[i]!! else multiply(worlds[bone]!!, skin!!.int("inverseBindMatrices")
                ?.let { index -> Numbers(index, 16).let { m -> if (m.count > 0) FloatArray(16) { p -> m.float(0, p) } else null } } ?: IDENTITY)
            val moves = moving[i] && bone == null
            for (primitive in mesh.objects("primitives")) {
                val part = part(primitive, world, if (moves) i else -1, !unseen[i],
                    if (moves) null else ground, floor.isEmpty() || walks[i]) ?: continue
                parts.add(part)
                val at = if (moves) FloatArray(3) { world[it] * part.center[0] + world[it + 4] * part.center[1] + world[it + 8] * part.center[2] + world[it + 12] }
                    else part.center
                reach = max(reach, sqrt(at[0] * at[0] + at[1] * at[1] + at[2] * at[2]) + part.radius * if (moves) size(world) else 1f)
            }
        }
        if (parts.isEmpty()) fail("shows nothing")
        val mover = if (parts.none { it.node >= 0 }) null else Mover(nodes.mapIndexed { i, node ->
            Mover.Node(parents[i], node.floats("matrix", 16), move(node), turn(node), scale(node))
        }, clips)
        return HomeModel(parts, textures, mover, ground.corners.copyOf(ground.count * 9), ground.walkable.copyOf(ground.count), reach)
    }

    private fun size(world: FloatArray) = (0..2).maxOf { c -> sqrt((0..2).sumOf { (world[c * 4 + it] * world[c * 4 + it]).toDouble() }).toFloat() }

    private class Triangles {
        var corners = FloatArray(9 * 1024)
        var walkable = BooleanArray(1024)
        var count = 0
        fun add(source: FloatArray, a: Int, b: Int, c: Int, walks: Boolean) {
            if (count == walkable.size) { corners = corners.copyOf(corners.size * 2); walkable = walkable.copyOf(walkable.size * 2) }
            var at = count * 9
            for (corner in intArrayOf(a, b, c)) for (axis in 0..2) corners[at++] = source[corner * 3 + axis]
            walkable[count++] = walks
        }
    }

    /** Null for lines, points and what is not to be seen. */
    private fun part(primitive: Map<*, *>, world: FloatArray, node: Int, seen: Boolean, ground: Triangles?, walks: Boolean): HomePart? {
        val mode = primitive.int("mode") ?: 4
        if (mode !in 4..6) return null
        val attributes = primitive.obj("attributes") ?: fail("is damaged")
        val positions = Numbers(attributes.int("POSITION") ?: return null, 3)
        val count = positions.count
        total += count
        if (total > MOST_VERTICES) fail("has too many details: more than ${MOST_VERTICES / 1000} thousand corners")
        val material = primitive.int("material")?.let { materials.getOrNull(it) } ?: emptyMap<String, Any?>()
        val look = look(material)

        val given = primitive.int("indices")?.let { Numbers(it, 1) }
        val listed = IntArray(given?.count ?: count) { given?.int(it) ?: it }
        if (listed.any { it !in 0 until count }) fail("is damaged")
        val indices = when (mode) {
            4 -> listed.copyOf(listed.size / 3 * 3)
            else -> IntArray(max(0, listed.size - 2) * 3) { // strips and fans
                val i = it / 3
                val odd = mode == 5 && i % 2 == 1
                listed[when (it % 3) {
                    0 -> if (mode == 6) 0 else if (odd) i + 1 else i
                    1 -> if (mode == 6) i + 1 else if (odd) i else i + 1
                    else -> i + 2
                }]
            }
        }
        if (indices.isEmpty()) return null
        total += indices.size / 3
        if (total > MOST_VERTICES) fail("has too many details")

        // What stays where it is gets its place here, what moves gets it when it is drawn.
        val place = if (node >= 0) null else world
        val xyz = FloatArray(count * 3)
        for (i in 0 until count) {
            val x = positions.float(i, 0)
            val y = positions.float(i, 1)
            val z = positions.float(i, 2)
            for (axis in 0..2) xyz[i * 3 + axis] = if (place == null) (if (axis == 0) x else if (axis == 1) y else z)
                else place[axis] * x + place[axis + 4] * y + place[axis + 8] * z + place[axis + 12]
        }
        val cover = when (material.text("alphaMode")) { "MASK" -> Skin.HOLES; "BLEND" -> Skin.GLASS; else -> Skin.SOLID }
        if (ground != null && (cover == Skin.SOLID || !seen))
            for (i in indices.indices step 3) ground.add(xyz, indices[i], indices[i + 1], indices[i + 2], walks)
        if (!seen) return null

        val transform = look.texture?.obj("extensions")?.obj("KHR_texture_transform")
        val set = transform?.int("texCoord") ?: look.texture?.int("texCoord") ?: 0
        val uvs = attributes.int("TEXCOORD_$set")?.let { Numbers(it, 2) }?.takeIf { it.count >= count }
        val shift = transform?.floats("offset", 2) ?: FloatArray(2)
        val stretch = transform?.floats("scale", 2) ?: floatArrayOf(1f, 1f)
        val twist = transform?.number("rotation")?.toFloat() ?: 0f
        val normals = if (look.lit) attributes.int("NORMAL")?.let { Numbers(it, 3) }?.takeIf { it.count >= count } else null
        val tints = attributes.int("COLOR_0")?.let { Numbers(it, 3) }?.takeIf { it.count >= count }

        val vertices = ByteBuffer.allocateDirect(count * HomeModel.STRIDE).order(ByteOrder.nativeOrder())
        val low = FloatArray(3) { Float.MAX_VALUE }
        val high = FloatArray(3) { -Float.MAX_VALUE }
        for (i in 0 until count) {
            for (axis in 0..2) {
                val v = xyz[i * 3 + axis]
                vertices.putFloat(v)
                low[axis] = min(low[axis], v)
                high[axis] = max(high[axis], v)
            }
            val u = (uvs?.float(i, 0) ?: 0f) * stretch[0]
            val v = (uvs?.float(i, 1) ?: 0f) * stretch[1]
            vertices.putFloat(shift[0] + cos(twist) * u + sin(twist) * v)
            vertices.putFloat(shift[1] - sin(twist) * u + cos(twist) * v)
            var light = 1f
            if (look.lit) {
                // As from a bright sky: from above, and a little from everywhere else.
                var up = 0.3f
                if (normals != null) {
                    val n = FloatArray(3) { world[it] * normals.float(i, 0) + world[it + 4] * normals.float(i, 1) + world[it + 8] * normals.float(i, 2) }
                    val length = sqrt(n[0] * n[0] + n[1] * n[1] + n[2] * n[2])
                    if (length > 1e-6f) up = (0.8f * n[1] + 0.4f * n[0] + 0.45f * n[2]) / length
                }
                light = (0.55f + 0.45f * up + look.glow).coerceIn(0f, 1f)
            }
            // Colors are given as amounts of light, and are multiplied here with pictures that are made for a screen.
            for (c in 0..2) vertices.put(byte(screen(look.color[c] * (tints?.float(i, c) ?: 1f) * light)))
            vertices.put(byte(look.color[3] * if (tints != null && tints.hasAlpha) tints.float(i, 3) else 1f))
        }
        vertices.rewind0()
        val wide = count > 65535
        val order = ByteBuffer.allocateDirect(indices.size * if (wide) 4 else 2).order(ByteOrder.nativeOrder())
        for (index in indices) if (wide) order.putInt(index) else order.putShort(index.toShort())
        order.rewind0()
        val center = FloatArray(3) { (low[it] + high[it]) / 2 }
        val radius = sqrt((0..2).sumOf { ((high[it] - low[it]) / 2.0).pow(2) }).toFloat()
        return HomePart(vertices, order, wide, indices.size, look.texture?.int("index")?.let { texture(it) } ?: -1,
            HomePart.Surface(cover, if (cover == Skin.HOLES) material.number("alphaCutoff")?.toFloat() ?: 0.5f else 0f,
                material["doubleSided"] == true, world.mirrors()), node, center, radius)
    }

    private fun clip(animation: Map<*, *>): Mover.Clip? {
        val samplers = animation.objects("samplers")
        val tracks = animation.objects("channels").mapNotNull { channel ->
            val target = channel.obj("target") ?: return@mapNotNull null
            val node = target.int("node")?.takeIf { it in nodes.indices } ?: return@mapNotNull null
            val path = when (target.text("path")) {
                "translation" -> Mover.Path.MOVE; "rotation" -> Mover.Path.TURN; "scale" -> Mover.Path.SCALE
                else -> return@mapNotNull null
            }
            val sampler = samplers.getOrNull(channel.int("sampler") ?: -1) ?: fail("is damaged")
            val times = Numbers(sampler.int("input") ?: fail("is damaged"), 1)
            val values = Numbers(sampler.int("output") ?: fail("is damaged"), path.size)
            // A curve has three values for each time, of which the middle one is the place.
            val curve = sampler.text("interpolation") == "CUBICSPLINE"
            if (times.count == 0 || values.count < times.count * if (curve) 3 else 1) return@mapNotNull null
            Mover.Track(node, path, FloatArray(times.count) { times.float(it, 0) },
                FloatArray(times.count * path.size) { values.float(it / path.size * (if (curve) 3 else 1) + if (curve) 1 else 0, it % path.size) },
                sampler.text("interpolation") == "STEP")
        }
        return if (tracks.isEmpty()) null else Mover.Clip(tracks.maxOf { it.times.last() }, tracks)
    }

    companion object {
        const val MOST_VERTICES = 1_500_000
        private const val MOST_NODES = 20_000
        private val IDENTITY = FloatArray(16) { if (it % 5 == 0) 1f else 0f }
        private val IMPOSSIBLE = setOf("KHR_draco_mesh_compression", "EXT_meshopt_compression", "KHR_texture_basisu", "EXT_texture_webp")

        /** Reads a .gltf or .glb file of a home in [folder]. */
        fun read(file: File, folder: File, floor: Set<String> = emptySet(), hidden: Set<String> = emptySet()): HomeModel {
            val files = { path: String -> HomeFiles.inside(folder, File(file.parentFile, path).relativeTo(folder).path) }
            val gltf = if (file.extension.lowercase() == "glb") {
                val data = map(file)
                if (data.capacity() < 20 || data.getInt(0) != 0x46546C67 || data.getInt(4) != 2) throw IOException("${file.name} is no glTF 2.0 model")
                val size = data.getInt(12)
                if (size < 0 || 20L + size > data.capacity() || data.getInt(16) != 0x4E4F534A) throw IOException("${file.name} is damaged")
                val text = ByteArray(size).also { val part = data.part(20, size); part.get(it) }.toString(Charsets.UTF_8)
                val at = 20 + (size + 3) / 4 * 4
                val body = if (at + 8 > data.capacity()) null else {
                    val length = data.getInt(at)
                    if (length < 0 || at + 8L + length > data.capacity()) throw IOException("${file.name} is cut off")
                    data.part(at + 8, length)
                }
                Gltf(Json.parseObject(text), body, files)
            } else Gltf(Json.parseObject(HomeFiles.readText(file)), null, files)
            if (gltf.json.obj("asset")?.text("version")?.startsWith("2") != true) throw IOException("${file.name} is no glTF 2.0 model")
            return try { gltf.read(floor, hidden) }
                catch (e: IndexOutOfBoundsException) { throw IOException("the model is damaged") }
                catch (e: IllegalArgumentException) { throw IOException("the model is damaged") }
        }

        private fun map(file: File): ByteBuffer = RandomAccessFile(file, "r").use {
            if (it.length() > Int.MAX_VALUE) throw IOException("${file.name} is too large")
            it.channel.map(FileChannel.MapMode.READ_ONLY, 0, it.length()).order(ByteOrder.LITTLE_ENDIAN)
        }

        private fun byte(value: Float) = (value.coerceIn(0f, 1f) * 255 + 0.5f).toInt().toByte()
        private fun screen(light: Float) = max(0f, light).pow(1 / 2.2f)
        private fun ByteBuffer.rewind0() { (this as java.nio.Buffer).rewind() }

        /** Undoes the %20 of web addresses. */
        fun unescape(uri: String): String {
            val out = java.io.ByteArrayOutputStream()
            val bytes = uri.toByteArray()
            var i = 0
            while (i < bytes.size) {
                val code = if (bytes[i] == '%'.code.toByte() && i + 2 < bytes.size) String(bytes, i + 1, 2).toIntOrNull(16) else null
                if (code != null) { out.write(code); i += 3 } else out.write(bytes[i++].toInt())
            }
            return out.toString("UTF-8")
        }

        /** Android has its own only since version 8. */
        fun base64(text: String): ByteArray {
            val out = java.io.ByteArrayOutputStream(text.length * 3 / 4)
            var bits = 0
            var held = 0
            for (c in text) {
                val value = when (c) {
                    in 'A'..'Z' -> c - 'A'; in 'a'..'z' -> c - 'a' + 26; in '0'..'9' -> c - '0' + 52
                    '+' -> 62; '/' -> 63; '=' -> break; else -> continue
                }
                bits = bits shl 6 or value
                held += 6
                if (held >= 8) { held -= 8; out.write(bits shr held and 255) }
            }
            return out.toByteArray()
        }
    }
}

/** Whether a ball may be seen through a projection [m], column by column. */
fun inView(m: FloatArray, center: FloatArray, radius: Float): Boolean {
    // Each side of the view is the fourth row of the matrix plus or minus another one.
    for (row in 0..2) for (sign in intArrayOf(1, -1)) {
        val x = m[3] + sign * m[row]
        val y = m[7] + sign * m[4 + row]
        val z = m[11] + sign * m[8 + row]
        val w = m[15] + sign * m[12 + row]
        if (x * center[0] + y * center[1] + z * center[2] + w < -radius * sqrt(x * x + y * y + z * z)) return false
    }
    return true
}
