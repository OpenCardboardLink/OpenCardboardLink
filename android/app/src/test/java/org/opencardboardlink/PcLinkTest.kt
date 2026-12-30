package org.opencardboardlink

import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Sessions with a PC that the test plays, over streams in memory. Times are real, but short. */
class PcLinkTest {
    /** What the link writes is in [sent], one transfer each. */
    private class Memory(override val whole: Boolean = false, override val login: ByteArray? = null) : PcStream {
        val coming = LinkedBlockingQueue<ByteArray>()
        val sent = LinkedBlockingQueue<ByteArray>()
        val rest = ArrayList<Message>() // of the last transfer that was looked at
        @Volatile override var open = true
        @Volatile var stuck = false // the PC takes nothing

        override fun read(buffer: ByteArray, offset: Int, millis: Int): Int {
            val end = System.nanoTime() + millis * 1_000_000L
            while (open) {
                val next = coming.poll(5, TimeUnit.MILLISECONDS)
                if (next != null) { next.copyInto(buffer, offset); return next.size }
                if (System.nanoTime() > end) return 0
            }
            return -1
        }

        override fun write(buffer: ByteArray, size: Int): Boolean {
            while (stuck && open) Thread.sleep(1)
            if (open) sent += buffer.copyOf(size)
            return open
        }

        override fun close() { open = false }
    }

    private class Message(val type: Int, val sequence: Int, val body: ByteBuffer)

    private val log = LinkedBlockingQueue<String>()
    private val threads = ConcurrentLinkedQueue<String>()
    private val frames = LinkedBlockingQueue<ByteArray>()
    private fun note(what: String) { threads += Thread.currentThread().name; log += what }

    private val picture = object : PcPicture {
        override fun hmd(config: HmdConfig) = note("hmd ${config.width}")
        override fun config(config: VideoConfig) = note("config ${config.stream}")
        override fun frame(frame: EncodedFrame) { frames += frame.data.copyOf(frame.size); note("frame ${frame.number}") }
        override fun ended() = note("picture ended")
    }
    private val events = object : PcEvents {
        override fun connected(pc: String) = note("connected $pc")
        override fun otherVersion(pc: String) = note("other version")
        override fun status(state: Int, text: String) = note("status $state $text")
        override fun haptic(haptic: PcHaptic) = note("haptic ${haptic.millis}")
        override fun offer(offer: WifiOffer) = note("offer ${offer.pairing?.port} ${offer.text}")
        override fun ended(why: PcEnd) = note("ended $why")
        override fun closed() = note("closed")
    }
    private val phone = PhoneInfo(2560, 1440, 60000, true, false, 2560, 1440, 60, 0.063f,
        EyeView(1f, 1f, 1f, 1f), EyeView(1f, 1f, 1f, 1f), "Test")
    private var links = ArrayList<PcLink>()

    private fun link(stream: PcStream, silence: Int = 3000, mode: PcMode = PcMode.PC) =
        PcLink(stream, phone, mode, picture, events, PcTiming(silence, ping = 100, hands = 30, flush = 100)) { System.nanoTime() }
            .also { links += it; it.start() }

    @After fun end() = links.forEach { it.close() }

    // The PC's side

    private var sequence = 0
    private fun message(type: Int, version: Int = 1, fill: ByteBuffer.() -> Unit = {}): ByteArray {
        val body = ByteBuffer.allocate(16320).order(ByteOrder.LITTLE_ENDIAN).apply(fill)
        return ByteBuffer.allocate(24 + body.position()).order(ByteOrder.LITTLE_ENDIAN).putInt(0x504C434F).put(version.toByte())
            .put(type.toByte()).putShort(0).putInt(sequence++).putInt(body.position()).putLong(1).put(body.array(), 0, body.position()).array()
    }
    private fun hello(session: Int, lowest: Int = 1, highest: Int = 1) = message(1) {
        putShort(lowest.toShort()); putShort(highest.toShort()); putInt(session); put(2); put("PC".toByteArray())
    }
    private fun config(stream: Int) = message(0x20) {
        putInt(stream); put(1); put(0); putShort(2560); putShort(1440); putShort(60); putInt(40000); putShort(1); put(9)
    }
    private fun piece(stream: Int, number: Int, all: ByteArray, from: Int, to: Int, key: Boolean) = message(0x21) {
        putInt(stream); putInt(number); putInt(all.size); putInt(from); putInt(if (key) 1 else 0)
        if (from == 0) { putLong(1); putFloat(0f); putFloat(0f); putFloat(0f); putFloat(1f) }
        put(all, from, to - from)
    }
    private fun ping() = message(0x30) { putLong(42) }

    private fun messages(transfer: ByteArray): List<Message> {
        assertTrue(transfer.size <= 16383 && transfer.size % 64 != 0)
        val all = ByteBuffer.wrap(transfer).order(ByteOrder.LITTLE_ENDIAN)
        val found = ArrayList<Message>()
        while (all.hasRemaining()) {
            val at = all.position()
            assertEquals(0x504C434F, all.getInt(at))
            val size = all.getInt(at + 12)
            found += Message(all.get(at + 5).toInt(), all.getInt(at + 8), ByteBuffer.wrap(transfer, at + 24, size).slice().order(ByteOrder.LITTLE_ENDIAN))
            all.position(at + 24 + size)
        }
        return found
    }

    private fun Memory.await(type: Int, millis: Long = 2000): Message {
        val end = System.nanoTime() + millis * 1_000_000
        while (true) {
            while (rest.isNotEmpty()) rest.removeAt(0).let { if (it.type == type) return it }
            val transfer = sent.poll((end - System.nanoTime()) / 1_000_000, TimeUnit.MILLISECONDS) ?: throw AssertionError("no message of type $type")
            rest += messages(transfer)
        }
    }
    private fun expect(vararg wanted: String) { for (w in wanted) assertEquals(w, log.poll(2, TimeUnit.SECONDS)) }
    private fun nothing(millis: Long = 60) = assertNull(log.poll(millis, TimeUnit.MILLISECONDS))
    private fun greet(stream: Memory, session: Int = 5) {
        stream.coming += hello(session)
        expect("connected PC")
    }

    @Test fun saysWhoItIsFirstOverWifi() {
        val stream = Memory(login = ByteArray(32) { it.toByte() })
        link(stream)
        val login = stream.await(Ocl.WIFI_LOGIN)
        assertEquals(0, login.sequence)
        assertEquals(32, login.body.remaining())
        assertEquals(31, login.body.get(31).toInt())
        greet(stream)
        assertEquals(1, stream.await(Ocl.HELLO_ACK).sequence)
    }

    @Test fun overWifiAConnectionEndsWithItsSession() {
        for ((reason, why) in listOf(0 to "PC_LEFT", 2 to "REPLACED")) {
            val stream = Memory(login = ByteArray(32))
            link(stream)
            greet(stream)
            stream.coming += message(8) { put(reason.toByte()) }
            expect("picture ended", "ended $why", "closed")
            assertFalse(stream.open)
        }
        val quiet = Memory(login = ByteArray(32))
        link(quiet, silence = 60)
        greet(quiet)
        expect("picture ended", "ended SILENT", "closed")
        link(Memory(login = ByteArray(32)), silence = 60) // no HELLO at all
        expect("closed")
    }

    @Test fun anUnknownPhoneIsToldBeforeASession() {
        val stream = Memory(login = ByteArray(32))
        link(stream)
        stream.coming += message(8) { put(4) }
        expect("ended UNPAIRED", "closed")
    }

    @Test fun asksForWifiOverTheCable() {
        val stream = Memory()
        val link = link(stream)
        greet(stream)
        link.askWifi()
        assertEquals(0, stream.await(Ocl.WIFI_REQUEST).body.remaining())
        stream.coming += message(Ocl.WIFI_OFFER) {
            put(0); put(1); putShort(47810.toShort()); put(ByteArray(64)); put(byteArrayOf(192.toByte(), 168.toByte(), 1, 2)); put(2); put("PC".toByteArray())
        }
        expect("offer 47810 PC")
        stream.coming += message(Ocl.WIFI_OFFER) { put(1); put(0); putShort(0); put(ByteArray(64)); put(3); put("off".toByteArray()) }
        expect("offer null off")
        stream.coming += message(Ocl.WIFI_OFFER) { put(0); put(200.toByte()); putShort(1); put(ByteArray(64)); put(0) } // cut off
        expect("picture ended", "ended ERROR")
    }

    @Test fun answersHelloAndTellsAboutThePhone() {
        val stream = Memory()
        val link = link(stream)
        link.head(1, floatArrayOf(0f, 0f, 0f, 1f), FloatArray(3), true)
        stream.coming += ping() + message(8) { put(0) } + "leftovers".toByteArray() // of an earlier session
        Thread.sleep(50)
        assertEquals(0, stream.sent.size)
        nothing()
        greet(stream)
        val first = messages(stream.sent.poll(1, TimeUnit.SECONDS)!!)
        assertEquals(listOf(2, 3, 6), first.take(3).map { it.type })
        assertEquals(listOf(1, 0, 5), first[0].body.let { listOf(it.short.toInt(), it.short.toInt(), it.int) })
        assertEquals(1, first[2].body.get().toInt())
        stream.coming += hello(5) // sent before the answer came
        nothing()
        stream.coming += ping()
        stream.await(0x31).body.let {
            assertEquals(42L, it.long)
            val arrived = it.long
            assertTrue(it.long >= arrived)
        }
        stream.coming += message(7) { put(2); put(2); put("ok".toByteArray()) } + message(0x77) { putInt(1) } + message(0x12) { put(0); put(0); putShort(20); putFloat(0f); putFloat(1f) }
        expect("status 2 ok", "haptic 20")
        stream.coming += message(8) { put(0) }
        expect("picture ended", "ended PC_LEFT")
        assertTrue(stream.open)
        greet(stream, 6)
        assertEquals(setOf("pc-read"), threads.toSet())
    }

    @Test fun numbersItsMessagesWithoutGaps() {
        val stream = Memory()
        val link = link(stream)
        greet(stream)
        repeat(100) { link.head(it.toLong(), floatArrayOf(0f, 0f, 0f, 1f), FloatArray(3), true); if (it % 10 == 0) Thread.sleep(2) }
        Thread.sleep(50)
        var next = 0
        while (true) for (m in messages(stream.sent.poll() ?: break)) assertEquals(next++, m.sequence)
        assertTrue(next > 5)
    }

    @Test fun refusesAnotherVersion() {
        val stream = Memory()
        link(stream)
        stream.coming += hello(5, 2, 9)
        expect("other version")
        stream.await(2).body.let { it.short; assertEquals(1, it.short.toInt()) }
        greet(stream, 6)
    }

    @Test fun aNewHelloStartsAgain() {
        val stream = Memory()
        link(stream)
        greet(stream)
        stream.await(2)
        stream.coming += hello(7)
        expect("picture ended", "ended RESTARTED", "connected PC")
        stream.await(2).body.let { it.int; assertEquals(7, it.int) }
    }

    @Test fun endsTheSessionOverNonsense() {
        val stream = Memory()
        link(stream)
        val bad = listOf(
            message(0x21) { putInt(1) }, // too short
            "garbage that is no message".toByteArray() + ping(),
            message(0x30, version = 2) { putLong(1) },
            message(7) { put(9); put(0) },
        )
        for ((i, bytes) in bad.withIndex()) {
            greet(stream, 10 + i)
            stream.coming += bytes
            expect("picture ended", "ended ERROR")
            assertEquals(1, stream.await(8).body.get().toInt())
            Thread.sleep(20)
            assertEquals(0, stream.sent.size) // nothing follows it
        }
        greet(stream, 50)
    }

    @Test fun noticesSilenceEvenIfThePcTakesNothing() {
        val stream = Memory()
        link(stream, silence = 150)
        greet(stream)
        stream.await(2)
        repeat(6) { Thread.sleep(50); stream.coming += ping() }
        nothing(1)
        stream.stuck = true
        expect("picture ended", "ended SILENT")
        assertTrue(stream.open)
        stream.stuck = false
        greet(stream, 6)
    }

    @Test fun sendsOnlyTheNewestPose() {
        val stream = Memory()
        val link = link(stream)
        greet(stream)
        stream.await(3)
        stream.stuck = true
        val turned = floatArrayOf(0f, 0f, 0f, 1f)
        for (i in 1..500) {
            link.head(i.toLong(), turned, FloatArray(3), true)
            link.stats(1, i, 1, 2, 3, 0)
            if (i == 1) Thread.sleep(30) // it is in the write that waits
        }
        stream.coming += (1..50).map { ping() }.reduce { a, b -> a + b }
        Thread.sleep(50)
        stream.sent.clear()
        stream.stuck = false
        assertEquals(1L, stream.await(0x10).body.long)
        val next = messages(stream.sent.poll(1, TimeUnit.SECONDS)!!)
        assertEquals(500L, next.single { it.type == 0x10 }.body.long)
        assertEquals((437..500).toList(), next.filter { it.type == 0x23 }.map { it.body.getInt(4) })
        assertEquals(8, next.count { it.type == 0x31 })
    }

    @Test fun repeatsHandsUntilTheyAreGone() {
        val stream = Memory()
        val link = link(stream)
        greet(stream)
        val hand = HandPose(false).apply { connected = true; turned = true; buttons = HandPose.A; spin[0] = 1f; time = 1 }
        link.hand(HandPose(true)) // never connected, so not worth a word
        link.hand(hand)
        stream.await(0x11).body.let { assertEquals(1L, it.long); assertEquals(1, it.get().toInt()); assertEquals(1f, it.getFloat(48)) }
        repeat(3) { stream.await(0x11, 500).body.let { assertTrue(it.long > 1); assertEquals(0f, it.getFloat(48)); assertEquals(1, it.getInt(12)) } }
        hand.connected = false
        link.hand(hand)
        while (stream.await(0x11).body.get(9).toInt() != 0) { }
        Thread.sleep(80)
        assertTrue(stream.sent.flatMap { messages(it) }.none { it.type == 0x11 })
    }

    @Test fun putsFramesTogether() {
        val stream = Memory()
        val link = link(stream)
        greet(stream)
        val big = ByteArray(40000) { (it * 7).toByte() }
        stream.coming += config(3)
        stream.coming += piece(3, 1, big, 0, 16276, true)
        stream.coming += ping()
        stream.coming += piece(3, 1, big, 16276, 32576, true)
        stream.coming += piece(3, 1, big, 32576, 40000, true) + piece(3, 2, byteArrayOf(5), 0, 1, false)
        stream.coming += piece(2, 3, byteArrayOf(6), 0, 1, true) // of an older stream
        expect("config 3", "frame 1", "frame 2")
        assertArrayEquals(big, frames.poll())
        assertArrayEquals(byteArrayOf(5), frames.poll())
        nothing()
        link.stats(3, 1, 10, 20, 30, 0)
        stream.await(0x23).body.let { assertEquals(listOf(3, 1), listOf(it.int, it.int)); assertEquals(10L, it.long) }
    }

    @Test fun waitsForAKeyframeAfterALostPiece() {
        val stream = Memory(whole = true)
        link(stream)
        greet(stream)
        val data = ByteArray(1000)
        stream.coming += config(3) + piece(3, 1, data, 0, 1000, true)
        expect("config 3", "frame 1")
        stream.coming += piece(3, 2, data, 0, 1000, false).copyOf(300) // a transfer that was cut off
        stream.coming += piece(3, 3, data, 0, 1000, false)
        stream.await(0x22).body.let { assertEquals(listOf(3, 1), listOf(it.int, it.int)) }
        stream.await(0x23).body.let {
            assertEquals(listOf(3, 3), listOf(it.int, it.int))
            assertTrue(it.long > 0)
            assertEquals(listOf(0L, 0L), listOf(it.long, it.long))
            assertEquals(1, it.int)
        }
        stream.coming += piece(3, 4, data, 0, 1000, true)
        expect("frame 4")
    }

    @Test fun aCutMessageDoesNotSwallowTheNextHello() {
        val stream = Memory(whole = true)
        link(stream)
        greet(stream)
        stream.coming += config(3).copyOf(30)
        stream.coming += hello(6)
        expect("picture ended", "ended RESTARTED", "connected PC")
    }

    @Test fun modeAndSettingsReachThePc() {
        val stream = Memory()
        val link = link(stream, mode = PcMode.OWN)
        greet(stream)
        assertEquals(0, stream.await(6).body.get().toInt())
        link.mode(PcMode.PC)
        assertEquals(1, stream.await(6).body.get().toInt())
        link.bitrate(20000)
        stream.await(5).body.let { assertEquals(1, it.int); assertEquals(20000f, it.float) }
        link.phone(phone.copy(eyeDistance = 0.06f))
        assertEquals(0.06f, stream.await(3).body.getFloat(20))
    }

    @Test fun saysGoodbyeWhenClosed() {
        val stream = Memory()
        val link = link(stream)
        greet(stream)
        stream.await(2)
        link.close()
        assertEquals(3, stream.await(8).body.get().toInt())
        expect("picture ended", "ended CLOSED", "closed")
        assertFalse(stream.open)
        assertEquals(0, stream.sent.size)
        val stuck = Memory()
        val other = link(stuck)
        greet(stuck)
        stuck.stuck = true
        Thread.sleep(150)
        other.close()
        expect("picture ended", "ended CLOSED", "closed")
    }

    @Test fun survivesAnything() {
        val random = java.util.Random(4)
        val stream = Memory()
        link(stream)
        repeat(300) {
            val block = message(random.nextInt(0x40)) { repeat(random.nextInt(80)) { put(random.nextInt().toByte()) } }
            stream.coming += if (it % 5 == 0) hello(it) else if (it % 3 == 0) block.copyOf(random.nextInt(block.size) + 1) else block
        }
        val last = 99999
        stream.coming += ByteArray(16383)
        stream.coming += hello(last)
        while (stream.await(2).body.getInt(4) != last) { }
        assertTrue(stream.open)
    }

    /** Behaves like /dev/usb_accessory: closing it does not end a read or write that waits, only pulling the cable does. */
    private class Accessory {
        val lock = Object()
        var pulled = false
        var takes = true
        @Volatile var closed = false
        val fromPc = LinkedBlockingQueue<ByteArray>()
        val toPc = LinkedBlockingQueue<ByteArray>()
        val input = object : InputStream() {
            override fun read() = throw IOException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                assertTrue(len >= 16384)
                while (true) {
                    if (synchronized(lock) { pulled }) throw IOException("ENODEV")
                    fromPc.poll(2, TimeUnit.MILLISECONDS)?.let { it.copyInto(b, off); return it.size }
                }
            }
        }
        val output = object : OutputStream() {
            override fun write(b: Int) = throw IOException()
            override fun write(b: ByteArray, off: Int, len: Int) {
                while (true) {
                    if (synchronized(lock) { pulled }) throw IOException("ENODEV")
                    if (synchronized(lock) { takes }) { toPc += b.copyOfRange(off, off + len); return }
                    Thread.sleep(2)
                }
            }
        }
        val pipe = AccessoryPipe(input, output) { assertFalse(closed); closed = true }
    }

    @Test fun accessoryCanBeLeftAndUsedAgain() {
        val usb = Accessory()
        val first = usb.pipe.connect()!!
        val link = link(first)
        usb.fromPc += hello(1)
        expect("connected PC")
        while (usb.toPc.poll(1, TimeUnit.SECONDS)!!.let { messages(it) }.none { it.type == 2 }) { }
        link.close()
        expect("picture ended", "ended CLOSED", "closed")
        assertFalse(first.open)
        assertFalse(usb.closed || usb.pipe.released) // reading goes on, and nothing waited for it
        repeat(20) { usb.fromPc += hello(2) } // nobody wants these
        Thread.sleep(100)
        assertEquals(0, usb.fromPc.size)
        link(usb.pipe.connect()!!)
        nothing()
        usb.fromPc += hello(3)
        expect("connected PC")
        synchronized(usb.lock) { usb.pulled = true }
        expect("picture ended", "ended CLOSED", "closed")
        val end = System.nanoTime() + 1_000_000_000
        while (!usb.pipe.released && System.nanoTime() < end) Thread.sleep(2)
        assertTrue(usb.closed && usb.pipe.released)
        assertNull(usb.pipe.connect())
    }

    @Test fun accessoryStreamClosesWhileAWriteWaits() {
        val usb = Accessory()
        usb.takes = false
        val stream = usb.pipe.connect()!!
        var result: Boolean? = null
        val writer = Thread { result = stream.write(ByteArray(10), 10) }.apply { start() }
        Thread.sleep(30)
        stream.close()
        writer.join(1000)
        assertEquals(false, result)
        val next = usb.pipe.connect()!!
        assertEquals(-1, stream.read(ByteArray(16384), 0, 10))
        synchronized(usb.lock) { usb.takes = true }
        assertTrue(next.write(ByteArray(11), 11))
        assertEquals(listOf(10, 11), usb.toPc.map { it.size })
        assertEquals(0, next.read(ByteArray(16384), 0, 10))
        usb.fromPc += ByteArray(7)
        assertEquals(7, next.read(ByteArray(16384), 0, 1000))
        for (i in 1..50) usb.fromPc += ByteArray(i)
        for (i in 1..50) assertEquals(i, next.read(ByteArray(16384), 0, 1000))
        synchronized(usb.lock) { usb.pulled = true }
    }

    @Test fun worksOverTcp() {
        val port = java.net.ServerSocket(0).use { it.localPort }
        val listener = LoopbackPort(port) { link(it) }
        repeat(2) {
            Socket("127.0.0.1", port).use { pc ->
                pc.getOutputStream().write(hello(it + 1))
                expect("connected PC")
                assertTrue(pc.getInputStream().read() == 'O'.code)
            }
            expect("picture ended", "ended CLOSED", "closed")
        }
        listener.close()
    }
}
