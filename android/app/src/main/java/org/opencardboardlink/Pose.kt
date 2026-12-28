package org.opencardboardlink

import kotlin.math.*

/** Pure pose math. GL world: +x right, +y up, -z forward. Matrices are 4x4 column-major. */
object Pose {
    /** r: row-major 3x3 screen-to-Android-world rotation (Android world is z-up). */
    fun viewFromSensor(r: FloatArray): FloatArray {
        val m = FloatArray(16)
        for (i in 0..2) {
            m[i] = r[i]
            m[4 + i] = r[6 + i]
            m[8 + i] = -r[3 + i]
        }
        m[15] = 1f
        return m
    }

    /** World-space direction the viewer faces. */
    fun forward(view: FloatArray) = floatArrayOf(-view[2], -view[6], -view[10])

    fun yawDegrees(view: FloatArray): Float {
        val f = forward(view)
        return Math.toDegrees(atan2(f[0], -f[2]).toDouble()).toFloat()
    }

    /** True if a gaze ray from the origin hits an upright panel facing the origin at yawDeg. */
    fun hits(f: FloatArray, yawDeg: Float, radius: Float, width: Float, height: Float): Boolean {
        val a = Math.toRadians(yawDeg.toDouble())
        val s = sin(a).toFloat()
        val c = cos(a).toFloat()
        val along = f[0] * s - f[2] * c
        if (along <= 0f) return false
        val t = radius / along
        return abs((f[0] * c + f[2] * s) * t) <= width / 2 && abs(f[1] * t) <= height / 2
    }
}
