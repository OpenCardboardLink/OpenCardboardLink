package org.opencardboardlink

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.*
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.view.*
import java.io.PrintWriter
import java.net.Socket
import java.util.concurrent.Executors

private const val APP_DPI = 240

class Item(val label: String, val run: () -> Unit)

class MainActivity : Activity(), SensorEventListener {
    private lateinit var view: GLSurfaceView
    private lateinit var renderer: VrRenderer
    private lateinit var sensors: SensorManager
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var appSurface: Surface? = null
    private var appOpen = false
    private var pending: String? = null
    private lateinit var pointer: Pointer
    private var touching = false
    private var ticking = false
    private var lastTick = 0L
    // Moves the pointer once per frame while the right stick is held.
    private val tick: Choreographer.FrameCallback = Choreographer.FrameCallback { now ->
        val seconds = if (lastTick == 0L) 0f else ((now - lastTick) / 1e9f).coerceAtMost(0.1f)
        lastTick = now
        ticking = appOpen && pointer.moving
        if (ticking) {
            pointer.move(seconds)
            drawPointer()
            if (touching) touch(MotionEvent.ACTION_MOVE)
            nextTick()
        }
    }

    private var items = listOf<Item>()
    private var selected = 0
    private var back: () -> Unit = {}
    private var message = ""
    private var binding = -1 // index of the action being bound, or -1
    private val prefs by lazy { getSharedPreferences("controls", Context.MODE_PRIVATE) }

    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var helper: PrintWriter? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var active = false
    @Volatile private var generation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        sensors = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        renderer = VrRenderer { surface -> runOnUiThread { appSurface = surface; display?.surface = surface } }
        pointer = Pointer(renderer.appWidth, renderer.appHeight)
        view = GLSurfaceView(this)
        view.setEGLContextClientVersion(2)
        view.preserveEGLContextOnPause = true
        view.setRenderer(renderer)
        view.setOnClickListener { renderer.recenter() }
        setContentView(view)
        home()
        askProjection() // accept this before putting the phone in the viewer
    }

    private fun askProjection() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), 1) // needed for a public virtual display
    }

    private fun show(list: List<Item>, onBack: () -> Unit = { home() }) {
        items = list; back = onBack; selected = 0; render()
    }

    private fun render() {
        val page = selected / 6
        val status = if (binding >= 0) "Press a button for ${Action.values()[binding]}"
            else if (message.isNotEmpty()) message
            else if (helper == null) "Helper not connected"
            else "OpenCardboardLink ${page + 1}/${(items.size + 5) / 6}"
        renderer.menu = Menu(items.drop(page * 6).take(6).map { it.label }, selected % 6, status)
    }

    private fun home(): Unit = show(listOf(
        Item("Apps") { apps() },
        Item("PC VR") { message = "PC VR is not built yet" },
        Item("Settings") {
            show(listOf(Item("Controller setup") { prefs.edit().clear().apply(); binding = 0 }, Item("Recenter") { renderer.recenter() }, Item("Back") { home() }))
        },
        Item("Exit") { finish() }
    ), {})

    private fun apps(): Unit {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        show(packageManager.queryIntentActivities(query, 0)
            .filter { it.activityInfo.packageName != packageName }
            .map { info ->
                val component = info.activityInfo.packageName + "/" + info.activityInfo.name
                Item(info.loadLabel(packageManager).toString()) { open(component) }
            }
            .toMutableList().also { list ->
                java.util.Collections.sort(list) { a, b -> a.label.compareTo(b.label, true) }
                list.add(0, Item("Back") { home() })
            })
    }

    private fun nextTick() { Choreographer.getInstance().postFrameCallback(tick) }

    // The helper has no way to touch another display on Android 8.0.
    private val canTouch = Build.VERSION.SDK_INT != 26

    private fun drawPointer() { renderer.pointer = floatArrayOf(pointer.x / renderer.appWidth, pointer.y / renderer.appHeight) }

    private fun touch(action: Int) = send("T $action ${pointer.x} ${pointer.y}")

    private fun stickMoved(x: Float, y: Float) {
        if (!canTouch || !appOpen) return
        pointer.stick(x, y)
        if (!pointer.moving) return
        drawPointer()
        if (!ticking) { ticking = true; lastTick = 0L; nextTick() }
    }

    /** R2 touches at the pointer, and holding it while moving drags. A saved R2 binding takes priority. */
    private fun trigger(down: Boolean) {
        val token = DualSense.token(DualSense.Button.R2)
        if (!down) endTouch(MotionEvent.ACTION_UP)
        else if (!appOpen || binding >= 0 || prefs.contains(token)) press(token)
        else if (canTouch) {
            if (renderer.pointer == null) drawPointer() // first pull only shows where it would touch
            else { touching = true; touch(MotionEvent.ACTION_DOWN) }
        }
    }

    /** Holding Cross at a visible pointer touches until release, so moving the stick drags. */
    private fun cross(down: Boolean) {
        val token = DualSense.token(DualSense.Button.CROSS)
        val selects = prefs.getString(token, Action.SELECT.name) == Action.SELECT.name
        if (!down) endTouch(MotionEvent.ACTION_UP)
        else if (appOpen && binding < 0 && selects && renderer.pointer != null) {
            touching = true; touch(MotionEvent.ACTION_DOWN)
        } else press(token)
    }

    private fun endTouch(action: Int) {
        if (touching) { touching = false; touch(action) }
    }

    private fun resetPointer() {
        endTouch(MotionEvent.ACTION_CANCEL)
        pointer.center()
        renderer.pointer = null
    }

    /** Resizes the app's display in place, so the app stays open. */
    private fun rotate(landscape: Boolean) {
        if (renderer.landscape == landscape) return
        resetPointer()
        renderer.rotate(landscape)
        pointer.resize(renderer.appWidth, renderer.appHeight)
        display?.resize(renderer.appWidth, renderer.appHeight, APP_DPI)
    }

    private fun open(component: String) {
        if (helper == null) { message = "Start the helper first (see README)"; return }
        pending = component
        if (display != null) launch() else askProjection()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK || data == null) { message = "Screen permission denied"; return render() }
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, data)
            display = projection!!.createVirtualDisplay("vr-app", renderer.appWidth, renderer.appHeight, APP_DPI,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                appSurface, null, null)
            launch()
        } catch (e: Exception) { message = "No virtual display: ${e.message}"; render() }
    }

    private fun launch() {
        val component = pending ?: return
        val id = display!!.display.displayId
        resetPointer()
        rotate(false)
        appOpen = true
        renderer.showApp = true
        send("L $id $component")
    }

    private fun send(line: String) { io.execute { helper?.println(line) } }

    private fun press(token: String) {
        if (binding >= 0) {
            prefs.edit().putString(token, Action.values()[binding].name).apply()
            binding = if (binding + 1 < Action.values().size) binding + 1 else -1
            return render()
        }
        // A saved binding wins; DualSense works without setup, other controllers are asked to bind first.
        val preset = DualSense.defaultAction(token)
        if (prefs.all.isEmpty() && !token.startsWith("ds:")) { binding = 0; return render() }
        val action = prefs.getString(token, null)?.let { Action.valueOf(it) } ?: preset ?: return
        message = ""
        if (appOpen) {
            if (action == Action.ROTATE) return rotate(!renderer.landscape)
            // Many apps ignore D-pad keys, so Select taps while the pointer is visible.
            if (action == Action.SELECT && renderer.pointer != null) {
                if (!touching) { touch(MotionEvent.ACTION_DOWN); touch(MotionEvent.ACTION_UP) }
                return
            }
            if (action != Action.BACK && action != Action.HOME) renderer.pointer = null // back to D-pad navigation
            val code = when (action) {
                Action.UP -> KeyEvent.KEYCODE_DPAD_UP
                Action.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
                Action.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
                Action.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
                Action.SELECT -> KeyEvent.KEYCODE_DPAD_CENTER
                Action.BACK -> KeyEvent.KEYCODE_BACK
                Action.HOME -> { resetPointer(); appOpen = false; renderer.showApp = false; send("H"); return render() }
                Action.ROTATE -> return // handled above
            }
            return send("K $code")
        }
        when (action) {
            Action.SELECT -> items.getOrNull(selected)?.run?.invoke()
            Action.BACK -> back()
            Action.HOME -> home()
            else -> selected = moveSelection(selected, action, items.size)
        }
        render()
    }

    private fun connect() {
        val mine = ++generation
        Thread {
            var askedRoot = false
            while (active && mine == generation) {
                try {
                    val s = Socket("127.0.0.1", PORT)
                    socket = s
                    helper = PrintWriter(s.getOutputStream(), true)
                    runOnUiThread { render() }
                    s.getInputStream().bufferedReader().forEachLine { line ->
                        runOnUiThread {
                            if (line.startsWith("B ")) press(line.substring(2))
                            else if (line.startsWith("S ")) { message = line.substring(2); render() }
                            else if (line.startsWith("R ")) trigger(line.substring(2) != "0")
                            else if (line.startsWith("X ")) cross(line.substring(2) != "0")
                            else if (line.startsWith("P ")) line.split(" ").let { stickMoved(it[1].toFloat(), it[2].toFloat()) }
                        }
                    }
                } catch (e: Exception) {
                    if (!askedRoot) {
                        askedRoot = true
                        try {
                            Runtime.getRuntime().exec(arrayOf("su", "-c",
                                "CLASSPATH=$packageCodePath app_process /system/bin ${Helper::class.java.name} >/dev/null 2>&1"))
                        } catch (e2: Exception) { /* not rooted: start it over adb */ }
                    }
                }
                helper = null
                runOnUiThread { touching = false; pointer.stick(0f, 0f) }
                Thread.sleep(1500)
            }
        }.start()
    }

    // With an app open this activity may lose focus or be paused, so work stops in onStop only when idle.
    override fun onStart() {
        super.onStart()
        view.onResume()
        if (!active) { active = true; connect() }
        val sensor = sensors.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (sensor == null) message = "No motion sensor"
        else sensors.registerListener(this, sensor, SensorManager.SENSOR_DELAY_FASTEST)
        render()
    }

    override fun onStop() {
        if (!appOpen) release()
        super.onStop()
    }

    private fun release() {
        active = false
        io.execute { socket?.close() }
        sensors.unregisterListener(this)
        view.onPause()
    }

    override fun onDestroy() {
        release()
        display?.release()
        projection?.stop()
        io.shutdown()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        @Suppress("DEPRECATION")
        if (hasFocus) window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
            View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
    }

    // Used when the helper is not running: the controller arrives as ordinary Android input.
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val gamepad = event.source and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP) { renderer.recenter(); return true }
        if (!gamepad) return super.dispatchKeyEvent(event)
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return true
        val pad = event.device
        if (pad == null || !DualSense.matches(pad.vendorId, pad.productId)) press("k:${event.keyCode}")
        else dualSenseButton(pad, event)?.let { press(DualSense.token(it)) }
        return true
    }

    private fun dualSenseButton(pad: InputDevice, event: KeyEvent): DualSense.Button? {
        // BUTTON_C exists only when Android has no DualSense key layout, so key codes are off; use scan codes.
        if (pad.hasKeys(KeyEvent.KEYCODE_BUTTON_C)[0]) return DualSense.button(event.scanCode, true)
        return when (event.keyCode) {
            KeyEvent.KEYCODE_BUTTON_A -> DualSense.Button.CROSS
            KeyEvent.KEYCODE_BUTTON_B -> DualSense.Button.CIRCLE
            KeyEvent.KEYCODE_BUTTON_X -> DualSense.Button.SQUARE
            KeyEvent.KEYCODE_BUTTON_Y -> DualSense.Button.TRIANGLE
            KeyEvent.KEYCODE_BUTTON_L1 -> DualSense.Button.L1
            KeyEvent.KEYCODE_BUTTON_R1 -> DualSense.Button.R1
            KeyEvent.KEYCODE_BUTTON_L2 -> DualSense.Button.L2
            KeyEvent.KEYCODE_BUTTON_R2 -> DualSense.Button.R2
            KeyEvent.KEYCODE_BUTTON_THUMBL -> DualSense.Button.L3
            KeyEvent.KEYCODE_BUTTON_THUMBR -> DualSense.Button.R3
            KeyEvent.KEYCODE_BUTTON_SELECT -> DualSense.Button.CREATE
            KeyEvent.KEYCODE_BUTTON_START -> DualSense.Button.OPTIONS
            KeyEvent.KEYCODE_BUTTON_MODE -> DualSense.Button.PS
            KeyEvent.KEYCODE_DPAD_UP -> DualSense.Button.UP
            KeyEvent.KEYCODE_DPAD_DOWN -> DualSense.Button.DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> DualSense.Button.LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> DualSense.Button.RIGHT
            else -> null
        }
    }

    private var hatX = 0
    private var hatY = 0
    private var stickX = 0
    private var stickY = 0
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.source and InputDevice.SOURCE_JOYSTICK != InputDevice.SOURCE_JOYSTICK) return super.dispatchGenericMotionEvent(event)
        val x = Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_X))
        val y = Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_Y))
        val pad = event.device
        val dualSense = pad != null && DualSense.matches(pad.vendorId, pad.productId)
        if (x != hatX) {
            hatX = x
            if (x != 0) press(if (dualSense) DualSense.token(DualSense.direction(true, x)!!) else "x:$x")
        }
        if (y != hatY) {
            hatY = y
            if (y != 0) press(if (dualSense) DualSense.token(DualSense.direction(false, y)!!) else "y:$y")
        }
        if (dualSense) {
            val sx = DualSense.stick(stickX, event.getAxisValue(MotionEvent.AXIS_X))
            val sy = DualSense.stick(stickY, event.getAxisValue(MotionEvent.AXIS_Y))
            if (sx != stickX) { stickX = sx; DualSense.direction(true, sx)?.let { press(DualSense.token(it)) } }
            if (sy != stickY) { stickY = sy; DualSense.direction(false, sy)?.let { press(DualSense.token(it)) } }
        }
        return true
    }

    override fun onSensorChanged(event: SensorEvent) {
        val device = FloatArray(9)
        val screen = FloatArray(9)
        SensorManager.getRotationMatrixFromVector(device, event.values)
        @Suppress("DEPRECATION")
        val flipped = windowManager.defaultDisplay.rotation == Surface.ROTATION_270
        SensorManager.remapCoordinateSystem(device,
            if (flipped) SensorManager.AXIS_MINUS_Y else SensorManager.AXIS_Y,
            if (flipped) SensorManager.AXIS_X else SensorManager.AXIS_MINUS_X, screen)
        renderer.head = Pose.viewFromSensor(screen)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
