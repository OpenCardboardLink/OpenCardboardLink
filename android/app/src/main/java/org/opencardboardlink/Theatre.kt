package org.opencardboardlink

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/** The virtual cinema for full-screen web video and videos of the phone, without Android dependencies, so it is unit tested. */

/**
 * The cinema screen: about 55 degrees wide, its middle slightly above the eyes, and curved a little. It shows all of
 * the browser's picture. The black bars of a wider video disappear in the black border around the screen.
 */
val THEATRE_SCREEN = Curved(8f, 8f, 0.6f, 8f * BROWSER_HEIGHT / BROWSER_WIDTH, 16f)

/**
 * How the scene changes: home darkens, the room appears lit, then its lights go down. Leaving runs the same backwards.
 * All of it follows from one time in seconds, so it can turn around at any point. Main thread only.
 */
class Theatre {
    /** Whether a video is full screen, also while the scene still changes. */
    var open = false
        private set
    var time = 0f
        private set
    val active get() = open || time > 0f
    /** How visible the bottom bar is, 0..1. */
    var bar = 1f
        private set
    /** Nothing has moved for a while, so the dots can go. */
    val still get() = stillFor > STILL_SECONDS

    private var stillFor = 0f
    private var barWanted = 0f // seconds that the bar still stays
    private var restYaw = 0f
    private var restY = 0f

    fun enter() { open = true; wake() }
    fun leave() { open = false; wake() }

    /** Goes back to the home environment at once. */
    fun close() { open = false; time = 0f; bar = 1f; barWanted = 0f; wake() }

    /** The controller or a tap was used. */
    fun wake() { stillFor = 0f }

    /** Brings up the bar for a moment, as after winding a video. */
    fun showBar() { barWanted = maxOf(barWanted, BAR_GLANCE) }

    /**
     * Call once per frame with [aim] of the view. [busy] is while the pointer or a popup is in use, and [message] while
     * the bar shows one or is in use. [watching] is whether there is a picture that the bar should not disturb.
     */
    fun update(seconds: Float, look: Pair<Float, Float>, busy: Boolean, message: Boolean, watching: Boolean) {
        time = if (open) min(time + seconds, DARK) else max(time - seconds * LEAVE_SPEED, 0f)
        if (busy || abs(wrap(look.first - restYaw)) > STILL_ANGLE || abs(look.second - restY) > STILL_ANGLE * WORKSPACE_RADIUS) {
            restYaw = look.first
            restY = look.second
            wake()
        } else stillFor += seconds
        // The bar begins below the screen, so looking at the picture never brings it up.
        if (!watching || message || look.second < if (barWanted > 0f) BAR_KEEP else BAR_SHOW) barWanted = maxOf(barWanted, BAR_SECONDS)
        else barWanted -= seconds
        bar = (bar + if (barWanted > 0f) seconds * BAR_SPEED else -seconds * BAR_SPEED).coerceIn(0f, 1f)
    }

    companion object {
        private const val HOME_GONE = 0.4f
        private const val ROOM_LIT = 0.9f
        private const val DARK = 3f
        private const val LEAVE_SPEED = 2.5f
        private const val STILL_SECONDS = 4f
        private const val STILL_ANGLE = 0.06f // radians
        // Heights on the workspace cylinder. The bar's upper edge is at -0.77.
        private const val BAR_SHOW = -0.65f
        private const val BAR_KEEP = -0.45f
        private const val BAR_SECONDS = 1f
        private const val BAR_GLANCE = 2.5f
        private const val BAR_SPEED = 4f

        /** Whether the room is shown at a [time], and not the home environment. */
        fun inside(time: Float) = time >= HOME_GONE

        /** Brightness of everything but the menus: black in the moment between the home environment and the room. */
        fun shade(time: Float) =
            if (!inside(time)) 1f - time / HOME_GONE else ((time - HOME_GONE) / (ROOM_LIT - HOME_GONE)).coerceAtMost(1f)

        /** The room's own lamps, from 1 to 0. */
        fun lights(time: Float): Float {
            val t = ((time - ROOM_LIT) / (DARK - ROOM_LIT)).coerceIn(0f, 1f)
            return 1f - t * t * (3 - 2 * t)
        }
    }
}

/**
 * The room as triangles around the viewer's eyes, the screen's direction being -z. Each vertex has x, y, z as floats,
 * then two RGBA colors as bytes: how it looks by the room's lamps, and by the light of the screen.
 *
 * It needs no depth buffer. The viewer turns but never moves, so one order from far to near is right for every view,
 * and faces that look away from the viewer are left out.
 */
object TheatreRoom {
    const val STRIDE = 20
    /** How far an eye may be from the middle of the head, in meters. */
    const val EYE_RANGE = 0.05f

    private const val MAX_VERTICES = 16_000
    private const val SIDE = 7.2f
    private const val FRONT = -9f
    private const val BACK = 4.4f
    private const val CEILING = 4.4f
    private const val BOTTOM = -3.4f
    private const val FLOOR = -1.2f // under the viewer
    private const val STEP = 0.32f // each row is this much lower than the one behind it
    private const val ROW = 1.1f
    private const val ROWS_AHEAD = 5
    private const val ROWS_BEHIND = 3
    private const val SEAT = 0.62f
    private const val SEATS = 9 // to each side of the middle one
    private const val AISLE = (SEATS + 0.6f) * SEAT

    private class Tint(val red: Float, val green: Float, val blue: Float)
    private val WALL = Tint(0.30f, 0.14f, 0.13f)
    private val WALL_DARK = Tint(0.21f, 0.10f, 0.10f)
    private val CARPET = Tint(0.22f, 0.10f, 0.12f)
    private val CLOTH = Tint(0.50f, 0.09f, 0.10f)
    private val PLASTIC = Tint(0.13f, 0.12f, 0.13f)
    private val CEILING_TINT = Tint(0.14f, 0.13f, 0.15f)
    private val METAL = Tint(0.32f, 0.30f, 0.28f)
    private val BLACK = Tint(0f, 0f, 0f)
    private val LAMP = Tint(1f, 0.80f, 0.52f)

    /** A new buffer, ready to be read from the start. */
    fun build(): ByteBuffer = Builder().run { shell(); front(); rows(); (data as java.nio.Buffer).flip(); data } // Android 6 has flip() only there

    private class Builder {
        val data: ByteBuffer = ByteBuffer.allocateDirect(MAX_VERTICES * STRIDE).order(ByteOrder.nativeOrder())

        /** Walls and ceiling, which are behind everything else, with their lamps. */
        fun shell() {
            val columns = 14
            val depth = (BACK - FRONT) / columns
            for (side in listOf(-1f, 1f)) for (i in 0 until columns) {
                val z = FRONT + i * depth
                grid(3, floatArrayOf(side * SIDE, BOTTOM, z), floatArrayOf(0f, 0f, depth), floatArrayOf(0f, CEILING - BOTTOM, 0f),
                    floatArrayOf(-side, 0f, 0f), if (i % 2 == 0) WALL else WALL_DARK)
                if (i % 3 == 1) lamp(floatArrayOf(side * (SIDE - 0.02f), 1.7f, z + depth / 2 - 0.09f), floatArrayOf(0f, 0f, 0.18f), floatArrayOf(0f, 0.5f, 0f))
            }
            val width = SIDE * 2
            for (i in 0 until columns) for (j in 0 until 8)
                grid(1, floatArrayOf(-SIDE + j * width / 8, CEILING, FRONT + i * depth), floatArrayOf(width / 8, 0f, 0f),
                    floatArrayOf(0f, 0f, depth), floatArrayOf(0f, -1f, 0f), CEILING_TINT)
            for (x in listOf(-4.5f, -1.5f, 1.5f, 4.5f)) for (z in listOf(-6f, -3.5f, -1f, 1.5f))
                lamp(floatArrayOf(x - 0.12f, CEILING - 0.02f, z), floatArrayOf(0.24f, 0f, 0f), floatArrayOf(0f, 0f, 0.24f))
            grid(6, floatArrayOf(-SIDE, BOTTOM, BACK), floatArrayOf(width, 0f, 0f), floatArrayOf(0f, CEILING - BOTTOM, 0f),
                floatArrayOf(0f, 0f, -1f), WALL_DARK)
        }

        /** The wall with the screen: black, with curtains at the sides and a frame around the black border. */
        fun front() {
            grid(1, floatArrayOf(-SIDE, BOTTOM, FRONT), floatArrayOf(SIDE * 2, 0f, 0f), floatArrayOf(0f, CEILING - BOTTOM, 0f),
                floatArrayOf(0f, 0f, 1f), BLACK)
            val inner = 5.3f
            val folds = 32
            val fold = (SIDE - inner) / folds
            for (side in listOf(-1f, 1f)) for (i in 0 until folds) {
                val light = 0.7f + 0.3f * sin(i * 2 * PI.toFloat() / 5) // flat, but colored as if it hung in folds
                grid(1, floatArrayOf(side * (inner + i * fold), BOTTOM, FRONT + 0.05f), floatArrayOf(side * fold, 0f, 0f),
                    floatArrayOf(0f, CEILING - BOTTOM, 0f), floatArrayOf(0f, 0f, 1f), Tint(0.5f * light, 0.06f * light, 0.07f * light))
            }
            bent(0.45f, 0.08f, METAL)
            bent(0.35f, 0.05f, BLACK)
        }

        /** A panel behind the screen that is [margin] larger to every side. */
        private fun bent(margin: Float, behind: Float, tint: Tint) {
            val screen = THEATRE_SCREEN
            val shape = Curved(screen.radius + behind, screen.width + 2 * margin, screen.centerY, screen.height + 2 * margin, 16f)
            val parts = 24
            for (i in 0 until parts) {
                val a = shape.point(i.toFloat() / parts, 1f)
                val b = shape.point((i + 1f) / parts, 1f)
                grid(1, a, floatArrayOf(b[0] - a[0], 0f, b[2] - a[2]), floatArrayOf(0f, shape.height, 0f), floatArrayOf(0f, 0f, 1f), tint)
            }
        }

        /** Floor and seats, the rows furthest from the viewer first. */
        fun rows() {
            // The flat floor before the screen.
            val edge = -(ROWS_AHEAD + 0.5f) * ROW
            floor(FLOOR - (ROWS_AHEAD + 1) * STEP, FRONT, edge)
            for (row in ROWS_AHEAD downTo 1) row(-row)
            for (row in ROWS_BEHIND downTo 0) row(row)
        }

        private fun floor(y: Float, from: Float, to: Float) =
            grid(12, floatArrayOf(-SIDE, y, from), floatArrayOf(SIDE * 2, 0f, 0f), floatArrayOf(0f, 0f, to - from), floatArrayOf(0f, 1f, 0f), CARPET, 2)

        /** [row] counts from the viewer's own, which is 0, up to the back. */
        private fun row(row: Int) {
            val y = FLOOR + row * STEP
            val z = row * ROW
            floor(y, z - ROW / 2, if (row == ROWS_BEHIND) BACK else z + ROW / 2)
            for (side in listOf(-1f, 1f)) for (i in SEATS downTo 0) {
                box(side * (i + 0.5f) * SEAT, 0.035f, y, y + 0.62f, z - 0.25f, z + 0.18f, PLASTIC) // armrest
                if (i > 0) seat(side * i * SEAT, y, z, row < 0)
            }
            if (row != 0) seat(0f, y, z, row < 0) // the viewer's own is left out
            if (row > 0) grid(12, floatArrayOf(-SIDE, y - STEP, z - ROW / 2), floatArrayOf(SIDE * 2, 0f, 0f), floatArrayOf(0f, STEP, 0f),
                floatArrayOf(0f, 0f, -1f), CARPET, 1)
            // Small lights beside the outer seats.
            if (row <= 0) for (side in listOf(-1f, 1f))
                lamp(floatArrayOf(side * AISLE, y + 0.01f, z + ROW / 2 - 0.06f), floatArrayOf(side * 0.3f, 0f, 0f), floatArrayOf(0f, 0f, 0.04f), 0.25f)
        }

        private fun seat(x: Float, y: Float, z: Float, ahead: Boolean) {
            fun cushion() = box(x, 0.25f, y + 0.3f, y + 0.46f, z - 0.3f, z + 0.18f, CLOTH)
            fun back() = box(x, 0.25f, y + 0.3f, y + 1.05f, z + 0.18f, z + 0.3f, CLOTH)
            if (ahead) { cushion(); back() } else { back(); cushion() }
        }

        /** The sides of a box that an eye can see, given its middle and half its width, then its lower and upper ends. */
        private fun box(x: Float, half: Float, y0: Float, y1: Float, z0: Float, z1: Float, tint: Tint) {
            val low = floatArrayOf(x - half, y0, z0)
            val size = floatArrayOf(half * 2, y1 - y0, z1 - z0)
            for (axis in 0..2) for (sign in listOf(-1f, 1f)) {
                val at = if (sign < 0) low[axis] else low[axis] + size[axis]
                if (sign * at > EYE_RANGE) continue
                val corner = low.copyOf().also { it[axis] = at }
                val across = (axis + 1) % 3
                val up = (axis + 2) % 3
                grid(1, corner, FloatArray(3).also { it[across] = size[across] }, FloatArray(3).also { it[up] = size[up] },
                    FloatArray(3).also { it[axis] = sign }, tint)
            }
        }

        /** A flat piece from [corner] along [across] and [up], in [parts] by [rows] so that light can vary on it. */
        private fun grid(parts: Int, corner: FloatArray, across: FloatArray, up: FloatArray, normal: FloatArray, tint: Tint,
                         rows: Int = parts) {
            for (i in 0 until parts) for (j in 0 until rows) for (n in 0 until 6) {
                val a = (i + if (n == 1 || n == 3 || n == 4) 1 else 0).toFloat() / parts
                val b = (j + if (n == 2 || n == 4 || n == 5) 1 else 0).toFloat() / rows
                lit(corner[0] + a * across[0] + b * up[0], corner[1] + a * across[1] + b * up[1],
                    corner[2] + a * across[2] + b * up[2], normal, tint)
            }
        }

        private fun lit(x: Float, y: Float, z: Float, normal: FloatArray, tint: Tint) {
            data.putFloat(x).putFloat(y).putFloat(z)
            val lamps = 0.55f + 0.3f * normal[1]
            color(tint.red * lamps, tint.green * lamps * 0.88f, tint.blue * lamps * 0.72f)
            // The screen as one light in its middle, weaker to its sides. A little reaches everything.
            val dy = THEATRE_SCREEN.centerY - y
            val dz = -THEATRE_SCREEN.radius - z
            val away = sqrt(x * x + dy * dy + dz * dz).coerceAtLeast(1f)
            val facing = ((-x * normal[0] + dy * normal[1] + dz * normal[2]) / away).coerceAtLeast(0f)
            val ahead = (-dz / away).coerceAtLeast(0f)
            val glow = 0.12f + (facing * ahead * 30f / (away * away)).coerceAtMost(0.6f)
            color(tint.red * glow * 0.85f, tint.green * glow * 0.95f, tint.blue * glow * 1.15f)
        }

        /** Something that shines by itself with the room's lamps, and as much as [dark] without them. */
        private fun lamp(corner: FloatArray, across: FloatArray, up: FloatArray, dark: Float = 0f) {
            for (n in 0 until 6) {
                val a = if (n == 1 || n == 3 || n == 4) 1 else 0
                val b = if (n == 2 || n == 4 || n == 5) 1 else 0
                for (axis in 0..2) data.putFloat(corner[axis] + a * across[axis] + b * up[axis])
                color(LAMP.red * (1 - dark), LAMP.green * (1 - dark), LAMP.blue * (1 - dark))
                color(LAMP.red * dark, LAMP.green * dark, LAMP.blue * dark)
            }
        }

        private fun color(red: Float, green: Float, blue: Float) {
            for (part in 0..3) {
                val value = when (part) { 0 -> red; 1 -> green; 2 -> blue; else -> 1f }
                data.put((value.coerceIn(0f, 1f) * 255).roundToInt().toByte())
            }
        }
    }
}
