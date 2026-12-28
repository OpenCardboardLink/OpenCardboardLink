package org.opencardboardlink

import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.view.*
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

const val PORT = 38917
private const val PKG = "org.opencardboardlink"

/** Runs through app_process as root (or shell): reads Joy-Cons, injects keys, launches apps. */
object Helper {
    @Volatile private var out: PrintWriter? = null
    private val grabbed = HashMap<String, FileInputStream>()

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
        var path = ""
        for (line in sh("getevent -pl").lines()) {
            if (line.startsWith("add device")) path = line.substringAfter(": ").trim()
            val name = line.trim().removePrefix("name:").trim().trim('"')
            if (line.trim().startsWith("name:") && (name.contains("Joy-Con") || name.contains("Pro Controller"))) {
                synchronized(grabbed) { if (path !in grabbed) open(path, name) }
            }
        }
    }

    private fun open(path: String, name: String) {
        val input = try { FileInputStream(path) } catch (e: IOException) { return }
        grab(input.fd)
        grabbed[path] = input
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
                    val pressed = (type == 1 && value == 1) || (type == 3 && (code == 16 || code == 17) && value != 0)
                    if (pressed) out?.println("B ${name.replace(' ', '_')}:$type:$code:$value")
                }
            } catch (e: IOException) {
                synchronized(grabbed) { if (grabbed[path] === input) grabbed.remove(path) }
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
            "K" -> key(c[1].toInt())
            "H" -> sh("am start -n $PKG/.MainActivity")
            "L" -> out?.println("S " + try { launch(c[1].toInt(), c[2]) } catch (e: Exception) { "Launch failed: ${e.cause ?: e}" })
        }
    }

    private fun launch(display: Int, component: String): String {
        val pkg = component.substringBefore('/')
        val quoted = "'" + component + "'"
        sh("am force-stop $pkg") // a running task would otherwise stay on the phone screen
        if (Build.VERSION.SDK_INT >= 26) return sh("am start --display $display -n $quoted").lines().last { it.isNotBlank() }
        if (Process.myUid() != 0) return "Root is required to launch apps before Android 8"
        val am = Class.forName("android.app.ActivityManagerNative").getMethod("getDefault").invoke(null)!!
        fun call(name: String) = Class.forName("android.app.IActivityManager").methods.first { it.name == name }
        val container = call("createStackOnDisplay").invoke(am, display) ?: return "No stack on that display"
        val stack = Class.forName("android.app.IActivityContainer").getMethod("getStackId").invoke(container) as Int
        sh("am start -n $quoted")
        for (attempt in 1..20) {
            Thread.sleep(250)
            val tasks = call("getTasks").invoke(am, 50, 0) as List<*>
            val task = tasks.map { it as android.app.ActivityManager.RunningTaskInfo }
                .firstOrNull { it.baseActivity?.packageName == pkg } ?: continue
            call("moveTaskToStack").invoke(am, task.id, stack, true)
            call("setFocusedStack").invoke(am, stack)
            return "Opened $pkg"
        }
        return "App did not start"
    }

    private fun key(code: Int) {
        val manager = Class.forName("android.hardware.input.InputManager")
        val instance = manager.getMethod("getInstance").invoke(null)
        val inject = manager.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
        val time = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) {
            val event = KeyEvent(time, time, action, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            inject.invoke(instance, event, 0)
        }
    }
}
