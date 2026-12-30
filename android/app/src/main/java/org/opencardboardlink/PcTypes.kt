package org.opencardboardlink

/*
 * What the connection to the PC (PcLink.kt) and the picture from it (PcVideo.kt, PcScene.kt) tell each other.
 * Units, axes and clocks are those of docs/PROTOCOL.md: meters, radians, +x right, +y up, -z forward, quaternions as
 * x y z w, and times in nanoseconds of SystemClock.elapsedRealtimeNanos().
 */

/** What an eye sees: tangents of the angles from straight ahead to each edge, positive outwards. */
data class EyeView(val left: Float, val right: Float, val top: Float, val bottom: Float)

/**
 * What this phone can show. [width] and [height] are the screen's, in landscape. The video numbers are what each of its codecs does, and
 * [more] is what H.265 alone does beyond that, or null.
 */
data class PhoneInfo(
    val width: Int, val height: Int, val milliHertz: Int, val h264: Boolean, val h265: Boolean,
    val videoWidth: Int, val videoHeight: Int, val videoFps: Int,
    val eyeDistance: Float, val left: EyeView, val right: EyeView, val model: String,
    val more: VideoLimit? = null,
) {
    /** For Wi-Fi: with half the pictures, unless there are few already because the decoder is slow, and nothing larger. */
    fun halfRate() = copy(videoFps = if (videoFps > 45) videoFps / 2 else videoFps, more = null)
}

/** The width of the video over Wi-Fi unless the user chooses another: half of the largest over a cable. */
const val WIFI_WIDTH = 1280

/** What the PC made of [PhoneInfo], for one eye. The picture is drawn with these views. */
data class HmdConfig(val width: Int, val height: Int, val milliHertz: Int, val eyeDistance: Float, val left: EyeView, val right: EyeView)

/** A new video stream, both eyes side by side. [codecData] is for csd-0. */
class VideoConfig(val stream: Int, val h265: Boolean, val width: Int, val height: Int, val fps: Int, val codecData: ByteArray)

/** A complete encoded frame. [data] is only valid during the call and its first [size] bytes count. */
class EncodedFrame(
    var stream: Int = 0, var number: Int = 0, var keyframe: Boolean = false, var data: ByteArray = ByteArray(0), var size: Int = 0,
    /** The head's rotation that it was drawn for. */
    val rotation: FloatArray = floatArrayOf(0f, 0f, 0f, 1f),
    var receivedAt: Long = 0,
)

/** What the connection hands to the picture. Called on the connection's reading thread, one at a time. */
interface PcPicture {
    fun hmd(config: HmdConfig)
    fun config(config: VideoConfig)
    /** Must not block for longer than a frame lasts. */
    fun frame(frame: EncodedFrame)
    /** The session ended: forget the stream. */
    fun ended()
}

/** What the picture reports back. Safe on any thread, and never blocks. */
interface PcReports {
    /** A frame was shown, or given up if [shownAt] is 0. */
    fun stats(stream: Int, number: Int, receivedAt: Long, decodedAt: Long, shownAt: Long, dropped: Int)
    fun needKeyframe(stream: Int, lastGood: Int)
}
