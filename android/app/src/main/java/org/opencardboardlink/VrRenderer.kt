package org.opencardboardlink

import android.graphics.*
import android.view.Surface
import android.opengl.GLES20.*
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

private const val RADIUS = 2.5f
private const val APP_SHORT_SIDE = 720
private const val APP_LONG_SIDE = 1280
private const val EXTERNAL = 0x8D65 // GL_TEXTURE_EXTERNAL_OES

class Menu(val labels: List<String>, val selected: Int, val status: String)

class VrRenderer(private val surfaceReady: (Surface) -> Unit) : GLSurfaceView.Renderer {
    /** Latest head view matrix. Replaced (never mutated) by the sensor thread. */
    @Volatile var head: FloatArray? = null
    @Volatile var menu = Menu(emptyList(), 0, "")
    @Volatile var showApp = false
    /** Pointer on the app plane as fractions from its top left, or null when hidden. Replaced, never mutated. */
    @Volatile var pointer: FloatArray? = null
    // Apps start in portrait: many phone apps do not work in a widescreen window.
    @Volatile var landscape = false
        private set
    val appWidth get() = if (landscape) APP_LONG_SIDE else APP_SHORT_SIDE
    val appHeight get() = if (landscape) APP_SHORT_SIDE else APP_LONG_SIDE
    fun rotate(toLandscape: Boolean) {
        landscape = toLandscape
        frames?.setDefaultBufferSize(appWidth, appHeight)
    }
    @Volatile private var recenterRequested = true
    fun recenter() { recenterRequested = true }

    private var program = 0
    private var appProgram = 0
    private var appTexture = 0
    @Volatile private var frames: SurfaceTexture? = null
    private val labels = HashMap<String, Int>()
    private var width = 1
    private var height = 1
    private var yawOffset = 0f

    private fun buffer(v: FloatArray): FloatBuffer = ByteBuffer.allocateDirect(v.size * 4)
        .order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); position(0) }

    // Each vertex: x, y, z, u, v
    private val grid = buffer((-10..10).flatMap { i ->
        val p = i.toFloat()
        listOf(p, -1.6f, -10f, p, -1.6f, 10f, -10f, -1.6f, p, 10f, -1.6f, p)
            .chunked(3).flatMap { it + listOf(0f, 0f) }
    }.toFloatArray())
    private val quad = buffer(floatArrayOf(
        -.5f, -.5f, 0f, 0f, 1f,  .5f, -.5f, 0f, 1f, 1f,
        -.5f, .5f, 0f, 0f, 0f,   .5f, .5f, 0f, 1f, 0f))

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        labels.clear()
        program = link("", "sampler2D")
        appProgram = link("#extension GL_OES_EGL_image_external : require\n", "samplerExternalOES")
        val id = IntArray(1)
        glGenTextures(1, id, 0)
        appTexture = id[0]
        glBindTexture(EXTERNAL, appTexture)
        glTexParameteri(EXTERNAL, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(EXTERNAL, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        frames = SurfaceTexture(appTexture).apply { setDefaultBufferSize(appWidth, appHeight) }
        surfaceReady(Surface(frames))
    }

    private fun link(header: String, sampler: String): Int {
        val id = glCreateProgram()
        listOf(
            GL_VERTEX_SHADER to "uniform mat4 m; attribute vec3 p; attribute vec2 t; varying vec2 uv;" +
                "void main(){ uv=t; gl_Position=m*vec4(p,1.0); }",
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
        return id
    }

    private fun label(text: String): Int {
        val bitmap = Bitmap.createBitmap(512, 256, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.rgb(35, 35, 40))
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textAlign = Paint.Align.CENTER; textSize = 72f }
        if (paint.measureText(text) > 470f) paint.textSize *= 470f / paint.measureText(text)
        canvas.drawText(text, 256f, 154f, paint)
        val id = IntArray(1)
        glGenTextures(1, id, 0)
        glBindTexture(GL_TEXTURE_2D, id[0])
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, bitmap, 0)
        bitmap.recycle()
        return id[0]
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) { width = w; height = h }

    override fun onDrawFrame(gl: GL10?) {
        val sample = head
        val view = sample?.copyOf() ?: FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        if (sample != null && recenterRequested) {
            yawOffset = Pose.yawDegrees(sample)
            recenterRequested = false
        }
        Matrix.rotateM(view, 0, -yawOffset, 0f, 1f, 0f)
        frames?.updateTexImage()
        val current = menu
        glViewport(0, 0, width, height)
        glClearColor(0f, 0f, 0f, 1f)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
        glEnable(GL_DEPTH_TEST)
        glUseProgram(program)
        val half = width / 2
        val projection = FloatArray(16)
        Matrix.perspectiveM(projection, 0, 80f, half.toFloat() / height, 0.1f, 50f)
        for (eye in 0..1) {
            glViewport(eye * half, 0, half, height)
            val offset = FloatArray(16)
            Matrix.setIdentityM(offset, 0)
            offset[12] = if (eye == 0) 0.032f else -0.032f
            val eyeView = FloatArray(16)
            Matrix.multiplyMM(eyeView, 0, offset, 0, view, 0)
            val vp = FloatArray(16)
            Matrix.multiplyMM(vp, 0, projection, 0, eyeView, 0)

            glUseProgram(program)
            draw(program, grid, GL_LINES, 84, vp)
            if (showApp) {
                val panelWidth = if (landscape) 2.4f else 1.24f
                val panelHeight = panelWidth * appHeight / appWidth
                panel(appProgram, vp, 0f, 0f, panelWidth, panelHeight, appTexture, EXTERNAL, 1f)
                pointer?.let { // white square with a black rim, visible on any background
                    val x = (it[0] - 0.5f) * panelWidth
                    val y = (0.5f - it[1]) * panelHeight
                    panel(program, vp, 0f, y, 0.04f, 0.04f, 0, GL_TEXTURE_2D, 0f, x, 0.01f)
                    panel(program, vp, 0f, y, 0.025f, 0.025f, 0, GL_TEXTURE_2D, 1f, x, 0.02f)
                }
            } else {
                current.labels.forEachIndexed { i, text ->
                    val on = i == current.selected
                    val size = if (on) 1.12f else 1f
                    panel(program, vp, (i % 3 - 1) * 26f, 0.28f - (i / 3) * 0.56f, 0.95f * size, 0.47f * size,
                        texture(text), GL_TEXTURE_2D, if (on) 2f else 1f)
                }
                panel(program, vp, 0f, 0.9f, 1f, 0.5f, texture(current.status), GL_TEXTURE_2D, 1f)
            }
        }
    }

    private fun texture(text: String) = labels[text] ?: label(text).also { labels[text] = it }

    private fun panel(id: Int, vp: FloatArray, yaw: Float, y: Float, w: Float, h: Float, texture: Int, target: Int, tint: Float,
                      x: Float = 0f, lift: Float = 0f) {
        val model = FloatArray(16)
        Matrix.setRotateM(model, 0, -yaw, 0f, 1f, 0f)
        Matrix.translateM(model, 0, x, y, lift - RADIUS)
        Matrix.scaleM(model, 0, w, h, 1f)
        val mvp = FloatArray(16)
        Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
        glUseProgram(id)
        draw(id, quad, GL_TRIANGLE_STRIP, 4, mvp, texture, target, tint)
    }

    private fun draw(id: Int, v: FloatBuffer, mode: Int, count: Int, mvp: FloatArray,
                     texture: Int = 0, target: Int = GL_TEXTURE_2D, tint: Float = 1f) {
        glUniformMatrix4fv(glGetUniformLocation(id, "m"), 1, false, mvp, 0)
        glUniform4f(glGetUniformLocation(id, "c"), tint, tint, tint, 1f)
        glUniform1f(glGetUniformLocation(id, "tex"), if (texture != 0) 1f else 0f)
        glBindTexture(target, texture)
        v.position(0)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, 20, v)
        v.position(3)
        glVertexAttribPointer(1, 2, GL_FLOAT, false, 20, v)
        glEnableVertexAttribArray(0)
        glEnableVertexAttribArray(1)
        glDrawArrays(mode, 0, count)
    }
}
