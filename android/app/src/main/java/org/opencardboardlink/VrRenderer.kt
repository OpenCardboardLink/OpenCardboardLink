package org.opencardboardlink

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.opengl.GLES20.*
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.SystemClock
import android.util.DisplayMetrics
import android.util.Log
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
private const val EYE = 0.032f // half the distance between the eyes, unless a viewer is chosen
private const val RETICLE_DISTANCE = 2.3f
const val BROWSER_WIDTH = 1280
const val BROWSER_HEIGHT = 800

val WINDOW_SHAPE = Curved(2.5f, 2.56f, 0.12f, 2.56f * WINDOW_HEIGHT / PANEL_WIDTH, WIDE_BEND)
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
    private val tracker: Tracker,
    /** Called on the GL thread with the surface the browser's display draws into. */
    private val browserReady: (Surface) -> Unit,
) : GLSurfaceView.Renderer {
    /** Nanoseconds from drawing a frame until it is seen, which the head's rotation is predicted for. */
    @Volatile var lead = Tracker.displayLead(60f)
    /** The view matrix last drawn, recenter included. Replaced, never mutated. */
    @Volatile var view = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        private set
    /** The image all around, or null until it has loaded. */
    @Volatile var backdrop: Backdrop? = null
    @Volatile var window: Bitmap? = null
    @Volatile var dock: Bitmap? = null
    /** Shown instead of the dock, or null. */
    @Volatile var keyboard: Bitmap? = null
    /** A popup or notification in front of everything, or null. */
    @Volatile var popup: Bitmap? = null
    @Volatile var popupYaw = 0f
    @Volatile var popupY = 0f
    @Volatile var screen = Screen.NONE
    /** Where the bottom bar or keyboard is, and the menu or browser: yaw in radians, right is positive. */
    @Volatile var barYaw = 0f
    @Volatile var menuYaw = 0f
    /** Pointer position in the world, or null when hidden. Replaced, never mutated. */
    @Volatile var pointer: FloatArray? = null
    @Volatile var dwell = 0f
    /** Lens correction, 0 (off) to 1. */
    @Volatile var lens = 0f
    /** The chosen viewer, or null for a lens over the middle of each half of the screen. */
    @Volatile var viewer: Viewer? = null
    /** The phone's screen. Replaced, never mutated. */
    @Volatile var metrics: DisplayMetrics? = null
    /** A hot phone gets fewer pixels, but only with lens correction: without it the eyes are drawn right on the screen. */
    @Volatile var heat = Heat.NORMAL
    /** Nanoseconds between the display's frames. */
    @Volatile var framePeriod = 1_000_000_000L / 60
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

    private val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private lateinit var flat: Program
    private lateinit var external: Program
    private var browserTexture = 0
    @Volatile private var browserFrames: SurfaceTexture? = null
    private val sky = Slot()
    private var shownBackdrop: Backdrop? = null
    private val windowSlot = Slot()
    private val dockSlot = Slot()
    private val keyboardSlot = Slot()
    private val popupSlot = Slot()
    private val meshes = HashMap<Curved, Mesh>()
    // The image each eye is drawn into before lens correction. One is enough: the eyes are drawn in turn.
    private var eyeTexture = 0
    private var eyeBuffer = 0
    private var eyeWidth = 0
    private var eyeHeight = 0
    private var eyeFailed = false
    private val pace = FramePace()
    private var lensMesh: Mesh? = null
    private var lensMeshFor = 0f to 0f // strength and aspect
    private var optics: ViewerOptics? = null // for all of the following
    private var opticsViewer: Viewer? = null
    private var opticsMetrics: DisplayMetrics? = null
    private var opticsStrength = 0f
    private var opticsWidth = 0
    private var opticsHeight = 0
    private val viewerMeshes = arrayOfNulls<Mesh>(2) // by eye, made when needed
    // Written on the GL thread.
    @Volatile private var width = 1
    @Volatile private var height = 1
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
            val yaw = u * 2 * PI.toFloat()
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
        for (slot in listOf(sky, windowSlot, dockSlot, keyboardSlot, popupSlot)) { slot.texture = 0; slot.source = null }
        shownBackdrop = null
        eyeTexture = 0; eyeBuffer = 0; eyeWidth = 0; eyeHeight = 0; eyeFailed = false
        pace.pause()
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

    private fun showBackdrop(next: Backdrop) {
        if (next === shownBackdrop) return
        val image = next.image
        val limit = IntArray(1)
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, limit, 0)
        val fitted = if (image.width <= limit[0]) image // always wider than high
            else Bitmap.createScaledBitmap(image, limit[0], limit[0] * image.height / image.width, true)
        upload(sky, fitted)
        shownBackdrop = next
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

    /** Makes the eye image match the screen, heat and drawing speed. Returns false if this GPU cannot draw into one. */
    private fun prepareEyeImage(): Boolean {
        val limit = IntArray(2)
        glGetIntegerv(GL_MAX_TEXTURE_SIZE, limit, 0)
        glGetIntegerv(GL_MAX_RENDERBUFFER_SIZE, limit, 1)
        val scale = eyeImageScale(heat, pace.slow)
        val w = (width / 2 * scale).toInt().coerceIn(1, limit.min())
        val h = (height * scale).toInt().coerceIn(1, limit.min())
        if (w == eyeWidth && h == eyeHeight) return !eyeFailed
        if (eyeTexture == 0) {
            val id = IntArray(1)
            glGenTextures(1, id, 0)
            eyeTexture = id[0]
            glGenFramebuffers(1, id, 0)
            eyeBuffer = id[0]
        }
        parameters(GL_TEXTURE_2D, eyeTexture)
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, null)
        glBindFramebuffer(GL_FRAMEBUFFER, eyeBuffer)
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, eyeTexture, 0)
        eyeFailed = glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE
        if (eyeFailed) Log.w("VrRenderer", "No lens correction: the eye image is not supported")
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        eyeWidth = w
        eyeHeight = h
        return !eyeFailed
    }

    private fun lensMesh(strength: Float, aspect: Float): Mesh {
        val key = strength to aspect
        return lensMesh?.takeIf { lensMeshFor == key }
            ?: Mesh(buffer(Lens.mesh(strength, aspect)), GL_TRIANGLES, Lens.VERTICES).also { lensMesh = it; lensMeshFor = key }
    }

    /** Null without a viewer, or if it does not fit this screen. */
    private fun opticsOf(viewer: Viewer?, metrics: DisplayMetrics?, strength: Float): ViewerOptics? {
        if (viewer == null || metrics == null) return null
        val screen = ScreenSize.of(width, height, metrics.xdpi, metrics.ydpi, metrics.densityDpi) ?: return null
        return ViewerOptics.of(viewer, screen, strength)
    }

    /** Whether a viewer can be used on this screen. Otherwise the scene is drawn as without one. Any thread. */
    fun fits(viewer: Viewer) = opticsOf(viewer, metrics, lens) != null

    private fun currentOptics(strength: Float): ViewerOptics? {
        val chosen = viewer
        val screen = metrics
        if (chosen !== opticsViewer || screen !== opticsMetrics || strength != opticsStrength ||
            width != opticsWidth || height != opticsHeight) {
            optics = opticsOf(chosen, screen, strength)
            opticsViewer = chosen; opticsMetrics = screen; opticsStrength = strength
            opticsWidth = width; opticsHeight = height
            viewerMeshes.fill(null)
        }
        return optics
    }

    private fun viewerMesh(optics: ViewerOptics, eye: Int) = viewerMeshes[eye]
        ?: Mesh(buffer(optics.mesh(eye)), GL_TRIANGLES, Lens.VERTICES).also { viewerMeshes[eye] = it }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) { width = w; height = h }

    override fun onDrawFrame(gl: GL10?) {
        val open = panels
        for (panel in open) {
            // It was attached while there was no surface to draw on, so it got no texture.
            if (panel.frames != null && panel.texture == 0) { panel.frames?.release(); attach(panel) }
            panel.frames?.updateTexImage()
            panel.title?.let { upload(panel.titleSlot, it) }
        }
        browserFrames?.updateTexImage()
        backdrop?.let { showBackdrop(it) }
        window?.let { upload(windowSlot, it) }
        dock?.let { upload(dockSlot, it) }
        val keys = keyboard
        keys?.let { upload(keyboardSlot, it) }
        val card = popup
        card?.let { upload(popupSlot, it) }
        val shown = screen
        val showWindow = shown == Screen.NONE && window != null

        glViewport(0, 0, width, height)
        glClearColor(0f, 0f, 0f, 1f)
        glClear(GL_COLOR_BUFFER_BIT)
        glEnable(GL_BLEND)
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        val half = width / 2
        val aspect = half.toFloat() / height
        val strength = lens.let { if (it > 0f && prepareEyeImage()) it else 0f }
        // Slow frames change nothing if there is no eye image, or if heat has made it as small as it gets.
        if (strength > 0f && heat < Heat.HOT) pace.frame(System.nanoTime(), framePeriod) else pace.pause()
        val optics = currentOptics(strength)

        // As late as possible: the uploads above take time, and clearing may wait for the screen.
        val current = FloatArray(16)
        if (!tracker.view(SystemClock.elapsedRealtimeNanos() + lead, current)) Matrix.setIdentityM(current, 0)
        else if (recenterRequested) {
            yawOffset = Pose.yawDegrees(current)
            recenterRequested = false
        }
        Matrix.rotateM(current, 0, -yawOffset, 0f, 1f, 0f)
        view = current

        for (eye in 0..1) {
            val projection = FloatArray(16)
            if (optics != null) { // a lens is usually not over the middle, so the view reaches further to one side
                val v = optics.view(eye)
                Matrix.frustumM(projection, 0, -v.left * 0.1f, v.right * 0.1f, -v.bottom * 0.1f, v.top * 0.1f, 0.1f, 50f)
            } else {
                val (x, y) = Lens.halfView(strength, aspect)
                Matrix.frustumM(projection, 0, -x * 0.1f, x * 0.1f, -y * 0.1f, y * 0.1f, 0.1f, 50f)
            }
            // The environment is infinitely far away: it turns with the head, without the distance between the eyes.
            val distant = FloatArray(16)
            Matrix.multiplyMM(distant, 0, projection, 0, current, 0)
            shownBackdrop?.let { Matrix.rotateM(distant, 0, it.front * 360f, 0f, 1f, 0f) }
            if (strength > 0f) {
                glBindFramebuffer(GL_FRAMEBUFFER, eyeBuffer)
                glViewport(0, 0, eyeWidth, eyeHeight)
                glClear(GL_COLOR_BUFFER_BIT)
                // A black border, which clamping repeats wherever the correction reaches past the image.
                glViewport(1, 1, eyeWidth - 2, eyeHeight - 2)
            } else glViewport(eye * half, 0, half, height)
            val offset = FloatArray(16)
            Matrix.setIdentityM(offset, 0)
            val apart = optics?.eyeOffset ?: EYE
            offset[12] = if (eye == 0) apart else -apart
            val eyeView = FloatArray(16)
            Matrix.multiplyMM(eyeView, 0, offset, 0, current, 0)
            val vp = FloatArray(16)
            Matrix.multiplyMM(vp, 0, projection, 0, eyeView, 0)

            if (shownBackdrop != null) draw(flat, sphere, distant, sky.texture)
            if (shown == Screen.APPS) for (panel in open) {
                val at = panel.placement
                if (panel.frames != null) draw(external, curved(at.shape), placed(vp, at.yaw, at.y), panel.texture, EXTERNAL)
                if (panel.titleSlot.texture != 0)
                    draw(flat, curved(at.titleShape), placed(vp, at.yaw, at.titleY), panel.titleSlot.texture)
            }
            val menu = placed(vp, menuYaw, 0f)
            val bar = placed(vp, barYaw, 0f)
            if (shown == Screen.BROWSER) draw(external, curved(WINDOW_SHAPE), menu, browserTexture, EXTERNAL)
            if (showWindow) draw(flat, curved(WINDOW_SHAPE), menu, windowSlot.texture)
            if (keys != null) draw(flat, curved(KEYBOARD_SHAPE), bar, keyboardSlot.texture)
            else if (dockSlot.texture != 0) draw(flat, curved(DOCK_SHAPE), bar, dockSlot.texture)

            if (card != null) draw(flat, curved(POPUP_SHAPE), placed(vp, popupYaw, popupY), popupSlot.texture)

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

            if (strength > 0f) {
                glBindFramebuffer(GL_FRAMEBUFFER, 0)
                glViewport(eye * half, 0, half, height)
                val mesh = if (optics != null) viewerMesh(optics, eye) else lensMesh(strength, aspect)
                draw(flat, mesh, identity, eyeTexture)
            }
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
