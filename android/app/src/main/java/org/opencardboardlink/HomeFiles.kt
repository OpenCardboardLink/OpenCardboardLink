package org.opencardboardlink

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipException
import java.util.zip.ZipFile

/** Custom homes as files, without Android dependencies. The format is described in docs/HOMES.md. */

/** A home that lies unpacked in a folder. */
class HomeSpec(
    val name: String,
    /** The glTF model, or null for a home that is only a picture all around. */
    val model: File?,
    /** The 360 picture around it, or null. */
    val sky: File?,
    val sound: File?,
    /** Where the feet are at first, in meters, or null for the middle of the model. */
    val start: FloatArray?,
    /** The degrees to the right of the model's front (-z) that are faced at first. */
    val turn: Float,
    /** How high the eyes are above the floor, in meters. */
    val eyes: Float,
    /** Names of the only nodes to walk on. Empty for everything that is level. */
    val floor: Set<String>,
    /** Names of nodes that are not drawn, such as a simple floor. */
    val hidden: Set<String>,
)

object HomeFiles {
    const val MANIFEST = "home.json"
    private const val VERSION = 1
    const val EYES = 1.6f
    /** Names inside the scene.zip of a Meta Quest home. */
    private const val QUEST_MODEL = ".ovrscene"
    private const val QUEST_APK = "assets/scene.zip"
    private val WANTED = setOf("gltf", "glb", "bin", "ktx", "png", "jpg", "jpeg", "ogg", "mp3", "json")
    private val MODELS = setOf("gltf", "glb")
    private val PICTURES = setOf("jpg", "jpeg")
    private val SOUNDS = setOf("ogg", "mp3")
    private const val MOST_FILES = 4000
    private const val MOST_BYTES = 600L * 1024 * 1024
    private const val MOST_TEXT = 32L * 1024 * 1024

    /**
     * Unpacks a home into the empty [folder]: a home of this app, a plain .glb model, or the scene.zip, .ovrscene or
     * app (.apk) of a Quest home.
     */
    fun unpack(source: File, folder: File) = Unpacking(folder).run(source, 0)

    private class Unpacking(private val folder: File) {
        private var files = 0
        private var bytes = 0L

        fun run(source: File, depth: Int) {
            val head = ByteArray(4)
            source.inputStream().use { if (it.read(head) < 4) throw IOException("the file is empty") }
            when (String(head, Charsets.ISO_8859_1)) {
                "glTF" -> source.inputStream().use { save(it, "model.glb") }
                "PK\u0003\u0004" -> try { ZipFile(source).use { archive(it, depth) } }
                    catch (e: ZipException) { throw IOException("the archive is damaged") }
                else -> throw IOException("this is no home")
            }
        }

        private fun archive(zip: ZipFile, depth: Int) {
            if (depth > 2) throw IOException("this is no home")
            val entries = zip.entries().toList().filter { !it.isDirectory }
            entries.firstOrNull { it.name == QUEST_APK }?.let { return inner(zip, it, depth) }
            val quest = entries.firstOrNull { it.name.lowercase().endsWith(QUEST_MODEL) }
            if (quest != null) inner(zip, quest, depth)
            for (entry in entries) {
                val kind = File(entry.name).extension.lowercase()
                if (kind !in WANTED || quest != null && kind !in SOUNDS) continue
                zip.getInputStream(entry).use { save(it, entry.name) }
            }
        }

        private fun inner(zip: ZipFile, entry: ZipEntry, depth: Int) {
            val part = File(folder, "part$depth.tmp")
            try {
                zip.getInputStream(entry).use { write(it, part) }
                run(part, depth + 1)
            } finally { part.delete() }
        }

        private fun save(from: InputStream, name: String) {
            val file = inside(folder, name) ?: throw IOException("the archive has a file outside of it")
            file.parentFile?.mkdirs()
            write(from, file)
        }

        // What an archive says about its sizes may be wrong, so what is written is counted.
        private fun write(from: InputStream, file: File) {
            if (++files > MOST_FILES) throw IOException("too many files")
            file.outputStream().use { out ->
                val buffer = ByteArray(65536)
                while (true) {
                    val size = from.read(buffer)
                    if (size < 0) break
                    bytes += size
                    if (bytes > MOST_BYTES) throw IOException("it is too large")
                    out.write(buffer, 0, size)
                }
            }
        }
    }

    /** The file at a [path] in [folder], or null if the path leads out of it. */
    fun inside(folder: File, path: String): File? {
        val file = File(folder, path.replace('\\', '/'))
        return file.takeIf { it.canonicalPath.startsWith(folder.canonicalPath + File.separator) }
    }

    fun readText(file: File): String {
        if (file.length() > MOST_TEXT) throw IOException("${file.name} is too large")
        return file.readText()
    }

    /** Reads what kind of home is in a [folder]. */
    fun open(folder: File): HomeSpec {
        val all = folder.walkTopDown().maxDepth(8).filter { it.isFile }.sortedWith(compareBy({ it.path.count { c -> c == '/' } }, { it.path })).toList()
        val manifest = all.firstOrNull { it.name == MANIFEST }
        if (manifest == null) {
            val model = all.firstOrNull { it.extension.lowercase() in MODELS } ?: throw IOException("it has no model")
            val sound = all.firstOrNull { it.name == "_BACKGROUND_LOOP.ogg" } ?: all.firstOrNull { it.extension.lowercase() in SOUNDS }
            return HomeSpec("Your home", model, null, sound, null, 0f, EYES, emptySet(), emptySet())
        }
        val json = Json.parseObject(readText(manifest))
        val version = json.int("home") ?: throw IOException("$MANIFEST does not say \"home\": $VERSION")
        if (version > VERSION) throw IOException("it needs a newer version of this app")
        fun file(key: String, kinds: Set<String>): File? {
            val path = json.text(key) ?: return null
            val file = inside(manifest.parentFile!!, path)?.takeIf { it.isFile } ?: throw IOException("$path is missing")
            if (file.extension.lowercase() !in kinds) throw IOException("$path is not a file of these: ${kinds.joinToString()}")
            return file
        }
        val model = file("model", MODELS)
        val sky = file("sky", PICTURES)
        if (model == null && sky == null) throw IOException("it has neither a model nor a sky")
        return HomeSpec(
            json.text("name")?.trim()?.take(40)?.ifEmpty { null } ?: "Your home", model, sky, file("sound", SOUNDS),
            json.floats("start", 3), json.number("turn")?.toFloat() ?: 0f, (json.number("eyes")?.toFloat() ?: EYES).coerceIn(0.2f, 3f),
            json.list("floor").filterIsInstance<String>().toSet(), json.list("hidden").filterIsInstance<String>().toSet())
    }
}
