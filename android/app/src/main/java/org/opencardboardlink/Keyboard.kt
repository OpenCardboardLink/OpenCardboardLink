package org.opencardboardlink

/** The keyboard for app windows, without Android dependencies, so it is unit tested. */

const val KEYBOARD_HEIGHT = 550 // the first 70 pixels hold messages, as on the bottom bar
/** Takes the place of the bottom bar, starting at the same height, so it never covers a window. */
val KEYBOARD_SHAPE = Curved(2.4f, 2.1f, -1.188f, 2.1f * KEYBOARD_HEIGHT / PANEL_WIDTH)

/** The browser's keyboard uses these too. */
val LETTER_ROWS = listOf("1234567890", "qwertyuiop", "asdfghjkl@", "zxcvbnm.-/")
private val SYMBOL_ROWS = listOf("1234567890", "!\"#$%&'()*", "+=_:;,?~|\\", "<>[]{}^`-/")

class Keyboard(
    private val type: (Char) -> Unit,
    private val delete: () -> Unit,
    private val enter: () -> Unit,
    private val hide: () -> Unit,
    /** Shift or the symbols changed what [keys] holds. */
    private val changed: () -> Unit,
) {
    private var shift = false
    private var symbols = false
    /** Always in the same order, so a highlight can stay in place when the keys change. */
    var keys = build()
        private set

    private fun build(): List<Tile> {
        val keys = ArrayList<Tile>()
        fun row(at: Int, vararg cells: Triple<String, Float, () -> Unit>, active: String = "") {
            var x = LEFT
            for ((label, units, run) in cells) {
                keys.add(Tile(x, TOP + at * PITCH, units * UNIT - GAP, PITCH - GAP, label,
                    kind = Tile.Kind.KEY, active = label == active, run = run))
                x += units * UNIT
            }
        }
        fun key(c: Char) = Triple(c.toString(), 1f) { type(c) }
        (if (symbols) SYMBOL_ROWS else LETTER_ROWS).forEachIndexed { i, line ->
            row(i, *line.map { key(if (shift && !symbols) it.uppercaseChar() else it) }.toTypedArray())
        }
        row(4,
            Triple("Shift", 1.4f) { shift = !shift; symbols = false; rebuild() },
            Triple(if (symbols) "abc" else "#+=", 1.2f) { symbols = !symbols; rebuild() },
            Triple(",", 0.8f) { type(',') },
            Triple("Space", 2.6f) { type(' ') },
            Triple("Delete", 1.5f, delete),
            Triple("Enter", 1.3f, enter),
            Triple("Hide", 1.2f, hide),
            active = if (shift && !symbols) "Shift" else "")
        return keys
    }

    private fun rebuild() { keys = build(); changed() }

    private companion object {
        const val LEFT = 24f
        const val TOP = 86f
        const val UNIT = 123.2f
        const val PITCH = 90f
        const val GAP = 10f
    }
}
