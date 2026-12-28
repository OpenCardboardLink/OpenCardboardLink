package org.opencardboardlink

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.drawable.Drawable
import android.media.MediaPlayer
import android.os.BatteryManager
import android.os.SystemClock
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
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot

private const val APP_DPI = 240
private const val TOAST_MILLIS = 5000L
private const val APPS_PER_PAGE = 15

private enum class Page { HOME, LIBRARY, SETTINGS, PCVR, BROWSER, APP }
private class App(val label: String, val component: String, val icon: () -> Drawable)
/** Where the gaze rests on a web or app surface; a new one starts when the gaze moves away. */
private class Spot(val x: Float, val y: Float)
private class AppWindow(val label: String, val pkg: String, val panel: AppPanel, onClose: (AppWindow) -> Unit) {
    var display: VirtualDisplay? = null
    val id get() = display?.display?.displayId
    val at get() = panel.placement
    val close = Tile(TITLE_WIDTH - 84f, 0f, 84f, TITLE_HEIGHT.toFloat(), "Close", R.drawable.ic_close) { onClose(this) }
}

class MainActivity : Activity(), SensorEventListener {
    private lateinit var view: GLSurfaceView
    private lateinit var renderer: VrRenderer
    private lateinit var sensors: SensorManager
    private var projection: MediaProjection? = null
    private var browserSurface: Surface? = null
    private var browser: Browser? = null
    private var pending: App? = null
    private var windows = listOf<AppWindow>() // the last one is in front and gets the keys
    private val cursor = Cursor() // the pointer while app windows are shown
    private val browserPointer = Pointer(BROWSER_WIDTH, BROWSER_HEIGHT)
    private var pointerShown = false
    private var touching = false
    private var touched: AppWindow? = null // the app window a held touch began in
    private var held: AppWindow? = null // the window being dragged with L2
    private var heldYaw = 0f // from the pointer to the held window's center
    private var heldY = 0f
    private var lastAim = 0f to 0f

    private var page = Page.LIBRARY
    private val appOpen get() = page == Page.APP
    private var apps = listOf<App>()
    private var appPage = 0
    private val appTiles = HashMap<Int, List<Tile>>() // tiles per library page, so icons load once
    private val appIcons = HashMap<Tile, () -> Drawable>()
    private var windowSpec: WindowSpec? = null
    private var dockTiles = listOf<Tile>()
    private var hover: Tile? = null
    private var message = ""
    private var messageUntil = 0L
    private var binding = -1 // index of the action being bound, or -1
    private val prefs by lazy { getSharedPreferences("controls", Context.MODE_PRIVATE) }
    private val settings by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }
    private val painter by lazy { UiPainter(this) }

    private val dwell = Dwell()
    private var spot: Spot? = null
    private var gazed: Any? = null // the Tile or Spot under the gaze
    private var looked: Tile? = null

    private var ambient: MediaPlayer? = null
    private var resumed = false
    private var running = false
    private var lastFrame = 0L
    private var minute = ""
    private val frame: Choreographer.FrameCallback = Choreographer.FrameCallback { now ->
        if (running) {
            onFrame(if (lastFrame == 0L) 0f else ((now - lastFrame) / 1e9f).coerceAtMost(0.1f))
            lastFrame = now
            nextFrame()
        }
    }

    private val io = Executors.newSingleThreadExecutor()
    @Volatile private var helper: PrintWriter? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var active = false
    @Volatile private var generation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        volumeControlStream = android.media.AudioManager.STREAM_MUSIC
        sensors = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        renderer = VrRenderer({ assets.open("bg.jpg").use { BitmapFactory.decodeStream(it)!! } }) { web ->
            runOnUiThread {
                browserSurface = web
                browser?.setSurface(web)
            }
        }
        view = GLSurfaceView(this)
        view.setEGLContextClientVersion(2)
        view.preserveEGLContextOnPause = true
        view.setRenderer(renderer)
        // A screen tap is the Cardboard viewer's button: press what you look at, otherwise recenter.
        view.setOnClickListener { if (gazed != null) { dwell.consume(); gazeClick() } else renderer.recenter() }
        setContentView(view)
        startAmbient()
        loadApps()
        render()
        askProjection() // accept this before putting the phone in the viewer
    }

    private fun askProjection() {
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        startActivityForResult(manager.createScreenCaptureIntent(), 1) // needed for a public virtual display
    }

    private fun startAmbient() {
        try {
            ambient = MediaPlayer().apply {
                assets.openFd("bg.mp3").use { setDataSource(it.fileDescriptor, it.startOffset, it.length) }
                isLooping = true
                prepare()
            }
        } catch (e: Exception) { toast("Ambient sound unavailable: ${e.message}") }
    }

    /** The ambience plays in the home environment, quietly behind the browser and not over apps. */
    private fun updateAmbient() {
        val player = ambient ?: return
        val play = resumed && !appOpen && settings.getBoolean("sound", true)
        val volume = if (page == Page.BROWSER) 0.2f else 0.8f
        player.setVolume(volume, volume)
        if (play != player.isPlaying) { if (play) player.start() else player.pause() }
    }

    private fun loadApps() {
        val query = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        apps = packageManager.queryIntentActivities(query, 0)
            .filter { it.activityInfo.packageName != packageName }
            .map { info ->
                App(info.loadLabel(packageManager).toString(),
                    info.activityInfo.packageName + "/" + info.activityInfo.name) { info.loadIcon(packageManager) }
            }
            .sortedBy { it.label.lowercase() }
        appTiles.clear()
        appIcons.clear()
    }

    private fun toast(text: String) {
        message = text
        messageUntil = SystemClock.uptimeMillis() + TOAST_MILLIS
    }

    private fun go(next: Page) {
        releaseTouch()
        held = null
        // The stick's release will reach the next page only.
        cursor.stick(0f, 0f)
        browserPointer.stick(0f, 0f)
        if (page == Page.BROWSER && next != Page.BROWSER) browser?.pause()
        page = next
        if (next == Page.APP) windows.lastOrNull()?.id?.let { send("F $it") }
        hidePointer()
        render()
    }

    /** Closes the menus: shows the app windows if there are any. */
    private fun home() {
        binding = -1
        go(if (windows.isEmpty()) Page.HOME else Page.APP)
    }

    /** A dock button. App windows stay open behind the menus. */
    private fun open(next: Page) {
        binding = -1
        if (next == Page.LIBRARY) { loadApps(); appPage = 0 }
        if (next == Page.BROWSER && !openBrowser()) return render()
        go(next)
    }

    private fun openBrowser(): Boolean {
        val surface = browserSurface ?: run { toast("The browser is not ready yet"); return false }
        return try {
            browser?.resume() ?: run { browser = Browser(this, surface) { closeBrowser() } }
            true
        } catch (e: RuntimeException) { toast("Browser unavailable: ${e.message}"); false }
    }

    private fun closeBrowser() {
        val closing = browser ?: return
        browser = null
        view.post { closing.destroy() } // this may run inside one of the browser's own callbacks
        home()
    }

    private fun dock(): List<Tile> {
        val sound = settings.getBoolean("sound", true)
        fun tile(i: Int, label: String, icon: Int, active: Boolean, run: () -> Unit) =
            Tile(250f + i * 168f, 78f, 150f, 176f, label, icon, Tile.Kind.DOCK, active, run)
        return listOf(
            tile(0, "Apps", R.drawable.ic_apps, page == Page.LIBRARY || appOpen) { open(Page.LIBRARY) },
            tile(1, "Browser", R.drawable.ic_browser, page == Page.BROWSER) { open(Page.BROWSER) },
            tile(2, "PC VR", R.drawable.ic_pcvr, page == Page.PCVR) { open(Page.PCVR) },
            tile(3, "Settings", R.drawable.ic_settings, page == Page.SETTINGS) { open(Page.SETTINGS) },
            tile(4, "Recenter", R.drawable.ic_recenter, false) { renderer.recenter() },
            tile(5, if (sound) "Sound on" else "Sound off",
                if (sound) R.drawable.ic_sound_on else R.drawable.ic_sound_off, false) {
                settings.edit().putBoolean("sound", !sound).apply(); render()
            },
        )
    }

    private fun card(i: Int, count: Int, label: String, icon: Int, active: Boolean = false, run: () -> Unit) =
        Tile((PANEL_WIDTH - count * 290f + 30f) / 2 + i * 290f, 250f, 260f, 260f, label, icon, Tile.Kind.CARD, active, run)

    private fun button(label: String, run: () -> Unit) =
        Tile(490f, 640f, 300f, 80f, label, kind = Tile.Kind.BUTTON, run = run)

    private fun spec(): WindowSpec? {
        if (binding >= 0) return WindowSpec("Controller setup", "Step ${binding + 1} of ${Action.values().size}",
            listOf(button("Cancel") { binding = -1; render() }), R.drawable.ic_controller,
            "Press the button for ${Action.values()[binding].name.lowercase().replaceFirstChar { it.uppercase() }}")
        return when (page) {
            Page.LIBRARY -> library()
            Page.SETTINGS -> {
                val gaze = settings.getBoolean("gaze", false)
                WindowSpec("Settings", "OpenCardboardLink " + packageManager.getPackageInfo(packageName, 0).versionName, listOf(
                    card(0, 3, "Controller setup", R.drawable.ic_controller) {
                        prefs.edit().clear().apply(); binding = 0; render()
                    },
                    card(1, 3, if (gaze) "Gaze select: on" else "Gaze select: off", R.drawable.ic_gaze, gaze) {
                        settings.edit().putBoolean("gaze", !gaze).apply(); render()
                    },
                    card(2, 3, "Exit VR", R.drawable.ic_exit) { finish() },
                ))
            }
            Page.PCVR -> WindowSpec("PC VR", "Not available yet", listOf(button("Close") { home() }),
                R.drawable.ic_pcvr, "Streaming from a PC is planned but not built yet.")
            else -> null
        }
    }

    private fun library(): WindowSpec {
        val pages = maxOf(1, (apps.size + APPS_PER_PAGE - 1) / APPS_PER_PAGE)
        appPage = appPage.coerceIn(0, pages - 1)
        val tiles = appTiles.getOrPut(appPage) {
            apps.drop(appPage * APPS_PER_PAGE).take(APPS_PER_PAGE).mapIndexed { i, app ->
                Tile(100f + (i % 5) * 218f, 134f + (i / 5) * 206f, 208f, 190f, app.label, kind = Tile.Kind.APP) {
                    launchApp(app)
                }.also { appIcons[it] = app.icon }
            }
        }
        val arrows = ArrayList<Tile>()
        if (appPage > 0) arrows.add(Tile(20f, 350f, 64f, 150f, "Previous page", R.drawable.ic_back, Tile.Kind.ARROW) {
            appPage--; render()
        })
        if (appPage < pages - 1) arrows.add(Tile(1196f, 350f, 64f, 150f, "Next page", R.drawable.ic_forward, Tile.Kind.ARROW) {
            appPage++; render()
        })
        val status = if (helper == null) "Helper not connected: apps cannot be opened" else "${apps.size} apps"
        return WindowSpec("Apps", status, tiles + arrows,
            heroText = if (apps.isEmpty()) "No apps found" else "", pages = pages, page = appPage)
    }

    /** Rebuilds the menus after the page or its contents change. */
    private fun render() {
        val previous = hover?.label
        windowSpec = spec()
        dockTiles = dock()
        hover = tiles().firstOrNull { it.label == previous } // keep the focus across a rebuild
        repaint()
        renderer.screen = when {
            binding >= 0 -> Screen.NONE
            page == Page.APP -> Screen.APPS
            page == Page.BROWSER -> Screen.BROWSER
            else -> Screen.NONE
        }
        updateAmbient()
    }

    private fun repaint() { repaintWindow(); repaintDock(); repaintTitles() }

    private fun repaintTitles() {
        for (window in windows) window.panel.title = painter.title(window.label, window.close, window === windows.last(), hover)
    }

    private fun repaintWindow() {
        renderer.window = windowSpec?.let { painter.window(it, hover) { tile -> appIcons[tile]?.invoke() } }
    }

    private fun repaintDock() {
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let {
            val level = it.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = it.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) "Battery ${level * 100 / scale}%" else null
        } ?: ""
        minute = now()
        renderer.dock = painter.dock(dockTiles, hover, minute, battery, message)
    }

    private fun now() = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())

    private fun tiles() = (windowSpec?.tiles ?: emptyList()) + dockTiles

    private fun focus(tile: Tile?) {
        if (tile === hover) return
        val old = hover
        hover = tile
        if (windowSpec?.tiles?.any { it === tile || it === old } == true) repaintWindow()
        if (dockTiles.any { it === tile || it === old }) repaintDock()
        if (windows.any { it.close === tile || it.close === old }) repaintTitles()
    }

    private fun nextFrame() { Choreographer.getInstance().postFrameCallback(frame) }

    /** Moves the stick pointer and follows the gaze. */
    private fun onFrame(seconds: Float) {
        if (appOpen) moveCursor(seconds)
        else if (page == Page.BROWSER && browserPointer.moving) {
            browserPointer.move(seconds)
            pointerShown = true
            showPointer()
            if (touching) browser?.touch(MotionEvent.ACTION_MOVE, browserPointer.x, browserPointer.y)
        }
        if (message.isNotEmpty() && SystemClock.uptimeMillis() > messageUntil) { message = ""; repaintDock() }
        else if (now() != minute) repaintDock()
        gaze()
    }

    private fun moveCursor(seconds: Float) {
        val look = aim(Pose.forward(renderer.view))
        val window = held
        if (window != null) { // it follows both the stick and the head
            cursor.set(cursor.yaw + wrap(look.first - lastAim.first), cursor.y + look.second - lastAim.second)
            cursor.move(seconds)
            window.at.drag(cursor.yaw + heldYaw, cursor.y + heldY)
            showPointer()
        } else if (cursor.moving) {
            if (!touching) summon()
            cursor.move(seconds)
            showPointer()
            val under = touched
            if (under != null) touchApp(under, MotionEvent.ACTION_MOVE) else focus(tileAt(cursor.direction()))
        }
        lastAim = look
    }

    /** The app window pointer is shown and roughly in view. One left behind is ignored, so nothing unseen is pressed. */
    private fun pointing(): Boolean {
        val look = aim(Pose.forward(renderer.view))
        return pointerShown && abs(wrap(cursor.yaw - look.first)) < 0.7f && abs(cursor.y - look.second) < 1.8f
    }

    /** Shows the pointer: where it was, or straight ahead if it is hidden or out of view. */
    private fun summon() {
        if (!pointing()) aim(Pose.forward(renderer.view)).let { cursor.set(it.first, it.second) }
        pointerShown = true
        showPointer()
    }

    /** The front window in a direction, its title bar included. */
    private fun windowAt(direction: FloatArray): AppWindow? {
        val (yaw, y) = aim(direction)
        return windows.lastOrNull { it.at.hit(yaw, y) != null || it.at.hitTitle(yaw, y) != null }
    }

    /** The menu button in a direction, or null. */
    private fun tileAt(direction: FloatArray): Tile? {
        fun hit(shape: Curved) = shape.hit(direction[0], direction[1], direction[2])
        hit(DOCK_SHAPE)?.let { (u, v) -> return dockTiles.firstOrNull { it.contains(u * PANEL_WIDTH, v * DOCK_HEIGHT) } }
        val spec = windowSpec
        if (spec != null) return hit(WINDOW_SHAPE)?.let { (u, v) ->
            spec.tiles.firstOrNull { it.contains(u * PANEL_WIDTH, v * WINDOW_HEIGHT) }
        }
        if (!appOpen) return null
        val window = windowAt(direction) ?: return null
        val (yaw, y) = aim(direction)
        return window.at.hitTitle(yaw, y)?.let { (u, v) -> window.close.takeIf { it.contains(u * TITLE_WIDTH, v * TITLE_HEIGHT) } }
    }

    private fun gaze() {
        val direction = Pose.forward(renderer.view)
        fun hit(shape: Curved) = shape.hit(direction[0], direction[1], direction[2])
        var target: Any? = null
        val tile = tileAt(direction)
        if (tile == null && page == Page.BROWSER && binding < 0 && !touching && hit(DOCK_SHAPE) == null) {
            hit(WINDOW_SHAPE)?.let { (u, v) ->
                val x = u * BROWSER_WIDTH
                val y = v * BROWSER_HEIGHT
                // Small head movements keep the same spot, so a steady gaze can dwell on it.
                val current = spot?.takeIf { hypot(x - it.x, y - it.y) < 36f } ?: Spot(x, y).also { spot = it }
                target = current
            }
        }
        if (tile != null) target = tile
        gazed = target
        // Focus follows the gaze when it moves, so it does not override the controller while the head is still.
        if (tile !== looked) { looked = tile; if (tile != null) focus(tile) }
        val useGaze = settings.getBoolean("gaze", false)
        if (dwell.update(if (useGaze) target else null, SystemClock.uptimeMillis())) gazeClick()
        renderer.dwell = dwell.progress
    }

    private fun gazeClick() {
        when (val target = gazed) {
            is Tile -> { if (target.kind == Tile.Kind.APP || target.kind == Tile.Kind.CARD) focus(target); target.run() }
            is Spot -> click(target.x, target.y)
        }
    }

    private fun click(x: Float, y: Float) {
        browser?.touch(MotionEvent.ACTION_DOWN, x, y)
        browser?.touch(MotionEvent.ACTION_UP, x, y)
    }

    // The helper has no way to touch another display on Android 8.0.
    private val canTouch = Build.VERSION.SDK_INT != 26

    private fun showPointer() {
        renderer.pointer = if (appOpen) cursor.direction()
            else WINDOW_SHAPE.point(browserPointer.x / BROWSER_WIDTH, browserPointer.y / BROWSER_HEIGHT)
    }

    private fun hidePointer() { pointerShown = false; renderer.pointer = null }

    /** Touches an app window at the pointer. */
    private fun touchApp(window: AppWindow, action: Int) {
        val id = window.id ?: return
        val (u, v) = window.at.nearest(cursor.yaw, cursor.y)
        val x = (u * window.panel.width).coerceAtMost(window.panel.width - 1f)
        val y = (v * window.panel.height).coerceAtMost(window.panel.height - 1f)
        send("T $id $action $x $y")
    }

    private fun releaseTouch(action: Int = MotionEvent.ACTION_CANCEL) {
        if (!touching) return
        touching = false
        val window = touched
        touched = null
        if (window != null) touchApp(window, action)
        else if (page == Page.BROWSER) browser?.touch(action, browserPointer.x, browserPointer.y)
    }

    private fun stickMoved(x: Float, y: Float) {
        if (appOpen) cursor.stick(x, y) else if (page == Page.BROWSER) browserPointer.stick(x, y)
    }

    /** R2 touches at the pointer, and holding it while moving drags. A saved R2 binding takes priority. */
    private fun trigger(down: Boolean) {
        val token = DualSense.token(DualSense.Button.R2)
        if (!down) releaseTouch(MotionEvent.ACTION_UP)
        else if (binding >= 0 || prefs.contains(token)) press(token)
        else if (appOpen) {
            if (held != null) return
            if (!pointing()) summon() // the first pull only shows where it would touch
            else pressPointer(hold = true)
        }
        else if (page == Page.BROWSER && pointerShown) {
            touching = true
            browser?.touch(MotionEvent.ACTION_DOWN, browserPointer.x, browserPointer.y)
        }
        else press(token) // browser without a pointer: click where you look
    }

    /** Presses what is under the pointer among the app windows. */
    private fun pressPointer(hold: Boolean) {
        val direction = cursor.direction()
        tileAt(direction)?.let { return it.run() }
        val window = windowAt(direction) ?: return
        toFront(window)
        if (!canTouch || window.at.hit(cursor.yaw, cursor.y) == null) return
        touchApp(window, MotionEvent.ACTION_DOWN)
        if (hold) { touching = true; touched = window } else touchApp(window, MotionEvent.ACTION_UP)
    }

    /** L2 holds the window under the pointer, or the one you look at. A saved L2 binding takes priority. */
    private fun grip(down: Boolean) {
        val token = DualSense.token(DualSense.Button.L2)
        if (!down) { held = null; return }
        if (binding >= 0 || prefs.contains(token) || !appOpen) return press(token)
        val window = target() ?: return
        releaseTouch()
        toFront(window)
        summon()
        heldYaw = wrap(window.at.yaw - cursor.yaw)
        heldY = window.at.y - cursor.y
        lastAim = aim(Pose.forward(renderer.view))
        held = window
    }

    /** The window that buttons act on: under the pointer or, with no pointer, where you look. Otherwise the front one. */
    private fun target(): AppWindow? =
        windowAt(if (pointing()) cursor.direction() else Pose.forward(renderer.view)) ?: windows.lastOrNull()

    private fun toFront(window: AppWindow) {
        if (windows.lastOrNull() === window) return
        windows = windows - window + window
        renderer.panels = windows.map { it.panel }
        window.id?.let { send("F $it") }
        repaintTitles()
    }

    /** Resizes the app's display in place, so the app stays open. */
    private fun rotate(window: AppWindow) {
        releaseTouch()
        window.panel.rotate(!window.at.landscape)
        window.display?.resize(window.panel.width, window.panel.height, APP_DPI)
        arrange(ordered())
    }

    private var opened = listOf<AppWindow>() // in the order they were opened, for the layout
    private fun ordered() = opened.map { it.at }

    private fun launchApp(app: App) {
        val pkg = app.component.substringBefore('/')
        windows.lastOrNull { it.pkg == pkg }?.let { toFront(it); return go(Page.APP) }
        if (helper == null) { toast("Start the helper first (see README)"); return repaintDock() }
        if (windows.size >= MAX_WINDOWS) { toast("Close a window first: $MAX_WINDOWS are open"); return repaintDock() }
        pending = app
        if (projection != null) launch() else askProjection()
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (resultCode != RESULT_OK || data == null) { pending = null; toast("Screen permission denied"); return render() }
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, data)
            launch()
        } catch (e: Exception) { toast("No screen access: ${e.message}"); render() }
    }

    private fun launch() {
        val app = pending ?: return
        pending = null
        openWindow(app.label, app.component.substringBefore('/')) { id -> send("L $id ${app.component}") }
        go(Page.APP)
    }

    /** An open app started something in a new task. Without a window for it, it would cover VR. */
    private fun adopt(task: String, pkg: String) {
        if (windows.size >= MAX_WINDOWS || projection == null) {
            toast("Close a window first: $MAX_WINDOWS are open")
            repaintDock()
            return send("W 0 $task")
        }
        val label = try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }
            catch (e: PackageManager.NameNotFoundException) { pkg }
        openWindow(label, pkg, failed = { send("W 0 $task") }) { id -> send("W $id $task") }
        releaseTouch()
        repaintTitles()
    }

    /** Adds a window next to the others. [fill] gets the display id once the display exists. */
    private fun openWindow(label: String, pkg: String, failed: () -> Unit = {}, fill: (Int) -> Unit) {
        lateinit var window: AppWindow
        val panel = AppPanel { surface ->
            runOnUiThread {
                val existing = window.display
                if (window !in windows) { surface.release(); if (existing == null) failed() } // closed before it was ready
                else if (existing != null) existing.surface = surface
                else try {
                    val created = projection!!.createVirtualDisplay("vr-app", window.panel.width, window.panel.height, APP_DPI,
                        DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY,
                        surface, null, null)
                    window.display = created
                    fill(created.display.displayId)
                } catch (e: Exception) {
                    toast("No virtual display: ${e.message}")
                    failed()
                    removeWindow(window)
                }
            }
        }
        window = AppWindow(label, pkg, panel) { closing -> closing.id?.let { send("C $it") }; removeWindow(closing) }
        windows = windows + window
        opened = opened + window
        renderer.panels = windows.map { it.panel }
        arrange(ordered(), window.at, aim(Pose.forward(renderer.view)).first)
        view.queueEvent { renderer.attach(panel) }
    }

    /** Takes a window out of the scene. Its app has closed or is about to. */
    private fun removeWindow(window: AppWindow) {
        if (window !in windows) return
        if (touched === window) { touching = false; touched = null }
        if (held === window) held = null
        windows = windows - window
        opened = opened - window
        renderer.panels = windows.map { it.panel }
        window.display?.release()
        view.queueEvent { renderer.detach(window.panel) }
        arrange(ordered())
        windows.lastOrNull()?.id?.let { send("F $it") }
        if (windows.isEmpty() && appOpen) go(Page.HOME) else repaintTitles()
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
        val action = prefs.getString(token, null)?.let { Action.valueOf(it) } ?: preset
            // Unbound R2 selects in the menus and browser.
            ?: (if (token == DualSense.token(DualSense.Button.R2) && !appOpen) Action.SELECT else return)
        if (appOpen) {
            if (action == Action.HOME) return open(Page.LIBRARY)
            if (action == Action.SELECT) {
                // Many apps ignore D-pad keys, so Select taps while the pointer is visible.
                if (pointing()) { if (!touching && held == null) pressPointer(hold = false); return }
                (gazed as? Tile)?.let { dwell.consume(); return it.run() }
            }
            val window = target() ?: return
            if (action == Action.ROTATE) return rotate(window)
            toFront(window)
            if (action != Action.BACK) hidePointer() // back to D-pad navigation
            val code = when (action) {
                Action.UP -> KeyEvent.KEYCODE_DPAD_UP
                Action.DOWN -> KeyEvent.KEYCODE_DPAD_DOWN
                Action.LEFT -> KeyEvent.KEYCODE_DPAD_LEFT
                Action.RIGHT -> KeyEvent.KEYCODE_DPAD_RIGHT
                Action.SELECT -> KeyEvent.KEYCODE_DPAD_CENTER
                Action.BACK -> KeyEvent.KEYCODE_BACK
                Action.HOME, Action.ROTATE -> return // handled above
            }
            window.id?.let { send("K $it $code") }
            return
        }
        if (page == Page.BROWSER) {
            when (action) {
                Action.SELECT -> {
                    val at = gazed
                    if (pointerShown) click(browserPointer.x, browserPointer.y)
                    else if (at != null) { dwell.consume(); gazeClick() }
                }
                Action.UP -> browser?.scroll(-0.4f)
                Action.DOWN -> browser?.scroll(0.4f)
                Action.BACK -> if (browser?.back() != true) closeBrowser()
                Action.HOME -> home()
                else -> {}
            }
            return
        }
        when (action) {
            Action.SELECT -> hover?.run?.invoke()
            Action.BACK -> if (page != Page.HOME) home()
            Action.HOME -> home()
            Action.ROTATE -> {}
            else -> move(action)
        }
    }

    /** D-pad focus. Past the side of the app grid it turns the page. */
    private fun move(action: Action) {
        val spec = windowSpec
        // The dock is treated as lying below the window.
        val tiles = tiles()
        val rects = tiles.mapIndexed { i, t ->
            floatArrayOf(t.x, t.y + if (i < (spec?.tiles?.size ?: 0)) 0 else WINDOW_HEIGHT, t.w, t.h)
        }
        val current = tiles.indexOfFirst { it === hover }
        val next = neighbor(rects, current, action)
        if (next == current && page == Page.LIBRARY && hover?.kind == Tile.Kind.APP &&
            (action == Action.LEFT || action == Action.RIGHT)) {
            val to = appPage + if (action == Action.LEFT) -1 else 1
            if (to >= 0 && to * APPS_PER_PAGE < apps.size) { appPage = to; render(); focus(windowSpec!!.tiles.first()) }
            return
        }
        focus(tiles.getOrNull(next))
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
                            else if (line.startsWith("S ")) { toast(line.substring(2)); repaintDock() }
                            else if (line.startsWith("R ")) trigger(line.substring(2) != "0")
                            else if (line.startsWith("G ")) grip(line.substring(2) != "0")
                            else if (line.startsWith("N ")) line.split(" ").let { adopt(it[1], it[2]) }
                            else if (line.startsWith("X ")) windows.firstOrNull { it.id == line.substring(2).toInt() }?.let { removeWindow(it) }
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
                val wasConnected = helper != null
                helper = null
                if (wasConnected) runOnUiThread { render() }
                runOnUiThread {
                    touching = false
                    touched = null
                    held = null
                    cursor.stick(0f, 0f)
                    browserPointer.stick(0f, 0f)
                    if (wasConnected && windows.isNotEmpty()) { // nothing can control or close them now
                        toast("Helper stopped: app windows closed")
                        windows.forEach { removeWindow(it) }
                    }
                }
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
        if (sensor == null) toast("No motion sensor")
        else sensors.registerListener(this, sensor, SensorManager.SENSOR_DELAY_FASTEST)
        if (page == Page.BROWSER) browser?.resume()
        if (!running) { running = true; lastFrame = 0L; nextFrame() }
        render()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        updateAmbient()
    }

    override fun onPause() {
        resumed = false
        updateAmbient()
        super.onPause()
    }

    override fun onStop() {
        browser?.pause()
        if (windows.isEmpty()) release()
        super.onStop()
    }

    private fun release() {
        active = false
        running = false
        Choreographer.getInstance().removeFrameCallback(frame)
        io.execute { socket?.close() }
        sensors.unregisterListener(this)
        view.onPause()
    }

    override fun onDestroy() {
        if (windows.isNotEmpty()) send("Q") // before release, which disconnects the helper
        release()
        browser?.destroy()
        browser = null
        ambient?.release()
        ambient = null
        windows.forEach { it.display?.release() }
        projection?.stop()
        io.shutdown()
        super.onDestroy()
    }

    // The phone's own Back button leaves a menu page before it leaves VR.
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (page == Page.HOME && binding < 0) @Suppress("DEPRECATION") super.onBackPressed()
        else if (page == Page.BROWSER) { if (browser?.back() != true) closeBrowser() }
        else if (appOpen) open(Page.LIBRARY)
        else home()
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
            // Without the helper the right stick still drives the browser pointer.
            if (page == Page.BROWSER) stickMoved(event.getAxisValue(MotionEvent.AXIS_Z), event.getAxisValue(MotionEvent.AXIS_RZ))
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
