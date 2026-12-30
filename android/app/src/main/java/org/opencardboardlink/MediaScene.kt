package org.opencardboardlink

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.GLES20.*
import android.opengl.GLUtils
import android.opengl.Matrix
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * How the photo or video is shown.
 *
 * @param width of the whole frame in pixels, both eyes included
 * @param area the part of a 360 image it is, used only for [Around.FULL]
 * @param theatre whether a flat picture is on the cinema screen
 * @param zoom one of [Projection.ZOOMS], for a flat picture at home
 */
data class MediaLook(val video: Boolean, val format: ViewFormat, val width: Int, val height: Int, val area: PanoArea? = null,
                     val theatre: Boolean = false, val zoom: Float = 1f) {
    val surrounds get() = format.surrounds

    /** What a flat picture is on, for the pointer. */
    fun panel() = Projection.panel(Projection.aspect(format, width, height), theatre, zoom)

    internal fun mesh() = when (format.around) {
        Around.FLAT -> Projection.panelMesh(panel())
        Around.HALF -> Projection.sphereMesh(PanoArea.HALF)
        Around.FULL -> Projection.sphereMesh(area ?: PanoArea.FULL)
    }
}

/**
 * Draws a photo or video for [VrRenderer], which calls [created], [update] and [draw] on the GL thread.
 *
 * @param videoReady called on the GL thread with the surface for the player, or null if it needs none, and with what the
 *   surface before that belongs to. Release that once the player has the new one: a decoder fails without its surface
 * @param imageLost called on the GL thread when the photo must be read again: its memory is freed once it is on the GPU
 */
class MediaScene(private val videoReady: (Surface?, SurfaceTexture?) -> Unit, private val imageLost: () -> Unit) {
    /** Whether there must be a surface for a video. Keep it on from one video to the next. */
    @Volatile var video = false
    @Volatile private var arrived = false // a picture of the current video
    private val lock = Any()
    private var look: MediaLook? = null // guarded by lock
    private var image: Bitmap? = null // guarded by lock, waits for the GL thread

    // The rest is for the GL thread only.
    private var shown: MediaLook? = null
    private var videoSeen = false
    private var frames: SurfaceTexture? = null
    private var lostFrames: SurfaceTexture? = null // of a lost context
    private var videoTexture = 0
    private var imageTexture = 0
    private var flat: Shader? = null
    private var external: Shader? = null
    private var buffer = 0
    private var vertices = 0
    private var meshFor: MediaLook? = null
    private val turn = FloatArray(16)
    private val mvp = FloatArray(16)
    private val window = FloatArray(4)
    private val videoMatrix = FloatArray(16)
    // Bitmaps have their first row at 0, unlike GL.
    private val imageMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0); it[5] = -1f; it[13] = 1f }

    private val ready get() = shown?.let { if (it.video) videoSeen && frames != null else imageTexture != 0 } == true
    /** Whether there is a picture that takes the place of the environment. GL thread only. */
    val surrounds get() = ready && shown?.surrounds == true
    /** Whether it belongs into the cinema, and not into the home environment. GL thread only. */
    val inTheatre get() = shown?.theatre == true

    private class Shader(val id: Int) {
        val matrix = glGetUniformLocation(id, "m")
        val window = glGetUniformLocation(id, "w")
        val texture = glGetUniformLocation(id, "t")
        val shade = glGetUniformLocation(id, "c")
    }

    /**
     * Shows something, or nothing for null. A new photo comes with its [next] image, which this takes over: do not use
     * the bitmap afterwards. Without one, the photo stays and only the way it is shown changes. Any thread.
     */
    fun show(how: MediaLook?, next: Bitmap? = null) = synchronized(lock) {
        look = how
        if (next != null || how == null || how.video) {
            image?.recycle()
            image = next
        }
    }

    /** Hides the last picture of the video before. Call after closing that and before opening the next. Any thread. */
    fun hold() { arrived = false }

    /** There is a new GL context. [program] links a vertex and a fragment shader with the names of their attributes. */
    fun created(program: (String, String, Array<out String>) -> Int) {
        flat = shader(program, "", "sampler2D")
        external = shader(program, "#extension GL_OES_EGL_image_external : require\n", "samplerExternalOES")
        buffer = 0
        meshFor = null
        if (imageTexture != 0 && synchronized(lock) { image == null }) imageLost()
        imageTexture = 0
        videoTexture = 0
        frames?.let { lostFrames = it }
        frames = null
    }

    private fun shader(program: (String, String, Array<out String>) -> Int, header: String, sampler: String) = Shader(program(
        "uniform mat4 m; uniform mat4 t; uniform vec4 w; attribute vec3 p; attribute vec2 a; varying vec2 uv;" +
            "void main(){ vec2 q=a*w.xy+w.zw; uv=(t*vec4(q.x,1.0-q.y,0.0,1.0)).xy; gl_Position=m*vec4(p,1.0); }",
        // Medium precision is too coarse for the pixels of a large picture.
        header + "#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n" +
            "uniform $sampler s; uniform float c; varying vec2 uv; void main(){ gl_FragColor=vec4(texture2D(s,uv).rgb*c,1.0); }",
        arrayOf("p", "a")))

    /** Takes over new pictures. Call once per frame, before drawing the eyes. */
    fun update() {
        val wanted = video
        if (wanted && frames == null) {
            videoTexture = texture(EXTERNAL_TEXTURE)
            arrived = false
            frames = SurfaceTexture(videoTexture).also {
                it.setOnFrameAvailableListener { arrived = true }
                videoReady(Surface(it), lostFrames)
            }
            lostFrames = null
        } else if (!wanted && (frames != null || lostFrames != null)) {
            videoReady(null, frames ?: lostFrames)
            frames = null
            lostFrames = null
            if (videoTexture != 0) glDeleteTextures(1, intArrayOf(videoTexture), 0)
            videoTexture = 0
        }
        videoSeen = arrived // before taking the picture, or the last one of another video could be seen
        frames?.let { it.updateTexImage(); it.getTransformMatrix(videoMatrix) }
        var next: Bitmap? = null
        synchronized(lock) { shown = look; next = image; image = null }
        next?.let { upload(it); it.recycle() }
        val now = shown
        if (imageTexture != 0 && (now == null || now.video)) {
            glDeleteTextures(1, intArrayOf(imageTexture), 0)
            imageTexture = 0
        }
        if (now != null && needsMesh(now)) load(now)
    }

    private fun texture(target: Int): Int {
        val id = IntArray(1)
        glGenTextures(1, id, 0)
        glBindTexture(target, id[0])
        glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        return id[0]
    }

    private fun upload(bitmap: Bitmap) {
        if (imageTexture == 0) imageTexture = texture(GL_TEXTURE_2D) else glBindTexture(GL_TEXTURE_2D, imageTexture)
        val limit = IntArray(1)
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, limit, 0)
        val scale = limit[0].toFloat() / maxOf(bitmap.width, bitmap.height)
        if (scale >= 1f) return GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
        val fitted = Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).toInt().coerceAtLeast(1),
            (bitmap.height * scale).toInt().coerceAtLeast(1), true)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, fitted, 0)
        fitted.recycle()
    }

    /** Only a different shape needs another mesh, not a video with the same shape or swapped eyes. */
    private fun needsMesh(next: MediaLook): Boolean {
        val last = meshFor ?: return true
        if (last === next) return false
        if (last.format.around != next.format.around) return true
        return when (next.format.around) {
            Around.FLAT -> last.theatre != next.theatre || last.zoom != next.zoom ||
                Projection.aspect(last.format, last.width, last.height) != Projection.aspect(next.format, next.width, next.height)
            Around.HALF -> false
            Around.FULL -> last.area != next.area
        }
    }

    private fun load(next: MediaLook) {
        val data = next.mesh()
        if (buffer == 0) buffer = IntArray(1).also { glGenBuffers(1, it, 0) }[0]
        glBindBuffer(GL_ARRAY_BUFFER, buffer)
        glBufferData(GL_ARRAY_BUFFER, data.size * 4, ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder())
            .asFloatBuffer().apply { put(data); position(0) }, GL_STATIC_DRAW)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        vertices = data.size / Projection.FLOATS
        meshFor = next
    }

    /**
     * Draws it for an [eye], 0 being left.
     *
     * @param projection of the eye
     * @param head the view matrix without the distance between the eyes, for a picture all around
     * @param eyeView the projection times the eye's own view matrix, for a flat picture
     * @param yaw where the middle of the picture is, in radians to the right
     * @param shade brightness, 0..1
     */
    fun draw(eye: Int, projection: FloatArray, head: FloatArray, eyeView: FloatArray, yaw: Float, shade: Float) {
        val now = shown ?: return
        if (!ready) return
        val program = (if (now.video) external else flat) ?: return
        if (now.surrounds) Matrix.multiplyMM(mvp, 0, projection, 0, head, 0) else eyeView.copyInto(mvp)
        Matrix.rotateM(mvp, 0, -Math.toDegrees(yaw.toDouble()).toFloat(), 0f, 1f, 0f)
        Projection.eyeWindow(now.format, eye, now.width, now.height, window)
        glUseProgram(program.id)
        glUniformMatrix4fv(program.matrix, 1, false, mvp, 0)
        glUniformMatrix4fv(program.texture, 1, false, if (now.video) videoMatrix else imageMatrix, 0)
        glUniform4fv(program.window, 1, window, 0)
        glUniform1f(program.shade, shade)
        glBindTexture(if (now.video) EXTERNAL_TEXTURE else GL_TEXTURE_2D, if (now.video) videoTexture else imageTexture)
        glBindBuffer(GL_ARRAY_BUFFER, buffer)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, Projection.FLOATS * 4, 0)
        glVertexAttribPointer(1, 2, GL_FLOAT, false, Projection.FLOATS * 4, 12)
        glEnableVertexAttribArray(0)
        glEnableVertexAttribArray(1)
        glDrawArrays(GL_TRIANGLES, 0, vertices)
        glBindBuffer(GL_ARRAY_BUFFER, 0) // everything else is drawn from the app's own memory
    }

    private companion object { const val EXTERNAL_TEXTURE = 0x8D65 } // GL_TEXTURE_EXTERNAL_OES
}
