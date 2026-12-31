package org.opencardboardlink

import android.content.Intent
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructPollfd
import android.view.*
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs

const val PORT = 38917
const val GREETING = "H" // the app's first line
const val RETURNING = "returning" // in the intent that brings VR back after a VR app
private const val RAW_BYTES = 512 // more than the longest report of a controller
private const val PKG = "org.opencardboardlink"
private const val POPUP_SETTING = "enabled_accessibility_services"
private const val NOTICE_SETTING = "enabled_notification_listeners"

/** Runs through app_process as root (or shell): reads controllers, injects keys, launches apps. */
object Helper {
    @Volatile private var out: PrintWriter? = null
    /** [motion] is one that only gives rays, beside another that is [counted]. */
    private class Controller(val counted: Boolean, val motion: Boolean = false) { lateinit var reader: Thread }
    private val controllers = HashMap<String, Controller>() // by path; one that is taken out is closed by its reader
    private var toldCount = -1 // what the client knows, under the lock on [controllers]

    // Pointing with Nintendo controllers. All under the lock on [controllers].
    private var motionOn = false
    private val refused = HashMap<String, Long>() // raw devices without motion, and when to try again
    private val kept = HashMap<String, FileDescriptor>() // raw devices, open as long as they exist
    private val checked = HashSet<String>() // raw devices that are known to send simple reports
    private var toldNoMotion = false

    /** One VR window: a task on a virtual display of the app. */
    private class AppWindow(val display: Int, val pkg: String) {
        var task = -1
        var container: Any? = null // IActivityContainer of the task's stack (Android 6 and 7)
        var stack = 0
        var forwarder: Any? = null // IInputForwarder (Android 8.1 and 9)
        var touchStart = 0L
        var cover: Cover? = null // what lies over the app now, if anything (Android 6 and 7)
        var missing = 0 // scans in a row in which the task was gone
    }

    /** A VR app that has the phone's screen. It goes on without the client, which Android stops meanwhile. */
    private class VrApp(val home: Set<String>) { val leave = CountDownLatch(1) }
    @Volatile private var vrApp: VrApp? = null

    // Opening, closing and watching windows hold the lock on [windows]. Input only looks one up.
    private val windows: MutableMap<Int, AppWindow> = ConcurrentHashMap() // by display id
    private val launched = HashSet<String>() // packages the user opened, which closing force-stops
    private var tasksBefore = setOf<Int>()
    private val offered = HashSet<Int>() // new tasks the app was asked to make a window for
    private var inSight = true // false while the user is on the phone's own screen, where new tasks belong then
    private val moves = ArrayList<Pair<String, Long>>() // recently moved activities and when

    @JvmStatic fun main(args: Array<String>) {
        val apk = File(System.getenv("CLASSPATH") ?: "")
        val build = buildId(apk.path, apk.lastModified()) // now, before an update can replace the file
        val server = listen()
        val uidName = if (Build.VERSION.SDK_INT >= 34) "appId" else "userId" // Android 14 renamed it
        val appUid = Regex("$uidName=(\\d+)").find(sh("dumpsys package $PKG"))!!.groupValues[1].toInt()
        println("Helper ready")
        while (true) {
            val client = server.accept()
            if (uidOf(client.port) != appUid) { client.close(); continue }
            val lines = client.getInputStream().bufferedReader()
            if (!greeted(client, lines)) { client.close(); continue }
            vrApp?.let { endVrApp(it) } // the app connects only while it is on the screen
            out = PrintWriter(client.getOutputStream(), true).apply { println("V $build") } // always the first line
            synchronized(controllers) { toldCount = -1; motionOn = false }
            synchronized(windows) { inSight = true }
            val scanner = Thread { try { while (true) { scan(); Thread.sleep(2000) } } catch (e: InterruptedException) {} }
            scanner.start()
            val watcher = Thread { try { while (true) { Thread.sleep(300); watch() } } catch (e: InterruptedException) {} }
            if (Build.VERSION.SDK_INT < 26 && Process.myUid() == 0) {
                attempt("Listing tasks") { tasksBefore = runningTasks().map { it.id }.toSet() }
                watcher.start()
            }
            val enabler = Thread { attempt("Turning on popups in VR") { enableAlerts() } }
            enabler.start()
            try {
                lines.forEachLine { handle(it.split(" ")) }
            } catch (e: Exception) { println(e) }
            scanner.interrupt()
            watcher.interrupt()
            scanner.join()
            watcher.join()
            enabler.join()
            attempt("Turning off popups in VR") { disableAlerts() }
            if (vrApp == null) releaseControllers()
            out = null
            forgetWindows()
            client.close()
        }
    }

    /**
     * Whether the client's first line is the app's greeting. Web pages in the VR browser have the app's user ID too and
     * can send requests here, but those start with a line of HTTP.
     */
    private fun greeted(client: Socket, lines: BufferedReader): Boolean = try {
        client.soTimeout = 3000
        (lines.readLine() == GREETING).also { client.soTimeout = 0 }
    } catch (e: IOException) { false }

    /** Takes the port, ending a helper that is still running, such as one from before an update. */
    private fun listen(): ServerSocket {
        for (process in File("/proc").listFiles().orEmpty()) {
            val pid = process.name.toIntOrNull() ?: continue
            val command = try { File(process, "cmdline").readText() } catch (e: IOException) { continue } // it has ended
            if (pid != Process.myPid() && isHelper(command)) Process.killProcess(pid)
        }
        for (attempt in 1..20) {
            try { return ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1")) }
            catch (e: BindException) { Thread.sleep(100) } // the old one is still ending
        }
        return ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1"))
    }

    private fun uidOf(clientPort: Int): Int {
        val local = String.format(":%04X", clientPort)
        val remote = String.format(":%04X", PORT)
        for (path in listOf("/proc/net/tcp", "/proc/net/tcp6")) for (line in File(path).readLines()) {
            val f = line.trim().split(Regex("\\s+"))
            if (f.size > 7 && f[1].endsWith(local) && f[2].endsWith(remote)) return f[7].toInt()
        }
        return -1
    }

    private fun sh(command: String): String {
        val p = ProcessBuilder("sh", "-c", command).redirectErrorStream(true).start()
        return p.inputStream.bufferedReader().readText().also { p.waitFor() }
    }

    // Settings that this helper changed, so that it leaves alone what the user turned on.
    private var addedPopups = false
    private var addedNotices = false

    /** Lets the app's two services read popups and notifications, as the user could in Android's settings. */
    private fun enableAlerts() {
        if (changeList(POPUP_SETTING, "$PKG/$PKG.PopupService", true)) {
            sh("settings put secure accessibility_enabled 1")
            addedPopups = true
        }
        if (changeList(NOTICE_SETTING, "$PKG/$PKG.NoticeService", true)) addedNotices = true
    }

    /** Takes them back when VR closes. */
    private fun disableAlerts() {
        if (addedPopups) {
            changeList(POPUP_SETTING, "$PKG/$PKG.PopupService", false)
            val left = sh("settings get secure $POPUP_SETTING").trim()
            if (left.isEmpty() || left == "null") sh("settings put secure accessibility_enabled 0")
        }
        if (addedNotices) changeList(NOTICE_SETTING, "$PKG/$PKG.NoticeService", false)
        addedPopups = false
        addedNotices = false
    }

    /** Adds a service to a list in Android's settings, or removes it. False if there was nothing to change. */
    private fun changeList(setting: String, service: String, add: Boolean): Boolean {
        val list = Alerts.edit(sh("settings get secure $setting"), service, add) ?: return false
        // Since Android 8.1 that setting only mirrors a list kept elsewhere.
        val result = if (setting == NOTICE_SETTING && Build.VERSION.SDK_INT >= 27)
                sh("cmd notification ${if (add) "allow_listener" else "disallow_listener"} ${quote(service)}")
            else if (list.isEmpty()) sh("settings delete secure $setting")
            else sh("settings put secure $setting ${quote(list)}")
        check("Exception" !in result && "Error" !in result) { result.lines().first { it.isNotBlank() } }
        return true
    }

    private fun scan() {
        val info = sh("getevent -pil")
        for (pad in DualSense.parseDevices(info)) synchronized(controllers) {
            if (pad.path !in controllers) open(pad.path, vrApp == null) { dualSenseReader(pad.genericDriver) }
        }
        // Grabbed too, so that Android does not turn it into a mouse on the phone's screen.
        for (touchpad in DualSense.parseTouchpads(info)) synchronized(controllers) {
            if (touchpad !in controllers) open(touchpad, true, counted = false) { touchpadReader() }
        }
        val pads = Pad.parse(info)
        for (pad in pads) synchronized(controllers) {
            if (pad.path !in controllers) open(pad.path, vrApp == null) { PadReader(pad)::event }
        }
        scanMotion(info, pads)
        tellControllers()
    }

    /** Tells how many controllers are connected, if that has changed. */
    private fun tellControllers() = synchronized(controllers) {
        val count = controllers.values.count { it.counted }
        if (count != toldCount) { toldCount = count; out?.println("J $count") }
    }

    /** A Nintendo controller's raw HID device, and the input devices that the kernel makes of it. */
    private class RawDevice(val path: String, val folder: File, val kind: JoyCon, val hasDriver: Boolean, val events: Set<String>)

    private fun rawDevices(): List<RawDevice> = File("/sys/class/hidraw").listFiles().orEmpty().mapNotNull { folder ->
        val uevent = try { File(folder, "device/uevent").readText() } catch (e: IOException) { return@mapNotNull null }
        val kind = JoyCon.of(uevent) ?: return@mapNotNull null
        val events = File(folder, "device/input").listFiles().orEmpty().flatMap { it.list().orEmpty().toList() }
            .filter { it.startsWith("event") }.map { "/dev/input/$it" }.toSet()
        RawDevice("/dev/${folder.name}", folder, kind, JoyCon.hasDriver(uevent), events)
    }

    /**
     * Starts reading motion where it is wanted. A kernel with the hid-nintendo driver has an input device for it.
     * Otherwise it has to be switched on through the controller's raw device, and never while a VR app uses it.
     */
    private fun scanMotion(info: String, pads: List<Pad>) {
        val nintendo = pads.filter { it.name != null }
        if (nintendo.isEmpty()) return synchronized(controllers) { refused.clear(); checked.clear(); keep(emptyList()) }
        val devices = rawDevices()
        synchronized(controllers) {
            val paths = devices.map { it.path }
            refused.keys.retainAll(paths)
            refused.values.removeAll { it < SystemClock.uptimeMillis() }
            keep(devices.filter { !it.hasDriver })
            checked.retainAll(paths)
            val wanted = motionOn && vrApp == null
            // Before Android 11, Bluetooth saves power in a way that loses presses of a Joy-Con that only reports those.
            // One that reports all the time stays awake. The app ignores its motion if that is off.
            val raw = (motionOn || Build.VERSION.SDK_INT < 30) && vrApp == null
            val sensors = MotionDevice.parse(info)
            if (wanted) for (sensor in sensors) if (sensor.path !in controllers)
                open(sensor.path, exclusive = false, counted = false, motion = sensor.name) { MotionReader(sensor)::event }
            for (device in devices) {
                if (device.hasDriver || device.path in controllers) continue
                val pad = padOf(nintendo, device.kind, device.events)
                if (pad == null) { noMotion("no buttons were found for the ${device.kind.title}"); continue }
                if (!raw || device.path in refused) { if (checked.add(device.path)) simplify(device) }
                else openRaw(device, pad)
            }
            if (wanted && devices.isEmpty() && sensors.isEmpty()) noMotion("this phone gives no access to it")
        }
    }

    /**
     * Keeps raw devices open. When the last user closes one, older kernels tell Android that nobody reads the controller, and
     * Android then drops all its input, also for the buttons.
     */
    private fun keep(devices: List<RawDevice>) {
        val paths = devices.map { it.path }
        for (gone in kept.keys - paths.toSet()) kept.remove(gone)?.let { try { Os.close(it) } catch (e: ErrnoException) { println(e) } }
        for (device in devices) if (device.path !in kept)
            try { kept[device.path] = Os.open(device.path, OsConstants.O_RDWR, 0) } catch (e: ErrnoException) { println(e) } // reported when it is used
    }

    /** Says once that there is no motion. Everything else goes on as without it. */
    private fun noMotion(why: String) {
        if (toldNoMotion || !motionOn) return
        toldNoMotion = true
        report("Pointing by turning the controller is not possible: $why. Buttons and sticks still work")
    }

    private fun refuse(device: RawDevice) { refused[device.path] = SystemClock.uptimeMillis() + 30_000 }

    /** Opens a raw device, or returns null. What is opened may be another one than what was listed, so it is looked up again. */
    private fun openDevice(device: RawDevice): FileDescriptor? {
        val fd = try { Os.open(device.path, OsConstants.O_RDWR, 0) } catch (e: ErrnoException) {
            if (e.errno != OsConstants.ENOENT) { refuse(device); noMotion(e.message ?: "access was refused") }
            return null
        }
        val now = try { File(device.folder, "device/uevent").readText() } catch (e: IOException) { "" }
        if (JoyCon.of(now) == device.kind && !JoyCon.hasDriver(now)) return fd
        Os.close(fd)
        return null
    }

    private fun pollFor(input: FileDescriptor) =
        arrayOf(StructPollfd().apply { fd = input; events = OsConstants.POLLIN.toShort() })

    /** Ends the full reports that a helper which was killed left on: no buttons would arrive. */
    private fun simplify(device: RawDevice) {
        val fd = try { Os.open(device.path, OsConstants.O_RDWR, 0) } catch (e: ErrnoException) { return }
        try {
            val bytes = ByteArray(RAW_BYTES)
            if (Os.poll(pollFor(fd), 60) > 0 && JoyConLink.isFull(bytes, Os.read(fd, bytes, 0, bytes.size)) &&
                JoyCon.of(File(device.folder, "device/uevent").readText()) == device.kind) restore(fd, JoyConLink.RESTORE)
        } catch (e: ErrnoException) { println(e) } // it was disconnected
        catch (e: IOException) { println(e) }
        finally { Os.close(fd) }
    }

    private fun restore(fd: FileDescriptor, commands: List<ByteArray>) {
        for (command in commands) { Os.write(fd, command, 0, command.size); Thread.sleep(60) }
    }

    /** Reads motion from a raw device and, once that is on, the buttons too, as [pad] gets no more events then. */
    private fun openRaw(device: RawDevice, pad: Pad) {
        val fd = openDevice(device) ?: return
        val controller = Controller(counted = false, motion = true)
        controllers[device.path] = controller
        checked.remove(device.path)
        fun wanted() = synchronized(controllers) { controllers[device.path] === controller }
        fun send(line: String) { if (vrApp == null) out?.println(line) }
        controller.reader = Thread {
            val link = JoyConLink(device.kind, pad, remote = Build.VERSION.SDK_INT <= JoyConRadio.LAST)
            var told = false
            var counting = 0L // since when, or 0
            var before = 0
            var weak = false
            val poll = pollFor(fd)
            val bytes = ByteArray(RAW_BYTES)
            var problem: String? = null
            try {
                while (wanted() && link.failure == null) {
                    link.write(SystemClock.elapsedRealtimeNanos())?.let {
                        if (link.remote) out?.println(JoyConCommand.line(device.kind, it)) else Os.write(fd, it, 0, it.size)
                    }
                    if (link.ready && !told) {
                        told = true
                        counting = SystemClock.uptimeMillis()
                        before = link.reports
                        send("S ${pad.name.orEmpty().replace('_', ' ')} is ready" + if (!motionOn) "" else if (link.calibrated) ": swing it to point" else ": lay it down for a few seconds, then swing it to point")
                    }
                    if (counting != 0L && SystemClock.uptimeMillis() - counting >= 10_000) {
                        val rate = (link.reports - before) / 10
                        counting = SystemClock.uptimeMillis()
                        before = link.reports
                        // It sends about 66, a Pro Controller 120.
                        if (rate < 45 != weak) {
                            weak = !weak
                            println("${device.kind.title}: $rate reports a second")
                            send(if (weak) "S Weak connection: $rate of 66 reports a second from the ${device.kind.title}" +
                                (if (Build.VERSION.SDK_INT == 23) ". See Settings > Controllers" else "")
                                else "S ${device.kind.title}: good connection, $rate reports a second")
                        }
                    }
                    if (Os.poll(poll, 50) == 0) continue
                    link.read(bytes, Os.read(fd, bytes, 0, bytes.size), SystemClock.elapsedRealtimeNanos(), ::send)
                }
                problem = link.failure
            } catch (e: Exception) { problem = e.message ?: e.toString() }
            if (link.remote) for (command in link.end()) { out?.println(JoyConCommand.line(device.kind, command)); Thread.sleep(60) }
            else try { restore(fd, link.end()) } catch (e: Exception) { println(e) }
            try { Os.close(fd) } catch (e: ErrnoException) { println(e) }
            send("P 0 0") // what was held cannot be followed any further
            send("U")
            send("Z ${pad.name}")
            // Mostly it was disconnected, and is gone a moment later. Only one that stays has a problem.
            if (problem != null) Thread.sleep(500)
            synchronized(controllers) {
                if (controllers[device.path] === controller) controllers.remove(device.path)
                if (problem != null && device.folder.exists()) { refuse(device); noMotion("$problem (${link.received})") }
            }
        }.apply { start() }
    }

    /** Switches pointing by motion on or off. The next scan starts it. */
    private fun motion(on: Boolean) {
        val ended = synchronized(controllers) {
            motionOn = on
            refused.clear()
            if (on) emptyMap() else controllers.filter { it.value.motion }.also { controllers.keys.removeAll(it.keys) }
        }
        ended.values.forEach { it.reader.join(1000) }
    }

    private fun touchpadReader(): (Int, Int, Int) -> String? {
        val swipe = DualSense.Swipe()
        return { type, code, value -> swipe.event(type, code, value)?.let { "D $it" } }
    }

    /** Turns evdev events into the line to send, two of them separated by a line break, or null. */
    private fun dualSenseReader(genericDriver: Boolean): (Int, Int, Int) -> String? {
        val stick = intArrayOf(0, 0)
        val (rightX, rightY) = DualSense.rightStick(genericDriver)
        var pointerX = 0f
        var pointerY = 0f
        fun axis(value: Int) = (value - 127.5f) / 127.5f // sticks report 0..255
        fun turned(horizontal: Boolean, sign: Int): String {
            fun token(side: Int) = DualSense.token(DualSense.direction(horizontal, side)!!)
            return if (sign != 0) "B ${token(sign)}" else "U ${token(-1)}\nU ${token(1)}"
        }
        return read@{ type, code, value ->
            if (type == 1) {
                val button = DualSense.button(code, genericDriver)
                if (button == DualSense.Button.R2) "R $value" // release matters: it ends a touch
                else if (button == DualSense.Button.L2) "G $value" // and this one drops a window
                else if (button == null || value !in 0..1) null
                else (if (value == 1) "B " else "U ") + DualSense.token(button)
            } else if (type != 3) null
            else if (code == 16 || code == 17) turned(code == 16, value) // d-pad
            else if (code == 0 || code == 1) { // left stick: directions
                val sign = DualSense.stick(stick[code], axis(value))
                if (sign == stick[code]) return@read null
                stick[code] = sign
                turned(code == 0, sign)
            } else if (code == rightX || code == rightY) { // right stick: pointer
                val position = axis(value).let { if (abs(it) < 0.1f) 0f else it }
                if (position == if (code == rightX) pointerX else pointerY) return@read null
                if (code == rightX) pointerX = position else pointerY = position
                "P $pointerX $pointerY"
            } else null
        }
    }

    /** Gives all controllers back to Android. Waits for that, as a device can be grabbed only once. */
    private fun releaseControllers() {
        val open = synchronized(controllers) { controllers.values.toList().also { controllers.clear() } }
        open.forEach { it.reader.join(1000) }
    }

    /**
     * Reads a controller. Without [exclusive], Android and the VR app on the screen get its events too. A touchpad is
     * not [counted], as its controller already is, and neither are motion sensors, which
     * belong to the controller named [motion].
     */
    private fun open(path: String, exclusive: Boolean, counted: Boolean = true, motion: String? = null,
                     reader: () -> (Int, Int, Int) -> String?) {
        val input = try { FileInputStream(path) } catch (e: IOException) { return }
        if (exclusive) grab(input.fd)
        val controller = Controller(counted, motion != null)
        controllers[path] = controller
        val read = reader()
        fun wanted() = synchronized(controllers) { controllers[path] === controller }
        controller.reader = Thread {
            var leaving = false
            val timeSize = if (Process.is64Bit()) 16 else 8
            val bytes = ByteArray(timeSize + 8)
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
            try {
                val stream = DataInputStream(input)
                // Closing a device does not end a read that is waiting on it, and so would not release the grab.
                val poll = StructPollfd().apply { fd = input.fd; events = OsConstants.POLLIN.toShort() }
                while (wanted()) {
                    if (Os.poll(arrayOf(poll), 200) == 0) continue
                    stream.readFully(bytes)
                    val type = data.getShort(timeSize).toInt()
                    val code = data.getShort(timeSize + 2).toInt()
                    val value = data.getInt(timeSize + 4)
                    val line = read(type, code, value) ?: continue
                    val app = vrApp
                    if (app == null) out?.println(line)
                    else if (VrApps.leaves(line.substringBefore('\n'), app.home)) leaving = true
                    // Leave on the release: grabbing the controller earlier would hide that from Android.
                    else if (leaving && line.startsWith("U ")) app.leave.countDown()
                }
            } catch (e: Exception) { // it was disconnected
                synchronized(controllers) { if (controllers[path] === controller) controllers.remove(path) }
                out?.println("R 0") // a controller that drops out must not leave a touch or pointer moving
                out?.println("G 0")
                out?.println("P 0 0")
                out?.println("U")
                motion?.let { out?.println("Z $it") } // its ray ends too
                tellControllers()
            } finally { input.close() }
        }.apply { start() }
    }

    /** EVIOCGRAB, so the focused app does not also receive the raw controller events. */
    private fun grab(fd: FileDescriptor) {
        try {
            val os = Class.forName("libcore.io.Libcore").getField("os").get(null)!!
            val ioctl = os.javaClass.methods.first { it.name == "ioctlInt" }
            ioctl.isAccessible = true
            // Newer versions, from about Android 12L, take no argument and pass the address of a zero. The kernel only
            // looks at whether there is an address.
            if (ioctl.parameterTypes.size == 2) { ioctl.invoke(os, fd, 0x40044590); return }
            val arg = ioctl.parameterTypes[2].getConstructor(Int::class.javaPrimitiveType).newInstance(1)
            ioctl.invoke(os, fd, 0x40044590, arg)
        } catch (e: Exception) { report("Could not grab controller: $e") }
    }

    private fun handle(c: List<String>) {
        when (c[0]) {
            "K" -> attempt("Key") { windows[c[1].toInt()]?.let { key(it, c[2].toInt()) } }
            "T" -> attempt("Touch") { windows[c[1].toInt()]?.let { touch(it, c[2].toInt(), c[3].toFloat(), c[4].toFloat()) } }
            "I" -> attempt("Typing") { windows[c[1].toInt()]?.let { type(it, c[2].toInt()) } }
            "F" -> attempt("Focus") { windows[c[1].toInt()]?.let { if (it.cover == Cover.OPAQUE) direct(it) else focus(it) } }
            "A" -> attempt("Checking the focus") { windows[c[1].toInt()]?.let { checkFocus(it) } }
            "L" -> open(c[1].toInt()) { launch(it, c[2]) }
            "W" -> if (c[1] == "0") refuse(c[2].toInt()) else open(c[1].toInt()) { adopt(it, c[2].toInt()) }
            "O" -> attempt("Launch") { openVrApp(c[1], c[2].split(",").toSet(), c.drop(3).toSet()) }
            "C" -> attempt("Close") { close(c[1].toInt()) }
            "Z" -> motion(c[1] == "1")
            "R" -> if (c.getOrNull(1) == "?") {
                if (Process.myUid() == 0) attempt("Checking the Joy-Cons") {
                    if (JoyConPairing.needed(File(JoyConPairing.FILE).readText(Charsets.ISO_8859_1))) out?.println("K 1")
                }
            } else Thread { // the app turns Bluetooth on again when this is done
                out?.println("S " + try { repairPairings() } catch (e: Exception) { "Could not fix the Joy-Cons: $e" })
                out?.println("K")
            }.start()
            "P" -> { val file = c.drop(2).joinToString(" "); Thread { out?.println("I " + install(c[1], File(file))) }.start() } // it takes a while
            "V" -> attempt("Watching windows") { sight(c[1] == "1") }
            "M" -> sh("am start -n $PKG/.MainActivity")
            "Q" -> attempt("Close") { synchronized(windows) { windows.values.toList().forEach { stop(it) }; forgetWindows() } }
        }
    }

    /**
     * Installs an app that the user chose in the marketplace. The file is copied to where no app can write, and the copy
     * is checked, so that what is installed has this [sha256]. Returns "ok", or what Android said.
     */
    @Synchronized private fun install(sha256: String, file: File): String {
        val copy = File("/data/local/tmp/opencardboardlink-market.apk")
        return try {
            copy.delete()
            val hash = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { from -> copy.outputStream().use { to ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = from.read(buffer)
                    if (count < 0) break
                    hash.update(buffer, 0, count)
                    to.write(buffer, 0, count)
                }
            } }
            if (hex(hash) != sha256) return "the file was changed"
            copy.setReadable(true, false) // Android itself reads it
            val said = sh("pm install -r ${copy.path}")
            println(said)
            if (said.lines().any { it.trim() == "Success" }) "ok" else said.trim().replace('\n', ' ').ifEmpty { "Android did not answer" }
        } catch (e: IOException) { "${e.message}".replace('\n', ' ') } finally { copy.delete() }
    }

    /** Changes what Bluetooth, which the app has turned off, saved about Joy-Cons. Returns what to tell. */
    private fun repairPairings(): String {
        if (Process.myUid() != 0) return "Fixing the Joy-Cons needs root"
        // It saves once more while it ends, and would do so again later if something keeps it running.
        fun bluetooth() = File("/proc").listFiles().orEmpty().mapNotNull { it.name.toIntOrNull() }.filter {
            try { File("/proc/$it/cmdline").readText().substringBefore('\u0000') == "com.android.bluetooth" } catch (e: IOException) { false }
        }
        for (i in 0 until 20) { if (bluetooth().isEmpty()) break; Thread.sleep(250) }
        bluetooth().forEach { Process.killProcess(it) }
        Thread.sleep(300)
        val file = File(JoyConPairing.FILE)
        val old = file.readText(Charsets.ISO_8859_1) // keeps bytes that are no text
        val new = JoyConPairing.fixed(old) ?: return "No paired Joy-Con found: pair it, let it connect once and try again"
        if (new == old) return "The Joy-Cons were fixed already. Press a button on them to connect"
        // Written in place, so that the file keeps its owner and Bluetooth may still read it.
        fun write(text: String) = FileOutputStream(file).use { it.write(text.toByteArray(Charsets.ISO_8859_1)); it.fd.sync() }
        try { write(new); if (file.readText(Charsets.ISO_8859_1) != new) throw IOException("the change was not kept") }
        catch (e: IOException) { write(old); throw e }
        return "Joy-Cons fixed. Press a button on them to connect"
    }

    private fun attempt(what: String, run: () -> Unit) {
        try { run() } catch (e: InterruptedException) { throw e } // the watcher was told to stop
        catch (e: Exception) { report("$what failed: ${e.cause ?: e}") }
    }

    private var reported = ""
    private var reportedAt = 0L

    /** Shows a problem in VR: nobody sees the output of a helper started as root. One that repeats is shown rarely. */
    @Synchronized private fun report(problem: String) {
        println(problem)
        val now = SystemClock.uptimeMillis()
        if (problem == reported && now - reportedAt < 10_000) return
        reported = problem
        reportedAt = now
        out?.println("S " + problem.replace('\n', ' '))
    }

    /** Fills a display. Reports what happened, and that the window is open, or closed if that failed. */
    private fun open(display: Int, fill: (Int) -> String) {
        val status = synchronized(windows) {
            try { fill(display) } catch (e: Exception) { windows.remove(display); "Launch failed: ${e.cause ?: e}" }
        }
        out?.println("S $status")
        if (windows.containsKey(display)) out?.println("Y $display")
        else { out?.println("X $display"); showVr() }
    }

    /**
     * Opens an app that draws its own VR on the phone's screen, and brings VR back when it ends. App windows are
     * closed first.
     *
     * @param homes the launchers: one of them in front means that the phone's Home was pressed or the app ended
     * @param buttons controller buttons that the user made Home
     */
    private fun openVrApp(component: String, homes: Set<String>, buttons: Set<String>) {
        synchronized(windows) { windows.values.toList().forEach { stop(it) }; forgetWindows() }
        val app = VrApp(buttons)
        vrApp = app
        releaseControllers() // the scan opens them again, shared with the app
        // As the launcher does it, so an app that still runs continues.
        val result = sh("am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
            "-f 0x10200000 -n ${quote(component)}") // NEW_TASK | RESET_TASK_IF_NEEDED
        if ("Error" in result || "Exception" in result) {
            endVrApp(app)
            out?.println("E")
            return report("Launch failed: " + result.lines().last { it.isNotBlank() })
        }
        Thread { follow(app, VrApps.Watch(PKG, homes)) }.start()
    }

    private fun follow(app: VrApp, watch: VrApps.Watch) {
        val start = SystemClock.uptimeMillis()
        var scanned = 0L
        while (vrApp === app) {
            val now = SystemClock.uptimeMillis()
            if (scanned == 0L || now - scanned > 5000) { scan(); scanned = now } // also finds those connected later
            val pressed = app.leave.await(500, TimeUnit.MILLISECONDS)
            val front = try { frontPackage() } catch (e: Exception) { report("Watching the app failed: ${e.cause ?: e}"); null }
            if (!pressed && !watch.ended(front, SystemClock.uptimeMillis() - start)) continue
            if (endVrApp(app)) sh("am start -n $PKG/.MainActivity --ez $RETURNING true")
        }
    }

    /** Takes the controllers back for VR. False if that was done before. */
    private fun endVrApp(app: VrApp): Boolean {
        synchronized(this) { if (vrApp !== app) return false; vrApp = null }
        releaseControllers() // the scan opens them again for VR alone
        return true
    }

    /** The app in front on the phone's screen. */
    private fun frontPackage(): String? {
        val manager = if (Build.VERSION.SDK_INT < 29) activityManager
            else Class.forName("android.app.ActivityTaskManager").getMethod("getService").invoke(null)!!
        val type = Class.forName(if (Build.VERSION.SDK_INT < 29) "android.app.IActivityManager" else "android.app.IActivityTaskManager")
        val method = type.methods.first { it.name == "getTasks" }
        // The other parameters differ by version: flags, filters and a display, for which 0 is the phone's screen.
        val args = method.parameterTypes.mapIndexed { i, kind ->
            if (i == 0) 1 else if (kind == Boolean::class.javaPrimitiveType) false else 0
        }
        val task = (method.invoke(manager, *args.toTypedArray()) as List<*>).firstOrNull()
        return (task as android.app.ActivityManager.RunningTaskInfo?)?.baseActivity?.packageName
    }

    private fun forgetWindows() = synchronized(windows) {
        windows.values.forEach { uncover(it) }
        windows.clear()
        launched.clear()
        offered.clear()
        moves.clear()
    }

    private fun quote(text: String) = "'" + text.replace("'", "'\\''") + "'"

    /** Closes a window's app, and brings VR back to the phone's screen after the last one. */
    private fun close(display: Int) = synchronized(windows) {
        windows.remove(display)?.let { stop(it) }
        showVr()
    }

    private fun showVr() { if (windows.isEmpty() && inSight) sh("am start -n $PKG/.MainActivity") }

    /** Ends the window's task. The app itself is stopped only if the user opened it and no other window needs it. */
    private fun stop(window: AppWindow) {
        uncover(window)
        val shared = windows.values.any { it !== window && it.pkg == window.pkg }
        if (!shared && launched.remove(window.pkg)) sh("am force-stop ${quote(window.pkg)}")
        else if (window.task >= 0) call("removeTask", window.task)
    }

    private val activityManager by lazy { Class.forName("android.app.ActivityManagerNative").getMethod("getDefault").invoke(null)!! }

    /** Calls a method of the hidden activity manager interface (Android 6 and 7). */
    private fun call(name: String, vararg args: Any?): Any? =
        Class.forName("android.app.IActivityManager").methods.first { it.name == name }.invoke(activityManager, *args)

    private fun runningTasks() = (call("getTasks", 100, 0) as List<*>)
        .map { it as android.app.ActivityManager.RunningTaskInfo }.filter { it.baseActivity != null }

    /** Task ids by stack id, each from bottom to top. */
    private fun stackTasks() = (call("getAllStackInfos") as List<*>).associate {
        val type = it!!.javaClass
        type.getField("stackId").getInt(it) to (type.getField("taskIds").get(it) as IntArray).toList()
    }

    private fun launch(display: Int, component: String): String {
        val pkg = component.substringBefore('/')
        val quoted = quote(component)
        sh("am force-stop ${quote(pkg)}") // a running task would otherwise stay on the phone screen
        val window = AppWindow(display, pkg)
        if (Build.VERSION.SDK_INT >= 26) {
            val result = sh("am start --display $display -n $quoted").lines().last { it.isNotBlank() }
            if ("Error" !in result && "Exception" !in result) { windows[display] = window; launched.add(pkg) }
            return result
        }
        if (Process.myUid() != 0) return "Root is required to launch apps before Android 8"
        createStack(window)
        sh("am start -n $quoted")
        for (attempt in 1..20) {
            Thread.sleep(250)
            val task = runningTasks().firstOrNull { it.baseActivity!!.packageName == pkg } ?: continue
            window.task = task.id
            call("moveTaskToStack", task.id, window.stack, true)
            // An activity keeps the display it was created on, so one created before the move draws on the
            // phone's screen. Restarting the task recreates it on the app's display.
            sh("am start -n $quoted -f 0x10008000") // NEW_TASK | CLEAR_TASK
            windows[display] = window
            launched.add(pkg)
            focus(window)
            return "Opened $pkg"
        }
        return "App did not start"
    }

    private fun createStack(window: AppWindow) {
        val created = checkNotNull(call("createStackOnDisplay", window.display)) { "No stack on that display" }
        window.container = created
        window.stack = Class.forName("android.app.IActivityContainer").getMethod("getStackId").invoke(created) as Int
    }

    /** Before Android 8 keys go to the focused stack, whatever their display. */
    private fun focus(window: AppWindow) {
        if (Build.VERSION.SDK_INT < 26) call("setFocusedStack", window.stack)
    }

    /**
     * Makes keys reach a window. Before Android 10 there is one focused window for all displays, and the lowest
     * display with a window that takes keys has it, whatever [focus] asked for. So before Android 8, windows on
     * lower displays get a cover. Called before every key, because an app can put itself above its cover.
     */
    private fun direct(window: AppWindow) = synchronized(windows) {
        if (Build.VERSION.SDK_INT >= 26) return@synchronized
        val wanted = Tasks.covers(windows.keys, window.display)
        var changed = false
        if (wanted.isNotEmpty() || windows.values.any { it.cover != null }) {
            val running = runningTasks().associate { it.id to it.baseActivity!!.className }
            val stacks = stackTasks()
            for (other in windows.values) {
                val want = wanted[other.display]
                val top = stacks[other.stack].orEmpty().lastOrNull { it in running }
                if (other.cover == want && (want == null || running[top] == want.activity)) continue
                uncover(other)
                if (want != null) cover(other, want)
                changed = true
            }
        }
        // The app that Android calls focused must be the clear cover, if there is one.
        focus(windows.values.firstOrNull { it.cover == Cover.CLEAR } ?: window)
        if (changed) Thread.sleep(300) // the focused window changes a little later
    }

    private fun cover(window: AppWindow, cover: Cover) {
        val container = window.container ?: return
        val intent = Intent().setClassName(PKG, cover.activity)
        val result = Class.forName("android.app.IActivityContainer").getMethod("startActivity", Intent::class.java)
            .invoke(container, intent) as Int
        check(result >= 0) { "Android refused the cover ($result)" }
        window.cover = cover
    }

    /** Takes the cover off a window. Left behind, it could end up on the phone's screen. */
    private fun uncover(window: AppWindow) {
        if (window.cover == null) return
        window.cover = null
        attempt("Uncovering a window") {
            val tasks = stackTasks()[window.stack].orEmpty()
            val names = Cover.values().map { it.activity }
            runningTasks().filter { it.id in tasks && it.baseActivity!!.className in names }.forEach { call("removeTask", it.id) }
        }
    }

    /** Points the keys at a window, and warns if that did not work. */
    private fun checkFocus(window: AppWindow) {
        direct(window)
        if (Build.VERSION.SDK_INT >= 29) return
        var focused: String? = null
        for (attempt in 1..4) {
            Thread.sleep(200) // the focus may still be moving here
            focused = Tasks.focusedPackage(sh("dumpsys window windows"))
            if (focused == window.pkg) return
        }
        out?.println("S " + when (focused) {
            null -> "No app is taking keys yet: select a text field"
            PKG -> "VR itself is taking the keys: typing may not work"
            else -> "Typing may go to $focused instead: close it first"
        })
    }

    /**
     * Before Android 8 every new task opens on the phone's screen, over VR, even when an app on another
     * display starts it. Asks for a window for each, and reports windows whose app is gone. This also runs while no
     * window is open, for calls, alarms and what notifications open.
     */
    private fun watch() = attempt("Watching windows") {
        synchronized(windows) {
            if (vrApp != null) return@synchronized // it is meant to cover VR
            val running = runningTasks().associate { it.id to it.baseActivity!!.packageName }
            val stacks = stackTasks()
            for (window in windows.values) window.missing = if (window.task in running) 0 else window.missing + 1
            offered.retainAll(running.keys)
            val known = windows.values.map { it.task }.toSet() + offered
            for (task in Tasks.wanted(running, stacks, known, tasksBefore, PKG)) {
                val pkg = running.getValue(task)
                // A start screen that opened the real one and closed: keep using its window.
                val old = windows.values.firstOrNull { it.missing > 0 && it.pkg == pkg }
                if (old != null) attempt("Moving a window") { out?.println("S " + adopt(old.display, task)) }
                else if (inSight) { offered.add(task); out?.println("N $task $pkg") }
            }
            for (window in windows.values.filter { it.missing > 1 }) {
                uncover(window)
                windows.remove(window.display)
                out?.println("X ${window.display}")
                showVr()
            }
        }
    }

    /** VR went out of sight, such as by the phone's Home, or came back. */
    private fun sight(now: Boolean) = synchronized(windows) {
        if (now == inSight) return@synchronized
        inSight = now
        if (Build.VERSION.SDK_INT >= 26 || Process.myUid() != 0) return@synchronized
        // What was opened on the phone's own screen meanwhile stays there, unless it covers VR later.
        if (now) tasksBefore = tasksBefore + runningTasks().map { it.id }
        else offered.clear() // the app makes no windows for those now
    }

    /** Moves a task from the phone's screen to a display. */
    private fun adopt(display: Int, id: Int): String {
        fun find() = runningTasks().firstOrNull { it.id == id }
        var task = find() ?: return "The new window closed again"
        // A task whose first activity has not started yet would be removed by the restart below.
        for (attempt in 1..20) {
            if (task.numRunning > 0) break
            Thread.sleep(100)
            task = find() ?: return "The new window closed again"
        }
        val base = task.baseActivity!!
        val now = SystemClock.uptimeMillis()
        moves.removeAll { now - it.second > 10_000 }
        if (moves.count { it.first == base.flattenToString() } >= 3) { // it opens a new task each time it starts
            offered.remove(id)
            call("removeTask", id)
            return "${base.packageName} cannot open in a window"
        }
        moves.add(base.flattenToString() to now)
        val window = AppWindow(display, base.packageName)
        window.task = id
        windows[display]?.let { uncover(it) }
        createStack(window)
        val intent = baseIntent(id) ?: Intent().setComponent(base)
        call("moveTaskToStack", id, window.stack, true)
        // As in launch: recreate it on its display. Android looks for the task on the newest display first,
        // so this finds the moved one even if the app has other windows.
        val drop = Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_TASK_ON_HOME or
            Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED or Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY
        intent.flags = (intent.flags and drop.inv()) or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
        try { start(intent) } catch (e: Exception) { call("removeTask", id); throw e }
        windows[display] = window
        offered.remove(id)
        focus(window)
        return "Opened a new window"
    }

    /** What the task was started with, such as the page to show. */
    private fun baseIntent(id: Int): Intent? {
        val result = call("getRecentTasks", 100, 1 /* RECENT_WITH_EXCLUDED */, 0)!!
        val list = result as? List<*> ?: result.javaClass.getMethod("getList").invoke(result) as List<*> // Android 7
        return list.map { it as android.app.ActivityManager.RecentTaskInfo }.firstOrNull { it.persistentId == id }?.baseIntent
    }

    private fun start(intent: Intent) {
        val method = Class.forName("android.app.IActivityManager").methods.first { it.name == "startActivity" }
        val at = method.parameterTypes.indexOf(Intent::class.java)
        val args = method.parameterTypes.mapIndexed { i, type ->
            when {
                i == at -> intent
                i == at + 1 -> intent.type
                type == Int::class.javaPrimitiveType -> 0
                else -> null
            }
        }
        val result = method.invoke(activityManager, *args.toTypedArray()) as Int
        check(result >= 0) { "Android refused to start it ($result)" }
    }

    /** The app has no room for this task. Left alone, it would cover VR. */
    private fun refuse(id: Int) = attempt("Close") {
        synchronized(windows) { offered.remove(id); call("removeTask", id) }
    }

    private fun key(window: AppWindow, code: Int) {
        direct(window)
        val time = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            send(window, KeyEvent(time, time, action, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD))
        }
    }

    private val characters by lazy { KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD) }

    /** Types a character as the keys that make it, Shift included. Only ASCII is sure to have such keys. */
    private fun type(window: AppWindow, character: Int) {
        if (character !in 32..126) return
        val events = characters.getEvents(charArrayOf(character.toChar()))
            ?: return report("This phone has no key for ${character.toChar()}")
        direct(window)
        for (event in events) {
            event.source = InputDevice.SOURCE_KEYBOARD
            send(window, event)
        }
    }

    private fun send(window: AppWindow, event: KeyEvent) {
        try { target(event, window.display) } catch (e: Exception) { report("Could not target display: $e") }
        // Before Android 8 the app's container delivers to its own display.
        if (Build.VERSION.SDK_INT < 26) injectIntoContainer(window, event) else inject(event)
    }

    private fun injectIntoContainer(window: AppWindow, event: InputEvent) {
        val target = window.container ?: return // never fall back to the phone's own screen
        Class.forName("android.app.IActivityContainer").getMethod("injectEvent", InputEvent::class.java)
            .invoke(target, event)
    }

    /** Touches the window's display. */
    private fun touch(window: AppWindow, action: Int, x: Float, y: Float) {
        if (Build.VERSION.SDK_INT == 26) return
        val time = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) window.touchStart = time
        val event = MotionEvent.obtain(window.touchStart, time, action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            target(event, window.display)
            if (Build.VERSION.SDK_INT >= 29) inject(event)
            else if (Build.VERSION.SDK_INT < 26) injectIntoContainer(window, event)
            else {
                val forwarder = window.forwarder ?: createForwarder(window.display).also { window.forwarder = it }
                Class.forName("android.app.IInputForwarder").getMethod("forwardEvent", InputEvent::class.java)
                    .invoke(forwarder, event)
            }
        } finally { event.recycle() }
    }

    /**
     * Names the display on the event itself. Android 10+ needs this, and so does Samsung's Android 6,
     * which ignores the display given at injection. Older stock Android has no such method.
     */
    private fun target(event: InputEvent, display: Int) {
        val set = try { event.javaClass.getMethod("setDisplayId", Int::class.javaPrimitiveType) }
        catch (e: NoSuchMethodException) { if (Build.VERSION.SDK_INT >= 29) throw e else return }
        set.invoke(event, display)
    }

    /** From Android 14 on, InputManager itself works only inside an app, which the helper is not. */
    private fun inputManager(): Any = Class.forName(
        if (Build.VERSION.SDK_INT >= 34) "android.hardware.input.InputManagerGlobal" else "android.hardware.input.InputManager")
        .getMethod("getInstance").invoke(null)!!

    private fun createForwarder(display: Int): Any = inputManager().let {
        it.javaClass.getMethod("createInputForwarder", Int::class.javaPrimitiveType).invoke(it, display)!!
    }

    private fun inject(event: InputEvent) {
        val manager = inputManager()
        manager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            .invoke(manager, event, 0)
    }
}
