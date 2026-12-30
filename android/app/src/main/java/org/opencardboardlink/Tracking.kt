package org.opencardboardlink

import kotlin.math.*

/** What head tracking is made from, best first. All of it is rotation only: no sensor here gives a position. */
enum class TrackingSource {
    /** The phone's own fusion without the magnetometer, so metal and magnets nearby do not matter. */
    GAME_ROTATION,
    ROTATION,
    /** Our fusion. Up is corrected by gravity, but left and right drift slowly. */
    GYRO_GRAVITY,
    /** Without a gyroscope: slow and shaky, and cannot be predicted. */
    GRAVITY_MAGNET,
    NONE;

    companion object {
        fun choose(game: Boolean, rotation: Boolean, gyro: Boolean, accelerometer: Boolean, magnetometer: Boolean) = when {
            game -> GAME_ROTATION
            rotation -> ROTATION
            gyro && accelerometer -> GYRO_GRAVITY
            accelerometer && magnetometer -> GRAVITY_MAGNET
            else -> NONE
        }
    }
}

/**
 * Head rotation from sensor samples, predicted to when it will be seen. Samples come on the sensor thread, and
 * [view] is read on the GL thread. The lock is only held for a few calculations.
 *
 * Sample arguments are the event's values, its timestamp, and when it arrived. Arrival and [view]'s time are both
 * SystemClock.elapsedRealtimeNanos. Quaternions (w, x, y, z) turn device axes into Android's z-up world.
 */
class Tracker {
    private var source = TrackingSource.NONE
    private val poseClock = SampleClock()
    private val gyroClock = SampleClock()
    private val gravityClock = SampleClock()
    private val magnetClock = SampleClock()
    private val q = doubleArrayOf(1.0, 0.0, 0.0, 0.0)
    private val spin = DoubleArray(3) // rad/s around the device's axes
    private var poseTime = 0L
    private var spinTime = 0L
    private var ready = false // there is a pose to show
    private var level = false // gravity has been seen since the start
    private var north = false // so has the magnetic field
    private val up = DoubleArray(3)

    // Used by [view] only
    private val ahead = DoubleArray(4)
    private val screen = FloatArray(9)

    /** The display's rotation from its natural orientation, as in Surface.ROTATION_0 to ROTATION_270 (0 to 3). */
    @Volatile var turn = 1

    /** When the last sample arrived that keeps the pose up to date, or 0 if none has since [start]. */
    @get:Synchronized var lastArrival = 0L
        private set

    /** Before registering sensors. The last pose is shown until there is a new one. */
    @Synchronized fun start(source: TrackingSource) {
        this.source = source
        poseClock.reset()
        gyroClock.reset()
        gravityClock.reset()
        magnetClock.reset()
        spin.fill(0.0)
        spinTime = 0
        lastArrival = 0
        level = false
        north = false
    }

    /** A sample of either rotation vector sensor. */
    @Synchronized fun rotation(values: FloatArray, timestamp: Long, arrival: Long) {
        if (source != TrackingSource.GAME_ROTATION && source != TrackingSource.ROTATION) return
        if (!usable(values, 1.1f)) return
        val x = values[0].toDouble()
        val y = values[1].toDouble()
        val z = values[2].toDouble()
        val vector = x * x + y * y + z * z
        // The fourth value is missing on some phones, so it is only used if it completes the quaternion.
        val given = if (values.size > 3 && values[3].isFinite()) values[3].toDouble() else 0.0
        val w = if (abs(vector + given * given - 1) < 0.05) given else {
            if (vector > 1.05) return
            sqrt(max(0.0, 1 - vector))
        }
        val time = poseClock.time(timestamp, arrival)
        if (time == SampleClock.DROP) return
        q[0] = w; q[1] = x; q[2] = y; q[3] = z
        normalize(q)
        poseTime = time
        ready = true
        lastArrival = arrival
    }

    @Synchronized fun gyro(values: FloatArray, timestamp: Long, arrival: Long) {
        if (!usable(values, MAX_SPIN)) return
        val time = gyroClock.time(timestamp, arrival)
        if (time == SampleClock.DROP) return
        for (i in 0..2) spin[i] = values[i].toDouble()
        spinTime = time
        if (source != TrackingSource.GYRO_GRAVITY || !level) return
        val step = gyroClock.step
        // What happened in a longer gap is unknown. Gravity corrects up again.
        if (step <= MAX_STEP) rotate(q, spin[0] * step, spin[1] * step, spin[2] * step, true)
        poseTime = time
        ready = true
        lastArrival = min(arrival, gravityClock.arrival)
    }

    /** Accelerometer, m/s². */
    @Synchronized fun gravity(values: FloatArray, timestamp: Long, arrival: Long) {
        if (source != TrackingSource.GYRO_GRAVITY && source != TrackingSource.GRAVITY_MAGNET) return
        if (!usable(values, 200f)) return
        val time = gravityClock.time(timestamp, arrival)
        if (time == SampleClock.DROP) return
        if (source == TrackingSource.GRAVITY_MAGNET && north) {
            lastArrival = min(arrival, magnetClock.arrival)
            poseTime = time
        }
        toWorld(values)
        val size = sqrt(up[0] * up[0] + up[1] * up[1] + up[2] * up[2])
        if (abs(size - GRAVITY) > GRAVITY * 0.2) return // the head is speeding up, so this is not just gravity
        val side = hypot(up[0], up[1])
        val angle = atan2(side, up[2]) * share(gravityClock, level)
        // Around the axis that brings what the phone feels as up to the world's up. Upside down, any will do.
        if (side > 1e-6) rotate(q, up[1] / side * angle, -up[0] / side * angle, 0.0, false)
        else rotate(q, angle, 0.0, 0.0, false)
        level = true
    }

    /** Magnetometer, µT. */
    @Synchronized fun magnet(values: FloatArray, timestamp: Long, arrival: Long) {
        if (source != TrackingSource.GRAVITY_MAGNET || !level || !usable(values, 10_000f)) return
        val time = magnetClock.time(timestamp, arrival)
        if (time == SampleClock.DROP) return
        toWorld(values)
        if (hypot(up[0], up[1]) < 1) return // points straight down, so there is no north in it
        rotate(q, 0.0, 0.0, atan2(up[0], up[1]) * share(magnetClock, north), false)
        north = true
        poseTime = time
        ready = true
        lastArrival = min(arrival, gravityClock.arrival)
    }

    /**
     * The rotation as measured, for the PC, which predicts by itself: [q] as w, x, y, z and [rates] in rad/s around the
     * device's axes, or 0 if they are not known. Returns when it was measured, or 0 if there was no sample yet.
     */
    @Synchronized fun measured(q: DoubleArray, rates: DoubleArray): Long {
        if (!ready) return 0
        this.q.copyInto(q)
        if (abs(poseTime - spinTime) <= STALE) spin.copyInto(rates) else rates.fill(0.0)
        return poseTime
    }

    /**
     * Writes the view matrix expected at [time] into [out], as [Pose.viewFromSensor] does. False, with [out]
     * unchanged, if there was no sample yet. Only one thread may call this.
     */
    fun view(time: Long, out: FloatArray): Boolean {
        synchronized(this) {
            if (!ready) return false
            q.copyInto(ahead)
            val speed = sqrt(spin[0] * spin[0] + spin[1] * spin[1] + spin[2] * spin[2])
            // If samples stop, the limit makes the view stand still instead of turning on.
            if (speed > STILL && abs(poseTime - spinTime) <= STALE) {
                val seconds = (time - poseTime).coerceIn(0, MAX_AHEAD) / 1e9 * trust(speed)
                rotate(ahead, spin[0] * seconds, spin[1] * seconds, spin[2] * seconds, true)
            }
        }
        val (w, x, y, z) = ahead
        val turn = turn // may change meanwhile
        // The device's x and y axes in the world, then the screen's, which are turned against them.
        for (row in 0..2) {
            val right: Double
            val top: Double
            val front: Double
            when (row) {
                0 -> { right = 1 - 2 * (y * y + z * z); top = 2 * (x * y - w * z); front = 2 * (x * z + w * y) }
                1 -> { right = 2 * (x * y + w * z); top = 1 - 2 * (x * x + z * z); front = 2 * (y * z - w * x) }
                else -> { right = 2 * (x * z - w * y); top = 2 * (y * z + w * x); front = 1 - 2 * (x * x + y * y) }
            }
            screen[row * 3] = when (turn) { 0 -> right; 1 -> -top; 2 -> -right; else -> top }.toFloat()
            screen[row * 3 + 1] = when (turn) { 0 -> top; 1 -> right; 2 -> -top; else -> -right }.toFloat()
            screen[row * 3 + 2] = front.toFloat()
        }
        Pose.viewFromSensor(screen, out)
        return true
    }

    /** How much of the remaining error a sample corrects: all of it at first. */
    private fun share(clock: SampleClock, started: Boolean): Double {
        if (!started) return 1.0
        val settle = if (source == TrackingSource.GYRO_GRAVITY) 1.0 else 0.2 // seconds
        return 1 - exp(-min(clock.step, MAX_STEP) / settle)
    }

    /** Turns a vector in device axes into the world's, in [up]. */
    private fun toWorld(v: FloatArray) {
        val (w, x, y, z) = q
        val a = v[0].toDouble()
        val b = v[1].toDouble()
        val c = v[2].toDouble()
        up[0] = (1 - 2 * (y * y + z * z)) * a + 2 * (x * y - w * z) * b + 2 * (x * z + w * y) * c
        up[1] = 2 * (x * y + w * z) * a + (1 - 2 * (x * x + z * z)) * b + 2 * (y * z - w * x) * c
        up[2] = 2 * (x * z - w * y) * a + 2 * (y * z + w * x) * b + (1 - 2 * (x * x + y * y)) * c
    }

    companion object {
        /** The furthest a pose is predicted, sample age included. Errors grow with the square of this. */
        const val MAX_AHEAD = 50_000_000L
        private const val STALE = 50_000_000L // between a pose and the spin used with it
        private const val MAX_STEP = 0.1 // seconds
        private const val MAX_SPIN = 50f // rad/s, more than phone gyroscopes measure
        private const val GRAVITY = 9.81
        private const val STILL = 0.03 // rad/s, where only noise is left
        private const val MOVING = 0.15 // rad/s, from where the spin is fully used

        /** From starting to draw until the image is seen: two frames. An estimate, not measured on any phone. */
        fun displayLead(refreshRate: Float): Long {
            val rate = if (refreshRate.isFinite() && refreshRate >= 30f) refreshRate else 60f
            return (2e9 / rate).toLong().coerceAtMost(40_000_000L)
        }

        /** Fades prediction in, so that a still head does not shake and a slow start does not jerk. */
        private fun trust(speed: Double): Double {
            val t = ((speed - STILL) / (MOVING - STILL)).coerceIn(0.0, 1.0)
            return t * t * (3 - 2 * t)
        }

        private fun usable(v: FloatArray, limit: Float) = v.size >= 3 &&
            abs(v[0]) <= limit && abs(v[1]) <= limit && abs(v[2]) <= limit // false for NaN

        /** Turns [q] by a rotation vector in radians, given in the device's axes ([own]) or the world's. */
        private fun rotate(q: DoubleArray, x: Double, y: Double, z: Double, own: Boolean) {
            val angle = sqrt(x * x + y * y + z * z)
            val s = if (angle < 1e-9) 0.5 else sin(angle / 2) / angle
            val w = cos(angle / 2)
            val a = x * s
            val b = y * s
            val c = z * s
            val (qw, qx, qy, qz) = q
            val side = if (own) 1 else -1 // the order only changes the sign of the cross product
            q[0] = qw * w - qx * a - qy * b - qz * c
            q[1] = qw * a + qx * w + side * (qy * c - qz * b)
            q[2] = qw * b + qy * w + side * (qz * a - qx * c)
            q[3] = qw * c + qz * w + side * (qx * b - qy * a)
            normalize(q)
        }

        private fun normalize(q: DoubleArray) {
            val size = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
            for (i in 0..3) q[i] /= size
        }
    }
}

/**
 * Puts one sensor's timestamps on the clock of their arrival. Some phones count them from another moment, so the
 * difference is taken from the samples that arrived soonest.
 */
internal class SampleClock {
    private var last = 0L
    private var bad = 0
    private var byArrival = false // the timestamps cannot be used
    private var least = Long.MAX_VALUE // arrival minus timestamp, in this window and the one before
    private var leastBefore = Long.MAX_VALUE
    private var window = 0L

    /** Seconds from the sample before to this one, or 0 for the first. */
    var step = 0.0
        private set
    /** When the last used sample arrived. */
    var arrival = 0L
        private set

    fun reset() {
        last = 0
        bad = 0
        byArrival = false
        step = 0.0
        arrival = 0
        least = Long.MAX_VALUE
        leastBefore = Long.MAX_VALUE
    }

    /** The sample's time, or [DROP] if it is a repeat or older than the last. */
    fun time(timestamp: Long, arrival: Long): Long {
        if (!byArrival && (timestamp <= 0 || timestamp <= last)) {
            if (timestamp > 0 && last - timestamp > SECOND) reset() // the clock was set back
            else if (++bad < 10) return DROP
            else { reset(); byArrival = true }
        }
        val stamp = if (byArrival) arrival else timestamp
        if (stamp <= last) return DROP
        step = if (last == 0L) 0.0 else (stamp - last) / 1e9
        last = stamp
        bad = 0
        this.arrival = arrival
        if (byArrival) return arrival

        val late = arrival - timestamp
        val known = min(least, leastBefore)
        if (known == Long.MAX_VALUE || late - known > SECOND / 2) { // the first, or the clocks moved apart
            least = late
            leastBefore = Long.MAX_VALUE
            window = arrival
        } else if (arrival - window > 2 * SECOND) {
            leastBefore = least
            least = late
            window = arrival
        } else least = min(least, late)
        val soonest = min(least, leastBefore)
        // A small delay is a real one, on the same clock.
        return if (soonest in 0..SECOND / 10) timestamp else min(arrival, timestamp + soonest)
    }

    companion object {
        const val DROP = Long.MIN_VALUE
        private const val SECOND = 1_000_000_000L
    }
}

enum class TrackingState { NONE, LOST, POOR, GOOD }

/** Decides when tracking has become worse or better, slowly enough to show a message for each change. Main thread. */
class TrackingHealth {
    /** Taken to be good until something else is known. */
    var state = TrackingState.GOOD
        private set
    private var source = TrackingSource.NONE
    private var started = 0L
    private var next = TrackingState.GOOD
    private var since = 0L
    @Volatile private var unreliable = false
    @Volatile private var rated = false // some phones report "unreliable" always, which says nothing

    fun start(source: TrackingSource, now: Long) {
        this.source = source
        started = now
        next = state
        unreliable = false
        rated = false
    }

    /** While VR is out of sight, and when it comes back: missing samples do not count until now. */
    fun hold(now: Long) { started = now }

    /** The accuracy of the rotation sensor, as in SensorManager.SENSOR_STATUS_*. From any thread. */
    fun accuracy(status: Int) {
        if (status > 0) rated = true
        unreliable = status <= 0
    }

    /** Call regularly with [Tracker.lastArrival]. True when [state] has changed. */
    fun update(now: Long, lastArrival: Long): Boolean {
        val silent = now - max(started, lastArrival)
        val wanted = when {
            source == TrackingSource.NONE -> TrackingState.NONE
            silent > (if (lastArrival == 0L) FIRST_SAMPLE else LOST_AFTER) -> TrackingState.LOST
            lastArrival == 0L -> return false // still starting
            source == TrackingSource.GRAVITY_MAGNET || unreliable && rated -> TrackingState.POOR
            else -> TrackingState.GOOD
        }
        if (wanted != next) { next = wanted; since = now }
        if (wanted == state) return false
        val wait = when (wanted) {
            TrackingState.NONE, TrackingState.LOST -> 0L
            TrackingState.POOR -> 3_000_000_000L
            TrackingState.GOOD -> 2_000_000_000L
        }
        if (now - since < wait) return false
        state = wanted
        return true
    }

    /** What to tell the user about a change to [state]. */
    fun message() = when (state) {
        TrackingState.NONE -> "This phone has no motion sensor for head tracking"
        TrackingState.LOST -> "Head tracking stopped: the motion sensor sends nothing"
        TrackingState.POOR ->
            if (source == TrackingSource.GRAVITY_MAGNET) "No gyroscope: head tracking is slow and shaky"
            else "Head tracking is inaccurate"
        TrackingState.GOOD -> "Head tracking works again"
    }

    private companion object {
        const val FIRST_SAMPLE = 2_000_000_000L
        const val LOST_AFTER = 500_000_000L
    }
}

/** When to start silent sensors again: after 2 seconds, then waiting twice as long each time, up to a minute. */
class SensorRestart {
    private var wait = 0L // 0 while nothing is lost
    private var at = 0L

    /** Call regularly, in elapsedRealtimeNanos. */
    fun due(now: Long, state: TrackingState, lastArrival: Long): Boolean {
        if (state != TrackingState.LOST) { wait = 0; return false }
        if (wait == 0L) { wait = FIRST; at = now + wait; return false }
        if (now < at || lastArrival != 0L && now - lastArrival < SILENT) return false // or they already work again
        wait = min(wait * 2, LONGEST)
        at = now + wait
        return true
    }

    private companion object {
        const val FIRST = 2_000_000_000L
        const val LONGEST = 60_000_000_000L
        const val SILENT = 1_000_000_000L
    }
}
