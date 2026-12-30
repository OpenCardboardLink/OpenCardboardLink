package org.opencardboardlink

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.hardware.usb.UsbAccessory
import android.hardware.usb.UsbManager
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException

/**
 * Finds the PC client: as a USB accessory, and in debug builds also over TCP on 127.0.0.1. Main thread only.
 *
 * Android tells apps about a new accessory only by starting the activity that has a filter for it. So call [check] about once a
 * second. Before [start] that only looks. [connected] gets each new stream, and the one before is closed then.
 */
class PcUsb(private val context: Context, private val connected: (PcStream) -> Unit) {
    enum class State {
        /** No PC client on the cable. */
        NOTHING,
        /** Android is asking the user on the phone's own screen. */
        ASKING,
        /** The user said no. [retry] asks again. */
        REFUSED,
        /** Android would not open the accessory. This is tried again. */
        FAILED,
        OPEN,
    }

    var state = State.NOTHING
        private set
    /** Whether a PC client is on the cable. */
    var present = false
        private set
    /** Whether Android may ask the user now. Otherwise only a PC that was allowed before is connected. */
    var asks = false
    private val usb = context.getSystemService(Context.USB_SERVICE) as? UsbManager // null on devices without USB
    private val main = Handler(Looper.getMainLooper())
    private var stream: PcStream? = null
    private var asked: UsbAccessory? = null
    private var port: LoopbackPort? = null
    private var started = false

    private val answers = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            // Any app can send this, so what it says is not used: Android is asked instead.
            if (intent.action != PERMISSION || state != State.ASKING) return
            state = State.REFUSED
            check()
        }
    }

    fun start() {
        if (started) return
        started = true
        // Not exported from Android 13 on. The answer comes from a PendingIntent, which counts as from this app.
        if (android.os.Build.VERSION.SDK_INT >= 33) context.registerReceiver(answers, IntentFilter(PERMISSION), Context.RECEIVER_NOT_EXPORTED)
        else @Suppress("UnspecifiedRegisterReceiverFlag") context.registerReceiver(answers, IntentFilter(PERMISSION))
        if (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) port = try {
            LoopbackPort(DEBUG_PORT) { new -> main.post { if (started) use(new) else new.close() } }
        } catch (_: IOException) { null } // another app has the port
        check()
    }

    /**
     * Ends the stream too. Let [PcLink.close] say goodbye first, which closes it by itself. The accessory stays open for the
     * next [start], see [AccessoryPipe].
     */
    fun stop() {
        if (!started) return
        started = false
        context.unregisterReceiver(answers)
        port?.close()
        port = null
        stream = null
        asked = null
        state = State.NOTHING
    }

    fun retry() {
        asked = null
        check()
    }

    /** Looks for the PC and connects to it once started, unless there is a connection. */
    fun check() {
        if (stream?.open == true) return
        stream = null
        val found = try { usb?.accessoryList?.firstOrNull { it.manufacturer == MANUFACTURER && it.model == MODEL } }
            catch (_: RuntimeException) { null } // some phones without accessory mode throw here
        present = found != null
        if (!started) return
        if (found == null) {
            asked = null
            state = State.NOTHING
            return
        }
        if (usb?.hasPermission(found) != true) {
            if (asked == found || !asks) return // waiting for the answer, or it was no
            asked = found
            state = State.ASKING
            val answer = Intent(PERMISSION).setPackage(context.packageName)
            // Android adds its answer to the intent, so from Android 12 on it must say that it may be changed.
            val flags = if (android.os.Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            usb?.requestPermission(found, PendingIntent.getBroadcast(context, 0, answer, flags))
            return
        }
        val new = open(found)?.connect()
        if (new == null) state = State.FAILED else use(new)
    }

    private fun use(new: PcStream) {
        asked = null // losing the permission later is a new question
        stream?.close()
        stream = new
        state = State.OPEN
        connected(new)
    }

    private fun open(accessory: UsbAccessory): AccessoryPipe? {
        pipe?.let { if (!it.released) return it } // still open, or about to end: opening it twice is refused
        pipe = null
        val file: ParcelFileDescriptor = try { usb?.openAccessory(accessory) }
            catch (_: IllegalArgumentException) { null } // it was pulled just now
            catch (_: SecurityException) { null }
            ?: return null
        return AccessoryPipe(FileInputStream(file.fileDescriptor), FileOutputStream(file.fileDescriptor)) { file.close() }
            .also { pipe = it }
    }

    companion object {
        // As the PC client gives them, see docs/PROTOCOL.md and res/xml/pc_accessory.xml.
        private const val MANUFACTURER = "OpenCardboardLink"
        private const val MODEL = "OpenCardboardLink PC"
        private const val PERMISSION = "org.opencardboardlink.PC_PERMISSION"
        /** For `adb forward tcp:5000 tcp:5000` and `opencardboardlink --port 5000`. */
        const val DEBUG_PORT = 5000

        /** Outlives the activity, as the file cannot be closed while the PC sends nothing. Holds nothing of it. */
        private var pipe: AccessoryPipe? = null
    }
}
