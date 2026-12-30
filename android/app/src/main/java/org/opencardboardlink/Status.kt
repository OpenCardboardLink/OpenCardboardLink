package org.opencardboardlink

import kotlin.math.*

/**
 * What Android's battery broadcast says. [percent] and [tenths], the temperature in tenths of a degree Celsius, are
 * null if unknown. A phone can be [plugged] in without [charging].
 */
data class BatteryReading(val percent: Int?, val tenths: Int?, val plugged: Boolean, val charging: Boolean) {
    companion object {
        val UNKNOWN = BatteryReading(null, null, false, false)

        /** From the extras EXTRA_LEVEL, EXTRA_SCALE, EXTRA_TEMPERATURE and EXTRA_PLUGGED, with -1 or less if missing. */
        fun of(level: Int, scale: Int, temperature: Int, plugged: Int, charging: Boolean) = BatteryReading(
            if (scale > 0 && level in 0..scale) (level * 100L / scale).toInt() else null,
            temperature.takeIf { it in -300..1000 }, plugged > 0, charging)
    }
}

/**
 * How hot the phone is, from the temperature of its battery in tenths of a degree Celsius. Phones differ and slow
 * down for other reasons too, so these are only rough:
 * - WARM: a guess, just below the 39 °C at which someone's Note 4 dropped frames in a Gear VR.
 * - HOT: where a Gear VR developer advised to warn.
 * - VERY_HOT: above this lithium batteries should not be charged.
 */
enum class Heat(internal val from: Int) { NORMAL(Int.MIN_VALUE), WARM(380), HOT(420), VERY_HOT(450) }

/** Says when the phone has become hotter, and is slow to say that it has cooled. */
internal class HeatWatch {
    var state = Heat.NORMAL
        private set
    private var coolerSince = -1L
    private val told = LongArray(Heat.entries.size) { -REPEAT }

    /** [thermal] is PowerManager's thermal status, or 0 before Android 10. Returns what to tell the user, or null. */
    fun update(now: Long, tenths: Int?, thermal: Int, plugged: Boolean): String? {
        var wanted = when { // light, moderate, and severe or worse
            thermal >= 3 -> Heat.VERY_HOT
            thermal == 2 -> Heat.HOT
            thermal == 1 -> Heat.WARM
            else -> Heat.NORMAL
        }
        if (tenths != null) for (heat in Heat.entries) {
            val from = if (heat <= state && heat != Heat.NORMAL) heat.from - MARGIN else heat.from
            if (tenths >= from && heat > wanted) wanted = heat
        }
        if (wanted < state) {
            if (coolerSince < 0) coolerSince = now
            if (now - coolerSince >= COOL_MILLIS) { state = wanted; coolerSince = -1 }
            return null
        }
        coolerSince = -1
        if (wanted == state) return null
        state = wanted
        if (state < Heat.HOT || now - told[state.ordinal] < REPEAT) return null
        told[state.ordinal] = now
        return (if (state == Heat.HOT) "The phone is hot" else "The phone is too hot") + when {
            plugged -> ": unplug the charger and take a break"
            state == Heat.HOT -> ": take a break soon"
            else -> ": take it out of the viewer to cool down"
        }
    }

    private companion object {
        const val MARGIN = 20 // tenths of a degree
        const val COOL_MILLIS = 30_000L
        const val REPEAT = 600_000L
    }
}

enum class Charge { OK, LOW, CRITICAL }

/** Warns at the levels Android itself uses by default: 15% and 5%, until it is plugged in or back at 20%. */
internal class ChargeWatch {
    var state = Charge.OK
        private set
    private val told = LongArray(Charge.entries.size) { -REPEAT }

    /** Returns what to tell the user, or null. */
    fun update(now: Long, percent: Int?, plugged: Boolean): String? {
        if (plugged || percent != null && percent >= 20) { state = Charge.OK; return null }
        if (percent == null) return null
        val wanted = if (percent <= 5) Charge.CRITICAL else if (percent <= 15) Charge.LOW else Charge.OK
        if (wanted <= state) return null
        state = wanted
        if (now - told[state.ordinal] < REPEAT) return null // such as a loose cable
        told[state.ordinal] = now
        return if (state == Charge.LOW) "Battery low: $percent% left" else "Battery almost empty: $percent% left"
    }

    private companion object { const val REPEAT = 600_000L }
}

/** Notices when something that was there stays away for [patience] ms, and when it is back after that. */
internal class Presence(private val patience: Long) {
    enum class Change { NONE, LOST, BACK }
    private var seen = false
    private var lost = false
    private var awaySince = -1L

    fun reset() { seen = false; lost = false; awaySince = -1 }

    fun update(now: Long, present: Boolean): Change {
        if (present) {
            seen = true
            awaySince = -1
            if (!lost) return Change.NONE
            lost = false
            return Change.BACK
        }
        if (!seen || lost) return Change.NONE
        if (awaySince < 0) awaySince = now
        if (now - awaySince < patience) return Change.NONE
        lost = true
        return Change.LOST
    }
}

/**
 * Watches the phone and what is connected, and keeps the messages about it until there is room to show them. Times
 * are SystemClock.uptimeMillis. Main thread only.
 */
class PhoneStatus {
    /** What a message is about, the most urgent first. A newer message replaces an unseen one about the same. */
    enum class Topic { TRACKING, HEAT, BATTERY, TIMER, HELPER, CONTROLLER }

    private val heatWatch = HeatWatch()
    private val chargeWatch = ChargeWatch()
    private val helperWatch = Presence(3_000) // the app tries again every 1.5 seconds
    private val controllerWatch = Presence(2_000)
    private val waiting = arrayOfNulls<String>(Topic.entries.size)

    val heat get() = heatWatch.state
    val charge get() = chargeWatch.state

    /** VR comes back to the screen: the helper and controllers were let go on purpose. */
    fun restart() {
        helperWatch.reset()
        controllerWatch.reset()
        waiting[Topic.HELPER.ordinal] = null
        waiting[Topic.CONTROLLER.ordinal] = null
    }

    /** Call about once a second. [controllers] is null if unknown. */
    fun update(now: Long, battery: BatteryReading, thermal: Int, helper: Boolean, controllers: Int?) {
        heatWatch.update(now, battery.tenths, thermal, battery.plugged)?.let { note(Topic.HEAT, it) }
        if (heat < Heat.HOT) waiting[Topic.HEAT.ordinal] = null
        chargeWatch.update(now, battery.percent, battery.plugged)?.let { note(Topic.BATTERY, it) }
        if (charge == Charge.OK) waiting[Topic.BATTERY.ordinal] = null
        when (helperWatch.update(now, helper)) {
            Presence.Change.LOST -> note(Topic.HELPER, "The helper stopped: trying to connect again")
            Presence.Change.BACK -> note(Topic.HELPER, "The helper works again")
            Presence.Change.NONE -> {}
        }
        if (controllers == null) return controllerWatch.reset()
        when (controllerWatch.update(now, controllers > 0)) {
            Presence.Change.LOST -> note(Topic.CONTROLLER, "Controller disconnected: turn it on again")
            Presence.Change.BACK -> note(Topic.CONTROLLER, "Controller connected again")
            Presence.Change.NONE -> {}
        }
    }

    fun note(topic: Topic, text: String) { waiting[topic.ordinal] = text }

    /** The next message to show, or null. Call when no other message is shown. */
    fun next(): String? {
        for (i in waiting.indices) waiting[i]?.let { waiting[i] = null; return it }
        return null
    }
}

enum class Concern { NONE, WARN, ALERT }

/** The text below the clock: the battery, and below that the most important problem, or "". */
data class StatusLine(val battery: String, val batteryConcern: Concern, val problem: String, val problemConcern: Concern)

/**
 * Only problems get words, and only the worst one, as there is room for about 14 letters. [helper] is null while it
 * may still be starting, and the others are null if unknown or if it does not matter now.
 */
fun statusLine(battery: BatteryReading, charge: Charge, heat: Heat, tracking: TrackingState,
               helper: Boolean?, controllers: Int?, online: Boolean?): StatusLine {
    val (problem, concern) = when {
        tracking == TrackingState.NONE || tracking == TrackingState.LOST -> "No tracking" to Concern.ALERT
        heat == Heat.VERY_HOT -> "Too hot" to Concern.ALERT
        helper == false -> "No helper" to Concern.WARN
        controllers == 0 -> "No controller" to Concern.WARN
        heat == Heat.HOT -> "Hot" to Concern.WARN
        tracking == TrackingState.POOR -> "Poor tracking" to Concern.WARN
        online == false -> "Offline" to Concern.WARN
        else -> "" to Concern.NONE
    }
    return StatusLine(
        battery.percent?.let { if (battery.charging) "Charging $it%" else "Battery $it%" } ?: "",
        when (charge) { Charge.OK -> Concern.NONE; Charge.LOW -> Concern.WARN; Charge.CRITICAL -> Concern.ALERT },
        problem, concern)
}

/** The number in the helper's line about connected controllers, "J <number>", or null if it is not one. */
fun controllerCount(line: String): Int? =
    if (line.startsWith("J ")) line.substring(2).toIntOrNull()?.takeIf { it in 0..99 } else null

/**
 * Eye image size over its size on screen. The first keeps text sharp under lens correction, the second has 64% of its
 * pixels and the third 41%. [slow] is [FramePace.slow].
 */
fun eyeImageScale(heat: Heat, slow: Boolean): Float =
    when (min(2, min(2, heat.ordinal) + if (slow) 1 else 0)) { 0 -> 1.25f; 1 -> 1f; else -> 0.8f }

/**
 * Decides from the time between frames whether a smaller eye image is worth it. If that does not help, something else
 * is slow, and the image becomes sharp again. GL thread only, except [slow].
 */
class FramePace {
    /** Whether to draw fewer pixels. */
    @Volatile var slow = false
        private set
    private var last = 0L
    private var windowStart = 0L
    private var frames = 0
    private var late = 0
    private var badWindows = 0 // in a row
    private var trying = false // not known yet whether fewer pixels help
    private var changed = 0L
    private var notBefore = Long.MIN_VALUE
    private var wait = FIRST_WAIT

    /** Forgets the running measurement, such as after a pause. */
    fun pause() { last = 0L; badWindows = 0 }

    /** Call for each frame with System.nanoTime and the display's time per frame, both in nanoseconds. */
    fun frame(now: Long, period: Long) {
        val gap = now - last
        val first = last == 0L || gap <= 0 || gap > PAUSE
        last = now
        if (first) { windowStart = now; frames = 0; late = 0; badWindows = 0; return }
        frames++
        if (gap > max(period, SIXTIETH) * 3 / 2) late++
        if (now - windowStart < WINDOW) return
        val bad = late * 5 > frames
        windowStart = now
        frames = 0
        late = 0
        badWindows = if (bad) badWindows + 1 else 0
        if (!slow) {
            if (badWindows < 2 || now < notBefore) return
            // Slow again soon after going back to sharp: stay with fewer pixels longer.
            wait = if (changed != 0L && now - changed < SETTLED) min(wait * 2, LONGEST_WAIT) else FIRST_WAIT
            trying = true
            change(now, true)
        } else if (trying) {
            if (!bad) trying = false
            else if (badWindows >= 2) { notBefore = now + REST; change(now, false) }
        } else if (!bad && now - changed >= wait) change(now, false)
    }

    private fun change(now: Long, to: Boolean) { slow = to; changed = now; badWindows = 0 }

    private companion object {
        const val SECOND = 1_000_000_000L
        const val SIXTIETH = SECOND / 60 // smooth enough on faster displays too
        const val PAUSE = SECOND / 2
        const val WINDOW = 5 * SECOND
        const val FIRST_WAIT = 60 * SECOND
        const val LONGEST_WAIT = 960 * SECOND
        const val SETTLED = 300 * SECOND
        const val REST = 600 * SECOND
    }
}
