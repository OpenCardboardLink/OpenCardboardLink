package org.opencardboardlink

/** What popups and notifications show in VR, without Android dependencies, so it is unit tested. */

const val POPUP_WIDTH = 1000
const val POPUP_HEIGHT = 640
/** In front of the app windows, over the bottom bar. Turned to where the user looked when it came up. */
val POPUP_SHAPE = Curved(2f, 1.5f, 0.1f, 1.5f * POPUP_HEIGHT / POPUP_WIDTH)
/** How much higher a notification is, to leave the middle of the view free. */
const val NOTICE_RAISE = 0.55f

const val POPUP_LINE = 44f
const val POPUP_TITLE = 84f
private const val POPUP_LINES = 6
private const val POPUP_LINE_LENGTH = 52
private const val POPUP_BUTTONS = 6 // two columns
private const val BUTTON_PITCH = 80f
private const val EDGE = 28f

/** A part of a window on the phone's screen, as Android describes it to accessibility services. */
class Element(
    val text: String, val clickable: Boolean = false, val checked: Boolean = false,
    val children: List<Element> = emptyList(), val click: () -> Unit = {},
)

class Choice(val label: String, val run: () -> Unit)

/** The text and buttons of a window or notification. */
class Card(val lines: List<String>, val choices: List<Choice>) {
    val empty get() = lines.isEmpty() && choices.isEmpty()
    fun same(other: Card) = lines == other.lines && choices.map { it.label } == other.choices.map { it.label }
}

object Alerts {
    /** Reads a window. A clickable part becomes a button, unless other clickable parts are in it. */
    fun read(root: Element): Card {
        val lines = ArrayList<String>()
        val choices = ArrayList<Choice>()
        fun visit(part: Element) {
            if (part.clickable && part.children.none(::hasButton)) {
                val label = words(part).joinToString(" ")
                if (label.isNotEmpty()) choices.add(Choice(if (isChecked(part)) "✓ $label" else label, part.click))
                return
            }
            if (part.text.isNotBlank()) lines.add(part.text.trim())
            part.children.forEach(::visit)
        }
        visit(root)
        return Card(lines, choices)
    }

    private fun hasButton(part: Element): Boolean = part.clickable || part.children.any(::hasButton)
    private fun isChecked(part: Element): Boolean = part.checked || part.children.any(::isChecked)
    private fun words(part: Element): List<String> =
        listOf(part.text.trim()).filter { it.isNotEmpty() } + part.children.flatMap(::words)

    /**
     * Whether a window on the phone's screen belongs in VR.
     *
     * @param focused whether it takes the keys. The status and navigation bars of the system do not.
     * @param managed apps that have a VR window or are getting one
     */
    fun wanted(pkg: String, app: Boolean, focused: Boolean, vr: String, homes: Set<String>, managed: Set<String>) =
        pkg != vr && pkg !in homes && !(app && pkg in managed) && (pkg != SYSTEM_UI || focused)

    private const val SYSTEM_UI = "com.android.systemui"

    /** Breaks text into lines of at most [length] characters. The last one ends in an ellipsis if there is more. */
    fun wrap(text: String, length: Int, lines: Int): List<String> {
        val all = ArrayList<String>()
        for (paragraph in text.lines()) {
            var line = ""
            for (word in paragraph.split(' ', '\t').filter { it.isNotEmpty() }.flatMap { it.chunked(length) }) {
                if (line.isEmpty()) line = word
                else if (line.length + 1 + word.length <= length) line += " $word"
                else { all.add(line); line = word }
                if (all.size > lines) break
            }
            if (line.isNotEmpty()) all.add(line)
            if (all.size > lines) break
        }
        return if (all.size <= lines) all else all.take(lines - 1) + (all[lines - 1].take(length - 1) + "…")
    }

    /**
     * Whether a notification comes up in front of the user. Otherwise it is only listed.
     *
     * @param urgent it asks for the whole screen, as calls and alarms do
     * @param quiet Android's Do Not Disturb hides it
     * @param important it is not one of those that Android shows without a sound or popup
     * @param changed the user has not seen this text of it
     * @param once its app asked not to alert about updates
     */
    fun comesUp(urgent: Boolean, quiet: Boolean, important: Boolean, ongoing: Boolean, update: Boolean, changed: Boolean, once: Boolean) =
        !quiet && (!update || changed && !once) && (urgent || important && !ongoing)

    /** A colon-separated list of services in Android's settings with one added or removed. Null if it had or lacked it. */
    fun edit(setting: String, service: String, add: Boolean): String? {
        fun full(name: String) = name.substringBefore('/') + "/" +
            name.substringAfter('/').let { if (it.startsWith(".")) name.substringBefore('/') + it else it }
        val all = setting.trim().takeIf { it != "null" }.orEmpty().split(":").filter { it.isNotEmpty() }
        if (all.any { full(it) == full(service) } == add) return null
        return (if (add) all + service else all.filter { full(it) != full(service) }).joinToString(":")
    }
}

/** A popup laid out on its panel. It stands on the panel's bottom edge, so its height depends on its content. */
class PopupLayout(val lines: List<String>, val tiles: List<Tile>, val top: Float) {
    companion object {
        /** A dialog: buttons in two columns, a page at a time. */
        fun dialog(card: Card, page: Int, turn: () -> Unit, close: Tile): PopupLayout {
            val paged = card.choices.size > POPUP_BUTTONS
            val perPage = if (paged) POPUP_BUTTONS - 1 else POPUP_BUTTONS
            val pages = maxOf(1, (card.choices.size + perPage - 1) / perPage)
            val shown = card.choices.drop(page % pages * perPage).take(perPage) + (if (paged) listOf(Choice("More…", turn)) else emptyList())
            return build(card.lines.joinToString("\n"), shown, 2, close)
        }

        /** A notification: its buttons in one row. */
        fun notice(text: String, choices: List<Choice>, close: Tile) = build(text, choices.take(4), 4, close)

        private fun build(text: String, choices: List<Choice>, columns: Int, close: Tile): PopupLayout {
            val rows = (choices.size + columns - 1) / columns
            val lines = Alerts.wrap(text, POPUP_LINE_LENGTH, POPUP_LINES)
            val height = POPUP_TITLE + lines.size * POPUP_LINE + 24f + rows * BUTTON_PITCH + 12f
            val top = POPUP_HEIGHT - height
            val width = (POPUP_WIDTH - 2 * EDGE + GAP) / columns
            val first = top + height - 12f - rows * BUTTON_PITCH
            val tiles = choices.mapIndexed { i, choice ->
                Tile(EDGE + i % columns * width, first + i / columns * BUTTON_PITCH, width - GAP, BUTTON_PITCH - GAP,
                    choice.label, kind = Tile.Kind.BUTTON, run = choice.run)
            }
            return PopupLayout(lines, tiles + close.at(POPUP_WIDTH - 84f, top + 10f), top)
        }

        private fun Tile.at(newX: Float, newY: Float) = Tile(newX, newY, w, h, label, icon, kind, active, run)
        private const val GAP = 12f
    }

    /** This layout with the tiles of an [old] one if they are alike, so that a highlight or a gaze on them is kept. */
    fun keeping(old: PopupLayout?) =
        if (old != null && old.top == top && old.tiles.map { it.label } == tiles.map { it.label }) PopupLayout(lines, old.tiles, top) else this

    /** The button at a position, given as fractions of the panel. */
    fun tileAt(u: Float, v: Float) = tiles.firstOrNull { it.contains(u * POPUP_WIDTH, v * POPUP_HEIGHT) }
    fun covers(v: Float) = v * POPUP_HEIGHT >= top
}
