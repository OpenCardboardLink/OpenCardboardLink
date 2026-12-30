package org.opencardboardlink

import kotlin.math.roundToInt

/** Quick settings: brightness, volume, music and a timer in one panel. No Android dependencies, so it is unit tested. */

/** The least brightness VR sets: at 0 some screens turn black, and the way back could not be seen. */
const val LEAST_BRIGHTNESS = 0.04f

/** What a window's screenBrightness should be for a slider at [position]. Eyes tell dark levels apart better, so those get more room. */
fun screenBrightness(position: Float) = LEAST_BRIGHTNESS + (1f - LEAST_BRIGHTNESS) * position.coerceIn(0f, 1f).let { it * it }

/** Android's volume for a slider at [position], where [max] is its highest. */
fun volumeAt(position: Float, max: Int) = (position.coerceIn(0f, 1f) * max).roundToInt()

fun volumePosition(volume: Int, max: Int) = if (max > 0) (volume.toFloat() / max).coerceIn(0f, 1f) else 0f

/** Text from another app on one line, without characters that could disturb the text around it. */
fun plainLine(text: CharSequence?, max: Int): String {
    val clean = StringBuilder()
    for (c in (text ?: "").take(max * 4)) {
        if (c.category == CharCategory.FORMAT) continue // such as a change of the writing direction
        if (!c.isWhitespace() && !c.isISOControl()) clean.append(c)
        else if (clean.isNotEmpty() && clean.last() != ' ') clean.append(' ')
    }
    val line = clean.toString().trim()
    if (line.length <= max) return line
    val cut = if (line[max - 2].isHighSurrogate()) max - 2 else max - 1
    return line.take(cut).trimEnd() + "…"
}

/** What an app is playing, or has paused. */
data class Music(val pkg: String, val title: String, val artist: String, val playing: Boolean, val canSkip: Boolean) {
    companion object {
        fun of(pkg: String, title: CharSequence?, artist: CharSequence?, playing: Boolean, canSkip: Boolean) =
            Music(pkg, plainLine(title, 80).ifEmpty { "Unknown title" }, plainLine(artist, 80), playing, canSkip)

        /** Which of several players to control: the first that plays, or else the first. -1 if there is none. */
        fun choose(playing: List<Boolean>) = playing.indexOf(true).let { if (it >= 0) it else if (playing.isEmpty()) -1 else 0 }
    }
}

/** A countdown. Times are SystemClock.elapsedRealtime, which goes on while the phone sleeps and ignores changes of the clock. */
class QuickTimer {
    enum class State { OFF, RUNNING, PAUSED, RINGING }
    var state = State.OFF
        private set
    private var length = 5 * MINUTE // to start with
    private var left = length // while paused
    private var end = 0L // while running, or when ringing began

    /** Milliseconds until it rings, or the time it is set to. */
    fun left(now: Long) = when (state) {
        State.OFF -> length
        State.RUNNING -> (end - now).coerceAtLeast(0)
        State.PAUSED -> left
        State.RINGING -> 0
    }

    /** Start, pause, go on, or stop ringing. */
    fun toggle(now: Long) {
        when (state) {
            State.OFF -> { end = now + length; state = State.RUNNING }
            State.RUNNING -> if (end > now) { left = end - now; state = State.PAUSED }
            State.PAUSED -> { end = now + left; state = State.RUNNING }
            State.RINGING -> reset()
        }
    }

    /** Back to the time it was set to. */
    fun reset() { state = State.OFF }

    /** Adds or takes away time. Taking away more than is left does nothing. */
    fun add(minutes: Int, now: Long) {
        if (state == State.RINGING) reset()
        val changed = (left(now) + minutes * MINUTE).coerceAtMost(LONGEST)
        if (changed <= 0) return
        when (state) {
            State.RUNNING -> end = now + changed
            State.PAUSED -> left = changed
            else -> length = changed
        }
    }

    /** Call once per frame. Returns true once, when the time is up. */
    fun update(now: Long): Boolean {
        if (state == State.RINGING && now - end >= RING_MILLIS) reset()
        if (state != State.RUNNING || now < end) return false
        end = now // VR may have been out of sight when the time was up
        state = State.RINGING
        return true
    }

    /** The time left, such as 4:59 or 1:00:00. It changes when [seconds] does. */
    fun text(now: Long): String {
        val all = seconds(now)
        val tail = "${all / 60 % 60}".padStart(if (all >= 3600) 2 else 1, '0') + ":" + "${all % 60}".padStart(2, '0')
        return if (all >= 3600) "${all / 3600}:$tail" else tail
    }

    /** Full seconds left, rounded up, so that 0 is shown only when the time is up. */
    fun seconds(now: Long) = (left(now) + 999) / 1000

    companion object {
        const val RING_MILLIS = 30_000L
        private const val MINUTE = 60_000L
        private const val LONGEST = 180 * MINUTE
    }
}

enum class QuickAction { PLAY, NEXT, TIMER, LESS, MORE, MUCH_MORE, RESET, PHONE_BRIGHTNESS, SOUND, LAYOUTS }

const val BRIGHTNESS_LABEL = "Brightness"
const val VOLUME_LABEL = "Volume"
const val TIMER_LABEL = "Timer"
const val PHONE_BRIGHTNESS_LABEL = "Phone's brightness"

/**
 * The tiles of the panel. No two buttons have the same label, as the highlight finds its tile again by that.
 *
 * @param brightness position of its slider
 * @param phoneBrightness the phone's own brightness is used, not the slider's
 * @param music null if nothing plays or [canSeeMusic] is false
 * @param ambient whether the surroundings may make their sound
 * @param canSeeMusic whether Android lets the app see players, which needs notification access
 */
fun quickTiles(brightness: Float, phoneBrightness: Boolean, volume: Int, maxVolume: Int, ambient: Boolean, music: Music?,
               canSeeMusic: Boolean, timer: QuickTimer, now: Long, act: (QuickAction) -> Unit): List<Tile> {
    fun slider(y: Float, label: String, position: Float, text: String) =
        Tile(LEFT, y, WIDTH, 124f, label, kind = Tile.Kind.SLIDER) {}.also { it.value = position; it.detail = text }
    fun row(y: Float, w: Float, label: String, detail: String, run: () -> Unit) =
        Tile(LEFT, y, w, 116f, label, kind = Tile.Kind.ROW, run = run).also { it.detail = detail }
    fun button(x: Float, y: Float, w: Float, label: String, action: QuickAction, active: Boolean = false) =
        Tile(x, y, w, 80f, label, kind = Tile.Kind.BUTTON, active = active) { act(action) }

    val tiles = arrayListOf(
        slider(130f, BRIGHTNESS_LABEL, brightness, brightnessText(brightness, phoneBrightness)),
        slider(264f, VOLUME_LABEL, volumePosition(volume, maxVolume), volumeText(volume, maxVolume)))
    if (music == null) tiles += row(398f, WIDTH, "No music",
        if (canSeeMusic) "Start it in an app, then control it here" else "This needs the helper, or notification access in Android's settings") {}
    else {
        tiles += row(398f, if (music.canSkip) 652f else 864f, music.title, music.artist) { act(QuickAction.PLAY) }
        tiles += button(if (music.canSkip) 758f else 970f, 416f, 220f, if (music.playing) "Pause music" else "Play music", QuickAction.PLAY)
        if (music.canSkip) tiles += button(994f, 416f, 196f, "Next", QuickAction.NEXT)
    }
    val state = timer.state
    tiles += row(524f, 280f, TIMER_LABEL, timerText(timer, now)) { act(QuickAction.TIMER) }
    val start = when (state) {
        QuickTimer.State.RUNNING -> "Pause"
        QuickTimer.State.RINGING -> "Stop"
        else -> "Start"
    }
    listOf(start to QuickAction.TIMER, "-1 min" to QuickAction.LESS, "+1 min" to QuickAction.MORE, "+10 min" to QuickAction.MUCH_MORE,
        "Reset" to QuickAction.RESET).forEachIndexed { i, (label, action) -> tiles += button(382f + i * 164f, 542f, 152f, label, action) }
    tiles += button(LEFT, 666f, 356f, PHONE_BRIGHTNESS_LABEL, QuickAction.PHONE_BRIGHTNESS, phoneBrightness)
    tiles += button(462f, 666f, 356f, if (ambient) "Ambient sound: on" else "Ambient sound: off", QuickAction.SOUND)
    tiles += button(834f, 666f, 356f, "Window layouts", QuickAction.LAYOUTS)
    return tiles
}

fun timerText(timer: QuickTimer, now: Long) = if (timer.state == QuickTimer.State.RINGING) "Time is up" else timer.text(now)

fun brightnessText(position: Float, phone: Boolean) = if (phone) "As the phone" else "${(position * 100).roundToInt()}%"

fun volumeText(volume: Int, max: Int) = if (volume <= 0) "Off" else "$volume of $max"

private const val LEFT = 90f
private const val WIDTH = 1100f
