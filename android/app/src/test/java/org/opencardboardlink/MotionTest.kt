package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.tan

class MotionTest {
    private val ms = 1_000_000L

    private fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private fun ByteArray.put16(at: Int, value: Int) { this[at] = value.toByte(); this[at + 1] = (value shr 8).toByte() }

    /** Yaw and pitch of a "Z" line. */
    private fun aim(line: String) = line.split(" ").let { it[2].toFloat() to it[3].toFloat() }

    /** Feeds a steady rotation and gravity, and returns the last line. */
    private fun MotionRay.run(seconds: Double, spin: List<Double>, gravity: (Double) -> List<Double> = { listOf(0.0, 0.0, 1.0) }): String? {
        var last: String? = null
        val count = Math.round(seconds / 0.005).toInt()
        for (i in 1..count) {
            val (ax, ay, az) = gravity(i * 0.005)
            sample(spin[0], spin[1], spin[2], ax, ay, az, 0.005)
            line()?.let { last = it }
        }
        return last
    }

    @Test fun onlyNintendoControllersCount() {
        fun uevent(id: String, driver: String = "hid-generic") = "DRIVER=$driver\nHID_ID=$id\nHID_NAME=Joy-Con (L)\nHID_UNIQ=\n"
        assertEquals(JoyCon.LEFT, JoyCon.of(uevent("0005:0000057E:00002006")))
        assertEquals(JoyCon.RIGHT, JoyCon.of(uevent("0005:0000057e:00002007")))
        assertEquals(JoyCon.PRO, JoyCon.of(uevent("0005:0000057E:00002009")))
        assertNull(JoyCon.of(uevent("0003:0000057E:00002009"))) // USB
        assertNull(JoyCon.of(uevent("0005:0000054C:00002009")))
        assertNull(JoyCon.of(uevent("0005:0000057E:00000306"))) // a Wii Remote
        assertNull(JoyCon.of("HID_NAME=HID_ID=0005:0000057E:00002006"))
        assertNull(JoyCon.of(""))
        assertFalse(JoyCon.hasDriver(uevent("0005:0000057E:00002006")))
        assertTrue(JoyCon.hasDriver(uevent("0005:0000057E:00002006", "nintendo")))
        assertFalse(JoyCon.hasDriver("HID_NAME=nintendo"))
    }

    @Test fun turningLeftAndUp() {
        val ray = MotionRay("n")
        // z is up, so turning around it is to the left. That is a negative yaw.
        var (yaw, pitch) = aim(ray.run(1.0, listOf(0.0, 0.0, 0.5))!!)
        assertEquals(-0.5f, yaw, 0.03f)
        assertEquals(0f, pitch, 0.01f)
        // y is to the left, so turning around it lowers the tip.
        val dive = MotionRay("n")
        aim(dive.run(1.0, listOf(0.0, 0.5, 0.0)) { listOf(-sin(0.5 * it), 0.0, cos(0.5 * it)) }!!).let { yaw = it.first; pitch = it.second }
        assertEquals(0f, yaw, 0.01f)
        assertEquals(-0.5f, pitch, 0.03f)
    }

    @Test fun rollDoesNotMoveTheRay() {
        val ray = MotionRay("n")
        ray.run(0.5, listOf(0.0, 0.0, 0.0))
        val line = ray.run(1.0, listOf(1.5, 0.0, 0.0)) { listOf(0.0, sin(1.5 * it), cos(1.5 * it)) }!!
        assertEquals(0f, aim(line).first, 1e-3f)
        assertEquals(0f, aim(line).second, 1e-3f)
        assertEquals(1.5f, line.split(" ")[4].toFloat(), 0.03f)
        // On its side, turning it to the left is a rotation around another of its axes.
        val (yaw, pitch) = aim(ray.run(1.0, listOf(0.0, 0.5 * sin(1.5), 0.5 * cos(1.5))) { listOf(0.0, sin(1.5), cos(1.5)) }!!)
        assertEquals(-0.5f, yaw, 0.03f)
        assertEquals(0f, pitch, 0.02f)
    }

    @Test fun startsWithTheTiltItIsHeldAt() {
        for (angle in listOf(0.8, -0.8)) {
            val ray = MotionRay("n")
            val (_, pitch) = aim(ray.run(0.1, listOf(0.0, 0.0, 0.0)) { listOf(sin(angle), 0.0, cos(angle)) }!!)
            assertEquals(angle.toFloat(), pitch, 0.01f)
        }
        // Upside down, too
        val (_, pitch) = aim(MotionRay("n").run(0.1, listOf(0.0, 0.0, 0.0)) { listOf(0.0, 0.0, -1.0) }!!)
        assertEquals(0f, pitch, 0.01f)
    }

    @Test fun gravityCorrectsTiltButNotShaking() {
        val ray = MotionRay("n")
        ray.run(2.0, listOf(0.0, 0.0, 0.0))
        ray.run(1.0, listOf(0.0, 0.5, 0.0)) { listOf(0.0, 0.0, 3.0) } // moved while shaken: gravity cannot be told
        val shaken = aim(ray.run(0.1, listOf(0.0, 0.1, 0.0)) { listOf(0.0, 0.0, 3.0) }!!).second
        assertEquals(-0.5f, shaken, 0.05f)
        val rested = aim(ray.run(10.0, listOf(0.0, 0.0, 0.0))!!).second // gravity says that it is level
        assertTrue("$rested", abs(rested) < abs(shaken) / 2)
    }

    @Test fun learnsTheErrorAtRest() {
        val ray = MotionRay("n")
        val error = listOf(0.02, -0.01, 0.03)
        ray.run(6.0, error)
        assertNull(ray.run(20.0, error)) // on a table it does not drift
        val before = aim(ray.run(0.2, listOf(0.02, -0.01, 1.03))!!).first
        val after = aim(ray.run(1.0, listOf(0.02, -0.01, 1.03))!!).first
        assertEquals(-1f, after - before, 0.03f)
    }

    @Test fun rateIsBounded() {
        val ray = MotionRay("n")
        var lines = 0
        for (i in 1..1000) { // five seconds
            ray.sample(0.0, 0.0, 1.0, 0.0, 0.0, 1.0, 0.005)
            if (ray.line() != null) lines++
        }
        assertTrue("$lines", lines in 250..350)
        assertNull(MotionRay("n").line())
    }

    @Test fun gapsAreSkipped() {
        val ray = MotionRay("n")
        ray.run(1.0, listOf(0.0, 0.0, 0.0))
        ray.sample(0.0, 0.0, 30.0, 0.0, 0.0, 1.0, 5.0)
        ray.sample(0.0, 0.0, 30.0, 0.0, 0.0, 1.0, -1.0)
        assertNull(ray.run(0.1, listOf(0.0, 0.0, 0.0)))
    }

    @Test fun smoothsTremor() {
        val ray = MotionRay("n")
        ray.run(1.0, listOf(0.0, 0.0, 0.0))
        val yaws = ArrayList<Float>()
        for (i in 1..800) { // ten times a second, a third of a degree to each side
            val time = i * 0.005
            ray.sample(0.0, 0.0, 0.006 * 20 * PI * cos(20 * PI * time) / 2, 0.0, 0.0, 1.0, 0.005)
            ray.line()?.let { yaws.add(aim(it).first) }
        }
        val late = yaws.drop(yaws.size / 2)
        assertTrue("${late.max() - late.min()}", late.max() - late.min() < 0.0035f) // of 0.006
    }

    private val imu = "add device 3: /dev/input/event3\n  bus:      0005\n  vendor    057e\n  product   2007\n" +
        "  name:     \"Joy-Con (R) (IMU)\"\n  events:\n    ABS (0003): ABS_X                 : value 0, min -32767, max 32767, fuzz 10, flat 0, resolution 4096\n" +
        "                ABS_RX                : value 0, min -32767000, max 32767000, fuzz 10, flat 0, resolution 14247\n"

    @Test fun readsTheKernelsSensors() {
        val device = MotionDevice.parse(imu + imu.replace(" (IMU)", "") + imu.replace("057e", "054c")).single()
        assertEquals("/dev/input/event3", device.path)
        assertEquals("Joy-Con_(R)", device.name)
        assertEquals(14247.0, device.perDegree, 0.0)
        val reader = MotionReader(device)
        var last: String? = null
        for (i in 0..200) { // one second of 45 degrees per second to the left, across a wrap of the counter
            reader.event(3, 5, 45 * 14247)
            reader.event(3, 2, 4096)
            reader.event(4, 5, Int.MAX_VALUE - 300_000 + i * 5000)
            assertNull(reader.event(3, 0, 0))
            reader.event(0, 0, 0)?.let { last = it }
        }
        assertEquals(-(PI / 4).toFloat(), aim(last!!).first, 0.05f)
        assertTrue(last!!.startsWith("Z Joy-Con_(R) "))
    }

    private fun flash(vararg numbers: Int) = ByteArray(numbers.size * 2).also { numbers.forEachIndexed { i, n -> it.put16(i * 2, n) } }

    @Test fun readsMotionCalibration() {
        // The sample from the notes: gyro zero 14, -33, -48
        val parsed = MotionCalibration.parse(flash(-80, -327, 224, 16384, 16384, 16384, 14, -33, -48, 13371, 13371, 13371), 0)!!
        assertEquals(listOf(14, -33, -48), parsed.gyroZero.toList())
        assertEquals(Math.toRadians(936.0 / 13357), parsed.gyroScale[0], 1e-9)
        assertEquals(4.0 / 16464, parsed.pullScale[0], 1e-9)
        assertEquals(1.0, MotionCalibration.DEFAULT.pullScale[1] * 4096, 1e-6)
        assertNull(MotionCalibration.parse(ByteArray(24) { -1 }, 0))
        assertNull(MotionCalibration.parse(ByteArray(24), 0))
        assertNull(MotionCalibration.parse(ByteArray(10), 0))
        assertNull(MotionCalibration.parse(flash(0, 0, 0, 16384, 16384, 16384, 9000, 0, 0, 13371, 13371, 13371), 0))
    }

    /** Two 12-bit numbers. */
    private fun pack(a: Int, b: Int) = bytes(a and 0xff, (a shr 8) or ((b and 0xf) shl 4), b shr 4)

    @Test fun readsStickCalibration() {
        val left = StickCalibration.parse(pack(1000, 1100) + pack(2000, 2100) + pack(1200, 1300), 0, false)!!
        assertEquals(0f, left.horizontal(2000), 0f)
        assertEquals(1f, left.horizontal(3000), 0f)
        assertEquals(1f, left.vertical(4000), 0f)
        assertEquals(-0.5f, left.vertical(1450), 1e-3f)
        val right = StickCalibration.parse(pack(2000, 2100) + pack(1200, 1300) + pack(1000, 1100), 0, true)!!
        assertEquals(-1f, right.horizontal(800), 0f)
        assertEquals(1f, right.vertical(3200), 0f)
        assertNull(StickCalibration.parse(ByteArray(9) { -1 }, 0, false))
        assertNull(StickCalibration.parse(ByteArray(9), 0, true))
        assertNull(StickCalibration.parse(ByteArray(8), 0, true))
    }

    private val leftPad = Pad("/dev/input/event1", "L", emptyMap(), -1, -1)
    private val proPad = Pad("/dev/input/event1", "P", mapOf(0 to 0..65535, 1 to 0..65535, 3 to 0..65535, 4 to 0..65535), 3, 4)

    /** A full report with centered sticks. */
    private fun report(buttons: Int = 0, x: Int = 2000, y: Int = 2000): ByteArray {
        val report = ByteArray(49)
        report[0] = 0x30
        for (i in 0..2) report[3 + i] = (buttons shr (8 * i)).toByte()
        pack(x, y).copyInto(report, 6)
        pack(x, y).copyInto(report, 9)
        return report
    }

    private fun lines(run: ((String) -> Unit) -> Unit) = ArrayList<String>().also { list -> run { list.add(it) } }

    /**
     * What the generic driver makes of a simple report, through the same reader. [first] and [second] are its two button
     * bytes, and [hat] is its stick.
     */
    private fun simple(pad: Pad, first: Int, second: Int, hat: Int): Set<String> {
        val reader = PadReader(pad)
        val events = (0..15).filter { (first or (second shl 8)) shr it and 1 == 1 }.mapNotNull { reader.event(1, 304 + it, 1) }
        val x = if (hat in 1..3) 1 else if (hat in 5..7) -1 else 0
        val y = if (hat in 3..5) 1 else if (hat == 7 || hat in 0..1) -1 else 0
        return (events + listOfNotNull(reader.event(3, 16, x), reader.event(3, 17, y))).toSet()
    }

    private fun full(kind: JoyCon, pad: Pad, report: ByteArray): Set<String> {
        val buttons = JoyConButtons(kind, pad)
        assertEquals(emptyList<String>(), lines { buttons.read(report(), it) })
        return lines { buttons.read(report, it) }.toSet()
    }

    @Test fun buttonsKeepTheirTokens() {
        // Pairs of a simple and a full report's bit for the same button, from the notes and SDL.
        val left = listOf(0x01 to 0x080000, 0x02 to 0x010000, 0x04 to 0x020000, 0x08 to 0x040000, 0x10 to 0x200000, 0x20 to 0x100000,
            0x0100 to 0x0100, 0x0400 to 0x0800, 0x2000 to 0x2000, 0x4000 to 0x400000, 0x8000 to 0x800000)
        val right = listOf(0x01 to 0x08, 0x02 to 0x02, 0x04 to 0x04, 0x08 to 0x01, 0x10 to 0x20, 0x20 to 0x10,
            0x0200 to 0x0200, 0x0800 to 0x0400, 0x1000 to 0x1000, 0x4000 to 0x40, 0x8000 to 0x80)
        val pro = listOf(0x01 to 0x04, 0x02 to 0x08, 0x04 to 0x01, 0x08 to 0x02, 0x10 to 0x400000, 0x20 to 0x40, 0x40 to 0x800000,
            0x80 to 0x80, 0x0100 to 0x0100, 0x0200 to 0x0200, 0x0400 to 0x0800, 0x0800 to 0x0400, 0x1000 to 0x1000, 0x2000 to 0x2000)
        for ((kind, pairs) in listOf(JoyCon.LEFT to left, JoyCon.RIGHT to right, JoyCon.PRO to pro)) for ((a, b) in pairs) {
            val pad = if (kind == JoyCon.PRO) proPad else leftPad
            val expected = simple(pad, a and 0xff, a shr 8, 8)
            assertEquals(1, expected.size)
            assertEquals("$kind $a", expected, full(kind, pad, report(b)))
        }
    }

    @Test fun sticksKeepTheirTokens() {
        val low = 500
        val high = 3500
        // The hat's directions by where the upright stick is pushed. From SDL: 0 is right on the left one, left on the right one.
        val left = mapOf(0 to (high to 2000), 2 to (2000 to low), 4 to (low to 2000), 6 to (2000 to high), 1 to (high to low))
        val right = mapOf(0 to (low to 2000), 2 to (2000 to high), 4 to (high to 2000), 6 to (2000 to low), 1 to (low to high))
        for ((kind, hats) in listOf(JoyCon.LEFT to left, JoyCon.RIGHT to right)) for ((hat, push) in hats)
            assertEquals("$kind $hat", simple(leftPad, 0, 0, hat), full(kind, leftPad, report(0, push.first, push.second)))
        // A Pro Controller's hat is its D-pad: down, up, right, left
        for ((hat, bit) in listOf(4 to 0x010000, 0 to 0x020000, 2 to 0x040000, 6 to 0x080000))
            assertEquals(simple(proPad, 0, 0, hat), full(JoyCon.PRO, proPad, report(bit)))
        // Up is the low end of its sticks.
        assertEquals(setOf("B P:3:1:-1", "B P:3:4:-1\nP 0.0 -1.0 P"), full(JoyCon.PRO, proPad, report(0, 2000, high)))
    }

    @Test fun whatWasHeldIsOnlyReleased() {
        val buttons = JoyConButtons(JoyCon.LEFT, leftPad)
        assertEquals(emptyList<String>(), lines { buttons.read(report(0x080000), it) })
        assertEquals(emptyList<String>(), lines { buttons.read(report(0x080000), it) })
        assertEquals(listOf("U L:1:304"), lines { buttons.read(report(), it) })
    }

    /** Plays a controller, with sensors that report [motion] steps for every value. */
    private class Player(val link: JoyConLink, val flash: Map<Int, ByteArray> = emptyMap(), val refuses: Int = -1, val silent: Boolean = false,
                         val hears: (Boolean) -> Boolean = { true }) {
        val asked = ArrayList<Int>()
        val lines = ArrayList<String>()
        var mode = 0x3f
        var sensors = false
        var motion = ShortArray(6)
        var time = 1_000_000_000L

        fun run(millis: Int) {
            repeat(millis / 5) { tick ->
                time += 5_000_000
                link.write(time)?.let { answer(it) }
                if (mode == 0x30 && tick % 3 == 0) {
                    val report = ByteArray(49)
                    report[0] = 0x30
                    if (sensors) for (i in 0 until 18) {
                        report[13 + i * 2] = motion[i % 6].toByte()
                        report[14 + i * 2] = (motion[i % 6].toInt() shr 8).toByte()
                    }
                    center(report)
                    link.read(report, 49, time) { lines.add(it) }
                }
            }
        }

        private fun center(report: ByteArray) {
            for (at in listOf(6, 9)) { report[at] = 0xd0.toByte(); report[at + 1] = 0x07; report[at + 2] = 0x7d } // 2000, 2000
        }

        private fun answer(command: ByteArray) {
            assertEquals(1, command[0].toInt())
            val id = command[10].toInt()
            asked.add(id)
            if (silent || id == refuses || !hears(link.remote)) return
            val reply = ByteArray(49)
            reply[0] = 0x21
            center(reply)
            reply[13] = 0x80.toByte()
            reply[14] = id.toByte()
            if (id == 0x10) {
                command.copyInto(reply, 15, 11, 16)
                val address = (command[11].toInt() and 0xff) or ((command[12].toInt() and 0xff) shl 8)
                (flash[address] ?: ByteArray(29) { -1 }).copyInto(reply, 20, 0, command[15].toInt())
            }
            if (id == 0x40) sensors = command[11].toInt() == 1
            if (id == 0x03) mode = command[11].toInt()
            link.read(reply, 49, time) { lines.add(it) }
        }
    }

    @Test fun switchesMotionOn() {
        val player = Player(JoyConLink(JoyCon.LEFT, leftPad))
        player.motion = shortArrayOf(0, 0, 4096, 0, 0, 0)
        player.run(1000)
        assertEquals(listOf(0x10, 0x10, 0x10, 0x10, 0x30, 0x40, 0x03), player.asked)
        assertTrue(player.link.ready)
        assertNull(player.link.failure)
        assertEquals(0f, aim(player.lines.last()).second, 0.01f)
        val before = aim(player.lines.last()).first
        player.motion = shortArrayOf(0, 0, 4096, 0, 0, 641) // 45 degrees per second to the left
        player.run(1000)
        assertEquals(-(PI / 4).toFloat(), aim(player.lines.last()).first - before, 0.05f)
        assertEquals(listOf(0x03, 0x40), player.link.end().map { it[10].toInt() })
        assertEquals(listOf(0x3f, 0), player.link.end().map { it[11].toInt() })
    }

    @Test fun rightJoyConIsMirrored() {
        val player = Player(JoyConLink(JoyCon.RIGHT, leftPad))
        player.motion = shortArrayOf(2048, 0, -3547, 0, 0, -641) // tip up by 30 degrees and turning to the left
        player.run(500)
        assertEquals((PI / 6).toFloat(), aim(player.lines.first()).second, 0.02f)
        assertTrue(aim(player.lines.last()).first < aim(player.lines.first()).first - 0.05f)
    }

    @Test fun usesTheUsersCalibration() {
        val factory = flash(0, 0, 0, 16384, 16384, 16384, 0, 0, 0, 13371, 13371, 13371)
        val user = bytes(0xb2, 0xa1) + flash(0, 0, 0, 16384, 16384, 16384, 0, 0, 641, 13371, 13371, 14012)
        val player = Player(JoyConLink(JoyCon.LEFT, leftPad), mapOf(0x6020 to factory, 0x8026 to user))
        player.motion = shortArrayOf(0, 0, 4096, 0, 0, 641)
        player.run(800)
        assertTrue(player.lines.all { abs(aim(it).first) < 0.01f })
    }

    @Test fun leavesASilentControllerAlone() {
        val player = Player(JoyConLink(JoyCon.LEFT, leftPad), silent = true)
        player.run(5000)
        assertEquals(listOf(0x10, 0x10, 0x10), player.asked)
        assertNotNull(player.link.failure)
        assertTrue(player.link.end().isEmpty())
        assertNull(player.link.write(player.time + 10_000 * ms))
    }

    @Test fun triesBothWaysToReachTheController() {
        val throughApp = Player(JoyConLink(JoyCon.LEFT, leftPad, remote = true), hears = { it })
        throughApp.motion = shortArrayOf(0, 0, 4096, 0, 0, 0)
        throughApp.run(1000)
        assertTrue(throughApp.link.ready && throughApp.link.remote)
        val raw = Player(JoyConLink(JoyCon.LEFT, leftPad, remote = true), hears = { !it })
        raw.motion = shortArrayOf(0, 0, 4096, 0, 0, 0)
        raw.run(7000)
        assertTrue(raw.link.ready && !raw.link.remote)
        val neither = Player(JoyConLink(JoyCon.LEFT, leftPad, remote = true), silent = true)
        neither.run(8000)
        assertEquals(11, neither.asked.size)
        assertEquals("0 answers, 0 simple and 0 full reports", neither.link.received)
        assertNotNull(neither.link.failure)
    }

    @Test fun survivesLostReplies() {
        var turn = 0
        val player = Player(JoyConLink(JoyCon.LEFT, leftPad, remote = true), hears = { turn++ % 5 == 4 })
        player.motion = shortArrayOf(0, 0, 4096, 0, 0, 0)
        player.run(25_000)
        assertTrue(player.link.ready && player.link.remote)
    }

    @Test fun findsThePadOfARawDevice() {
        val right = Pad("/dev/input/event8", "Joy-Con_(R)", emptyMap(), -1, -1)
        val left = Pad("/dev/input/event9", "Joy-Con_(L)", emptyMap(), -1, -1)
        assertSame(left, padOf(listOf(right, left), JoyCon.LEFT, emptySet())) // Android 6
        assertSame(right, padOf(listOf(left, right), JoyCon.RIGHT, setOf("/dev/input/event8")))
        assertNull(padOf(listOf(left, right), JoyCon.RIGHT, setOf("/dev/input/event3")))
        assertNull(padOf(listOf(left), JoyCon.RIGHT, emptySet()))
    }

    @Test fun lightsAreOptional() {
        val player = Player(JoyConLink(JoyCon.RIGHT, leftPad), refuses = 0x30)
        player.motion = shortArrayOf(0, 0, -4096, 0, 0, 0)
        player.run(6000)
        assertTrue(player.link.ready)
    }

    @Test fun commandsForTheApp() {
        val bytes = JoyConLink.lights(JoyCon.RIGHT)
        assertEquals(listOf(0x30, 2), bytes.drop(10).map { it.toInt() })
        val line = JoyConCommand.line(JoyCon.RIGHT, bytes)
        assertEquals("H RIGHT 010D0001404000014040" + "3002", line)
        val (kind, back) = JoyConCommand.parse(line)!!
        assertEquals(JoyCon.RIGHT, kind)
        assertArrayEquals(bytes, back)
        for (bad in listOf("H", "H LEFT", "H LEFT ", "H LEFT 1", "H LEFT 0G", "H LEFT -1", "H X 01", "H LEFT 01 02", "H LEFT " + "00".repeat(65)))
            assertNull(bad, JoyConCommand.parse(bad))
        assertFalse(JoyConLink.switchesOn(bytes))
        assertFalse(JoyConLink.RESTORE.any { JoyConLink.switchesOn(it) })
    }

    @Test fun lightsAreSetAFewTimes() {
        val lights = PlayerLights()
        assertEquals(3, (1..100).count { lights.due() })
    }

    @Test fun joyConsHaveBluetoothNames() {
        assertEquals(JoyCon.LEFT, JoyCon.named("Joy-Con (L)"))
        assertEquals(JoyCon.RIGHT, JoyCon.named("Joy-Con (R)"))
        assertNull(JoyCon.named(null))
        assertNull(JoyCon.named("Headphones"))
        val nameless = "add device 1: /dev/input/event7\n  bus: 0005\n  vendor 057e\n  product 2007\n  name: \"Bluetooth HID\"\n  KEY (0001): BTN_GAMEPAD\n"
        assertEquals("Joy-Con_(R)", Pad.parse(nameless).single().name)
    }

    @Test fun worksWithoutFlashButNotWithoutSensors() {
        val refusing = Player(JoyConLink(JoyCon.LEFT, leftPad), refuses = 0x40)
        refusing.run(5000)
        assertNotNull(refusing.link.failure)
        assertEquals(2, refusing.link.end().size)
        // It accepts everything but sends only zeros.
        val dead = Player(JoyConLink(JoyCon.LEFT, leftPad))
        dead.run(20_000)
        assertNotNull(dead.link.failure)
        assertTrue(dead.lines.isEmpty())
    }

    @Test fun badReportsAreIgnored() {
        val link = JoyConLink(JoyCon.PRO, proPad)
        link.write(1)
        for (id in 0..255) for (size in listOf(-1, 0, 1, 5, 14, 20, 48, 49, 512)) {
            val report = ByteArray(512) { -1 }
            report[0] = id.toByte()
            link.read(report, size, size.toLong()) {}
        }
        link.read(ByteArray(3), 49, 5) { fail() }
        assertNull(link.failure)
        assertFalse(JoyConLink.isFull(ByteArray(512), 0))
        assertTrue(JoyConLink.isFull(report(), 49))
    }

    @Test fun paceFollowsBursts() {
        val pace = ReportPace()
        var now = 5_000 * ms
        pace.next(0, now)
        for (i in 1..1000) { // 11 ms on average, but two at a time
            if (i % 2 == 0) now += 22 * ms
            pace.next(i * 3 and 0xff, now)
            assertEquals(0.0, pace.lost, 0.0)
            assertEquals(if (i >= 300) 0.011 else 0.015, pace.covered, 0.0002)
        }
        pace.next(7, now + 2000 * ms) // after a long pause nothing is known about it
        assertEquals(0.0, pace.lost, 0.0)
    }

    @Test fun lostReportsAreCounted() {
        for (each in listOf(1, 3, 8)) {
            val pace = ReportPace()
            var count = 0
            var now = 5_000 * ms
            fun send(reports: Int) { count += reports * each; now += reports * 15 * ms; pace.next(count and 0xff, now) }
            repeat(20) { send(1) }
            send(5)
            assertEquals(0.06, pace.lost, 1e-6)
            send(1)
            assertEquals(0.0, pace.lost, 0.0)
        }
        // A counter that stands still is no reason to make up motion.
        val pace = ReportPace()
        for (i in 1..50) { pace.next(9, i * 40L * ms); assertEquals(0.0, pace.lost, 0.0) }
    }

    @Test fun longGapsAreNotMadeUp() {
        val ray = MotionRay("n")
        ray.run(0.5, listOf(0.0, 0.0, 0.0))
        val before = aim(ray.run(0.5, listOf(0.0, 0.0, 2.0))!!).first
        ray.bridge(0.0, 0.0, 2.0, 0.5)
        val after = aim(ray.run(0.1, listOf(0.0, 0.0, 2.0))!!).first
        assertTrue("${after - before}", after - before in -0.5f..-0.4f) // not 1.2
    }

    @Test fun learnsTheErrorInAHand() {
        val ray = MotionRay("n")
        val tremor = java.util.Random(1)
        fun hold(seconds: Int): Float {
            var last = 0f
            repeat(seconds * 200) {
                fun shake() = tremor.nextGaussian() * 0.02
                ray.sample(shake(), shake(), 0.05 + shake(), 0.0, 0.0, 1.0, 0.005)
                ray.line()?.let { last = aim(it).first }
            }
            return last
        }
        val before = hold(25)
        assertEquals(before, hold(10), 0.05f) // it would have been half a radian
    }

    @Test fun findsALargeErrorOnATable() {
        val ray = MotionRay("n")
        ray.run(8.0, listOf(0.0, 0.0, 0.2))
        assertNull(ray.run(20.0, listOf(0.0, 0.0, 0.2)))
        assertNotNull(ray.run(3.0, listOf(0.0, 0.0, 0.4))) // but later that is movement
    }

    private fun Beam.swing(name: String, from: Float, to: Float, start: Long, look: Float = 0f) {
        for (i in 0..10) ray("Z $name ${from + (to - from) * i / 10} 0.0", look, start + i * 20)
    }

    /**
     * Sends reports of quick turns to the side and back over a poor connection, and returns how far off the ray is afterwards, in degrees.
     * [arrives] tells for the number of a report how many milliseconds late it is, or null if it is lost.
     */
    private fun driftAfterSwings(arrives: (Int) -> Int?): Double {
        val swings = 20
        val player = Player(JoyConLink(JoyCon.LEFT, leftPad))
        player.motion = shortArrayOf(0, 0, 4096, 0, 0, 0)
        player.run(1000)
        val scale = Math.toRadians(936.0 / 13371)
        // Out within 0.15 seconds, a short stop, back a little slower, and a pause.
        fun speed(time: Double): Double {
            val at = time % 1.0
            fun bump(from: Double, length: Double) = if (at in from..from + length) (1 - cos(2 * PI * (at - from) / length)) / length else 0.0
            return Math.toRadians(40.0) * (bump(0.1, 0.15) - bump(0.3, 0.25))
        }
        val tremor = java.util.Random(5)
        val queue = ArrayList<Pair<Long, ByteArray>>()
        val start = player.time
        val count = (swings * 1000 + 1000) / 15
        for (i in 0 until count) {
            val report = report()
            report[1] = (i * 3).toByte()
            for (k in 0..2) {
                val time = (i * 3 + k) * 0.005
                val moving = if (time < swings) speed(time) + tremor.nextGaussian() * 0.02 else 0.0
                report.put16(13 + 12 * k + 4, 4096)
                report.put16(13 + 12 * k + 10, Math.round(moving / scale).toInt())
            }
            arrives(i)?.let { late -> queue.add(start + (i * 15L + 15 + late) * ms to report) }
        }
        var newest = 0L
        val first = aim(player.lines.last()).first
        for ((time, report) in queue) { // in order, as Bluetooth keeps it
            newest = maxOf(newest + 100_000, time)
            player.link.read(report, 49, newest) { player.lines.add(it) }
        }
        return abs(Math.toDegrees((aim(player.lines.last()).first - first).toDouble()))
    }

    @Test fun swingsEndWhereTheyBegan() {
        val random = java.util.Random(3)
        val far = ArrayList<String>()
        fun check(name: String, most: Double, arrives: (Int) -> Int?) {
            val drift = driftAfterSwings(arrives = arrives)
            if (drift > most) far.add("$name: $drift")
        }
        check("steady", 1.0) { 0 }
        check("late", 1.0) { random.nextInt(25) }
        check("bursts", 1.0) { i -> (7 - i % 8) * 15 }
        check("a stall each second", 1.0) { i -> if (i % 66 in 5..20) (20 - i % 66) * 15 else 0 }
        check("one in ten lost", 8.0) { if (random.nextInt(10) == 0) null else random.nextInt(20) }
        check("one in three lost", 15.0) { if (random.nextInt(3) == 0) null else random.nextInt(20) }
        check("runs of losses", 25.0) { i -> if (i % 9 in 3..7) null else 0 }
        assertEquals(emptyList<String>(), far)
    }

    @Test fun beamNeedsASwing() {
        val beam = Beam()
        for (i in 0..500) assertFalse(beam.ray("Z a ${i * 0.004f} 0.0", 0f, i * 20L)) // slowly
        beam.swing("a", 2f, 2.6f, 11_000, look = 1f)
        assertTrue(beam.on)
        assertEquals(1f, beam.yaw, 0.3f) // it began where the user looks
        beam.ray("Z a 2.6 0.5", 1f, 11_300)
        assertEquals(tan(0.5f) * WORKSPACE_RADIUS, beam.height, 1e-3f)
        assertFalse(beam.update(12_000))
        assertTrue(beam.update(18_000)) // put down
        assertFalse(beam.on)
    }

    @Test fun beamGivesWayToTheStick() {
        val beam = Beam()
        beam.swing("a", 0f, 0.6f, 1000)
        beam.dismiss(2000)
        assertFalse(beam.on)
        beam.swing("a", 0.6f, 0f, 2100)
        assertFalse(beam.on)
        val before = beam.ray("Z a 0.0 0.0", 0f, 3100)
        assertFalse(before)
        beam.swing("a", 0f, 0.6f, 4000)
        assertTrue(beam.on)
    }

    @Test fun beamRecenters() {
        val beam = Beam()
        beam.swing("a", 0f, 0.6f, 1000)
        beam.recenter(-2f)
        assertEquals(-2f, beam.yaw, 1e-3f)
        beam.ray("Z a 0.7 0.0", 0f, 1300)
        assertEquals(-1.9f, beam.yaw, 1e-3f)
    }

    @Test fun beamChangesHands() {
        val beam = Beam()
        beam.swing("a", 0f, 0.6f, 1000)
        beam.swing("b", 0f, 0.6f, 1300)
        assertTrue(beam.ray("Z a 0.61 0.0", 0f, 1600)) // still the first, which was just moved
        beam.swing("b", 0f, 0.6f, 4000)
        assertFalse(beam.ray("Z a 0.61 0.0", 0f, 4300))
        assertFalse(beam.ray("Z b", 0f, 4400)) // disconnected
        assertFalse(beam.on)
        for (bad in listOf("Z", "Z a x 0.0", "Z a 0.1", "Z a NaN 0.0", "Z a 0.0 99")) assertFalse(beam.ray(bad, 0f, 4500))
    }

    @Test fun beamHoldsATapStill() {
        val beam = Beam()
        beam.swing("Joy-Con_(L)", 0f, 0.6f, 1000)
        val yaw = beam.yaw
        beam.touch(true, yaw, beam.height)
        beam.ray("Z Joy-Con_(L) 0.61 0.01", 0f, 1300) // the press shakes it
        beam.touch(true, yaw, 0f)
        assertEquals(yaw, beam.yaw, 0f)
        assertEquals(0f, beam.height, 0f)
        beam.ray("Z Joy-Con_(L) 0.7 0.0", 0f, 1400) // a drag
        beam.touch(true, yaw, 0f)
        assertEquals(yaw + 0.1f, beam.yaw, 1e-3f)
        beam.ray("Z Joy-Con_(L) 0.6 0.0", 0f, 1500)
        beam.touch(true, beam.yaw, 0f)
        assertEquals(yaw, beam.yaw, 1e-3f) // which goes on
        beam.touch(false, 0f, 0f)
        assertEquals(yaw, beam.yaw, 1e-3f)
    }

    @Test fun beamStaysWhileSomethingIsHeld() {
        val beam = Beam()
        beam.swing("a", 0f, 0.6f, 1000)
        assertTrue(beam.moving(1300))
        assertFalse(beam.moving(3000))
        assertFalse(beam.update(20_000, busy = true))
        assertFalse(beam.update(25_000))
        assertTrue(beam.update(26_000))
    }

    @Test fun tellsTheRoll() {
        fun roll(line: String) = line.split(" ")[4].toFloat()
        val ray = MotionRay("n")
        val still = 0.2
        // Held tilted 0.5 rad to the right: the left side is up.
        assertEquals(0.5f, roll(ray.run(still, listOf(0.0, 0.0, 0.0)) { listOf(0.0, Math.sin(0.5), Math.cos(0.5)) }!!), 0.01f)
        assertEquals(-0.5f, roll(MotionRay("n").run(still, listOf(0.0, 0.0, 0.0)) { listOf(0.0, -Math.sin(0.5), Math.cos(0.5)) }!!), 0.01f)
    }

    @Test fun aButtonChangesHands() {
        val beam = Beam()
        beam.swing("Joy-Con_(L)", 0f, 0.6f, 1000)
        assertFalse(beam.take("Joy-Con_(R)", 1200)) // it has no ray yet
        beam.swing("Joy-Con_(R)", 0f, 0.6f, 1300)
        assertEquals(listOf(true, false), beam.rays(1500).map { it.left })
        assertTrue(beam.rays(1500).all { it.lit })
        assertFalse(beam.take("Joy-Con_(L)", 1500)) // it has the pointer already
        assertTrue(beam.take("Joy-Con_(R)", 1500))
        assertEquals(listOf(false, true), beam.rays(1500).map { it.left })
        assertEquals(listOf(true, false), beam.rays(1500).map { it.active })
        beam.dismiss(1600)
        assertFalse(beam.take("Joy-Con_(L)", 1700))
        assertTrue(beam.rays(1700).none { it.lit }) // but both are still there
        assertEquals(2, beam.rays(1700).size)
        assertEquals(0, beam.rays(40_000).size)
    }

    @Test fun theOtherHandTakesOver() {
        val beam = Beam()
        beam.swing("Joy-Con_(L)", 0f, 0.6f, 1000)
        beam.swing("Joy-Con_(R)", 0f, 0.6f, 5000)
        assertTrue(beam.take("Joy-Con_(L)", 5200))
        beam.ray("Z Joy-Con_(R) 0.7 0.0 0.3", 0f, 10_000)
        assertFalse(beam.update(11_300)) // the left one was put down
        assertFalse(beam.rays(11_300).first().left)
        assertEquals(0.3f, beam.rays(11_300).first().roll, 0f)
        assertEquals(listOf(true, false), beam.rays(11_300).map { it.lit })
        assertTrue(beam.update(17_000))
    }
}
