package org.opencardboardlink

import android.opengl.GLES20.*
import android.opengl.Matrix

/** Draws the Joy-Cons for [VrRenderer], which calls it on the GL thread. Needs a cleared depth buffer to look right. */
class HandScene {
    private var program = 0
    private var matrixAt = 0
    private var turnAt = 0
    private var lightAt = 0
    private val buffers = IntArray(2) // the left one first; 0 until they are needed
    private val counts = IntArray(2)
    private val mvp = FloatArray(16)

    /** There is a new GL context. [link] links a vertex and a fragment shader with the names of their attributes. */
    fun created(link: (String, String, Array<out String>) -> Int) {
        program = link(
            // Light from above and a little from behind the viewer.
            "uniform mat4 m; uniform mat4 r; uniform float l; attribute vec3 p; attribute vec3 n; attribute vec4 a; varying vec3 c;" +
                "void main(){ vec3 w=(r*vec4(n,0.0)).xyz; float d=dot(w,vec3(0.2,0.8,0.566));" +
                "c=a.rgb*(l*(0.62+0.38*d)); gl_Position=m*vec4(p,1.0); }",
            "precision mediump float; varying vec3 c; void main(){ gl_FragColor=vec4(c,1.0); }", arrayOf("p", "n", "a"))
        matrixAt = glGetUniformLocation(program, "m")
        turnAt = glGetUniformLocation(program, "r")
        lightAt = glGetUniformLocation(program, "l")
        buffers.fill(0)
    }

    private fun load(side: Int) {
        val data = JoyConModel.build(left = side == 0)
        glGenBuffers(1, buffers, side)
        counts[side] = data.remaining() / JoyConModel.STRIDE
        glBindBuffer(GL_ARRAY_BUFFER, buffers[side])
        glBufferData(GL_ARRAY_BUFFER, data.remaining(), data, GL_STATIC_DRAW)
    }

    /** [vp] is from the world to one eye's image, and [light] the brightness of the surroundings, 0 to 1. */
    fun draw(vp: FloatArray, hands: List<HandView>, light: Float) {
        if (hands.none { it.shown }) return
        glUseProgram(program)
        glUniform1f(lightAt, light)
        glEnable(GL_DEPTH_TEST)
        glEnable(GL_CULL_FACE)
        for (hand in hands) if (hand.shown) {
            val side = if (hand.left) 0 else 1
            if (buffers[side] == 0) load(side)
            glBindBuffer(GL_ARRAY_BUFFER, buffers[side])
            Matrix.multiplyMM(mvp, 0, vp, 0, hand.matrix, 0)
            glUniformMatrix4fv(matrixAt, 1, false, mvp, 0)
            glUniformMatrix4fv(turnAt, 1, false, hand.matrix, 0)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, JoyConModel.STRIDE, 0)
            glVertexAttribPointer(1, 3, GL_FLOAT, false, JoyConModel.STRIDE, 12)
            glVertexAttribPointer(2, 4, GL_UNSIGNED_BYTE, true, JoyConModel.STRIDE, 24)
            for (i in 0..2) glEnableVertexAttribArray(i)
            glDrawArrays(GL_TRIANGLES, 0, counts[side])
        }
        // Everything else is drawn from back to front, from the app's own memory.
        glDisableVertexAttribArray(2)
        glBindBuffer(GL_ARRAY_BUFFER, 0)
        glDisable(GL_CULL_FACE)
        glDisable(GL_DEPTH_TEST)
    }
}
