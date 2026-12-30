package org.opencardboardlink

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/*
 * What this phone measures, in the terms of OCL Protocol: +x right, +y up, -z forward, quaternions as x y z w that turn
 * device axes into the world's, and angular velocity around the world's axes. No Android dependencies.
 */

/**
 * The head for the PC, from the phone's rotation as [Tracker] has it. The device is what the viewer sees: its -z is forward.
 * Used by one thread only.
 */
class PcHead {
    /** x y z w */
    val rotation = floatArrayOf(0f, 0f, 0f, 1f)
    val spin = FloatArray(3)

    /**
     * [q] (w, x, y, z) turns the phone's axes into Android's z-up world, and [rates] are rad/s around the phone's axes.
     * [turn] is the display's rotation, as [Tracker.turn], and [yawOffset] the degrees to the right that count as ahead,
     * as in [VrRenderer].
     */
    fun set(q: DoubleArray, rates: DoubleArray, turn: Int, yawOffset: Float) {
        // The world is laid down first, so that Android's up (z) is y, and then turned left until "ahead" is ahead.
        val half = Math.toRadians(yawOffset / 2.0)
        val c = cos(half) * HALF
        val s = sin(half) * HALF
        // (0, sin, 0, cos) times (-HALF, 0, 0, HALF), as x y z w
        val ax = -c
        val ay = s
        val az = s
        val aw = c
        // times q
        val bw = aw * q[0] - ax * q[1] - ay * q[2] - az * q[3]
        val bx = aw * q[1] + ax * q[0] + ay * q[3] - az * q[2]
        val by = aw * q[2] - ax * q[3] + ay * q[0] + az * q[1]
        val bz = aw * q[3] + ax * q[2] - ay * q[1] + az * q[0]

        // The phone's axes are not the screen's: those are a quarter turn clockwise for each step of [turn].
        val roll = -Math.PI / 4 * turn
        val rw = cos(roll)
        val rz = sin(roll)
        rotation[0] = (bx * rw + by * rz).toFloat()
        rotation[1] = (by * rw - bx * rz).toFloat()
        rotation[2] = (bz * rw + bw * rz).toFloat()
        rotation[3] = (bw * rw - bz * rz).toFloat()

        // v + 2 u x (u x v + w v)
        val (x, y, z) = rates
        val ux = by * z - bz * y + bw * x
        val uy = bz * x - bx * z + bw * y
        val uz = bx * y - by * x + bw * z
        spin[0] = (x + 2 * (by * uz - bz * uy)).toFloat()
        spin[1] = (y + 2 * (bz * ux - bx * uz)).toFloat()
        spin[2] = (z + 2 * (bx * uy - by * ux)).toFloat()
    }

    private companion object { const val HALF = 0.7071067811865476 } // sin and cos of 45 degrees
}

/**
 * Two VR hands from the controllers that are connected to the phone, given by the tokens and lines of the helper, or by the
 * same tokens from Android input. A gamepad is both hands. It has no motion that reaches the app, so its hands point where the head
 * looks. A Joy-Con is one hand and points where its ray does. Each controller is held as in VR,
 * a Joy-Con upright and not sideways.
 *
 * Any thread. [send] gets each change, and must copy what it needs.
 */
class PcHands(private val clock: () -> Long, private val send: (HandPose) -> Unit) {
    private class Side(left: Boolean) {
        val pose = HandPose(left)
        val stick = FloatArray(2) // from an analog stick
        var pull = 0f // of an analog trigger
        var aimed = false // by a ray, and not by the head
        var yaw = 0f // of the ray, right is positive
        var pitch = 0f
        var roll = 0f // tilted to the right is positive
        var offset = 0f // from the ray's yaw to the world's
        var controller: String? = null // whose hand it is
    }

    private val sides = arrayOf(Side(true), Side(false))
    private val held = HashSet<String>()
    private val head = floatArrayOf(0f, 0f, 0f, 1f)
    private var menuSince = 0L // 0 while no menu button is held
    private var leave = false

    /**
     * A line from the helper. True if it was about a controller, so that nothing else should use it. Lines of other
     * kinds are not touched.
     */
    @Synchronized fun line(line: String): Boolean {
        val rest = line.drop(2)
        when (line.take(2)) {
            "B " -> press(rest)
            "U ", "U" -> release(rest)
            "R " -> if (rest == "0") release(DS_R2) else press(DS_R2)
            "G " -> if (rest == "0") release(DS_L2) else press(DS_L2)
            "P " -> {
                val parts = rest.split(" ", limit = 3)
                val x = parts[0].toFloatOrNull() ?: return true
                val y = parts.getOrNull(1)?.toFloatOrNull() ?: return true
                stick(false, x, y, parts.getOrNull(2) ?: GAMEPAD)
            }
            "Z " -> {
                val parts = rest.split(" ")
                if (parts.size == 1) lostRay(parts[0])
                else ray(parts[0], parts[1].toFloatOrNull() ?: return true, parts.getOrNull(2)?.toFloatOrNull() ?: return true,
                    parts.getOrNull(3)?.toFloatOrNull() ?: 0f)
            }
            else -> return false
        }
        return true
    }

    /** A button or direction, by its token. */
    @Synchronized fun press(token: String) {
        if (token.length > MAX_TOKEN || held.size >= MAX_HELD) return
        claim(token)
        held += token
        if (isHome(token)) leave = true
        update()
    }

    /** Its release, by the token with or without the value. Empty is everything. */
    @Synchronized fun release(name: String) {
        if (name.isEmpty()) {
            held.clear()
            for (side in sides) { side.stick.fill(0f); side.pull = 0f }
        } else held.removeAll { it == name || it.startsWith("$name:") }
        update()
    }

    /** An analog stick of a gamepad: right and down are positive, as Android has it. */
    @Synchronized fun stick(left: Boolean, x: Float, y: Float, controller: String = GAMEPAD) {
        if (!x.isFinite() || !y.isFinite()) return
        val side = sides[if (left) 0 else 1]
        if (x == side.stick[0] && y == side.stick[1]) return
        if (abs(x) > 0.2f || abs(y) > 0.2f) claim(controller) // one that rests is not in use
        side.stick[0] = x
        side.stick[1] = y
        update()
    }

    /** An analog trigger of a gamepad, 0 to 1. */
    @Synchronized fun trigger(left: Boolean, value: Float) {
        val side = sides[if (left) 0 else 1]
        if (!value.isFinite() || value == side.pull) return
        if (value > 0.2f) claim(GAMEPAD)
        side.pull = value
        update()
    }

    /** Where the head is now. The hands without a ray of their own follow it. */
    @Synchronized fun head(time: Long, rotation: FloatArray, spin: FloatArray) {
        rotation.copyInto(head)
        for (side in sides) if (side.pose.connected && !side.aimed) {
            follow(side)
            spin.copyInto(side.pose.spin)
            side.pose.time = time
            send(side.pose)
        }
    }

    /** Makes the rays point to a yaw of the world, in radians to the right: 0 is ahead after the view was recentered. */
    @Synchronized fun recenter(yaw: Float = 0f) {
        for (side in sides) if (side.aimed) { side.offset = yaw - side.yaw; aim(side); submit(side) }
    }

    /** All controllers are gone, or the PC is not shown any more. */
    @Synchronized fun clear() {
        held.clear()
        menuSince = 0
        leave = false
        for (side in sides) {
            side.stick.fill(0f)
            side.pull = 0f
            side.aimed = false
            side.controller = null
            if (side.pose.connected) { side.pose.connected = false; fill(side); submit(side) }
        }
    }

    /** Whether to go back to the phone's own VR: Home or PS was pressed, or a menu button held for a while. Once for each. */
    @Synchronized fun leaves(): Boolean {
        if (menuSince != 0L && clock() - menuSince > LEAVE_AFTER) { leave = true; menuSince = Long.MAX_VALUE }
        return leave.also { leave = false }
    }

    /** The controller that was used last has the hand. */
    private fun claim(token: String) {
        val name = nameOf(token)
        for ((i, side) in sides.withIndex()) {
            if (handOf(name) == 1 - i || side.controller == name) continue
            if (side.controller != null) {
                held.removeAll { nameOf(it) == side.controller && partOf(it)?.let { part -> part shr 8 == i } != false }
                side.stick.fill(0f)
                side.pull = 0f
            }
            side.controller = name
            side.aimed = false
            side.pose.connected = true
            side.pose.turned = true
            follow(side)
        }
    }

    private fun ray(name: String, yaw: Float, pitch: Float, roll: Float) {
        if (!(abs(yaw) <= 4f && abs(pitch) <= 2f && abs(roll) <= 4f)) return // also for NaN
        val hand = handOf(name)
        for ((i, side) in sides.withIndex()) {
            if (hand == 1 - i) continue
            // One that lies on the table takes no hand from a controller in use: it has to be pressed first.
            if (side.controller != null && side.controller != name) continue
            if (side.controller == null) claim(name)
            if (!side.aimed) side.offset = headYaw() - yaw // nothing tells where it points, so assume where the user looks
            side.aimed = true
            side.yaw = yaw
            side.pitch = pitch
            side.roll = roll
            aim(side)
            submit(side)
        }
    }

    private fun lostRay(name: String) {
        for (side in sides) if (side.controller == name && side.aimed) { side.aimed = false; follow(side); submit(side) }
    }

    private fun follow(side: Side) {
        head.copyInto(side.pose.rotation)
        side.pose.spin.fill(0f)
    }

    /** Turned to the yaw first, then up, then tilted. */
    private fun aim(side: Side) {
        val yaw = -(side.yaw + side.offset) / 2
        val up = side.pitch / 2
        val out = side.pose.rotation
        val x = cos(yaw) * sin(up)
        val y = sin(yaw) * cos(up)
        val z = -sin(yaw) * sin(up)
        val w = cos(yaw) * cos(up)
        val s = sin(-side.roll / 2) // around z, which is backwards
        val c = cos(side.roll / 2)
        out[0] = x * c + y * s
        out[1] = y * c - x * s
        out[2] = z * c + w * s
        out[3] = w * c - z * s
        side.pose.spin.fill(0f)
    }

    private fun headYaw(): Float {
        val (x, y, z, w) = head
        return atan2(-2 * (x * z + w * y), 1 - 2 * (x * x + y * y)) // of -z, to the right
    }

    private fun update() {
        var menu = false
        for (side in sides) if (side.pose.connected) {
            fill(side)
            if (side.pose.buttons and (HandPose.MENU or HandPose.SYSTEM) != 0) menu = true // a left Joy-Con may have only one
            submit(side)
        }
        if (!menu) menuSince = 0 else if (menuSince == 0L) menuSince = clock()
    }

    /** Buttons and sticks from what is held. */
    private fun fill(side: Side) {
        val hand = if (side.pose.left) 0 else 1
        var buttons = 0
        var x = 0
        var y = 0
        for (token in held) {
            val part = partOf(token) ?: continue
            if (part shr 8 != hand) continue
            when (val what = part and 0xff) {
                LEFT -> x--
                RIGHT -> x++
                UP -> y++
                DOWN -> y--
                else -> buttons = buttons or what
            }
        }
        val pose = side.pose
        pose.buttons = buttons or if (side.pull > 0.5f) HandPose.TRIGGER else 0
        // The directions are the same stick as the analog values, only coarser.
        // A stick at rest is not exactly 0.
        val analog = x == 0 && y == 0 || abs(side.stick[0]) > 0.2f || abs(side.stick[1]) > 0.2f
        pose.x = (if (analog) side.stick[0] else x.toFloat()).coerceIn(-1f, 1f)
        pose.y = (if (analog) 0f - side.stick[1] else y.toFloat()).coerceIn(-1f, 1f)
        if (!analog && x != 0 && y != 0) { pose.x *= DIAGONAL; pose.y *= DIAGONAL }
        pose.trigger = if (side.pull > 0f) side.pull.coerceAtMost(1f) else if (buttons and HandPose.TRIGGER != 0) 1f else 0f
        pose.grip = if (buttons and HandPose.GRIP != 0) 1f else 0f
    }

    private fun submit(side: Side) {
        side.pose.time = clock()
        send(side.pose)
    }

    companion object {
        private const val GAMEPAD = "" // the controller of tokens without a name
        private const val MAX_TOKEN = 120
        private const val MAX_HELD = 40
        private const val LEAVE_AFTER = 1_500_000_000L
        private const val DIAGONAL = 0.7071f
        private val DS_L2 = DualSense.token(DualSense.Button.L2)
        private val DS_R2 = DualSense.token(DualSense.Button.R2)

        // Directions of a stick, as numbers that no combination of buttons has
        private const val LEFT = 0x81
        private const val RIGHT = 0x82
        private const val UP = 0x83
        private const val DOWN = 0x84
        private const val R = 0x100 // the right hand

        private val DUALSENSE = mapOf(
            DualSense.Button.CROSS to (R or HandPose.A), DualSense.Button.CIRCLE to (R or HandPose.B),
            DualSense.Button.SQUARE to HandPose.A, DualSense.Button.TRIANGLE to HandPose.B,
            DualSense.Button.L1 to HandPose.GRIP, DualSense.Button.R1 to (R or HandPose.GRIP),
            DualSense.Button.L2 to HandPose.TRIGGER, DualSense.Button.R2 to (R or HandPose.TRIGGER),
            DualSense.Button.L3 to HandPose.STICK, DualSense.Button.R3 to (R or HandPose.STICK),
            DualSense.Button.CREATE to HandPose.SYSTEM, DualSense.Button.OPTIONS to HandPose.MENU,
            DualSense.Button.LEFT to LEFT, DualSense.Button.RIGHT to RIGHT, DualSense.Button.UP to UP, DualSense.Button.DOWN to DOWN,
        ).mapKeys { DualSense.token(it.key) }

        /** By Android's key codes: A, B, X, Y, L1, R1, L2, R2, stick clicks, Start, Select, D-pad. */
        private val KEYS = mapOf(
            96 to (R or HandPose.A), 97 to (R or HandPose.B), 99 to HandPose.A, 100 to HandPose.B,
            102 to HandPose.GRIP, 103 to (R or HandPose.GRIP), 104 to HandPose.TRIGGER, 105 to (R or HandPose.TRIGGER),
            106 to HandPose.STICK, 107 to (R or HandPose.STICK), 108 to HandPose.MENU, 109 to HandPose.SYSTEM,
            19 to UP, 20 to DOWN, 21 to LEFT, 22 to RIGHT,
        ).mapKeys { "k:${it.key}" } + mapOf("x:-1" to LEFT, "x:1" to RIGHT, "y:-1" to UP, "y:1" to DOWN,
            "ax:-1" to LEFT, "ax:1" to RIGHT, "ay:-1" to UP, "ay:1" to DOWN)

        // Nintendo's controllers by evdev code. Joy-Cons as linux/joycon/README.md has them on the PC. The kernel's generic driver and
        // its hid-nintendo use other codes, see JoyConButtons.
        private val GENERIC_LEFT = mapOf(305 to HandPose.A, 306 to HandPose.B, 304 to HandPose.MENU, 312 to HandPose.SYSTEM,
            317 to HandPose.SYSTEM, 314 to HandPose.STICK, 319 to HandPose.TRIGGER, 318 to HandPose.GRIP)
        private val GENERIC_RIGHT = mapOf(304 to HandPose.A, 306 to HandPose.B, 305 to HandPose.MENU, 313 to HandPose.SYSTEM,
            315 to HandPose.STICK, 319 to HandPose.TRIGGER, 318 to HandPose.GRIP).mapValues { R or it.value }
        private val GENERIC_PRO = mapOf(304 to (R or HandPose.A), 305 to (R or HandPose.B), 306 to HandPose.A, 307 to HandPose.B,
            308 to HandPose.GRIP, 309 to (R or HandPose.GRIP), 310 to HandPose.TRIGGER, 311 to (R or HandPose.TRIGGER),
            312 to HandPose.SYSTEM, 313 to HandPose.MENU, 314 to HandPose.STICK, 315 to (R or HandPose.STICK))
        private val DRIVER_LEFT = mapOf(545 to HandPose.A, 544 to HandPose.B, 546 to HandPose.MENU, 314 to HandPose.SYSTEM,
            309 to HandPose.SYSTEM, 317 to HandPose.STICK, 312 to HandPose.TRIGGER, 310 to HandPose.GRIP)
        private val DRIVER_RIGHT = mapOf(305 to HandPose.A, 304 to HandPose.B, 307 to HandPose.MENU, 315 to HandPose.SYSTEM,
            318 to HandPose.STICK, 313 to HandPose.TRIGGER, 311 to HandPose.GRIP).mapValues { R or it.value }
        private val DRIVER_PRO = mapOf(304 to (R or HandPose.A), 305 to (R or HandPose.B), 308 to HandPose.A, 307 to HandPose.B,
            310 to HandPose.GRIP, 311 to (R or HandPose.GRIP), 312 to HandPose.TRIGGER, 313 to (R or HandPose.TRIGGER),
            314 to HandPose.SYSTEM, 315 to HandPose.MENU, 317 to HandPose.STICK, 318 to (R or HandPose.STICK))

        /** "name:type:code:value" of the helper */
        private fun fields(token: String) = token.split(":").takeIf { it.size == 4 }

        /** The controller of a token. A name alone stays as it is. */
        private fun nameOf(token: String) = fields(token)?.get(0) ?: if (':' in token) GAMEPAD else token

        /** 0 or 1 for a Joy-Con's hand, -1 for a controller with both. */
        private fun handOf(name: String) = when {
            "Joy-Con" !in name -> -1
            "(L)" in name || "Left" in name -> 0
            "(R)" in name || "Right" in name -> 1
            else -> -1
        }

        /** The hand and what the token is on it, or null if it means nothing in VR. */
        private fun partOf(token: String): Int? {
            DUALSENSE[token]?.let { return it }
            KEYS[token]?.let { return it }
            val (name, type, number, value) = fields(token) ?: return null
            val code = number.toIntOrNull() ?: return null
            val hand = handOf(name)
            val driver = name.startsWith("Nintendo")
            if (type == "1") return when (hand) {
                0 -> if (driver) DRIVER_LEFT else GENERIC_LEFT
                1 -> if (driver) DRIVER_RIGHT else GENERIC_RIGHT
                else -> if (driver) DRIVER_PRO else GENERIC_PRO
            }[code]
            val sign = value.toIntOrNull()?.takeIf { it == 1 || it == -1 } ?: return null
            if (hand >= 0 && (code == 16 || code == 17)) {
                // The generic driver turns the stick for a Joy-Con that is held sideways. This turns it back.
                val upright = if (hand == 0) -sign else sign
                return hand * R or if (code == 16) (if (upright > 0) UP else DOWN) else (if (upright > 0) RIGHT else LEFT)
            }
            val side = if (code == 3 || code == 4) R else 0
            return when (code) {
                0, 3, 16 -> side or if (sign < 0) LEFT else RIGHT
                1, 4, 17 -> side or if (sign < 0) UP else DOWN
                else -> null
            }
        }

        private fun isHome(token: String): Boolean {
            if (token == "ds:PS" || token == "k:110" || token == "k:3") return true
            val (_, type, code) = fields(token) ?: return false
            return type == "1" && code == "316"
        }
    }
}
