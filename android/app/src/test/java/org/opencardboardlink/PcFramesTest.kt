package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class PcFramesTest {
    private data class Stat(val stream: Int, val number: Int, val decodedAt: Long, val shownAt: Long, val dropped: Int)

    private val stats = mutableListOf<Stat>()
    private val asked = mutableListOf<Pair<Int, Int>>()
    private val frames = PcFrames(object : PcReports {
        override fun stats(stream: Int, number: Int, receivedAt: Long, decodedAt: Long, shownAt: Long, dropped: Int) {
            stats += Stat(stream, number, decodedAt, shownAt, dropped)
        }
        override fun needKeyframe(stream: Int, lastGood: Int) { asked += stream to lastGood }
    })
    private val out = ShownFrame()
    private var now = 5_000_000_000L

    private fun begin(stream: Int = 1, width: Int = 2560) = frames.begin(VideoConfig(stream, false, width, 1440, 60, ByteArray(0)))
    private fun send(number: Int, key: Boolean = false, stream: Int = 1, rotation: FloatArray = floatArrayOf(0f, 0f, 0f, 1f)): Long {
        now += 16_000_000
        return frames.accept(EncodedFrame(stream, number, key, ByteArray(10), 10, rotation, now), now)
    }
    private fun ready() { frames.usable(true); begin() }

    @Test fun eachFrameKeepsItsOwnRotation() {
        ready()
        val views = HmdConfig(1280, 1440, 60000, 0.064f, EyeView(1f, 1f, 1f, 1f), EyeView(1f, 1f, 1f, 1f))
        frames.hmd(views)
        val a = send(1, true, rotation = floatArrayOf(0f, 0.6f, 0f, 0.8f))
        val b = send(2, rotation = floatArrayOf(0f, 0f, 2f, 0f))
        assertEquals(a, frames.decoded(a, now))
        assertEquals(b, frames.decoded(b, now))
        assertFalse(frames.visible)
        assertTrue(frames.shown(a, now + 5, out))
        assertArrayEquals(floatArrayOf(0f, 0.6f, 0f, 0.8f), out.rotation, 1e-6f)
        assertTrue(frames.shown(b, now + 9, out))
        assertArrayEquals(floatArrayOf(0f, 0f, 1f, 0f), out.rotation, 1e-6f)
        assertSame(views, out.views)
        assertEquals(2560, out.width)
        assertTrue(frames.visible)
        assertTrue(frames.shown(b, now + 20, out)) // still there, but reported only once
        assertEquals(listOf(Stat(1, 1, now, now + 5, 0), Stat(1, 2, now, now + 9, 0)), stats)
    }

    @Test fun aLostDecoderHidesThePictureUntilTheNext() {
        ready()
        val a = send(1, true)
        frames.decoded(a, now)
        frames.shown(a, now, out)
        frames.gone()
        assertFalse(frames.visible)
        assertFalse(frames.shown(a, now, out))
        val b = send(2, true)
        frames.decoded(b, now)
        assertTrue(frames.shown(b, now, out))
        assertTrue(frames.visible)
    }

    @Test fun olderPicturesAreGivenUpForTheNewest() {
        ready()
        val times = (1..3).map { send(it, it == 1) }
        times.forEach { frames.decoded(it, now) }
        assertTrue(frames.shown(times[2], now, out))
        assertEquals(listOf(1 to 0L, 2 to 0L, 3 to now), stats.map { it.number to it.shownAt })
        assertEquals(2, stats.last().dropped)
        assertTrue(asked.isEmpty())
    }

    @Test fun aSurfaceNobodyReadsDoesNotFillUp() {
        ready()
        val times = (1..5).map { send(it, it == 1) }
        assertEquals(times.take(3) + listOf(PcFrames.NONE, PcFrames.NONE), times.map { frames.decoded(it, now) })
        assertEquals(listOf(4, 5), stats.map { it.number })
        assertTrue(frames.shown(times[2], now, out))
        assertNotEquals(PcFrames.NONE, send(6)) // everything was decoded, so nothing is missing
    }

    @Test fun theRingHasAnEnd() {
        ready()
        for (n in 1..PcFrames.SIZE) assertNotEquals(PcFrames.NONE, send(n, n == 1))
        assertEquals(PcFrames.NONE, send(PcFrames.SIZE + 1))
        assertEquals(1, asked.size)
        assertEquals(PcFrames.SIZE + 1, stats.single().number)
        // Long runs reuse the places.
        frames.needKeyframe(now)
        assertEquals(PcFrames.SIZE + 1, stats.size)
        for (n in 100..1100) {
            val time = send(n, n == 100)
            assertEquals(time, frames.decoded(time, now))
            assertTrue(frames.shown(time, now, out))
        }
        assertEquals(PcFrames.SIZE + 1, stats.last().dropped)
    }

    @Test fun framesOfOtherStreamsAreLeftOut() {
        frames.usable(true)
        assertEquals(PcFrames.NONE, send(1, true)) // no stream yet
        begin(7)
        assertNotEquals(PcFrames.NONE, send(2, true, 7))
        begin(8, 1920)
        assertEquals(PcFrames.NONE, send(3, true, 7))
        assertTrue(asked.isEmpty())
        val time = send(4, true, 8)
        frames.decoded(time, now)
        assertTrue(frames.shown(time, now, out))
        assertEquals(1920, out.width)
    }

    @Test fun aNewDecoderGivesUpOnlyEarlierStreams() {
        ready()
        val old = send(1, true)
        val epoch = begin(2)
        val fresh = send(2, true, 2)
        frames.onlyFrom(epoch)
        assertFalse(frames.wanted(old))
        assertTrue(frames.wanted(fresh))
        assertEquals(listOf(1), stats.map { it.number })
    }

    @Test fun aGapNeedsAKeyframe() {
        ready()
        frames.decoded(send(1, true), now)
        assertEquals(PcFrames.NONE, send(3))
        assertEquals(listOf(1 to 1), asked)
        assertEquals(PcFrames.NONE, send(4)) // no gap any more, but it builds on what is missing
        assertEquals(1, asked.size)
        assertNotEquals(PcFrames.NONE, send(5, true))
        assertNotEquals(PcFrames.NONE, send(6))
        assertFalse(frames.remind(now))
    }

    @Test fun keyframesAreNotAskedForTooOften() {
        ready()
        for (n in 1..60) send(n) // 960 ms, all without a keyframe
        assertEquals(4, asked.size)
        now += PcFrames.ASK_PAUSE
        assertTrue(frames.remind(now)) // also when no frames come
        assertEquals(5, asked.size)
        assertTrue(frames.remind(now))
        assertEquals(5, asked.size)
    }

    @Test fun badSizesAreRefused() {
        ready()
        for (size in listOf(-1, 0, 11, PcFrames.MOST_BYTES + 1))
            assertEquals(PcFrames.NONE, frames.accept(EncodedFrame(1, 1, true, ByteArray(10), size, receivedAt = now), now))
        assertEquals(4, stats.size)
    }

    @Test fun nothingIsAskedForWithoutASurface() {
        begin()
        assertEquals(PcFrames.NONE, send(1, true))
        frames.needKeyframe(now)
        assertFalse(frames.remind(now))
        assertTrue(asked.isEmpty())
        frames.usable(true)
        frames.needKeyframe(now)
        assertEquals(listOf(1 to 0), asked)
    }

    @Test fun nothingFromBeforeABreakIsSeen() {
        for (end in listOf<() -> Unit>({ frames.forget() }, { frames.usable(false) })) {
            ready()
            val time = send(1, true)
            val late = send(2)
            frames.decoded(time, now)
            assertTrue(frames.shown(time, now, out))
            end()
            assertFalse(frames.visible)
            ready()
            val next = send(3, true)
            assertFalse(frames.shown(time, now, out))
            assertEquals(PcFrames.NONE, frames.decoded(late, now)) // and is not taken for the new one
            assertTrue(frames.wanted(next))
        }
    }

    @Test fun aSessionEndsWithoutReports() {
        ready()
        send(1, true)
        frames.forget()
        assertTrue(stats.isEmpty())
        assertEquals(PcFrames.NONE, send(2, true))
        assertTrue(asked.isEmpty())
    }

    @Test fun decodersThatChangeOrSwallowTimes() {
        ready()
        val times = (1..4).map { send(it, it == 1) }
        assertEquals(times[0], frames.decoded(123, now))
        assertEquals(times[2], frames.decoded(times[2], now))
        assertEquals(listOf(2), stats.map { it.number })
        assertEquals(PcFrames.NONE, frames.decoded(times[2], now))
    }

    @Test fun timesAlwaysGrow() {
        ready()
        val frame = EncodedFrame(1, 1, true, ByteArray(1), 1, receivedAt = now)
        val first = frames.accept(frame, now)
        assertEquals(now / 1000, first)
        frame.number = 2
        assertEquals(first + 1, frames.accept(frame, now))
    }

    // Directions and pictures

    /** A turn by degrees around x (up), then y (left), then z (counterclockwise). */
    private fun turned(up: Double, left: Double, roll: Double = 0.0): FloatArray {
        fun q(axis: Int, degrees: Double) = DoubleArray(4).also { it[axis] = sin(Math.toRadians(degrees) / 2); it[3] = cos(Math.toRadians(degrees) / 2) }
        fun times(a: DoubleArray, b: DoubleArray) = doubleArrayOf(
            a[3] * b[0] + a[0] * b[3] + a[1] * b[2] - a[2] * b[1], a[3] * b[1] - a[0] * b[2] + a[1] * b[3] + a[2] * b[0],
            a[3] * b[2] + a[0] * b[1] - a[1] * b[0] + a[2] * b[3], a[3] * b[3] - a[0] * b[0] - a[1] * b[1] - a[2] * b[2])
        return times(times(q(1, left), q(0, up)), q(2, roll)).map { it.toFloat() }.toFloatArray()
    }

    private val identity = FloatArray(16) { if (it % 5 == 0) 1f else 0f }

    /** The view matrix of a head with this rotation. */
    private fun viewOf(rotation: FloatArray) = FloatArray(16).also { m ->
        PcMath.turn(identity, rotation, m)
        for (i in 0..2) for (j in 0 until i) { val t = m[i * 4 + j]; m[i * 4 + j] = m[j * 4 + i]; m[j * 4 + i] = t }
    }

    private fun apply(m: FloatArray, v: FloatArray) = FloatArray(3) { m[it] * v[0] + m[4 + it] * v[1] + m[8 + it] * v[2] }

    /** The tangents, right and up, where the head sees what the frame shows at these tangents. */
    private fun seen(frame: FloatArray, head: FloatArray, x: Float, y: Float): Pair<Float, Float> {
        val turn = FloatArray(16).also { PcMath.turn(viewOf(head), frame, it) }
        val (a, b, c) = apply(turn, floatArrayOf(x, y, -1f))
        assertTrue(c < 0)
        return a / -c to b / -c
    }

    @Test fun aStillHeadSeesTheFrameAsItIs() {
        val head = turned(20.0, -70.0, 15.0)
        val (x, y) = seen(head, head, 0.4f, -0.3f)
        assertEquals(0.4f, x, 1e-5f)
        assertEquals(-0.3f, y, 1e-5f)
    }

    @Test fun thePictureMovesAgainstTheHead() {
        val still = turned(0.0, 0.0)
        val ten = tan(Math.toRadians(10.0)).toFloat()
        seen(still, turned(0.0, -10.0), 0f, 0f).let { (x, y) -> assertEquals(-ten, x, 1e-5f); assertEquals(0f, y, 1e-5f) } // turned right
        seen(still, turned(10.0, 0.0), 0f, 0f).let { (x, y) -> assertEquals(0f, x, 1e-5f); assertEquals(-ten, y, 1e-5f) } // looks up
        // The left ear goes down, so what was at the right moves down.
        seen(still, turned(0.0, 0.0, 10.0), 1f, 0f).let { (x, y) ->
            assertEquals(cos(Math.toRadians(10.0)).toFloat(), x, 1e-5f)
            assertEquals(-sin(Math.toRadians(10.0)).toFloat(), y, 1e-5f)
        }
    }

    @Test fun everythingStaysWhereItIsInTheWorld() {
        val frame = turned(12.0, 33.0, -8.0)
        val head = turned(-5.0, 51.0, 20.0)
        for (x in listOf(-0.7f, 0f, 0.7f)) for (y in listOf(-0.8f, 0.1f, 0.8f)) {
            fun world(rotation: FloatArray, x: Float, y: Float): List<Float> {
                val m = FloatArray(16).also { PcMath.turn(identity, rotation, it) }
                val size = sqrt(x * x + y * y + 1)
                return apply(m, floatArrayOf(x / size, y / size, -1 / size)).toList()
            }
            val (a, b) = seen(frame, head, x, y)
            assertArrayEquals(world(frame, x, y).toFloatArray(), world(head, a, b).toFloatArray(), 1e-5f)
        }
    }

    @Test fun cornersMatchTheViews() {
        val view = EyeView(1.2f, 0.8f, 0.9f, 1.1f)
        val c = FloatArray(20)
        for (eye in 0..1) {
            PcMath.corners(view, eye, 2560, 1440, c)
            for (n in 0..3) {
                val (x, y, z, u, v) = c.toList().subList(n * 5, n * 5 + 5)
                assertEquals(-1f, z, 0f)
                // A pixel's place in the picture is its direction in the view.
                assertEquals(x, -1.2f + (u * 2 - eye) * 2f, 1e-5f)
                assertEquals(y, -1.1f + v * 2f, 1e-5f)
                // One pixel of 2560 inside this eye's half.
                assertTrue(u >= eye / 2f + 0.99f / 2560 && u <= (eye + 1) / 2f - 0.99f / 2560)
            }
            assertTrue(c[0] < 0 && c[1] > 0 && c[15] > 0 && c[16] < 0) // from the top left to the bottom right
        }
        PcMath.corners(view, 0, 0, 0, c)
        assertTrue(c.all { it.isFinite() })
    }

    @Test fun rotationsGetLengthOne() {
        val q = FloatArray(4)
        for (bad in listOf(floatArrayOf(0f, 0f, 0f, 0f), floatArrayOf(Float.NaN, 0f, 0f, 1f), floatArrayOf(1e30f, 0f, 0f, 1e30f))) {
            PcMath.unit(bad, q)
            assertArrayEquals(floatArrayOf(0f, 0f, 0f, 1f), q, 0f)
        }
    }

    @Test fun viewsAreWhatTheLensReads() {
        val plain = PcMath.eyeView(0, null, 0f, 2560, 1440)
        assertEquals(tan(Math.toRadians(40.0)).toFloat(), plain.top, 1e-5f)
        assertEquals(plain.top * 1280 / 1440, plain.left, 1e-5f)
        val lens = PcMath.eyeView(1, null, Lens.DEFAULT, 2560, 1440)
        assertEquals(Lens.halfView(Lens.DEFAULT, 1280f / 1440).first, lens.right, 0f)
        assertTrue(lens.top > plain.top && lens.top == lens.bottom && lens.left == lens.right)
        val optics = ViewerOptics.of(Viewer.CARDBOARD_V2, ScreenSize(0.1254f, 0.0706f), Lens.DEFAULT)!!
        for (eye in 0..1) {
            val view = PcMath.eyeView(eye, optics, Lens.DEFAULT, 2560, 1440)
            val drawn = optics.view(eye)
            assertEquals(EyeView(drawn.left, drawn.right, drawn.top, drawn.bottom), view)
        }
    }

    // Decoders

    @Test fun theLargestVideoThatKeepsUp() {
        fun blocks(perSecond: Double) = { w: Int, h: Int -> perSecond / (ceil(w / 16.0) * ceil(h / 16.0)) }
        assertEquals(VideoLimit(2560, 1440, 60), VideoLimit.of(2560, 1440, 60f, rate = blocks(972000.0)))
        assertEquals(VideoLimit(1920, 1080, 60), VideoLimit.of(2560, 1440, 60f, rate = blocks(589824.0)))
        assertEquals(VideoLimit(2560, 1440, 60), VideoLimit.of(3840, 2160, 120f, rate = blocks(4e6)))
        assertEquals(VideoLimit(2340, 1080, 90), VideoLimit.of(2340, 1080, 90f, rate = blocks(4e6)))
        assertEquals(VideoLimit(1920, 1080, 30), VideoLimit.of(1920, 1080, 60f) { _, _ -> 30.0 })
        assertEquals(60, VideoLimit.of(1920, 1080, 59.94f) { _, _ -> 60.0 }!!.fps)
        assertNull(VideoLimit.of(1920, 1080, 60f) { _, _ -> 0.0 })
        assertNull(VideoLimit.of(0, 0, 60f) { _, _ -> 60.0 })
    }

    @Test fun h265MayDoMoreThanH264() {
        val full = VideoLimit(1920, 1080, 60)
        val large = VideoLimit(2560, 1440, 60)
        fun of(h264: VideoLimit?, h265: VideoLimit?) = VideoLimits.of(h264, h265)?.let { listOf(it.h264, it.h265, it.every, it.more) }
        assertEquals(listOf(true, true, full, large), of(full, large)) // as on a Galaxy Note 4
        assertEquals(listOf(true, true, full, null), of(full, full))
        assertEquals(listOf(true, false, large, null), of(large, full))
        assertEquals(listOf(true, false, full, null), of(full, VideoLimit(2560, 1440, 30))) // larger, but slower
        assertEquals(listOf(false, true, large, null), of(null, large))
        assertEquals(listOf(true, false, full, null), of(full, null))
        assertNull(of(null, null))
    }

    @Test fun everySecondPictureOverWifi() {
        val view = EyeView(1f, 1f, 1f, 1f)
        fun fps(hertz: Int, fps: Int) = PhoneInfo(2560, 1440, hertz * 1000, true, false, 1280, 720, fps, 0.063f, view, view, "").halfRate().videoFps
        assertEquals(30, fps(60, 60))
        assertEquals(30, fps(60, 30)) // a slow decoder is at half already
        assertEquals(45, fps(90, 90))
        assertEquals(30, fps(120, 60))
    }

    @Test fun oldPhonesTellTooLittle() {
        val declared = 244800.0 // full HD at 30, on a chip that does more
        fun of(sdk: Int, wanted: Int = 0) = VideoLimit.of(2560, 1440, 60f, wanted) { w, h ->
            expectedRate(declared / (ceil(w / 16.0) * ceil(h / 16.0)), null, sdk)
        }
        assertEquals(VideoLimit(1920, 1080, 60), of(23))
        assertEquals(VideoLimit(1280, 720, 60), of(30))
        assertEquals(VideoLimit(2560, 1440, 60), of(23, 2560)) // the user knows better
        assertEquals(VideoLimit(1280, 720, 60), of(23, 1280))
        assertEquals(VideoLimit(1920, 1080, 60), VideoLimit.of(1920, 1080, 60f, 2560) { _, _ -> 30.0 })
        assertEquals(VideoLimit(1920, 1080, 60), VideoLimit.of(2560, 1440, 60f, 2560) { w, _ -> if (w > 1920) 0.0 else 30.0 })
        assertEquals(70.0, expectedRate(30.0, 70.0, 23), 0.0)
        assertEquals(30.0, expectedRate(30.0, 20.0, 23), 0.0)
    }

    @Test fun softwareDecodersAreKnownByName() {
        for (name in listOf("OMX.google.h264.decoder", "c2.android.hevc.decoder", "OMX.SEC.avc.sw.dec", "OMX.ffmpeg.h264.decoder")) assertFalse(hardwareDecoder(name))
        for (name in listOf("OMX.qcom.video.decoder.avc", "OMX.Exynos.AVC.Decoder", "OMX.SEC.avc.dec")) assertTrue(hardwareDecoder(name))
    }
}
