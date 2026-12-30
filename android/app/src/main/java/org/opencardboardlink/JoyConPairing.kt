package org.opencardboardlink

/**
 * Keeps Android 6 from slowing Joy-Cons down. After 30 quiet seconds it puts a controller's link in a power saving mode, in
 * which the controller may answer as rarely as twice a second (sniff subrating, 500 ms). Later versions make an exception for
 * Nintendo's controllers. Here the same is done in what Bluetooth has saved about the paired controller. No Android dependencies.
 */
object JoyConPairing {
    /** Where Bluetooth keeps its pairings. It reads this when it starts, and writes it while it runs. */
    const val FILE = "/data/misc/bluedroid/bt_config.conf"

    /**
     * Whether the phone is one on which the fix is known to work, a Galaxy Note 4 with Android 6, so that it needs no
     * question. [model] is such as SM-N910F; SM-N916 is the Korean one with faster LTE.
     */
    fun automatic(sdk: Int, model: String) = sdk == 23 && Regex("SM-N91(0|6).*").matches(model.uppercase(java.util.Locale.ROOT))

    /** Whether the saved pairings [text] have one of Nintendo's controllers that is not fixed. */
    fun needed(text: String) = fixed(text).let { it != null && it != text }

    private const val LATENCY = "HidSSRMaxLatency"

    /**
     * The saved pairings [text] with that power saving off (0: Bluetooth never asks for it) for all of Nintendo's controllers, or
     * null if it has none. Everything else stays as it is.
     */
    fun fixed(text: String): String? {
        var found = false
        // Each section is a device: its address in brackets, then lines of "key = value".
        val sections = text.split(Regex("(?m)^(?=\\[)"))
        val result = sections.joinToString("") { section ->
            val lines = section.split("\n")
            fun value(line: String, key: String) = line.substringBefore('=', "").trim() == key
            val name = lines.firstOrNull { value(it, "Name") }?.substringAfter('=')?.trim()
            // Without the mask it has not connected as a controller yet, and Bluetooth would not read the rest.
            val mask = lines.indexOfFirst { value(it, "HidAttrMask") }
            if (JoyCon.named(name) == null || mask < 0) return@joinToString section
            found = true
            val at = lines.indexOfFirst { value(it, LATENCY) }
            val new = "$LATENCY = 0"
            (if (at >= 0) lines.mapIndexed { i, line -> if (i == at) new else line }
            else lines.take(mask + 1) + new + lines.drop(mask + 1)).joinToString("\n")
        }
        return if (found) result else null
    }
}
