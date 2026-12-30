package org.opencardboardlink

import java.net.URLEncoder
import kotlin.math.*

/** Menu logic without Android dependencies, so it is unit tested. */

/**
 * A panel curved toward the viewer: part of a vertical cylinder whose middle is [radius] ahead (-z). With a [bend]
 * (the cylinder's own radius) smaller than that, it curves more than a circle around the viewer and its sides come closer.
 * Panel coordinates u, v are fractions from the top left. "Turned" is how far the panel has been moved around the
 * viewer, in radians to the right. The bend must be more than half the radius, so the viewer is inside the cylinder.
 */
class Curved(val radius: Float, val width: Float, val centerY: Float, val height: Float, private val bend: Float = radius) {
    private val axis = radius - bend // from the viewer to the middle of the cylinder
    private val span = width / bend // radians around that middle
    /** Width as the viewer sees it, in radians. */
    val arc = if (axis == 0f) span else 2 * atan2(bend * sin(span / 2), axis + bend * cos(span / 2))

    fun point(u: Float, v: Float, turned: Float = 0f): FloatArray {
        val angle = (u - 0.5f) * span
        val right = bend * sin(angle)
        val ahead = axis + bend * cos(angle)
        return floatArrayOf(right * cos(turned) + ahead * sin(turned), centerY + (0.5f - v) * height,
            right * sin(turned) - ahead * cos(turned))
    }

    /** Horizontal distance from the viewer to the cylinder, [yaw] radians to the right of the panel's middle. */
    fun distance(yaw: Float): Float {
        val side = axis * sin(yaw)
        return axis * cos(yaw) + sqrt(bend * bend - side * side)
    }

    /** Where a ray meets the panel or its extension past the edges, as (u, v). [slope] is its height per meter ahead. */
    fun locate(yaw: Float, slope: Float, raised: Float = 0f): Pair<Float, Float> {
        val away = distance(yaw)
        return 0.5f + atan2(away * sin(yaw), away * cos(yaw) - axis) / span to
            0.5f - (slope * away - centerY - raised) / height
    }

    /** Where a ray from the viewer in direction (x, y, z) meets the panel, as (u, v), or null. */
    fun hit(x: Float, y: Float, z: Float, turned: Float = 0f): Pair<Float, Float>? {
        val flat = hypot(x, z)
        if (flat < 1e-6f) return null
        return locate(wrap(atan2(x, -z) - turned), y / flat).takeIf { it.first in 0f..1f && it.second in 0f..1f }
    }
}

/** A selectable rectangle, in panel pixels. */
class Tile(
    val x: Float, val y: Float, val w: Float, val h: Float,
    val label: String, val icon: Int = 0, val kind: Kind = Kind.CARD, var active: Boolean = false,
    val run: () -> Unit,
) {
    enum class Kind { CARD, APP, FILE, DOCK, ARROW, BUTTON, SLIDER, KEY, ROW }
    /** The second line of a row, or what a slider shows instead of a percentage. */
    var detail = ""
    /** Position of a slider, 0..1. */
    var value = 0f
    /** An icon in the corner of an app or file, or 0. */
    var badge = 0
    /** Left end and length of a slider's track. */
    val trackX get() = x + 40f
    val trackWidth get() = w - 80f
    fun contains(px: Float, py: Float) = px >= x && px < x + w && py >= y && py < y + h
    /** Whether this shares panel area with [other]. The dock is a separate panel. */
    fun covers(other: Tile) = (kind == Kind.DOCK) == (other.kind == Kind.DOCK) &&
        x < other.x + other.w && other.x < x + w && y < other.y + other.h && other.y < y + h
}

/** One of the eight round buttons on the bottom bar. */
fun dockTile(i: Int, label: String, icon: Int, active: Boolean = false, run: () -> Unit) =
    Tile(236f + i * 129f, 78f, 125f, 176f, label, icon, Tile.Kind.DOCK, active, run)

/** One of the 15 places in a grid of apps, files or pictures. */
fun gridTile(i: Int, label: String, kind: Tile.Kind, icon: Int = 0, active: Boolean = false, run: () -> Unit) =
    Tile(100f + (i % 5) * 218f, 134f + (i / 5) * 206f, 208f, 190f, label, icon, kind, active, run)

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
