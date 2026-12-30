package org.opencardboardlink

import java.io.EOFException
import java.io.InputStream
import kotlin.math.abs

/** Lists, formats and memory of the phone's photos and videos, without Android dependencies, so it is unit tested. */

/**
 * A photo or video of the phone.
 *
 * @param time when it was taken, in milliseconds
 * @param width as stored, before it is turned by [rotation] degrees. 0 if unknown, like height and [millis]
 */
data class MediaItem(val id: Long, val video: Boolean, val name: String, val folderId: String, val folderName: String,
                     val time: Long = 0, val size: Long = 0, val width: Int = 0, val height: Int = 0,
                     val rotation: Int = 0, val millis: Long = 0) {
    /** Stays the same when Android numbers its files again or the file is moved. Has no spaces. */
    val key get() = size.toString(36) + "." + name.hashCode().toString(36)
}

enum class MediaOrder(val label: String) { NEWEST("Newest first"), OLDEST("Oldest first"), NAME("By name") }

/** [id] is null for everything. */
class MediaFolder(val id: String?, val name: String, val items: List<MediaItem>)

/** One place in the grid: a folder with its [cover], or a photo or video. */
class MediaCell(val label: String, val cover: MediaItem, val folder: MediaFolder?)

/** Compares names so that "Part 2" comes before "Part 10". */
fun compareNames(a: String, b: String): Int {
    var i = 0
    var j = 0
    fun digit(c: Char) = c in '0'..'9'
    while (i < a.length && j < b.length) {
        if (digit(a[i]) && digit(b[j])) {
            while (i < a.length && a[i] == '0') i++
            while (j < b.length && b[j] == '0') j++
            val from = i
            val other = j
            while (i < a.length && digit(a[i])) i++
            while (j < b.length && digit(b[j])) j++
            if (i - from != j - other) return (i - from) - (j - other)
            val order = a.substring(from, i).compareTo(b.substring(other, j))
            if (order != 0) return order
        } else {
            val order = a[i++].lowercaseChar().compareTo(b[j++].lowercaseChar())
            if (order != 0) return order
        }
    }
    return (a.length - i) - (b.length - j)
}

/** What the grid of photos or videos shows. Main thread only. */
class Gallery(private val pageSize: Int = APPS_PER_PAGE) {
    var folders = listOf<MediaFolder>()
        private set
    /** The open folder, or null for the list of folders. */
    var folder: MediaFolder? = null
        private set
    var order = MediaOrder.NEWEST
        private set
    var page = 0
        private set
    /** The photo or video shown last. */
    var current: MediaItem? = null
        private set
    private var all = listOf<MediaItem>()
    private var folderPage = 0 // to return to
    private var cells = listOf<MediaCell>()

    val empty get() = all.isEmpty()
    val pages get() = maxOf(1, (cells.size + pageSize - 1) / pageSize)
    val onPage get() = cells.drop(page * pageSize).take(pageSize)

    /** Shows what is on the phone now, in the same place as before if that still exists. */
    fun load(items: List<MediaItem>) {
        all = items
        arrange()
    }

    fun sort(next: MediaOrder) {
        order = next
        page = 0
        folderPage = 0
        arrange()
    }

    private fun arrange() {
        val sorted = all.sortedWith(when (order) {
            MediaOrder.NEWEST -> compareByDescending<MediaItem> { it.time }.thenByDescending { it.id }
            MediaOrder.OLDEST -> compareBy<MediaItem> { it.time }.thenBy { it.id }
            MediaOrder.NAME -> Comparator<MediaItem> { a, b -> compareNames(a.name, b.name) }.thenBy { it.id }
        })
        val groups = sorted.groupBy { it.folderId }.map { (id, items) -> MediaFolder(id, items[0].folderName, items) }
            .sortedWith { a, b -> compareNames(a.name, b.name) }
        folders = if (groups.size < 2) groups else listOf(MediaFolder(null, "All", sorted)) + groups
        val open = folder
        folder = if (folders.size == 1) folders[0] else if (open == null) null else folders.firstOrNull { it.id == open.id }
        if (open != null && folder == null) page = folderPage
        current = current?.let { shown -> all.firstOrNull { it.id == shown.id } }
        fill()
    }

    private fun fill() {
        cells = folder?.items?.map { MediaCell(it.name, it, null) } ?: folders.map { MediaCell(it.name, it.items[0], it) }
        page = page.coerceIn(0, pages - 1)
    }

    fun open(next: MediaFolder) {
        folderPage = page
        folder = next
        page = 0
        fill()
    }

    /** Returns false if there is nowhere to go back to. */
    fun back(): Boolean {
        if (folder == null || folders.size < 2) return false
        folder = null
        page = folderPage
        fill()
        return true
    }

    fun turn(by: Int): Boolean {
        if (page + by !in 0 until pages) return false
        page += by
        return true
    }

    /** Remembers what is shown, and turns the grid to it. */
    fun show(item: MediaItem) {
        current = item
        val at = folder?.items.orEmpty().indexOfFirst { it.id == item.id }
        if (at >= 0) page = at / pageSize
    }

    /** The one after or before the one shown, or null at the ends. */
    fun beside(step: Int): MediaItem? {
        val shown = current ?: return null
        val items = (folder ?: folders.firstOrNull())?.items ?: return null
        val at = items.indexOfFirst { it.id == shown.id }
        return if (at < 0) null else items.getOrNull(at + step)
    }
}

/** What a word in a file name says about 3D. A [weak] one also means other things, so it needs another hint. */
private class Hint(val stereo: Stereo, val swapped: Boolean = false, val squeezed: Boolean? = null, val weak: Boolean = false)

private val HINTS = HashMap<String, Hint>().apply {
    for (word in listOf("hsbs", "halfsbs", "sbshalf")) put(word, Hint(Stereo.SIDE, squeezed = true))
    for (word in listOf("hou", "htb", "htab", "halfou", "halftb")) put(word, Hint(Stereo.STACKED, squeezed = true))
    for (word in listOf("fsbs", "fullsbs")) put(word, Hint(Stereo.SIDE, squeezed = false))
    for (word in listOf("fou", "ftb", "ftab", "fullou", "fulltb")) put(word, Hint(Stereo.STACKED, squeezed = false))
    put("sbs", Hint(Stereo.SIDE))
    put("lr", Hint(Stereo.SIDE, weak = true))
    put("rl", Hint(Stereo.SIDE, swapped = true, weak = true))
    for (word in listOf("ou", "tb", "tab")) put(word, Hint(Stereo.STACKED, weak = true))
    put("bt", Hint(Stereo.STACKED, swapped = true, weak = true))
}
private val LETTER_HINTS = mapOf("h" to Hint(Stereo.SIDE), "v" to Hint(Stereo.STACKED)) // only as 3dh and 3dv
private val MARKS = listOf("180x180", "360x180", "180", "360", "3d", "vr")
private val WORD_BREAK = Regex("[^\\p{L}\\p{N}]+")

private fun near(value: Float, wanted: Float) = abs(value / wanted - 1) < 0.03f

/**
 * The most likely format, from usual file names such as "Dive_360_TB.mp4", the size, and what the image says about
 * itself ([pano]). It can be wrong, so the user can choose another. Width and height are those after turning, or 0.
 */
fun guessFormat(name: String, width: Int, height: Int, video: Boolean, pano: PanoArea? = null): ViewFormat {
    val frame = if (width > 0 && height > 0) width.toFloat() / height else 0f
    val marks = HashSet<String>()
    var hint: Hint? = null
    var before = ""
    for (word in name.take(255).substringBeforeLast('.').lowercase().split(WORD_BREAK)) {
        var rest = word
        val found = ArrayList<String>()
        while (rest.isNotEmpty()) {
            val mark = MARKS.firstOrNull { rest.startsWith(it) } ?: break
            found.add(mark)
            rest = rest.removePrefix(mark)
        }
        val says = HINTS[rest] ?: if (found.lastOrNull() == "3d") LETTER_HINTS[rest] else null
        if (rest.isEmpty() || says != null) marks.addAll(found) // not "360p" or "1803"
        if (says != null && (hint == null || hint.weak)) hint = when (before) {
            "h", "half" -> Hint(says.stereo, says.swapped, true)
            "full" -> Hint(says.stereo, says.swapped, false)
            else -> says
        }
        before = word
    }
    if (hint?.weak == true && marks.isEmpty()) hint = null
    val stereo = hint?.stereo ?: Stereo.MONO
    val swapped = hint?.swapped == true

    if (pano != null) {
        // The size it gives is that of one eye's picture.
        val stacked = hint == null && frame > 0 && near(frame, pano.width / pano.height)
        return ViewFormat(Around.FULL, if (stacked) Stereo.STACKED else stereo, swapped = swapped)
    }
    // A number alone can also count files, so it must fit the size.
    val sure = hint != null || "vr" in marks || "3d" in marks
    if ("360" in marks || "360x180" in marks) {
        if (sure || near(frame, 2f) || "360x180" in marks) return ViewFormat(Around.FULL, stereo, swapped = swapped)
    }
    if ("180" in marks || "180x180" in marks) {
        val two = near(frame, 2f)
        if (sure || two || near(frame, 1f) || "180x180" in marks)
            return ViewFormat(Around.HALF, if (hint == null && two) Stereo.SIDE else stereo, swapped = swapped)
    }
    if (hint != null) return ViewFormat(Around.FLAT, stereo, hint.squeezed ?: looksSqueezed(stereo, frame, video), swapped)
    if (video) {
        // Phones film in 2:1 too, but not this large.
        if (width >= 3840 && near(frame, 2f)) return ViewFormat(Around.FULL)
        if (width >= 2880 && near(frame, 1f)) return ViewFormat(Around.FULL, Stereo.STACKED)
        if (near(frame, 32f / 9)) return ViewFormat(Around.FLAT, Stereo.SIDE)
        if (near(frame, 8f / 9)) return ViewFormat(Around.FLAT, Stereo.STACKED)
    } else if (width >= 2048 && width == height * 2) return ViewFormat(Around.FULL)
    return ViewFormat.FLAT
}

/** Whether a flat 3D frame has the shape of an ordinary one, so that both pictures were made to fit into it. */
private fun looksSqueezed(stereo: Stereo, frame: Float, video: Boolean) = when {
    !video -> near(frame, 16f / 9)
    stereo == Stereo.SIDE -> frame < 2.5f
    else -> frame >= 1.34f
}

private const val MAX_SEGMENTS = 64
private const val MAX_FIELD = 1_000_000f // pixels
private val XMP_NAME = "http://ns.adobe.com/xap/1.0/\u0000".toByteArray(Charsets.ISO_8859_1)

/**
 * What a JPG says about being part of a 360 image (Google's GPano), or null. Reads at most the segments before the
 * picture, one at a time.
 */
fun readPano(input: InputStream): PanoArea? {
    try {
        if (input.read() != 0xFF || input.read() != 0xD8) return null
        for (i in 0 until MAX_SEGMENTS) {
            if (input.read() != 0xFF) return null
            var marker = input.read()
            while (marker == 0xFF) marker = input.read()
            if (marker == 0xDA || marker == 0xD9 || marker <= 0) return null
            val length = ((byteFrom(input) shl 8) or byteFrom(input)) - 2
            if (length < 0) return null
            if (marker != 0xE1) { skipFrom(input, length); continue }
            val data = ByteArray(length)
            var filled = 0
            while (filled < length) {
                val count = input.read(data, filled, length - filled)
                if (count <= 0) return null
                filled += count
            }
            if (length < XMP_NAME.size || XMP_NAME.indices.any { data[it] != XMP_NAME[it] }) continue
            // The numbers are plain ASCII, so any names around them do not matter.
            parsePano(String(data, XMP_NAME.size, length - XMP_NAME.size, Charsets.ISO_8859_1))?.let { return it }
        }
    } catch (e: EOFException) {} // cut off
    return null
}

private fun byteFrom(input: InputStream) = input.read().also { if (it < 0) throw EOFException() }

private fun skipFrom(input: InputStream, count: Int) {
    var left = count.toLong()
    while (left > 0) {
        val skipped = input.skip(left)
        if (skipped > 0) left -= skipped else { byteFrom(input); left-- }
    }
}

internal fun parsePano(xmp: String): PanoArea? {
    fun field(name: String): String? {
        val at = xmp.indexOf("GPano:$name")
        if (at < 0) return null
        // Either GPano:Name="value" or <GPano:Name>value</GPano:Name>.
        val rest = xmp.substring(at + 6 + name.length).take(80).trimStart()
        val value = if (rest.startsWith("=")) rest.drop(1).trimStart().let { if (it.isEmpty()) return null else it.drop(1).substringBefore(it[0]) }
            else if (rest.startsWith(">")) rest.drop(1).substringBefore('<') else return null
        return value.trim()
    }
    fun number(name: String) = field(name)?.toFloatOrNull()?.takeIf { it in 0f..MAX_FIELD }
    val projection = field("ProjectionType")
    if (projection != null && !projection.equals("equirectangular", true)) return null
    val fullWidth = number("FullPanoWidthPixels") ?: 0f
    val fullHeight = number("FullPanoHeightPixels") ?: 0f
    if (fullWidth < 1 || fullHeight < 1) return if (projection != null) PanoArea.FULL else null
    val width = (number("CroppedAreaImageWidthPixels") ?: fullWidth) / fullWidth
    val height = (number("CroppedAreaImageHeightPixels") ?: fullHeight) / fullHeight
    val left = (number("CroppedAreaLeftPixels") ?: 0f) / fullWidth
    val top = (number("CroppedAreaTopPixels") ?: 0f) / fullHeight
    if (width < 0.01f || height < 0.01f || left + width > 1.001f || top + height > 1.001f) return PanoArea.FULL
    return PanoArea(left, top, width, height)
}

/**
 * The power of two to shrink a photo by. A flat one needs no more pixels than the eyes can see, one all around as many
 * as fit in [maxPixels].
 */
fun photoSample(width: Int, height: Int, format: ViewFormat, maxPixels: Int): Int {
    val flat = format.around == Around.FLAT
    val across = if (!flat) 8192 else if (format.stereo == Stereo.SIDE) 8192 else 4096
    val down = if (!flat) 8192 else if (format.stereo == Stereo.STACKED) 8192 else 4096
    val most = if (flat && format.stereo == Stereo.MONO) minOf(maxPixels, 8_000_000) else maxPixels
    var sample = 1
    // Decoders round up, and a little too large is fine.
    while (width / sample > across || height / sample > down || width.toLong() * height / sample / sample > most) sample *= 2
    return sample
}

/** How many pixels a photo may have, for the memory in megabytes that Android gives to an app: a quarter of it. */
fun photoBudget(memoryClass: Int) = (memoryClass * (1024 * 1024 / 4 / 4)).coerceIn(4_000_000, 16_000_000)

/**
 * The formats the user chose and where videos were stopped, by [MediaItem.key]. The oldest are forgotten. [save] gets
 * the text to keep after each change.
 */
class MediaMemory(text: String?, private val save: (String) -> Unit) {
    private class Entry(val format: ViewFormat?, val millis: Long)
    private val entries = LinkedHashMap<String, Entry>() // the latest last

    init {
        if (text != null && text.length <= MAX_TEXT) for (line in text.split('\n').takeLast(MAX_ENTRIES)) {
            val f = line.split(' ')
            if (f.size != 3 || f[0].isEmpty() || f[0].length > 40) continue
            val format = decode(f[1])
            val millis = f[2].toLongOrNull()?.takeIf { it >= 0 } ?: continue
            if (format != null || millis > 0) entries[f[0]] = Entry(format, millis)
        }
    }

    /** What the user chose for it, or null. */
    fun format(item: MediaItem): ViewFormat? = entries[item.key]?.format
    /** Null for the one it seems to have. */
    fun choose(item: MediaItem, format: ViewFormat?) = put(item, Entry(format, resume(item)))

    /** Where to go on with a video, in milliseconds, or 0. */
    fun resume(item: MediaItem): Long = entries[item.key]?.millis ?: 0

    /** Called while a video plays and when it is left. The very start and the credits are not worth returning to. */
    fun stopped(item: MediaItem, millis: Long, duration: Long) {
        val ending = (duration / 20).coerceIn(5_000, 120_000)
        put(item, Entry(format(item), if (millis < 10_000 || duration <= 0 || millis > duration - ending) 0 else millis))
    }

    fun clear() { entries.clear(); save("") }

    private fun put(item: MediaItem, entry: Entry) {
        val old = entries.remove(item.key)
        if (entry.format != null || entry.millis > 0) entries[item.key] = entry
        else if (old == null) return
        while (entries.size > MAX_ENTRIES) entries.remove(entries.keys.first())
        save(entries.map { (key, value) -> "$key ${encode(value.format)} ${value.millis}" }.joinToString("\n"))
    }

    private fun encode(format: ViewFormat?) = if (format == null) "-"
        else listOf(format.around.name, format.stereo.name, if (format.squeezed) "1" else "0", if (format.swapped) "1" else "0").joinToString(",")

    private fun decode(text: String): ViewFormat? {
        val f = text.split(',')
        if (f.size != 4) return null
        val around = Around.entries.firstOrNull { it.name == f[0] } ?: return null
        val stereo = Stereo.entries.firstOrNull { it.name == f[1] } ?: return null
        return ViewFormat(around, stereo, f[2] == "1", f[3] == "1").takeIf { it.copy(swapped = false) in ViewFormat.ALL }
    }

    private companion object {
        const val MAX_ENTRIES = 300
        const val MAX_TEXT = 100_000
    }
}

/** Seeking with repeated presses: they add up, though the player is slow to follow and may stop at an earlier picture. */
class SeekAim {
    private var wanted = -1L
    private var seeking = false
    private var again = false // the target moved while the player was seeking
    private var pressed = 0L

    /** Where playback is or will be, given the player's own [position]. */
    fun shown(position: Long, now: Long) = if (busy(now)) wanted else position

    /** A player that never says that it has arrived is not waited for forever. */
    private fun busy(now: Long) = seeking && now - pressed < PATIENCE

    /** Aims at a place. Returns whether the player should seek to [target] now. */
    fun to(millis: Long, duration: Long, now: Long): Boolean {
        val waiting = busy(now)
        wanted = millis.coerceIn(0, maxOf(duration - 500, 0))
        pressed = now
        if (waiting) { again = true; return false }
        seeking = true
        return true
    }

    fun by(delta: Long, position: Long, duration: Long, now: Long): Boolean {
        // Before Android 8 it lands on a key frame before the target. Counting from there might never get past that frame.
        val behind = delta > 0 && position < wanted
        val from = if (wanted >= 0 && (busy(now) || now - pressed < TOGETHER || behind)) wanted else position
        return to(from + delta, duration, now)
    }

    val target get() = maxOf(wanted, 0)

    /** The player has arrived. Returns whether it should seek to [target] once more. */
    fun arrived(): Boolean {
        if (again) { again = false; return true }
        seeking = false
        return false
    }

    fun reset() { wanted = -1; seeking = false; again = false }

    private companion object {
        const val TOGETHER = 1500L
        const val PATIENCE = 5000L
    }
}

/**
 * How far Left and Right move a video: 10 seconds, then more with several presses in a row or while held.
 * Main thread only.
 */
class Winding {
    private var sign = 0 // while held
    private var last = 0 // the direction pressed last
    private var steps = 0 // in a row
    private var held = 0f
    private var next = 0f
    private var idle = PAUSE

    /** Returns the milliseconds to move. */
    fun press(direction: Int): Long {
        if (direction != last || idle >= PAUSE) steps = 0
        last = direction
        sign = direction
        held = 0f
        next = HOLD
        return step()
    }

    fun release() { sign = 0 }

    /** Call once per frame. Returns the milliseconds to move, or 0. */
    fun update(seconds: Float): Long {
        idle += seconds
        if (sign == 0) return 0
        held += seconds
        if (held > LONGEST) release() // the release never came
        if (sign == 0 || held < next) return 0
        next += REPEAT
        return step()
    }

    private fun step(): Long {
        idle = 0f
        steps++
        return last * if (steps <= 4) 10_000L else if (steps <= 10) 30_000L else 60_000L
    }

    private companion object { // seconds
        const val PAUSE = 1.5f
        const val HOLD = 0.5f
        const val REPEAT = 0.25f
        const val LONGEST = 12f
    }
}

/** What a button does while a photo or video is shown. */
enum class MediaMove { PRESS_PICTURE, PRESS_BAR, SHOW_BAR, ALONG_BAR, LEAVE_BAR, EARLIER, LATER, FORMAT, CLOSE, HOME }

/** [onBar] is whether the highlight is on the bottom bar. */
fun mediaMove(action: Action, onBar: Boolean) = when (action) {
    Action.SELECT -> if (onBar) MediaMove.PRESS_BAR else MediaMove.PRESS_PICTURE
    Action.LEFT -> if (onBar) MediaMove.ALONG_BAR else MediaMove.EARLIER
    Action.RIGHT -> if (onBar) MediaMove.ALONG_BAR else MediaMove.LATER
    Action.UP, Action.DOWN -> if (onBar) MediaMove.LEAVE_BAR else MediaMove.SHOW_BAR
    Action.BACK -> if (onBar) MediaMove.LEAVE_BAR else MediaMove.CLOSE
    Action.HOME -> MediaMove.HOME
    Action.ROTATE -> MediaMove.FORMAT
}

enum class MediaButton { LEAVE, EARLIER, PRESS, LATER, FORMAT }

/** The first five buttons on the bottom bar while a photo or video is shown. The others are the usual ones. */
fun mediaDock(video: Boolean, playing: Boolean, act: (MediaButton) -> Unit) = listOf(
    dockTile(0, "Leave", R.drawable.ic_close) { act(MediaButton.LEAVE) },
    dockTile(1, if (video) "-10 s" else "Previous", R.drawable.ic_back) { act(MediaButton.EARLIER) },
    if (video) dockTile(2, if (playing) "Pause" else "Play", if (playing) R.drawable.ic_pause else R.drawable.ic_play) { act(MediaButton.PRESS) }
    else dockTile(2, "Zoom", R.drawable.ic_size) { act(MediaButton.PRESS) },
    dockTile(3, if (video) "+10 s" else "Next", R.drawable.ic_forward) { act(MediaButton.LATER) },
    dockTile(4, "Format", R.drawable.ic_format) { act(MediaButton.FORMAT) })

/** The buttons that choose a format. [chosen] is false while the guessed one is used. Null stands for guessing. */
fun formatTiles(now: ViewFormat, chosen: Boolean, choose: (ViewFormat?) -> Unit, swap: () -> Unit, back: () -> Unit): List<Tile> {
    fun button(i: Int, label: String, active: Boolean, run: () -> Unit) =
        Tile(90f + i % 2 * 558f, 136f + i / 2 * 86f, 542f, 74f, label, kind = Tile.Kind.BUTTON, active = active, run = run)
    return listOf(button(0, "Automatic", !chosen) { choose(null) }) +
        ViewFormat.ALL.mapIndexed { i, format ->
            button(i + 1, format.label, chosen && format == now.copy(swapped = false)) { choose(format.copy(swapped = now.swapped)) }
        } + button(12, if (now.swapped) "Swap eyes: on" else "Swap eyes: off", false, swap) + button(13, "Back", false, back)
}

/** The buttons between the title and the status of the grid. */
fun galleryHeader(order: MediaOrder, inFolder: Boolean, sort: () -> Unit, up: () -> Unit) = listOfNotNull(
    Tile(250f, 28f, 230f, 72f, order.label, kind = Tile.Kind.BUTTON, run = sort),
    if (inFolder) Tile(494f, 28f, 200f, 72f, "Folders", kind = Tile.Kind.BUTTON, run = up) else null)

/** A time in a video, such as 4:05 or 1:02:09. */
fun playClock(millis: Long): String {
    val seconds = maxOf(millis, 0) / 1000
    val rest = "%02d".format(java.util.Locale.ROOT, seconds % 60)
    return if (seconds < 3600) "${seconds / 60}:$rest"
        else "${seconds / 3600}:${"%02d".format(java.util.Locale.ROOT, seconds / 60 % 60)}:$rest"
}

/** Why a video does not play, from the two numbers that Android's MediaPlayer gives. */
fun playError(what: Int, extra: Int) = when {
    what == 100 -> "Android's player stopped. Try again"
    extra == -1010 -> "this phone cannot play this kind of video"
    extra == -1007 -> "the file is damaged"
    extra == -1004 -> "the file cannot be read"
    extra == -110 -> "it took too long to open"
    else -> "the phone's player failed ($what, $extra)"
}
