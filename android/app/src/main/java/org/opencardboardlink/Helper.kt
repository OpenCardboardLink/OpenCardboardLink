package org.opencardboardlink

import android.content.Intent
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.view.*
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

const val PORT = 38917
private const val PKG = "org.opencardboardlink"

/** Runs through app_process as root (or shell): reads Joy-Cons and DualSense, injects keys, launches apps. */
object Helper {
    @Volatile private var out: PrintWriter? = null
    private val grabbed = HashMap<String, FileInputStream>()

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

    // Opening, closing and watching windows hold the lock on [windows]. Input only looks one up.
    private val windows = ConcurrentHashMap<Int, AppWindow>() // by display id
    private val launched = HashSet<String>() // packages the user opened, which closing force-stops
    private var tasksBefore = setOf<Int>()
    private val offered = HashSet<Int>() // new tasks the app was asked to make a window for
    private val moves = ArrayList<Pair<String, Long>>() // recently moved activities and when

    @JvmStatic fun main(args: Array<String>) {
        val apk = File(System.getenv("CLASSPATH") ?: "")
        val build = buildId(apk.path, apk.lastModified()) // now, before an update can replace the file
        val server = listen()
        val appUid = Regex("userId=(\\d+)").find(sh("dumpsys package $PKG"))!!.groupValues[1].toInt()
        println("Helper ready")
        while (true) {
            val client = server.accept()
            if (uidOf(client.port) != appUid) { client.close(); continue }
            out = PrintWriter(client.getOutputStream(), true).apply { println("V $build") } // always the first line
            val scanner = Thread { try { while (true) { scan(); Thread.sleep(2000) } } catch (e: InterruptedException) {} }
            scanner.start()
            val watcher = Thread { try { while (true) { Thread.sleep(300); watch() } } catch (e: InterruptedException) {} }
            if (Build.VERSION.SDK_INT < 26 && Process.myUid() == 0) watcher.start()
            try {
                client.getInputStream().bufferedReader().forEachLine { handle(it.split(" ")) }
            } catch (e: Exception) { println(e) }
            scanner.interrupt()
            watcher.interrupt()
            scanner.join()
            watcher.join()
            synchronized(grabbed) { grabbed.values.forEach { it.close() }; grabbed.clear() } // releases the grab
            out = null
            forgetWindows()
            client.close()
        }
    }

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
                else if (button == DualSense.Button.L2) "G $value" // and this one drops a window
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
                out?.println("G 0")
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
            "C" -> attempt("Close") { close(c[1].toInt()) }
            "Q" -> attempt("Close") { synchronized(windows) { windows.values.toList().forEach { stop(it) }; forgetWindows() } }
        }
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

    /** Fills a display. Reports what happened, and that the window is closed if that failed. */
    private fun open(display: Int, fill: (Int) -> String) {
        val status = synchronized(windows) {
            try { fill(display) } catch (e: Exception) { windows.remove(display); "Launch failed: ${e.cause ?: e}" }
        }
        out?.println("S $status")
        if (!windows.containsKey(display)) { out?.println("X $display"); showVr() }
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

    private fun showVr() { if (windows.isEmpty()) sh("am start -n $PKG/.MainActivity") }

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
        if (windows.isEmpty()) tasksBefore = runningTasks().map { it.id }.toSet()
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
     * display starts it. Asks for a window for each, and reports windows whose app is gone.
     */
    private fun watch() = attempt("Watching windows") {
        synchronized(windows) {
            if (windows.isEmpty()) return@synchronized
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
                else { offered.add(task); out?.println("N $task $pkg") }
            }
            for (window in windows.values.filter { it.missing > 1 }) {
                uncover(window)
                windows.remove(window.display)
                out?.println("X ${window.display}")
                showVr()
            }
        }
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
