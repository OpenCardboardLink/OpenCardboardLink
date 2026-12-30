package org.opencardboardlink

import kotlin.math.*

/** How photos and videos are put into the world, without Android dependencies, so it is unit tested. */

/** What a picture covers: a flat panel, or half or all of the sphere around the viewer. */
enum class Around { FLAT, HALF, FULL }

/** Where the pictures of the two eyes are in a frame. The left eye's is on the left or on top. */
enum class Stereo { MONO, SIDE, STACKED }

/**
 * How to show a frame.
 *
 * @param swapped the right eye's picture is first
 * @param squeezed each eye's flat picture was narrowed or flattened to half, so it is stretched to the frame's shape
 */
data class ViewFormat(val around: Around, val stereo: Stereo = Stereo.MONO, val squeezed: Boolean = false, val swapped: Boolean = false) {
    /** Whether it takes the place of the environment. */
    val surrounds get() = around != Around.FLAT
    val label: String get() = listOf(
        when (around) { Around.FLAT -> if (stereo == Stereo.MONO) "Flat" else ""; Around.HALF -> "180"; Around.FULL -> "360" },
        when (stereo) { Stereo.MONO -> ""; Stereo.SIDE -> "3D side by side"; Stereo.STACKED -> "3D top-bottom" },
        if (squeezed) "(half)" else "").filter { it.isNotEmpty() }.joinToString(" ")

    /** The next of [ALL], or the one before for a [step] of -1. */
    fun next(step: Int = 1) = ALL[(ALL.indexOf(copy(swapped = false)) + step).mod(ALL.size)].copy(swapped = swapped)

    companion object {
        val FLAT = ViewFormat(Around.FLAT)
        val ALL = listOf(FLAT,
            ViewFormat(Around.FLAT, Stereo.SIDE), ViewFormat(Around.FLAT, Stereo.SIDE, true),
            ViewFormat(Around.FLAT, Stereo.STACKED), ViewFormat(Around.FLAT, Stereo.STACKED, true)) +
            listOf(Around.HALF, Around.FULL).flatMap { around -> Stereo.entries.map { ViewFormat(around, it) } }
    }
}

/** The part of a whole 360 image that a picture covers, as fractions from its left and top edges. */
data class PanoArea(val left: Float, val top: Float, val width: Float, val height: Float) {
    companion object {
        val FULL = PanoArea(0f, 0f, 1f, 1f)
        val HALF = PanoArea(0.25f, 0f, 0.5f, 1f)
    }
}

object Projection {
    /** Floats in a vertex: x, y, z, u, v. All meshes are triangles. */
    const val FLOATS = 5
    private const val RADIUS = 10f // any, as the eyes are not set apart for it
    private const val COLUMNS = 64 // of the whole sphere
    private const val ROWS = 32
    private const val SEGMENTS = 32
    // At home: about 58 degrees wide, and its lower edge just above the bottom bar.
    private const val DISTANCE = 4f
    private const val WIDTH = 4.4f
    private const val HEIGHT = 3f
    private const val CENTER = 0.35f
    private const val MAX_ARC = 2.6f // radians
    /** How much larger than normal a flat picture can be shown. */
    val ZOOMS = listOf(1f, 1.5f, 2.2f)

    /** Width divided by height of what one eye sees of a flat frame. */
    fun aspect(format: ViewFormat, width: Int, height: Int): Float {
        if (width <= 0 || height <= 0) return 16f / 9
        val frame = width.toFloat() / height
        val eye = if (format.squeezed) frame else when (format.stereo) {
            Stereo.MONO -> frame
            Stereo.SIDE -> frame / 2
            Stereo.STACKED -> frame * 2
        }
        return eye.coerceIn(0.05f, 20f)
    }

    /** The panel for a flat picture: as large as fits on the cinema screen, or in front of the viewer at home. */
    fun panel(aspect: Float, theatre: Boolean, zoom: Float = 1f): Curved {
        if (theatre) {
            val screen = THEATRE_SCREEN
            val width = min(screen.width, screen.height * aspect)
            return Curved(screen.radius, width, screen.centerY, width / aspect, 16f) // the bend of THEATRE_SCREEN
        }
        val width = min(min(WIDTH, HEIGHT * aspect) * zoom, MAX_ARC * DISTANCE)
        return Curved(DISTANCE, width, CENTER, width / aspect)
    }

    fun panelMesh(shape: Curved): FloatArray = grid(SEGMENTS, 1) { u, v -> shape.point(u, v) }

    /** The inside of the sphere where [area] is. The middle of the whole 360 image is straight ahead (-z). */
    fun sphereMesh(area: PanoArea): FloatArray =
        grid(ceil(COLUMNS * area.width).toInt().coerceIn(4, COLUMNS), ceil(ROWS * area.height).toInt().coerceIn(4, ROWS)) { u, v ->
            val yaw = (area.left + u * area.width - 0.5f) * 2 * PI.toFloat()
            val pitch = (0.5f - area.top - v * area.height) * PI.toFloat()
            floatArrayOf(RADIUS * cos(pitch) * sin(yaw), RADIUS * sin(pitch), -RADIUS * cos(pitch) * cos(yaw))
        }

    private inline fun grid(columns: Int, rows: Int, point: (Float, Float) -> FloatArray): FloatArray {
        val data = FloatArray(columns * rows * 6 * FLOATS)
        var at = 0
        for (i in 0 until columns) for (j in 0 until rows) for (n in 0 until 6) {
            val u = (i + if (n == 2 || n == 3 || n == 5) 1 else 0).toFloat() / columns
            val v = (j + if (n == 1 || n == 4 || n == 5) 1 else 0).toFloat() / rows
            point(u, v).copyInto(data, at)
            data[at + 3] = u
            data[at + 4] = v
            at += FLOATS
        }
        return data
    }

    /**
     * Where the picture of an [eye] (0 is left) is in a frame of [width] by [height] pixels: writes the scale of u and v,
     * then their offsets, from the top left. Half a pixel is left out where the other eye's picture begins.
     */
    fun eyeWindow(format: ViewFormat, eye: Int, width: Int, height: Int, out: FloatArray) {
        out[0] = 1f; out[1] = 1f; out[2] = 0f; out[3] = 0f
        if (format.stereo == Stereo.MONO) return
        val second = (eye == 1) != format.swapped
        val axis = if (format.stereo == Stereo.SIDE) 0 else 1
        val margin = 0.5f / max(if (axis == 0) width else height, 2)
        out[axis] = 0.5f - margin
        out[axis + 2] = if (second) 0.5f + margin else 0f
    }
}
