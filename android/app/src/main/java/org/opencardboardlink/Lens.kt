package org.opencardboardlink

import kotlin.math.*

/**
 * Lens correction without Android dependencies, so it is unit tested.
 *
 * A viewer's lenses stretch the image more toward the edges. Each eye is drawn squeezed the opposite way, so it
 * looks straight through the lens. Distances are tangents of the angle from the center of the eye's view. The
 * lens is assumed to sit over the center of its half of the screen.
 */
object Lens {
    /** Slider position whose coefficients are those of the original Google Cardboard viewer. */
    const val DEFAULT = 0.5f
    // Cardboard's lens polynomial, r' = r (1 + K1 r^2 + K2 r^4). These are the Cardboard v1 values.
    private const val K1 = 0.441f
    private const val K2 = 0.156f
    /** Half the uncorrected vertical field of view, 80 degrees in total. */
    private val HALF_HEIGHT = tan(Math.toRadians(40.0)).toFloat()
    private const val CELLS = 32
    const val VERTICES = CELLS * CELLS * 6

    /** Where the lens shows a point that is [r] from the center of the screen. [strength] is 0 (off) to 1. */
    fun distort(r: Float, strength: Float): Float {
        val scale = strength / DEFAULT
        return r * (1 + scale * (K1 * r * r + K2 * r * r * r * r))
    }

    /** Half width and height, as tangents, of the view to draw so that it reaches the middle of every edge. */
    fun halfView(strength: Float, aspect: Float) =
        distort(HALF_HEIGHT * aspect, strength) to distort(HALF_HEIGHT, strength)

    /**
     * Triangles covering one eye's part of the screen, each vertex x, y, z (-1..1), u, v (0..1 in the drawn view).
     * Corners fall outside 0..1, where the lens would show more than was drawn.
     */
    fun mesh(strength: Float, aspect: Float): FloatArray {
        val (halfWidth, halfHeight) = halfView(strength, aspect)
        val data = FloatArray(VERTICES * 5)
        var n = 0
        fun vertex(i: Int, j: Int) {
            val x = 2f * i / CELLS - 1
            val y = 2f * j / CELLS - 1
            val tx = x * HALF_HEIGHT * aspect
            val ty = y * HALF_HEIGHT
            val r = hypot(tx, ty)
            val scale = if (r > 0f) distort(r, strength) / r else 1f
            data[n++] = x; data[n++] = y; data[n++] = 0f
            data[n++] = 0.5f + tx * scale / halfWidth / 2
            data[n++] = 0.5f + ty * scale / halfHeight / 2
        }
        for (i in 0 until CELLS) for (j in 0 until CELLS) {
            vertex(i, j); vertex(i, j + 1); vertex(i + 1, j)
            vertex(i + 1, j); vertex(i, j + 1); vertex(i + 1, j + 1)
        }
        return data
    }
}

/**
 * A 0..1 setting moved by touchpad swipes, or by a stick or D-pad: one step at once, then a steady slide while held.
 * Not thread safe.
 */
class Slider(value: Float) {
    var value = value.coerceIn(0f, 1f)
        private set
    private var direction = 0
    private var held = 0f // seconds

    fun set(to: Float) { if (!to.isNaN()) value = to.coerceIn(0f, 1f) }

    fun press(sign: Int) { direction = sign; held = 0f; set(value + sign * STEP) }

    fun release() { direction = 0 }

    /** Call once per frame. */
    fun update(seconds: Float) {
        if (direction == 0) return
        held += seconds
        if (held > HOLD_DELAY) set(value + direction * SPEED * seconds)
    }

    private companion object {
        const val STEP = 0.02f
        const val HOLD_DELAY = 0.35f // seconds
        const val SPEED = 0.4f // of the full range per second
    }
}
