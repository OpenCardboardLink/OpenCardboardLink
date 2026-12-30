package org.opencardboardlink

import java.util.Random
import kotlin.math.*

/** Surroundings that the app draws itself, without Android dependencies, so they are unit tested. */

/**
 * A choice of surroundings. [key] is what is stored, so it must not change. [width] is that of the picture in pixels.
 * All of them are dark and still: menus lie in front of them, and nothing may distract from those.
 */
enum class Scene(val key: String, val label: String, val width: Int = 2048) {
    NIGHT("night", "Night sky"),
    DUSK("dusk", "Dusk"),
    ROOM("room", "Grid room"),
    DARK("dark", "Plain dark", 64); // one color needs no more

    companion object {
        /** The stored choice. Null, for the picture, when nothing is stored or this version does not know it. */
        fun load(saved: String?): Scene? = values().firstOrNull { it.key == saved }
    }
}

/**
 * Draws a scene as a 360 picture, twice as wide as high, whose middle faces the viewer. It is made row by row, so that
 * only the finished picture needs much memory. The same [seed] always gives the same picture. Not for several threads.
 */
class SceneImage(private val scene: Scene, val width: Int = scene.width, seed: Long = 20) {
    val height = width / 2
    private val texel = 2 * PI.toFloat() / width // radians
    private val sines = FloatArray(width) { sin(yaw(it)) }
    private val cosines = FloatArray(width) { cos(yaw(it)) }
    private val random = Random(seed)
    private val far = if (scene == Scene.NIGHT || scene == Scene.DUSK) ridge(0.055f, 0.022f, 3) else FloatArray(0)
    private val near = if (scene == Scene.DUSK) ridge(0.005f, 0.018f, 2) else FloatArray(0)
    private val stars = if (scene == Scene.NIGHT) List(STARS) { Star() } else emptyList()
    // The color being made, 0..255 each.
    private var red = 0f
    private var green = 0f
    private var blue = 0f

    /** The direction of a column, in radians to the right of straight ahead. */
    private fun yaw(x: Int) = ((x + 0.5f) / width - 0.5f) * 2 * PI.toFloat()

    /** Spread evenly over the sky, but not right above, where the sphere's triangles would pull a star apart. */
    private inner class Star {
        val x = random.nextFloat() * width
        val pitch = asin(random.nextFloat() * 0.995f)
        val size = texel * (0.6f + 0.35f * random.nextFloat())
        val light = 25f + 130f * random.nextFloat().pow(4) // most are faint
        val warmth = random.nextFloat() * 0.25f
    }

    /** The height of hills in every column, in radians. Only whole waves fit around, so the ends meet. */
    private fun ridge(base: Float, swing: Float, slowest: Int): FloatArray {
        val heights = FloatArray(width) { base }
        for (i in 0 until 5) {
            val waves = slowest + i * 4 + random.nextInt(3)
            val phase = random.nextFloat() * 2 * PI.toFloat()
            for (x in 0 until width) heights[x] += swing / (i + 1) * sin(waves * yaw(x) + phase)
        }
        return heights
    }

    /** Writes the opaque ARGB colors of row [y], counted from the top, to the start of [out]. */
    fun row(y: Int, out: IntArray) {
        val pitch = (0.5f - (y + 0.5f) / height) * PI.toFloat()
        val level = cos(pitch)
        val up = sin(pitch)
        for (x in 0 until width) {
            when (scene) {
                Scene.NIGHT -> night(x, pitch, level, up)
                Scene.DUSK -> dusk(x, pitch)
                Scene.ROOM -> room(sines[x] * level, up, -cosines[x] * level)
                Scene.DARK -> color(14f, 15f, 18f)
            }
            out[x] = pack(if (scene == Scene.DARK) 0.5f else grain(x, y))
        }
        // Stars are added to the finished sky, which ends at the hills.
        for (star in stars) if (abs(star.pitch - pitch) < 3 * star.size) shine(star, pitch, level, out)
    }

    private fun color(r: Float, g: Float, b: Float) { red = r; green = g; blue = b }

    private fun mix(r: Float, g: Float, b: Float, part: Float) {
        red += (r - red) * part; green += (g - green) * part; blue += (b - blue) * part
    }

    /** How much of a pixel at [pitch] lies below [edge], for an edge without steps. */
    private fun below(edge: Float, pitch: Float) = ((edge - pitch) / texel + 0.5f).coerceIn(0f, 1f)

    private fun night(x: Int, pitch: Float, level: Float, up: Float) {
        color(25f, 33f, 52f)
        mix(8f, 11f, 23f, smooth(pitch / 1.1f))
        // A faint broad band of light across the sky.
        val off = (0.62f * sines[x] - 0.35f * cosines[x]) * level + 0.7f * up - 0.25f
        val band = 9f * exp(-off * off * 14f)
        red += band * 0.8f; green += band * 0.85f; blue += band
        mix(9f, 11f, 16f, below(far[x], pitch))
    }

    private fun shine(star: Star, pitch: Float, level: Float, out: IntArray) {
        val spread = (3 * star.size / texel / level).toInt() + 1 // a circle on the sphere is wide in the picture
        val middle = floor(star.x).toInt()
        for (i in middle - spread..middle + spread) {
            val x = Math.floorMod(i, width)
            if (pitch < far[x] + 2 * texel) continue
            val across = (i + 0.5f - star.x) * texel * level
            val down = star.pitch - pitch
            val light = star.light * exp(-(across * across + down * down) / (star.size * star.size))
            val old = out[x]
            color((old shr 16 and 255) + light, (old shr 8 and 255) + light * (1 - star.warmth / 2), (old and 255) + light * (1 - star.warmth))
            out[x] = pack(0.5f)
        }
    }

    private fun dusk(x: Int, pitch: Float) {
        val ahead = 0.5f + 0.5f * cosines[x] // the sun went down in front
        color(58f + 38f * ahead, 48f + 14f * ahead, 58f - 4f * ahead)
        mix(48f, 41f, 64f, smooth(pitch / 0.45f))
        mix(15f, 18f, 36f, smooth((pitch - 0.1f) / 1.2f))
        mix(34f, 31f, 44f, below(far[x], pitch))
        mix(19f, 19f, 27f, below(near[x], pitch))
        mix(12f, 13f, 18f, smooth(-pitch / 0.8f))
    }

    /** A square room with the viewer in the middle, 9 meters wide and 4 high, with lines every meter. */
    private fun room(x: Float, y: Float, z: Float) {
        val rise = if (y < 0) EYES else ROOM_HEIGHT - EYES
        val tx = WALL / max(abs(x), 1e-6f)
        val ty = rise / max(abs(y), 1e-6f)
        val tz = WALL / max(abs(z), 1e-6f)
        val t = min(tx, min(ty, tz)) // meters to the wall, floor or ceiling
        val level = y * t + EYES // above the floor
        val distance: Float
        val a: Float
        val b: Float
        // Lines lie half a meter beside the middle, so none crosses right above or below, and one runs in every corner.
        if (t == ty) {
            distance = rise; a = x * t + 0.5f; b = z * t + 0.5f
            if (y < 0) color(21f, 23f, 29f) else color(25f, 28f, 35f)
        } else {
            distance = WALL; a = (if (t == tx) z else x) * t + 0.5f; b = level
            color(24f, 27f, 34f)
        }
        val pixel = texel * t * t / distance // meters that a pixel covers, seen at a slant
        mix(44f, 51f, 65f, max(line(a, pixel), line(b, pixel)))
    }

    /** How much of a pixel, [pixel] meters wide, is covered by the line at the nearest whole meter. */
    private fun line(at: Float, pixel: Float): Float {
        val off = abs(at - round(at))
        return ((min(off + pixel / 2, LINE) - max(off - pixel / 2, -LINE)) / pixel).coerceIn(0f, 1f)
    }

    private fun smooth(at: Float): Float {
        val t = at.coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    /** Rounds up or down by chance, 0..1, so that slow changes between dark colors show no stripes. */
    private fun grain(x: Int, y: Int): Float {
        var h = x * 374761393 + y * 668265263
        h = (h xor (h ushr 13)) * 1274126177
        return ((h xor (h ushr 16)) and 0xffff) / 65536f
    }

    private fun pack(rounding: Float): Int {
        fun part(v: Float) = (v + rounding).toInt().coerceIn(0, 255)
        return (255 shl 24) or (part(red) shl 16) or (part(green) shl 8) or part(blue)
    }

    private companion object {
        const val STARS = 900
        const val WALL = 4.5f // meters from the middle
        const val ROOM_HEIGHT = 4f
        const val EYES = 1.6f // above the floor
        const val LINE = 0.015f // half the width of a line
    }
}
