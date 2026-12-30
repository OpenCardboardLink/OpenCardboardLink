package org.opencardboardlink

/**
 * Remembers the open app windows, to offer them again after VR ended without Exit VR, and the choice of how to start
 * with the phone. No Android dependencies, so it is unit tested.
 */

/**
 * An app window as it is saved. There is one per package, as opening an app again ends its other windows.
 *
 * @param component what to start, or empty for a window that another app opened: only its package is known
 * @param dragged whether the user put it at [yaw] and [y], so not the automatic row
 * @param fails how often VR ended while this window was being reopened
 */
data class SavedWindow(val pkg: String, val component: String, val landscape: Boolean, val dragged: Boolean,
                       val yaw: Float, val y: Float, val fails: Int = 0)

/**
 * @param windows in the order they were opened
 * @param front package of the window in front, or empty
 * @param trying package of the window being reopened when this was saved, or empty
 */
data class Session(val windows: List<SavedWindow>, val front: String = "", val trying: String = "")

private const val SESSION_VERSION = "1"
private const val MAX_SESSION_TEXT = 8192
private const val MAX_NAME = 512
private const val MAX_FAILS = 2
private const val MAX_SAVED_HEIGHT = 3f // meters; the window itself limits it further
private const val SAVE_SECONDS = 1f // after the last change; longer than windows glide

/** One line about the session, then one for each window. */
fun encodeSession(session: Session) = (listOf("$SESSION_VERSION ${name(session.front)} ${name(session.trying)}") +
    session.windows.map {
        "${it.pkg} ${name(it.component)} ${flag(it.landscape)} ${flag(it.dragged)} ${it.yaw} ${it.y} ${it.fails}"
    }).joinToString("\n")

/** Reads what [encodeSession] wrote. Leaves out windows that make no sense, and returns null if none are left. */
fun decodeSession(text: String?): Session? {
    if (text == null || text.length > MAX_SESSION_TEXT) return null
    val lines = text.split('\n')
    val head = lines[0].split(' ')
    if (head.size != 3 || head[0] != SESSION_VERSION) return null
    val windows = lines.drop(1).mapNotNull(::decodeWindow).distinctBy { it.pkg }.take(MAX_WINDOWS)
    if (windows.isEmpty()) return null
    fun known(pkg: String) = if (windows.any { it.pkg == pkg }) pkg else ""
    return Session(windows, known(head[1]), known(head[2]))
}

private fun name(text: String) = text.ifEmpty { "-" }
private fun flag(on: Boolean) = if (on) "1" else "0"

private fun decodeWindow(line: String): SavedWindow? {
    val f = line.split(' ')
    if (f.size != 7 || f[2] !in FLAGS || f[3] !in FLAGS) return null
    val pkg = f[0]
    val component = if (f[1] == "-") "" else f[1]
    if (pkg.isEmpty() || pkg == "-" || '/' in pkg || maxOf(pkg.length, component.length) > MAX_NAME) return null
    if (component.isNotEmpty() && (component.substringBefore('/') != pkg || component.substringAfter('/', "").isEmpty())) return null
    val yaw = f[4].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
    val y = f[5].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
    val fails = f[6].toIntOrNull()?.takeIf { it in 0..MAX_FAILS } ?: return null
    return SavedWindow(pkg, component, f[2] == "1", f[3] == "1", wrap(yaw), y.coerceIn(-MAX_SAVED_HEIGHT, MAX_SAVED_HEIGHT), fails)
}

private val FLAGS = listOf("0", "1")

/** The session to save. [windows] are in the order they were opened, and may hold several of one app. */
fun sessionOf(windows: List<SavedWindow>, front: String): Session {
    // An app's own window says more than one that another app opened.
    val kept = windows.groupBy { it.pkg }.values.map { same -> same.firstOrNull { it.component.isNotEmpty() } ?: same[0] }
    return Session(kept.take(MAX_WINDOWS), front)
}

/** Counts a failure of the window that was being reopened, and drops it after too many. Null if nothing is left. */
private fun Session.afterFailure(): Session? {
    val left = windows.map { if (it.pkg == trying) it.copy(fails = it.fails + 1) else it }.filter { it.fails < MAX_FAILS }
    return if (left.isEmpty()) null else Session(left, if (left.any { it.pkg == front }) front else "")
}

/**
 * The windows that can be reopened now, each with something to start.
 *
 * @param launchable the installed apps by package, with the components that start them. Leave out VR apps.
 * @param open packages that have a window already
 * @param room how many windows may still be opened
 */
fun reopenable(session: Session, launchable: Map<String, List<String>>, open: Set<String>, room: Int): List<SavedWindow> =
    session.windows.filter { it.pkg !in open }.mapNotNull { window ->
        val components = launchable[window.pkg].orEmpty()
        // An update can rename what starts the app.
        val start = if (window.component in components) window.component else components.firstOrNull()
        start?.let { window.copy(component = it) }
    }.take(room.coerceAtLeast(0))

/** What the offer says below its title. */
fun reopenNote(count: Int, helper: Boolean, canOpen: Boolean) =
    (if (count == 1) "VR ended while an app was open.\nOpen it again?"
        else "VR ended while $count apps were open.\nOpen them again?") + when {
        !helper -> "\nThis waits until the helper is connected."
        !canOpen -> "\nAndroid asks for screen access first."
        else -> ""
    }

/** Puts a window where it was. [front] is the yaw that now counts as straight ahead. */
fun Placement.putBack(saved: SavedWindow, front: Float) {
    if (saved.dragged) drag(front + saved.yaw, saved.y) else place(front + saved.yaw)
}

/** What to do next while windows are reopened. */
sealed class Reopen {
    object Wait : Reopen()
    /** Get what is needed to open windows, such as screen capture. Asked once. */
    object Ask : Reopen()
    class Open(val window: SavedWindow) : Reopen()
    /** It took too long: close it, as it could still appear. */
    class Drop(val window: SavedWindow) : Reopen()
    class Done(val opened: Int, val front: String) : Reopen()
    /** The helper did not connect. The offer stands again. */
    object GiveUp : Reopen()
}

/** Reopens windows one at a time: first the helper must be there, then the right to open windows, then each app in turn. */
private class Reopener(private val windows: List<SavedWindow>, private val front: String) {
    private enum class State { HELPER, RIGHT, NEXT, OPENING, SETTLING }
    private var state = State.HELPER
    private var time = 0f // in this state
    private var at = -1
    private var opened = 0

    private fun enter(next: State) { state = next; time = 0f }

    fun update(seconds: Float, helper: Boolean, canOpen: Boolean): Reopen {
        time += seconds
        when (state) {
            State.HELPER -> {
                if (!helper) return if (time > HELPER_SECONDS) Reopen.GiveUp else Reopen.Wait
                enter(if (canOpen) State.NEXT else State.RIGHT)
                if (!canOpen) return Reopen.Ask
            }
            // Android always answers, but the user may have to take the phone out first.
            State.RIGHT -> if (canOpen) enter(State.NEXT)
            State.OPENING -> if (time > OPEN_SECONDS) { enter(State.NEXT); return Reopen.Drop(windows[at]) }
            State.SETTLING -> if (time > SETTLE_SECONDS) { opened++; enter(State.NEXT) }
            State.NEXT -> {}
        }
        if (state != State.NEXT || !helper) return Reopen.Wait
        if (++at >= windows.size) return Reopen.Done(opened, front)
        enter(State.OPENING)
        return Reopen.Open(windows[at])
    }

    private fun current(pkg: String) = windows.getOrNull(at)?.pkg == pkg

    fun opened(pkg: String) { if (state == State.OPENING && current(pkg)) enter(State.SETTLING) }

    fun closed(pkg: String) { if ((state == State.OPENING || state == State.SETTLING) && current(pkg)) enter(State.NEXT) }

    private companion object {
        const val HELPER_SECONDS = 60f // the user may have to allow root
        const val OPEN_SECONDS = 30f // the helper alone waits 5 seconds for an app, and phones are slow after a restart
        const val SETTLE_SECONDS = 2f // so that a window that ends VR is known, and the phone keeps up
    }
}

/**
 * Keeps the saved session up to date. A normal exit empties it, so one that is found at the start is from a crash, a
 * restart or Android ending the app. Main thread only.
 *
 * @param stored what was last given to [write], or null
 * @param write saves the text, or removes it for null
 */
class SessionKeeper(stored: String?, private val write: (String?) -> Unit) {
    /** The windows to offer again, or null. Until the user moves on, windows that open by themselves do not replace them. */
    var offered: Session? = null
        private set
    private var dirty = false
    private var quiet = 0f // seconds since the last change
    private var ended = false
    private var reopener: Reopener? = null
    private var reopened: Session? = null // the whole session that is being reopened
    private var exact = false // every window goes to its saved place
    val reopening get() = reopener != null
    /** Whether the windows being reopened go to their saved places, and not in the automatic row. */
    val placed get() = exact || reopened?.windows?.any { it.dragged } == true

    init {
        offered = decodeSession(stored)?.afterFailure()
        if (stored != null) save(offered) // so that the failure counts even if VR ends again
    }

    private fun save(session: Session?) = write(session?.let(::encodeSession))

    /** A window was opened, closed, dropped after dragging, rotated or brought to the front. */
    fun changed() { dirty = true; quiet = 0f }

    /** Call once per frame. Returns whether it is time to call [flush]. */
    fun due(seconds: Float): Boolean {
        if (!dirty || ended || reopening || offered != null) return false
        quiet += seconds
        return quiet >= SAVE_SECONDS
    }

    /** Saves the windows if they changed. */
    fun flush(now: Session) {
        if (!dirty || ended || reopening || offered != null) return // while reopening, what is saved has the windows still to come
        dirty = false
        save(now.takeIf { it.windows.isNotEmpty() })
    }

    /** The user opened an app instead of answering the offer. */
    fun moveOn() { offered = null }

    /** VR was left in the normal way: there is nothing to offer next time. */
    fun end() { ended = true; discard() }

    /** The user does not want the windows back. */
    fun discard() {
        reopener = null
        reopened = null
        offered = null
        save(null)
    }

    /** The helper stopped, which closed all windows. Call after they are removed, with how they were before that. */
    fun lost(before: Session) {
        val interrupted = reopened
        if (ended || offered != null) return
        if (interrupted == null) { if (before.windows.isNotEmpty()) offer(before) }
        else if (interrupted.trying.isNotEmpty()) offer(interrupted.afterFailure()) // else it still waits for the helper
    }

    /** Stops reopening for a reason that is no window's fault, such as denied screen capture. */
    fun cancel() { reopened?.let { offer(it.copy(trying = "")) } }

    private fun offer(session: Session?) {
        reopener = null
        reopened = null
        dirty = false
        offered = session
        save(session)
    }

    /** The user accepted the offer. [windows] come from [reopenable]. */
    fun reopen(windows: List<SavedWindow>) {
        exact = false
        begin(offered ?: return, windows)
    }

    /** Opens the windows of a layout. [layout] holds all of them, [windows] those that are not open yet. */
    fun load(layout: Session, windows: List<SavedWindow>) { exact = true; begin(layout, windows) }

    private fun begin(from: Session, windows: List<SavedWindow>) {
        offered = null
        dirty = false
        reopened = from
        reopener = Reopener(windows, from.front)
    }

    /** Call once per frame while [reopening], and do what it returns. */
    fun update(seconds: Float, helper: Boolean, canOpen: Boolean): Reopen {
        val step = reopener?.update(seconds, helper, canOpen) ?: return Reopen.Wait
        when (step) {
            // Saved before it opens: if this ends VR, the next start knows which window it was.
            is Reopen.Open -> reopened = reopened?.copy(trying = step.window.pkg).also { save(it) }
            is Reopen.Done -> { reopener = null; reopened = null; exact = false; changed() }
            is Reopen.GiveUp -> cancel()
            else -> {}
        }
        return step
    }

    /** The helper has opened an app of this package. */
    fun opened(pkg: String) { reopener?.opened(pkg) }

    /** A window of this package was closed, or could not be opened. */
    fun closed(pkg: String) { reopener?.closed(pkg) }
}

enum class BootStart { NOTHING, OPEN, NOTIFY }

/**
 * How to start with the phone. Since Android 10 an app in the background cannot open its screen, unless the user lets
 * it display over other apps.
 */
fun bootStart(enabled: Boolean, sdk: Int, overOtherApps: Boolean) = when {
    !enabled -> BootStart.NOTHING
    sdk < 29 || overOtherApps -> BootStart.OPEN
    else -> BootStart.NOTIFY
}
