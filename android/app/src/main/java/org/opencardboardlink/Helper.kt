package org.opencardboardlink

import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.view.*
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs

const val PORT = 38917
private const val PKG = "org.opencardboardlink"

/** Runs through app_process as root (or shell): reads Joy-Cons and DualSense, injects keys, launches apps. */
object Helper {
    @Volatile private var out: PrintWriter? = null
    private val grabbed = HashMap<String, FileInputStream>()
    @Volatile private var appDisplay = 0
    private var touchStart = 0L
    private var forwarder: Pair<Int, Any>? = null // display id, IInputForwarder (Android 8.1 and 9)
    private var container: Any? = null // IActivityContainer of the app's stack (Android 6 and 7)
    private var appPackage: String? = null

    @JvmStatic fun main(args: Array<String>) {
        val server = ServerSocket(PORT, 4, InetAddress.getByName("127.0.0.1"))
        val appUid = Regex("userId=(\\d+)").find(sh("dumpsys package $PKG"))!!.groupValues[1].toInt()
        println("Helper ready")
        while (true) {
            val client = server.accept()
            if (uidOf(client.port) != appUid) { client.close(); continue }
            out = PrintWriter(client.getOutputStream(), true)
            val scanner = Thread { try { while (true) { scan(); Thread.sleep(2000) } } catch (e: InterruptedException) {} }
            scanner.start()
            try {
                client.getInputStream().bufferedReader().forEachLine { handle(it.split(" ")) }
            } catch (e: Exception) { println(e) }
            scanner.interrupt()
            scanner.join()
            synchronized(grabbed) { grabbed.values.forEach { it.close() }; grabbed.clear() } // releases the grab
            out = null
            appDisplay = 0
            container = null
            client.close()
        }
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

    private fun scan() {
        val info = sh("getevent -pil")
        for (pad in DualSense.parseDevices(info)) synchronized(grabbed) {
            if (pad.path !in grabbed) open(pad.path) { dualSenseReader(pad.genericDriver) }
        }
        // Grabbed too, so that Android does not turn it into a mouse on the phone's screen.
        for (touchpad in DualSense.parseTouchpads(info)) synchronized(grabbed) {
            if (touchpad !in grabbed) open(touchpad) { touchpadReader() }
        }
        for (pad in Sticks.parseDevices(info)) synchronized(grabbed) {
            if (pad.path !in grabbed) open(pad.path) { joyConReader(pad.name, pad.analog) }
        }
    }

    /** Turns evdev events into the line to send, or null. */
    private fun joyConReader(name: String, analog: Boolean): (Int, Int, Int) -> String? {
        val sticks = HashMap<Int, Int>() // axis to -1, 0 or 1
        return read@{ type, code, value ->
            val stick = analog && type == 3 && code in Sticks.AXES
            val state = if (stick) DualSense.stick(sticks[code] ?: 0, value / Sticks.RANGE) else value
            if (stick && sticks.put(code, state) ?: 0 == state) return@read null
            val button = type == 1 && value in 0..1
            val direction = stick || (type == 3 && (code == 16 || code == 17))
            if (!button && !direction) null
            else if (state == 0) "U"
            else "B ${name.replace(' ', '_')}:$type:$code:$state"
        }
    }

    private fun touchpadReader(): (Int, Int, Int) -> String? {
        val swipe = DualSense.Swipe()
        return { type, code, value -> swipe.event(type, code, value)?.let { "D $it" } }
    }

    private fun dualSenseReader(genericDriver: Boolean): (Int, Int, Int) -> String? {
        val stick = intArrayOf(0, 0)
        val (rightX, rightY) = DualSense.rightStick(genericDriver)
        var pointerX = 0f
        var pointerY = 0f
        fun axis(value: Int) = (value - 127.5f) / 127.5f // sticks report 0..255
        fun press(button: DualSense.Button?) = button?.let { "B ${DualSense.token(it)}" }
        return read@{ type, code, value ->
            if (type == 1) {
                val button = DualSense.button(code, genericDriver)
                if (button == DualSense.Button.R2) "R $value" // release matters: it ends a touch
                else if (value == 1) press(button) else if (value == 0) "U" else null
            } else if (type != 3) null
            else if (code == 16 || code == 17) press(DualSense.direction(code == 16, value)) ?: "U" // d-pad
            else if (code == 0 || code == 1) { // left stick: directions
                val sign = DualSense.stick(stick[code], axis(value))
                if (sign == stick[code]) return@read null
                stick[code] = sign
                press(DualSense.direction(code == 0, sign)) ?: "U"
            } else if (code == rightX || code == rightY) { // right stick: pointer
                val position = axis(value).let { if (abs(it) < 0.1f) 0f else it }
                if (position == if (code == rightX) pointerX else pointerY) return@read null
                if (code == rightX) pointerX = position else pointerY = position
                "P $pointerX $pointerY"
            } else null
        }
    }

    private fun open(path: String, reader: () -> (Int, Int, Int) -> String?) {
        val input = try { FileInputStream(path) } catch (e: IOException) { return }
        grab(input.fd)
        grabbed[path] = input
        val read = reader()
        Thread {
            val timeSize = if (Process.is64Bit()) 16 else 8
            val bytes = ByteArray(timeSize + 8)
            val data = ByteBuffer.wrap(bytes).order(ByteOrder.nativeOrder())
            try {
                val stream = DataInputStream(input)
                while (true) {
                    stream.readFully(bytes)
                    val type = data.getShort(timeSize).toInt()
                    val code = data.getShort(timeSize + 2).toInt()
                    val value = data.getInt(timeSize + 4)
                    read(type, code, value)?.let { out?.println(it) }
                }
            } catch (e: IOException) {
                synchronized(grabbed) { if (grabbed[path] === input) grabbed.remove(path) }
                out?.println("R 0") // a controller that drops out must not leave a touch or pointer moving
                out?.println("P 0 0")
                out?.println("U")
            }
        }.start()
    }

    /** EVIOCGRAB, so the focused app does not also receive the raw controller events. */
    private fun grab(fd: FileDescriptor) {
        try {
            val os = Class.forName("libcore.io.Libcore").getField("os").get(null)!!
            val ioctl = os.javaClass.methods.first { it.name == "ioctlInt" }
            ioctl.isAccessible = true
            val arg = ioctl.parameterTypes[2].getConstructor(Int::class.javaPrimitiveType).newInstance(1)
            ioctl.invoke(os, fd, 0x40044590, arg)
        } catch (e: Exception) { println("Could not grab controller: $e") }
    }

    private fun handle(c: List<String>) {
        when (c[0]) {
            "K" -> try { key(c[1].toInt()) } catch (e: Exception) { println("Key failed: ${e.cause ?: e}") }
            "T" -> try { touch(c[1].toInt(), c[2].toFloat(), c[3].toFloat()) } catch (e: Exception) { println("Touch failed: ${e.cause ?: e}") }
            "H" -> closeApp()
            "L" -> {
                appDisplay = c[1].toInt()
                out?.println("S " + try { launch(appDisplay, c[2]) } catch (e: Exception) { "Launch failed: ${e.cause ?: e}" })
            }
        }
    }

    /** Home: kills the app and brings the VR menu back. */
    private fun closeApp() {
        appDisplay = 0
        container = null
        appPackage?.let { sh("am force-stop '$it'") }
        appPackage = null
        sh("am start -n $PKG/.MainActivity")
    }

    private fun launch(display: Int, component: String): String {
        val pkg = component.substringBefore('/')
        appPackage = pkg
        container = null
        val quoted = "'" + component + "'"
        sh("am force-stop $pkg") // a running task would otherwise stay on the phone screen
        if (Build.VERSION.SDK_INT >= 26) return sh("am start --display $display -n $quoted").lines().last { it.isNotBlank() }
        if (Process.myUid() != 0) return "Root is required to launch apps before Android 8"
        val am = Class.forName("android.app.ActivityManagerNative").getMethod("getDefault").invoke(null)!!
        fun call(name: String) = Class.forName("android.app.IActivityManager").methods.first { it.name == name }
        val created = call("createStackOnDisplay").invoke(am, display) ?: return "No stack on that display"
        container = created
        val stack = Class.forName("android.app.IActivityContainer").getMethod("getStackId").invoke(created) as Int
        sh("am start -n $quoted")
        for (attempt in 1..20) {
            Thread.sleep(250)
            val tasks = call("getTasks").invoke(am, 50, 0) as List<*>
            val task = tasks.map { it as android.app.ActivityManager.RunningTaskInfo }
                .firstOrNull { it.baseActivity?.packageName == pkg } ?: continue
            call("moveTaskToStack").invoke(am, task.id, stack, true)
            // An activity keeps the display it was created on, so one created before the move draws on the
            // phone's screen. Restarting the task recreates it on the app's display.
            sh("am start -n $quoted -f 0x10008000") // NEW_TASK | CLEAR_TASK
            call("setFocusedStack").invoke(am, stack)
            return "Opened $pkg"
        }
        return "App did not start"
    }

    private fun key(code: Int) {
        val time = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val event = KeyEvent(time, time, action, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            if (appDisplay != 0) try { target(event) }
            catch (e: Exception) { println("Could not target display: $e") }
            // Before Android 8 the app's container delivers to its own display.
            if (Build.VERSION.SDK_INT < 26 && container != null) injectIntoContainer(event) else inject(event)
        }
    }

    private fun injectIntoContainer(event: InputEvent) {
        val target = container ?: return // never fall back to the phone's own screen
        Class.forName("android.app.IActivityContainer").getMethod("injectEvent", InputEvent::class.java)
            .invoke(target, event)
    }

    /** Touches the app's display. Never injects without a target, which would touch the phone's own screen. */
    private fun touch(action: Int, x: Float, y: Float) {
        val display = appDisplay
        if (display == 0 || Build.VERSION.SDK_INT == 26) return
        val time = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) touchStart = time
        val event = MotionEvent.obtain(touchStart, time, action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try {
            target(event)
            if (Build.VERSION.SDK_INT >= 29) inject(event)
            else if (Build.VERSION.SDK_INT < 26) injectIntoContainer(event)
            else {
                val current = forwarder?.takeIf { it.first == display }
                    ?: (display to createForwarder(display)).also { forwarder = it }
                Class.forName("android.app.IInputForwarder").getMethod("forwardEvent", InputEvent::class.java)
                    .invoke(current.second, event)
            }
        } finally { event.recycle() }
    }

    /**
     * Names the app's display on the event itself. Android 10+ needs this, and so does Samsung's Android 6,
     * which ignores the display given at injection. Older stock Android has no such method.
     */
    private fun target(event: InputEvent) {
        val set = try { event.javaClass.getMethod("setDisplayId", Int::class.javaPrimitiveType) }
        catch (e: NoSuchMethodException) { if (Build.VERSION.SDK_INT >= 29) throw e else return }
        set.invoke(event, appDisplay)
    }

    private fun inputManager(): Any =
        Class.forName("android.hardware.input.InputManager").getMethod("getInstance").invoke(null)!!

    private fun createForwarder(display: Int): Any = inputManager().let {
        it.javaClass.getMethod("createInputForwarder", Int::class.javaPrimitiveType).invoke(it, display)!!
    }

    private fun inject(event: InputEvent) {
        val manager = inputManager()
        manager.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            .invoke(manager, event, 0)
    }
}
