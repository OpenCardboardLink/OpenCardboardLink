package org.opencardboardlink

enum class Action { UP, DOWN, LEFT, RIGHT, SELECT, BACK, HOME, ROTATE }

/** Stick and D-pad tokens from controllers without a preset, such as Joy-Cons. No Android dependencies. */
object Sticks {
    /** [analog] is false with the hid-generic driver, which reports the stick as a hat. */
    class Device(val path: String, val name: String, val analog: Boolean)

    /** Joy-Cons and Pro Controllers in `getevent -pil` output, without their motion sensor devices. */
    fun parseDevices(getevent: String): List<Device> = getevent.split("add device").mapNotNull { block ->
        val path = Regex("/dev/input/event\\d+").find(block)?.value ?: return@mapNotNull null
        val name = Regex("name:\\s*\"(.*)\"").find(block)?.groupValues?.get(1) ?: return@mapNotNull null
        if (("Joy-Con" !in name && "Pro Controller" !in name) || "IMU" in name) return@mapNotNull null
        Device(path, name, Regex("ABS_R?X\\s*:.*min -32767").containsMatchIn(block))
    }

    /** hid-nintendo sticks report -32767..32767 on evdev axes 0, 1 (left) and 3, 4 (right). */
    val AXES = setOf(0, 1, 3, 4)
    const val RANGE = 32767f

    /**
     * -1 or 1 for a sideways stick or D-pad token, otherwise 0. From the helper: "name:3:axis:sign" with
     * evdev axis 0, 3 or 16 (hat). From Android input: "x:sign" (hat) or "ax:sign" (stick).
     */
    fun sideways(token: String): Int {
        val match = Regex("(?:.*:3:(?:0|3|16)|a?x):(-?1)").matchEntire(token) ?: return 0
        return match.groupValues[1].toInt()
    }
}
