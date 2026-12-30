package org.opencardboardlink

import kotlin.math.abs
import kotlin.math.sqrt

/*
 * OCL Protocol, version 1: the messages between the phone and the PC. docs/PROTOCOL.md is the specification, and
 * linux/protocol/vectors.txt has examples that the tests read. No Android dependencies, and nothing here is thread safe.
 */
object Ocl {
    const val VERSION = 1
    const val HEADER = 24
    const val MAX_PAYLOAD = 16320
    /** One less than the buffer of Android's accessory driver. */
    const val MAX_TRANSFER = 16383
    /** What a read must have room for, as Android throws away what does not fit. */
    const val READ_SIZE = 16384
    const val MAX_FRAME = 8 shl 20
    internal const val MAGIC = 0x504C434F // "OCLP", lowest byte first
    internal const val PACKET = 64
    internal const val MAX_TEXT = 64

    const val HELLO = 0x01
    const val HELLO_ACK = 0x02
    const val DEVICE_INFO = 0x03
    const val HMD_CONFIG = 0x04
    const val CONFIG_UPDATE = 0x05
    const val MODE_CHANGE = 0x06
    const val APP_STATUS = 0x07
    const val DISCONNECT = 0x08
    const val WIFI_REQUEST = 0x09
    const val WIFI_OFFER = 0x0A
    const val WIFI_LOGIN = 0x0B
    const val HEAD_POSE = 0x10
    const val CONTROLLER_POSE = 0x11
    const val CONTROLLER_HAPTIC = 0x12
    const val VIDEO_CONFIG = 0x20
    const val VIDEO_FRAME = 0x21
    const val VIDEO_REQUEST = 0x22
    const val VIDEO_STATS = 0x23
    const val PING = 0x30
    const val PONG = 0x31
    const val PADDING = 0x3F

    // Keys of CONFIG_UPDATE
    const val BITRATE = 1
    const val EYE_DISTANCE = 2
    const val RECENTER = 3

    // Reasons of DISCONNECT
    const val CLOSING = 0
    const val PROTOCOL_ERROR = 1
    const val REPLACED = 2
    const val USER_REQUEST = 3
    /** The PC does not know the key of WIFI_LOGIN. */
    const val UNPAIRED = 4
}

/** One of a controller's two hands, as CONTROLLER_POSE has it. */
class HandPose(val left: Boolean) {
    var time = 0L
    var connected = false
    /** Whether [rotation] means anything. */
    var turned = false
    var battery = 255 // percent, 255 is unknown
    var buttons = 0
    /** Right and up are positive. */
    var x = 0f
    var y = 0f
    var trigger = 0f
    var grip = 0f
    val rotation = floatArrayOf(0f, 0f, 0f, 1f)
    val spin = FloatArray(3) // rad/s around the world's axes

    fun set(from: HandPose) {
        time = from.time; connected = from.connected; turned = from.turned; battery = from.battery; buttons = from.buttons
        x = from.x; y = from.y; trigger = from.trigger; grip = from.grip
        from.rotation.copyInto(rotation)
        from.spin.copyInto(spin)
    }

    companion object {
        const val A = 1
        const val B = 2
        const val SYSTEM = 4
        const val MENU = 8
        const val STICK = 16
        const val TRIGGER = 32
        const val GRIP = 64
    }
}

/**
 * Collects messages into one transfer: [bytes] up to [size]. Each function returns false, and adds nothing, if the message
 * does not fit any more or has numbers that the PC would refuse. Times are in nanoseconds.
 */
class OclWriter {
    val bytes = ByteArray(Ocl.MAX_TRANSFER)
    var size = 0
        private set
    private var sequence = 0

    fun clear() { size = 0 }

    /** Call this before sending: a transfer must not end with a full USB packet. */
    fun finish(now: Long) {
        if (size > 0 && size % Ocl.PACKET == 0) header(Ocl.PADDING, 0, now)
    }

    fun helloAck(status: Int, session: Int, now: Long): Boolean {
        if (!begin(Ocl.HELLO_ACK, 8, now)) return false
        u16(Ocl.VERSION); u16(status); u32(session)
        return true
    }

    /** Numbers out of range are brought into it, as the PC would end the session over them each time. */
    fun deviceInfo(info: PhoneInfo, now: Long): Boolean {
        val model = shortText(info.model)
        val more = info.more
        if (!begin(Ocl.DEVICE_INFO, 57 + model.size + (if (more != null) 6 else 0), now)) return false
        u16(info.width.coerceIn(320, 65535)); u16(info.height.coerceIn(320, 65535))
        u32(info.milliHertz.coerceIn(20_000, 240_000))
        u32((if (info.h264) 1 else 0) or (if (info.h265) 2 else 0))
        u16(info.videoWidth.coerceIn(320, 65535)); u16(info.videoHeight.coerceIn(320, 65535)); u16(info.videoFps.coerceIn(20, 240))
        u16(0)
        f32(if (info.eyeDistance in 0.03f..0.1f) info.eyeDistance else 0.063f)
        view(info.left); view(info.right)
        u8(model.size)
        for (b in model) u8(b.toInt())
        if (more != null) { // for H.265 alone
            u16(more.width.coerceIn(320, 65535)); u16(more.height.coerceIn(320, 65535)); u16(more.fps.coerceIn(20, 240))
        }
        return true
    }

    /** Asks for what is needed to connect over Wi-Fi. Only over the cable. */
    fun wifiRequest(now: Long) = begin(Ocl.WIFI_REQUEST, 0, now)

    /** The first message over Wi-Fi. */
    fun wifiLogin(key: ByteArray, now: Long): Boolean {
        if (key.size != 32 || !begin(Ocl.WIFI_LOGIN, 32, now)) return false
        for (b in key) u8(b.toInt())
        return true
    }

    fun configUpdate(key: Int, value: Float, now: Long): Boolean {
        if (!value.isFinite() || !begin(Ocl.CONFIG_UPDATE, 8, now)) return false
        u32(key and 0xff); f32(value)
        return true
    }

    fun modeChange(mode: Int, now: Long): Boolean {
        if (!begin(Ocl.MODE_CHANGE, 1, now)) return false
        u8(mode)
        return true
    }

    fun disconnect(reason: Int, now: Long): Boolean {
        if (!begin(Ocl.DISCONNECT, 1, now)) return false
        u8(reason)
        return true
    }

    /** Without a position, as no sensor in a phone measures one. */
    fun headPose(time: Long, rotation: FloatArray, spin: FloatArray, tracked: Boolean, now: Long): Boolean {
        if (!isRotation(rotation) || !isSpin(spin) || !begin(Ocl.HEAD_POSE, 52, now)) return false
        u64(time)
        for (v in rotation) f32(v)
        for (v in spin) f32(v)
        for (i in 0..2) f32(0f)
        u32(if (tracked) 1 else 0) // and "no position"
        return true
    }

    fun controllerPose(hand: HandPose, now: Long): Boolean {
        if (!isRotation(hand.rotation) || !isSpin(hand.spin) || !begin(Ocl.CONTROLLER_POSE, 60, now)) return false
        u64(hand.time)
        u8(if (hand.left) 0 else 1); u8(if (hand.connected) 1 else 0); u8(if (hand.turned) 1 else 0)
        u8(if (hand.battery in 0..100) hand.battery else 255)
        u32(hand.buttons)
        f32(within(hand.x, -1f)); f32(within(hand.y, -1f)); f32(within(hand.trigger, 0f)); f32(within(hand.grip, 0f))
        for (v in hand.rotation) f32(v)
        for (v in hand.spin) f32(v)
        return true
    }

    fun videoRequest(stream: Int, lastGood: Int, now: Long): Boolean {
        if (!begin(Ocl.VIDEO_REQUEST, 8, now)) return false
        u32(stream); u32(lastGood)
        return true
    }

    fun videoStats(stream: Int, number: Int, received: Long, decoded: Long, shown: Long, dropped: Int, now: Long): Boolean {
        if (!begin(Ocl.VIDEO_STATS, 36, now)) return false
        u32(stream); u32(number); u64(received); u64(decoded); u64(shown); u32(dropped)
        return true
    }

    fun ping(now: Long): Boolean {
        if (!begin(Ocl.PING, 8, now)) return false
        u64(now)
        return true
    }

    fun pong(pinged: Long, received: Long, now: Long): Boolean {
        if (!begin(Ocl.PONG, 24, now)) return false
        u64(pinged); u64(received); u64(now)
        return true
    }

    /** Leaves room for the padding. */
    private fun begin(type: Int, payload: Int, now: Long): Boolean {
        if (size + payload + 2 * Ocl.HEADER > bytes.size) return false
        header(type, payload, now)
        return true
    }

    private fun header(type: Int, payload: Int, now: Long) {
        u32(Ocl.MAGIC); u8(Ocl.VERSION); u8(type); u16(0); u32(sequence++); u32(payload); u64(now)
    }

    private fun u8(value: Int) { bytes[size++] = value.toByte() }
    private fun u16(value: Int) { u8(value); u8(value shr 8) }
    private fun u32(value: Int) { u16(value); u16(value shr 16) }
    private fun u64(value: Long) { u32(value.toInt()); u32((value shr 32).toInt()) }
    private fun f32(value: Float) = u32(value.toRawBits())

    private fun view(view: EyeView) {
        val good = view.left in -5f..5f && view.right in -5f..5f && view.top in -5f..5f && view.bottom in -5f..5f &&
            view.left + view.right > 0.11f && view.top + view.bottom > 0.11f
        f32(if (good) view.left else 1f); f32(if (good) view.right else 1f)
        f32(if (good) view.top else 1f); f32(if (good) view.bottom else 1f)
    }

    private fun within(value: Float, low: Float) = if (value.isNaN()) 0f else value.coerceIn(low, 1f)

    private fun isRotation(q: FloatArray): Boolean {
        val size = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        return size > 0.91f && size < 1.09f // false for NaN
    }

    private fun isSpin(v: FloatArray) = abs(v[0]) <= 100f && abs(v[1]) <= 100f && abs(v[2]) <= 100f

    /** At most 64 bytes, without cutting a character in half. */
    private fun shortText(text: String): ByteArray {
        val all = text.toByteArray(Charsets.UTF_8)
        if (all.size <= Ocl.MAX_TEXT) return all
        var end = Ocl.MAX_TEXT
        while (end > 0 && all[end].toInt() and 0xC0 == 0x80) end--
        return all.copyOf(end)
    }
}

/** What HELLO says. */
class PcHello(val lowest: Int, val highest: Int, val session: Int, val name: String)

/** One piece of an encoded frame. Its bytes are in [OclReader.bytes] from [from] on. */
class VideoPiece {
    var stream = 0
    var number = 0
    var frameSize = 0
    var offset = 0
    var keyframe = false
    /** Only set if [offset] is 0. */
    val rotation = floatArrayOf(0f, 0f, 0f, 1f)
    var from = 0
    var count = 0
}

/**
 * Takes messages out of the bytes from the PC, wherever those were cut. Fill it with
 *
 *     val count = read(reader.bytes, reader.room(), Ocl.READ_SIZE)
 *     reader.filled(count)
 *     while (reader.next()) ...
 *
 * After [next], the function for its [type] gives the content, or null if the PC must not send that.
 */
class OclReader {
    val bytes = ByteArray(2 * Ocl.READ_SIZE)
    private var start = 0 // of what [next] has not looked at
    private var end = 0

    // The message
    var type = 0
        private set
    var version = 0
        private set
    var sequence = 0
        private set
    private var at = 0
    private var limit = 0
    private var ok = true

    /** How many bytes were no messages. */
    var skipped = 0L
        private set

    /** Where the next bytes go. There is room for [Ocl.READ_SIZE], as less than that is ever left over. */
    fun room(): Int {
        if (start > 0) {
            System.arraycopy(bytes, start, bytes, 0, end - start)
            end -= start
            start = 0
        }
        return end
    }

    fun filled(count: Int) { end += count }

    /** Goes to the next whole message. False if more bytes are needed. */
    fun next(): Boolean {
        while (end - start >= Ocl.HEADER) {
            at = start
            limit = end
            ok = true
            val magic = u32()
            version = u8()
            type = u8()
            u16()
            sequence = u32()
            val payload = u32()
            // Compared without sign, so that a length above 2 GiB is not taken for a small one.
            if (magic != Ocl.MAGIC || version == 0 || payload < 0 || payload > Ocl.MAX_PAYLOAD) {
                start++
                skipped++
                continue
            }
            if (end - start < Ocl.HEADER + payload) return false
            at = start + Ocl.HEADER
            limit = at + payload
            start = limit
            return true
        }
        return false
    }

    /** Forgets the beginning of a message whose rest will not come. True if there was one. */
    fun dropRest(): Boolean {
        val had = end > start
        start = 0
        end = 0
        return had
    }

    fun hello(): PcHello? {
        val lowest = u16()
        val highest = u16()
        val session = u32()
        val name = text()
        return if (ok && lowest in 1..highest) PcHello(lowest, highest, session, name) else null
    }

    fun hmdConfig(): HmdConfig? {
        val width = u16()
        val height = u16()
        val rate = u32()
        val distance = f32(0.03f, 0.1f)
        val left = view()
        val right = view()
        return if (ok && width >= 16 && height >= 16 && rate in 20_000..240_000) HmdConfig(width, height, rate, distance, left, right)
            else null
    }

    /** The state (0 to 3) and a text for the user. */
    fun appStatus(): Pair<Int, String>? {
        val state = u8()
        val text = text()
        return if (ok && state <= 3) state to text else null
    }

    /** The reason. One from a later version is [Ocl.CLOSING]. */
    fun disconnect(): Int? {
        val reason = u8()
        return if (!ok) null else if (reason <= Ocl.UNPAIRED) reason else Ocl.CLOSING
    }

    fun wifiOffer(): WifiOffer? {
        val status = u8()
        val count = u8()
        val port = u16()
        val certificate = block(32)
        val key = block(32)
        val addresses = List(if (ok) count else 0) { block(4) }
        val text = text()
        if (!ok || count > 8 || status == 0 && port == 0) return null
        return WifiOffer(if (status == 0) WifiPairing(certificate, key, port, addresses, text) else null, text)
    }

    fun haptic(): PcHaptic? {
        val hand = u8()
        u8()
        val millis = u16()
        val hertz = f32(0f, 2000f)
        val strength = f32(0f, 1f)
        return if (ok && hand <= 1) PcHaptic(hand == 0, millis, hertz, strength) else null
    }

    fun videoConfig(): VideoConfig? {
        val stream = u32()
        val codec = u8()
        u8()
        val width = u16()
        val height = u16()
        val fps = u16()
        u32() // the bitrate changes nothing for a decoder
        val size = u16()
        if (!ok || codec !in 1..2 || width !in 16..2560 || height !in 16..1440 || fps !in 1..240 || size > 1024 || size > limit - at) return null
        return VideoConfig(stream, codec == 2, width, height, fps, bytes.copyOfRange(at, at + size))
    }

    /** False if the message is wrong. */
    fun videoPiece(out: VideoPiece): Boolean {
        out.stream = u32()
        out.number = u32()
        out.frameSize = u32()
        out.offset = u32()
        out.keyframe = u32() and 1 != 0
        if (out.offset == 0) {
            u64() // when the PC finished it, on the PC's clock
            rotation(out.rotation)
        }
        out.from = at
        out.count = limit - at
        // The offset may be negative here, and the subtraction cannot overflow after the checks before it.
        return ok && out.count > 0 && out.frameSize in 1..Ocl.MAX_FRAME && out.offset in 0 until out.frameSize &&
            out.count <= out.frameSize - out.offset
    }

    /** The time in a PING, or null. */
    fun ping(): Long? = u64().takeIf { ok }

    /** Writes the three times of a PONG into [out]. */
    fun pong(out: LongArray): Boolean {
        for (i in 0..2) out[i] = u64()
        return ok
    }

    private fun need(count: Int): Boolean {
        if (count > limit - at) ok = false
        return ok
    }

    private fun block(size: Int): ByteArray {
        if (!need(size)) return ByteArray(size)
        at += size
        return bytes.copyOfRange(at - size, at)
    }

    private fun u8(): Int = if (need(1)) bytes[at++].toInt() and 0xff else 0
    private fun u16(): Int = if (need(2)) u8() or (u8() shl 8) else 0
    private fun u32(): Int = if (need(4)) u16() or (u16() shl 16) else 0
    private fun u64(): Long = if (need(8)) (u32().toLong() and 0xffffffffL) or (u32().toLong() shl 32) else 0

    private fun f32(low: Float, high: Float): Float {
        val value = Float.fromBits(u32())
        if (!(value >= low && value <= high)) ok = false // also for NaN
        return value
    }

    private fun rotation(out: FloatArray) {
        var sum = 0f
        for (i in 0..3) { out[i] = f32(-1.1f, 1.1f); sum += out[i] * out[i] }
        val size = sqrt(sum)
        if (!(size > 0.9f && size < 1.1f)) { ok = false; return }
        for (i in 0..3) out[i] /= size
    }

    private fun view(): EyeView {
        val view = EyeView(f32(-5f, 5f), f32(-5f, 5f), f32(-5f, 5f), f32(-5f, 5f))
        if (!(view.left + view.right > 0.1f && view.top + view.bottom > 0.1f)) ok = false
        return view
    }

    /** To show to the user, so without control characters. */
    private fun text(): String {
        val size = u8()
        if (size > Ocl.MAX_TEXT || !need(size)) { ok = false; return "" }
        val text = String(bytes, at, size, Charsets.UTF_8)
        at += size
        return if (text.any { it.isISOControl() }) text.map { if (it.isISOControl()) ' ' else it }.joinToString("") else text
    }
}

/** The PC wants a controller to vibrate. 0 [millis] is one short pulse, and 0 [hertz] leaves it to the controller. */
class PcHaptic(val left: Boolean, val millis: Int, val hertz: Float, val strength: Float)

/** Puts the pieces of a frame together in one buffer that is used again. */
class FrameBuilder {
    val frame = EncodedFrame()
    private var active = false
    /** Frames that never became complete. */
    var broken = 0
        private set

    /** True when [frame] is complete. It is good until the next call. */
    fun add(piece: VideoPiece, from: ByteArray): Boolean {
        if (piece.offset == 0) {
            forget()
            if (frame.data.size < piece.frameSize) frame.data = ByteArray((piece.frameSize + ROUND - 1) / ROUND * ROUND)
            frame.stream = piece.stream
            frame.number = piece.number
            frame.keyframe = piece.keyframe
            frame.size = 0
            total = piece.frameSize
            piece.rotation.copyInto(frame.rotation)
            active = true
        } else if (!active || piece.stream != frame.stream || piece.number != frame.number || piece.frameSize != total ||
            piece.offset != frame.size) {
            forget()
            return false
        }
        System.arraycopy(from, piece.from, frame.data, piece.offset, piece.count)
        frame.size += piece.count
        if (frame.size < total) return false
        active = false
        return true
    }

    /** Gives up the frame that is being put together. */
    fun forget() {
        if (active) broken++
        active = false
    }

    private var total = 0

    private companion object { const val ROUND = 1 shl 16 }
}
