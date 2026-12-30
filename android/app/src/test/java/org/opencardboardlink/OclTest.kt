package org.opencardboardlink

import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Random

class OclTest {
    private val file = File("../../linux/protocol/vectors.txt") // from android/app, where Gradle runs the tests
    private val now = 0x1112131415161718L
    private val left60 = floatArrayOf(0f, 0.5f, 0f, 0.8660254f)

    private fun bytes(hex: String) = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** Examples by name. Skips the test until the PC's part of the repository is here. */
    private fun vectors(kind: String): Map<String, ByteArray> {
        assumeTrue("linux/protocol/vectors.txt is not here", file.exists())
        return file.readLines().map { it.split(" ") }.filter { it[0] == kind }.associate { it[1] to bytes(it[2]) }
    }

    private fun read(message: ByteArray) = OclReader().apply {
        message.copyInto(bytes, room())
        filled(message.size)
        assertTrue(next())
        assertEquals(0L, skipped)
    }

    /** The content of one message, or null if it is refused or of a type that only the phone sends. */
    private fun OclReader.content(): Any? = when (type) {
        Ocl.HELLO -> hello()
        Ocl.HMD_CONFIG -> hmdConfig()
        Ocl.APP_STATUS -> appStatus()
        Ocl.DISCONNECT -> disconnect()
        Ocl.CONTROLLER_HAPTIC -> haptic()
        Ocl.VIDEO_CONFIG -> videoConfig()
        Ocl.WIFI_OFFER -> wifiOffer()
        Ocl.VIDEO_FRAME -> VideoPiece().takeIf { videoPiece(it) }
        Ocl.PING -> ping()
        Ocl.PONG -> LongArray(3).takeIf { pong(it) }
        else -> null
    }

    @Test fun readsWhatThePcSends() {
        val all = vectors("ok")
        fun of(name: String) = read(all.getValue(name))

        of("hello").hello()!!.let { assertEquals(listOf(1, 1, 0xA1B2C3D4.toInt(), "PC"), listOf(it.lowest, it.highest, it.session, it.name)) }
        assertEquals(HmdConfig(1280, 1440, 60000, 0.0625f, EyeView(1f, 0.75f, 1.25f, 1f), EyeView(0.75f, 1f, 1.25f, 1f)), of("hmd_config").hmdConfig())
        assertEquals(1 to "Start SteamVR", of("app_status").appStatus())
        assertEquals(Ocl.USER_REQUEST, of("disconnect").disconnect())
        of("controller_haptic").haptic()!!.let { assertEquals(listOf(true, 50, 160f, 0.5f), listOf(it.left, it.millis, it.hertz, it.strength)) }
        of("video_config").videoConfig()!!.let {
            assertEquals(listOf(7, false, 2560, 1440, 60), listOf(it.stream, it.h265, it.width, it.height, it.fps))
            assertArrayEquals(bytes("0000000167640033"), it.codecData)
        }
        assertEquals(5L, of("ping").ping())
        all["wifi_offer"]?.let { read(it).wifiOffer()!!.pairing!! }?.let {
            assertEquals(47810, it.port)
            assertEquals("PC", it.name)
            assertEquals(31, it.certificate[31].toInt())
            assertEquals(0xBF.toByte(), it.key[31])
            assertEquals(listOf("c0a80114", "0a000005"), it.addresses.map { a -> a.joinToString("") { b -> "%02x".format(b) } })
        }
        all["wifi_offer_off"]?.let { read(it).wifiOffer()!! }?.let { assertNull(it.pairing); assertEquals("Off", it.text) }
        LongArray(3).let { assertTrue(of("pong").pong(it)); assertArrayEquals(longArrayOf(5, 6, 7), it) }
        assertEquals(Ocl.PADDING, of("padding").type)
        assertEquals(now, 0x1112131415161718L)

        val frames = FrameBuilder()
        val piece = VideoPiece()
        val first = of("video_frame_first")
        assertTrue(first.videoPiece(piece))
        assertFalse(frames.add(piece, first.bytes))
        val rest = of("video_frame_rest")
        assertTrue(rest.videoPiece(piece))
        assertTrue(frames.add(piece, rest.bytes))
        val frame = frames.frame
        assertEquals(listOf(7, 3, true, 12), listOf(frame.stream, frame.number, frame.keyframe, frame.size))
        assertArrayEquals(ByteArray(12) { it.toByte() }, frame.data.copyOf(12))
        assertArrayEquals(left60, frame.rotation, 1e-6f)
        assertEquals(0, frames.broken)
    }

    @Test fun writesWhatThePhoneSends() {
        val all = vectors("ok")
        fun check(name: String, write: OclWriter.() -> Boolean) {
            val out = OclWriter()
            assertTrue(name, out.write())
            assertArrayEquals(name, all.getValue(name), out.bytes.copyOf(out.size))
        }
        val phone = PhoneInfo(2560, 1440, 60000, true, true, 2560, 1440, 60, 0.0625f,
            EyeView(1f, 0.75f, 1.25f, 1f), EyeView(0.75f, 1f, 1.25f, 1f), "Note 4")
        check("hello_ack") { helloAck(0, 0xA1B2C3D4.toInt(), now) }
        check("device_info") { deviceInfo(phone, now) }
        if ("device_info_h265" in all) check("device_info_h265") { deviceInfo(phone.copy(videoWidth = 1920, videoHeight = 1080, more = VideoLimit(2560, 1440, 60)), now) }
        check("config_update") { configUpdate(Ocl.BITRATE, 25000f, now) }
        check("mode_change") { modeChange(PcMode.PC.ordinal, now) }
        if ("wifi_login" in all) { // not before the PC's part is here
            check("wifi_request") { wifiRequest(now) }
            check("wifi_login") { wifiLogin(ByteArray(32) { (0xA0 + it).toByte() }, now) }
        }
        check("disconnect") { disconnect(Ocl.USER_REQUEST, now) }
        check("head_pose") { headPose(123456789, left60, floatArrayOf(0f, 0.5f, 0f), true, now) }
        check("controller_pose") {
            controllerPose(HandPose(false).apply {
                time = 123456789; connected = true; turned = true; battery = 80; buttons = HandPose.A or HandPose.GRIP
                x = -0.5f; y = 1f; trigger = 0.25f; grip = 1f
                left60.copyInto(rotation)
            }, now)
        }
        check("video_request") { videoRequest(7, 2, now) }
        check("video_stats") { videoStats(7, 3, 100, 200, 300, 4, now) }
    }

    /** The examples of these have other times in them than the header, which this phone never writes. */
    @Test fun writesPingAndPong() {
        val out = OclWriter()
        out.ping(9)
        out.pong(5, 6, 7)
        val reader = read(out.bytes.copyOf(out.size))
        assertEquals(9L, reader.ping())
        assertTrue(reader.next())
        assertEquals(1, reader.sequence)
        LongArray(3).let { assertTrue(reader.pong(it)); assertArrayEquals(longArrayOf(5, 6, 7), it) }
    }

    @Test fun refusesBadMessages() {
        for ((name, message) in vectors("bad")) assertNull(name, read(message).content())
        val out = OclWriter()
        assertFalse(out.headPose(1, left60, floatArrayOf(Float.NaN, 0f, 0f), true, now))
        assertFalse(out.headPose(1, FloatArray(4), FloatArray(3), true, now))
        assertEquals(0, out.size)
    }

    @Test fun refusesEachMessageThatIsTooShort() {
        for ((name, message) in vectors("ok")) {
            val whole = read(message)
            if (whole.content() == null) continue
            val least = when (name) { "video_config" -> 18 + 8; "video_frame_first" -> 45; "video_frame_rest" -> 21; else -> message.size - Ocl.HEADER }
            for (size in 0 until least) {
                val cut = message.copyOf(Ocl.HEADER + size)
                cut[12] = size.toByte()
                assertNull("$name with $size", read(cut).content())
            }
            val longer = message.copyOf(message.size + 3) // from a later version
            longer[12] = (longer[12] + 3).toByte()
            if (name != "video_frame_rest") assertNotNull(name, read(longer).content())
        }
    }

    private fun stream(): ByteArray {
        val out = OclWriter()
        for (i in 0 until 40) if (i % 3 == 0) out.disconnect(i % 4, 1) else out.pong(i.toLong(), 2, 3)
        return out.bytes.copyOf(out.size)
    }

    @Test fun readsMessagesWhereverTheyAreCut() {
        val all = stream()
        val random = Random(1)
        for (most in intArrayOf(1, 2, 23, 25, 100, 5000)) {
            val reader = OclReader()
            var at = 0
            var found = 0
            while (at < all.size) {
                val count = minOf(1 + random.nextInt(most), all.size - at)
                System.arraycopy(all, at, reader.bytes, reader.room(), count)
                reader.filled(count)
                at += count
                while (reader.next()) {
                    assertEquals(found, reader.sequence)
                    if (found % 3 == 0) assertEquals(found % 4, reader.disconnect()) else assertTrue(reader.pong(LongArray(3)))
                    found++
                }
            }
            assertEquals(40, found)
            assertEquals(0L, reader.skipped)
        }
    }

    @Test fun findsMessagesAfterGarbageAndForgetsCutOnes() {
        val message = OclWriter().apply { ping(77) }.let { it.bytes.copyOf(it.size) }
        val reader = OclReader()
        val mixed = "OCLOCLP".toByteArray() + ByteArray(30) + message
        mixed.copyInto(reader.bytes, reader.room())
        reader.filled(mixed.size)
        assertTrue(reader.next())
        assertEquals(77L, reader.ping())
        assertEquals(37L, reader.skipped)

        System.arraycopy(message, 0, reader.bytes, reader.room(), 28)
        reader.filled(28)
        assertFalse(reader.next())
        assertTrue(reader.dropRest())
        message.copyInto(reader.bytes, reader.room())
        reader.filled(message.size)
        assertTrue(reader.next())
        assertEquals(77L, reader.ping())
        assertFalse(reader.dropRest())
    }

    @Test fun survivesRandomBytes() {
        val random = Random(2)
        val reader = OclReader()
        val frames = FrameBuilder()
        val piece = VideoPiece()
        val valid = stream()
        repeat(4000) {
            val block = ByteArray(1 + random.nextInt(3000)).also(random::nextBytes)
            // Mostly headers that look right, with any type and content.
            if (it % 4 != 0) {
                byteArrayOf(0x4F, 0x43, 0x4C, 0x50, 1).copyInto(block.takeIf { b -> b.size > 24 } ?: return@repeat)
                block[5] = (random.nextInt(0x40)).toByte()
                block[12] = random.nextInt().toByte(); block[13] = random.nextInt(12).toByte(); block[14] = 0; block[15] = 0
            }
            block.copyInto(reader.bytes, reader.room())
            reader.filled(block.size)
            while (reader.next()) {
                if (reader.type == Ocl.VIDEO_FRAME) { if (reader.videoPiece(piece)) frames.add(piece, reader.bytes) } else reader.content()
            }
            assertTrue(frames.frame.data.size <= Ocl.MAX_FRAME)
        }
        reader.dropRest()
        valid.copyInto(reader.bytes, reader.room())
        reader.filled(valid.size)
        assertTrue(reader.next())
        assertEquals(0, reader.sequence)
    }

    @Test fun keepsTransfersWithinTheirRules() {
        val out = OclWriter()
        for (count in 1..600) {
            out.clear()
            var added = 0
            while (added < count && out.ping(1)) added++
            out.finish(1)
            assertTrue(out.size <= 16383)
            assertNotEquals(0, out.size % 64)
        }
        out.clear()
        assertTrue(out.ping(1) && out.ping(1)) // 64 bytes
        out.finish(1)
        assertEquals(88, out.size)
        out.clear()
        out.finish(1)
        assertEquals(0, out.size)
    }

    @Test fun bringsThePhonesNumbersIntoRange() {
        val out = OclWriter()
        val bad = PhoneInfo(0, 99999, 0, true, false, 1, 1, 999, Float.NaN, EyeView(Float.NaN, 1f, 1f, 1f), EyeView(0f, 0f, 1f, 1f), "é".repeat(60))
        assertTrue(out.deviceInfo(bad, 1))
        val text = 24 + 56
        assertEquals(64, out.bytes[text].toInt())
        assertEquals("é".repeat(32), String(out.bytes, text + 1, 64, Charsets.UTF_8))
        out.clear()
        assertTrue(out.deviceInfo(bad.copy(model = "x" + "é".repeat(60)), 1))
        assertEquals(63, out.bytes[text].toInt()) // no half character
        val hand = HandPose(true).apply { x = 7f; y = Float.NaN; trigger = -1f }
        assertTrue(out.controllerPose(hand, 1))
    }

    @Test fun dropsFramesWithMissingPieces() {
        val from = ByteArray(100) { it.toByte() }
        val frames = FrameBuilder()
        fun piece(number: Int, offset: Int, count: Int, size: Int = 30) = frames.add(VideoPiece().apply {
            stream = 1; this.number = number; frameSize = size; this.offset = offset; this.from = 10; this.count = count
        }, from)
        assertFalse(piece(1, 0, 10))
        assertFalse(piece(1, 20, 10)) // the middle is missing
        assertFalse(piece(1, 10, 20))
        assertEquals(1, frames.broken)
        assertFalse(piece(2, 0, 10))
        assertFalse(piece(3, 0, 10)) // the rest of 2 never came
        assertEquals(2, frames.broken)
        assertFalse(piece(3, 10, 20, size = 31))
        assertEquals(3, frames.broken)
        assertFalse(piece(4, 0, 10))
        assertTrue(piece(4, 10, 20))
        assertEquals(30, frames.frame.size)
        assertEquals(3, frames.broken)
    }
}
