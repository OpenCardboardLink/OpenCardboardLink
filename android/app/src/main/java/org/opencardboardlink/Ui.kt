package org.opencardboardlink

import java.net.URLEncoder
import kotlin.math.*

/** Menu logic without Android dependencies, so it is unit tested. */

/**
 * A panel curved around the viewer: part of a vertical cylinder centered ahead (-z).
 * Panel coordinates u, v are fractions from the top left. "Turned" is how far the panel has been moved around the
 * viewer, in radians to the right.
 */
class Curved(val radius: Float, val width: Float, val centerY: Float, val height: Float) {
    val arc = width / radius // radians

    fun point(u: Float, v: Float, turned: Float = 0f): FloatArray {
        val yaw = (u - 0.5f) * arc + turned
        return floatArrayOf(radius * sin(yaw), centerY + (0.5f - v) * height, -radius * cos(yaw))
    }

    /** Where a ray from the viewer in direction (x, y, z) meets the panel, as (u, v), or null. */
    fun hit(x: Float, y: Float, z: Float, turned: Float = 0f): Pair<Float, Float>? {
        val flat = hypot(x, z)
        if (flat < 1e-6f) return null
        val u = 0.5f + wrap(atan2(x, -z) - turned) / arc
        val v = 0.5f - (y * radius / flat - centerY) / height
        return if (u in 0f..1f && v in 0f..1f) u to v else null
    }
}

/** A selectable rectangle, in panel pixels. */
class Tile(
    val x: Float, val y: Float, val w: Float, val h: Float,
    val label: String, val icon: Int = 0, val kind: Kind = Kind.CARD, val active: Boolean = false,
    val run: () -> Unit,
) {
    enum class Kind { CARD, APP, FILE, DOCK, ARROW, BUTTON, SLIDER, KEY }
    /** Position of a slider, 0..1. */
    var value = 0f
    /** Left end and length of a slider's track. */
    val trackX get() = x + 40f
    val trackWidth get() = w - 80f
    fun contains(px: Float, py: Float) = px >= x && px < x + w && py >= y && py < y + h
    /** Whether this shares panel area with [other]. The dock is a separate panel. */
    fun covers(other: Tile) = (kind == Kind.DOCK) == (other.kind == Kind.DOCK) &&
        x < other.x + other.w && other.x < x + w && y < other.y + other.h && other.y < y + h
}

/**
 * D-pad navigation: the nearest rectangle (x, y, w, h) in the pressed direction, or the current one.
 * Sideways distance counts double, so a move stays in its row or column when it can. Up and down measure
 * it to the nearest edge, so a wide rectangle is not skipped.
 */
fun neighbor(rects: List<FloatArray>, current: Int, action: Action): Int {
    if (current !in rects.indices) return if (rects.isEmpty()) -1 else 0
    fun cx(r: FloatArray) = r[0] + r[2] / 2
    fun cy(r: FloatArray) = r[1] + r[3] / 2
    val from = rects[current]
    var best = current
    var bestScore = Float.MAX_VALUE
    rects.forEachIndexed { i, r ->
        val dx = cx(r) - cx(from)
        val dy = cy(r) - cy(from)
        val across = maxOf(r[0] - cx(from), cx(from) - r[0] - r[2], 0f)
        val (ahead, side) = when (action) {
            Action.LEFT -> -dx to abs(dy)
            Action.RIGHT -> dx to abs(dy)
            Action.UP -> -dy to across
            Action.DOWN -> dy to across
            else -> return current
        }
        // Rows and columns: a sideways move must stay level, so it cannot jump between rows.
        val level = action == Action.UP || action == Action.DOWN || side < (from[3] + r[3]) / 2
        if (ahead > 1f && level && ahead + 2 * side < bestScore) { best = i; bestScore = ahead + 2 * side }
    }
    return best
}

/** Gaze selection: looking steadily at one target for [millis] activates it, once. */
class Dwell(private val millis: Long = 1200) {
    private var target: Any? = null
    private var since = 0L
    private var fired = false
    var progress = 0f
        private set

    /** Returns true at the moment the target should activate. */
    fun update(newTarget: Any?, now: Long): Boolean {
        if (newTarget != target) { target = newTarget; since = now; fired = false }
        if (target == null || fired) { progress = 0f; return false }
        progress = ((now - since).toFloat() / millis).coerceIn(0f, 1f)
        if (progress < 1f) return false
        fired = true
        progress = 0f
        return true
    }

    /** The target was activated another way; do not activate it again until the gaze leaves. */
    fun consume() { fired = true; progress = 0f }
}

/** Turns address bar text into a web address, or a search when it does not look like one. */
fun toUrl(input: String): String {
    val text = input.trim()
    val lower = text.lowercase()
    if (lower.startsWith("http://") || lower.startsWith("https://")) return text
    val host = text.substringBefore('/').substringBefore('?').substringBefore(':')
    return if (' ' !in text && ('.' in host.trim('.') || host == "localhost")) "https://$text"
    else "https://duckduckgo.com/?q=" + URLEncoder.encode(text, "UTF-8")
}

/**
 * How much to scale a page so it appears at [wanted] density, given the density the WebView [reported] from
 * JavaScript. An answer that makes no sense leaves the page as it is.
 */
fun pageZoom(reported: String?, wanted: Float): Float {
    val actual = reported?.toFloatOrNull() ?: return 1f
    return if (actual in 0.5f..8f) wanted / actual else 1f
}
