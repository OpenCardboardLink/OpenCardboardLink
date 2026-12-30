package org.opencardboardlink

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.net.SocketTimeoutException

/**
 * Finds the PC that was paired over the cable in the local network, and connects to it. Main thread only.
 *
 * The phone is always the one that connects, so it never listens for anyone. Call [check] about once a second.
 */
class PcWifi(private val context: Context, private val connected: (PcStream) -> Unit) {
    var state = PcAir.OFF
        private set
    var pairing: WifiPairing? = null
        private set
    /** Whether the user wants it. */
    var on = true
        set(value) { field = value; restart() }

    // Not backed up, as the key in it is only for this phone.
    private val file = AtomicFile(File(context.noBackupFilesDir, "pc-wifi"))
    private val main = Handler(Looper.getMainLooper())
    private val network = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    // Otherwise Wi-Fi sleeps between two packets, which is a tenth of a second at worst.
    @Suppress("DEPRECATION")
    private val awake = (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager)
        ?.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "OpenCardboardLink:pc")?.apply { setReferenceCounted(false) }
    private var stream: PcStream? = null
    private var trying = false
    private var pause = 0L // before the next attempt, longer each time
    private var nextAt = 0L
    private var openedAt = 0L
    private var turn = 0 // an attempt from before the last change is thrown away

    init {
        pairing = try { WifiPairing.load(String(file.readFully(), Charsets.UTF_8)) } catch (_: IOException) { null }
        restart()
    }

    /** The PC on the cable gave this. */
    fun pair(new: WifiPairing) {
        pairing = new
        save(new)
        restart()
    }

    fun forget() {
        pairing = null
        file.delete()
        restart()
    }

    /** Tries again after [PcAir.UNPAIRED] and [PcAir.REPLACED], and hangs up. */
    fun restart() {
        hangUp()
        pause = 0
        nextAt = 0
        state = if (on && pairing != null) PcAir.SEARCHING else PcAir.OFF
    }

    /** The PC ended it for a reason that connecting again would not change. */
    fun refused(why: PcAir) {
        hangUp()
        if (state != PcAir.OFF) state = why
    }

    fun close() {
        hangUp()
        state = PcAir.OFF
        pairing = null
    }

    private fun hangUp() {
        turn++
        stream?.close()
        stream = null
        stayAwake(false)
    }

    /** Whether the user looks at the PC's picture. */
    var seen = false
        set(value) { field = value; stayAwake(value && stream != null) }

    /** [wanted] is whether to look for the PC. */
    fun check(wanted: Boolean) {
        if (stream?.open == true) return
        val now = SystemClock.elapsedRealtime()
        if (stream != null) { // it was lost
            hangUp()
            state = PcAir.SEARCHING
            if (now - openedAt > STEADY) pause = 0
            waitLonger(now)
        }
        val pairing = pairing ?: return
        if (!wanted || trying || now < nextAt || state != PcAir.SEARCHING && state != PcAir.NO_NETWORK) return
        trying = true
        val mine = ++turn
        Thread({
            val places = places()
            var reached: WifiPairing? = null
            val new = if (places.isEmpty()) null else reach(pairing, places) { reached = it }
            main.post {
                trying = false
                if (mine != turn) { new?.close(); return@post }
                if (new == null) { state = if (places.isEmpty()) PcAir.NO_NETWORK else PcAir.SEARCHING; waitLonger(SystemClock.elapsedRealtime()); return@post }
                reached?.let { if (it.port != pairing.port || !it.addresses[0].contentEquals(pairing.addresses.firstOrNull())) save(it); this.pairing = it }
                stream = new
                state = PcAir.OPEN
                openedAt = SystemClock.elapsedRealtime()
                stayAwake(seen)
                connected(new)
            }
        }, "pc-wifi").start()
    }

    private fun waitLonger(now: Long) {
        pause = (pause * 2).coerceIn(FIRST_PAUSE, LAST_PAUSE)
        nextAt = now + pause
    }

    private fun save(pairing: WifiPairing) {
        try {
            val out = file.startWrite()
            try { out.write(pairing.save().toByteArray()); file.finishWrite(out) } catch (e: IOException) { file.failWrite(out); throw e }
        } catch (e: IOException) { Log.w(TAG, "The pairing was not saved", e) }
    }

    private fun stayAwake(wanted: Boolean) {
        val lock = awake ?: return
        if (lock.isHeld != wanted) if (wanted) lock.acquire() else lock.release()
    }

    // On the thread of an attempt

    /** The broadcast addresses of the local networks. Mobile data has none. */
    private fun places(): List<InetAddress> = try {
        NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().filter { it.isUp && !it.isLoopback }
            .flatMap { it.interfaceAddresses }.mapNotNull { it.broadcast }
    } catch (_: SocketException) { emptyList() }

    /** Android sends everything over mobile data if the Wi-Fi has no internet, unless told otherwise. Null if this phone is the hotspot. */
    private fun wifi(): Network? = @Suppress("DEPRECATION") network.allNetworks.firstOrNull {
        network.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
    }

    private fun reach(pairing: WifiPairing, places: List<InetAddress>, reached: (WifiPairing) -> Unit): PcStream? {
        val wifi = wifi()
        val found = try { find(pairing, places, wifi) } catch (e: IOException) { Log.i(TAG, "Not asked around: ${e.message}"); null }
        val known = pairing.addresses.map { it to pairing.port }
        for ((address, port) in listOfNotNull(found) + known.filter { found == null || !it.first.contentEquals(found.first) }) try {
            return WifiDial.connect(pairing, address, port) { wifi?.bindSocket(it) }.also { reached(pairing.reached(address, port)) }
        } catch (e: IOException) { Log.i(TAG, "Not connected: ${e.message}") }
        return null
    }

    /** Asks in all networks where the PC is. */
    private fun find(pairing: WifiPairing, places: List<InetAddress>, wifi: Network?): Pair<ByteArray, Int>? {
        DatagramSocket().use { socket ->
            wifi?.bindSocket(socket)
            socket.broadcast = true
            val question = pairing.question()
            val answer = DatagramPacket(ByteArray(64), 64)
            repeat(3) {
                for (place in places) try { socket.send(DatagramPacket(question, question.size, place, pairing.port)) }
                    catch (_: IOException) { } // that network does not allow it
                val end = System.nanoTime() + 300_000_000
                while (true) {
                    val left = ((end - System.nanoTime()) / 1_000_000).toInt()
                    if (left <= 0) break
                    socket.soTimeout = left
                    answer.length = 64
                    try { socket.receive(answer) } catch (_: SocketTimeoutException) { break }
                    val port = pairing.answer(answer.data, answer.length)
                    if (port != null && answer.address.address.size == 4) return answer.address.address to port
                }
            }
        }
        return null
    }

    private companion object {
        const val TAG = "PcWifi"
        // Milliseconds
        const val FIRST_PAUSE = 500L
        const val LAST_PAUSE = 5000L
        const val STEADY = 10_000L
    }
}
