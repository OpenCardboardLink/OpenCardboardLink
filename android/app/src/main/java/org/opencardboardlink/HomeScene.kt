package org.opencardboardlink

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLES20.*
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.SystemClock
import android.util.Log
import java.nio.Buffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import kotlin.math.*

/** Draws a custom home's model for [VrRenderer], which calls everything but [problem] on the GL thread. */
class HomeScene(
    /** Told on any thread, once per home, that some pictures of it do not work on this phone. */
    private val problem: (String) -> Unit,
) {
    private class Program(val id: Int) {
        val matrix = glGetUniformLocation(id, "m")
        val light = glGetUniformLocation(id, "l")
        val cutoff = glGetUniformLocation(id, "k")
        val solid = glGetUniformLocation(id, "o")
    }

    /** A decoded picture on its way to the graphics chip. */
    private class Decoded(val job: Any, val index: Int, val bitmap: Bitmap?, val ktx: Ktx?)

    private lateinit var plain: Program
    private lateinit var holes: Program
    private var model: HomeModel? = null
    @Volatile private var job = Any() // a new one abandons the pictures still being decoded
    private var textures = IntArray(0)
    private var buffers = IntArray(0) // for each part its corners, then its triangles
    private var white = 0
    private var loaded = 0 // parts
    private var waiting = 0 // pictures
    private var told = false
    private var limit = 2048
    private var anySize = false // pictures of any size may repeat and have smaller versions
    private var started = 0L
    // Its thread ends by itself when there is nothing to decode, or each start of VR would leave one behind.
    private val decoder = ThreadPoolExecutor(1, 1, 5, TimeUnit.SECONDS, LinkedBlockingQueue()).apply { allowCoreThreadTimeOut(true) }
    private val decoded = ConcurrentLinkedQueue<Decoded>()
    private val mvp = FloatArray(16)
    private val moved = FloatArray(16)
    private val glass = ArrayList<HomePart>()
    private var index = HashMap<HomePart, Int>()

    /** There is a new GL context, so everything is loaded again. */
    fun created(link: (String, String, Array<out String>) -> Int) {
        val vertex = "uniform mat4 m; attribute vec3 p; attribute vec2 t; attribute vec4 a; varying highp vec2 uv; varying lowp vec4 c;" +
            "void main(){ uv=t; c=a; gl_Position=m*vec4(p,1.0); }"
        fun fragment(cut: String) = "precision mediump float; uniform sampler2D s; uniform float l; uniform float o; uniform float k;" +
            "varying highp vec2 uv; varying lowp vec4 c; void main(){ vec4 d=texture2D(s,uv)*c; $cut float a=max(d.a,o); gl_FragColor=vec4(d.rgb*(a*l),a); }"
        // Leaving out pixels slows down everything a program draws, so only what has holes gets that.
        plain = Program(link(vertex, fragment(""), arrayOf("p", "t", "a")))
        holes = Program(link(vertex, fragment("if(d.a<k) discard;"), arrayOf("p", "t", "a")))
        val size = IntArray(1)
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, size, 0)
        limit = size[0]
        val version = glGetString(GL_VERSION).orEmpty()
        anySize = "OpenGL ES 3" in version || "GL_OES_texture_npot" in glGetString(GL_EXTENSIONS).orEmpty()
        textures = IntArray(0); buffers = IntArray(0); white = 0
        model = null
        job = Any()
    }

    /** Loads some more of a home, or frees the last one for null. Call once per frame. Returns whether it can be drawn. */
    fun prepare(next: HomeModel?): Boolean {
        if (next !== model) {
            if (textures.isNotEmpty()) glDeleteTextures(textures.size, textures, 0)
            if (buffers.isNotEmpty()) glDeleteBuffers(buffers.size, buffers, 0)
            textures = IntArray(next?.textures?.size ?: 0)
            buffers = IntArray((next?.parts?.size ?: 0) * 2)
            index = HashMap()
            next?.parts?.forEachIndexed { i, part -> index[part] = i }
            loaded = 0
            decoded.clear()
            job = Any()
            model = next
            told = false
            started = SystemClock.elapsedRealtime()
            next?.let { decode(it) }
        }
        if (next == null) return false
        if (white == 0) {
            val id = IntArray(1)
            glGenTextures(1, id, 0)
            white = id[0]
            glBindTexture(GL_TEXTURE_2D, white)
            glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, 1, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, java.nio.ByteBuffer.allocateDirect(4).apply { putInt(0, -1) })
            glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST)
        }
        // Only a little at a time, as the view must go on following the head meanwhile.
        val until = SystemClock.elapsedRealtime() + LOAD_MILLIS
        while (loaded < next.parts.size && SystemClock.elapsedRealtime() < until) upload(next.parts[loaded], loaded++)
        if (loaded == next.parts.size) while (SystemClock.elapsedRealtime() < until) {
            val picture = decoded.poll() ?: break
            if (picture.job !== job) { picture.bitmap?.recycle(); continue }
            upload(next.textures[picture.index], picture)
            waiting--
        }
        return loaded == next.parts.size && waiting == 0
    }

    /** Stops decoding. Any thread. */
    fun close() { job = Any() }

    private fun decode(model: HomeModel) {
        waiting = model.textures.size
        val mine = job
        // Pictures that are not compressed for the chip take 4 bytes for each pixel, so many of them get smaller.
        val most = min(limit, if (model.textures.count { !Ktx.isKtx(it.data) } > 8) 1024 else 2048)
        model.textures.forEachIndexed { i, texture ->
            decoder.execute {
                while (job === mine && decoded.size > 2) Thread.sleep(5) // or they would fill the memory
                if (job !== mine) return@execute
                var bitmap: Bitmap? = null
                var ktx: Ktx? = null
                try { if (Ktx.isKtx(texture.data)) ktx = Ktx.parse(texture.data) else bitmap = picture(texture, most) }
                catch (e: Exception) { Log.w(TAG, "Picture $i of the home", e) }
                catch (e: OutOfMemoryError) { Log.w(TAG, "Picture $i of the home", e) }
                decoded.add(Decoded(mine, i, bitmap, ktx))
            }
        }
    }

    private fun picture(texture: HomeTexture, most: Int): Bitmap? {
        val data = texture.data.duplicate()
        val bytes = ByteArray(data.remaining()).also { data.get(it) }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        options.inJustDecodeBounds = false
        options.inSampleSize = sampleSize(options.outWidth, options.outHeight, most, most)
        options.inPremultiplied = false // the shader does that
        options.inPreferredConfig = Bitmap.Config.ARGB_8888
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    }

    private fun upload(part: HomePart, i: Int) {
        glGenBuffers(2, buffers, i * 2)
        (part.vertices as Buffer).rewind()
        (part.indices as Buffer).rewind()
        glBindBuffer(GL_ARRAY_BUFFER, buffers[i * 2])
        glBufferData(GL_ARRAY_BUFFER, part.vertices.remaining(), part.vertices, GL_STATIC_DRAW)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buffers[i * 2 + 1])
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, part.indices.remaining(), part.indices, GL_STATIC_DRAW)
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0)
    }

    private fun upload(texture: HomeTexture, picture: Decoded) {
        val id = IntArray(1)
        glGenTextures(1, id, 0)
        glBindTexture(GL_TEXTURE_2D, id[0])
        while (glGetError() != GL_NO_ERROR) { /* of something before */ }
        var width = 0
        var height = 0
        var smaller = false // versions
        val bitmap = picture.bitmap
        val ktx = picture.ktx
        if (bitmap != null) {
            width = bitmap.width
            height = bitmap.height
            GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
            bitmap.recycle()
            if (anySize || square2(width, height)) { glGenerateMipmap(GL_TEXTURE_2D); smaller = true }
        } else if (ktx != null) {
            val from = (0 until ktx.levels.size).firstOrNull { max(ktx.width shr it, ktx.height shr it) <= limit } ?: ktx.levels.size
            for (i in from until ktx.levels.size) {
                val w = max(1, ktx.width shr i)
                val h = max(1, ktx.height shr i)
                if (i == from) { width = w; height = h }
                val data = ktx.levels[i]
                if (ktx.compressed) glCompressedTexImage2D(GL_TEXTURE_2D, i - from, ktx.format, w, h, 0, data.remaining(), data)
                else glTexImage2D(GL_TEXTURE_2D, i - from, ktx.layout, w, h, 0, ktx.layout, ktx.type, data)
            }
            // All of them down to a single pixel, or the picture stays black.
            smaller = ktx.levels.size > 1 && ktx.levels.size > floor(log2(max(ktx.width, ktx.height).toFloat())).toInt()
        }
        val error = glGetError()
        if (width == 0 || error != GL_NO_ERROR) {
            Log.w(TAG, "A picture of the home was refused: $error, format ${ktx?.format?.toString(16)}")
            glDeleteTextures(1, id, 0)
            if (!told) { told = true; problem("Some pictures of this home do not work on this phone") }
            return // it stays white
        }
        val free = anySize || square2(width, height)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, if (smaller) GL_LINEAR_MIPMAP_NEAREST else GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, if (texture.smooth) GL_LINEAR else GL_NEAREST)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, if (texture.repeatX && free) GL_REPEAT else GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, if (texture.repeatY && free) GL_REPEAT else GL_CLAMP_TO_EDGE)
        textures[picture.index] = id[0]
    }

    private fun square2(width: Int, height: Int) = width and (width - 1) == 0 && height and (height - 1) == 0

    /** Moves what moves. Once per frame, before both eyes. */
    fun move() { model?.mover?.update((SystemClock.elapsedRealtime() - started) / 1000.0) }

    /** [vp] is from the home to one eye's image, and [light] its brightness, 0 to 1. Needs a cleared depth buffer. */
    fun draw(vp: FloatArray, light: Float) {
        val model = model ?: return
        glEnable(GL_DEPTH_TEST)
        for (i in 0..2) glEnableVertexAttribArray(i)
        glass.clear()
        glDisable(GL_BLEND)
        for (skin in arrayOf(Skin.SOLID, Skin.HOLES)) {
            val program = if (skin == Skin.HOLES) holes else plain
            begin(program, light, 1f)
            for (part in model.parts) if (part.surface.skin == skin) draw(program, part, model, vp)
        }
        for (part in model.parts) if (part.surface.skin == Skin.GLASS) glass.add(part)
        if (glass.isNotEmpty()) {
            glEnable(GL_BLEND)
            glDepthMask(false)
            begin(plain, light, 0f)
            // The furthest first. The fourth row of a matrix gives the distance from the eye.
            glass.sortByDescending { part ->
                val at = if (part.node < 0) vp else FloatArray(16).also { Matrix.multiplyMM(it, 0, vp, 0, model.mover!!.world(part.node), 0) }
                at[3] * part.center[0] + at[7] * part.center[1] + at[11] * part.center[2] + at[15] + part.radius
            }
            for (part in glass) draw(plain, part, model, vp)
            glDepthMask(true)
        }
        // Everything else is drawn as before.
        glEnable(GL_BLEND)
        glDisable(GL_CULL_FACE)
        glFrontFace(GL_CCW)
        glDisable(GL_DEPTH_TEST)
        glDisableVertexAttribArray(2)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0)
    }

    private fun begin(program: Program, light: Float, solid: Float) {
        glUseProgram(program.id)
        glUniform1f(program.light, light)
        glUniform1f(program.solid, solid)
    }

    private fun draw(program: Program, part: HomePart, model: HomeModel, vp: FloatArray) {
        val matrix = if (part.node < 0) vp else { Matrix.multiplyMM(moved, 0, vp, 0, model.mover!!.world(part.node), 0); moved }
        if (!inView(matrix, part.center, part.radius)) return
        matrix.copyInto(mvp)
        glUniformMatrix4fv(program.matrix, 1, false, mvp, 0)
        if (program === holes) glUniform1f(program.cutoff, part.surface.cutoff)
        if (part.surface.twoSided) glDisable(GL_CULL_FACE) else glEnable(GL_CULL_FACE)
        glFrontFace(if (part.surface.flipped) GL_CW else GL_CCW)
        glBindTexture(GL_TEXTURE_2D, textures.getOrElse(part.texture) { 0 }.takeIf { it != 0 } ?: white)
        val i = index.getValue(part)
        glBindBuffer(GL_ARRAY_BUFFER, buffers[i * 2])
        glVertexAttribPointer(0, 3, GL_FLOAT, false, HomeModel.STRIDE, 0)
        glVertexAttribPointer(1, 2, GL_FLOAT, false, HomeModel.STRIDE, 12)
        glVertexAttribPointer(2, 4, GL_UNSIGNED_BYTE, true, HomeModel.STRIDE, 20)
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, buffers[i * 2 + 1])
        glDrawElements(GL_TRIANGLES, part.count, if (part.wide) GL_UNSIGNED_INT else GL_UNSIGNED_SHORT, 0)
    }

    private companion object {
        const val TAG = "HomeScene"
        const val LOAD_MILLIS = 6L
    }
}
