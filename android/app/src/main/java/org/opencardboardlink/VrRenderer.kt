package org.opencardboardlink

import android.graphics.*
import android.opengl.GLES20.*
import android.opengl.GLSurfaceView
import android.opengl.GLUtils
import android.opengl.Matrix
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

private const val RADIUS = 2.5f
private const val W = 0.9f
private const val H = 0.45f
private const val DWELL_MS = 1500L

class VrRenderer(private val tracked: Boolean, private val exit: () -> Unit) : GLSurfaceView.Renderer {
    /** Latest head view matrix. Replaced (never mutated) by the sensor thread. */
    @Volatile var head: FloatArray? = null
    @Volatile private var recenterRequested = true
    fun recenter() { recenterRequested = true }

    private class Panel(val label: String, val yaw: Float, val y: Float = 0f) { var texture = 0 }
    private val options = listOf(Panel("Apps", -36f), Panel("PC VR", -12f), Panel("Settings", 12f), Panel("Exit", 36f))
    private val status = Panel(if (tracked) "OpenCardboardLink" else "No motion sensor", 0f, 0.6f)

    private var program = 0
    private var width = 1
    private var height = 1
    private var yawOffset = 0f
    private var gazed: Panel? = null
    private var gazeStart = 0L
    private var fired = false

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
    private val dot = buffer(floatArrayOf(0f, 0f, -1f, 0f, 0f))

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        program = glCreateProgram()
        listOf(
            GL_VERTEX_SHADER to "uniform mat4 m; attribute vec3 p; attribute vec2 t; varying vec2 uv;" +
                "void main(){ uv=t; gl_Position=m*vec4(p,1.0); gl_PointSize=8.0; }",
            GL_FRAGMENT_SHADER to "precision mediump float; uniform sampler2D s; uniform vec4 c; uniform float tex; varying vec2 uv;" +
                "void main(){ gl_FragColor = tex > 0.5 ? texture2D(s,uv)*c : c; }"
        ).forEach { (type, source) ->
            val shader = glCreateShader(type)
            glShaderSource(shader, source)
            glCompileShader(shader)
            val ok = IntArray(1)
            glGetShaderiv(shader, GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { glGetShaderInfoLog(shader) }
            glAttachShader(program, shader)
        }
        glBindAttribLocation(program, 0, "p")
        glBindAttribLocation(program, 1, "t")
        glLinkProgram(program)
        val linked = IntArray(1)
        glGetProgramiv(program, GL_LINK_STATUS, linked, 0)
        check(linked[0] != 0) { glGetProgramInfoLog(program) }
        (options + status).forEach { it.texture = label(it.label) }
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
        val progress = if (sample != null) updateGaze(Pose.forward(view)) else 0f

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

            draw(grid, GL_LINES, 84, vp)
            (options + status).forEach { p ->
                val tint = if (p === gazed) 1.8f else 1f
                drawPanel(vp, p, 0f, W, H, p.texture, tint)
                if (p === gazed && progress > 0f) drawPanel(vp, p, -0.28f, W * progress, 0.04f, 0, 1f)
            }
            draw(dot, GL_POINTS, 1, projection) // head-locked reticle
        }
    }

    private fun drawPanel(vp: FloatArray, p: Panel, dy: Float, w: Float, h: Float, texture: Int, tint: Float) {
        val model = FloatArray(16)
        Matrix.setRotateM(model, 0, -p.yaw, 0f, 1f, 0f)
        Matrix.translateM(model, 0, 0f, p.y + dy, -RADIUS)
        Matrix.scaleM(model, 0, w, h, 1f)
        val mvp = FloatArray(16)
        Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
        draw(quad, GL_TRIANGLE_STRIP, 4, mvp, texture, tint)
    }

    private fun draw(v: FloatBuffer, mode: Int, count: Int, mvp: FloatArray, texture: Int = 0, tint: Float = 1f) {
        glUniformMatrix4fv(glGetUniformLocation(program, "m"), 1, false, mvp, 0)
        glUniform4f(glGetUniformLocation(program, "c"), tint, tint, tint, 1f)
        glUniform1f(glGetUniformLocation(program, "tex"), if (texture != 0) 1f else 0f)
        glBindTexture(GL_TEXTURE_2D, texture)
        v.position(0)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, 20, v)
        v.position(3)
        glVertexAttribPointer(1, 2, GL_FLOAT, false, 20, v)
        glEnableVertexAttribArray(0)
        glEnableVertexAttribArray(1)
        glDrawArrays(mode, 0, count)
    }

    /** Returns dwell progress 0..1. An option fires once until the gaze leaves it. */
    private fun updateGaze(forward: FloatArray): Float {
        val now = SystemClock.elapsedRealtime()
        val target = options.firstOrNull { Pose.hits(forward, it.yaw, RADIUS, W, H) }
        if (target !== gazed) { gazed = target; gazeStart = now; fired = false }
        if (target == null || fired) return 0f
        val progress = (now - gazeStart) / DWELL_MS.toFloat()
        if (progress < 1f) return progress
        fired = true
        if (target.label == "Exit") exit() else {
            glDeleteTextures(1, intArrayOf(status.texture), 0)
            status.texture = label("${target.label}: not built yet")
        }
        return 0f
    }
}
