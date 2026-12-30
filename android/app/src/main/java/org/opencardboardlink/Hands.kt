package org.opencardboardlink

import kotlin.math.*

/** A Joy-Con in the scene, as [Beam] knows it. Angles in radians: right, up and tilted to the right are positive. */
class HandRay(
    val name: String, val left: Boolean, val yaw: Float, val pitch: Float, val roll: Float,
    /** Whether the pointer follows it. */
    val active: Boolean,
    /** Whether its ray is shown. */
    val lit: Boolean,
)

/** A controller as it is drawn. Not changed after it was made. */
class HandView(
    val left: Boolean, val active: Boolean,
    /** Whether there is a model of this controller. */
    val shown: Boolean,
    /** From the model to the world, column by column. */
    val matrix: FloatArray,
    /** Where its ray begins, and where it ends, or null without a ray. */
    val tip: FloatArray, val end: FloatArray?,
)

/**
 * Where the hands are. A Joy-Con senses only its rotation, so this assumes an arm: the shoulder and a mostly resting elbow
 * hang on a body that slowly turns after the head, and the forearm and hand follow the way the controller points. This
 * is a likely place and no measurement: moving a hand without turning it changes nothing. The PC client does the same,
 * with its hands further away.
 *
 * Meters, with the eyes at 0, x to the right, y up and z backwards. The elbow is higher than that of most people, so that the hands are in view with a phone's narrow lenses.
 */
class Arms {
    /** The yaw of the body in the scene. */
    var body = 0f
        private set
    private var known = false
    private val distances = floatArrayOf(WORKSPACE_RADIUS, WORKSPACE_RADIUS) // to what each hand points at

    /** Call once per frame with the direction of the view. */
    fun turn(look: FloatArray, seconds: Float) {
        if (abs(look[1]) > 0.95f) return // looking straight up or down has no yaw
        val yaw = atan2(look[0], -look[2])
        body = if (known) wrap(body + wrap(yaw - body) * (1 - exp(-seconds / FOLLOW))) else yaw
        known = true
    }

    /** The view was made the front. */
    fun recenter() { body = 0f; known = true }

    /** Where the hand is that points in a [direction] of length 1. */
    fun place(left: Boolean, direction: FloatArray): FloatArray {
        val mirror = if (left) -1f else 1f
        val x = direction[0] * cos(body) + direction[2] * sin(body)
        val y = direction[1]
        val z = -direction[0] * sin(body) + direction[2] * cos(body)
        // The forearm turns less than the hand, as the wrist does the rest.
        val fx = x * FOREARM_SHARE
        val fy = y * FOREARM_SHARE
        val fz = z * FOREARM_SHARE - (1 - FOREARM_SHARE)
        val scale = FOREARM / sqrt(fx * fx + fy * fy + fz * fz)
        var hx = ELBOW[0] * mirror + fx * scale + x * PALM - SHOULDER[0] * mirror
        var hy = ELBOW[1] + fy * scale + y * PALM - SHOULDER[1]
        var hz = ELBOW[2] + fz * scale + z * PALM - SHOULDER[2]
        val far = sqrt(hx * hx + hy * hy + hz * hz)
        if (far > REACH) { hx *= REACH / far; hy *= REACH / far; hz *= REACH / far }
        hx += SHOULDER[0] * mirror; hy += SHOULDER[1]; hz += SHOULDER[2]
        return floatArrayOf(hx * cos(body) - hz * sin(body), hy, hx * sin(body) + hz * cos(body))
    }

    /**
     * How to draw a controller that points at [end], seen from the eyes. The controller is turned a little so that it
     * points there from the hand too. Its distance is smoothed, or the model would twitch at the edges of things.
     */
    fun view(ray: HandRay, end: FloatArray, seconds: Float): HandView {
        val to = pointing(ray.yaw, ray.pitch)
        val hand = place(ray.left, to)
        val side = if (ray.left) 0 else 1
        val far = sqrt(end[0] * end[0] + end[1] * end[1] + end[2] * end[2])
        distances[side] += (far - distances[side]) * (1 - exp(-seconds / SETTLE))
        val aim = FloatArray(3) { to[it] * distances[side] - hand[it] }
        val length = sqrt(aim[0] * aim[0] + aim[1] * aim[1] + aim[2] * aim[2])
        for (i in 0..2) aim[i] /= length

        // The controller's own axes to the right and up, with its roll.
        val levelRight = floatArrayOf(cos(ray.yaw), 0f, sin(ray.yaw))
        val levelUp = cross(levelRight, to)
        val right = FloatArray(3) { levelRight[it] * cos(ray.roll) - levelUp[it] * sin(ray.roll) }
        val up = FloatArray(3) { levelUp[it] * cos(ray.roll) + levelRight[it] * sin(ray.roll) }
        // The shortest turn from one direction to the other, which stays calm when it points straight up or down.
        val axis = cross(to, aim)
        val share = 1 / (1 + to[0] * aim[0] + to[1] * aim[1] + to[2] * aim[2]).coerceAtLeast(0.1f)
        for (v in arrayOf(right, up)) {
            val once = cross(axis, v)
            val twice = cross(axis, once)
            for (i in 0..2) v[i] += once[i] + twice[i] * share
        }
        val matrix = floatArrayOf(right[0], right[1], right[2], 0f, up[0], up[1], up[2], 0f,
            -aim[0], -aim[1], -aim[2], 0f, hand[0], hand[1], hand[2], 1f)
        return HandView(ray.left, ray.active, "Joy-Con" in ray.name, matrix,
            FloatArray(3) { hand[it] + aim[it] * JoyConModel.FRONT }, end.takeIf { ray.lit })
    }

    private companion object {
        val SHOULDER = floatArrayOf(0.18f, -0.2f, 0f) // of the right arm; the left one is its mirror image
        val ELBOW = floatArrayOf(0.17f, -0.29f, -0.02f)
        const val FOREARM = 0.25f
        const val PALM = 0.08f // from the wrist to the controller's middle
        const val REACH = 0.72f
        const val FOREARM_SHARE = 0.7f
        const val FOLLOW = 0.4f // seconds that the body takes to turn after the head
        const val SETTLE = 0.1f // seconds
    }
}

/** The direction, with length 1, for angles in radians. */
fun pointing(yaw: Float, pitch: Float) = floatArrayOf(sin(yaw) * cos(pitch), sin(pitch), -cos(yaw) * cos(pitch))

/** Whether two directions are nearly the same, within about 6 degrees. */
fun near(a: FloatArray, b: FloatArray): Boolean {
    val lengths = sqrt((a[0] * a[0] + a[1] * a[1] + a[2] * a[2]) * (b[0] * b[0] + b[1] * b[1] + b[2] * b[2]))
    return a[0] * b[0] + a[1] * b[1] + a[2] * b[2] > 0.995f * lengths
}

private fun cross(a: FloatArray, b: FloatArray) =
    floatArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

/** A visible ray as a thin strip of 4 vertices (x, y, z, u, v), into [out]. */
fun rayStrip(from: FloatArray, to: FloatArray, out: FloatArray) {
    val dx = to[0] - from[0]
    val dy = to[1] - from[1]
    val dz = to[2] - from[2]
    // Across both the ray and the line of sight, so that its flat side is seen.
    val ax = dy * from[2] - dz * from[1]
    val ay = dz * from[0] - dx * from[2]
    val az = dx * from[1] - dy * from[0]
    val length = sqrt(ax * ax + ay * ay + az * az).coerceAtLeast(1e-6f)
    val far = sqrt(to[0] * to[0] + to[1] * to[1] + to[2] * to[2])
    for (i in 0..3) {
        val end = if (i >= 2) to else from
        val half = (if (i % 2 == 0) 1 else -1) * (if (i >= 2) far * 0.001f else 0.002f) / length
        out[i * 5] = end[0] + ax * half
        out[i * 5 + 1] = end[1] + ay * half
        out[i * 5 + 2] = end[2] + az * half
        out[i * 5 + 3] = 0f
        out[i * 5 + 4] = 0f
    }
}
