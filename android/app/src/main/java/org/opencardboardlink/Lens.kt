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
    const val CELLS = 32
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
        return grid { x, y, data, at ->
            val tx = x * HALF_HEIGHT * aspect
            val ty = y * HALF_HEIGHT
            val r = hypot(tx, ty)
            val scale = if (r > 0f) distort(r, strength) / r else 1f
            data[at] = 0.5f + tx * scale / halfWidth / 2
            data[at + 1] = 0.5f + ty * scale / halfHeight / 2
        }
    }

    /** Triangles as in [mesh]. [uv] gets a vertex's x and y, and writes its u and v at the given index and the next. */
    inline fun grid(uv: (x: Float, y: Float, data: FloatArray, at: Int) -> Unit): FloatArray {
        val data = FloatArray(VERTICES * 5)
        for (n in 0 until VERTICES) {
            val corner = n % 6
            val cell = n / 6
            // Corners of the two triangles: (0,0) (0,1) (1,0), then (1,0) (0,1) (1,1).
            val i = cell / CELLS + if (corner == 2 || corner == 3 || corner == 5) 1 else 0
            val j = cell % CELLS + if (corner == 1 || corner == 4 || corner == 5) 1 else 0
            val x = 2f * i / CELLS - 1
            val y = 2f * j / CELLS - 1
            data[n * 5] = x; data[n * 5 + 1] = y
            uv(x, y, data, n * 5 + 3)
        }
        return data
    }
}

/**
 * A 0..1 setting moved by touchpad swipes, or by a stick or D-pad: one [step] at once, then a steady slide while held.
 * Not thread safe.
 */
class Slider(value: Float, private val step: Float = 0.02f) {
    var value = value.coerceIn(0f, 1f)
        private set
    private var direction = 0
    private var held = 0f // seconds
    val moving get() = direction != 0

    fun set(to: Float) { if (!to.isNaN()) value = to.coerceIn(0f, 1f) }

    fun press(sign: Int) { direction = sign; held = 0f; set(value + sign * step) }

    fun release() { direction = 0 }

    /** Call once per frame. */
    fun update(seconds: Float) {
        if (direction == 0) return
        held += seconds
        if (held > HOLD_DELAY) set(value + direction * SPEED * seconds)
    }

    private companion object {
        const val HOLD_DELAY = 0.35f // seconds
        const val SPEED = 0.4f // of the full range per second
    }
}
