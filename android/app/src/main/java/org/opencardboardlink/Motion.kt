package org.opencardboardlink

import java.util.Locale
import kotlin.math.*

/*
 * Pointing with a Joy-Con or Pro Controller. Rotation only: a gyroscope and gravity give no position. The helper reads
 * the controller and sends rays, and the app aims with them ([Beam]). No Android dependencies, so it is unit tested.
 *
 * What the controllers send and accept is described by dekuNukem's Nintendo_Switch_Reverse_Engineering notes, and was
 * compared with Linux's hid-nintendo and SDL.
 *
 * Controller axes are x to the end with L, R, ZL and ZR, y to the left and z out of the buttons.
 */

enum class JoyCon(private val product: Int, val title: String) {
    LEFT(0x2006, "Left Joy-Con"), RIGHT(0x2007, "Right Joy-Con"), PRO(0x2009, "Pro Controller");

    companion object {
        /** The controller with these numbers of a maker and product, or null. */
        fun of(vendor: Int, product: Int) = values().firstOrNull { vendor == 0x057e && it.product == product }

        /** The controller with this Bluetooth name, or null. */
        fun named(name: String?): JoyCon? = when (name) {
            "Joy-Con (L)" -> LEFT
            "Joy-Con (R)" -> RIGHT
            "Pro Controller" -> PRO
            else -> null
        }

        /**
         * The controller that a HID device's uevent file describes, or null if it is none of ours. Only these may be
         * written to. Bluetooth only (bus 5), as they need another greeting over USB.
         */
        fun of(uevent: String): JoyCon? {
            val id = Regex("^HID_ID=0005:0000057E:0000([0-9A-F]{4})$", setOf(RegexOption.MULTILINE, RegexOption.IGNORE_CASE))
                .find(uevent)?.groupValues?.get(1)?.toInt(16)
            return values().firstOrNull { it.product == id }
        }

        /** Whether the kernel's own driver has the device. It reads motion itself and must not be disturbed. */
        fun hasDriver(uevent: String) = Regex("^DRIVER=.*nintendo", RegexOption.MULTILINE).containsMatchIn(uevent)
    }
}

/** Turns samples of one controller into the line "Z name yaw pitch": radians, right and up are positive. Not thread safe. */
class MotionRay(private val name: String) {
    private var w = 1.0 // the rotation from controller axes to a world with z up
    private var x = 0.0
    private var y = 0.0
    private var z = 0.0
    private var ready = false
    private var age = 0.0

    private val mean = DoubleArray(3)
    private val spread = DoubleArray(3)
    private val bias = DoubleArray(3) // what the gyroscope reports at rest
    private val table = DoubleArray(3) // the same, as last seen while it lay still
    private var rested = false // it has lain still
    private var calm = 0.0 // seconds without movement
    private var held = 0.0 // seconds in a hand that does not turn it
    private val latest = DoubleArray(3) // rotation

    private var pending = 0.0 // seconds since the last smoothing
    private var speed = 0.0
    private var yaw = 0f
    private var pitch = 0f
    private var tilt = 0f
    private var tilting = 0.0 // its speed
    private var smooth = false
    private var sentYaw = Float.NaN
    private var sentPitch = 0f
    private var sentTilt = 0f

    /** Rotation in rad/s and acceleration in g, over the last [seconds]. */
    fun sample(gx: Double, gy: Double, gz: Double, ax: Double, ay: Double, az: Double, seconds: Double) {
        if (seconds <= 0 || seconds > 0.2) return // nothing is known about a longer gap
        val pull = sqrt(ax * ax + ay * ay + az * az)
        if (!ready) { if (pull > 0.5) level(ax / pull, ay / pull, az / pull); return }
        age += seconds
        pending += seconds
        val still = rest(gx, gy, gz, pull, seconds)
        latest[0] = gx; latest[1] = gy; latest[2] = gz
        var rx = if (still) 0.0 else gx - bias[0]
        var ry = if (still) 0.0 else gy - bias[1]
        var rz = if (still) 0.0 else gz - bias[2]
        speed = hypot(ry, rz) // turning around x does not move the ray
        tilting = speed + abs(rx)

        // Gravity slowly corrects which way is up, less so while the hand accelerates. It says nothing about yaw.
        val trust = (1 - abs(pull - 1) / 0.15).coerceAtLeast(0.0) / (1 + speed)
        if (trust > 0) {
            val gain = trust * (if (age < 1) 5.0 else 0.7) / pull
            val ux = 2 * (x * z - w * y)
            val uy = 2 * (y * z + w * x)
            val uz = 1 - 2 * (x * x + y * y)
            rx += (ay * uz - az * uy) * gain
            ry += (az * ux - ax * uz) * gain
            rz += (ax * uy - ay * ux) * gain
        }
        turn(rx, ry, rz, seconds)
    }

    /**
     * Samples of the last [seconds] were lost, and the next one is this rotation in rad/s. A hand turns on much as before for a
     * moment, but nothing is known about the middle of a longer gap.
     */
    fun bridge(gx: Double, gy: Double, gz: Double, seconds: Double) {
        if (!ready || seconds <= 0) return
        pending += seconds
        val known = min(seconds, BRIDGE)
        turn((latest[0] + gx) / 2 - bias[0], (latest[1] + gy) / 2 - bias[1], (latest[2] + gz) / 2 - bias[2], known)
    }

    private fun level(ax: Double, ay: Double, az: Double) {
        if (az > -0.99) { w = 1 + az; x = ay; y = -ax; z = 0.0 } else { w = 0.0; x = 1.0; y = 0.0; z = 0.0 }
        normalize()
        ready = true
    }

    private fun turn(rx: Double, ry: Double, rz: Double, seconds: Double) {
        val rate = sqrt(rx * rx + ry * ry + rz * rz)
        if (rate < 1e-9) return
        val half = rate * seconds / 2
        val s = sin(half) / rate
        val c = cos(half)
        val a = rx * s
        val b = ry * s
        val d = rz * s
        val nw = w * c - x * a - y * b - z * d
        val nx = w * a + x * c + y * d - z * b
        val ny = w * b - x * d + y * c + z * a
        val nz = w * d + x * b - y * a + z * c
        w = nw; x = nx; y = ny; z = nz
        normalize()
    }

    private fun normalize() {
        val length = sqrt(w * w + x * x + y * y + z * z)
        w /= length; x /= length; y /= length; z /= length
    }

    /**
     * Whether the controller lies still. Then the gyroscope's error is what it reports, and is learned. In a hand that holds it
     * calmly, the average is nearly that error too. As it may also be slow aiming, that is learned slowly, and after the
     * controller has lain still only a little around what was seen then.
     */
    private fun rest(gx: Double, gy: Double, gz: Double, pull: Double, seconds: Double): Boolean {
        val part = 1 - exp(-seconds / 0.3)
        var steady = abs(pull - 1) < 0.1
        var gentle = steady
        val most = if (rested) MAX_BIAS else MAX_FIRST_BIAS
        for (i in 0..2) {
            val rate = if (i == 0) gx else if (i == 1) gy else gz
            val off = rate - mean[i]
            val usual = if (rested) table[i] else 0.0
            mean[i] += off * part
            spread[i] += (off * off - spread[i]) * part
            if (spread[i] > STEADY * STEADY || abs(off) > 4 * STEADY || abs(mean[i] - usual) > most) steady = false
            if (spread[i] > GENTLE * GENTLE || abs(off) > 4 * GENTLE || abs(mean[i] - usual) > MAX_BIAS) gentle = false
        }
        calm = if (steady) calm + seconds else 0.0
        held = if (gentle) held + seconds else 0.0
        if (calm < 1) {
            if (held > 1.5) for (i in 0..2) {
                bias[i] += (mean[i] - bias[i]) * (1 - exp(-seconds / 6))
                if (rested) bias[i] = bias[i].coerceIn(table[i] - WANDER, table[i] + WANDER)
            }
            return false
        }
        val learned = 1 - exp(-seconds)
        for (i in 0..2) { bias[i] += (mean[i] - bias[i]) * learned; table[i] = bias[i] }
        if (calm > 3) rested = true
        return true
    }

    /** The line to send, or null if the ray has not moved or the last one was sent just now. */
    fun line(): String? {
        if (!ready || pending < INTERVAL) return null
        val up = (2 * (x * z - w * y)).coerceIn(-1.0, 1.0)
        val nextPitch = asin(up).toFloat()
        // Pointing straight up or down has no yaw.
        val nextYaw = if (abs(up) > 0.98 && smooth) yaw else -atan2(2 * (x * y + w * z), 1 - 2 * (y * y + z * z)).toFloat()
        val nextTilt = if (abs(up) > 0.98 && smooth) tilt else atan2(2 * (y * z + w * x), 1 - 2 * (x * x + y * y)).toFloat()
        // As in a "one euro" filter: steady while it is slow, without delay while it is fast.
        val part = part(speed)
        yaw = wrap(yaw + wrap(nextYaw - yaw) * part)
        pitch += (nextPitch - pitch) * part
        tilt = wrap(tilt + wrap(nextTilt - tilt) * part(tilting))
        smooth = true
        pending = 0.0
        if (abs(wrap(yaw - sentYaw)) < 5e-4f && abs(pitch - sentPitch) < 5e-4f && abs(wrap(tilt - sentTilt)) < 5e-3f) return null
        sentYaw = yaw
        sentPitch = pitch
        sentTilt = tilt
        return "Z $name ${step(yaw)} ${step(pitch)} ${step(tilt)}"
    }

    private fun part(speed: Double) = if (smooth) (1 - exp(-2 * PI * (SLOWEST + QUICKER * speed) * pending)).toFloat() else 1f

    private fun step(angle: Float) = Math.round(angle * 10000) / 10000f

    private companion object {
        const val STEADY = 0.01 // rad/s, about half a degree per second
        const val GENTLE = 0.035 // rad/s, as a calm hand trembles
        const val MAX_BIAS = 0.09 // rad/s: more than that is slow movement
        const val MAX_FIRST_BIAS = 0.26 // rad/s: a controller whose zero point could not be read may be that far off
        const val WANDER = 0.01 // rad/s, as it warms up
        const val BRIDGE = 0.12 // seconds
        const val INTERVAL = 0.012 // seconds: every report of a Joy-Con, every second one of a Pro Controller
        const val SLOWEST = 1.5 // Hz
        const val QUICKER = 8.0 // Hz per rad/s
    }
}

/** The motion sensors of a Nintendo controller, as an input device of the kernel's hid-nintendo driver. */
class MotionDevice(val path: String, val name: String, val perDegree: Double, val perG: Double) {
    companion object {
        /** Those in `getevent -pil` output. */
        fun parse(getevent: String): List<MotionDevice> = getevent.split("add device").mapNotNull { block ->
            val path = Regex("/dev/input/event\\d+").find(block)?.value ?: return@mapNotNull null
            val name = Regex("name:\\s*\"(.*?)\\s*\\(?IMU\\)?\"").find(block)?.groupValues?.get(1) ?: return@mapNotNull null
            if (!Regex("vendor\\s+057e").containsMatchIn(block)) return@mapNotNull null
            fun resolution(axis: String) =
                Regex("\\b$axis\\s*:.*resolution (\\d+)").find(block)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it > 0 }
            MotionDevice(path, name.replace(' ', '_'), resolution("ABS_RX") ?: 14247.0, resolution("ABS_X") ?: 4096.0)
        }
    }
}

/** Reads the evdev events of a [MotionDevice]. The driver has calibrated them and turned the axes. Not thread safe. */
class MotionReader(private val device: MotionDevice) {
    private val ray = MotionRay(device.name)
    private val values = IntArray(6) // acceleration, then rotation
    private var stamp = 0
    private var last = 0
    private var stamped = false
    private var started = false

    fun event(type: Int, code: Int, value: Int): String? {
        if (type == 3 && code in 0..5) values[code] = value
        else if (type == 4 && code == 5) { stamp = value; stamped = true } // MSC_TIMESTAMP, in microseconds
        else if (type == 0 && code == 0) {
            // The difference is right when the counter wraps around, too.
            val seconds = if (!stamped) 0.005 else if (started) (stamp - last) / 1e6 else 0.0
            last = stamp
            started = true
            val spin = Math.toRadians(1 / device.perDegree)
            ray.sample(values[3] * spin, values[4] * spin, values[5] * spin,
                values[0] / device.perG, values[1] / device.perG, values[2] / device.perG, seconds)
            return ray.line()
        }
        return null
    }
}

/** Zero point and scale of a controller's motion sensors, from its flash memory. */
class MotionCalibration private constructor(private val block: ByteArray?) {
    // Four groups of three numbers: acceleration zero and scale, rotation zero and scale.
    private fun number(group: Int, axis: Int) = le16(block!!, (group * 3 + axis) * 2)
    val gyroZero = IntArray(3) { if (block == null) 0 else number(2, it) }
    /** rad/s and g per step. */
    val gyroScale = DoubleArray(3) { Math.toRadians(936.0 / if (block == null) 13371 else number(3, it) - number(2, it)) }
    val pullScale = DoubleArray(3) { 4.0 / if (block == null) 16384 else number(1, it) - number(0, it) }

    companion object {
        val DEFAULT = MotionCalibration(null)

        /** Null if the 24 bytes at [from] make no sense, as in erased memory. */
        fun parse(bytes: ByteArray, from: Int): MotionCalibration? {
            if (bytes.size < from + 24) return null
            fun number(group: Int, axis: Int) = le16(bytes, from + (group * 3 + axis) * 2)
            for (axis in 0..2) {
                if (number(1, axis) - number(0, axis) !in 12000..21000 || abs(number(2, axis)) > 1500 ||
                    number(3, axis) - number(2, axis) !in 10000..17000) return null
            }
            return MotionCalibration(bytes.copyOfRange(from, from + 24))
        }
    }
}

/** Middle and reach of an analog stick, from the controller's flash memory. */
class StickCalibration(private val x: IntArray, private val y: IntArray) { // each lowest, middle and highest
    fun horizontal(raw: Int) = position(raw, x)
    fun vertical(raw: Int) = position(raw, y)

    private fun position(raw: Int, axis: IntArray): Float {
        val reach = if (raw > axis[1]) axis[2] - axis[1] else axis[1] - axis[0]
        return ((raw - axis[1]).toFloat() / reach).coerceIn(-1f, 1f)
    }

    companion object {
        val DEFAULT = StickCalibration(intArrayOf(500, 2000, 3500), intArrayOf(500, 2000, 3500))

        /** Null if the 9 bytes at [from] make no sense. The two sticks order them differently. */
        fun parse(bytes: ByteArray, from: Int, right: Boolean): StickCalibration? {
            if (bytes.size < from + 9) return null
            val middle = if (right) from else from + 3
            val below = if (right) from + 3 else from + 6
            val above = if (right) from + 6 else from
            fun axis(read: (ByteArray, Int) -> Int): IntArray? {
                val at = read(bytes, middle)
                val low = at - read(bytes, below)
                val high = at + read(bytes, above)
                return intArrayOf(low, at, high).takeIf { at in 1000..3100 && at - low in 300..2500 && high - at in 300..2500 }
            }
            return StickCalibration(axis(::low12) ?: return null, axis(::high12) ?: return null)
        }
    }
}

private fun u8(bytes: ByteArray, at: Int) = bytes[at].toInt() and 0xff
private fun le16(bytes: ByteArray, at: Int) = (u8(bytes, at) or (u8(bytes, at + 1) shl 8)).toShort().toInt()
/** The two 12-bit numbers in three bytes. */
private fun low12(bytes: ByteArray, at: Int) = u8(bytes, at) or ((u8(bytes, at + 1) and 0xf) shl 8)
private fun high12(bytes: ByteArray, at: Int) = (u8(bytes, at + 1) shr 4) or (u8(bytes, at + 2) shl 4)

/**
 * Turns the buttons and sticks of a full report into the evdev events that the generic driver makes of a simple one, as
 * it makes none of full reports. So a layout works with and without motion. In simple reports a Joy-Con's buttons
 * and stick are meant for holding it sideways.
 */
class JoyConButtons(private val kind: JoyCon, private val pad: Pad) {
    private val reader = PadReader(pad)
    private var before = 0
    private var started = false
    private var hatX = 0
    private var hatY = 0
    var left = StickCalibration.DEFAULT
    var right = StickCalibration.DEFAULT

    /** [bytes] must have the first 12 of a full report. What is held in the first report is noted, but not sent. */
    fun read(bytes: ByteArray, send: (String) -> Unit) {
        val quiet = !started
        started = true
        fun event(type: Int, code: Int, value: Int) { reader.event(type, code, value)?.let { if (!quiet) send(it) } }
        val now = u8(bytes, 3) or (u8(bytes, 4) shl 8) or (u8(bytes, 5) shl 16)
        val changed = now xor before
        before = now
        if (changed != 0) for ((bit, code) in BUTTONS.getValue(kind)) if (changed and bit != 0) event(1, code, if (now and bit != 0) 1 else 0)
        if (kind == JoyCon.PRO) {
            event(3, 16, (if (now and 0x040000 != 0) 1 else 0) - (if (now and 0x080000 != 0) 1 else 0))
            event(3, 17, (if (now and 0x010000 != 0) 1 else 0) - (if (now and 0x020000 != 0) 1 else 0))
            fun axis(code: Int, position: Float) {
                val range = pad.ranges[code] ?: return
                event(3, code, (range.first + (position + 1) / 2 * (range.last - range.first)).roundToInt())
            }
            axis(0, left.horizontal(low12(bytes, 6)))
            axis(1, -left.vertical(high12(bytes, 6)))
            axis(3, right.horizontal(low12(bytes, 9)))
            axis(4, -right.vertical(high12(bytes, 9)))
            return
        }
        val at = if (kind == JoyCon.LEFT) 6 else 9
        val stick = if (kind == JoyCon.LEFT) left else right
        val turned = if (kind == JoyCon.LEFT) -1 else 1 // the way it is held sideways
        hatX = DualSense.stick(hatX, turned * stick.vertical(high12(bytes, at)))
        hatY = DualSense.stick(hatY, turned * stick.horizontal(low12(bytes, at)))
        event(3, 16, hatX)
        event(3, 17, hatY)
    }

    private companion object {
        // Bits of bytes 3 (right half), 4 (shared) and 5 (left half), and the generic driver's codes.
        val BUTTONS = mapOf(
            JoyCon.LEFT to listOf(0x080000 to 304, 0x010000 to 305, 0x020000 to 306, 0x040000 to 307, // left, down, up, right
                0x200000 to 308, 0x100000 to 309, 0x000100 to 312, 0x000800 to 314, 0x002000 to 317, // SL, SR, -, stick, Capture
                0x400000 to 318, 0x800000 to 319), // L, ZL
            JoyCon.RIGHT to listOf(0x000008 to 304, 0x000002 to 305, 0x000004 to 306, 0x000001 to 307, // A, X, B, Y
                0x000020 to 308, 0x000010 to 309, 0x000200 to 313, 0x000400 to 315, 0x001000 to 316, // SL, SR, +, stick, Home
                0x000040 to 318, 0x000080 to 319), // R, ZR
            JoyCon.PRO to listOf(0x000004 to 304, 0x000008 to 305, 0x000001 to 306, 0x000002 to 307, // B, A, Y, X
                0x400000 to 308, 0x000040 to 309, 0x800000 to 310, 0x000080 to 311, // L, R, ZL, ZR
                0x000100 to 312, 0x000200 to 313, 0x000800 to 314, 0x000400 to 315, 0x001000 to 316, 0x002000 to 317),
        )
    }
}

/**
 * Tells how much time each report covers, like ReportClock of the PC client. The controller measures at a steady rate, but
 * Bluetooth delays reports, delivers them in bursts and loses some. So when a report arrives says nothing about how long
 * its samples are: only the average rate does, and the controller's own counter tells how many were lost.
 */
class ReportPace(private var period: Double = 0.015) {
    private var last = 0L // nanoseconds, as are the other times
    private var time = 0L // when this report was probably made, plus the shortest delay
    private var timer = 0
    private val first = IntArray(9) // steps of the counter, to find the usual one
    private var firsts = 0
    private var ticks = 0.0 // the counter's steps for one report, or 0 as long as that is unknown
    private var since = 0L
    private var counted = 0

    /** Seconds that the samples of the last report cover together. */
    val covered get() = period
    /** Seconds before it from which reports were lost. */
    var lost = 0.0
        private set

    /** A report has arrived, with the number of its counter from 0 to 255. */
    fun next(count: Int, now: Long) {
        val passed = now - last
        val steps = (count - timer) and 0xff
        lost = 0.0
        if (last == 0L || passed < 0 || passed > PAUSE) { time = now; since = now; counted = 0 }
        else {
            val length = period * 1e9
            var missing = 0
            if (ticks <= 0) {
                first[firsts++] = steps
                if (firsts == first.size) { ticks = first.sorted()[firsts / 2].toDouble(); firsts = 0 }
            } else {
                // Never more than fit into the time since the last one.
                val room = (now - time - length) / length
                missing = min(steps / ticks - 1, room).roundToInt().coerceAtLeast(0)
                if (missing == 0 && steps > 0) ticks += (min(steps.toDouble(), 2 * ticks) - ticks) * 0.02
            }
            lost = missing * period
            time += (length * (1 + missing)).toLong()
            // The least delayed reports show the true time. Later ones pull only a little, to follow the clocks.
            time += if (now < time) now - time else (now - time) / 50
            counted += 1 + missing
            if (counted >= 300) { measure((now - since) / 1e9 / counted); since = now; counted = 0 }
        }
        last = now
        timer = count
    }

    private fun measure(average: Double) {
        // Close to the usual one, the difference is only the measurement's own error.
        period = if (abs(average - 0.015) < 0.0015) 0.015 else average.coerceIn(0.005, 0.02)
    }

    private companion object {
        const val PAUSE = 600_000_000L // the counter starts over after a little more than a second
    }
}

/**
 * Talks to a controller through its raw HID device: reads its calibration, switches its motion sensors and full reports
 * on, and turns those into lines for the app. Until full reports arrive the kernel reads the buttons, afterwards this
 * does. Times are in nanoseconds of a monotonic clock. Not thread safe.
 *
 * [remote] is whether to try [JoyConRadio] first.
 */
class JoyConLink(private val kind: JoyCon, pad: Pad, remote: Boolean = false) {
    /** [address] is what to read from flash memory, or 0. */
    private class Step(val command: Int, val address: Int, vararg val data: Int)

    // Reading comes first: a controller that does not answer is left as it is.
    private val steps = listOf(flash(MOTION, 24), flash(MOTION_CUSTOM, 26), flash(STICKS, 18), flash(STICKS_CUSTOM, 22),
        Step(0x30, 0, player(kind)), Step(0x40, 0, 1), Step(0x03, 0, 0x30)) // lights, motion sensors on, full reports
    private val buttons = JoyConButtons(kind, pad)
    private val ray = MotionRay(pad.name.orEmpty())
    private val pace = if (kind == JoyCon.PRO) ReportPace(1 / 120.0) else ReportPace()
    private var motion = MotionCalibration.DEFAULT
    private var step = 0
    private var tries = 0
    private var sentAt = 0L
    private var waiting = false // for a reply
    private var answered = false
    private var changed = false // the controller may be in another mode than it was
    private var full = false // it sends full reports
    private var movedAt = 0L // when the last motion arrived, or was asked for
    private var restarts = 0
    private var counter = 0

    /** Whether commands go through the app and Android, and not to the raw device. */
    var remote = remote
        private set
    /** Whether the controller sends full reports with motion. */
    val ready get() = full && step == steps.size && failure == null

    /** Whether the zero point of its sensors is known. Otherwise it is found when the controller lies still. */
    val calibrated get() = motion !== MotionCalibration.DEFAULT

    private var answers = 0
    private var simple = 0
    /** How many full reports have arrived. */
    var reports = 0
        private set
    /** What has arrived so far, for a message about a problem. */
    val received get() = "$answers answers, $simple simple and $reports full reports"

    /** Why there is no motion, or null. After that, stop and send what [end] gives. */
    var failure: String? = null
        private set

    /** What to write now, or null. Call this at least every 50 ms. */
    fun write(now: Long): ByteArray? {
        if (failure != null) return null
        if (step == steps.size) {
            if (now - movedAt < 2 * SECOND) return null
            if (restarts++ == 2) { failure = "the controller sends none"; return null }
            step = SWITCH
            tries = 0
            waiting = false
        }
        if (waiting) {
            if (now - sentAt < SECOND / 2) return null
            // The app may still be connecting to Android's Bluetooth service.
            // Once it has answered, it listens, but Android 6 may lose replies.
            if (tries >= if (remote || answered) 8 else 3) {
                if (!answered && remote) { remote = false; tries = 0 } // Android may have refused
                else if (!answered) { failure = "the controller does not answer"; return null }
                else if (step >= SWITCH) { failure = "the controller refused"; return null }
                else { step++; tries = 0 } // the usual calibration will do
            }
        } else if (sentAt != 0L && now - sentAt < SECOND / 20) return null // it cannot take them any faster
        val next = steps[step]
        tries++
        sentAt = now
        waiting = true
        if (step >= SWITCH) changed = true
        return command(counter++, next.command, *next.data)
    }

    /** Takes one report of [size] bytes. */
    fun read(bytes: ByteArray, size: Int, now: Long, send: (String) -> Unit) {
        if (size < 1 || size > bytes.size) return
        when (u8(bytes, 0)) {
            0x21 -> if (size >= 15) {
                if (full) buttons.read(bytes, send)
                reply(bytes, size, now)
            }
            0x30 -> if (size >= REPORT) {
                full = true
                reports++
                if (waiting && step == steps.size - 1) advance(now) // it did what was asked, and only the reply was lost
                changed = true
                buttons.read(bytes, send)
                if (step == steps.size) move(bytes, now, send)
            }
            0x3f -> {
                simple++
                if (full) { // it went back by itself, so the kernel reads the buttons again
                    full = false
                    if (step == steps.size) { step = SWITCH; tries = 0; waiting = false }
                }
            }
        }
    }

    private fun reply(bytes: ByteArray, size: Int, now: Long) {
        val asked = steps.getOrNull(step) ?: return
        if (!waiting || u8(bytes, 13) and 0x80 == 0 || u8(bytes, 14) != asked.command) return
        if (asked.address != 0) {
            val length = asked.data[4]
            if (size < 20 + length || le16(bytes, 15) and 0xffff != asked.address || u8(bytes, 19) != length) return
            calibrate(asked.address, bytes.copyOfRange(20, 20 + length))
        }
        answers++
        advance(now)
    }

    private fun advance(now: Long) {
        answered = true
        waiting = false
        tries = 0
        step++
        movedAt = now
    }

    private fun calibrate(address: Int, block: ByteArray) {
        fun custom(at: Int) = u8(block, at) == 0xb2 && u8(block, at + 1) == 0xa1 // the user has calibrated it on a Switch
        when (address) {
            MOTION -> MotionCalibration.parse(block, 0)?.let { motion = it }
            MOTION_CUSTOM -> if (custom(0)) MotionCalibration.parse(block, 2)?.let { motion = it }
            STICKS -> {
                StickCalibration.parse(block, 0, false)?.let { buttons.left = it }
                StickCalibration.parse(block, 9, true)?.let { buttons.right = it }
            }
            STICKS_CUSTOM -> {
                if (custom(0)) StickCalibration.parse(block, 2, false)?.let { buttons.left = it }
                if (custom(11)) StickCalibration.parse(block, 13, true)?.let { buttons.right = it }
            }
        }
    }

    /** Three samples, oldest first, each with acceleration and then rotation. */
    private fun move(bytes: ByteArray, now: Long, send: (String) -> Unit) {
        pace.next(u8(bytes, 1), now)
        val seconds = pace.covered / 3
        if ((13 until REPORT).all { bytes[it].toInt() == 0 }) return // the sensors are off
        movedAt = now
        restarts = 0
        val side = if (kind == JoyCon.RIGHT) -1 else 1 // its sensor is mounted the other way up
        fun pull(at: Int, axis: Int) = le16(bytes, at + axis * 2) * motion.pullScale[axis]
        fun spin(at: Int, axis: Int) = (le16(bytes, at + 6 + axis * 2) - motion.gyroZero[axis]) * motion.gyroScale[axis]
        ray.bridge(spin(13, 0), side * spin(13, 1), side * spin(13, 2), pace.lost)
        for (at in 13 until REPORT step 12) ray.sample(spin(at, 0), side * spin(at, 1), side * spin(at, 2),
            pull(at, 0), side * pull(at, 1), side * pull(at, 2), seconds)
        ray.line()?.let(send)
    }

    /** What to write, with a short pause after each, to leave the controller as it was. */
    fun end(): List<ByteArray> = if (changed) RESTORE else emptyList()

    companion object {
        private const val SECOND = 1_000_000_000L
        private const val REPORT = 49 // bytes of a full report
        private const val MOTION = 0x6020
        private const val MOTION_CUSTOM = 0x8026
        private const val STICKS = 0x603d
        private const val STICKS_CUSTOM = 0x8010

        private fun flash(address: Int, size: Int) = Step(0x10, address, address and 0xff, address shr 8, 0, 0, size)
        private const val SWITCH = 5 // the first step that matters to the kernel and the battery

        /** The light that stays on: the first, or the second for a right Joy-Con. */
        private fun player(kind: JoyCon) = if (kind == JoyCon.RIGHT) 2 else 1

        /** Ends the blinking with which a controller waits to be told its player's number. */
        fun lights(kind: JoyCon) = command(0xd, 0x30, player(kind))

        /** A vibration of nothing, which has no answer. Only to keep Android from slowing the connection down. */
        val AWAKE = byteArrayOf(0x10, 0, 0, 1, 0x40, 0x40, 0, 1, 0x40, 0x40)

        /** Whether a command makes the controller send full reports, which only the helper understands. */
        fun switchesOn(command: ByteArray) = command.size > 11 && u8(command, 10) == 0x03 && u8(command, 11) == 0x30

        /** Simple reports, which the generic driver understands, and motion sensors off. */
        val RESTORE = listOf(command(0xe, 0x03, 0x3f), command(0xf, 0x40, 0))

        /** Whether a report is one that the generic driver makes no buttons of, as after a helper that was killed. */
        fun isFull(bytes: ByteArray, size: Int) = size >= REPORT && u8(bytes, 0) == 0x30

        /** An output report with a subcommand, and a vibration part that does nothing. */
        private fun command(counter: Int, id: Int, vararg data: Int): ByteArray {
            val head = intArrayOf(0x01, counter and 0xf, 0, 1, 0x40, 0x40, 0, 1, 0x40, 0x40, id)
            return ByteArray(head.size + data.size) { (if (it < head.size) head[it] else data[it - head.size]).toByte() }
        }
    }
}

/** The one of [pads] that belongs to a raw device of a [kind], whose input devices are [events] as far as the kernel tells. */
fun padOf(pads: List<Pad>, kind: JoyCon, events: Set<String>): Pad? = pads.firstOrNull { it.path in events }
    // Kernels before 3.18, such as Android 6 has, list the input devices of all Bluetooth controllers in one other place.
    ?: if (events.isEmpty()) pads.firstOrNull { JoyCon.named(it.name?.replace('_', ' ')) == kind } else null

/** A command on its way from the helper to the app, which sends it: "H <controller> <bytes>". */
object JoyConCommand {
    private const val LONGEST = 64 // bytes

    fun hex(bytes: ByteArray) = bytes.joinToString("") { String.format(Locale.ROOT, "%02X", it) }

    fun line(kind: JoyCon, bytes: ByteArray) = "H ${kind.name} ${hex(bytes)}"

    fun parse(line: String): Pair<JoyCon, ByteArray>? {
        val parts = line.split(" ")
        val kind = JoyCon.values().firstOrNull { it.name == parts.getOrNull(1) } ?: return null
        val text = parts.getOrNull(2) ?: return null
        if (parts.size != 3 || text.isEmpty() || text.length % 2 != 0 || text.length > 2 * LONGEST ||
            text.any { it !in '0'..'9' && it !in 'A'..'F' }) return null
        return kind to ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
}

/** When to set the lights of a controller that has connected. Nothing tells whether it listened, so this repeats a few times. */
class PlayerLights {
    private var checks = 0

    /** Call once a second. */
    fun due() = checks < 10 && ++checks in TIMES

    private companion object { val TIMES = setOf(1, 3, 9) }
}

/**
 * Aims with the rays of one or two controllers. A ray counts from a deliberate swing until [dismiss] or a few seconds
 * without movement, so that a controller on a table, or in a hand that uses the stick, does nothing. Left and right
 * drift slowly, as nothing measures them: [recenter] makes a ray point where the user looks. Main thread only.
 */
class Beam {
    private class Hand(val name: String, val left: Boolean) {
        var yaw = 0f
        var pitch = 0f
        var roll = 0f
        var offset = 0f // from the controller's yaw to the scene's
        var used = false
        var fromYaw = 0f // where a possible swing began
        var fromPitch = 0f
        var since = 0L
        var movedAt = 0L
        var movedYaw = 0f
        var movedPitch = 0f
    }

    private val hands = HashMap<String, Hand>()
    private var active: Hand? = null
    private var quietUntil = 0L
    private var touching = false
    private var steady = false // the touch has not become a drag yet
    private var touchYaw = 0f
    private var touchHeight = 0f

    /** Whether there is a ray to point with. */
    val on get() = active != null
    /** Where it points, as for the pointer among the windows: yaw in radians and height on the workspace, in meters. */
    val yaw get() = if (steady) touchYaw else handYaw
    val height get() = if (steady) touchHeight else handHeight
    private val handYaw get() = active?.let { wrap(it.yaw + it.offset) } ?: 0f
    private val handHeight get() = active?.let { tan(it.pitch.coerceIn(-1.2f, 1.2f)) * WORKSPACE_RADIUS } ?: 0f

    /** A "Z" [line] from the helper. [look] is the yaw of the view and [now] in milliseconds. Returns whether to aim there. */
    fun ray(line: String, look: Float, now: Long): Boolean {
        val parts = line.split(" ")
        val name = parts.getOrNull(1) ?: return false
        if (parts.size == 2) { // the controller is gone
            val gone = hands.remove(name)
            if (gone != null && gone === active) active = null
            return false
        }
        val yaw = parts[2].toFloatOrNull()?.takeIf { abs(it) <= 4 } ?: return false
        val pitch = parts.getOrNull(3)?.toFloatOrNull()?.takeIf { abs(it) <= 2 } ?: return false
        val hand = hands.getOrPut(name) {
            // Until it is swung, assume that it points where the user looks.
            Hand(name, "(L)" in name || "Left" in name).also { it.fromYaw = yaw; it.fromPitch = pitch; it.since = now; it.offset = wrap(look - yaw) }
        }
        val slept = !awake(hand, now)
        hand.yaw = yaw
        hand.pitch = pitch
        hand.roll = parts.getOrNull(4)?.toFloatOrNull()?.takeIf { abs(it) <= 4 } ?: 0f // an older helper sends none
        if (away(hand, hand.movedYaw, hand.movedPitch) > 0.01f) { hand.movedAt = now; hand.movedYaw = yaw; hand.movedPitch = pitch }
        val swung = away(hand, hand.fromYaw, hand.fromPitch) > SWING
        if (swung || now - hand.since > SWING_MILLIS) { hand.fromYaw = yaw; hand.fromPitch = pitch; hand.since = now }
        val busy = active?.let { it !== hand && now - it.movedAt < 1000 } == true // the other hand is pointing
        if (swung && now >= quietUntil) {
            // The first time, and when it has drifted far off unseen, assume that it points where the user looks.
            if (!hand.used || (slept || active == null) && abs(wrap(yaw + hand.offset - look)) > 1.2f) hand.offset = wrap(look - yaw)
            hand.used = true
            if (!busy) active = hand
        }
        return hand === active
    }

    private fun awake(hand: Hand, now: Long) = hand.used && now - hand.movedAt < REST_MILLIS

    /** A button of a controller was pressed: if its ray is shown, the pointer goes there. Returns whether it changed hands. */
    fun take(name: String, now: Long): Boolean {
        val hand = hands[name] ?: return false
        if (active == null || hand === active || !awake(hand, now)) return false
        hand.movedAt = now
        active = hand
        steady = false
        return true
    }

    /** The controllers to draw, the active one first. Those that have not been moved for a while are left out. */
    fun rays(now: Long): List<HandRay> = hands.values.filter { it.movedAt != 0L && now - it.movedAt < GONE_MILLIS }
        .sortedByDescending { it === active }
        .map { HandRay(it.name, it.left, wrap(it.yaw + it.offset), it.pitch, it.roll, it === active, active != null && awake(it, now)) }

    private fun away(hand: Hand, yaw: Float, pitch: Float) = hypot(wrap(hand.yaw - yaw) * cos(hand.pitch), hand.pitch - pitch)

    /** Whether the hand moved just now. */
    fun moving(now: Long) = active?.let { now - it.movedAt < 500 } == true

    /**
     * Call once per frame, with where the pointer is. A touch stays there until the hand clearly moves, as pressing a
     * button shakes the controller and would turn a tap into a drag.
     */
    fun touch(on: Boolean, atYaw: Float, atHeight: Float) {
        if (on && !touching && active != null) { steady = true; touchYaw = atYaw; touchHeight = atHeight }
        touching = on
        if (!on || hypot(wrap(handYaw - touchYaw) * WORKSPACE_RADIUS, handHeight - touchHeight) > SHAKE) steady = false
    }

    /**
     * Call once per frame. When the controller was put down, the other one takes over. Returns true if there is none, so
     * that the ray goes. While [busy], as with something held, it stays.
     */
    fun update(now: Long, busy: Boolean = false): Boolean {
        val hand = active ?: return false
        if (busy) hand.movedAt = now
        if (now - hand.movedAt < REST_MILLIS) return false
        active = hands.values.firstOrNull { awake(it, now) }
        return active == null
    }

    /** The user went on with the stick or D-pad. */
    fun dismiss(now: Long) {
        active = null
        quietUntil = now + 1000
        for (hand in hands.values) { hand.fromYaw = hand.yaw; hand.fromPitch = hand.pitch; hand.since = quietUntil }
    }

    /** Makes the rays point to a yaw of the scene: where the user looks. */
    fun recenter(look: Float) { for (hand in hands.values) { hand.offset = wrap(look - hand.yaw); hand.used = true } }

    /** The helper is gone, or motion was switched off. */
    fun clear() { hands.clear(); active = null }

    private companion object {
        const val SWING = 0.4f // radians, about 23 degrees
        const val SWING_MILLIS = 600L
        const val REST_MILLIS = 6000L
        const val GONE_MILLIS = 30_000L
        const val SHAKE = 0.07f // meters on the workspace, about 1.6 degrees
    }
}
