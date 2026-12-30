package org.opencardboardlink

/* The PC VR page, without Android dependencies, so it is unit tested. */

/** How far the way to the picture from the PC has come. [title] is short, and [text] says what to do. */
enum class PcStep(val title: String, val text: String) {
    CHECKING("Starting", "Looking at what this phone can show."),
    SLOW_PHONE("Not on this phone", "This phone has no video decoder that is\nfast enough for the picture from a PC."),
    NO_PC("No PC connected", "Start OpenCardboardLink on the PC,\nthen connect the phone with a USB cable.\nPC VR starts here by itself."),
    SEARCHING("Looking for your PC", "Start OpenCardboardLink on the PC. Both must be\nin the same network. Or connect a USB cable."),
    NO_WIFI("No Wi-Fi", "Connect the phone to the PC's network,\nor connect a USB cable."),
    UNPAIRED("Set up Wi-Fi again", "The PC does not know this phone any more.\nConnect a USB cable and choose Set up Wi-Fi."),
    REPLACED("Not connected", "The PC goes on with another phone.\nChoose Try again to use this one."),
    ASKING("Permission needed", "Allow OpenCardboardLink to use the PC.\nAndroid asks here or on the phone's own screen."),
    REFUSED("Permission needed", "Without permission the phone cannot use the PC.\nChoose Ask again, then OK."),
    NOT_OPENED("Cannot connect", "Android did not open the connection.\nThis is tried again. If it stays like this,\nunplug the cable and connect it again."),
    CONNECTING("Connecting", "The phone is connected.\nWaiting for OpenCardboardLink on the PC."),
    OTHER_VERSION("Other version", "The PC and the phone have versions that\ndo not fit together. Update both."),
    NO_STEAMVR("SteamVR is not running", "Start SteamVR on the PC.\nThe picture appears here by itself."),
    WAITING("Waiting", "Waiting for the picture from SteamVR."),
    PROBLEM("Problem on the PC", "The PC cannot send its picture."),
    NO_PICTURE("No picture", "The phone cannot show the video from the PC."),
    PLAYING("PC VR", "Your controllers are back in the PC\nwhen you choose Continue."),
}

/** The way to the PC over Wi-Fi. */
enum class PcAir {
    /** Never set up, or the user turned it off. */
    OFF,
    SEARCHING,
    /** The phone is in no local network. */
    NO_NETWORK,
    OPEN,
    UNPAIRED,
    REPLACED,
}

/** What is known about the PC. Main thread only. */
class PcStatus {
    /** Whether the phone's decoder is fast enough, or null while that is looked up. */
    var fast: Boolean? = null
    var cable = PcUsb.State.NOTHING
    var air = PcAir.OFF
    /** The name of the PC that Wi-Fi was set up with, or null. */
    var pairedPc: String? = null
    /** Whether Wi-Fi is used, or would be once the PC is found. */
    val onAir get() = air == PcAir.OPEN && cable != PcUsb.State.OPEN || air != PcAir.OFF && cable == PcUsb.State.NOTHING
    /** The PC's name during a session, or null. */
    var pc: String? = null
        private set
    var otherVersion = false
        private set
    /** Of the PC's messages: 0 SteamVR is not running, 1 waiting, 2 streaming, 3 problem. */
    private var state = WAITING
    private var said = ""
    /** What the phone's decoder says that it cannot do, or empty. */
    var trouble = ""
    /** The largest video that this phone asks for, or empty. */
    var video = ""
    /** The same over Wi-Fi. */
    var airVideo = ""

    fun connected(name: String) { ended(); pc = plainLine(name, 40).ifEmpty { "PC" } }
    fun refusedVersion() { ended(); otherVersion = true }
    fun ended() { pc = null; otherVersion = false; state = WAITING; said = ""; trouble = "" }
    fun told(state: Int, text: String) {
        this.state = state
        said = plainLine(text, 400) // from the PC, so it can be anything
        if (state == STREAMING) trouble = ""
    }

    /** The PC says that no picture is coming, so the last one must not stay. */
    val over get() = state == NO_STEAMVR || state == PROBLEM

    /** [playing] is whether there is a picture. */
    fun step(playing: Boolean) = when {
        fast == null -> PcStep.CHECKING
        fast == false -> PcStep.SLOW_PHONE
        air == PcAir.OPEN && cable != PcUsb.State.OPEN -> connectedStep(playing)
        cable == PcUsb.State.NOTHING -> when (air) {
            PcAir.SEARCHING -> PcStep.SEARCHING
            PcAir.NO_NETWORK -> PcStep.NO_WIFI
            PcAir.UNPAIRED -> PcStep.UNPAIRED
            PcAir.REPLACED -> PcStep.REPLACED
            else -> PcStep.NO_PC
        }
        cable == PcUsb.State.ASKING -> PcStep.ASKING
        cable == PcUsb.State.REFUSED -> PcStep.REFUSED
        cable == PcUsb.State.FAILED -> PcStep.NOT_OPENED
        else -> connectedStep(playing)
    }

    private fun connectedStep(playing: Boolean) = when {
        otherVersion -> PcStep.OTHER_VERSION
        pc == null -> PcStep.CONNECTING
        playing -> PcStep.PLAYING
        state == NO_STEAMVR -> PcStep.NO_STEAMVR
        state == PROBLEM -> PcStep.PROBLEM
        trouble.isNotEmpty() -> PcStep.NO_PICTURE
        else -> PcStep.WAITING
    }

    /** The text of a step, with what the PC or the decoder says about it. */
    fun text(step: PcStep): String {
        val more = when (step) { PcStep.PROBLEM -> said; PcStep.NO_PICTURE -> trouble; else -> "" }
        if (more.isNotEmpty()) return (listOf(step.text) + Alerts.wrap(more, 58, 3)).joinToString("\n")
        val video = if (onAir) airVideo else video
        val asked = video.isNotEmpty() && (step == PcStep.PLAYING || step == PcStep.WAITING || step == PcStep.NO_STEAMVR)
        return if (asked) "${step.text}\nLargest video: $video" else step.text
    }

    private companion object { const val NO_STEAMVR = 0; const val WAITING = 1; const val STREAMING = 2; const val PROBLEM = 3 }
}

enum class PcButton { CONTINUE, ASK, RECENTER, BITRATE, SIZE, WIFI, LEAVE }

/** What the button for Wi-Fi says, or null if there is none: it is set up over the cable. */
fun wifiLabel(status: PcStatus, on: Boolean) = when {
    status.pc != null && !status.onAir -> "Set up Wi-Fi"
    status.pairedPc != null -> if (on) "Wi-Fi: on" else "Wi-Fi: off"
    else -> null
}

/** The page's buttons, all in one row. [wifi] is from [wifiLabel]. The first is highlighted when a controller opens the page. */
fun pcTiles(step: PcStep, bitrate: Int, size: Int, wifi: String?, press: (PcButton) -> Unit): List<Tile> {
    val extra = listOfNotNull(PcButton.BITRATE to bitrateLabel(bitrate), PcButton.SIZE to sizeLabel(size), wifi?.let { PcButton.WIFI to it })
    val buttons = when (step) {
        PcStep.PLAYING -> listOf(PcButton.CONTINUE to "Continue", PcButton.RECENTER to "Recenter") + extra + (PcButton.LEAVE to "Leave")
        PcStep.ASKING, PcStep.REFUSED -> listOf(PcButton.ASK to "Ask again", PcButton.LEAVE to "Close")
        PcStep.REPLACED -> listOf(PcButton.ASK to "Try again", PcButton.LEAVE to "Close") + extra
        PcStep.CHECKING, PcStep.SLOW_PHONE -> listOf(PcButton.LEAVE to "Close")
        else -> listOf(PcButton.LEAVE to "Close") + extra
    }
    return buttons.mapIndexed { i, (button, label) ->
        val wide = minOf(304f, 1240f / buttons.size)
        Tile((PANEL_WIDTH - buttons.size * wide + 14f) / 2 + i * wide, 680f, wide - 14f, 80f, label, kind = Tile.Kind.BUTTON) { press(button) }
    }
}

/** The highest bitrates to choose from, in Mbit/s. 0 leaves it to the PC, which takes about 40 for the largest picture. */
val PC_BITRATES = listOf(0, 10, 20, 30, 40, 60, 80)

fun nextBitrate(now: Int) = PC_BITRATES[(PC_BITRATES.indexOf(now) + 1) % PC_BITRATES.size]

/** The widths of the video to choose from, for both eyes together. 0 leaves it to what the phone says about its decoder. */
val PC_SIZES = listOf(0, 1280, 1920, 2560)

fun nextSize(now: Int) = PC_SIZES[(PC_SIZES.indexOf(now) + 1) % PC_SIZES.size]

fun sizeLabel(width: Int) = if (width == 0) "Video: auto" else "Video: $width"

fun bitrateLabel(mbps: Int) = if (mbps == 0) "Bitrate: auto" else "Bitrate: $mbps M"

/**
 * Whether the page is hidden because the picture from the PC is there. That is so once there is one, until the user asks for
 * the menu or it is gone for a while: every new stream begins with a moment without a picture. Main thread only.
 */
class PcFocus {
    /** There is a picture, or there was one a moment ago. */
    var playing = false
        private set
    /** The menu is in front of the picture. */
    var menu = false
        private set
    /** Only the picture is seen. */
    val immersed get() = playing && !menu
    private var seenAt = 0L

    /** Call once per frame with whether there is a picture now. True if the page has to change. Milliseconds. */
    fun update(picture: Boolean, now: Long): Boolean {
        if (picture) seenAt = now
        val was = playing
        playing = picture || playing && now - seenAt < PATIENCE
        if (!playing) menu = false
        return playing != was
    }

    fun openMenu() { if (playing) menu = true }
    fun closeMenu() { menu = false }
    /** The page was left. */
    fun reset() { playing = false; menu = false }

    private companion object { const val PATIENCE = 1500L }
}
