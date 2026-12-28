package org.opencardboardlink

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.GLES20.*
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.*

private const val APP_SHORT_SIDE = 720
private const val APP_LONG_SIDE = 1280
private const val EXTERNAL = 0x8D65 // GL_TEXTURE_EXTERNAL_OES
private const val EYE = 0.032f
private const val RETICLE_DISTANCE = 2.3f
/** Horizontal position in the environment image that faces the viewer: the ocean view. */
private const val ENVIRONMENT_FRONT = 0.8f
const val BROWSER_WIDTH = 1280
const val BROWSER_HEIGHT = 800

val WINDOW_SHAPE = Curved(2.5f, 2.56f, 0.12f, 2.56f * WINDOW_HEIGHT / PANEL_WIDTH)
val DOCK_SHAPE = Curved(2.4f, 2.1f, -0.95f, 2.1f * DOCK_HEIGHT / PANEL_WIDTH)

enum class Screen { NONE, APPS, BROWSER }

/** An app window in the scene. [ready] is called on the GL thread with the surface its display draws into. */
class AppPanel(val ready: (Surface) -> Unit) {
    val placement = Placement()
    @Volatile var title: Bitmap? = null
    // Apps start in portrait: many phone apps do not work in a widescreen window.
    val width get() = if (placement.landscape) APP_LONG_SIDE else APP_SHORT_SIDE
    val height get() = if (placement.landscape) APP_SHORT_SIDE else APP_LONG_SIDE
    @Volatile internal var frames: SurfaceTexture? = null
    internal var texture = 0 // GL thread only, like the title's
    internal val titleSlot = Slot()

    fun rotate(landscape: Boolean) {
        placement.rotate(landscape)
        frames?.setDefaultBufferSize(width, height)
    }
}

internal class Slot(var texture: Int = 0, var source: Bitmap? = null)

class VrRenderer(
    private val environment: () -> Bitmap,
    /** Called on the GL thread with the surface the browser's display draws into. */
    private val browserReady: (Surface) -> Unit,
) : GLSurfaceView.Renderer {
    /** Latest head view matrix. Replaced (never mutated) by the sensor thread. */
    @Volatile var head: FloatArray? = null
    /** The view matrix last drawn, recenter included. Replaced, never mutated. */
    @Volatile var view = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        private set
    @Volatile var window: Bitmap? = null
    @Volatile var dock: Bitmap? = null
    @Volatile var screen = Screen.NONE
    /** Pointer position in the world, or null when hidden. Replaced, never mutated. */
    @Volatile var pointer: FloatArray? = null
    @Volatile var dwell = 0f
    /** App windows, the frontmost last. Replaced, never mutated. */
    @Volatile var panels = listOf<AppPanel>()
    @Volatile private var recenterRequested = true
    fun recenter() { recenterRequested = true }

    private class Program(val id: Int) {
        val matrix = glGetUniformLocation(id, "m")
        val color = glGetUniformLocation(id, "c")
        val textured = glGetUniformLocation(id, "tex")
    }

    private class Mesh(val data: FloatBuffer, val mode: Int, val count: Int)

    private lateinit var flat: Program
    private lateinit var external: Program
    private var browserTexture = 0
    @Volatile private var browserFrames: SurfaceTexture? = null
    private val sky = Slot()
    private val windowSlot = Slot()
    private val dockSlot = Slot()
    private val meshes = HashMap<Curved, Mesh>()
    private var width = 1
    private var height = 1
    private var yawOffset = 0f

    private fun buffer(v: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(v.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); position(0) }

    // Each vertex: x, y, z, u, v
    private val sphere: Mesh by lazy {
        val columns = 64
        val rows = 32
        val data = ArrayList<Float>(columns * rows * 30)
        fun vertex(i: Int, j: Int) {
            val u = i.toFloat() / columns
            val v = j.toFloat() / rows
            val yaw = (u - ENVIRONMENT_FRONT) * 2 * PI.toFloat()
            val pitch = (0.5f - v) * PI.toFloat()
            data.add(10 * cos(pitch) * sin(yaw)); data.add(10 * sin(pitch)); data.add(-10 * cos(pitch) * cos(yaw))
            data.add(u); data.add(v)
        }
        for (i in 0 until columns) for (j in 0 until rows) {
            vertex(i, j); vertex(i, j + 1); vertex(i + 1, j)
            vertex(i + 1, j); vertex(i, j + 1); vertex(i + 1, j + 1)
        }
        Mesh(buffer(data.toFloatArray()), GL_TRIANGLES, columns * rows * 6)
    }

    private fun curved(shape: Curved) = meshes.getOrPut(shape) {
        val segments = 32
        val data = (0..segments).flatMap { i ->
            val u = i.toFloat() / segments
            listOf(0f, 1f).flatMap { v -> shape.point(u, v).toList() + listOf(u, v) }
        }
        Mesh(buffer(data.toFloatArray()), GL_TRIANGLE_STRIP, (segments + 1) * 2)
    }

    private val dot = fan(0.013f)
    private val dotRim = fan(0.019f)
    private fun fan(radius: Float): Mesh {
        val data = listOf(0f, 0f, 0f, 0f, 0f) + (0..24).flatMap { i ->
            val a = i * 2 * PI.toFloat() / 24
            listOf(radius * cos(a), radius * sin(a), 0f, 0f, 0f)
        }
        return Mesh(buffer(data.toFloatArray()), GL_TRIANGLE_FAN, 26)
    }
    // The dwell progress ring, clockwise from the top.
    private val ring = Mesh(buffer((0..48).flatMap { i ->
        val a = i * 2 * PI.toFloat() / 48
        listOf(0.032f, 0.047f).flatMap { r -> listOf(r * sin(a), r * cos(a), 0f, 0f, 0f) }
    }.toFloatArray()), GL_TRIANGLE_STRIP, 98)

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        flat = link("", "sampler2D")
        external = link("#extension GL_OES_EGL_image_external : require\n", "samplerExternalOES")
        for (slot in listOf(sky, windowSlot, dockSlot)) { slot.texture = 0; slot.source = null }
        val image = environment()
        val limit = IntArray(1)
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, limit, 0)
        val fitted = if (image.width <= limit[0]) image
            else Bitmap.createScaledBitmap(image, limit[0], limit[0] * image.height / image.width, true)
        upload(sky, fitted)
        browserTexture = externalTexture()
        val browser = SurfaceTexture(browserTexture).apply { setDefaultBufferSize(BROWSER_WIDTH, BROWSER_HEIGHT) }
        browserFrames = browser
        browserReady(Surface(browser))
        // After a lost context the open windows need new textures too.
        for (panel in panels) { panel.frames?.release(); panel.titleSlot.texture = 0; panel.titleSlot.source = null; attach(panel) }
    }

    private fun externalTexture(): Int {
        val id = IntArray(1)
        glGenTextures(1, id, 0)
        parameters(EXTERNAL, id[0])
        return id[0]
    }

    /** Gives a window its texture. GL thread only. */
    fun attach(panel: AppPanel) {
        panel.texture = externalTexture()
        val frames = SurfaceTexture(panel.texture).apply { setDefaultBufferSize(panel.width, panel.height) }
        panel.frames = frames
        panel.ready(Surface(frames))
    }

    /** Frees a window that is no longer in [panels]. GL thread only. */
    fun detach(panel: AppPanel) {
        panel.frames?.release()
        panel.frames = null
        glDeleteTextures(2, intArrayOf(panel.texture, panel.titleSlot.texture), 0)
    }

    private fun parameters(target: Int, texture: Int) {
        glBindTexture(target, texture)
        glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(target, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(target, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
    }

    private fun upload(slot: Slot, bitmap: Bitmap) {
        if (slot.source === bitmap) return
        if (slot.texture == 0) {
            val id = IntArray(1)
            glGenTextures(1, id, 0)
            slot.texture = id[0]
        }
        parameters(GL_TEXTURE_2D, slot.texture)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
        slot.source = bitmap
    }

    private fun link(header: String, sampler: String): Program {
        val id = glCreateProgram()
        listOf(
            GL_VERTEX_SHADER to "uniform mat4 m; attribute vec3 p; attribute vec2 t; varying vec2 uv;" +
                "void main(){ uv=t; gl_Position=m*vec4(p,1.0); }",
            // Bitmaps have premultiplied alpha, so plain colors must too.
            GL_FRAGMENT_SHADER to header + "precision mediump float; uniform $sampler s; uniform vec4 c; uniform float tex; varying vec2 uv;" +
                "void main(){ gl_FragColor = tex > 0.5 ? texture2D(s,uv)*c : c; }"
        ).forEach { (type, source) ->
            val shader = glCreateShader(type)
            glShaderSource(shader, source)
            glCompileShader(shader)
            val ok = IntArray(1)
            glGetShaderiv(shader, GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { glGetShaderInfoLog(shader) }
            glAttachShader(id, shader)
        }
        glBindAttribLocation(id, 0, "p")
        glBindAttribLocation(id, 1, "t")
        glLinkProgram(id)
        val linked = IntArray(1)
        glGetProgramiv(id, GL_LINK_STATUS, linked, 0)
        check(linked[0] != 0) { glGetProgramInfoLog(id) }
        return Program(id)
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) { width = w; height = h }

    override fun onDrawFrame(gl: GL10?) {
        val sample = head
        val current = sample?.copyOf() ?: FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        if (sample != null && recenterRequested) {
            yawOffset = Pose.yawDegrees(sample)
            recenterRequested = false
        }
        Matrix.rotateM(current, 0, -yawOffset, 0f, 1f, 0f)
        view = current
        val open = panels
        for (panel in open) {
            panel.frames?.updateTexImage()
            panel.title?.let { upload(panel.titleSlot, it) }
        }
        browserFrames?.updateTexImage()
        window?.let { upload(windowSlot, it) }
        dock?.let { upload(dockSlot, it) }
        val shown = screen
        val showWindow = shown == Screen.NONE && window != null

        glViewport(0, 0, width, height)
        glClearColor(0f, 0f, 0f, 1f)
        glClear(GL_COLOR_BUFFER_BIT)
        glEnable(GL_BLEND)
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        val half = width / 2
        val projection = FloatArray(16)
        Matrix.perspectiveM(projection, 0, 80f, half.toFloat() / height, 0.1f, 50f)
        // The environment is infinitely far away: it turns with the head, the same for both eyes.
        val distant = FloatArray(16)
        Matrix.multiplyMM(distant, 0, projection, 0, current, 0)
        for (eye in 0..1) {
            glViewport(eye * half, 0, half, height)
            val offset = FloatArray(16)
            Matrix.setIdentityM(offset, 0)
            offset[12] = if (eye == 0) EYE else -EYE
            val eyeView = FloatArray(16)
            Matrix.multiplyMM(eyeView, 0, offset, 0, current, 0)
            val vp = FloatArray(16)
            Matrix.multiplyMM(vp, 0, projection, 0, eyeView, 0)

            draw(flat, sphere, distant, sky.texture)
            if (shown == Screen.APPS) for (panel in open) {
                val at = panel.placement
                if (panel.frames != null) draw(external, curved(at.shape), placed(vp, at.yaw, at.y), panel.texture, EXTERNAL)
                if (panel.titleSlot.texture != 0)
                    draw(flat, curved(TITLE_SHAPE), placed(vp, at.yaw, at.titleY), panel.titleSlot.texture)
            }
            if (shown == Screen.BROWSER) draw(external, curved(WINDOW_SHAPE), vp, browserTexture, EXTERNAL)
            if (showWindow) draw(flat, curved(WINDOW_SHAPE), vp, windowSlot.texture)
            if (dockSlot.texture != 0) draw(flat, curved(DOCK_SHAPE), vp, dockSlot.texture)

            pointer?.let { // white dot with a dark rim, turned to face the viewer
                val model = FloatArray(16)
                Matrix.setRotateM(model, 0, -Math.toDegrees(atan2(it[0], -it[2]).toDouble()).toFloat(), 0f, 1f, 0f)
                model[12] = it[0] * 0.98f; model[13] = it[1] * 0.98f; model[14] = it[2] * 0.98f
                val mvp = FloatArray(16)
                Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
                dots(mvp)
            }
            // Fixed straight ahead of the head.
            val model = FloatArray(16)
            Matrix.multiplyMM(model, 0, projection, 0, offset, 0)
            Matrix.translateM(model, 0, 0f, 0f, -RETICLE_DISTANCE)
            dots(model)
            val count = (dwell * 48).toInt() * 2
            if (count > 0) draw(flat, ring, model, red = 0.18f, green = 0.53f, blue = 1f, count = count + 2)
        }
    }

    /** [vp] for a shape turned to a yaw in radians and raised to a height. */
    private fun placed(vp: FloatArray, yaw: Float, y: Float): FloatArray {
        val model = FloatArray(16)
        Matrix.setRotateM(model, 0, -Math.toDegrees(yaw.toDouble()).toFloat(), 0f, 1f, 0f)
        model[13] = y
        return FloatArray(16).also { Matrix.multiplyMM(it, 0, vp, 0, model, 0) }
    }

    private fun dots(mvp: FloatArray) {
        draw(flat, dotRim, mvp, red = 0f, green = 0f, blue = 0f, alpha = 0.55f)
        draw(flat, dot, mvp)
    }

    private fun draw(program: Program, mesh: Mesh, mvp: FloatArray, texture: Int = 0, target: Int = GL_TEXTURE_2D,
                     red: Float = 1f, green: Float = 1f, blue: Float = 1f, alpha: Float = 1f, count: Int = mesh.count) {
        glUseProgram(program.id)
        glUniformMatrix4fv(program.matrix, 1, false, mvp, 0)
        glUniform4f(program.color, red * alpha, green * alpha, blue * alpha, alpha)
        glUniform1f(program.textured, if (texture != 0) 1f else 0f)
        glBindTexture(target, texture)
        mesh.data.position(0)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, 20, mesh.data)
        mesh.data.position(3)
        glVertexAttribPointer(1, 2, GL_FLOAT, false, 20, mesh.data)
        glEnableVertexAttribArray(0)
        glEnableVertexAttribArray(1)
        glDrawArrays(mesh.mode, 0, count)
    }
}
