package org.opencardboardlink

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException

/**
 * A connection to the PC. One thread reads and another writes. [close] may come from any thread, more than once, and ends
 * both at once.
 */
interface PcStream {
    /** Whether each read ends where one of the PC's transfers ended, as over USB. */
    val whole: Boolean
    val open: Boolean
    /** Over Wi-Fi, the key to begin with. Such a stream is good for one session. Null over a cable. */
    val login: ByteArray? get() = null
    /** Waits for up to [Ocl.READ_SIZE] bytes and returns how many came, 0 if none did in time, or -1 at the end. */
    fun read(buffer: ByteArray, offset: Int, millis: Int): Int
    /** Sends one transfer. False if the connection has ended. Waits as long as the PC takes nothing. */
    fun write(buffer: ByteArray, size: Int): Boolean
    fun close()
}

/**
 * Android's file for a USB accessory, which has two traps. A read or write that is waiting cannot be given a time limit,
 * and does not end when the file is closed. And until it has ended, the driver refuses to open the accessory again.
 *
 * So the waiting is done by two threads of this class, and [connect] gives a stream that can be closed at any time while
 * they go on waiting. The file stays open until the cable is pulled, which ends both, and the next [connect] uses it again.
 * What the PC sends meanwhile is thrown away. The threads hold nothing of a closed stream's user.
 */
class AccessoryPipe(private val input: InputStream, private val output: OutputStream, private val closeFile: () -> Unit) {
    private val lock = Object()
    private var user: User? = null
    private var dead = false
    private var running = 2
    /** Both threads have ended and the file is closed, so the accessory can be opened again. */
    @Volatile var released = false
        private set

    // Transfers that arrived: [count] of them from [head] on. The reading thread fills the one after them without the lock.
    private val slots = Array(SLOTS) { ByteArray(Ocl.READ_SIZE) }
    private val sizes = IntArray(SLOTS)
    private var head = 0
    private var count = 0

    // The transfer being sent. It has a buffer of its own because it can outlast the stream that it came from.
    private val sending = ByteArray(Ocl.MAX_TRANSFER)
    private var sendingSize = 0 // 0: nothing

    init {
        thread("pc-usb-read") { readAll() }
        thread("pc-usb-write") { writeAll() }
    }

    /** A stream over the accessory in place of the last one, or null if it is gone. */
    fun connect(): PcStream? = synchronized(lock) {
        if (dead) return null
        head = (head + count) % SLOTS
        count = 0
        User().also { user = it; lock.notifyAll() }
    }

    private fun thread(name: String, work: () -> Unit) = Thread({
        try { work() } catch (_: IOException) { } // the cable was pulled, or the PC started again
        val last = synchronized(lock) {
            dead = true
            lock.notifyAll()
            --running == 0
        }
        if (last) {
            try { closeFile() } catch (_: IOException) { }
            released = true
        }
    }, name).apply { isDaemon = true; start() }

    private fun readAll() {
        while (true) {
            val slot = synchronized(lock) {
                while (count == SLOTS - 1 && !dead) lock.wait()
                if (dead) return
                (head + count) % SLOTS
            }
            val size = input.read(slots[slot], 0, Ocl.READ_SIZE)
            if (size < 0) return
            synchronized(lock) {
                // It is still the slot after the last one, also if streams came and went meanwhile.
                if (user != null && size > 0) { sizes[slot] = size; count++; lock.notifyAll() }
            }
        }
    }

    private fun writeAll() {
        while (true) {
            synchronized(lock) {
                while (sendingSize == 0 && !dead) lock.wait()
                if (dead) return
            }
            output.write(sending, 0, sendingSize)
            synchronized(lock) { sendingSize = 0; lock.notifyAll() }
        }
    }

    private inner class User : PcStream {
        override val whole get() = true
        override val open get() = synchronized(lock) { live }
        private val live get() = user === this && !dead

        override fun read(buffer: ByteArray, offset: Int, millis: Int): Int = synchronized(lock) {
            if (count == 0 && live) waitUntil(millis) { count > 0 || !live }
            if (!live) return -1
            if (count == 0) return 0
            val size = sizes[head]
            System.arraycopy(slots[head], 0, buffer, offset, size)
            head = (head + 1) % SLOTS
            count--
            lock.notifyAll()
            size
        }

        override fun write(buffer: ByteArray, size: Int): Boolean = synchronized(lock) {
            while (sendingSize != 0 && live) lock.wait() // one of the stream before
            if (!live) return false
            System.arraycopy(buffer, 0, sending, 0, size)
            sendingSize = size
            lock.notifyAll()
            while (sendingSize != 0 && live) lock.wait()
            live
        }

        override fun close() {
            synchronized(lock) {
                if (user !== this) return
                user = null
                head = (head + count) % SLOTS
                count = 0
                lock.notifyAll()
            }
        }
    }

    private inline fun waitUntil(millis: Int, done: () -> Boolean) {
        val end = System.nanoTime() + millis * 1_000_000L
        while (!done()) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) return
            lock.wait(left)
        }
    }

    private companion object { const val SLOTS = 5 } // one of them is always being filled
}

/**
 * A connection over TCP: to this device for development, or over Wi-Fi with TLS. Then [socket] is the secure one, and [raw] the one
 * below it. Only that is closed, which ends reads and writes at once and is also allowed on the main thread.
 */
class SocketStream(private val socket: Socket, private val raw: Socket = socket, override val login: ByteArray? = null) : PcStream {
    private val input: InputStream
    private val output: OutputStream
    private var timeout = -1

    init {
        socket.tcpNoDelay = true
        input = socket.getInputStream()
        output = socket.getOutputStream()
    }

    override val whole get() = false
    override val open get() = !raw.isClosed

    override fun read(buffer: ByteArray, offset: Int, millis: Int): Int = try {
        if (timeout != millis) { socket.soTimeout = millis; timeout = millis }
        input.read(buffer, offset, Ocl.READ_SIZE)
    } catch (_: SocketTimeoutException) { 0 } catch (_: IOException) { -1 }

    override fun write(buffer: ByteArray, size: Int) = try { output.write(buffer, 0, size); true } catch (_: IOException) { false }

    override fun close() { try { raw.close() } catch (_: IOException) { } }
}

/**
 * Waits for the PC client on 127.0.0.1, so that `adb forward` and tests can stand in for USB. Any app on the phone could
 * connect, so this is only for debug builds. [opened] is called on this object's thread.
 */
class LoopbackPort(port: Int, private val opened: (PcStream) -> Unit) {
    private val server = ServerSocket()

    init {
        try {
            server.reuseAddress = true
            server.bind(InetSocketAddress(InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)), port), 1)
        } catch (e: IOException) { server.close(); throw e }
        Thread({
            try { while (true) opened(SocketStream(server.accept())) } catch (_: IOException) { } // closed
        }, "pc-loopback").apply { isDaemon = true; start() }
    }

    fun close() { try { server.close() } catch (_: IOException) { } }
}
