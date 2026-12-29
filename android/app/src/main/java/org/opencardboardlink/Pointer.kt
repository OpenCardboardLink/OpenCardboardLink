package org.opencardboardlink

import kotlin.math.hypot

private const val DEAD_ZONE = 0.15f
private const val SPEED = 0.8f // display widths per second at full deflection

/**
 * Stick position, each axis -1..1, to a speed with the same range. A squared response gives fine control near
 * the middle.
 */
fun stickSpeed(horizontal: Float, vertical: Float): Pair<Float, Float> {
    val length = hypot(horizontal, vertical)
    if (length <= DEAD_ZONE) return 0f to 0f
    val amount = ((length - DEAD_ZONE) / (1f - DEAD_ZONE)).coerceAtMost(1f)
    return horizontal / length * amount * amount to vertical / length * amount * amount
}

/** Stick-driven pointer over the browser's display, in pixels. Not thread safe. */
class Pointer(private val width: Int, private val height: Int) {
    var x = width / 2f
        private set
    var y = height / 2f
        private set
    private var velocityX = 0f
    private var velocityY = 0f
    val moving get() = velocityX != 0f || velocityY != 0f

    /** Goes to a position, or the nearest one on the display. */
    fun set(newX: Float, newY: Float) { x = newX.coerceIn(0f, width - 1f); y = newY.coerceIn(0f, height - 1f) }

    fun center() { x = width / 2f; y = height / 2f; stick(0f, 0f) }

    fun stick(horizontal: Float, vertical: Float) {
        val (x, y) = stickSpeed(horizontal, vertical)
        velocityX = x * SPEED * width
        velocityY = y * SPEED * width
    }

    fun move(seconds: Float) = set(x + velocityX * seconds, y + velocityY * seconds)
}
