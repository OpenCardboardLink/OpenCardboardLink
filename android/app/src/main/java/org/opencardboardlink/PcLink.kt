package org.opencardboardlink

import kotlin.math.max
import kotlin.math.min

/** What the phone shows. The PC sends pictures only in [PC], and starts a new stream each time. The order is the protocol's. */
enum class PcMode { OWN, PC, PAUSED }

/** Why a session ended. */
enum class PcEnd {
    /** The cable was pulled, or the connection was closed. */
    CLOSED,
    /** Nothing came from the PC for too long. */
    SILENT,
    /** The PC said goodbye. */
    PC_LEFT,
    /** The PC goes on with another phone or connection. */
    REPLACED,
    /** Over Wi-Fi: the PC does not know this phone any more. Can come without a session. */
    UNPAIRED,
    /** The PC started again. The next session has begun. */
    RESTARTED,
    /** One side sent something that the other does not understand. */
    ERROR,
}

/** What happens on a connection, for the app. Called on the connection's reading thread, so it must not block. */
interface PcEvents {
    fun connected(pc: String)
    /** The PC speaks another version of the protocol. It keeps asking, so this can come again. */
    fun otherVersion(pc: String)
    /** 0 SteamVR is not running, 1 waiting for its picture, 2 streaming, 3 problem; and a text for the user. */
    fun status(state: Int, text: String)
    fun haptic(haptic: PcHaptic)
    /** The answer to [PcLink.askWifi]. */
    fun offer(offer: WifiOffer) {}
    fun ended(why: PcEnd)
    /** Comes once, as the last call: the stream is closed. */
    fun closed()
}

/** In milliseconds. */
class PcTiming(val silence: Int = 3000, val ping: Int = 1000, val hands: Int = 100, val flush: Int = 300)

/**
 * The phone's side of OCL Protocol over one [stream]. It waits for the PC's HELLO, and waits again after a session ended,
 * until the stream ends or [close] is called. Over Wi-Fi it says who it is first, and ends with the session.
 *
 * Threads: "pc-read" reads the stream, notices silence and makes all calls to [picture] and [events]. "pc-write" alone
 * writes. All other functions may be called from any thread and never wait for the connection: they only note what is to be
 * sent, under a lock that is never held while reading, writing or calling out. Of everything that is sent often only the
 * newest is kept, so nothing grows while the PC takes nothing. Everything noted goes out with the next transfer, so poses
 * wait for one write at most.
 *
 * Times are SystemClock.elapsedRealtimeNanos, which [clock] gives.
 */
class PcLink(
    private val stream: PcStream, info: PhoneInfo, mode: PcMode, private val picture: PcPicture, private val events: PcEvents,
    private val timing: PcTiming = PcTiming(), private val clock: () -> Long,
) : PcReports {
    private val lock = Object()

    // What to send, guarded by the lock.
    private var info = info
    private var mode = mode
    private var over = false
    private var leaving = -1 // the reason, once close() was called
    private var leavingAt = 0L
    private var connected = false
    private var goodbye = -1 // the reason of a DISCONNECT to send before anything else
    private var ack = -1 // the status of a HELLO_ACK to send
    private var ackSession = 0
    private var infoDue = false
    private var login = stream.login // until it is sent
    private var wifiDue = false
    private var modeDue = false
    private val pongs = LongRing(2, 8)
    private var pingAt = 0L
    private var headDue = false
    private var headTime = 0L
    private var headTracked = false
    private val headRotation = FloatArray(4)
    private val headSpin = FloatArray(3)
    private val hands = arrayOf(HandPose(true), HandPose(false))
    private val handDue = BooleanArray(2)
    private val handAt = LongArray(2)
    private val stats = LongRing(5, 64) // numbers, received, decoded, shown, dropped
    private var requestDue = false
    private var requestStream = 0
    private var requestGood = 0
    private val config = FloatArray(Ocl.RECENTER + 1)
    private val configDue = BooleanArray(Ocl.RECENTER + 1)
    private var lost = 0 // frames that never got as far as [picture]
    private val out = OclWriter() // filled with the lock, written without; only by the writing thread

    // Of the reading thread.
    private val input = OclReader()
    private val piece = VideoPiece()
    private val frames = FrameBuilder()
    private var session = 0
    private var served = false // there was a session
    private var greeted = false
    private var heardAt = 0L
    private var skippedBefore = 0L
    private var streamNumber = 0
    private var streaming = false // a VIDEO_CONFIG came
    private var lastFrame = 0
    private var needsKeyframe = false
    private var askedAt = 0L // when the PC was last asked for one
    private val times = LongArray(3)
    private val trips = LongArray(16)
    private var tripCount = 0

    /** The shortest of the last round trips to the PC in nanoseconds, or 0 if none was measured. */
    @Volatile var roundTrip = 0L
        private set

    fun start() {
        Thread({ read() }, "pc-read").start()
        Thread({ write() }, "pc-write").start()
    }

    /** Says goodbye and closes the stream, a moment later. Calls that are on their way can still come until [PcEvents.closed]. */
    fun close(reason: Int = Ocl.USER_REQUEST) = change {
        if (leaving < 0) { leaving = reason; leavingAt = clock() }
    }

    /** Something about the phone changed, such as its viewer. */
    fun phone(info: PhoneInfo) = change { if (this.info != info) { this.info = info; infoDue = true } }

    fun mode(mode: PcMode) = change { if (this.mode != mode) { this.mode = mode; modeDue = true } }

    /** Asks the PC on the cable for what is needed without it. A PC client from before Wi-Fi does not answer. */
    fun askWifi() = change { wifiDue = true }

    /** The highest bitrate, in kbit/s. */
    fun bitrate(kbps: Int) = configure(Ocl.BITRATE, kbps.toFloat())
    fun eyeDistance(meters: Float) = configure(Ocl.EYE_DISTANCE, meters)
    /** Makes the controllers that are connected to the PC point ahead. */
    fun recenter() = configure(Ocl.RECENTER, 0f)

    private fun configure(key: Int, value: Float) = change { config[key] = value; configDue[key] = true }

    /** The head as measured at [time], not predicted. Copies its arguments. */
    fun head(time: Long, rotation: FloatArray, spin: FloatArray, tracked: Boolean) = change {
        headTime = time
        rotation.copyInto(headRotation)
        spin.copyInto(headSpin)
        headTracked = tracked
        headDue = true
    }

    /** At every change. It is repeated from here until the hand is not connected any more. Copies its argument. */
    fun hand(pose: HandPose) = change {
        val i = if (pose.left) 0 else 1
        if (pose.connected || hands[i].connected) handDue[i] = true
        hands[i].set(pose)
    }

    override fun stats(stream: Int, number: Int, receivedAt: Long, decodedAt: Long, shownAt: Long, dropped: Int) = change {
        stats.add(pack(stream, number), receivedAt, decodedAt, shownAt, dropped.toLong())
    }

    override fun needKeyframe(stream: Int, lastGood: Int) = change { requestDue = true; requestStream = stream; requestGood = lastGood }

    private inline fun change(what: () -> Unit) = synchronized(lock) {
        what()
        lock.notifyAll()
    }

    // The writing thread

    private fun write() {
        var last = false
        while (!last) {
            synchronized(lock) {
                while (!over) {
                    val now = clock()
                    last = fill(now)
                    if (last || out.size > 0) { out.finish(now); break }
                    lock.wait(waitMillis(now))
                }
                if (over) return
            }
            if (out.size > 0 && !stream.write(out.bytes, out.size)) break
            out.clear()
        }
        stream.close() // which the reading thread notices
    }

    /** Puts all that is due into [out]. True if that was the end. */
    private fun fill(now: Long): Boolean {
        if (goodbye >= 0) { out.disconnect(goodbye, now); goodbye = -1 }
        login?.let { out.wifiLogin(it, now); login = null }
        if (ack >= 0) { out.helloAck(ack, ackSession, now); ack = -1 }
        if (!connected) return leaving >= 0
        if (infoDue) { out.deviceInfo(info, now); infoDue = false }
        if (modeDue) { out.modeChange(mode.ordinal, now); modeDue = false }
        if (wifiDue) { out.wifiRequest(now); wifiDue = false }
        while (pongs.count > 0) { out.pong(pongs.get(0), pongs.get(1), now); pongs.remove() }
        if (headDue) { out.headPose(headTime, headRotation, headSpin, headTracked, now); headDue = false }
        for (i in 0..1) {
            val hand = hands[i]
            if (!handDue[i]) {
                if (!hand.connected || now - handAt[i] < timing.hands * MILLI) continue
                hand.time = now // nothing changed, so it is still like this and does not turn
                hand.spin.fill(0f)
            }
            out.controllerPose(hand, now)
            handDue[i] = false
            handAt[i] = now
        }
        if (requestDue) { out.videoRequest(requestStream, requestGood, now); requestDue = false }
        while (stats.count > 0) {
            val frame = stats.get(0)
            out.videoStats((frame shr 32).toInt(), frame.toInt(), stats.get(1), stats.get(2), stats.get(3), stats.get(4).toInt() + lost, now)
            stats.remove()
        }
        for (key in configDue.indices) if (configDue[key]) { out.configUpdate(key, config[key], now); configDue[key] = false }
        if (now >= pingAt) { out.ping(now); pingAt = now + timing.ping * MILLI }
        if (leaving >= 0) out.disconnect(leaving, now)
        return leaving >= 0
    }

    private fun waitMillis(now: Long): Long {
        if (!connected) return 0 // until something changes
        var next = pingAt
        for (i in 0..1) if (hands[i].connected) next = min(next, handAt[i] + timing.hands * MILLI)
        return max(1, (next - now) / MILLI + 1)
    }

    // The reading thread

    private fun read() {
        val poll = min(200, max(1, timing.silence / 4))
        val since = clock()
        while (true) {
            val count = stream.read(input.bytes, input.room(), poll)
            if (count < 0) break
            val now = clock()
            if (count > 0) {
                heardAt = now
                input.filled(count)
                val leaving = synchronized(lock) { leaving >= 0 }
                while (input.next()) if (!leaving) {
                    if (greeted && input.skipped != skippedBefore) fail()
                    handle(now)
                }
                // What a lost connection cut off never gets its rest. The next message would be taken for it.
                if (stream.whole) input.dropRest()
                if (greeted && input.skipped != skippedBefore) fail()
            } else if (greeted && now - heardAt > timing.silence * MILLI) end(PcEnd.SILENT)
            if (stream.login != null && !greeted && (served || now - since > 2 * timing.silence * MILLI)) close()
            // The writing thread closes the stream, unless the PC takes nothing.
            if (synchronized(lock) { leaving >= 0 && now - leavingAt > timing.flush * MILLI }) break
        }
        stream.close()
        change { over = true }
        end(PcEnd.CLOSED)
        events.closed()
    }

    private fun handle(now: Long) {
        if (input.type == Ocl.HELLO) return hello(now)
        if (!greeted && stream.login != null && input.type == Ocl.DISCONNECT) {
            served = true // no session will come
            if (input.disconnect() == Ocl.UNPAIRED) events.ended(PcEnd.UNPAIRED)
            return
        }
        if (!greeted) return // left over from an earlier session
        if (input.version != Ocl.VERSION) return fail()
        when (input.type) {
            Ocl.PING -> {
                val pinged = input.ping() ?: return fail()
                change { pongs.add(pinged, now) }
            }
            Ocl.PONG -> if (input.pong(times)) measure(now) else fail()
            Ocl.HMD_CONFIG -> picture.hmd(input.hmdConfig() ?: return fail())
            Ocl.APP_STATUS -> input.appStatus()?.let { events.status(it.first, it.second) } ?: fail()
            Ocl.WIFI_OFFER -> events.offer(input.wifiOffer() ?: return fail())
            Ocl.DISCONNECT -> end(when (input.disconnect()) {
                Ocl.REPLACED -> PcEnd.REPLACED; Ocl.UNPAIRED -> PcEnd.UNPAIRED; else -> PcEnd.PC_LEFT
            })
            Ocl.CONTROLLER_HAPTIC -> events.haptic(input.haptic() ?: return fail())
            Ocl.VIDEO_CONFIG -> {
                val config = input.videoConfig() ?: return fail()
                frames.forget()
                streamNumber = config.stream
                streaming = true
                needsKeyframe = true // which the PC sends without being asked
                askedAt = 0
                picture.config(config)
            }
            Ocl.VIDEO_FRAME -> if (input.videoPiece(piece)) video(now) else fail()
        }
    }

    private fun hello(now: Long) {
        val hello = input.hello() ?: return if (greeted) fail() else Unit
        if (greeted && hello.session == session) return // sent again before our answer arrived
        end(PcEnd.RESTARTED)
        val fits = Ocl.VERSION in hello.lowest..hello.highest
        change {
            ack = if (fits) 0 else 1
            ackSession = hello.session
            if (fits) {
                connected = true
                infoDue = true
                modeDue = true
                pingAt = now
                lost = 0
                for (i in 0..1) handDue[i] = hands[i].connected
            }
        }
        if (!fits) return events.otherVersion(hello.name)
        session = hello.session
        greeted = true
        served = true
        skippedBefore = input.skipped
        streaming = false
        tripCount = 0
        roundTrip = 0
        events.connected(hello.name)
    }

    private fun video(now: Long) {
        if (!streaming || piece.stream != streamNumber) return
        val broken = frames.broken
        val complete = frames.add(piece, input.bytes)
        if (frames.broken != broken && !needsKeyframe) skipToKeyframe()
        if (!complete) return
        val frame = frames.frame
        if (!needsKeyframe && frame.number != lastFrame + 1) skipToKeyframe()
        if (needsKeyframe && !frame.keyframe) {
            if (now - askedAt > ASK_AGAIN) skipToKeyframe()
            // It builds on one that is missing. The PC still waits to hear about it.
            change { lost++; stats.add(pack(frame.stream, frame.number), now, 0, 0, dropped) }
            return
        }
        needsKeyframe = false
        lastFrame = frame.number
        frame.receivedAt = now
        picture.frame(frame)
    }

    private fun skipToKeyframe() {
        needsKeyframe = true
        askedAt = clock()
        needKeyframe(streamNumber, lastFrame)
    }

    /** What the picture last said that it dropped. */
    private val dropped get() = stats.last(4)

    private fun measure(now: Long) {
        val trip = now - times[0] - (times[2] - times[1])
        if (trip < 0 || trip > 10_000 * MILLI) return // the PC's numbers may be anything
        trips[tripCount++ % trips.size] = trip
        var best = trip
        for (i in 0 until min(tripCount, trips.size)) best = min(best, trips[i])
        roundTrip = max(1, best)
    }

    private fun fail() {
        if (!greeted) return
        end(PcEnd.ERROR)
        change { goodbye = Ocl.PROTOCOL_ERROR }
    }

    private fun end(why: PcEnd) {
        if (!greeted) return
        greeted = false
        synchronized(lock) {
            connected = false
            goodbye = -1
            ack = -1
            headDue = false
            handDue.fill(false)
            configDue.fill(false)
            requestDue = false
            wifiDue = false
            pongs.clear()
            stats.clear()
        }
        frames.forget()
        picture.ended()
        events.ended(why)
    }

    /** Rows of [width] numbers, oldest first. When it is full the oldest goes. */
    private class LongRing(private val width: Int, private val rows: Int) {
        private val data = LongArray(width * rows)
        private var head = 0
        private var newest = -1
        var count = 0
            private set

        fun get(column: Int) = data[head * width + column]
        fun last(column: Int) = if (newest < 0) 0 else data[newest * width + column]
        fun remove() { head = (head + 1) % rows; count-- }
        fun clear() { count = 0; newest = -1 }

        fun add(a: Long, b: Long, c: Long = 0, d: Long = 0, e: Long = 0) {
            if (count == rows) remove()
            newest = (head + count++) % rows
            val at = newest * width
            data[at] = a
            data[at + 1] = b
            if (width > 2) { data[at + 2] = c; data[at + 3] = d; data[at + 4] = e }
        }
    }

    private companion object {
        const val MILLI = 1_000_000L
        const val ASK_AGAIN = 500 * MILLI
        fun pack(stream: Int, number: Int) = stream.toLong() shl 32 or (number.toLong() and 0xffffffffL)
    }
}
