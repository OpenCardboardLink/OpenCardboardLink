package org.opencardboardlink

import kotlin.math.*

/** The logic and math of the picture from the PC, without Android dependencies, so it is unit tested. */

/** The frame that is on the screen. */
class ShownFrame {
    /** The head's rotation that it was drawn for, of length 1. */
    val rotation = floatArrayOf(0f, 0f, 0f, 1f)
    /** Of the whole frame in pixels, both eyes included. */
    var width = 0
    var height = 0
    var views: HmdConfig? = null
}

/**
 * Follows every frame from its arrival until it is shown or given up, reports that once, and decides when a keyframe is
 * needed. Frames are told apart by their presentation time in microseconds, which goes through the decoder with them.
 * Times in nanoseconds are SystemClock.elapsedRealtimeNanos. Any thread.
 */
class PcFrames(private val reports: PcReports) {
    private enum class Place { DONE, DECODING, QUEUED }

    private class Slot {
        var time = NONE
        var place = Place.DONE
        var hidden = false // from before a break, so it must not be seen any more
        var epoch = 0
        var stream = 0
        var number = 0
        var width = 0
        var height = 0
        var receivedAt = 0L
        var decodedAt = 0L
        var views: HmdConfig? = null
        val rotation = FloatArray(4)
    }

    private val ring = Array(SIZE) { Slot() }
    private var next = 0
    private var lastTime = NONE
    private var epoch = 0
    private var stream = 0 // 0 is none
    private var width = 0
    private var height = 0
    private var views: HmdConfig? = null
    private var usable = false
    private var waiting = true // for a keyframe
    private var lastNumber = 0
    private var lastGood = 0
    private var askedAt = 0L // or 0
    private var dropped = 0 // only grows

    /** Whether the last picture may stay on the screen. */
    @Volatile var visible = false
        private set

    /** The views that the frames from now on are drawn with. */
    @Synchronized fun hmd(config: HmdConfig) { views = config }

    /** Whether there is a surface to decode to. Without one frames are given up, and no keyframe is asked for. */
    @Synchronized fun usable(now: Boolean) {
        usable = now
        if (now) return
        waiting = true
        hide()
        giveUp { true }
    }

    /** A new stream, whose first frame is a keyframe. Returns a number for it that no other stream had. */
    @Synchronized fun begin(config: VideoConfig): Int {
        stream = config.stream
        width = config.width
        height = config.height
        waiting = true
        askedAt = 0
        return ++epoch
    }

    /** The session is over. Nothing more is reported about its frames. */
    @Synchronized fun forget() {
        for (slot in ring) slot.place = Place.DONE
        hide()
        stream = 0
        epoch++
        waiting = true
    }

    /** The decoder does not come back for now. The next picture shows itself again. */
    @Synchronized fun gone() = hide()

    private fun hide() {
        for (slot in ring) slot.hidden = true
        visible = false
    }

    /** Returns the frame's presentation time if it is to be decoded, or [NONE] if it was given up. */
    @Synchronized fun accept(frame: EncodedFrame, now: Long): Long {
        val slot = ring[next]
        val gap = frame.number != lastNumber + 1
        val current = stream != 0 && frame.stream == stream
        if (current) lastNumber = frame.number
        val bad = frame.size !in 1..min(MOST_BYTES, frame.data.size)
        // A frame that builds on a missing one would only show rubbish.
        if (current && usable && (bad || slot.place != Place.DONE || !frame.keyframe && gap)) waiting = true
        if (!current || !usable || bad || slot.place != Place.DONE || waiting && !frame.keyframe) {
            dropped++
            reports.stats(frame.stream, frame.number, frame.receivedAt, 0, 0, dropped)
            if (current && usable) ask(now)
            return NONE
        }
        waiting = false
        next = (next + 1) % SIZE
        // The real time, as some decoders choose their speed from it.
        lastTime = max(lastTime + 1, frame.receivedAt / 1000)
        slot.time = lastTime
        slot.place = Place.DECODING
        slot.hidden = false
        slot.epoch = epoch
        slot.stream = frame.stream
        slot.number = frame.number
        slot.width = width
        slot.height = height
        slot.receivedAt = frame.receivedAt
        slot.decodedAt = 0
        slot.views = views
        PcMath.unit(frame.rotation, slot.rotation)
        return lastTime
    }

    /** Whether a frame still has to be decoded. */
    @Synchronized fun wanted(time: Long) = find(time)?.place == Place.DECODING

    /**
     * The decoder is done with a frame. Returns the time to put it on the surface with, or [NONE] to leave it out: then
     * nobody takes the pictures from the surface, and a full one would block the decoder.
     */
    @Synchronized fun decoded(time: Long, now: Long): Long {
        // There are no B-frames, so if a decoder changes the times it is still the oldest.
        val slot = find(time) ?: oldest() ?: return NONE
        if (slot.place != Place.DECODING) return NONE
        giveUp { it.place == Place.DECODING && it.time < slot.time } // the decoder left them out
        lastGood = slot.number
        slot.decodedAt = now
        if (ring.count { it.place == Place.QUEUED } >= MOST_QUEUED) { giveUp { it === slot }; return NONE }
        slot.place = Place.QUEUED
        return slot.time
    }

    /** A frame was taken from the surface to be seen at [seenAt]. Older ones never will be. False if it is not known. */
    @Synchronized fun shown(time: Long, seenAt: Long, out: ShownFrame): Boolean {
        val slot = find(time)?.takeIf { !it.hidden } ?: return false
        giveUp { it.place == Place.QUEUED && it.time < time }
        if (slot.place == Place.QUEUED) {
            slot.place = Place.DONE
            reports.stats(slot.stream, slot.number, slot.receivedAt, slot.decodedAt, seenAt, dropped)
        }
        slot.rotation.copyInto(out.rotation)
        out.width = slot.width
        out.height = slot.height
        out.views = slot.views
        visible = usable
        return true
    }

    /** There is a new decoder for the stream that [begin] gave this number: frames of earlier ones are lost. */
    @Synchronized fun onlyFrom(epoch: Int) = giveUp { it.epoch < epoch }

    /** The decoder lost everything it had, so only a keyframe helps. */
    @Synchronized fun needKeyframe(now: Long) {
        giveUp { true }
        waiting = true
        ask(now)
    }

    /** Asks again for a keyframe that has not come. Returns whether one is still missing. */
    @Synchronized fun remind(now: Long): Boolean {
        if (!waiting || !usable || stream == 0) return false
        ask(now)
        return true
    }

    private fun ask(now: Long) {
        if (stream == 0 || !usable || askedAt != 0L && now - askedAt < ASK_PAUSE) return
        askedAt = now
        reports.needKeyframe(stream, lastGood)
    }

    private fun find(time: Long): Slot? {
        if (time != NONE) for (slot in ring) if (slot.time == time) return slot
        return null
    }

    private fun oldest(): Slot? {
        var found: Slot? = null
        for (slot in ring) if (slot.place == Place.DECODING && slot.time < (found?.time ?: Long.MAX_VALUE)) found = slot
        return found
    }

    private inline fun giveUp(which: (Slot) -> Boolean) {
        for (i in 0 until SIZE) {
            val slot = ring[(next + i) % SIZE] // from the oldest
            if (slot.place == Place.DONE || !which(slot)) continue
            slot.place = Place.DONE
            dropped++
            reports.stats(slot.stream, slot.number, slot.receivedAt, slot.decodedAt, 0, dropped)
        }
    }

    companion object {
        const val NONE = 0L
        /** Frames that can be under way. The PC stops at three. */
        const val SIZE = 16
        /** A larger frame is given up: decoders have no room for it. */
        const val MOST_BYTES = 3 shl 20
        /** Pictures on the surface that nobody has taken yet. */
        const val MOST_QUEUED = 3
        /** Between two requests. The PC answers at most one every 250 ms. */
        const val ASK_PAUSE = 300_000_000L
    }
}

/**
 * Rotations and views. The app's GL world and the protocol have the same axes: +x right, +y up, -z forward. Android's
 * sensor world has z up and y forward. Quaternions are x y z w and turn the head's axes into the world's. Matrices are
 * 4x4 column-major.
 */
object PcMath {
    private const val BLEED = 1f // pixel of a frame

    /** Copies a quaternion with length 1. One without a direction becomes no rotation. */
    fun unit(q: FloatArray, out: FloatArray) {
        val size = sqrt(q[0] * q[0] + q[1] * q[1] + q[2] * q[2] + q[3] * q[3])
        val usable = size > 1e-6f && size.isFinite()
        for (i in 0..3) out[i] = if (usable) q[i] / size else if (i == 3) 1f else 0f
    }

    /**
     * The matrix from the axes of a frame, drawn for the head's [rotation], to those of the head now. [view] is the
     * renderer's view matrix, which turns the world into the head's axes.
     */
    fun turn(view: FloatArray, rotation: FloatArray, out: FloatArray) {
        val (x, y, z, w) = rotation
        for (row in 0..2) {
            val a = view[row]
            val b = view[4 + row]
            val c = view[8 + row]
            out[row] = a * (1 - 2 * (y * y + z * z)) + b * 2 * (x * y + w * z) + c * 2 * (x * z - w * y)
            out[4 + row] = a * 2 * (x * y - w * z) + b * (1 - 2 * (x * x + z * z)) + c * 2 * (y * z + w * x)
            out[8 + row] = a * 2 * (x * z + w * y) + b * 2 * (y * z - w * x) + c * (1 - 2 * (x * x + y * y))
            out[12 + row] = 0f
            out[row * 4 + 3] = 0f
        }
        out[15] = 1f
    }

    /**
     * An eye's picture as a flat strip of four corners, 1 meter ahead of the frame's own axes: x, y, z, then u and v from
     * the bottom left of the whole frame of [width] by [height]. One pixel is left out at each edge, both of the shape and
     * the picture, so nothing is stretched. Colors have half the resolution, so less would mix in the other eye's.
     */
    fun corners(view: EyeView, eye: Int, width: Int, height: Int, out: FloatArray) {
        val left = BLEED / max(width / 2, 4)
        val low = BLEED / max(height, 4)
        for (n in 0..3) {
            val s = if (n < 2) left else 1 - left
            val t = if (n % 2 == 0) 1 - low else low
            out[n * 5] = -view.left + s * (view.left + view.right)
            out[n * 5 + 1] = -view.bottom + t * (view.bottom + view.top)
            out[n * 5 + 2] = -1f
            out[n * 5 + 3] = (eye + s) / 2
            out[n * 5 + 4] = t
        }
    }

    /**
     * What the renderer draws for an eye, which is the area its lens correction reads from. [width] and [height] are the
     * screen's, [optics] those of the chosen viewer or null, and [strength] the lens correction in use.
     */
    fun eyeView(eye: Int, optics: ViewerOptics?, strength: Float, width: Int, height: Int): EyeView {
        fun limited(tangent: Float) = min(tangent, MOST_TANGENT)
        if (optics != null) return optics.view(eye).let { EyeView(limited(it.left), limited(it.right), limited(it.top), limited(it.bottom)) }
        val (x, y) = Lens.halfView(strength, (width / 2).toFloat() / height)
        return EyeView(limited(x), limited(x), limited(y), limited(y))
    }

    private const val MOST_TANGENT = 5f // of the protocol
}

/** What the renderer draws on, in pixels in landscape, and how. Distance in meters. */
data class PcViews(val width: Int, val height: Int, val eyeDistance: Float, val left: EyeView, val right: EyeView)

/** The video a decoder can be asked for. */
data class VideoLimit(val width: Int, val height: Int, val fps: Int) {
    /** Whether it is at least as good as another. */
    fun covers(other: VideoLimit) = width >= other.width && height >= other.height && fps >= other.fps

    companion object {
        private val WIDTHS = intArrayOf(2560, 1920, 1600, 1280, 960)
        private const val MOST_FPS = 90 // more is only heat
        private const val MOST_HEIGHT = 1440

        /**
         * The largest video with the shape of the screen that keeps up with it. If none does, every second picture is
         * better than a very coarse one. [rate] tells the most frames a second for a size, or 0 if it does not work.
         * Null if nothing does.
         *
         * @param wanted the width that the user chose, or 0. Its rate is then not questioned, as phones often tell too little.
         */
        fun of(screenWidth: Int, screenHeight: Int, refresh: Float, wanted: Int = 0, rate: (Int, Int) -> Double): VideoLimit? {
            if (screenWidth <= 0 || screenHeight <= 0) return null
            val hertz = if (refresh.isFinite() && refresh >= 30f) refresh else 60f
            val most = min(screenWidth, if (wanted > 0) min(wanted, WIDTHS[0]) else WIDTHS[0])
            val widths = listOf(most) + WIDTHS.filter { it < most }
            // The stream has to be a whole part of the screen's rate, or it stutters.
            var first = 1
            while (hertz / first > MOST_FPS + 1) first++
            for (part in intArrayOf(first, first * 2)) for (width in widths) {
                val even = width / 2 * 2
                val height = min((even.toLong() * screenHeight / screenWidth).toInt() / 2 * 2, MOST_HEIGHT)
                val fps = hertz / part
                val able = if (height >= 16) rate(even, height) else 0.0
                if (able >= fps - 1 || wanted > 0 && able > 0) return VideoLimit(even, height, fps.roundToInt())
            }
            return null
        }
    }
}

/** What to tell the PC about both decoders: which there are, what [every] one of them does, and what H.265 does beyond that. */
class VideoLimits private constructor(val h264: Boolean, val h265: Boolean, val every: VideoLimit, val more: VideoLimit?) {
    companion object {
        /** Null if there is no decoder. H.265 is only offered if it does as much as H.264. */
        fun of(h264: VideoLimit?, h265: VideoLimit?): VideoLimits? {
            if (h264 == null) return h265?.let { VideoLimits(false, true, it, null) }
            if (h265 == null || !h265.covers(h264)) return VideoLimits(true, false, h264, null)
            return VideoLimits(true, true, h264, h265.takeIf { it.width > h264.width })
        }
    }
}

/**
 * The frames a second to expect of a decoder in the chip. [declared] comes from numbers that the maker wrote down, and [measured] from
 * trying it, if the maker did. On Android 6 only few did, and the written numbers are often far below what the chip does, so
 * there twice as much is expected. A guess: if it is wrong, the user can choose a smaller video.
 */
fun expectedRate(declared: Double, measured: Double?, sdk: Int) = when {
    measured != null -> maxOf(declared, measured)
    sdk <= 23 -> declared * 2
    else -> declared
}

/** Whether a decoder is part of the chip, from its name. Android tells only from version 10 on. */
fun hardwareDecoder(name: String): Boolean {
    val low = name.lowercase()
    return SOFTWARE.none { low.startsWith(it) } && ".sw." !in low && !low.endsWith(".sw") && "ffmpeg" !in low
}

private val SOFTWARE = listOf("omx.google.", "c2.android.", "omx.pv.")
