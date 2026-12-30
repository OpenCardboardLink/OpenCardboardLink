package org.opencardboardlink

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** One connection after the other, with a PC that the test plays. This thread is the app's main thread. */
class PcSessionTest {
    private class Memory : PcStream {
        val coming = LinkedBlockingQueue<ByteArray>()
        val sent = LinkedBlockingQueue<ByteArray>()
        override val whole = true
        @Volatile override var open = true
        @Volatile var slow = false // its reader notices the end only later
        override fun read(buffer: ByteArray, offset: Int, millis: Int): Int {
            val next = coming.poll(5, TimeUnit.MILLISECONDS)
            if (next != null) { next.copyInto(buffer, offset); return next.size }
            while (slow) Thread.sleep(1)
            return if (open) 0 else -1
        }
        override fun write(buffer: ByteArray, size: Int): Boolean { if (open) sent += buffer.copyOf(size); return open }
        override fun close() { open = false }

        /** The first message of a type, without its header. */
        fun await(type: Int): ByteBuffer {
            val end = System.nanoTime() + 2_000_000_000
            while (System.nanoTime() < end) {
                val all = ByteBuffer.wrap(sent.poll(2, TimeUnit.SECONDS) ?: break).order(ByteOrder.LITTLE_ENDIAN)
                while (all.hasRemaining()) {
                    val at = all.position()
                    val size = all.getInt(at + 12)
                    if (all.get(at + 5).toInt() == type) { all.position(at + 24); return all.slice().order(ByteOrder.LITTLE_ENDIAN) }
                    all.position(at + 24 + size)
                }
            }
            throw AssertionError("no message of type $type")
        }
    }

    private val main = LinkedBlockingQueue<() -> Unit>()
    private val log = LinkedBlockingQueue<String>()
    private val picture = object : PcPicture {
        override fun hmd(config: HmdConfig) {}
        override fun config(config: VideoConfig) {}
        override fun frame(frame: EncodedFrame) {}
        override fun ended() { log += "picture ended" }
    }
    private val status = PcStatus().apply { fast = true; cable = PcUsb.State.OPEN }
    private val session = PcSession(picture, status, { System.nanoTime() }, { main += it }, {})
    private val view = EyeView(1f, 1f, 1f, 1f)
    private val phone = PhoneInfo(2560, 1440, 60000, true, false, 2560, 1440, 60, 0.063f, view, view, "Test")

    @After fun end() = session.close {}

    private fun until(what: String, true_: () -> Boolean) {
        val end = System.nanoTime() + 2_000_000_000
        while (!true_()) {
            if (System.nanoTime() > end) throw AssertionError("never: $what")
            main.poll(5, TimeUnit.MILLISECONDS)?.invoke()
        }
    }

    private fun hello(session: Int, name: String = "desk"): ByteArray {
        val text = name.toByteArray()
        return ByteBuffer.allocate(24 + 9 + text.size).order(ByteOrder.LITTLE_ENDIAN).putInt(0x504C434F).put(1).put(1).putShort(0)
            .putInt(0).putInt(9 + text.size).putLong(1).putShort(1).putShort(1).putInt(session).put(text.size.toByte()).put(text).array()
    }

    private fun connect(number: Int = 1): Memory {
        val stream = Memory()
        session.phone(phone)
        session.open(stream)
        stream.coming += hello(number)
        until("connected") { status.pc != null }
        return stream
    }

    @Test fun needsToKnowThePhoneFirst() {
        val stream = Memory()
        session.open(stream)
        assertFalse(stream.open)
    }

    @Test fun startsInTheModeThereIsAndFollowsIt() {
        session.mode = PcMode.PC
        val stream = connect()
        assertEquals(PcStep.WAITING, status.step(false))
        assertEquals(1, stream.await(6).get().toInt())
        session.mode = PcMode.PAUSED
        assertEquals(2, stream.await(6).get().toInt())
    }

    @Test fun thePcRecentersOnlyWithTheHeadItBelongsTo() {
        val stream = connect()
        session.mode = PcMode.PC
        stream.await(6)
        val tracker = Tracker().apply { start(TrackingSource.GAME_ROTATION) }
        session.recenter() // the renderer has not followed yet
        val now = System.nanoTime()
        tracker.rotation(floatArrayOf(0f, 0f, 0f, 1f), now, now)
        session.track(tracker, 0.5f)
        val types = mutableListOf<Int>()
        while (5 !in types) {
            val all = ByteBuffer.wrap(stream.sent.poll(2, TimeUnit.SECONDS) ?: break).order(ByteOrder.LITTLE_ENDIAN)
            while (all.hasRemaining()) { val at = all.position(); types += all.get(at + 5).toInt(); all.position(at + 24 + all.getInt(at + 12)) }
        }
        assertTrue("$types", 16 in types && types.indexOf(16) < types.indexOf(5))
    }

    @Test fun everySessionGetsTheBitrate() {
        session.bitrate = 30
        for (number in 1..2) {
            val stream = connect(number)
            val body = stream.await(5)
            assertEquals(1, body.get(0).toInt())
            assertEquals(30_000f, body.getFloat(4), 0f)
            stream.close()
            until("ended") { status.pc == null }
        }
    }

    @Test fun theNextConnectionWaitsForTheEndOfTheLast() {
        val first = connect()
        first.slow = true
        first.close()
        val skipped = Memory()
        val second = Memory()
        session.open(skipped)
        session.open(second)
        assertFalse(skipped.open)
        second.coming += hello(2, "laptop")
        Thread.sleep(50)
        assertNull(second.sent.poll()) // the first might still end the picture
        first.slow = false
        until("the second") { status.pc == "laptop" }
        assertEquals("picture ended", log.poll())
        assertNull(log.poll())
    }

    @Test fun handsGoWhenThePcIsNotShown() {
        session.mode = PcMode.PC
        val stream = connect()
        session.hands.press("k:96")
        assertEquals(1, stream.await(0x11).get(9).toInt() and 1)
        session.mode = PcMode.OWN
        val end = System.nanoTime() + 2_000_000_000
        while (stream.await(0x11).get(9).toInt() and 1 != 0) assertTrue(System.nanoTime() < end)
    }

    @Test fun saysGoodbyeBeforeThePictureCanGo() {
        val stream = connect()
        var done = 0
        session.close { done++ }
        assertEquals(0, done)
        assertEquals(Ocl.USER_REQUEST, stream.await(8).get().toInt())
        until("closed") { done > 0 }
        assertEquals("picture ended", log.poll())
        assertFalse(stream.open)
        val late = Memory()
        session.open(late)
        assertFalse(late.open)
        assertEquals(1, done)
    }

    @Test fun closesAtOnceWithoutAPc() {
        var done = 0
        session.close { done++ }
        assertEquals(1, done)
    }
}
