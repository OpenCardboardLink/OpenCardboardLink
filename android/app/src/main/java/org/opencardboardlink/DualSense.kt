package org.opencardboardlink

/**
 * DualSense (PS5) mapping. No Android dependencies, so the app and the helper share it and it is unit tested.
 * Numbers are Linux evdev codes. They differ between the hid-playstation driver and the older hid-generic one.
 */
object DualSense {
    const val VENDOR = 0x054c
    private val PRODUCTS = setOf(0x0ce6, 0x0df2) // DualSense, DualSense Edge
    private const val PREFIX = "ds:"

    enum class Button(val action: Action?) {
        UP(Action.UP), DOWN(Action.DOWN), LEFT(Action.LEFT), RIGHT(Action.RIGHT),
        CROSS(Action.SELECT), CIRCLE(Action.BACK), SQUARE(null), TRIANGLE(Action.ROTATE),
        L1(null), R1(null), L2(null), R2(null), L3(null), R3(null),
        CREATE(null), OPTIONS(Action.HOME), PS(Action.HOME), // Android may keep PS for itself
    }

    private val playstation = mapOf(
        304 to Button.CROSS, 305 to Button.CIRCLE, 307 to Button.TRIANGLE, 308 to Button.SQUARE,
        310 to Button.L1, 311 to Button.R1, 312 to Button.L2, 313 to Button.R2, 314 to Button.CREATE,
        315 to Button.OPTIONS, 316 to Button.PS, 317 to Button.L3, 318 to Button.R3,
    )
    private val generic = mapOf(
        304 to Button.SQUARE, 305 to Button.CROSS, 306 to Button.CIRCLE, 307 to Button.TRIANGLE,
        308 to Button.L1, 309 to Button.R1, 310 to Button.L2, 311 to Button.R2, 312 to Button.CREATE,
        313 to Button.OPTIONS, 314 to Button.L3, 315 to Button.R3, 316 to Button.PS,
    )

    fun matches(vendor: Int, product: Int) = vendor == VENDOR && product in PRODUCTS

    fun button(code: Int, genericDriver: Boolean): Button? = (if (genericDriver) generic else playstation)[code]

    /** Evdev axis codes of the right stick: horizontal, vertical. */
    fun rightStick(genericDriver: Boolean): Pair<Int, Int> = if (genericDriver) 2 to 5 else 3 to 4

    /** Controller-independent name used for bindings, the same with and without the helper. */
    fun token(button: Button) = PREFIX + button.name

    fun defaultAction(token: String): Action? =
        Button.values().firstOrNull { token(it) == token }?.action

    /** Button for an axis direction (-1 or 1); null when centered. */
    fun direction(horizontal: Boolean, sign: Int): Button? = when {
        sign == 0 -> null
        horizontal -> if (sign < 0) Button.LEFT else Button.RIGHT
        else -> if (sign < 0) Button.UP else Button.DOWN
    }

    /** Stick position (-1..1) to -1, 0 or 1. Hysteresis stops a stick near the edge from repeating. */
    fun stick(previous: Int, value: Float): Int = when {
        value > 0.6f -> 1
        value < -0.6f -> -1
        value * previous > 0.3f -> previous
        else -> 0
    }

    /** Horizontal size of the touchpad, in the units its driver reports. */
    const val TOUCHPAD_WIDTH = 1920f

    /**
     * Touchpads in `getevent -pil` output. Only the hid-playstation driver has one: with hid-generic the
     * controller never sends touches.
     */
    fun parseTouchpads(getevent: String): List<String> = getevent.split("add device").mapNotNull { block ->
        fun id(name: String) = Regex("$name\\s+([0-9a-f]{4})").find(block)?.groupValues?.get(1)?.toInt(16)
        val path = Regex("/dev/input/event\\d+").find(block)?.value
        path.takeIf { matches(id("vendor") ?: -1, id("product") ?: -1) && "BTN_TOUCH" in block && "ABS_HAT0X" !in block }
    }

    /** Turns touchpad evdev events into sideways swipes, as fractions of the touchpad's width. */
    class Swipe {
        private var last: Int? = null
        /** BTN_TOUCH comes before the position in each report, so a new touch never counts as a move. */
        fun event(type: Int, code: Int, value: Int): Float? {
            if (type == 1 && code == 330) last = null // BTN_TOUCH
            if (type != 3 || code != 0) return null // ABS_X
            val from = last
            last = value
            return if (from == null) null else (value - from) / TOUCHPAD_WIDTH
        }
    }

    class Device(val path: String, val genericDriver: Boolean)

    /** DualSense gamepads in `getevent -pil` output. Its touchpad and motion sensor devices are skipped. */
    fun parseDevices(getevent: String): List<Device> = getevent.split("add device").mapNotNull { block ->
        fun id(name: String) = Regex("$name\\s+([0-9a-f]{4})").find(block)?.groupValues?.get(1)?.toInt(16)
        val path = Regex("/dev/input/event\\d+").find(block)?.value ?: return@mapNotNull null
        if (!matches(id("vendor") ?: -1, id("product") ?: -1) || "ABS_HAT0X" !in block) return@mapNotNull null
        Device(path, Regex("\\bBTN_C\\b").containsMatchIn(block)) // only hid-generic reports BTN_C
    }
}
