package org.opencardboardlink

import kotlin.math.*

/** Moving through a custom home, without Android dependencies. Meters, y up and z backwards. */

/** What a teleport beam can hit: the triangles of a home, sorted by where they are so that only near ones are tried. */
class Ground(private val corners: FloatArray, private val walkable: BooleanArray) {
    class Hit(val x: Float, val y: Float, val z: Float, val stand: Boolean, internal val part: Float)

    private val cells = HashMap<Long, IntArray>() // the first number says how many follow
    private val everywhere = ArrayList<Int>() // too large for cells

    init {
        for (t in walkable.indices) {
            fun edge(axis: Int, pick: (Float, Float) -> Float) = pick(pick(corners[t * 9 + axis], corners[t * 9 + 3 + axis]), corners[t * 9 + 6 + axis])
            val x0 = cell(edge(0, ::min)); val x1 = cell(edge(0, ::max))
            val z0 = cell(edge(2, ::min)); val z1 = cell(edge(2, ::max))
            if ((x1 - x0 + 1L) * (z1 - z0 + 1L) > 400) { everywhere.add(t); continue }
            for (x in x0..x1) for (z in z0..z1) add(key(x, z), t)
        }
    }

    private fun cell(at: Float) = floor(at.coerceIn(-1e6f, 1e6f) / CELL).toInt()
    private fun key(x: Int, z: Int) = x.toLong() shl 32 or (z.toLong() and 0xffffffffL)

    private fun add(key: Long, t: Int) {
        var list = cells[key] ?: IntArray(8).also { cells[key] = it }
        if (list[0] + 1 == list.size) list = list.copyOf(list.size * 2).also { cells[key] = it }
        list[++list[0]] = t
    }

    /** The first thing on the short way from [a] to [b], or null. */
    fun hit(a: FloatArray, b: FloatArray): Hit? {
        var best: Hit? = null
        fun test(t: Int) { cross(t, a, b, best?.part ?: 1f)?.let { best = it } }
        for (x in cell(min(a[0], b[0]))..cell(max(a[0], b[0]))) for (z in cell(min(a[2], b[2]))..cell(max(a[2], b[2])))
            cells[key(x, z)]?.let { list -> for (i in 1..list[0]) test(list[i]) }
        for (t in everywhere) test(t)
        return best
    }

    private fun cross(t: Int, a: FloatArray, b: FloatArray, nearest: Float): Hit? {
        val i = t * 9
        val ex = corners[i + 3] - corners[i]; val ey = corners[i + 4] - corners[i + 1]; val ez = corners[i + 5] - corners[i + 2]
        val fx = corners[i + 6] - corners[i]; val fy = corners[i + 7] - corners[i + 1]; val fz = corners[i + 8] - corners[i + 2]
        val dx = b[0] - a[0]; val dy = b[1] - a[1]; val dz = b[2] - a[2]
        val px = dy * fz - dz * fy; val py = dz * fx - dx * fz; val pz = dx * fy - dy * fx
        val det = ex * px + ey * py + ez * pz
        if (abs(det) < 1e-9f) return null
        val sx = a[0] - corners[i]; val sy = a[1] - corners[i + 1]; val sz = a[2] - corners[i + 2]
        val u = (sx * px + sy * py + sz * pz) / det
        if (u < -EDGE || u > 1 + EDGE) return null
        val qx = sy * ez - sz * ey; val qy = sz * ex - sx * ez; val qz = sx * ey - sy * ex
        val v = (dx * qx + dy * qy + dz * qz) / det
        if (v < -EDGE || u + v > 1 + EDGE) return null
        val part = (fx * qx + fy * qy + fz * qz) / det
        if (part < 0 || part > nearest) return null
        // Level enough, and hit from above. Which side is its front does not matter, as models are often wrong about that.
        val nx = ey * fz - ez * fy; val ny = ez * fx - ex * fz; val nz = ex * fy - ey * fx
        val level = abs(ny) > 0.75f * sqrt(nx * nx + ny * ny + nz * nz)
        return Hit(a[0] + dx * part, a[1] + dy * part, a[2] + dz * part, walkable[t] && level && dy < 0, part)
    }

    private companion object {
        const val CELL = 2f
        const val EDGE = 1e-4f // so that nothing slips through between two triangles
    }
}

/** A teleport beam in the scene. Not changed after it was made. */
class Arc(
    /** x, y and z of each point, from the hand on. */
    val points: FloatArray,
    /** Whether it ends where one can stand. */
    val good: Boolean,
)

/**
 * Where the user is in a home. The scene, with the menus and hands, moves along: its middle is always at the user's eyes.
 * Main thread only.
 */
class Traveler(private val spec: HomeSpec, private val ground: Ground) {
    private var x = 0f
    private var y = 0f // of the feet
    private var z = 0f
    private var turn = 0f // of the scene in the home, to the right
    private var aimed: Ground.Hit? = null
    /** Whether a beam is shown. */
    var aiming = false
        private set

    init { restart() }

    /** Back to where the home begins. */
    fun restart() {
        val start = spec.start ?: floatArrayOf(0f, 0f, 0f)
        x = start[0]; y = start[1]; z = start[2]
        if (spec.start == null) { // on the floor, which may be higher or lower than the middle of the model
            var from = 1f
            while (from > -40f) {
                val hit = ground.hit(floatArrayOf(x, from, z), floatArrayOf(x, from - 1f, z))
                if (hit != null) { if (hit.stand) y = hit.y; break }
                from -= 1f
            }
        }
        turn = Math.toRadians(spec.turn.toDouble()).toFloat()
        cancel()
    }

    /** From the home to the scene, column by column. */
    fun matrix(): FloatArray {
        val c = cos(turn)
        val s = sin(turn)
        val eyes = y + spec.eyes
        // Turning to the right makes the home turn to the left.
        return floatArrayOf(c, 0f, -s, 0f, 0f, 1f, 0f, 0f, s, 0f, c, 0f, -(c * x + s * z), -eyes, s * x - c * z, 1f)
    }

    private fun toHome(v: FloatArray, place: Boolean): FloatArray {
        val c = cos(turn)
        val s = sin(turn)
        return floatArrayOf(c * v[0] - s * v[2] + if (place) x else 0f, v[1] + if (place) y + spec.eyes else 0f, s * v[0] + c * v[2] + if (place) z else 0f)
    }

    fun begin() { aiming = true; aimed = null }
    fun cancel() { aiming = false; aimed = null }

    /** Throws the beam from the [hand] in a [direction] of the scene, of length 1. */
    fun aim(hand: FloatArray, direction: FloatArray): Arc {
        val from = toHome(hand, true)
        val way = toHome(direction, false)
        val points = ArrayList<Float>()
        var before = from
        aimed = null
        for (i in 0..STEPS) {
            val t = i * STEP
            val now = FloatArray(3) { from[it] + way[it] * SPEED * t - if (it == 1) GRAVITY / 2 * t * t else 0f }
            // Hands may reach through a wall or table, and the beam still begins.
            val hit = if (i < 2) null else ground.hit(before, now)
            val sx = hand[0] + direction[0] * SPEED * t
            val sy = hand[1] + direction[1] * SPEED * t - GRAVITY / 2 * t * t
            val sz = hand[2] + direction[2] * SPEED * t
            if (hit == null) { points.add(sx); points.add(sy); points.add(sz); before = now; continue }
            val share = STEP * (1 - hit.part)
            val at = t - share
            points.add(hand[0] + direction[0] * SPEED * at)
            points.add(hit.y - y - spec.eyes)
            points.add(hand[2] + direction[2] * SPEED * at)
            // Room for a person: nothing at the height of the chest and head.
            if (hit.stand && ground.hit(floatArrayOf(hit.x, hit.y + 0.6f, hit.z), floatArrayOf(hit.x, hit.y + spec.eyes, hit.z)) == null) aimed = hit
            break
        }
        return Arc(points.toFloatArray(), aimed != null)
    }

    /** Goes to where the beam ends. False if one cannot stand there. */
    fun go(): Boolean {
        val to = aimed
        cancel()
        if (to == null) return false
        x = to.x; y = to.y; z = to.z
        return true
    }

    /** Turns by a fixed step to the right (1) or left (-1). */
    fun snap(sign: Int) { turn = wrap(turn + sign * SNAP) }

    private companion object {
        const val SPEED = 8.5f // meters per second
        const val GRAVITY = 9.8f
        const val STEP = 0.04f // seconds
        const val STEPS = 75
        val SNAP = (PI / 4).toFloat()
    }
}

/** A strip of 5 numbers per corner (x, y, z, u, v) along a beam, wide as seen from the eyes. Returns the number of corners. */
fun arcStrip(points: FloatArray, out: FloatArray): Int {
    val count = min(points.size / 3, out.size / 10)
    for (i in 0 until count) {
        val a = max(0, i - 1) * 3
        val b = min(count - 1, i + 1) * 3
        val at = i * 3
        val dx = points[b] - points[a]; val dy = points[b + 1] - points[a + 1]; val dz = points[b + 2] - points[a + 2]
        // Across both the beam and the line of sight.
        val ax = dy * points[at + 2] - dz * points[at + 1]
        val ay = dz * points[at] - dx * points[at + 2]
        val az = dx * points[at + 1] - dy * points[at]
        val length = sqrt(ax * ax + ay * ay + az * az).coerceAtLeast(1e-6f)
        val far = sqrt(points[at] * points[at] + points[at + 1] * points[at + 1] + points[at + 2] * points[at + 2])
        for (side in 0..1) {
            val half = (if (side == 0) 1 else -1) * (0.004f + far * 0.0015f) / length
            val o = (i * 2 + side) * 5
            out[o] = points[at] + ax * half; out[o + 1] = points[at + 1] + ay * half; out[o + 2] = points[at + 2] + az * half
            out[o + 3] = 0f; out[o + 4] = 0f
        }
    }
    return count * 2
}

/** The right Joy-Con's stick as the helper names it, held upright. */
object Travel {
    const val UP = 16
    const val SIDEWAYS = 17
    private val PUSH = Regex(".*\\(R\\):3:(16|17):(-?1)")

    /** The axis and the way of a push: up and right are positive. Null for everything else. */
    fun push(token: String): Pair<Int, Int>? = PUSH.matchEntire(token)?.destructured?.let { (axis, sign) -> axis.toInt() to sign.toInt() }

    /** Whether a released button or axis is up and down. */
    fun released(name: String) = name.endsWith("(R):3:16")
}
