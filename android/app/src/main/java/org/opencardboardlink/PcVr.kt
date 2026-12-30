package org.opencardboardlink

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock

/**
 * Everything of PC VR but what it looks like in the menus: finds the PC, shows its picture and holds the [session], which goes on
 * without a picture while the user is elsewhere in VR. Main thread only.
 *
 * @param changed something in [status] is new
 */
class PcVr(context: Context, private val changed: () -> Unit) {
    val status = PcStatus()
    private val main = Handler(Looper.getMainLooper())
    private val video = PcVideo(object : PcReports {
        override fun stats(stream: Int, number: Int, receivedAt: Long, decodedAt: Long, shownAt: Long, dropped: Int) =
            session.stats(stream, number, receivedAt, decodedAt, shownAt, dropped)
        override fun needKeyframe(stream: Int, lastGood: Int) = session.needKeyframe(stream, lastGood)
    }) { what -> tell { status.trouble = what } }
    val session: PcSession = PcSession(video, status, SystemClock::elapsedRealtimeNanos, { main.post(it) }, changed)
    val scene = PcScene(video)
    private val usb = PcUsb(context) { session.open(it) }
    /** Whether a PC is on the cable, also before [show]. */
    val present get() = usb.present

    private var views: PcViews? = null // that the PC knows, or is about to
    private var refresh = 0f
    private var closed = false

    /** The width of the video that the user chose, or 0 for what the decoder is expected to manage. */
    var videoWidth = 0
        set(value) {
            if (value == field) return
            field = value
            views?.let { describe(it, refresh) }
        }

    /** Whether PC VR is on, and whether the user can see VR at all. */
    fun show(on: Boolean, inSight: Boolean) {
        val mode = if (!on) PcMode.OWN else if (inSight) PcMode.PC else PcMode.PAUSED
        usb.asks = mode == PcMode.PC
        scene.wanted = on
        val was = session.mode
        if (mode == was) return
        if (mode == PcMode.PAUSED) video.pause() else if (was == PcMode.PAUSED) video.resume()
        session.mode = mode
    }

    /**
     * Call about once a second, and when PC VR is opened. Looks for the PC, and once PC VR was opened connects to it. [now] is how the
     * scene is drawn, and [refresh] the display's rate.
     */
    fun check(now: PcViews?, refresh: Float) {
        if (session.mode == PcMode.PC && now != null && (now != views || refresh != this.refresh)) describe(now, refresh)
        usb.check()
        if (readCable()) changed()
    }

    private fun readCable() = (status.cable != usb.state).also { status.cable = usb.state }

    /** Tells the PC about this phone, and looks for it the first time. Asking Android about its decoders takes a while. */
    private fun describe(now: PcViews, refresh: Float) {
        views = now
        this.refresh = refresh
        val wanted = videoWidth
        Thread({
            val made = PcVideo.phoneInfo(now.width, now.height, refresh, wanted, now.eyeDistance, now.left, now.right)
            tell {
                if (now != views || refresh != this.refresh || wanted != videoWidth) return@tell // it changed again
                status.fast = made != null
                if (made == null) return@tell
                status.video = "${made.videoWidth} x ${made.videoHeight} at ${made.videoFps}"
                session.phone(made)
                usb.start()
                readCable()
            }
        }, "pc-phone").start()
    }

    fun askAgain() { usb.retry(); if (readCable()) changed() }

    /** Ends the session and frees everything, a moment later. */
    fun close() {
        closed = true
        scene.wanted = false
        session.close { video.close() }
        usb.stop()
    }

    private fun tell(what: () -> Unit) { main.post { if (!closed) { what(); changed() } } }
}
