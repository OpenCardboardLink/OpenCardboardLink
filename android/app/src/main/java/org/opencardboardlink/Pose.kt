package org.opencardboardlink

import kotlin.math.*

/** Pure pose math. GL world: +x right, +y up, -z forward. Matrices are 4x4 column-major. */
object Pose {
    /** r: row-major 3x3 screen-to-Android-world rotation (Android world is z-up). The result is written into [m]. */
    fun viewFromSensor(r: FloatArray, m: FloatArray = FloatArray(16)): FloatArray {
        for (i in 0..2) {
            m[i] = r[i]
            m[4 + i] = r[6 + i]
            m[8 + i] = -r[3 + i]
            m[3 + 4 * i] = 0f
            m[12 + i] = 0f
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
}
