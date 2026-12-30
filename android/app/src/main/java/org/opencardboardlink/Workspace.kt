package org.opencardboardlink

import kotlin.math.*

/** Layout of the app windows around the viewer, without Android dependencies, so it is unit tested. */

const val MAX_WINDOWS = 6
const val WORKSPACE_RADIUS = 2.5f
/** How sharply wide windows curve, as a radius in meters. Smaller is more; it must stay above half the workspace radius. */
const val WIDE_BEND = 1.3f
const val TITLE_WIDTH = 688
const val TITLE_HEIGHT = 72

private const val GAP = 0.04f // radians between windows
private const val TITLE_GAP = 0.01f
private const val CENTER_Y = 0.12f
private const val LOWEST = -0.7f // the bottom bar starts below this
private const val HIGHEST = 1.5f
private const val MAX_AIM = 3f // meters above or below the eyes: about 50 degrees
private const val LOWEST_POINTER = -1.75f // just below the keyboard

// Centered on yaw 0 and height 0. A window's own position is applied on top.
val LANDSCAPE_SHAPE = Curved(WORKSPACE_RADIUS, 2.56f, 0f, 1.44f, WIDE_BEND)
val PORTRAIT_SHAPE = Curved(WORKSPACE_RADIUS, 0.956f, 0f, 1.7f)
val TITLE_SHAPE = Curved(WORKSPACE_RADIUS, 0.956f, 0f, 0.1f)
private val LANDSCAPE_TITLE_SHAPE = Curved(WORKSPACE_RADIUS, 0.956f, 0f, 0.1f, WIDE_BEND)

/** The same angle in radians, from -pi to pi. */
fun wrap(angle: Float): Float = atan2(sin(angle), cos(angle))

/** Where a direction from the viewer meets the workspace cylinder: yaw in radians (right is positive), height. */
fun aim(direction: FloatArray): Pair<Float, Float> {
    val flat = hypot(direction[0], direction[2]).coerceAtLeast(1e-3f)
    return atan2(direction[0], -direction[2]) to (direction[1] * WORKSPACE_RADIUS / flat).coerceIn(-MAX_AIM, MAX_AIM)
}

/**
 * Position of one window: yaw in radians, height of its center in meters. Changed on the main thread and
 * read by the render thread.
 */
class Placement {
    @Volatile var yaw = 0f
        private set
    @Volatile var y = CENTER_Y
        private set
    @Volatile var landscape = false
        private set
    /** The user dragged this window, so automatic layout leaves it alone. */
    var moved = false
        private set
    @Volatile var size = WindowSize.NORMAL
        private set
    val shape get() = size.shape(landscape)
    val arc get() = size.arc(landscape)
    val titleShape get() = if (landscape) LANDSCAPE_TITLE_SHAPE else TITLE_SHAPE
    val titleY get() = y + (shape.height + TITLE_SHAPE.height) / 2 + TITLE_GAP

    private var glide: Glide? = null

    fun place(newYaw: Float) { finishGlide(); yaw = wrap(newYaw) }

    fun drag(newYaw: Float, newY: Float) {
        glide = null
        yaw = wrap(newYaw)
        y = clampY(newY)
        moved = true
    }

    /** Hands the window back to the automatic layout. */
    fun reset() { glide = null; y = if (size == WindowSize.LARGE) clampY(CENTER_Y) else CENTER_Y; moved = false }

    /** Starts at another position and glides from there to the current one. */
    fun glideFrom(oldYaw: Float, oldY: Float) {
        glide = Glide(oldYaw, oldY, yaw, y)
        yaw = oldYaw
        y = oldY
    }

    /** Call once per frame. Returns whether the window moved. */
    fun update(seconds: Float): Boolean {
        val running = glide ?: return false
        running.move(seconds)
        yaw = running.yaw
        y = running.y
        if (running.done) glide = null
        return true
    }

    private fun finishGlide() { update(Float.MAX_VALUE) }

    fun rotate(toLandscape: Boolean) { finishGlide(); landscape = toLandscape; y = clampY(y) }

    fun resize(to: WindowSize) { finishGlide(); size = to; if (moved) y = clampY(y) else reset() }

    /** Position on the window's screen as fractions from the top left, or null. */
    fun hit(atYaw: Float, atY: Float) = hit(shape, y, atYaw, atY)

    fun hitTitle(atYaw: Float, atY: Float) = hit(titleShape, titleY, atYaw, atY)

    /** Like [hit], but limited to the window's edge, for a touch dragged past it. */
    fun nearest(atYaw: Float, atY: Float): Pair<Float, Float> =
        locate(shape, y, atYaw, atY).let { (u, v) -> u.coerceIn(0f, 1f) to v.coerceIn(0f, 1f) }

    private fun hit(on: Curved, centerY: Float, atYaw: Float, atY: Float) =
        locate(on, centerY, atYaw, atY).takeIf { it.first in 0f..1f && it.second in 0f..1f }

    private fun locate(on: Curved, centerY: Float, atYaw: Float, atY: Float) =
        on.locate(wrap(atYaw - yaw), atY / WORKSPACE_RADIUS, centerY)

    private fun clampY(value: Float) = value.coerceIn(LOWEST + shape.height / 2, HIGHEST)
}

/**
 * Places windows side by side in a row around the yaw [center]. Once the user has dragged a window nothing else moves:
 * only [added] is placed, in the free spot closest to the direction [around].
 */
fun arrange(all: List<Placement>, added: Placement? = null, around: Float = 0f, center: Float = 0f) {
    if (all.none { it.moved }) {
        var left = center - (all.sumOf { it.arc.toDouble() }.toFloat() + GAP * (all.size - 1)) / 2
        for (window in all) {
            window.place(left + window.arc / 2)
            left += window.arc + GAP
        }
        return
    }
    val window = added ?: return
    val others = all.filter { it !== window }
    fun apart(other: Placement) = (other.arc + window.arc) / 2 + GAP
    val spots = listOf(around) + others.flatMap { listOf(it.yaw - apart(it), it.yaw + apart(it)) }
    fun free(yaw: Float) = others.all { abs(wrap(yaw - it.yaw)) >= apart(it) - 1e-3f }
    window.place(spots.filter(::free).minByOrNull { abs(wrap(it - around)) } ?: around)
}

/** Brings all windows back into one row around the yaw [center], dragged ones too. They glide there. */
fun gather(all: List<Placement>, center: Float) {
    val from = all.map { it.yaw to it.y }
    all.forEach { it.reset() }
    arrange(all, center = center)
    all.zip(from) { window, (yaw, y) -> window.glideFrom(yaw, y) }
}

/** A movement around the viewer, the short way, that starts and ends gently. */
class Glide(private val fromYaw: Float, private val fromY: Float, private val toYaw: Float, private val toY: Float) {
    private var time = 0f
    val done get() = time >= SECONDS
    var yaw = fromYaw
        private set
    var y = fromY
        private set

    fun move(seconds: Float) {
        time += seconds
        val t = (time / SECONDS).coerceAtMost(1f)
        val part = t * t * (3 - 2 * t)
        yaw = if (done) toYaw else wrap(fromYaw + wrap(toYaw - fromYaw) * part)
        y = if (done) toY else fromY + (toY - fromY) * part
    }

    private companion object { const val SECONDS = 0.6f }
}

/**
 * Keeps the bottom bar below the view. It rests while you look anywhere above or at it, up to [limit] radians to a
 * side, so its buttons can be aimed at. Looking further makes it glide until it is centered again.
 */
class Follower(private val limit: Float) {
    var yaw = 0f
        private set
    private var following = false

    fun set(to: Float) { yaw = wrap(to); following = false }

    /** Call once per frame with [aim] of the view. Returns how far the bar moved, in radians. */
    fun update(look: Pair<Float, Float>, seconds: Float): Float {
        // Looking steeply up or down says little about which way the viewer faces.
        if (abs(look.second) >= MAX_AIM) return 0f
        val away = wrap(look.first - yaw)
        if (abs(away) > limit) following = true
        else if (abs(away) < 0.02f) following = false
        if (!following) return 0f
        val step = away * (1f - exp(-RATE * seconds))
        yaw = wrap(yaw + step)
        return step
    }

    private companion object { const val RATE = 6f } // per second
}

/** The pointer in the workspace: a yaw and height moved by the stick, or carried along by the head. */
class Cursor {
    var yaw = 0f
        private set
    var y = CENTER_Y
        private set
    private var velocityX = 0f
    private var velocityY = 0f
    val moving get() = velocityX != 0f || velocityY != 0f

    fun set(newYaw: Float, newY: Float) { yaw = wrap(newYaw); y = newY.coerceIn(LOWEST_POINTER, 2.4f) }

    fun stick(horizontal: Float, vertical: Float) {
        val (x, down) = stickSpeed(horizontal, vertical)
        velocityX = x * SPEED
        velocityY = -down * SPEED
    }

    fun move(seconds: Float) = set(yaw + velocityX * seconds / WORKSPACE_RADIUS, y + velocityY * seconds)

    fun direction() = floatArrayOf(WORKSPACE_RADIUS * sin(yaw), y, -WORKSPACE_RADIUS * cos(yaw))

    private companion object { const val SPEED = 1.4f } // meters per second at full deflection
}
