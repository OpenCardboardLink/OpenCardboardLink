package org.opencardboardlink

import android.graphics.SurfaceTexture
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecInfo.CodecCapabilities
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.nio.ByteBuffer
import java.util.ArrayDeque
import java.util.concurrent.ArrayBlockingQueue

/**
 * Decodes the video from the PC onto the surface of [PcScene]. Everything is decoded, and the scene shows the newest.
 *
 * The decoder belongs to a thread of its own, which it also calls back on. The connection's thread only copies a frame and
 * never waits. A decoder that fails is made again, and a keyframe asked for.
 *
 * @param problem called on the decoder's thread with something to tell the user, when making it again did not help
 */
class PcVideo(private val reports: PcReports, private val problem: (String) -> Unit) : PcPicture {
    private class Packet { var data = ByteArray(0); var size = 0; var time = 0L; var epoch = 0 }

    private val frames = PcFrames(reports)
    private val thread = HandlerThread("PcVideo", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)
    // Between the connection's thread and the decoder's. Each packet is in one of them.
    private val spare = ArrayBlockingQueue<Packet>(PACKETS).apply { repeat(PACKETS) { add(Packet()) } }
    private val pending = ArrayBlockingQueue<Packet>(PACKETS)
    private var arriving = 0 // the epoch of the stream, for the connection's thread only

    // The rest is for the decoder's thread only.
    private var codec: MediaCodec? = null
    private var config: VideoConfig? = null
    private var epoch = 0
    private var surface: Surface? = null
    private var paused = false
    private val inputs = ArrayDeque<Int>()
    private var plain = false // the settings for less delay do not work here
    private var worked = false // there was a picture since the last failure
    private var failures = 0 // in a row
    private var fed = 0 // since the last picture
    private var fedSince = 0L

    /** Whether there is a picture to show. */
    val visible get() = frames.visible

    private val feeding = Runnable { feed() }
    private val opening = Runnable { frames.needKeyframe(now()); open(); remind() }
    private val reminding = Runnable { remind() }

    override fun hmd(config: HmdConfig) = frames.hmd(config)

    override fun config(config: VideoConfig) {
        val epoch = frames.begin(config)
        arriving = epoch
        handler.post { start(config, epoch) }
    }

    override fun frame(frame: EncodedFrame) {
        val time = frames.accept(frame, now())
        if (time == PcFrames.NONE) return
        val packet = spare.poll()
        if (packet == null) { // the decoder is far behind or being made
            frames.needKeyframe(now())
            handler.post(feeding)
            return
        }
        if (packet.data.size < frame.size) packet.data = ByteArray(frame.size + frame.size / 4)
        System.arraycopy(frame.data, 0, packet.data, 0, frame.size)
        packet.size = frame.size
        packet.time = time
        packet.epoch = arriving
        pending.add(packet)
        handler.post(feeding)
    }

    override fun ended() {
        frames.forget()
        handler.post { config = null; release(); feed() }
    }

    /** Frees the decoder while VR is out of sight. The stream stays known. Any thread. */
    fun pause() { handler.post { paused = true; renew() } }

    /** After [pause]. Any thread. */
    fun resume() { handler.post { paused = false; renew() } }

    /**
     * The scene's new surface, or null when it is gone. [old] is what the one before belongs to; it is released once no
     * decoder uses it. Any thread.
     */
    fun setSurface(next: Surface?, old: SurfaceTexture?) {
        handler.post {
            release()
            surface?.release()
            old?.release()
            surface = next
            renew()
        }
    }

    /** Frees everything. Nothing may be called after this. */
    fun close() {
        handler.post {
            frames.forget()
            handler.removeCallbacksAndMessages(null)
            release()
            surface?.release()
            surface = null
        }
        thread.quitSafely()
    }

    /** What the scene took from the surface, with the surface's timestamp. False if it cannot be shown. */
    fun shown(timestamp: Long, seenAt: Long, out: ShownFrame) = frames.shown(timestamp / 1000, seenAt, out)

    private fun now() = SystemClock.elapsedRealtimeNanos()

    private fun start(next: VideoConfig, number: Int) {
        val last = config
        config = next
        epoch = number
        // Another bitrate needs no new decoder.
        if (codec != null && last != null && last.h265 == next.h265 && last.width == next.width && last.height == next.height &&
            last.codecData.contentEquals(next.codecData)) return feed()
        frames.onlyFrom(number)
        failures = 0
        open()
    }

    /** After the surface or [paused] changed. */
    private fun renew() {
        release()
        val usable = surface != null && !paused
        frames.usable(usable)
        failures = 0
        if (usable) opening.run() else feed()
    }

    private fun open() {
        handler.removeCallbacks(opening)
        release()
        val config = config ?: return feed()
        val surface = surface ?: return
        if (paused) return
        try {
            val mime = mimeOf(config.h265)
            val chosen = decoder(mime)
            val made = if (chosen != null) MediaCodec.createByCodecName(chosen.name) else MediaCodec.createDecoderByType(mime)
            codec = made
            made.setCallback(callback, handler)
            made.configure(format(mime, config, chosen), surface, null, 0)
            made.start()
        } catch (e: Exception) { // the decoder is missing, in use, or refuses the format
            failed("cannot be started", e)
        }
    }

    private fun format(mime: String, config: VideoConfig, chosen: MediaCodecInfo?): MediaFormat {
        val format = MediaFormat.createVideoFormat(mime, config.width, config.height)
        if (config.codecData.isNotEmpty()) format.setByteBuffer("csd-0", ByteBuffer.wrap(config.codecData))
        format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, INPUT_BYTES)
        if (Build.VERSION.SDK_INT >= 24) {
            format.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
            format.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
            format.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
        }
        if (plain) return format
        format.setInteger(MediaFormat.KEY_PRIORITY, 0) // real time
        // Many decoders run just fast enough for the rate they are told, so a frame would take all of its time.
        format.setInteger(MediaFormat.KEY_OPERATING_RATE, config.fps * 2)
        if (Build.VERSION.SDK_INT >= 30 && chosen != null &&
            chosen.getCapabilitiesForType(mime).isFeatureSupported(CodecCapabilities.FEATURE_LowLatency))
            format.setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
        return format
    }

    private fun release() {
        val old = codec ?: return
        codec = null
        inputs.clear()
        fed = 0
        // Released also after an error, where stop() would fail.
        try { old.release() } catch (e: RuntimeException) { Log.w(TAG, "Release", e) }
    }

    private fun failed(what: String, e: Exception?) {
        Log.w(TAG, "The decoder $what", e)
        release()
        // If it worked with these settings before, they are not to blame.
        if (failures > 0 || !worked) plain = true
        worked = false
        failures++
        if (failures == TELL_AFTER) { frames.gone(); problem("The phone's video decoder $what") }
        handler.removeCallbacks(opening)
        // At once the first time. What is still to be decoded is of no use then.
        handler.postDelayed(opening, PAUSES[(failures - 1).coerceAtMost(PAUSES.size - 1)])
    }

    private val callback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(from: MediaCodec, index: Int) {
            if (from !== codec) return
            inputs.add(index)
            feed()
        }

        override fun onOutputBufferAvailable(from: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (from !== codec) return
            failures = 0
            worked = true
            fed = 0
            val time = frames.decoded(info.presentationTimeUs, now())
            try {
                if (time == PcFrames.NONE) from.releaseOutputBuffer(index, false) else from.releaseOutputBuffer(index, time * 1000)
            } catch (e: IllegalStateException) { failed("stopped", e) }
        }

        override fun onError(from: MediaCodec, e: MediaCodec.CodecException) { if (from === codec) failed("stopped", e) }

        override fun onOutputFormatChanged(from: MediaCodec, format: MediaFormat) = Unit // the surface follows by itself
    }

    /** Hands frames to the decoder while it has room. */
    private fun feed() {
        while (true) {
            val packet = pending.peek() ?: return
            if (frames.wanted(packet.time)) {
                if (packet.epoch > epoch) return // its VIDEO_CONFIG is still to be handled
                val codec = codec ?: return
                if (fed >= STUCK_FRAMES && now() - fedSince > STUCK) return failed("gives no picture", null)
                val index = inputs.poll() ?: return
                try {
                    val buffer = codec.getInputBuffer(index)
                    if (buffer != null && buffer.capacity() >= packet.size) {
                        buffer.clear()
                        buffer.put(packet.data, 0, packet.size)
                        codec.queueInputBuffer(index, 0, packet.size, packet.time, 0)
                        if (fed++ == 0) fedSince = now()
                    } else {
                        inputs.addFirst(index)
                        Log.w(TAG, "A frame of ${packet.size} bytes does not fit the decoder")
                        frames.needKeyframe(now())
                        remindLater()
                    }
                } catch (e: IllegalStateException) { return failed("stopped", e) }
            }
            pending.poll()
            if (packet.data.size > KEPT_BYTES) packet.data = ByteArray(0)
            spare.add(packet)
        }
    }

    private fun remindLater() {
        handler.removeCallbacks(reminding)
        handler.postDelayed(reminding, PcFrames.ASK_PAUSE / 1_000_000 + 10)
    }

    /** The PC may have nothing to send, so a missing keyframe is not only noticed by the frames after it. */
    private fun remind() { if (frames.remind(now())) remindLater() }

    companion object {
        private const val TAG = "PcVideo"
        private const val PACKETS = 6
        private const val INPUT_BYTES = 1 shl 20 // decoders make their buffers larger if they want
        private const val KEPT_BYTES = 1 shl 20
        private const val STUCK_FRAMES = 8
        private const val STUCK = 2_000_000_000L
        private const val TELL_AFTER = 3
        private val PAUSES = longArrayOf(0, 200, 1000, 3000)

        private fun mimeOf(h265: Boolean) = if (h265) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC

        private fun decoder(mime: String): MediaCodecInfo? = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { info ->
            !info.isEncoder && info.supportedTypes.any { it.equals(mime, true) } && !info.name.endsWith(".secure", true) &&
                if (Build.VERSION.SDK_INT >= 29) info.isHardwareAccelerated else hardwareDecoder(info.name)
        }

        private fun limit(mime: String, width: Int, height: Int, refresh: Float, wanted: Int): VideoLimit? {
            val decoder = decoder(mime)
            val video = try { decoder?.getCapabilitiesForType(mime)?.videoCapabilities } catch (e: IllegalArgumentException) { null }
            if (decoder == null || video == null) { Log.i(TAG, "No hardware decoder for $mime"); return null }
            val told = HashSet<Int>()
            return VideoLimit.of(width, height, refresh, wanted) { w, h ->
                val works = video.isSizeSupported(w, h)
                val declared = if (works) video.getSupportedFrameRatesFor(w, h).upper else 0.0
                val measured = if (works) video.getAchievableFrameRatesFor(w, h)?.upper else null
                if (told.add(w)) Log.i(TAG, "${decoder.name} ${w}x$h: " + if (works) "declared $declared, measured $measured" else "not supported")
                if (works) expectedRate(declared, measured, Build.VERSION.SDK_INT) else 0.0
            }.also { Log.i(TAG, "${decoder.name}, chosen width $wanted: $it") }
        }

        /**
         * What to tell the PC about this phone, or null if it has no hardware decoder that is fast enough. Asking Android
         * about its decoders takes a while, so not on the main or GL thread.
         *
         * @param width of the screen in landscape
         * @param wanted the video width that the user chose, or 0
         * @param eyeDistance and the views are the renderer's
         */
        fun phoneInfo(width: Int, height: Int, refresh: Float, wanted: Int, eyeDistance: Float, left: EyeView, right: EyeView): PhoneInfo? {
            val h264 = limit(mimeOf(false), width, height, refresh, wanted)
            // The PC is told one limit for both, so H.265 is only offered if it does as much.
            val h265 = limit(mimeOf(true), width, height, refresh, wanted)?.takeIf { h264 == null || it.covers(h264) }
            val most = h264 ?: h265 ?: return null
            return PhoneInfo(width, height, (refresh * 1000).toInt(), h264 != null, h265 != null, most.width, most.height, most.fps,
                eyeDistance.coerceIn(0.03f, 0.1f), left, right, Build.MODEL ?: "")
        }

        /** The same over Wi-Fi: at most [WIFI_WIDTH] unless the user chose a size, and every second picture. */
        fun wifiInfo(width: Int, height: Int, refresh: Float, wanted: Int, eyeDistance: Float, left: EyeView, right: EyeView) =
            phoneInfo(width, height, refresh, if (wanted > 0) wanted else WIFI_WIDTH, eyeDistance, left, right)?.halfRate()
    }
}
