package org.opencardboardlink

/**
 * One PC after the other: gives the connection there is now the head, the hands and the user's choices, and [status] what the PC says.
 * The [picture] outlives the connections, and its reports go to whichever is there. No Android dependencies, so it is unit tested.
 *
 * Main thread, unless noted.
 *
 * @param clock SystemClock.elapsedRealtimeNanos
 * @param post runs something on the main thread, later and in order
 * @param changed something in [status] is new
 */
class PcSession(private val picture: PcPicture, private val status: PcStatus, private val clock: () -> Long,
                private val post: (() -> Unit) -> Unit, private val changed: () -> Unit) : PcReports {
    @Volatile private var link: PcLink? = null
    private var next: PcStream? = null // until the connection before has ended
    private var info: PhoneInfo? = null
    private var airInfo: PhoneInfo? = null
    private var ended: (() -> Unit)? = null // once closed: what to do when nothing calls the picture any more

    val hands = PcHands(clock) { link?.hand(it) }

    @Volatile var mode = PcMode.OWN
        set(value) {
            if (value == field) return
            field = value
            if (value != PcMode.PC) hands.clear()
            link?.mode(value)
        }

    /** The highest bitrate in Mbit/s, or 0 to leave it to the PC. That takes effect in the next session. */
    @Volatile var bitrate = 0
        set(value) { field = value; if (value > 0) link?.bitrate(value * 1000) }

    // Of the tracking thread
    private val head = PcHead()
    private val turned = DoubleArray(4)
    private val rates = DoubleArray(3)
    private var measuredAt = 0L
    private var toldYaw = Float.NaN

    /** What this phone can show. Needed before the first [open]. */
    fun phone(info: PhoneInfo, overWifi: PhoneInfo = info) {
        this.info = info
        airInfo = overWifi
        link?.phone(if (wireless) overWifi else info)
    }

    /** Whether the connection that there is goes over Wi-Fi. */
    var wireless = false
        private set
    /** The PC's answer to [askWifi]. */
    var offered: (WifiOffer) -> Unit = {}
    /** A session over Wi-Fi was ended by the PC, or never began. */
    var refused: (PcEnd) -> Unit = {}

    /** Asks the PC on the cable for what is needed without it. False without a session over a cable. */
    fun askWifi(): Boolean {
        if (wireless || status.pc == null) return false
        link?.askWifi() ?: return false
        return true
    }

    /** The view is recentered, so everything that points does so ahead. The PC is told by [track]. */
    fun recenter() = hands.recenter()

    /** On the tracking thread, after each sample. [yawOffset] is the renderer's. */
    fun track(tracker: Tracker, yawOffset: Float) {
        if (mode != PcMode.PC) return
        val time = tracker.measured(turned, rates)
        if (time <= measuredAt) return // also without a pose
        measuredAt = time
        head.set(turned, rates, tracker.turn, yawOffset)
        link?.let {
            it.head(time, head.rotation, head.spin, true)
            // Not before the head that it belongs to, or the PC would turn its controllers to where the head was.
            if (yawOffset != toldYaw) { toldYaw = yawOffset; it.recenter() }
        }
        hands.head(time, head.rotation, head.spin)
    }

    // From the picture, on any thread
    override fun stats(stream: Int, number: Int, receivedAt: Long, decodedAt: Long, shownAt: Long, dropped: Int) {
        link?.stats(stream, number, receivedAt, decodedAt, shownAt, dropped)
    }
    override fun needKeyframe(stream: Int, lastGood: Int) { link?.needKeyframe(stream, lastGood) }

    /**
     * A new connection, after the one before was closed. That one may still be about to notice, and the picture can only follow one,
     * so this waits for its end.
     */
    fun open(stream: PcStream) {
        val phone = if (stream.login != null) airInfo else info
        if (ended != null || phone == null) return stream.close()
        if (link != null) { next?.close(); next = stream; return }
        wireless = stream.login != null
        lateinit var mine: PcLink
        mine = PcLink(stream, phone, mode, picture, object : PcEvents {
            override fun connected(pc: String) {
                if (bitrate > 0) mine.bitrate(bitrate * 1000) // the PC forgot it with the session before
                tell { status.connected(pc) }
            }
            override fun otherVersion(pc: String) = tell { status.refusedVersion() }
            override fun status(state: Int, text: String) = tell { status.told(state, text) }
            override fun haptic(haptic: PcHaptic) {} // the app cannot make a controller rumble yet
            override fun offer(offer: WifiOffer) = tell { offered(offer) }
            override fun ended(why: PcEnd) = tell {
                status.ended()
                if (stream.login != null && (why == PcEnd.REPLACED || why == PcEnd.UNPAIRED)) refused(why)
            }
            override fun closed() = post {
                link = null
                val done = ended
                if (done != null) done() else {
                    status.ended()
                    next?.let { next = null; open(it) }
                    changed()
                }
            }
        }, clock = clock)
        link = mine
        mine.start()
    }

    /** Says goodbye. [done] is called when nothing calls the picture any more. */
    fun close(done: () -> Unit) {
        ended = done
        mode = PcMode.OWN
        next?.close()
        next = null
        link?.close() ?: done()
    }

    private fun tell(what: () -> Unit) = post { if (ended == null) { what(); changed() } }
}
