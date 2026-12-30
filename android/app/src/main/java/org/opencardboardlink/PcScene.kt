package org.opencardboardlink

import android.graphics.SurfaceTexture
import android.opengl.GLES20.*
import android.opengl.Matrix
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Draws the picture from the PC for [VrRenderer], which calls [created], [update] and [draw] on the GL thread.
 *
 * A frame was drawn on the PC for where the head was then. It is turned to where the head is now, so the delay of the link
 * does not show when only the head turns. What the frame does not reach stays black.
 */
class PcScene(private val video: PcVideo) {
    /** Whether PC VR is shown and needs a surface. */
    @Volatile var wanted = false

    // The rest is for the GL thread only.
    private var pictures: SurfaceTexture? = null
    private var lost: SurfaceTexture? = null // of a lost context
    private var texture = 0
    private var program = 0
    private var matrixAt = 0
    private var textureMatrixAt = 0
    private var timestamp = 0L
    private var known = false
    private val shown = ShownFrame()
    private val textureMatrix = FloatArray(16)
    private val turned = FloatArray(16)
    private val mvp = FloatArray(16)
    private val corners = FloatArray(20)
    private val vertices = ByteBuffer.allocateDirect(corners.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    /** Whether there is a picture. Otherwise draw something else. */
    val ready get() = known && pictures != null && video.visible && shown.views != null

    /** There is a new GL context. [link] links a vertex and a fragment shader with the names of their attributes. */
    fun created(link: (String, String, Array<out String>) -> Int) {
        program = link(
            "uniform mat4 m; uniform mat4 t; attribute vec3 p; attribute vec2 a; varying vec2 uv;" +
                "void main(){ uv=(t*vec4(a,0.0,1.0)).xy; gl_Position=m*vec4(p,1.0); }",
            // Medium precision is too coarse for the pixels of a frame.
            "#extension GL_OES_EGL_image_external : require\n" +
                "#ifdef GL_FRAGMENT_PRECISION_HIGH\nprecision highp float;\n#else\nprecision mediump float;\n#endif\n" +
                "uniform samplerExternalOES s; varying vec2 uv; void main(){ gl_FragColor=vec4(texture2D(s,uv).rgb,1.0); }",
            arrayOf("p", "a"))
        matrixAt = glGetUniformLocation(program, "m")
        textureMatrixAt = glGetUniformLocation(program, "t")
        texture = 0
        pictures?.let { lost = it }
        pictures = null
        known = false
    }

    /** Takes the newest picture, which will be seen at [seenAt]. Call once per frame, before drawing the eyes. */
    fun update(seenAt: Long) {
        if (wanted != (pictures != null) || lost != null) change()
        val pictures = pictures ?: return
        // Each call takes one picture. Without a new one it changes nothing.
        for (n in 0 until MOST_WAITING) {
            pictures.updateTexImage()
            if (pictures.timestamp == timestamp) break
            timestamp = pictures.timestamp
            known = false
        }
        if (known || timestamp == 0L) return
        known = video.shown(timestamp, seenAt, shown)
        if (known) pictures.getTransformMatrix(textureMatrix)
    }

    private fun change() {
        val old = pictures ?: lost
        pictures = null
        lost = null
        known = false
        timestamp = 0
        if (texture != 0) glDeleteTextures(1, intArrayOf(texture), 0)
        texture = 0
        if (!wanted) return video.setSurface(null, old)
        val id = IntArray(1)
        glGenTextures(1, id, 0)
        texture = id[0]
        glBindTexture(EXTERNAL_TEXTURE, texture)
        glTexParameteri(EXTERNAL_TEXTURE, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
        glTexParameteri(EXTERNAL_TEXTURE, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(EXTERNAL_TEXTURE, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(EXTERNAL_TEXTURE, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        val made = SurfaceTexture(texture)
        pictures = made
        video.setSurface(Surface(made), old)
    }

    /**
     * Draws an [eye], 0 being left, on what was cleared to black.
     *
     * @param projection of the eye
     * @param head the view matrix without the distance between the eyes: the PC has already set them apart
     */
    fun draw(eye: Int, projection: FloatArray, head: FloatArray) {
        val views = shown.views ?: return
        if (!ready) return
        PcMath.turn(head, shown.rotation, turned)
        Matrix.multiplyMM(mvp, 0, projection, 0, turned, 0)
        PcMath.corners(if (eye == 0) views.left else views.right, eye, shown.width, shown.height, corners)
        vertices.position(0)
        vertices.put(corners)
        glDisable(GL_BLEND) // it covers everything, and blending costs time
        glUseProgram(program)
        glUniformMatrix4fv(matrixAt, 1, false, mvp, 0)
        glUniformMatrix4fv(textureMatrixAt, 1, false, textureMatrix, 0)
        glBindTexture(EXTERNAL_TEXTURE, texture)
        vertices.position(0)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, 20, vertices)
        vertices.position(3)
        glVertexAttribPointer(1, 2, GL_FLOAT, false, 20, vertices)
        glEnableVertexAttribArray(0)
        glEnableVertexAttribArray(1)
        glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
        glEnable(GL_BLEND)
    }

    private companion object {
        const val EXTERNAL_TEXTURE = 0x8D65 // GL_TEXTURE_EXTERNAL_OES
        const val MOST_WAITING = PcFrames.MOST_QUEUED + 2
    }
}
