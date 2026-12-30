package org.opencardboardlink

enum class Action {
    UP, DOWN, LEFT, RIGHT, SELECT, BACK, HOME, ROTATE;
    val label get() = name.lowercase().replaceFirstChar { it.uppercase() }
}

/** Whether a released button or axis, given by its token with or without the value, is that of a press. "" is all. */
private fun isOf(token: String, name: String) =
    name.isEmpty() || token.startsWith(name) && (token.length == name.length || token[name.length] == ':')

/** Stick and D-pad tokens from controllers without a preset, such as Joy-Cons. No Android dependencies. */
object Sticks {
    /** Evdev axes of the sticks of Joy-Cons and Pro Controllers: 0, 1 (left) and 3, 4 (right). */
    val AXES = setOf(0, 1, 3, 4)

    /**
     * -1 or 1 for a sideways stick or D-pad token, otherwise 0. From the helper: "name:3:axis:sign" with
     * evdev axis 0, 3 or 16 (hat). From Android input: "x:sign" (hat) or "ax:sign" (stick).
     */
    fun sideways(token: String): Int {
        val match = Regex("(?:.*:3:(?:0|3|16)|a?x):(-?1)").matchEntire(token) ?: return 0
        return match.groupValues[1].toInt()
    }

    /** The stick or D-pad that a direction token is from, and whether it is sideways, or null for a button. */
    fun source(token: String): Pair<String, Boolean>? {
        if (token.startsWith("ds:")) return when (DualSense.defaultAction(token)) { // its D-pad and stick look the same
            Action.LEFT, Action.RIGHT -> "ds" to true
            Action.UP, Action.DOWN -> "ds" to false
            else -> null
        }
        val match = Regex("(?:(.*):3:(\\d+)|(a?)([xy])):-?1").matchEntire(token) ?: return null
        val (name, axis, stick, letter) = match.destructured
        if (letter.isNotEmpty()) return stick to (letter == "x")
        return when (axis) {
            "0", "1" -> "$name:0" to (axis == "0")
            "3", "4" -> "$name:3" to (axis == "3")
            "16", "17" -> "$name:16" to (axis == "16")
            else -> null
        }
    }

    /**
     * Whether a button without an action of its own recenters. With the generic driver these are the stick clicks of
     * Joy-Cons and Pro Controllers, and with hid-nintendo their Minus and Plus.
     */
    fun recenters(token: String) = token.endsWith(":1:314:1") || token.endsWith(":1:315:1")

    /**
     * Whether the right stick of the controller called [name] in tokens may drive the pointer: not before a layout
     * is made, and not if the user chose that stick for something in the [saved] layout, as with a single Joy-Con (R).
     */
    fun drivesPointer(name: String, saved: Set<String>) =
        saved.isNotEmpty() && saved.none { it.startsWith("$name:3:3:") || it.startsWith("$name:3:4:") }
}

/**
 * What [LayoutMaker] made of a press. SAME: it belongs to a stick push that already counted. USED: that button has an
 * action already. NEXT: on to the next action.
 */
enum class Made { SAME, USED, NEXT, DONE }

/**
 * Asks for a button for each action in turn. Nothing is saved before [layout] is complete, so stopping halfway keeps the
 * layout from before. The actions that the menus need always get a button of their own. Main thread only.
 */
class LayoutMaker {
    private val made = LinkedHashMap<String, Action>()
    private val pushed = HashMap<String, String>() // the token that counted, by the stick or D-pad that is still held
    private var repeated = "" // the used button that was pressed last in this step
    private var step = 0
    val number get() = step + 1
    val action get() = Action.values()[step]
    /** Whether [action] can be left out, by pressing a button that is used already twice. */
    val optional get() = action !in NEEDED
    /** By token. */
    val layout: Map<String, Action> get() = made

    fun press(token: String): Made {
        if (!hold(token)) return Made.SAME
        if (token in made) {
            if (!optional || repeated != token) { repeated = token; return Made.USED }
        } else made[token] = action
        repeated = ""
        if (step == Action.values().size - 1) return Made.DONE
        step++
        return Made.NEXT
    }

    /** Notes a direction as held. False if its stick is held to another side already, as in a push that is not straight. */
    fun hold(token: String): Boolean {
        val (stick, sideways) = Sticks.source(token) ?: return true
        val first = pushed[stick]
        if (first != null && Sticks.source(first)?.second != sideways) return false
        pushed[stick] = token
        return true
    }

    /** A button or axis was released, as in [Steering.release]. */
    fun release(name: String) { pushed.values.removeAll { isOf(it, name) } }

    companion object {
        private val NEEDED = setOf(Action.UP, Action.DOWN, Action.LEFT, Action.RIGHT, Action.SELECT)

        /** Whether a saved layout, given by its actions' names, can reach everything. Older versions saved unfinished ones. */
        fun usable(saved: Collection<*>) = NEEDED.all { it.name in saved }
    }
}

/**
 * A controller for the helper to read: a Joy-Con, a Pro Controller or a gamepad, but not a DualSense.
 *
 * @param name the start of its tokens, or null for the tokens that Android input gives, so that a layout made
 *     without the helper keeps working with it
 * @param ranges lowest and highest value of the stick axes, by evdev code
 * @param rightX the right stick's horizontal axis, or -1
 */
class Pad(val path: String, val name: String?, val ranges: Map<Int, IntRange>, val rightX: Int, val rightY: Int) {
    companion object {
        private val CODES = mapOf("ABS_X" to 0, "ABS_Y" to 1, "ABS_Z" to 2, "ABS_RX" to 3, "ABS_RY" to 4, "ABS_RZ" to 5)
        private val AXIS = Regex("\\b(ABS_R?[XYZ])\\s*:\\s*value -?\\d+, min (-?\\d+), max (-?\\d+)")
        private val BUTTONS = Regex("\\bBTN_(GAMEPAD|SOUTH|A|JOYSTICK|TRIGGER)\\b")

        /** Controllers in `getevent -pil` output, without touchpads and motion sensors. */
        fun parse(getevent: String): List<Pad> = getevent.split("add device").mapNotNull { block ->
            fun id(name: String) = Regex("$name\\s+([0-9a-f]{4})").find(block)?.groupValues?.get(1)?.toInt(16) ?: -1
            val path = Regex("/dev/input/event\\d+").find(block)?.value ?: return@mapNotNull null
            var name = Regex("name:\\s*\"(.*)\"").find(block)?.groupValues?.get(1) ?: return@mapNotNull null
            // Android may not know the name of a Bluetooth device, and then calls it something else.
            if ("Joy-Con" !in name && "Pro Controller" !in name && BUTTONS.containsMatchIn(block)) when (JoyCon.of(id("vendor"), id("product"))) {
                JoyCon.LEFT -> name = "Joy-Con (L)"
                JoyCon.RIGHT -> name = "Joy-Con (R)"
                JoyCon.PRO -> name = "Pro Controller"
                null -> {}
            }
            val axes = HashMap<Int, IntRange>()
            for (match in AXIS.findAll(block)) {
                val low = match.groupValues[2].toIntOrNull() ?: continue
                val high = match.groupValues[3].toIntOrNull() ?: continue
                if (low < high) axes[CODES.getValue(match.groupValues[1])] = low..high
            }
            val pro = "Pro Controller" in name
            if (pro || "Joy-Con" in name) {
                if ("IMU" in name) return@mapNotNull null
                // With hid-generic a Joy-Con reports its stick as a hat, and sends filler on these axes.
                val sticks = axes.filter { it.key in Sticks.AXES && (pro || it.value.first < 0) }
                val right = 3 in sticks && 4 in sticks
                return@mapNotNull Pad(path, name.replace(' ', '_'), sticks, if (right) 3 else -1, if (right) 4 else -1)
            }
            if (DualSense.matches(id("vendor"), id("product")) || !BUTTONS.containsMatchIn(block) ||
                "BTN_TOUCH" in block || "BTN_TOOL" in block || (0 !in axes && "ABS_HAT0X" !in block)) return@mapNotNull null
            // Drivers put the right stick on Z and RZ or on RX and RY, and may put triggers on the other two. Triggers
            // mostly have another range than the left stick. If not, the stick is on Z and RZ, as on a DualShock 4.
            val right = listOf(2 to 5, 3 to 4).firstOrNull { (x, y) -> 0 in axes && axes[x] == axes[0] && axes[y] == axes[0] }
            Pad(path, null, axes, right?.first ?: -1, right?.second ?: -1)
        }

        /** Android's key code for an evdev button, as in its Generic.kl, or null. */
        fun keyCode(button: Int): Int? = when (button) {
            in 304..309 -> button - 304 + 96 // A, B, C, X, Y, Z
            in 310..313 -> button - 310 + 102 // L1, R1, L2, R2
            314 -> 109 // Select
            315 -> 108 // Start
            316 -> 110 // Mode
            317, 318 -> button - 317 + 106 // stick clicks
            in 288..303 -> button - 288 + 188 // numbered buttons of simple gamepads
            in 544..547 -> button - 544 + 19 // D-pad: up, down, left, right
            158 -> 4 // Back
            172 -> 3 // Home
            else -> null
        }
    }
}

/** Turns the evdev events of a [pad] into lines for the app. Not thread safe. */
class PadReader(private val pad: Pad) {
    private val signs = IntArray(18) // by axis: -1, 0 or 1
    private var x = 0f
    private var y = 0f

    /**
     * The line to send, two lines separated by a line break, or null. A press is "B token". Its release is "U" and
     * the token without its value. The right stick gives directions, where they can be bound, and "P x y name".
     */
    fun event(type: Int, code: Int, value: Int): String? {
        if (type == 1) return if (value in 0..1) button(code, value == 1) else null
        if (type != 3) return null
        if (code == 16 || code == 17) return direction(code, value.coerceIn(-1, 1))
        val range = pad.ranges[code] ?: return null
        val low = range.first.toFloat()
        val position = ((value - low) / (range.last - low) * 2 - 1).coerceIn(-1f, 1f)
        val turned = if (pad.name != null || code < 2) direction(code, DualSense.stick(signs[code], position)) else null
        val pointed = if (code == pad.rightX || code == pad.rightY) point(code == pad.rightX, position) else null
        return if (turned != null && pointed != null) "$turned\n$pointed" else turned ?: pointed
    }

    private fun button(code: Int, down: Boolean): String? {
        if (pad.name != null) return if (down) "B ${pad.name}:1:$code:1" else "U ${pad.name}:1:$code"
        val key = Pad.keyCode(code) ?: return null
        return if (down) "B k:$key" else "U k:$key"
    }

    private fun direction(code: Int, sign: Int): String? {
        if (sign == signs[code]) return null
        signs[code] = sign
        val axis = if (pad.name != null) "${pad.name}:3:$code" else when (code) { 0 -> "ax"; 1 -> "ay"; 16 -> "x"; else -> "y" }
        return if (sign == 0) "U $axis" else "B $axis:$sign"
    }

    private fun point(horizontal: Boolean, position: Float): String? {
        // Steps keep a resting stick quiet, and the middle is exactly 0 so that the pointer stops.
        val step = if (Math.abs(position) < 0.1f) 0f else Math.round(position * 100) / 100f
        if (step == if (horizontal) x else y) return null
        if (horizontal) x = step else y = step
        return if (pad.name != null) "P $x $y ${pad.name}" else "P $x $y"
    }
}

/** What [Steering] made of a press. NO means that the press keeps its usual meaning. */
enum class Steered { NO, DIRECTION, TOUCH, DROP }

/**
 * Lets the direction buttons do what a DualSense does with its right stick, R2 and L2: drive the pointer while
 * that is switched on, with Select as the finger, or move a window until Select or Back drops it.
 * Used where there is something to point at: over app windows and in the browser. Main thread only.
 */
class Steering {
    /** The user's switch. It stays on until switched off. */
    var pointer = false
        set(on) { field = on; stop() }
    /** A window was picked up with its Move button. */
    var moving = false
        private set
    /** Position of a stick that would move the pointer in the same way: right and down are positive. */
    var x = 0f
        private set
    var y = 0f
        private set
    private val across = Hold()
    private val along = Hold()
    private var finger: String? = null // the token that touches

    fun grab() { stop(); moving = true }

    /** Lets go of everything, such as when another page opens. The pointer stays switched on. */
    fun stop() {
        moving = false
        finger = null
        across.end()
        along.end()
    }

    /** [aiming] is while a controller's ray points at something, which Select then touches. */
    fun press(action: Action, token: String, aiming: Boolean = false): Steered {
        if (!pointer && !moving && !(aiming && action == Action.SELECT)) return Steered.NO
        when (action) {
            Action.LEFT -> across.press(-1, token)
            Action.RIGHT -> across.press(1, token)
            Action.UP -> along.press(-1, token)
            Action.DOWN -> along.press(1, token)
            Action.SELECT, Action.BACK -> {
                if (moving) { stop(); return Steered.DROP }
                if (action == Action.BACK) return Steered.NO
                finger = token
                return Steered.TOUCH
            }
            else -> return Steered.NO
        }
        return Steered.DIRECTION
    }

    /**
     * A button or axis was released: its token, with or without the value. Empty if unknown or if a controller
     * dropped out, which releases everything. Returns whether a touch ends.
     */
    fun release(name: String): Boolean {
        across.release(name)
        along.release(name)
        if (finger?.let { isOf(it, name) } != true) return false
        finger = null
        return true
    }

    /** Call once per frame. Returns whether [x] and [y] are in use, once more after they return to 0. */
    fun update(seconds: Float): Boolean {
        val was = x != 0f || y != 0f
        across.update(seconds)
        along.update(seconds)
        val part = if (across.sign != 0 && along.sign != 0) 0.7071f else 1f // no faster diagonally
        x = across.position * part
        y = along.position * part
        return was || x != 0f || y != 0f
    }

    /** One held direction and its opposite. The last one pressed counts. */
    private class Hold {
        var sign = 0
            private set
        private var token = ""
        private var time = 0f
        private var released = false
        /** Starts slow, for aiming, and speeds up. */
        val position get() = sign * (START + (1 - START) * (time / RAMP).coerceAtMost(1f))

        fun press(to: Int, by: String) { sign = to; token = by; time = 0f; released = false }

        fun release(name: String) { if (isOf(token, name)) released = true }

        fun end() { sign = 0 }

        fun update(seconds: Float) {
            // A short tap still moves a little, and a release that never arrives does not move things forever.
            if (released && time >= SHORTEST || time >= LONGEST) sign = 0 else time += seconds
        }
    }

    private companion object {
        const val START = 0.5f
        const val RAMP = 0.9f // seconds
        const val SHORTEST = 0.05f
        const val LONGEST = 12f // enough to go all the way around
    }
}
