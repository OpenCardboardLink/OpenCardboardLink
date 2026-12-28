package org.opencardboardlink

import kotlin.math.hypot

private const val DEAD_ZONE = 0.15f
private const val SPEED = 0.8f // display widths per second at full deflection

/** Stick-driven pointer over the app's display, in pixels. Not thread safe. */
class Pointer(private var width: Int, private var height: Int) {
    var x = width / 2f
        private set
    var y = height / 2f
        private set
    private var velocityX = 0f
    private var velocityY = 0f
    val moving get() = velocityX != 0f || velocityY != 0f

    /** The display changed size. */
    fun resize(newWidth: Int, newHeight: Int) { width = newWidth; height = newHeight; center() }

    fun center() { x = width / 2f; y = height / 2f; stick(0f, 0f) }

    /** Stick position, each axis -1..1. A squared response gives fine control near the middle. */
    fun stick(horizontal: Float, vertical: Float) {
        val length = hypot(horizontal, vertical)
        if (length <= DEAD_ZONE) { velocityX = 0f; velocityY = 0f; return }
        val amount = ((length - DEAD_ZONE) / (1f - DEAD_ZONE)).coerceAtMost(1f)
        val speed = amount * amount * SPEED * width
        velocityX = horizontal / length * speed
        velocityY = vertical / length * speed
    }

    fun move(seconds: Float) {
        x = (x + velocityX * seconds).coerceIn(0f, width - 1f)
        y = (y + velocityY * seconds).coerceIn(0f, height - 1f)
    }
}
