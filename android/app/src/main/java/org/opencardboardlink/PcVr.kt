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
    private val usb = PcUsb(context) { wifi.restart(); session.open(it) }
    private val wifi = PcWifi(context) { session.open(it) }
    /** Whether a PC is on the cable, also before [show]. */
    val present get() = usb.present

    private var views: PcViews? = null // that the PC knows, or is about to
    private var refresh = 0f
    private var closed = false

    /** The widths of the video that the user chose over a cable and over Wi-Fi, or 0 for what the phone thinks best. */
    var videoWidth = 0
        private set
    var wifiWidth = 0
        private set

    fun setWidths(cable: Int, air: Int) {
        if (cable == videoWidth && air == wifiWidth) return
        videoWidth = cable
        wifiWidth = air
        views?.let { describe(it, refresh) }
    }

    /** Whether Wi-Fi is used, or would be once the PC is found. */
    val onAir get() = status.onAir
    var wifiOn
        get() = wifi.on
        set(value) { if (value != wifi.on) { wifi.on = value; readState() } }

    /** Asks the PC on the cable for Wi-Fi. False if there is none. [told] gets a line for the user. */
    fun setUpWifi(told: (String) -> Unit): Boolean {
        if (!session.askWifi()) return false
        val mine = ++asking
        session.offered = { offer ->
            if (mine == asking) {
                asking++
                offer.pairing?.let { wifi.pair(it); wifi.on = true }
                readState()
                told(if (offer.pairing != null) "Ready. Pull the cable, and PC VR goes on over Wi-Fi"
                    else "No Wi-Fi: " + plainLine(offer.text, 60).ifEmpty { "the PC does not offer it" })
                changed()
            }
        }
        main.postDelayed({ if (!closed && mine == asking) { asking++; told("The PC did not answer. Update OpenCardboardLink there") } }, 4000)
        return true
    }
    private var asking = 0

    fun forgetWifi() { wifi.forget(); wifi.on = true; readState() }

    init {
        session.refused = { why -> wifi.refused(if (why == PcEnd.REPLACED) PcAir.REPLACED else PcAir.UNPAIRED); readState() }
        readState()
    }

    /** Whether PC VR is on, and whether the user can see VR at all. */
    fun show(on: Boolean, inSight: Boolean) {
        val mode = if (!on) PcMode.OWN else if (inSight) PcMode.PC else PcMode.PAUSED
        usb.asks = mode == PcMode.PC
        scene.wanted = on
        wifi.seen = mode == PcMode.PC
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
        wifi.check(session.mode == PcMode.PC && status.fast == true && usb.state == PcUsb.State.NOTHING)
        // What works stays: a cable that is plugged in meanwhile may only be there to charge.
        if (wifi.state != PcAir.OPEN) usb.check()
        if (readState()) changed()
    }

    private fun readState(): Boolean {
        val name = wifi.pairing?.name
        val new = status.cable != usb.state || status.air != wifi.state || status.pairedPc != name
        status.cable = usb.state
        status.air = wifi.state
        status.pairedPc = name
        return new
    }

    /** Tells the PC about this phone, and looks for it the first time. Asking Android about its decoders takes a while. */
    private fun describe(now: PcViews, refresh: Float) {
        views = now
        this.refresh = refresh
        val wanted = videoWidth
        val air = wifiWidth
        Thread({
            val made = PcVideo.phoneInfo(now.width, now.height, refresh, wanted, now.eyeDistance, now.left, now.right)
            val airMade = PcVideo.wifiInfo(now.width, now.height, refresh, air, now.eyeDistance, now.left, now.right)
            tell {
                if (now != views || refresh != this.refresh || wanted != videoWidth || air != wifiWidth) return@tell // it changed again
                status.fast = made != null
                if (made == null) return@tell
                status.video = sizeText(made)
                status.airVideo = sizeText(airMade ?: made)
                session.phone(made, airMade ?: made)
                usb.start()
                readState()
            }
        }, "pc-phone").start()
    }

    private fun sizeText(info: PhoneInfo) = "${info.videoWidth} x ${info.videoHeight} at ${info.videoFps}" +
        (info.more?.let { ", H.265: ${it.width} x ${it.height} at ${it.fps}" } ?: "")

    fun askAgain() { if (status.onAir) wifi.restart() else usb.retry(); if (readState()) changed() }

    /** Ends the session and frees everything, a moment later. */
    fun close() {
        closed = true
        scene.wanted = false
        session.close { video.close() }
        usb.stop()
        wifi.close()
    }

    private fun tell(what: () -> Unit) { main.post { if (!closed) { what(); changed() } } }
}
