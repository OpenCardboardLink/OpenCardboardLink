package org.opencardboardlink

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.FeatureInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.media.AudioManager
import android.media.MediaPlayer
import android.net.ConnectivityManager
import android.os.BatteryManager
import android.os.PowerManager
import android.os.SystemClock
import android.util.DisplayMetrics
import android.hardware.*
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.input.InputManager
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.opengl.GLSurfaceView
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import android.view.*
import android.widget.FrameLayout
import java.io.File
import java.io.IOException
import java.io.PrintWriter
import java.net.Socket
import java.net.SocketTimeoutException
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.tan

private const val APP_DPI = 240
private const val HOME_SCENE = "home" // in the setting of the scene
private const val TOAST_MILLIS = 5000L
private const val PAIRING_SAVED = 10_000L // until Android has written down a new pairing, with some room
private const val MAX_PAIRING_FIXES = 3
private const val TILES_PER_PAGE = APPS_PER_PAGE
private const val ROWS_PER_PAGE = 4
private const val TRIAL_MILLIS = 10_000L // to keep a viewer that a link described
private const val SLIDER_MILLIS = 100L // between drawings of a moving slider
private const val HELPER_WAIT = 10_000 // milliseconds for its first line: it may still be closing the last session
private const val SILENT_TRIES = 3
private const val NOTICE_MILLIS = 10_000L
private const val TIMER_DUE = "org.opencardboardlink.TIMER_DUE" // the broadcast of the timer's alarm
private const val DEFAULT_BRIGHTNESS = 0.7f // position of the slider
private const val HEALTH_NANOS = 250_000_000L // between checks of head tracking
// One prompt covers both.
private val STORAGE = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)
private const val STORAGE_AT_START = 2
private const val STORAGE_FOR_PICKER = 3
private const val STORAGE_FOR_VIEWER = 4
private const val STORAGE_FOR_GALLERY = 5
private const val PLACE_MILLIS = 5000L // between savings of the place in a video
private const val STATUS_MILLIS = 1000L
private const val PC_NEWS = "A PC is connected: choose PC VR on the bar"
private val NEEDS_HELPER = if (Build.VERSION.SDK_INT >= 26) "This needs root, or the helper started with ADB" else "This needs root: allow it for OpenCardboardLink"
private const val HELPER_PATIENCE = 10_000L // before saying that there is none

private enum class Page { HOME, LIBRARY, VR_APPS, VR_OPEN, SETTINGS, CONTROLLERS, JOYCONS, RESET, VIEWER, VIEWER_TRIAL, BACKGROUND, PICKER, NOTICES, NOTICE, SESSION, QUICK, LAYOUTS, LAYOUT, PCVR, GALLERY, MEDIA, FORMAT, MARKET, MARKET_APP, BROWSER, APP }
/** A photo or video stays open on these, so that Back returns to it. */
private val MEDIA_PAGES = setOf(Page.MEDIA, Page.FORMAT, Page.QUICK, Page.LAYOUTS, Page.LAYOUT)
/** [declared] is whether the manifest says that the app is for VR. */
private class App(val label: String, val component: String, val declared: Boolean, val icon: () -> Drawable) {
    val pkg get() = component.substringBefore('/')
}
/** Where the gaze rests on a web or app surface; a new one starts when the gaze moves away. */
private class Spot(val x: Float, val y: Float)
/** [component] is what started it, or empty if another app did. */
private class AppWindow(val label: String, val pkg: String, val component: String, val panel: AppPanel,
                        onClose: (AppWindow) -> Unit, onKeyboard: (AppWindow) -> Unit,
                        onMove: (AppWindow) -> Unit, onPointer: () -> Unit, onSize: (AppWindow) -> Unit) {
    var display: VirtualDisplay? = null
    val id get() = display?.display?.displayId
    val at get() = panel.placement
    val close = Tile(TITLE_WIDTH - 84f, 0f, 84f, TITLE_HEIGHT.toFloat(), "Close", R.drawable.ic_close) { onClose(this) }
    private val keyboard = Tile(TITLE_WIDTH - 168f, 0f, 84f, TITLE_HEIGHT.toFloat(), "Keyboard", R.drawable.ic_keyboard) { onKeyboard(this) }
    private val move = Tile(TITLE_WIDTH - 252f, 0f, 84f, TITLE_HEIGHT.toFloat(), "Move", R.drawable.ic_move) { onMove(this) }
    val pointer = Tile(TITLE_WIDTH - 336f, 0f, 84f, TITLE_HEIGHT.toFloat(), "Pointer", R.drawable.ic_pointer) { onPointer() }
    private val size = Tile(TITLE_WIDTH - 420f, 0f, 84f, TITLE_HEIGHT.toFloat(), "Size", R.drawable.ic_size) { onSize(this) }
    val buttons = listOf(size, pointer, move, keyboard, close)
}

class MainActivity : Activity(), SensorEventListener {
    private lateinit var view: GLSurfaceView
    private lateinit var renderer: VrRenderer
    private lateinit var sensors: SensorManager
    private val tracker = Tracker()
    private val health = TrackingHealth()
    private var healthChecked = 0L
    private val sensorRestart = SensorRestart()
    private val status = PhoneStatus()
    private var statusChecked = 0L
    private var shownStatus: StatusLine? = null
    private var battery = BatteryReading.UNKNOWN
    private var controllers: Int? = null // that the helper reads, or null without it
    private var online: Boolean? = null // looked at only for the browser
    private var startedAt = 0L // when it began to connect to the helper
    private var projection: MediaProjection? = null
    private var asking = false // Android's prompt for it is showing
    // From Android 14 on a projection is good for one window and Android asks again for the next. It also makes the
    // display mirror the phone's screen until an app is on it. A display with only its own content needs none.
    private val needsProjection = Build.VERSION.SDK_INT < 34
    private val canOpenWindows get() = !needsProjection || projection != null
    private var browserSurface: Surface? = null
    private var browser: Browser? = null
    /** What waits for screen access, each with what to do if that is refused. */
    private val pending = ArrayList<Pair<() -> Unit, () -> Unit>>()
    private var windows = listOf<AppWindow>() // the last one is in front and gets the keys
    private val cursor = Cursor() // the pointer while app windows are shown
    private val browserPointer = Pointer(BROWSER_WIDTH, BROWSER_HEIGHT)
    private var pointerShown = false
    private val beam = Beam() // the ray of a Joy-Con, which places both pointers
    private val joyCons by lazy { JoyConRadio(applicationContext) {
        toast("${it.title} connected"); repaintDock()
        checkPairings(PAIRING_SAVED)
    } }
    private var pairingFixes = 0 // done without asking since the app started
    private val pairingCheck = Runnable { send("R ?") }
    private val arms = Arms() // where the Joy-Cons are drawn
    private var aimed = false // it moved since the last frame
    private var beside = false // it points at something else than the web page
    private var touching = false
    private var touched: AppWindow? = null // the app window a held touch began in
    private var held: AppWindow? = null // the window being dragged with L2 or its Move button
    private val steering = Steering() // the directions, while they drive the pointer or move a window
    private var heldYaw = 0f // from the pointer to the held window's center
    private var heldY = 0f
    private var lastAim = 0f to 0f
    private var keyboard: Keyboard? = null // types into the front app window, or the search of the app grid
    private val bar = Follower(DOCK_SHAPE.arc / 2) // where the bottom bar or keyboard is
    private var menuYaw = 0f // where the menu and browser are, or are gliding to
    private var menuGlide: Glide? = null
    private var rowYaw = 0f // the middle of the app windows, until one is dragged

    // While both services run, the view is in a window above everything that Android draws, instead of in this activity.
    private lateinit var stage: FrameLayout // the activity's own content, black while the view is elsewhere
    private var overlay: WindowManager? = null
    private var overlayOwner: PopupService? = null
    private var overlayFailed = false
    private var away = false // the user left for the phone's own screen or a VR app
    private var stopped = true
    private var popup: Popup? = null // what the phone shows under VR
    private var popupPage = 0
    private var notice: Notice? = null // the one that came up; a popup goes before it
    private var noticeUntil = 0L
    private var layout: PopupLayout? = null // of the popup or notification shown
    private var shownAlert: Any? = null // the popup's id or the notification's key
    private var backIgnored = 0L // until when
    private var notices = listOf<Notice>() // on the notifications page
    private var noticePage = 0
    private var reading: Notice? = null
    private val icons = HashMap<String, Drawable>() // by package, or by component in the app grid

    private var page = Page.LIBRARY
    private val appOpen get() = page == Page.APP
    private var apps = listOf<App>()
    private val library by lazy {
        val store = getSharedPreferences("library", Context.MODE_PRIVATE)
        val saved = store.all
        Library(App::component, App::label, saved["favorites"] as? String, saved["recent"] as? String) { favorites, recent ->
            store.edit().putString("favorites", favorites).putString("recent", recent).apply()
        }
    }
    private var appPage = 0 // of the grid in the VR apps setting
    private var opening: App? = null // the VR app that the user is asked about
    private val gridApps = HashMap<Tile, App>() // of the current page
    private val appIcons = HashMap<Tile, () -> Drawable>() // of the current page
    private val custom by lazy { CustomMedia(this) }
    private var picking = Media.IMAGE
    private var folder: File? = null // null lists the storage volumes
    private var entries = listOf<Entry>()
    private var filePage = 0
    private val fileTiles = HashMap<Tile, File>()
    private val previews = HashMap<File, Drawable>() // of the current page
    private var windowSpec: WindowSpec? = null
    private var dockTiles = listOf<Tile>()
    private var hover: Tile? = null
    private var message = ""
    private var messageUntil = 0L
    private var making: LayoutMaker? = null // the button layout being made
    private val binding get() = making != null
    private var setup: SetupStep? = null // the first-run setup step shown, or null when it is done
    private var root = Root.MISSING // main thread only
    private val prefs by lazy { getSharedPreferences("controls", Context.MODE_PRIVATE) }
    private val vrChoices by lazy { getSharedPreferences("vrApps", Context.MODE_PRIVATE) } // by package, only where changed
    private val declaredVr = HashMap<String, Boolean>() // by package, as reading manifests is slow
    private val settings by lazy { getSharedPreferences("settings", Context.MODE_PRIVATE) }
    private val session by lazy {
        val store = getSharedPreferences("session", Context.MODE_PRIVATE)
        SessionKeeper(store.getString("windows", null)) { store.edit().putString("windows", it).apply() }
    }
    private val painter by lazy { UiPainter(this) }

    private val lens by lazy { Slider(settings.getFloat("lens", Lens.DEFAULT)) }
    private val brightness by lazy { Slider(settings.getFloat("brightness", DEFAULT_BRIGHTNESS)) }
    private var usedBrightness = 0f // the slider's value that was last looked at
    private var phoneBrightness = true // the phone's own is used, not the slider's
    private val audio by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val maxVolume by lazy { audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC) }
    private val volume by lazy { Slider(0f, 1f / maxVolume.coerceAtLeast(1)) }
    private var volumeNow = 0 // Android's, which the slider stands at
    private val sliders by lazy { listOf(lens, brightness, volume) }
    private var sliderMoved = 0L // when one last moved, until that is saved
    private var sliderDrawn = 0L

    private val music by lazy { MusicControl(this) { renderQuick() } } // follows the players only on the quick settings page
    private val timer = QuickTimer()
    private var timerShown = 0L // the seconds on the page
    private val timerSound = TimerSound()
    private var timerRings = false
    private val timerAlarm by lazy {
        PendingIntent.getBroadcast(this, 0, Intent(TIMER_DUE).setPackage(packageName), PendingIntent.FLAG_IMMUTABLE)
    }
    /** Rings on time while VR is not in sight and draws nothing. */
    private val timerDue = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = checkTimer()
    }

    private val windowSizes by lazy { getSharedPreferences("windowSizes", Context.MODE_PRIVATE) } // percent by package, unless normal
    private val layouts by lazy {
        val store = getSharedPreferences("layouts", Context.MODE_PRIVATE)
        LayoutBook(store.getString("layouts", null)) { store.edit().putString("layouts", it).apply() }
    }
    private var layoutPage = 0
    private var chosen: Layout? = null // the saved layout that the user looks at
    private var viewerBefore: Viewer? = null // to return to if a viewer from a link is not kept
    private var trialUntil = 0L // when that happens, or 0
    private var gazeX = 0f // where the gaze meets the window, in panel pixels

    // Photos and videos of the phone.
    private val mediaLibrary by lazy { MediaLibrary(this) }
    private val mediaMemory by lazy {
        val store = getSharedPreferences("media", Context.MODE_PRIVATE)
        MediaMemory(store.getString("memory", null)) { store.edit().putString("memory", it).apply() }
    }
    /** They stand in the app grid like apps. */
    private val photosApp by lazy { App("VR Photos", "$packageName/photos", false) { getDrawable(R.drawable.ic_image)!! } }
    private val videosApp by lazy { App("VR Videos", "$packageName/videos", false) { getDrawable(R.drawable.ic_video)!! } }
    private val marketApp by lazy { App("Marketplace", "$packageName/market", false) { getDrawable(R.drawable.ic_market)!! } }
    private val store by lazy { MarketStore(this, { hash, file -> (helper != null).also { if (it) send("P $hash ${file.path}") } },
        ::marketChanged, { toast(it); repaintDock() }, ::marketInstalled) }
    private var storeUsed = false // so that closing does not create it
    private val marketTiles = HashMap<Tile, MarketApp>() // of the current page
    private var chosenApp: String? = null // the package whose page is open
    private val photos = Gallery()
    private val videos = Gallery()
    private var filming = false // the grid shows videos, not photos
    private val gallery get() = if (filming) videos else photos
    private var listing = false // Android's list is being read
    private val mediaTiles = HashMap<Tile, MediaItem>() // of the current page
    private var viewing: MediaItem? = null // the photo or video that is open
    private var look: MediaLook? = null // how it is shown, once it is known
    private var mediaPanel: Curved? = null // what a flat one is on
    private var loadingPhoto = false // the one shown is still another
    private var zoom = 0 // index in Projection.ZOOMS
    private var playAgain = false // when the user returns to the video
    private var mediaChecked = 0L
    private var placeSaved = 0L
    private var mediaLine = "" // shown above the bar
    private val winding = Winding()
    private val player by lazy { VideoPlayer(this, ::playerChanged) { toast(it); repaintDock() } }
    private val homeScene = HomeScene { later { toast(it); repaintDock() } }
    private val mediaScene = MediaScene({ surface, old ->
        runOnUiThread {
            if (isDestroyed) surface?.release() else player.setSurface(surface)
            old?.release()
        }
    }) { later { viewing?.let { if (!it.video) loadPhoto(it) } } }

    private val pc by lazy { PcVr(this) { pcChanged() } }
    private val pcFocus = PcFocus()
    private var pcAnnounced = false // the PC on the cable is known to the user
    private var pcPlays = false // the controllers are the PC's hands, and not for the menus
    private var refreshRate = 60f

    private val theatre = Theatre()
    /** Whether the browser or a video is on the cinema screen now. A menu over it is shown at home. */
    private val inTheatre get() = (page == Page.BROWSER || page == Page.MEDIA) && windowSpec == null && Theatre.inside(theatre.time)
    /** Whether there is a picture that the bar and the dots should not disturb. */
    private val watching get() = inTheatre || page == Page.MEDIA && look != null && windowSpec == null ||
        page == Page.PCVR && windowSpec == null

    private val dwell = Dwell()
    private var spot: Spot? = null
    private var gazed: Any? = null // the Tile or Spot under the gaze
    private var looked: Tile? = null
    private var clicked: Tile? = null // selected by gaze or tap, and not looked away from since

    private var ambient: MediaPlayer? = null
    private var resumed = false
    private var running = false
    private var lastFrame = 0L
    private var minute = ""
    private val frame: Choreographer.FrameCallback = Choreographer.FrameCallback { now ->
        if (running) {
            onFrame(if (lastFrame == 0L) 0f else ((now - lastFrame) / 1e9f).coerceAtMost(0.1f))
            lastFrame = now
            if (running) nextFrame()
        }
    }

    // Drawing the menus takes long enough to hold up head tracking, so that has a thread of its own.
    private val trackingThread = HandlerThread("head-tracking", android.os.Process.THREAD_PRIORITY_URGENT_DISPLAY)
    private val tracking by lazy { trackingThread.start(); Handler(trackingThread.looper) }
    private val displays by lazy { getSystemService(Context.DISPLAY_SERVICE) as DisplayManager }
    // Turning from one landscape to the other tells the activity nothing.
    private val displayChanges = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) {}
        override fun onDisplayRemoved(id: Int) {}
        override fun onDisplayChanged(id: Int) { if (id == Display.DEFAULT_DISPLAY) readDisplay() }
    }
    private val inputs by lazy { getSystemService(Context.INPUT_SERVICE) as InputManager }
    private val inputChanges = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(id: Int) {}
        override fun onInputDeviceChanged(id: Int) {}
        override fun onInputDeviceRemoved(id: Int) { // its releases may never come
            hatX = 0; hatY = 0; stickX = 0; stickY = 0
            letGo("")
            stickMoved(0f, 0f)
            pc.session.hands.clear()
        }
    }
    private val io = Executors.newSingleThreadExecutor()
    private val files = Executors.newSingleThreadExecutor() // listing, reading and copying the user's files
    @Volatile private var previewRound = 0 // a new round abandons the previews still being read
    @Volatile private var helper: PrintWriter? = null
    @Volatile private var socket: Socket? = null
    @Volatile private var reached = false // a helper took the connection, though it may not have answered yet
    @Volatile private var active = false
    @Volatile private var generation = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = this
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val booted = intent.getBooleanExtra(BOOTED, false)
        // Only a lock screen without PIN or pattern goes away by this.
        @Suppress("DEPRECATION")
        if (booted) window.addFlags(WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD or WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON)
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(BOOT_NOTICE)
        volumeControlStream = AudioManager.STREAM_MUSIC
        sensors = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        renderer = VrRenderer(tracker, { web ->
            runOnUiThread {
                browserSurface = web
                browser?.setSurface(web)
            }
        }, mediaScene, pc.scene, homeScene)
        pc.session.bitrate = settings.getInt("pcBitrate", 0)
        pc.setWidths(settings.getInt("pcVideo", 0), settings.getInt("pcVideoWifi", 0))
        pc.wifiOn = settings.getBoolean("pcWifi", true)
        renderer.lens = lens.value
        readVolume()
        renderer.viewer = Viewer.load(settings.getString("viewer", null))
        view = GLSurfaceView(this)
        view.setEGLContextClientVersion(2)
        view.preserveEGLContextOnPause = true
        view.setRenderer(renderer)
        // A screen tap is the Cardboard viewer's button: press what you look at, otherwise recenter.
        view.setOnClickListener { if (steering.moving) drop() else if (gazed != null) { dwell.consume(); gazeClick() } else recenter() }
        view.setOnTouchListener { _, event -> touchpadMouse(event) } // the activity gets no events for the overlay
        view.setOnGenericMotionListener { _, event -> touchpadMouse(event) }
        stage = FrameLayout(this).apply { setBackgroundColor(Color.BLACK); addView(view) }
        setContentView(stage)
        readBrightness()
        PopupService.client = alerts
        inputs.registerInputDeviceListener(inputChanges, null)
        registerReceiver(leaving, IntentFilter(Intent.ACTION_CLOSE_SYSTEM_DIALOGS).apply { addAction(Intent.ACTION_SCREEN_OFF) })
        registerReceiver(timerDue, IntentFilter(TIMER_DUE))
        loadBackdrop()
        if (prefs.all.isNotEmpty() && !LayoutMaker.usable(prefs.all.values)) prefs.edit().clear().apply()
        if (!settings.getBoolean("setup", false)) setup = SetupStep.WELCOME
        startAmbient()
        loadApps()
        if (setup == null && toReopen().isNotEmpty()) page = Page.SESSION
        render()
        // Answer these before putting the phone in the viewer. Storage is asked for once, for the file picker and downloads.
        // When only reading is allowed, Android adds saving without asking again.
        val asked = settings.getBoolean("askedStorage", false)
        // Coming back from a VR app, when the phone starts, or when Android had closed this, it may be in the viewer.
        // Opening an app window asks when it must.
        if (booted || savedInstanceState != null || intent.getBooleanExtra(RETURNING, false)) return
        if (if (canReadFiles()) canSaveFiles() else asked) askProjection()
        else requestPermissions(STORAGE, STORAGE_AT_START)
    }

    private fun later(run: () -> Unit) = runOnUiThread { if (!isDestroyed) run() }

    private val alerts = object : AlertClient {
        override fun servicesChanged() = later {
            overlayFailed = false
            updateOverlay()
            if (page == Page.QUICK && active) music.start()
        }
        override fun popup(popup: Popup?) = later { showPopup(popup) }
        override fun launcherShown() = later { if (stopped) leave() }
        override fun message(text: String) = later { if (overlay != null) { toast(text); repaintDock() } }
        override fun notice(notice: Notice, comesUp: Boolean) = later { noticed(notice, comesUp) }
        override fun noticeGone(key: String) = later {
            if (notice?.key == key) hideNotice()
            if (page == Page.NOTICES) { refreshNotices(); render() }
        }
    }

    /** The phone's Home, recent apps and power buttons. The overlay would otherwise hide what they open. */
    private val leaving = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_SCREEN_OFF || intent.getStringExtra("reason") in setOf("homekey", "recentapps")) leave()
        }
    }

    /** Only registered while [active]. */
    private val batteryChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = readBattery(intent)
    }

    private fun readBattery(intent: Intent) {
        battery = BatteryReading.of(intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1),
            intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1),
            intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE),
            intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0),
            intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1) == BatteryManager.BATTERY_STATUS_CHARGING)
    }

    private fun leave() { setAway(true); updateOverlay() }

    /** The helper must know: while VR is not in sight, new tasks belong on the phone's screen. */
    private fun setAway(now: Boolean) {
        if (away == now) return
        away = now
        if (!now) inVrApp = false
        tellSight()
    }

    private fun tellSight() = send(if (away) "V 0" else "V 1")

    /**
     * Puts the view above everything on the phone's screen, or back into the activity. Popups must not be hidden
     * unless they can be shown in VR, so it needs both services.
     */
    private fun updateOverlay() {
        val service = PopupService.current
        val wanted = active && !away && !isFinishing && !overlayFailed && service != null && NoticeService.current != null
        if (overlay != null && (!wanted || service !== overlayOwner)) lower()
        if (wanted && overlay == null) raise(service!!)
        watchPopups()
        if (overlay == null) {
            showPopup(null)
            if (stopped) { browser?.pause(); restMedia() }
            if (active && stopped && windows.isEmpty()) release()
        }
        if (page == Page.MEDIA && inSight) player.restore()
        showPc()
    }

    /** The view gets a new surface and graphics context by this, which the renderer handles like a lost one. */
    private fun raise(service: PopupService) {
        val manager = service.getSystemService(Context.WINDOW_SERVICE) as WindowManager // only its own may add the window
        @Suppress("DEPRECATION")
        val size = Point().also { windowManager.defaultDisplay.getRealSize(it) }
        val params = WindowManager.LayoutParams(maxOf(size.x, size.y), minOf(size.x, size.y),
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            // Without the focus, so keys go where they would without it.
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT) // the view draws behind its window
        params.gravity = Gravity.TOP or Gravity.LEFT
        params.screenOrientation = ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE // also over a portrait app
        params.title = "OpenCardboardLink"
        if (Build.VERSION.SDK_INT >= 28)
            params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        if (Build.VERSION.SDK_INT >= 30) params.fitInsetsTypes = 0
        params.screenBrightness = wantedBrightness()
        stage.removeView(view)
        try {
            manager.addView(view, params)
            overlay = manager
            overlayOwner = service
        } catch (e: RuntimeException) {
            overlayFailed = true
            stage.addView(view)
            toast("Popups stay on the phone's screen: ${e.message}")
            repaintDock()
        }
    }

    private fun lower() {
        val manager = overlay ?: return
        overlay = null
        overlayOwner = null
        try { manager.removeViewImmediate(view) } catch (e: IllegalArgumentException) {} // went with the service
        stage.addView(view)
    }

    private fun watchPopups() {
        val service = PopupService.current ?: return
        // The helper gives other apps' screens a window on Android 6 and 7, which takes it a moment.
        val patience = if (Build.VERSION.SDK_INT < 26 && helper != null) 1500L else 400L
        service.watch(if (overlay == null) null
            else PopupService.Watch(launchers().toSet(), windows.map { it.pkg }.toSet(), patience))
    }

    private fun launchers() =
        packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME), 0)
            .filter { it.priority >= 0 } // Android's stand-in during startup belongs to its Settings
            .map { it.activityInfo.packageName }.distinct()

    private fun showPopup(next: Popup?) {
        val old = popup
        if (next != null && overlay == null || next == null && old == null) return
        popup = next
        if (next != null && old != null && next.id == old.id && next.card.same(old.card)) return
        if (next?.id != old?.id) {
            popupPage = 0
            releaseTouch()
            drop()
            steering.stop()
            // The browser's own pointer cannot reach a popup, so the stick changes over.
            if (page == Page.BROWSER) { cursor.stick(0f, 0f); browserPointer.stick(0f, 0f); hidePointer() }
        }
        layoutAlert()
    }

    private fun closePopup() {
        val closing = popup ?: return
        backIgnored = SystemClock.uptimeMillis() + 600
        PopupService.current?.close(closing)
    }

    private fun noticed(next: Notice, comesUp: Boolean) {
        val shown = notice
        if (shown?.key == next.key) { notice = next; layoutAlert() } // the text of a call changes, for example
        else if (comesUp && overlay != null) {
            if (shown?.urgent == true && !next.urgent) { toast("${labelOf(next.pkg)}: ${next.title}"); repaintDock() }
            else { notice = next; noticeUntil = SystemClock.uptimeMillis() + NOTICE_MILLIS; layoutAlert() }
        }
        // Others only change on the page when it is opened again, so that a selection is not lost.
        if (page == Page.NOTICES && notices.none { it.key == next.key }) { refreshNotices(); render() }
    }

    private fun hideNotice() {
        if (notice?.key == TIMER_DUE && timer.state == QuickTimer.State.RINGING) { timer.reset(); timerChanged() }
        notice = null
        layoutAlert()
    }

    /** Lays out and draws the popup, or else the notification that came up. */
    private fun layoutAlert() {
        val dialog = popup
        val card = notice
        val source: Any? = dialog?.id ?: card?.key
        val old = layout?.takeIf { source == shownAlert }
        fun close(run: () -> Unit) = Tile(0f, 0f, 64f, 64f, "Close popup", R.drawable.ic_close, Tile.Kind.ARROW, run = run)
        // Buttons look up what they do when pressed, as the tiles may be kept while the popup is read again.
        val next = if (dialog != null) PopupLayout.dialog(
                Card(dialog.card.lines, dialog.card.choices.mapIndexed { i, choice ->
                    Choice(choice.label) { popup?.card?.choices?.getOrNull(i)?.run?.invoke() }
                }), popupPage, { popupPage++; layoutAlert() }, close { closePopup() })
            else if (card != null) PopupLayout.notice(card.title + "\n" + card.text, noticeChoices(card) { notice }, close { hideNotice() })
            else null
        if (source != shownAlert && source != null) placePopup(aim(Pose.forward(renderer.view)).first)
        shownAlert = source
        val highlighted = hover?.takeIf { it in layout?.tiles.orEmpty() }
        layout = next?.keeping(old)
        if (highlighted != null && highlighted !in layout?.tiles.orEmpty())
            hover = if (old == null) null else layout?.tiles?.firstOrNull { it.label == highlighted.label }
        renderer.popupY = if (dialog == null) NOTICE_RAISE else 0f
        repaintPopup()
    }

    private fun placePopup(yaw: Float) { renderer.popupYaw = yaw }

    private fun repaintPopup() {
        val pkg = popup?.pkg ?: notice?.pkg
        renderer.popup = layout?.let { painter.popup(labelOf(pkg!!), it, hover) }
    }

    /** Where a direction meets the popup, or null. */
    private fun hitPopup(direction: FloatArray): Pair<Float, Float>? {
        val shown = layout ?: return null
        val (yaw, y) = aim(direction)
        return POPUP_SHAPE.locate(wrap(yaw - renderer.popupYaw), y / WORKSPACE_RADIUS, renderer.popupY)
            .takeIf { it.first in 0f..1f && it.second in 0f..1f && shown.covers(it.second) }
    }

    private fun labelOf(pkg: String) =
        try { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }
        catch (e: PackageManager.NameNotFoundException) { pkg }

    private fun iconOf(pkg: String) = icons.getOrPut(pkg) {
        try { packageManager.getApplicationIcon(pkg) } catch (e: PackageManager.NameNotFoundException) { packageManager.defaultActivityIcon }
    }

    /** Buttons for a notification. [now] gives its latest version, or null if it is gone. */
    private fun noticeChoices(of: Notice, now: () -> Notice?) =
        listOfNotNull(if (of.open == null) null else Choice("Open") { now()?.let { openNotice(it) } }) +
            of.actions.mapIndexed { i, action -> Choice(action.first) { now()?.let { act(it, i) } } }

    private fun act(on: Notice, index: Int) {
        val action = on.actions.getOrNull(index) ?: return
        if (notice === on) hideNotice()
        sendIntent(action.second)
        if (page == Page.NOTICE) open(Page.NOTICES)
    }

    private fun sendIntent(intent: PendingIntent) =
        try { intent.send(); true } catch (e: PendingIntent.CanceledException) { toast("That is no longer available"); repaintDock(); false }

    /** Opens what a notification is about. The helper gives it a window on Android 6 and 7. */
    private fun openNotice(from: Notice) {
        val intent = from.open ?: return
        if (notice === from) hideNotice()
        fun follow(): Boolean = sendIntent(intent).also { if (it && from.closesWhenOpened) NoticeService.current?.cancelNotification(from.key) }
        val app = apps.firstOrNull { it.pkg == from.pkg }
        // Later versions would open it on the phone's screen, so there the app itself is opened in a window.
        if (app != null && (Build.VERSION.SDK_INT >= 26 || opensInVr(app))) return launchApp(app)
        if (Build.VERSION.SDK_INT >= 26) { follow(); return }
        if (helper == null) { toast(NEEDS_HELPER); return repaintDock() }
        withProjection { if (follow()) windows.lastOrNull { it.pkg == from.pkg }?.let { toFront(it); go(Page.APP) } }
    }

    private fun refreshNotices() { notices = NoticeService.current?.active() ?: emptyList() }

    private fun noticesSpec(): WindowSpec {
        val on = NoticeService.current != null
        val pages = pageCount(notices.size, ROWS_PER_PAGE)
        noticePage = noticePage.coerceIn(0, pages - 1)
        appIcons.clear()
        val rows = notices.drop(noticePage * ROWS_PER_PAGE).take(ROWS_PER_PAGE).mapIndexed { i, item ->
            Tile(100f, 136f + i * 152f, 1080f, 138f, item.title.ifEmpty { labelOf(item.pkg) }, kind = Tile.Kind.ROW) {
                reading = item
                go(Page.NOTICE)
            }.also { tile ->
                tile.detail = item.text.replace('\n', ' ')
                appIcons[tile] = { iconOf(item.pkg) }
            }
        }
        val clear = if (notices.none { it.clearable }) emptyList() else
            listOf(Tile(530f, 28f, 220f, 72f, "Clear all", kind = Tile.Kind.BUTTON) { NoticeService.current?.cancelAllNotifications() })
        return WindowSpec("Notifications", if (on) "${notices.size}" else "Off", rows + arrows(noticePage, pages) + clear,
            heroText = if (!on) "The helper turns this on. Without it, allow it in Android's\nsettings under Notification access." else
                if (notices.isEmpty()) "No notifications" else "", pages = pages, page = noticePage)
    }

    private fun noticeSpec(item: Notice): WindowSpec {
        val choices = noticeChoices(item) { reading }.take(4) + (if (item.clearable)
            listOf(Choice("Dismiss") { NoticeService.current?.cancelNotification(item.key); open(Page.NOTICES) }) else emptyList()) +
            Choice("Back") { open(Page.NOTICES) }
        val pitch = minOf(1200f / choices.size, 314f)
        val time = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date(item.time))
        return WindowSpec(labelOf(item.pkg), time, choices.mapIndexed { i, choice ->
            Tile((PANEL_WIDTH - pitch * choices.size) / 2 + i * pitch + 7f, 680f, pitch - 14f, 80f, choice.label, kind = Tile.Kind.BUTTON, run = choice.run)
        }, R.drawable.ic_alerts, Alerts.wrap(item.title + "\n" + item.text, 58, 4).joinToString("\n"))
    }

    private fun canReadFiles() =
        checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    private fun canSaveFiles() =
        checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, results: IntArray) {
        if (requestCode == STORAGE_AT_START) {
            settings.edit().putBoolean("askedStorage", true).apply()
            askProjection()
        } else if (requestCode == STORAGE_FOR_PICKER) {
            if (canReadFiles()) openPicker(picking)
            else storageRefused()
        } else if (requestCode == STORAGE_FOR_VIEWER) {
            if (canReadFiles()) importViewer() else storageRefused()
        } else if (requestCode == STORAGE_FOR_GALLERY) {
            if (canReadFiles()) openGallery(filming) else storageRefused()
        }
    }

    private fun storageRefused() { toast("Allow storage in Android's settings for this app"); repaintDock() }

    private fun askProjection() {
        if (!needsProjection) return
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        asking = true
        startActivityForResult(manager.createScreenCaptureIntent(), 1)
    }

    private fun startAmbient() {
        ambient?.release()
        ambient = null
        homeSound?.let {
            try { ambient = custom.player(false, it); return }
            catch (e: Exception) { toast("The sound of your home cannot be played: ${e.message}") }
        }
        if (custom.hasAudio) {
            try { ambient = custom.player(true); return }
            catch (e: Exception) { toast("Your audio cannot be played: ${e.message}") }
        }
        try { ambient = custom.player(false) } catch (e: Exception) { toast("Ambient sound unavailable: ${e.message}") }
    }

    /** The scene around the viewer, or null for a picture: the user's own, or else the bundled one. */
    private val scene get() = Scene.load(settings.getString("scene", null))

    /** Whether the surroundings are the user's own home. */
    private val homeChosen get() = settings.getString("scene", null) == HOME_SCENE && custom.hasHome
    private var traveler: Traveler? = null // where the user is in it, if there is a model
    private var homeSound: File? = null

    /** Shows a home, or for null takes the last one away. */
    private fun enter(home: CustomMedia.Home?) {
        traveler = home?.traveler
        traveler?.let { renderer.homeMatrix = it.matrix() }
        renderer.arc = null
        renderer.home = home?.model
        val before = homeSound
        homeSound = home?.sound
        if (before != homeSound || before != null) startAmbient()
    }

    private fun useHome() {
        settings.edit().putString("scene", HOME_SCENE).apply()
        loadBackdrop()
        render()
    }

    /** The way the right Joy-Con points, or null while it shows no ray. */
    private fun rightHand() = renderer.hands.firstOrNull { !it.left && it.shown && it.end != null }

    /**
     * Whether a push of the right Joy-Con's stick moves the user in their home: up throws a teleport beam, and
     * sideways turns. Without a ray, or on a page, window or slider, the stick does what it always does.
     */
    private fun travels(token: String): Boolean {
        val traveler = traveler ?: return false
        val (axis, sign) = Travel.push(token) ?: return false
        if (!renderer.homeSeen || setup != null || touching || held != null) return false
        val hand = rightHand() ?: return false
        if (hand.active && (onWeb || hover?.kind == Tile.Kind.SLIDER && beam.on || appOpen && windowAt(cursor.direction()) != null)) return false
        if (axis == Travel.UP) { if (sign > 0) traveler.begin() }
        else if (!traveler.aiming) { traveler.snap(sign); moved(traveler) }
        return true
    }

    private fun moved(traveler: Traveler) {
        renderer.homeMatrix = traveler.matrix()
        renderer.movedAt = SystemClock.elapsedRealtime()
    }

    /** The teleport beam follows the hand. Once per frame. */
    private fun aimTravel() {
        val traveler = traveler?.takeIf { it.aiming }
        val hand = if (traveler == null || !renderer.homeSeen || hidden) null else rightHand()
        if (hand == null) traveler?.cancel()
        renderer.arc = if (hand == null || traveler == null) null
            else traveler.aim(hand.tip, FloatArray(3) { -hand.matrix[8 + it] })
    }

    private fun useScene(next: Scene?) {
        settings.edit().apply { if (next == null) remove("scene") else putString("scene", next.key) }.apply()
        loadBackdrop()
        render()
    }

    private fun loadBackdrop() = inBackground("The background cannot be shown", {
        if (homeChosen) try {
            val home = custom.openHome()
            renderer.backdrop = home.sky ?: custom.sceneImage(Scene.DARK)
            later { if (homeChosen) enter(home) }
            return@inBackground false
        } catch (e: OutOfMemoryError) { throw IOException("not enough memory for your home") }
        later { if (!homeChosen && (renderer.home != null || homeSound != null)) enter(null) }
        val drawn = scene
        val chosen = if (drawn != null) custom.sceneImage(drawn)
            else try { custom.loadImage() } catch (e: OutOfMemoryError) { null }
        renderer.backdrop = chosen ?: custom.defaultImage()
        chosen == null && custom.hasImage
    }) { failed -> if (failed) { toast("Your image cannot be shown"); repaintDock() } }

    /** Runs [work] on the file thread, then [done] with its result on the main thread. */
    private fun <T> inBackground(failure: String, work: () -> T, done: (T) -> Unit) {
        fun report(why: String?) = later { toast("$failure: $why"); repaintDock() }
        files.execute {
            try {
                val result = work()
                later { done(result) }
            } catch (e: Exception) { report(e.message) } catch (e: OutOfMemoryError) { report("not enough memory") }
        }
    }

    private fun openPicker(media: Media) {
        picking = media
        if (canReadFiles()) openFolder(Environment.getExternalStorageDirectory())
        else requestPermissions(STORAGE, STORAGE_FOR_PICKER)
    }

    /** Phone storage first, then any SD card. */
    private fun volumes() = listOf(Environment.getExternalStorageDirectory()) +
        getExternalFilesDirs(null).drop(1).filterNotNull().map { File(it.path.substringBefore("/Android/")) }

    private fun openFolder(next: File?) {
        val media = picking
        val from = page
        inBackground("Cannot open the folder", {
            if (next == null) volumes().map { Entry(it, true) } else listFolder(next, media)
        }) { found ->
            if (page != from) return@inBackground // the user has gone elsewhere
            if (found == null) { toast("This folder cannot be read"); return@inBackground repaintDock() }
            folder = next
            entries = found
            showFiles(0)
        }
    }

    private fun showFiles(at: Int) {
        filePage = at
        previews.clear()
        val round = ++previewRound
        val focused = hover != null // by a controller or gaze select; otherwise nothing is highlighted
        go(Page.PICKER)
        if (focused) focus(windowSpec!!.tiles.firstOrNull())
        if (picking != Media.IMAGE) return
        val images = entries.drop(at * TILES_PER_PAGE).take(TILES_PER_PAGE).filter { !it.folder }
        images.forEachIndexed { i, entry ->
            files.execute {
                if (round != previewRound) return@execute
                val preview = try { BitmapDrawable(resources, readJpeg(entry.file, 320, 320)) }
                    catch (e: Exception) { null } catch (e: OutOfMemoryError) { null } // keeps the plain icon
                runOnUiThread {
                    if (round == previewRound && page == Page.PICKER) {
                        if (preview != null) previews[entry.file] = preview
                        if (i % 5 == 4 || i == images.size - 1) repaintWindow()
                    }
                }
            }
        }
    }

    /** One folder up, then the list of storage volumes if there are several, then out of the picker. */
    private fun folderUp() {
        val current = folder
        val roots = volumes()
        if (current == null || current in roots && roots.size < 2) go(Page.BACKGROUND)
        else openFolder(if (current in roots) null else current.parentFile)
    }

    private fun choose(file: File) {
        val media = picking
        toast("Loading ${file.name}")
        go(Page.BACKGROUND)
        if (media == Media.HOME) return inBackground("${file.name} cannot be used", { custom.importHome(file) }) { home ->
            settings.edit().putString("scene", HOME_SCENE).apply()
            renderer.backdrop = home.sky ?: renderer.backdrop
            if (home.sky == null) files.execute { val dark = custom.sceneImage(Scene.DARK); if (homeChosen) renderer.backdrop = dark }
            enter(home)
            toast(if (home.traveler != null) "Welcome to ${home.spec.name}" else "${home.spec.name} is shown all around")
            render()
        }
        inBackground("${file.name} cannot be used", {
            if (media == Media.IMAGE) {
                renderer.backdrop = custom.importImage(file)
                settings.edit().remove("scene").apply() // only now, so a damaged image changes nothing
                later { if (renderer.home != null || homeSound != null) enter(null) }
            } else custom.importAudio(file)
        }) {
            if (media == Media.AUDIO) startAmbient()
            val silent = media == Media.AUDIO && !settings.getBoolean("sound", true)
            toast(if (silent) "Background audio changed, but sound is off" else "Background ${media.name.lowercase()} changed")
            render()
        }
    }

    /** Uses a viewer from now on, or the standard lens for null. */
    private fun useViewer(viewer: Viewer?) {
        trialUntil = 0L
        val edit = settings.edit()
        if (viewer == null) edit.remove("viewer") else edit.putString("viewer", viewer.save())
        edit.apply()
        renderer.viewer = viewer
        val name = viewer?.name ?: "Standard"
        toast(if (viewer == null || renderer.fits(viewer)) "Viewer: $name" else "$name does not fit this screen: Standard is used")
        render()
    }

    /** Shows a viewer from a link. It can make the picture unusable, so it is only kept if the user says so in time. */
    private fun tryViewer(viewer: Viewer) {
        if (!renderer.fits(viewer)) return useViewer(viewer)
        if (trialUntil == 0L) viewerBefore = renderer.viewer
        trialUntil = SystemClock.uptimeMillis() + TRIAL_MILLIS
        renderer.viewer = viewer
        go(Page.VIEWER_TRIAL)
    }

    private fun endTrial(keep: Boolean) {
        useViewer(if (keep) renderer.viewer else viewerBefore)
        if (page == Page.VIEWER_TRIAL) open(Page.BROWSER)
    }

    /** Uses the viewer that a Cardboard app saved on the phone. */
    private fun importViewer() {
        if (!canReadFiles()) return requestPermissions(STORAGE, STORAGE_FOR_VIEWER)
        inBackground("The saved viewer cannot be read", {
            val file = File(Environment.getExternalStorageDirectory(), Viewer.FILE)
            if (file.isFile && file.length() <= Viewer.MAX_FILE) Viewer.fromFile(file.readBytes()) else null
        }) { found ->
            if (found != null) useViewer(found)
            else { toast("No viewer saved by a Cardboard app was found"); repaintDock() }
        }
    }

    private fun viewerSpec(): WindowSpec {
        val current = renderer.viewer
        fun choice(i: Int, label: String, viewer: Viewer?) =
            card(i, 4, label, R.drawable.ic_viewer, viewer == current, 150f, 220f) { useViewer(viewer) }
        val cards = listOf(choice(0, "Standard", null)) +
            Viewer.PRESETS.mapIndexed { i, viewer -> choice(i + 1, viewer.name, viewer) } +
            card(3, 4, "Cardboard app", R.drawable.ic_folder, y = 150f, h = 220f) { importViewer() }
        return WindowSpec("Viewer", current?.name ?: "Standard", cards, heroText =
            if (current != null && !renderer.fits(current)) "This viewer does not fit this screen, so Standard is used."
            else "Choose the viewer whose picture looks right.\n\"Cardboard app\" uses the one saved by Google's app.\n" +
                "A viewer's own link also works, in the browser.")
    }

    private fun background(): WindowSpec {
        val current = scene
        val choices = (listOf<Scene?>(null) + Scene.values()).mapIndexed { i, choice ->
            Tile(46f + i * 200f, 200f, 188f, 220f, choice?.label ?: "Picture", R.drawable.ic_image, active = !homeChosen && choice == current) {
                useScene(choice)
            }
        } + Tile(1046f, 200f, 188f, 220f, "3D home", R.drawable.ic_home, active = homeChosen) {
            if (custom.hasHome) useHome() else openPicker(Media.HOME)
        }
        val buttons = ArrayList<Pair<String, () -> Unit>>()
        buttons.add("Choose image" to { openPicker(Media.IMAGE) })
        buttons.add("Choose audio" to { openPicker(Media.AUDIO) })
        buttons.add("Choose home" to { openPicker(Media.HOME) })
        if (custom.hasImage) buttons.add("Default image" to { custom.removeImage(); useScene(null) })
        if (custom.hasAudio) buttons.add("Default audio" to { custom.removeAudio(); startAmbient(); render() })
        val wide = min(290f, 1204f / buttons.size)
        return WindowSpec("Background", if (homeChosen) "Your home" else current?.label ?: if (custom.hasImage) "Your picture" else "Default picture",
            choices + buttons.mapIndexed { i, (label, run) ->
                Tile((PANEL_WIDTH - buttons.size * wide + 14f) / 2 + i * wide, 480f, wide - 14f, 80f, label, kind = Tile.Kind.BUTTON, run = run)
            })
    }

    private fun picker(): WindowSpec {
        val pages = pageCount(entries.size)
        fileTiles.clear()
        val tiles = entries.drop(filePage * TILES_PER_PAGE).take(TILES_PER_PAGE).mapIndexed { i, entry ->
            val icon = if (entry.folder) R.drawable.ic_folder else when (picking) {
                Media.IMAGE -> R.drawable.ic_image; Media.AUDIO -> R.drawable.ic_music; Media.HOME -> R.drawable.ic_home
            }
            gridTile(i, if (folder == null) volumeName(entry.file) else entry.file.name, Tile.Kind.FILE, icon, entry.folder) {
                if (entry.folder) openFolder(entry.file) else choose(entry.file)
            }.also { fileTiles[it] = entry.file }
        }
        val up = Tile(530f, 28f, 220f, 72f, "Up", kind = Tile.Kind.BUTTON) { folderUp() }
        val name = folder?.let { if (it in volumes()) volumeName(it) else it.name } ?: "Storage"
        return WindowSpec("Choose ${picking.label}", name, tiles + arrows(filePage, pages) + up,
            heroText = if (entries.isEmpty()) "No folders or ${picking.label} files here" else "", pages = pages, page = filePage)
    }

    private fun volumeName(root: File) = if (root == Environment.getExternalStorageDirectory()) "Phone storage" else "SD card"

    /** The ambience plays in the home environment, quietly behind the browser and not over apps. */
    private fun updateAmbient() {
        val player = ambient ?: return
        val play = resumed && !appOpen && !theatre.open && viewing?.video != true && !pcFocus.playing && settings.getBoolean("sound", true)
        val volume = if (page == Page.BROWSER) 0.2f else 0.8f
        player.setVolume(volume, volume)
        if (play != player.isPlaying) { if (play) player.start() else player.pause() }
    }

    private fun loadApps() {
        fun starters(category: String) =
            packageManager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(category), 0)
        val vr = VrApps.CATEGORIES.flatMap { starters(it) }
        val vrPackages = vr.map { it.activityInfo.packageName }.toSet()
        val normal = starters(Intent.CATEGORY_LAUNCHER)
        // Some VR apps have no launcher icon.
        val hidden = vr.distinctBy { it.activityInfo.packageName }
            .filter { app -> normal.none { it.activityInfo.packageName == app.activityInfo.packageName } }
        apps = (normal + hidden)
            .filter { it.activityInfo.packageName != packageName }
            .map { info ->
                val pkg = info.activityInfo.packageName
                App(info.loadLabel(packageManager).toString(), pkg + "/" + info.activityInfo.name,
                    pkg in vrPackages || declaredVr.getOrPut(pkg) { declaresVr(pkg) }) { info.loadIcon(packageManager) }
            }
            .sortedBy { it.label.lowercase() }
        icons.clear() // an update may have changed them
        library.load(listOf(marketApp, photosApp, videosApp) + apps, ::isKnown)
    }

    /** Whether a package is installed, also if it is disabled or on an SD card that is missing now. */
    private fun isKnown(pkg: String) =
        try { packageManager.getPackageInfo(pkg, PackageManager.MATCH_UNINSTALLED_PACKAGES); true }
        catch (e: PackageManager.NameNotFoundException) { false }

    private fun declaresVr(pkg: String): Boolean {
        val info = try { packageManager.getPackageInfo(pkg, PackageManager.GET_CONFIGURATIONS or PackageManager.GET_META_DATA) }
            catch (e: PackageManager.NameNotFoundException) { return false } // just uninstalled
        val required = info.reqFeatures.orEmpty().filter { it.flags and FeatureInfo.FLAG_REQUIRED != 0 }.mapNotNull { it.name }
        return VrApps.declared(required, info.applicationInfo?.metaData?.keySet().orEmpty())
    }

    /** The user's choice, or else what the manifest says. */
    private fun opensInVr(app: App) = vrChoices.getBoolean(app.pkg, app.declared)

    private fun setOpensInVr(app: App, on: Boolean) {
        val edit = vrChoices.edit()
        if (on == app.declared) edit.remove(app.pkg) else edit.putBoolean(app.pkg, on)
        edit.apply()
    }

    private fun toast(text: String) {
        message = text
        messageUntil = SystemClock.uptimeMillis() + TOAST_MILLIS
    }

    /** Makes the current view the front, with the menu and the row of app windows there. Dragged windows stay. */
    private fun recenter() {
        renderer.recenter()
        bar.set(0f)
        renderer.barYaw = 0f
        placeMenu(0f)
        placePopup(0f)
        rowYaw = 0f
        arrange(ordered(), center = rowYaw)
        beam.recenter(0f)
        arms.recenter()
        pc.session.recenter()
    }

    private fun placeMenu(yaw: Float) {
        menuYaw = yaw
        menuGlide = null
        turnMenu(yaw)
    }

    private fun turnMenu(yaw: Float) {
        renderer.menuYaw = yaw
        if (pointerShown) showPointer() // the browser's pointer moves along
    }

    /** The bar can be used facing any way, so a menu that would open out of view opens above the bar instead. */
    private fun faceMenu() { if (abs(wrap(menuYaw - bar.yaw)) > 0.6f) placeMenu(bar.yaw) }

    /** Brings the menu or browser and all app windows to above the bar, which is where the user faces. */
    private fun bringWindows() {
        placePopup(bar.yaw)
        if (windows.isEmpty() && page == Page.HOME && layout == null) { toast("No windows are open"); return repaintDock() }
        releaseTouch()
        drop()
        menuYaw = bar.yaw
        if (inTheatre || page == Page.MEDIA && mediaPanel == null) placeMenu(bar.yaw) // a whole room gliding around the viewer would be unpleasant
        else menuGlide = Glide(renderer.menuYaw, 0f, menuYaw, 0f)
        rowYaw = bar.yaw
        gather(ordered(), rowYaw)
        session.changed()
    }

    private fun go(next: Page) {
        releaseTouch()
        drop()
        steering.stop()
        keyboard = null
        // The stick's release will reach the next page only.
        cursor.stick(0f, 0f)
        browserPointer.stick(0f, 0f)
        sliders.forEach { it.release() }
        winding.release()
        val from = page
        if (viewing != null && next !in MEDIA_PAGES) closeMedia()
        else if (from == Page.MEDIA && next != Page.MEDIA) { playAgain = player.willPlay; player.pause(); savePlace() }
        if (from == Page.GALLERY && next != Page.GALLERY) mediaLibrary.stopThumbnails()
        if (page == Page.QUICK && next != Page.QUICK) music.stop()
        if (page == Page.BROWSER && next != Page.BROWSER) browser?.pause()
        if (next != Page.PICKER) { previewRound++; previews.clear() }
        page = next
        if (from == Page.PCVR && next != Page.PCVR) pcFocus.reset()
        showPc()
        if (next != from) { theatre.close(); showTheatre() }
        if (next == Page.MEDIA && from != Page.MEDIA) { hover = null; returnToMedia() }
        if (next != Page.APP) faceMenu()
        if (next == Page.APP) windows.lastOrNull()?.id?.let { send("F $it") }
        hidePointer()
        render()
    }

    /** Closes the menus: shows the app windows if there are any, or else the offer to reopen earlier ones. */
    private fun home() {
        making = null
        if (session.offered != null) loadApps() // some may be back, such as those on an SD card
        go(if (windows.isNotEmpty()) Page.APP else if (page != Page.SESSION && toReopen().isNotEmpty()) Page.SESSION else Page.HOME)
    }

    /** A dock button. App windows stay open behind the menus. */
    private fun open(next: Page) {
        making = null
        if (next == Page.LIBRARY || next == Page.VR_APPS) { loadApps(); appPage = 0 }
        if (next == Page.LIBRARY) library.open()
        if (next == Page.NOTICES) refreshNotices()
        if (next == Page.QUICK) readVolume()
        if (next == Page.LAYOUTS) { loadApps(); layoutPage = 0 }
        if (next == Page.BROWSER && !openBrowser()) return render()
        go(next)
        if (next == Page.QUICK) music.start()
        if (next == Page.PCVR) checkPc()
    }

    private fun openBrowser(): Boolean {
        val surface = browserSurface ?: run { toast("The browser is not ready yet"); return false }
        return try {
            browser?.resume() ?: run { browser = Browser(this, surface, { toast(it); repaintDock() }, { tryViewer(it) }, { switchPointer() }) { closeBrowser() }
                .also { it.onFullScreen = ::fullScreen } }
            browser?.showPointerOn(steering.pointer)
            true
        } catch (e: RuntimeException) { toast("Browser unavailable: ${e.message}"); false }
    }

    /** A video on a page fills the browser, or no longer does. */
    private fun fullScreen(on: Boolean) {
        if (page != Page.BROWSER) return // the theatre may be used by a video of the phone
        if (on && settings.getBoolean("theatre", true)) theatre.enter()
        else if (!theatre.active) return
        else if (stopped && overlay == null) theatre.close() // nobody sees the lights go up
        else theatre.leave()
        showTheatre()
        if (!isDestroyed) render()
    }

    private fun updateTheatre(seconds: Float) {
        if (!theatre.active && page != Page.MEDIA && page != Page.PCVR) return
        val before = inTheatre
        val busy = browserPointer.moving || page == Page.MEDIA && cursor.moving || touching || layout != null || beam.moving(SystemClock.uptimeMillis())
        theatre.update(seconds, aim(Pose.forward(renderer.view)), busy,
            message.isNotEmpty() || page == Page.MEDIA && onDock, watching)
        showTheatre()
        if (inTheatre != before && pointerShown) showPointer()
    }

    private fun showTheatre() {
        renderer.theatre = theatre.time
        renderer.barAlpha = if (watching) theatre.bar else 1f
        // In PC VR they only help to choose on the bar or a notification with a tap.
        renderer.dotsHidden = watching && if (page == Page.PCVR) theatre.bar == 0f && layout == null else theatre.still
    }

    private fun openGallery(video: Boolean) {
        filming = video
        if (!canReadFiles()) return requestPermissions(STORAGE, STORAGE_FOR_GALLERY)
        listing = true
        val lit = hover != null // by a controller or gaze select; otherwise nothing is highlighted
        go(Page.GALLERY)
        mediaLibrary.list(video, { listing = false; toast("Cannot list the files: $it"); render() }) { found ->
            listing = false
            (if (video) videos else photos).load(found)
            if (page != Page.GALLERY || filming != video) return@list
            showGallery()
            if (lit) focus(windowSpec?.tiles?.firstOrNull())
        }
    }

    /** Draws the grid, then reads its thumbnails. */
    private fun showGallery() {
        val focused = hover != null
        render()
        if (focused && hover == null) focus(windowSpec?.tiles?.firstOrNull())
        mediaLibrary.thumbnails(gallery.onPage.map { it.cover }) { if (page == Page.GALLERY) repaintWindow() }
    }

    private fun gallerySpec(): WindowSpec {
        mediaTiles.clear()
        val what = if (filming) "videos" else "photos"
        val tiles = gallery.onPage.mapIndexed { i, cell ->
            val inside = cell.folder
            gridTile(i, if (inside == null) cell.label else "${cell.label} (${inside.items.size})", Tile.Kind.FILE,
                if (filming) R.drawable.ic_video else R.drawable.ic_image) {
                if (inside == null) openMedia(cell.cover) else { gallery.open(inside); showGallery() }
            }.also { mediaTiles[it] = cell.cover; if (inside != null) it.badge = R.drawable.ic_folder }
        }
        val header = galleryHeader(gallery.order, gallery.folder != null && gallery.folders.size > 1, {
            val lit = hover?.label == gallery.order.label
            gallery.sort(MediaOrder.entries[(gallery.order.ordinal + 1) % MediaOrder.entries.size])
            showGallery()
            if (lit) focus(windowSpec?.tiles?.firstOrNull { it.label == gallery.order.label })
        }) { gallery.back(); showGallery() }
        val status = if (gallery.empty) "" else gallery.folder?.name ?: "Folders"
        return WindowSpec(if (filming) "Videos" else "Photos", status, tiles + arrows(gallery.page, gallery.pages) + header,
            heroText = if (!gallery.empty) "" else if (listing) "Looking for $what" else "Android knows of no $what on this phone",
            pages = gallery.pages, page = gallery.page)
    }

    private fun openMarket() {
        storeUsed = true
        val lit = hover != null
        go(Page.MARKET)
        store.open()
        showMarket()
        if (lit) focus(windowSpec?.tiles?.firstOrNull())
    }

    /** Draws the grid, then reads its icons. */
    private fun showMarket() { render(); store.icons(store.market.onPage) }

    private fun marketSpec(): WindowSpec {
        marketTiles.clear()
        val market = store.market
        val tiles = market.onPage.mapIndexed { i, app ->
            gridTile(i, app.name, Tile.Kind.FILE, R.drawable.ic_market) { keyboard = null; chosenApp = app.pkg; go(Page.MARKET_APP) }.also {
                marketTiles[it] = app
                it.badge = if (market.outdated(app)) R.drawable.ic_download else if (market.installed(app) != null) R.drawable.ic_check else 0
            }
        }
        val header = market.header(::openSearch) { if (keyboard != null && !market.searching) closeSearch() else showMarket() }
        return WindowSpec("Marketplace", store.work?.text ?: market.status(), tiles + arrows(market.page, market.pages) + header,
            heroText = market.emptyText(store.problem), pages = market.pages, page = market.page)
    }

    private fun marketAppSpec(): WindowSpec? {
        val app = store.market.all?.firstOrNull { it.pkg == chosenApp } ?: return null
        val problem = unfit(app, Build.VERSION.SDK_INT, Build.SUPPORTED_ABIS.toList())
        val work = store.work?.takeIf { it.app.pkg == app.pkg }
        val offer = offer(app, store.market.installed(app), problem == null)
        fun button(i: Int, label: String, run: () -> Unit) = Tile(320f + i * 340f, 696f, 300f, 76f, label, kind = Tile.Kind.BUTTON, run = run)
        val main = if (work != null) button(0, "Cancel") { store.cancel() } else if (offer == Offer.NONE) null else button(0, offer.label) {
            if (offer == Offer.OPEN) openInstalled(app) else store.install(app)
        }
        return WindowSpec(app.name, work?.text ?: app.developer, listOfNotNull(main, button(1, "Back") { leaveMarketApp() }),
            R.drawable.ic_market, marketText(app, problem), heroImage = store.icon(app)?.let { BitmapDrawable(resources, it) })
    }

    private fun openInstalled(app: MarketApp) {
        loadApps()
        apps.firstOrNull { it.pkg == app.pkg }?.let { return launchApp(it) }
        toast("${app.name} has no screen that can be opened")
        repaintDock()
    }

    private fun leaveMarketApp() {
        go(Page.MARKET)
        showMarket()
        marketTiles.entries.firstOrNull { it.value.pkg == chosenApp }?.let { focus(it.key) }
    }

    /** The catalog, an icon or the progress is new. */
    private fun marketChanged() {
        if (isDestroyed) return
        if (page == Page.MARKET_APP) {
            // It may have been taken out of the catalog.
            if (store.market.all?.any { it.pkg == chosenApp } == true) renderChoice() else leaveMarketApp()
        } else if (page == Page.MARKET) {
            val focused = hover != null
            render()
            if (focused && hover == null) focus(tiles().firstOrNull())
            if (store.market.onPage.any { it.icon != null && store.needsIcon(it) }) store.icons(store.market.onPage)
        }
    }

    private fun marketInstalled(app: MarketApp) {
        loadApps()
        // The catalog knows it for apps whose manifest does not say so.
        apps.firstOrNull { it.pkg == app.pkg }?.let { if (app.vr && !vrChoices.contains(it.pkg)) setOpensInVr(it, true) }
        if (page == Page.LIBRARY || page == Page.VR_APPS) render()
    }

    private fun openMedia(item: MediaItem) {
        viewing = item
        gallery.show(item)
        zoom = 0
        playAgain = false
        go(Page.MEDIA)
        if (!item.video) return loadPhoto(item)
        mediaScene.hold()
        mediaScene.video = true
        val at = mediaMemory.resume(item)
        if (at > 0) toast("Continues at ${playClock(at)}")
        player.open(item, at)
    }

    /** The photo before stays in view until this one is ready. */
    private fun loadPhoto(item: MediaItem) {
        loadingPhoto = true
        mediaLibrary.photo(item, mediaMemory.format(item), {
            loadingPhoto = false
            setLook(null)
            toast("${item.name} cannot be shown: $it")
            repaintDock()
        }) { photo ->
            loadingPhoto = false
            setLook(MediaLook(false, photo.format, photo.width, photo.height, photo.area, zoom = Projection.ZOOMS[zoom]), photo.image)
        }
    }

    /** Shows the photo or video in this way. The [image] is only for a new photo. */
    private fun setLook(next: MediaLook?, image: Bitmap? = null) {
        look = next
        mediaPanel = next?.takeIf { !it.surrounds }?.panel()
        mediaScene.show(next, image)
        if (page != Page.MEDIA) return
        if (next?.theatre == true) theatre.enter() else if (theatre.active) theatre.close()
        showTheatre()
        if (pointerShown) showPointer()
    }

    /** How to show a video, once its size is known. */
    private fun videoLook(item: MediaItem): MediaLook? {
        val width = player.width
        val height = player.height
        if (width <= 0 || height <= 0) return look // it is being opened again
        val format = mediaMemory.format(item) ?: guessFormat(item.name, width, height, true)
        return MediaLook(true, format, width, height, theatre = format.around == Around.FLAT && settings.getBoolean("theatre", true))
    }

    private fun playerChanged() {
        val item = viewing ?: return
        if (isDestroyed || player.item !== item) return
        val next = videoLook(item)
        if (next != look) setLook(next)
        if (player.state == PlayState.ENDED) savePlace()
        if (page != Page.MEDIA) return
        renewDock()
    }

    /** Draws the bar again. The highlight stays in its place, though the label may be new. */
    private fun renewDock() {
        val old = hover?.takeIf { onDock }
        dockTiles = dock()
        if (old != null) hover = dockTiles.firstOrNull { it.covers(old) }
        repaintDock()
    }

    /** Tells PC VR whether it is on. The PC sends nothing while VR is out of sight. */
    private fun showPc() = pc.show(page == Page.PCVR, inSight)

    private fun checkPc() {
        pc.check(renderer.pcViews(), refreshRate)
        if (pc.present == pcAnnounced) return
        pcAnnounced = pc.present
        if (setup != null) return // its bar has no PC VR
        if (pcAnnounced && page != Page.PCVR) toast(PC_NEWS)
        renewDock()
    }

    /** From [PcAttached]. False if VR has to be opened. */
    fun pcAttached(): Boolean {
        checkPc()
        return !isFinishing && (inSight || inVrApp)
    }

    /** Something about the PC is new. */
    private fun pcChanged() {
        if (page != Page.PCVR || isDestroyed || pcFocus.immersed) return
        val old = hover?.takeIf { it in windowSpec?.tiles.orEmpty() }
        render()
        if (old != null && hover == null) focus(windowSpec?.tiles?.firstOrNull())
    }

    /** Once per frame: shows the page while there is no picture from the PC, and only the picture while there is one. */
    private fun updatePc() {
        if (page != Page.PCVR) return
        if (pcFocus.update(renderer.pcSeen && !pc.status.over, SystemClock.uptimeMillis())) {
            faceMenu()
            render()
            if (pcFocus.immersed) focus(null)
        }
        if (handOver() && pc.session.hands.leaves()) openPcMenu()
    }

    /** Whether the controllers are the PC's hands now. What is held does not stay held where they were before. */
    private fun handOver(): Boolean {
        // A popup needs them, and so does the notification you look at.
        val now = page == Page.PCVR && pcFocus.immersed && !binding && popup == null && inSight && layout?.tiles.orEmpty().none { it === gazed }
        if (now != pcPlays) {
            if (now) {
                letGo("")
                stickMoved(0f, 0f)
                highlight()
            }
            pcPlays = now
            if (!now) pc.session.hands.release("")
        }
        return now
    }

    /** The menu before the picture, which goes on behind it. */
    private fun openPcMenu() {
        pcFocus.openMenu()
        faceMenu()
        render()
        focus(windowSpec?.tiles?.firstOrNull())
    }

    /** The bar's button leads to the menu and back, also for those who only look and tap. */
    private fun pressPcTile() {
        if (page != Page.PCVR) open(Page.PCVR) else if (pcFocus.immersed) openPcMenu() else if (pcFocus.playing) closePcMenu()
    }

    private fun closePcMenu() {
        pcFocus.closeMenu()
        hidePointer()
        render()
        focus(null)
    }

    private fun pcSpec(): WindowSpec? {
        if (pcFocus.immersed) return null
        val step = pc.status.step(pcFocus.playing)
        return WindowSpec(step.title, pc.status.pc ?: "PC VR", pcTiles(step, pc.session.bitrate,
            if (pc.onAir) pc.wifiWidth else pc.videoWidth, wifiLabel(pc.status, pc.wifiOn), ::pressPc), R.drawable.ic_pcvr, pc.status.text(step))
    }

    private fun pressPc(button: PcButton) {
        when (button) {
            PcButton.CONTINUE -> closePcMenu()
            PcButton.ASK -> pc.askAgain()
            PcButton.RECENTER -> { recenter(); closePcMenu() }
            PcButton.LEAVE -> home()
            PcButton.SIZE -> {
                val next = nextSize(if (pc.onAir) pc.wifiWidth else pc.videoWidth)
                if (pc.onAir) pc.setWidths(pc.videoWidth, next) else pc.setWidths(next, pc.wifiWidth)
                settings.edit().putInt("pcVideo", pc.videoWidth).putInt("pcVideoWifi", pc.wifiWidth).apply()
                toast(if (next > 0) "$next wide. If nothing changes, restart SteamVR" else "The phone chooses")
                renderChoice()
            }
            PcButton.WIFI -> {
                if (pc.status.pc == null || pc.onAir) pc.wifiOn = !pc.wifiOn
                else if (pc.setUpWifi { toast(it); settings.edit().putBoolean("pcWifi", pc.wifiOn).apply() }) toast("Asking the PC")
                settings.edit().putBoolean("pcWifi", pc.wifiOn).apply()
                renderChoice()
            }
            PcButton.BITRATE -> {
                pc.session.bitrate = nextBitrate(pc.session.bitrate)
                settings.edit().putInt("pcBitrate", pc.session.bitrate).apply()
                toast(if (pc.session.bitrate > 0) "At most ${pc.session.bitrate} Mbit/s" else "The PC chooses, from the next connection on")
                renderChoice()
            }
        }
    }

    /** From a menu that was opened over the photo or video. */
    private fun returnToMedia() {
        look?.let { setLook(it) }
        if (viewing?.video != true) return
        player.restore()
        if (playAgain) player.play()
        playAgain = false
    }

    private fun closeMedia() {
        savePlace()
        viewing = null
        playAgain = false
        mediaLibrary.stopPhoto()
        player.close()
        setLook(null)
        mediaScene.video = false
    }

    /** VR is out of sight: the phone's decoder is freed. */
    private fun restMedia() {
        winding.release()
        savePlace()
        player.suspend()
    }

    private fun savePlace() {
        val item = viewing ?: return
        if (player.item !== item || player.state !in setOf(PlayState.PLAYING, PlayState.PAUSED, PlayState.ENDED)) return
        placeSaved = SystemClock.uptimeMillis()
        mediaMemory.stopped(item, player.position, player.duration)
    }

    private fun leaveMedia() {
        val item = viewing
        go(Page.GALLERY)
        showGallery()
        mediaTiles.entries.firstOrNull { it.value.id == item?.id }?.let { focus(it.key) }
    }

    /** The highlight is on the bottom bar. */
    private val onDock get() = hover?.kind == Tile.Kind.DOCK

    private fun mediaButton(button: MediaButton) = when (button) {
        MediaButton.LEAVE -> leaveMedia()
        // A press by gaze or a tap has no end, so only the directions wind for as long as they are held.
        MediaButton.EARLIER -> { mediaStep(-1); winding.release() }
        MediaButton.PRESS -> pressMedia()
        MediaButton.LATER -> { mediaStep(1); winding.release() }
        MediaButton.FORMAT -> if (look != null) go(Page.FORMAT) else { toast("Still opening"); repaintDock() }
    }

    /** Plays or pauses a video, or changes the size of a flat photo. */
    private fun pressMedia() {
        val item = viewing ?: return
        val shown = look
        theatre.showBar()
        if (item.video) {
            // After an error it goes on from the last place that was saved.
            if (player.state == PlayState.FAILED) player.open(item, mediaMemory.resume(item)) else player.toggle()
        } else if (shown != null && !shown.surrounds) {
            zoom = (zoom + 1) % Projection.ZOOMS.size
            setLook(shown.copy(zoom = Projection.ZOOMS[zoom]))
        }
    }

    /** Winds the video, or shows the photo before or after. */
    private fun mediaStep(by: Int) {
        val item = viewing ?: return
        if (item.video) return wind(winding.press(by))
        val next = gallery.beside(by)
        if (next == null) { toast(if (by > 0) "This is the last photo" else "This is the first photo"); return repaintDock() }
        viewing = next
        gallery.show(next)
        zoom = 0
        theatre.showBar()
        loadPhoto(next)
        repaintDock()
    }

    private fun wind(millis: Long) {
        theatre.showBar()
        player.skip(millis)
    }

    /** Uses a format from now on for what is open, or the one it seems to have for null. */
    private fun chooseFormat(format: ViewFormat?) {
        val item = viewing ?: return
        val shown = look ?: return
        mediaMemory.choose(item, format)
        if (item.video) setLook(videoLook(item))
        // A photo all around is read with more pixels.
        else if (loadingPhoto || format == null || format.surrounds != shown.surrounds) loadPhoto(item)
        else setLook(shown.copy(format = format))
    }

    private fun formatSpec(): WindowSpec? {
        val item = viewing ?: return null
        val now = look?.format ?: ViewFormat.FLAT
        return WindowSpec("Format", plainLine(item.name, 60), formatTiles(now, mediaMemory.format(item) != null,
            { chooseFormat(it); go(Page.MEDIA) },
            { chooseFormat(now.copy(swapped = !now.swapped)); renderChoice() }) { go(Page.MEDIA) })
    }

    private fun moveMedia(action: Action) {
        when (mediaMove(action, onDock)) {
            MediaMove.PRESS_PICTURE -> if (pointing()) pressPointer(hold = false) else pressMedia()
            MediaMove.PRESS_BAR -> if (pointing()) pressPointer(hold = false) else hover?.run?.invoke()
            MediaMove.SHOW_BAR -> { highlight(); focus(dockTiles.getOrNull(2)) }
            MediaMove.ALONG_BAR -> { highlight(); move(action) }
            MediaMove.LEAVE_BAR -> { highlight(); focus(null) }
            MediaMove.EARLIER -> { highlight(); mediaStep(-1) }
            MediaMove.LATER -> { highlight(); mediaStep(1) }
            MediaMove.FORMAT -> look?.let {
                val next = it.format.next()
                chooseFormat(next)
                toast(next.label)
                repaintDock()
            }
            MediaMove.CLOSE -> leaveMedia()
            MediaMove.HOME -> home()
        }
    }

    /** What the bar says while there is no message: the time in a video, and the name. */
    private fun mediaText(): String {
        val item = viewing?.takeIf { page == Page.MEDIA } ?: return ""
        val name = plainLine(item.name, 60)
        return if (!item.video) name else when (player.state) {
            PlayState.OPENING -> "Opening $name"
            PlayState.FAILED -> "Not playing: $name"
            else -> "${playClock(player.position)} / ${playClock(player.duration)}   $name"
        }
    }

    /** Once per frame. */
    private fun updateMedia(seconds: Float) {
        if (page != Page.MEDIA) return
        val by = winding.update(seconds)
        if (by != 0L) wind(by)
        if (theatre.still && !pointerShown && onDock) focus(null)
        val time = SystemClock.uptimeMillis()
        if (time - mediaChecked < 500) return
        mediaChecked = time
        if (player.playing && time - placeSaved >= PLACE_MILLIS) savePlace()
        if (theatre.bar > 0f && message.isEmpty() && mediaText() != mediaLine) repaintDock()
    }

    private fun closeBrowser() {
        val closing = browser ?: return
        browser = null
        view.post { closing.destroy() } // this may run inside one of the browser's own callbacks
        home()
    }

    /** Setup runs with gaze on, so it needs no controller. */
    private fun gazeOn() = setup != null || settings.getBoolean("gaze", false)

    private fun showSetup(step: SetupStep) { setup = step; render() }

    /** Asks for a new button layout. The one from before is used again if this is not finished. */
    private fun startBinding() {
        releaseTouch()
        drop()
        steering.stop()
        // A stick that is not bound yet moves no pointer, so its release would be missed.
        cursor.stick(0f, 0f)
        browserPointer.stick(0f, 0f)
        sliders.forEach { it.release() }
        making = LayoutMaker()
        keyboard = null
        faceMenu()
        render()
    }

    /** A press while a layout is made. */
    private fun bind(maker: LayoutMaker, token: String) {
        when (maker.press(token)) {
            Made.SAME -> {}
            Made.USED -> {
                toast("That button is already ${maker.layout[token]?.label}" +
                    if (maker.optional) ". Press it again to go without ${maker.action.label}" else "")
                repaintDock()
            }
            Made.NEXT -> render()
            Made.DONE -> {
                val edit = prefs.edit().clear()
                maker.layout.forEach { (button, action) -> edit.putString(button, action.name) }
                edit.apply()
                making = null
                if (setup != null) finishSetup(true) else render()
            }
        }
    }

    /** Returns every setting to its default and starts setup again. Open apps and downloads are kept. */
    private fun resetSettings() {
        val changedView = scene != null || custom.hasImage || homeChosen
        prefs.edit().clear().apply()
        vrChoices.edit().clear().apply()
        library.reset()
        mediaMemory.clear()
        // Android's storage prompt needs the phone's screen, so having asked for it is remembered.
        settings.edit().clear().putBoolean("askedStorage", settings.getBoolean("askedStorage", false)).apply()
        lens.set(Lens.DEFAULT)
        brightness.set(DEFAULT_BRIGHTNESS)
        pc.session.bitrate = 0
        pc.setWidths(0, 0)
        pc.forgetWifi()
        readBrightness()
        windowSizes.edit().clear().apply()
        windows.forEach { if (it.at.size != WindowSize.NORMAL) reshape(it, it.at.landscape, WindowSize.NORMAL) }
        renderer.viewer = null
        trialUntil = 0L
        if (custom.hasHome) files.execute { custom.removeHome() }
        if (changedView) { custom.removeImage(); loadBackdrop() }
        if (custom.hasAudio) { custom.removeAudio(); startAmbient() }
        send("Z 1")
        setup = SetupStep.WELCOME
        go(Page.HOME)
        checkRoot()
    }

    /** Goes back to the layout from before. If there was none, the controller's next press asks for one again. */
    private fun cancelBinding() { making = null; render() }

    /** Without a controller layout, gaze stays on: it may be the only way to select. */
    private fun finishSetup(layoutMade: Boolean) {
        val edit = settings.edit().putBoolean("setup", true)
        if (!layoutMade) edit.putBoolean("gaze", true)
        edit.apply()
        setup = null
        toast(if (gazeOn()) "Setup done. Gaze select is on: see Settings > Controllers" else "Setup done. Use your controller to select")
        render()
    }

    private fun setupSpec(step: SetupStep) = when (step) {
        SetupStep.WELCOME -> WindowSpec("Welcome", "Setup", listOf(button("Start") { showSetup(SetupStep.ROOT) }),
            R.drawable.ic_gaze, "Accept the prompts on the phone, then put it in the viewer.\n" +
                "Look at a button until the ring fills to select it.\nSelect Recenter below to center the view.")
        SetupStep.ROOT -> {
            val next = { showSetup(SetupStep.CONTROLLER) }
            WindowSpec("App access", "Setup", if (root == Root.MISSING)
                listOf(button("Check again", 320f) { checkRoot() }, button("Continue", 660f, next))
                else listOf(button("Continue", run = next)),
                R.drawable.ic_apps, rootMessage(root, helper != null, Build.VERSION.SDK_INT))
        }
        SetupStep.CONTROLLER -> WindowSpec("Controller", "Setup", listOf(
            button("Yes", 320f) { showSetup(SetupStep.LAYOUT) },
            button("No, use gaze", 660f) { finishSetup(false) },
        ), R.drawable.ic_controller, "Do you want to use a controller?")
        SetupStep.LAYOUT -> WindowSpec("Controller layout", "Setup", listOf(
            button("Make layout", 320f) { startBinding() },
            button("Skip", 660f) { finishSetup(false) },
        ), R.drawable.ic_controller, "Pair the controller in the phone's Bluetooth settings.\n" +
            "Then make a layout: press one button for each action.")
    }

    /** Asks for root without blocking, since the user may take a while to answer. Starts the helper if granted. */
    private fun checkRoot() {
        if (root == Root.CHECKING) return
        root = Root.CHECKING
        if (setup == SetupStep.ROOT) render()
        Thread {
            val granted = try {
                val su = ProcessBuilder("su", "-c", "id").redirectErrorStream(true).start()
                su.outputStream.close()
                isRootId(su.inputStream.bufferedReader().readText())
            } catch (e: IOException) { false } // no su: not rooted, the helper can be started over adb
            if (granted && helper == null && !reached) startHelper()
            runOnUiThread {
                root = if (granted) Root.GRANTED else Root.MISSING
                if (setup == SetupStep.ROOT && !isDestroyed) render()
            }
        }.start()
    }

    /** Starts the helper as root. It replaces one that is already running. */
    private fun startHelper() {
        try {
            Runtime.getRuntime().exec(arrayOf("su", "-c",
                "CLASSPATH=$packageCodePath app_process /system/bin $HELPER >/dev/null 2>&1"))
        } catch (e: IOException) { runOnUiThread { toast("Helper did not start: ${e.message}"); repaintDock() } }
    }

    private fun dock(): List<Tile> {
        val sound = settings.getBoolean("sound", true)
        val open = viewing
        val tiles = listOf(
            dockTile(0, "Apps", R.drawable.ic_apps, page == Page.LIBRARY || page == Page.VR_OPEN || page == Page.GALLERY || page == Page.MARKET || page == Page.MARKET_APP || appOpen) { open(Page.LIBRARY) },
            if (theatre.open) dockTile(1, "Leave", R.drawable.ic_theatre, true) { browser?.back() }
            else dockTile(1, "Browser", R.drawable.ic_browser, page == Page.BROWSER) { open(Page.BROWSER) },
            // Most players show their buttons or pause by this. Gaze alone does not press the cinema screen.
            if (theatre.open) dockTile(2, "Tap video", R.drawable.ic_pointer, false) { click(BROWSER_WIDTH / 2f, BROWSER_HEIGHT / 2f) }
            else if (open != null) dockTile(2, if (open.video) "Video" else "Photo", if (open.video) R.drawable.ic_video else R.drawable.ic_image, false) {
                go(Page.MEDIA)
            } else dockTile(2, if (pc.present && page != Page.PCVR) "PC ready" else "PC VR", R.drawable.ic_pcvr, page == Page.PCVR) { pressPcTile() },
            dockTile(3, "Alerts", R.drawable.ic_alerts, page == Page.NOTICES || page == Page.NOTICE) { open(Page.NOTICES) },
            dockTile(4, "Settings", R.drawable.ic_settings, page in setOf(Page.SETTINGS, Page.CONTROLLERS, Page.JOYCONS, Page.VR_APPS, Page.RESET, Page.VIEWER, Page.BACKGROUND, Page.PICKER)) { open(Page.SETTINGS) },
            dockTile(5, "Bring here", R.drawable.ic_bring, false) { bringWindows() },
            dockTile(6, "Recenter", R.drawable.ic_recenter, false) { recenter() },
            if (setup == null) dockTile(7, "Quick", R.drawable.ic_quick, page in setOf(Page.QUICK, Page.LAYOUTS, Page.LAYOUT)) { open(Page.QUICK) }
            else dockTile(7, if (sound) "Sound on" else "Sound off", if (sound) R.drawable.ic_sound_on else R.drawable.ic_sound_off, false) {
                switchSound()
            },
        )
        if (page == Page.MEDIA && open != null) return mediaDock(open.video, player.willPlay, ::mediaButton) + tiles.takeLast(3)
        return if (setup != null) tiles.takeLast(2) else tiles // setup keeps only Recenter and Sound
    }

    /** The sound of the surroundings. */
    private fun switchSound() {
        settings.edit().putBoolean("sound", !settings.getBoolean("sound", true)).apply()
        renderChoice()
    }

    private fun card(i: Int, count: Int, label: String, icon: Int, active: Boolean = false, y: Float = 250f, h: Float = 260f,
                     run: () -> Unit) =
        Tile((PANEL_WIDTH - count * 290f + 30f) / 2 + i * 290f, y, 260f, h, label, icon, Tile.Kind.CARD, active, run)

    private fun button(label: String, x: Float = 490f, run: () -> Unit) =
        Tile(x, 640f, 300f, 80f, label, kind = Tile.Kind.BUTTON, run = run)

    private fun spec(): WindowSpec? {
        making?.let { maker -> return WindowSpec("Controller setup", "Step ${maker.number} of ${Action.values().size}",
            listOf(button("Cancel") { cancelBinding() }), R.drawable.ic_controller,
            "Press the button for ${maker.action.label}") }
        setup?.let { return setupSpec(it) }
        return when (page) {
            Page.LIBRARY -> library()
            Page.VR_APPS -> vrApps()
            Page.VR_OPEN -> confirmVr()
            Page.SETTINGS -> {
                val boot = settings.getBoolean("boot", false)
                val cinema = settings.getBoolean("theatre", true)
                fun card(i: Int, label: String, icon: Int, run: () -> Unit) =
                    card(i, 3, label, icon, false, 150f, 220f, run)
                WindowSpec("Settings", "OpenCardboardLink " + packageManager.getPackageInfo(packageName, 0).versionName, listOf(
                    card(0, "Controllers", R.drawable.ic_controller) { go(Page.CONTROLLERS) },
                    card(1, "Background", R.drawable.ic_image) { go(Page.BACKGROUND) },
                    card(2, "Exit VR", R.drawable.ic_exit) { finish() },
                    Tile(220f, 392f, 840f, 140f, "Lens correction", kind = Tile.Kind.SLIDER) {}.also { it.value = lens.value },
                    Tile(90f, 564f, 356f, 76f, "Viewer: " + (renderer.viewer?.name ?: "Standard"), kind = Tile.Kind.BUTTON) { go(Page.VIEWER) },
                    Tile(462f, 564f, 356f, 76f, if (boot) "Start with phone: on" else "Start with phone: off", kind = Tile.Kind.BUTTON) {
                        setBoot(!boot)
                    },
                    Tile(834f, 564f, 356f, 76f, if (cinema) "Theatre: on" else "Theatre: off", kind = Tile.Kind.BUTTON) {
                        settings.edit().putBoolean("theatre", !cinema).apply(); render()
                    },
                    Tile(90f, 666f, 542f, 76f, "VR apps", kind = Tile.Kind.BUTTON) { open(Page.VR_APPS) },
                    Tile(648f, 666f, 542f, 76f, "Reset settings", kind = Tile.Kind.BUTTON) { go(Page.RESET) },
                ))
            }
            Page.CONTROLLERS -> {
                val gaze = settings.getBoolean("gaze", false)
                WindowSpec("Controllers", "Settings", listOf(
                    card(0, 3, "Controller setup", R.drawable.ic_controller) { startBinding() },
                    card(1, 3, if (gaze) "Gaze select: on" else "Gaze select: off", R.drawable.ic_gaze, gaze) {
                        settings.edit().putBoolean("gaze", !gaze).apply(); renderChoice()
                    },
                    card(2, 3, if (motion) "Joy-Con motion: on" else "Joy-Con motion: off", R.drawable.ic_pointer, motion) { setMotion(!motion) },
                ) + if (Build.VERSION.SDK_INT > 23) listOf(button("Back") { go(Page.SETTINGS) }) else listOf(
                    button("Back", 320f) { go(Page.SETTINGS) },
                    button("Fix Joy-Cons", 660f) { go(Page.JOYCONS) },
                ))
            }
            Page.JOYCONS -> WindowSpec("Fix Joy-Cons", "Controllers", listOf(
                button("Cancel", 660f) { go(Page.CONTROLLERS) },
                button("Fix", 320f) { fixJoyCons() },
            ), R.drawable.ic_controller, "For lost presses and slow motion. This turns Bluetooth off and on,\nso every controller " +
                "disconnects for some seconds. It changes how\nAndroid saved the pairing of your Joy-Cons, and needs root.")
            // Cancel lies under the button that led here and is the first to be highlighted.
            Page.RESET -> WindowSpec("Reset settings", "Settings", listOf(
                button("Cancel", 660f) { go(Page.SETTINGS) },
                button("Reset", 320f) { resetSettings() },
            ), R.drawable.ic_reload, "Run setup again? This clears the controller layout, viewer,\n" +
                "background, VR apps, favorites, recent apps, brightness, window\nsizes and places in videos. Apps, downloads and layouts are kept.")
            Page.VIEWER -> viewerSpec()
            Page.VIEWER_TRIAL -> WindowSpec("Keep this viewer?", "Viewer", listOf(
                button("Keep", 320f) { endTrial(true) },
                button("Go back", 660f) { endTrial(false) },
            ), R.drawable.ic_viewer, "${renderer.viewer?.name}\nWithout an answer the viewer from before\nreturns after ${TRIAL_MILLIS / 1000} seconds.")
            Page.BACKGROUND -> background()
            Page.PICKER -> picker()
            Page.NOTICES -> noticesSpec()
            Page.NOTICE -> reading?.let { noticeSpec(it) }
            Page.SESSION -> toReopen().takeIf { it.isNotEmpty() }?.let { found ->
                WindowSpec("Reopen apps", "", listOf(
                    button("Open again", 320f) { reopen(found) },
                    button("No", 660f) { session.discard(); go(Page.HOME) },
                ), R.drawable.ic_reload, reopenNote(found.size, helper != null, canOpenWindows))
            }
            Page.QUICK -> quickSpec()
            Page.GALLERY -> gallerySpec()
            Page.MARKET -> marketSpec()
            Page.MARKET_APP -> marketAppSpec()
            Page.FORMAT -> formatSpec()
            Page.LAYOUTS -> layoutsSpec()
            Page.LAYOUT -> chosen?.let { layoutSpec(it) }
            Page.PCVR -> pcSpec()
            else -> null
        }
    }

    private fun quickSpec(): WindowSpec {
        val playing = music.now
        val time = SystemClock.elapsedRealtime()
        timerShown = timer.seconds(time)
        val tiles = quickTiles(brightness.value, phoneBrightness, volumeNow, maxVolume, settings.getBoolean("sound", true),
            playing, music.allowed, timer, time) { pressQuick(it) }
        appIcons.clear()
        if (playing != null) appIcons[tiles.first { it.kind == Tile.Kind.ROW }] = { iconOf(playing.pkg) }
        return WindowSpec("Quick settings", "", tiles)
    }

    private fun pressQuick(action: QuickAction) {
        val time = SystemClock.elapsedRealtime()
        when (action) {
            QuickAction.PLAY -> return music.toggle()
            QuickAction.NEXT -> return music.next()
            QuickAction.LAYOUTS -> return open(Page.LAYOUTS)
            QuickAction.SOUND -> return switchSound()
            QuickAction.PHONE_BRIGHTNESS -> {
                phoneBrightness = !phoneBrightness
                saveBrightness()
                applyBrightness()
                return renderQuick()
            }
            QuickAction.TIMER -> timer.toggle(time)
            QuickAction.LESS -> timer.add(-1, time)
            QuickAction.MORE -> timer.add(1, time)
            QuickAction.MUCH_MORE -> timer.add(10, time)
            QuickAction.RESET -> timer.reset()
        }
        timerChanged()
    }

    /** Draws the quick settings again, with the highlight in the same place though labels may be new. */
    private fun renderQuick() {
        if (page != Page.QUICK || isDestroyed) return
        val old = hover?.takeIf { it in windowSpec?.tiles.orEmpty() }
        render()
        if (old != null) windowSpec?.tiles?.firstOrNull { it.covers(old) }?.let { focus(it) }
    }

    /** Sets the alarm to when the timer is up, and ends the ringing if it has stopped. */
    private fun timerChanged() {
        val alarms = getSystemService(Context.ALARM_SERVICE) as AlarmManager
        val time = SystemClock.elapsedRealtime()
        if (timer.state == QuickTimer.State.RUNNING)
            alarms.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, time + timer.left(time), timerAlarm)
        else alarms.cancel(timerAlarm)
        if (timerRings && timer.state != QuickTimer.State.RINGING) {
            timerRings = false
            timerSound.stop()
            if (notice?.key == TIMER_DUE) hideNotice()
        }
        renderQuick()
    }

    private fun checkTimer() {
        val time = SystemClock.elapsedRealtime()
        if (timer.update(time)) {
            timerRings = true
            timerSound.start()
            // A call stays in front.
            if (overlay != null && notice?.urgent != true) {
                notice = Notice(TIMER_DUE, packageName, "The timer is up", "", System.currentTimeMillis(), true, false, false, null, emptyList())
                layoutAlert()
            } else status.note(PhoneStatus.Topic.TIMER, "The timer is up")
            renderQuick()
        } else if (timerRings && timer.state != QuickTimer.State.RINGING) timerChanged() // it rang long enough
        if (page != Page.QUICK || timer.seconds(time) == timerShown) return
        timerShown = timer.seconds(time)
        // The tiles stay, so that a gaze can rest on them.
        val tile = windowSpec?.tiles?.firstOrNull { it.kind == Tile.Kind.ROW && it.label == TIMER_LABEL } ?: return
        tile.detail = timerText(timer, time)
        repaintWindow()
    }

    private fun layoutsSpec(): WindowSpec {
        val all = layouts.all
        val pages = pageCount(all.size, ROWS_PER_PAGE)
        layoutPage = layoutPage.coerceIn(0, pages - 1)
        appIcons.clear()
        val rows = layoutRows(all.drop(layoutPage * ROWS_PER_PAGE).take(ROWS_PER_PAGE), ::labelOf) { chosen = it; go(Page.LAYOUT) }
        for ((i, tile) in rows.withIndex()) {
            val first = all[layoutPage * ROWS_PER_PAGE + i].session.windows[0].pkg
            appIcons[tile] = { iconOf(first) }
        }
        val save = if (windows.isEmpty()) emptyList() else
            listOf(Tile(530f, 28f, 260f, 72f, "Save windows", kind = Tile.Kind.BUTTON) { saveLayout() })
        return WindowSpec("Window layouts", "${all.size} of $MAX_LAYOUTS", rows + arrows(layoutPage, pages) + save,
            heroText = if (all.isNotEmpty()) "" else if (windows.isEmpty()) "Open some apps and arrange them,\nthen come back to save them as a layout."
                else "No layouts yet. \"Save windows\" keeps the open apps\nwith their places and sizes.", pages = pages, page = layoutPage)
    }

    private fun saveLayout() {
        val saved = layouts.save(snapshot(), windows.associate { it.pkg to it.at.size }, rowYaw, ::labelOf)
        toast(if (saved != null) "Saved: ${saved.name}" else "Delete a layout first: $MAX_LAYOUTS are saved")
        layoutPage = 0
        render()
    }

    private fun layoutSpec(layout: Layout): WindowSpec {
        val plan = planLayout(layout, launchable(), windows.map { it.pkg })
        return WindowSpec(layout.name, if (layout.session.windows.size == 1) "1 window" else "${layout.session.windows.size} windows", listOfNotNull(
            if (plan.possible) Tile(173f, 680f, 300f, 80f, "Open", kind = Tile.Kind.BUTTON) { openLayout(layout) } else null,
            Tile(490f, 680f, 300f, 80f, "Back", kind = Tile.Kind.BUTTON) { open(Page.LAYOUTS) },
            Tile(807f, 680f, 300f, 80f, "Delete", kind = Tile.Kind.BUTTON) { layouts.delete(layout); open(Page.LAYOUTS) },
        ), R.drawable.ic_apps, Alerts.wrap(layoutNote(plan, ::labelOf), 58, 4).joinToString("\n"))
    }

    /** Closes what is not in the layout, puts open windows in their places and opens the others there, one at a time. */
    private fun openLayout(layout: Layout) {
        val plan = planLayout(layout, launchable(), windows.map { it.pkg })
        if (!plan.possible) return render()
        if (plan.open.isNotEmpty() && helper == null) { toast(NEEDS_HELPER); return repaintDock() }
        for (window in windows) if (window.pkg in plan.close) {
            window.id?.let { send("C $it") }
            removeWindow(window)
        }
        for (window in layout.session.windows) keepSize(window.pkg, layout.size(window.pkg))
        rowYaw = menuYaw
        val moved = plan.move.mapNotNull { saved ->
            val same = opened.filter { it.pkg == saved.pkg }
            (same.firstOrNull { it.component.isNotEmpty() } ?: same.firstOrNull())?.let { it to saved }
        }
        // First all of them, as this can place the whole row anew.
        for ((window, saved) in moved) reshape(window, saved.landscape, layout.size(saved.pkg))
        for ((window, saved) in moved) {
            window.at.reset()
            window.at.putBack(saved, rowYaw)
        }
        session.discard() // also ends a layout that is still opening
        session.changed()
        if (plan.open.isEmpty()) {
            sortRow()
            windows.firstOrNull { it.pkg == layout.session.front }?.let { toFront(it) }
        } else {
            session.load(layout.session, plan.open)
            toast("Opening your apps")
        }
        go(if (windows.isEmpty()) Page.HOME else Page.APP)
    }

    /** The windows were placed one by one. If the row is made again, each keeps its neighbors. */
    private fun sortRow() { opened = opened.sortedBy { wrap(it.at.yaw - rowYaw) } }

    private fun setBoot(on: Boolean) {
        settings.edit().putBoolean("boot", on).apply()
        if (bootStart(on, Build.VERSION.SDK_INT, Settings.canDrawOverlays(this)) == BootStart.NOTIFY)
            toast("Android allows only a notification that starts VR")
        renderChoice()
    }

    /** Whether a Joy-Con's motion moves the pointer. */
    private val motion get() = settings.getBoolean("motion", true)

    private fun setMotion(on: Boolean) {
        settings.edit().putBoolean("motion", on).apply()
        send(if (on) "Z 1" else "Z 0")
        if (!on) { endBeam(); beam.clear() }
        else if (helper == null) toast("Joy-Con motion needs the helper")
        renderChoice()
    }

    /** Asks the helper whether a Joy-Con needs the fix, on phones that get it without asking. */
    private fun checkPairings(delay: Long = 0) {
        if (!JoyConPairing.automatic(Build.VERSION.SDK_INT, Build.MODEL)) return
        val view = window.decorView
        view.removeCallbacks(pairingCheck)
        view.postDelayed(pairingCheck, delay)
    }

    /** A Joy-Con needs the fix. Limited, so that Bluetooth does not restart over and over where it does not last. */
    private fun pairingNeedsFix() {
        if (pairingFixes >= MAX_PAIRING_FIXES || !JoyConPairing.automatic(Build.VERSION.SDK_INT, Build.MODEL)) return
        pairingFixes++
        repairPairings("Fixing the Joy-Cons: Bluetooth restarts")
    }

    private fun fixJoyCons() {
        go(Page.CONTROLLERS)
        if (helper == null) { toast("Fixing the Joy-Cons needs the helper"); return }
        repairPairings("Restarting Bluetooth")
    }

    private fun repairPairings(note: String) {
        toast(note)
        repaintDock()
        joyCons.repair({ send("R") }) { if (!it) toast("Android did not restart Bluetooth: turn it on in the phone's settings") }
    }

    /** Renders after the highlighted button changed its choice. */
    private fun renderChoice() {
        val at = windowSpec?.tiles.orEmpty().indexOf(hover)
        render()
        windowSpec?.tiles?.getOrNull(at)?.let { focus(it) } // its label is new, so the highlight does not stay by itself
    }

    /** The app grid, with search, favorites and recent apps. */
    private fun library(): WindowSpec {
        val wasEditing = library.editing
        val header = library.header(::openSearch) {
            if (library.editing && !wasEditing) toast("Select apps to add or remove, then press Back")
            // Cancel can be selected with the pointer while the keyboard is open.
            if (keyboard != null && !library.searching) closeSearch() else render()
        }
        val tiles = appGrid(library.onPage) { app, _ -> if (wasEditing) toggleFavorite(app) else launchApp(app) }
        for (tile in tiles) tile.badge = if (library.isFavorite(gridApps.getValue(tile))) R.drawable.ic_favorite
            else if (wasEditing) R.drawable.ic_favorite_off else 0
        val status = if (helper == null && !wasEditing && !library.searching) "No helper" else library.status()
        // The grid comes first, as its first tile gets the highlight.
        return WindowSpec("Apps", status, tiles + arrows(library.page, library.pages) + header,
            heroText = library.emptyText(), pages = library.pages, page = library.page)
    }

    /** All apps, to choose which ones open in VR. */
    private fun vrApps(): WindowSpec {
        val pages = pageCount(apps.size)
        appPage = appPage.coerceIn(0, pages - 1)
        val tiles = appGrid(apps.drop(appPage * TILES_PER_PAGE).take(TILES_PER_PAGE)) { app, tile ->
            tile.active = !tile.active
            setOpensInVr(app, tile.active)
            repaintWindow()
        }
        return WindowSpec("VR apps", "Select the apps that open in VR", tiles + arrows(appPage, pages),
            heroText = if (apps.isEmpty()) "No apps found" else "", pages = pages, page = appPage)
    }

    private fun appGrid(shown: List<App>, select: (App, Tile) -> Unit): List<Tile> {
        gridApps.clear()
        appIcons.clear()
        return shown.mapIndexed { i, app ->
            lateinit var tile: Tile
            tile = gridTile(i, app.label, Tile.Kind.APP, active = opensInVr(app)) { select(app, tile) }
            gridApps[tile] = app
            appIcons[tile] = { icons.getOrPut(app.component) { app.icon() } }
            tile
        }
    }

    private fun toggleFavorite(app: App) {
        toast(app.label + if (library.toggle(app)) " added to favorites" else " removed from favorites")
        render()
    }

    private fun pageCount(items: Int, perPage: Int = TILES_PER_PAGE) = maxOf(1, (items + perPage - 1) / perPage)

    private fun arrows(at: Int, pages: Int): List<Tile> {
        fun arrow(x: Float, label: String, icon: Int, by: Int) =
            Tile(x, 350f, 64f, 150f, label, icon, Tile.Kind.ARROW) { turnPage(by) }
        return listOfNotNull(
            if (at > 0) arrow(20f, "Previous page", R.drawable.ic_back, -1) else null,
            if (at < pages - 1) arrow(1196f, "Next page", R.drawable.ic_forward, 1) else null)
    }

    /** Turns the page of the app grid, photos, file picker, notifications or layouts, if there is one that way. */
    private fun turnPage(by: Int): Boolean {
        val (at, pages) = when (page) {
            Page.PICKER -> filePage to pageCount(entries.size)
            Page.NOTICES -> noticePage to pageCount(notices.size, ROWS_PER_PAGE)
            Page.LAYOUTS -> layoutPage to pageCount(layouts.all.size, ROWS_PER_PAGE)
            Page.LIBRARY -> library.page to library.pages
            Page.GALLERY -> gallery.page to gallery.pages
            Page.MARKET -> store.market.page to store.market.pages
            else -> appPage to pageCount(apps.size)
        }
        val to = at + by
        if (to !in 0 until pages) return false
        val arrow = hover?.takeIf { it.kind == Tile.Kind.ARROW }?.label
        when (page) {
            Page.PICKER -> showFiles(to)
            Page.NOTICES -> { noticePage = to; render() }
            Page.LAYOUTS -> { layoutPage = to; render() }
            Page.LIBRARY -> { library.turn(by); render() }
            Page.GALLERY -> { gallery.turn(by); showGallery() }
            Page.MARKET -> { store.market.turn(by); showMarket() }
            else -> { appPage = to; render() }
        }
        tiles().firstOrNull { it.label == arrow }?.let { focus(it) } // stay on the arrow to keep turning
        return true
    }

    /** Rebuilds the menus after the page or its contents change. */
    private fun render() {
        val previous = hover
        windowSpec = spec()
        dockTiles = dock()
        val tiles = tiles()
        // Keep the focus across a rebuild. An app can have the same name as a button.
        hover = tiles.firstOrNull { it === previous } ?: tiles.firstOrNull { it.label == previous?.label && it.kind == previous.kind }
        repaint()
        passKeys(appOpen)
        renderer.screen = when {
            binding -> Screen.NONE
            page == Page.APP -> Screen.APPS
            page == Page.BROWSER -> Screen.BROWSER
            page == Page.MEDIA -> Screen.MEDIA
            page == Page.PCVR -> Screen.PC
            else -> Screen.NONE
        }
        updateAmbient()
    }

    /**
     * Before Android 10 keys go to the first window that takes them, starting with the phone's own screen. While apps
     * are shown this window must refuse them, or it would get every key meant for an app.
     */
    private fun passKeys(pass: Boolean) {
        val flag = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        if ((window.attributes.flags and flag != 0) == pass) return
        if (pass) window.addFlags(flag) else window.clearFlags(flag)
    }

    private fun repaint() { repaintWindow(); repaintDock(); repaintTitles(); repaintPopup() }

    private fun repaintTitles() {
        for (window in windows) window.panel.title = painter.title(window.label, window.buttons, window === windows.last(), hover)
    }

    private fun repaintWindow() {
        renderer.window = windowSpec?.let { painter.window(it, hover) { tile ->
            appIcons[tile]?.invoke() ?: fileTiles[tile]?.let { file -> previews[file] }
                ?: mediaTiles[tile]?.let { item -> mediaLibrary.thumbnail(item) }?.let { image -> BitmapDrawable(resources, image) }
                ?: marketTiles[tile]?.let { app -> store.icon(app) }?.let { image -> BitmapDrawable(resources, image) }
        } }
    }

    private fun repaintDock() {
        val line = statusLine()
        shownStatus = line
        minute = now()
        mediaLine = mediaText()
        renderer.dock = painter.dock(dockTiles, hover, minute, line, message.ifEmpty { mediaLine })
        repaintKeyboard()
    }

    private fun repaintKeyboard() { renderer.keyboard = keyboard?.let { painter.keyboard(it.keys, hover, message) } }

    private fun now() = DateFormat.getTimeInstance(DateFormat.SHORT).format(Date())

    /** Opens the keyboard in place of the bottom bar, or closes it. It types into the front window. */
    private fun toggleKeyboard() {
        if (!appOpen) return
        if (keyboard != null) keyboard = null
        else {
            fun key(code: Int) { windows.lastOrNull()?.id?.let { send("K $it $code") } }
            keyboard = Keyboard(
                type = { c -> windows.lastOrNull()?.id?.let { send("I $it ${c.code}") } },
                delete = { key(KeyEvent.KEYCODE_DEL) },
                enter = { key(KeyEvent.KEYCODE_ENTER) },
                hide = { toggleKeyboard() },
                changed = ::keysChanged)
            checkFocus()
        }
        shownKeys = keyboard?.keys ?: emptyList()
        hover = null
        repaintDock()
        repaintTitles()
    }

    private fun keysChanged() {
        val at = shownKeys.indexOf(hover)
        shownKeys = keyboard?.keys ?: emptyList()
        if (at >= 0) hover = shownKeys.getOrNull(at)
        repaintKeyboard()
    }

    /** Opens the keyboard for the search field of the app grid or the marketplace. */
    private fun openSearch() {
        val market = page == Page.MARKET
        fun showResults() { windowSpec = if (market) marketSpec() else library(); repaintWindow() }
        val typing = Keyboard({ if (market) store.market.type(it) else library.type(it); showResults() },
            { if (market) store.market.delete() else library.delete(); showResults() }, ::closeSearch, ::closeSearch, ::keysChanged)
        keyboard = typing
        shownKeys = typing.keys
        if (hover != null && popup == null) hover = shownKeys.first { it.label == "g" } // the middle; a popup keeps the highlight
        render()
    }

    /** Leaves the results in the grid, or ends the search if nothing was typed. */
    private fun closeSearch() {
        val highlighted = hover in shownKeys
        keyboard = null
        shownKeys = emptyList()
        if (page == Page.MARKET) {
            if (store.market.query.isEmpty()) store.market.show(store.market.filter)
            store.icons(store.market.onPage)
        } else if (library.query.isEmpty()) library.show(library.filter)
        render()
        if (highlighted) focus(tiles().firstOrNull())
    }

    /** Asks the helper to warn if typing would reach another app. */
    private fun checkFocus() { windows.lastOrNull()?.id?.let { send("A $it") } }

    private var shownKeys = listOf<Tile>()

    /** What the highlight moves among. A popup comes first, since it also takes the keys from the apps. */
    private fun tiles() = layout?.takeIf { popup != null }?.tiles
        ?: keyboard?.keys ?: (windowSpec?.tiles ?: emptyList()) + dockTiles

    /** The stick moves the browser's own pointer. */
    private val onWeb get() = page == Page.BROWSER && popup == null && !beside

    private fun focus(tile: Tile?) {
        if (tile === hover) return
        val old = hover
        hover = tile
        if (windowSpec?.tiles?.any { it === tile || it === old } == true) repaintWindow()
        if (dockTiles.any { it === tile || it === old }) repaintDock()
        if (keyboard?.keys?.any { it === tile || it === old } == true) repaintKeyboard()
        if (windows.any { w -> w.buttons.any { it === tile || it === old } }) repaintTitles()
        if (layout?.tiles?.any { it === tile || it === old } == true) repaintPopup()
    }

    private fun nextFrame() { Choreographer.getInstance().postFrameCallback(frame) }

    /** Checks the battery, heat and connections once a second. */
    private fun watchStatus() {
        val time = SystemClock.uptimeMillis()
        if (time - statusChecked < STATUS_MILLIS) return
        statusChecked = time
        val thermal = if (Build.VERSION.SDK_INT < 29) 0
            else (getSystemService(Context.POWER_SERVICE) as PowerManager).currentThermalStatus
        status.update(time, battery, thermal, helper != null, connectedControllers())
        renderer.heat = status.heat
        if (page == Page.BROWSER) {
            @Suppress("DEPRECATION")
            online = (getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager).activeNetworkInfo?.isConnected == true
        }
        checkPc()
        joyCons.check()
        // Android's own volume buttons may have changed it.
        if (page == Page.QUICK && !volume.moving && audio.getStreamVolume(AudioManager.STREAM_MUSIC) != volumeNow) { readVolume(); drawSliders() }
        if (statusLine() != shownStatus || now() != minute) repaintDock()
    }

    private fun statusLine(): StatusLine {
        // Starting the helper takes a moment, and the user may have to allow root first.
        val starting = SystemClock.uptimeMillis() - startedAt < HELPER_PATIENCE || root == Root.CHECKING
        return statusLine(battery, status.charge, status.heat, health.state,
            if (helper != null) true else if (starting) null else false,
            if (gazeOn()) null else connectedControllers(),
            if (page == Page.BROWSER) online else null)
    }

    /** Null if unknown. Android itself handles gamepads that the helper does not read. */
    private fun connectedControllers(): Int? {
        val read = controllers
        if (read != null && read > 0) return read
        val gamepad = InputDevice.getDeviceIds().any { id ->
            InputDevice.getDevice(id)?.let { !it.isVirtual && it.sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD } == true
        }
        return if (gamepad) 1 else read
    }

    /** Moves the stick pointer and follows the gaze. */
    private fun onFrame(seconds: Float) {
        followView(seconds)
        glideWindows(seconds)
        if (steering.update(seconds)) stickMoved(steering.x, steering.y)
        followBeam()
        showHands(seconds)
        aimTravel()
        if (!onWeb) moveCursor(seconds)
        else if (browserPointer.moving) {
            browserPointer.move(seconds)
            pointerShown = true
            showPointer()
            if (touching) browser?.touch(MotionEvent.ACTION_MOVE, browserPointer.x, browserPointer.y)
        }
        updateMedia(seconds)
        updatePc()
        updateTheatre(seconds)
        updateSliders(seconds)
        checkTimer()
        if (trialUntil != 0L && SystemClock.uptimeMillis() > trialUntil) endTrial(false)
        checkTracking()
        watchStatus()
        if (session.due(seconds)) session.flush(snapshot())
        if (session.reopening) reopenNext(session.update(seconds, helper != null, canOpenWindows))
        if (message.isNotEmpty() && SystemClock.uptimeMillis() > messageUntil) { message = ""; repaintDock() }
        // The user should not miss these, so they wait until VR is in sight and other messages are gone.
        if (message.isEmpty() && inSight) status.next()?.let { toast(it); repaintDock() }
        gaze()
        if (notice?.urgent == false) {
            val time = SystemClock.uptimeMillis()
            val used = popup != null || layout?.tiles.orEmpty().any { it === hover || it === gazed }
            if (used) noticeUntil = maxOf(noticeUntil, time + 3000) else if (time > noticeUntil) hideNotice()
        }
    }

    /** Moves the bottom bar after the view, and the pointer along with it if it is on the bar. */
    private fun followView(seconds: Float) {
        val carried = pointerShown && !beam.on && !onWeb && held == null && !touching && hitBar(cursor.direction()) != null
        val moved = bar.update(aim(Pose.forward(renderer.view)), seconds)
        if (moved == 0f) return
        renderer.barYaw = bar.yaw
        if (carried) { cursor.set(cursor.yaw + moved, cursor.y); showPointer() }
    }

    /** Moves what Bring here has called. */
    private fun glideWindows(seconds: Float) {
        menuGlide?.let {
            it.move(seconds)
            if (it.done) menuGlide = null
            turnMenu(it.yaw)
        }
        var moved = false
        for (window in windows) if (window.at.update(seconds)) moved = true
        if (moved && pointerShown) showPointer() // its distance depends on what is under it
    }

    /** Where a direction meets the bottom bar, or the keyboard in its place. */
    private fun hitBar(direction: FloatArray) = if (watching && theatre.bar < 0.5f) null
        else (if (keyboard != null) KEYBOARD_SHAPE else DOCK_SHAPE).hit(direction[0], direction[1], direction[2], bar.yaw)

    /** What the menu, browser or flat picture is shown on, or null if there is nothing such as in a 360 picture. */
    private val menuShape get() = if (page == Page.MEDIA && !binding) mediaPanel else if (inTheatre) THEATRE_SCREEN else WINDOW_SHAPE

    /** Where a direction meets the menu, browser or flat picture. */
    private fun hitMenu(direction: FloatArray) = menuShape?.hit(direction[0], direction[1], direction[2], renderer.menuYaw)

    /** A line about the motion of a Joy-Con. */
    private fun turnedHand(line: String) {
        if (!motion) return // sent before it was switched off
        // A sleeping ray must not wake and pull along what is held in another way. The short line, that it is gone, counts.
        if (!beam.on && (touching || held != null) && line.count { it == ' ' } > 1) return
        val was = beam.on
        if (beam.ray(line, aim(Pose.forward(renderer.view)).first, SystemClock.uptimeMillis())) aimed = true
        else if (was && !beam.on) { releaseTouch(); endBeam() } // it disconnected
    }

    /** Puts the pointer where a Joy-Con points, if one does. */
    private fun followBeam() {
        if (!beam.on) return
        if (cursor.moving || browserPointer.moving) return dismissBeam()
        if (binding || hidden || beam.update(SystemClock.uptimeMillis(), busy = touching || held != null)) return endBeam()
        beam.touch(touching, cursor.yaw, cursor.y)
        cursor.set(beam.yaw, beam.height)
        pointerShown = true
        val direction = cursor.direction()
        val dragged = touching && aimed
        aimed = false
        if (!touching) beside = page == Page.BROWSER && popup == null &&
            (hitPopup(direction) != null || hitBar(direction) != null || hitMenu(direction) == null)
        if (onWeb) {
            val (u, v) = (if (inTheatre) THEATRE_SCREEN else WINDOW_SHAPE).locate(wrap(cursor.yaw - renderer.menuYaw), cursor.y / WORKSPACE_RADIUS)
            browserPointer.set(u * BROWSER_WIDTH, v * BROWSER_HEIGHT)
            if (dragged) browser?.touch(MotionEvent.ACTION_MOVE, browserPointer.x, browserPointer.y)
        } else if (dragged) touched?.let { touchApp(it, MotionEvent.ACTION_MOVE) }
        showPointer()
        if (!touching && held == null) focus(tileAt(direction))
    }

    /** Places the Joy-Cons and their rays for drawing. In a PC game the PC draws them itself. */
    private fun showHands(seconds: Float) {
        arms.turn(Pose.forward(renderer.view), seconds)
        renderer.hands = if (hidden || pcPlays) emptyList() else beam.rays(SystemClock.uptimeMillis()).map { ray ->
            val to = pointing(ray.yaw, ray.pitch)
            // The pointer stops at the edge of the workspace, and the ray goes on.
            val end = renderer.pointer?.takeIf { ray.active && near(it, to) } ?: rayEnd(ray.yaw, ray.pitch)
            arms.view(ray, end, seconds)
        }
    }

    private fun rayEnd(yaw: Float, pitch: Float): FloatArray {
        val height = tan(pitch.coerceIn(-1.2f, 1.2f)) * WORKSPACE_RADIUS
        val at = Cursor().apply { set(yaw, height) }
        val direction = at.direction()
        if (at.y == height) return onSurface(direction)
        val far = hypot(WORKSPACE_RADIUS, at.y)
        return pointing(yaw, pitch).also { for (i in 0..2) it[i] *= far }
    }

    /** The user went on with a stick or D-pad. The pointer stays where it is. */
    private fun dismissBeam() {
        beam.dismiss(SystemClock.uptimeMillis())
        beside = false
        if (pointerShown) showPointer() // beside a page, it was not where a press would go
    }

    private fun endBeam() {
        dismissBeam()
        if (held == null && !steering.pointer) hidePointer()
        // A highlighted notification stays, and nobody points at it any more.
        if (popup == null && layout?.tiles.orEmpty().any { it === hover }) focus(null)
    }

    private fun moveCursor(seconds: Float) {
        val look = aim(Pose.forward(renderer.view))
        val window = held
        if (window != null) { // it follows both the stick and the head, or a Joy-Con's ray
            if (!beam.on) cursor.set(cursor.yaw + wrap(look.first - lastAim.first), cursor.y + look.second - lastAim.second)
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

    /** The pointer is shown and roughly in view. One left behind is ignored, so nothing unseen is pressed. */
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
        hitPopup(direction)?.let { (u, v) -> return layout?.tileAt(u, v) }
        val keys = keyboard?.keys
        hitBar(direction)?.let { (u, v) ->
            return (keys ?: dockTiles).firstOrNull {
                it.contains(u * PANEL_WIDTH, v * if (keys != null) KEYBOARD_HEIGHT else DOCK_HEIGHT)
            }
        }
        val spec = windowSpec
        if (spec != null) return hitMenu(direction)?.let { (u, v) ->
            spec.tiles.firstOrNull { it.contains(u * PANEL_WIDTH, v * WINDOW_HEIGHT) }
        }
        if (!appOpen) return null
        val window = windowAt(direction) ?: return null
        val (yaw, y) = aim(direction)
        return window.at.hitTitle(yaw, y)?.let { (u, v) -> window.buttons.firstOrNull { it.contains(u * TITLE_WIDTH, v * TITLE_HEIGHT) } }
    }

    /** The slider that a touchpad swipe moves: the highlighted one, or the only one of the page. */
    private fun swipeTile(): Tile? {
        val all = windowSpec?.tiles?.filter { it.kind == Tile.Kind.SLIDER } ?: return null
        return all.firstOrNull { it === hover } ?: all.singleOrNull()
    }

    private fun sliderOf(tile: Tile) = when (tile.label) {
        BRIGHTNESS_LABEL -> brightness
        VOLUME_LABEL -> volume
        else -> lens
    }

    /** Applies slider movement, and saves it once the sliders rest. */
    private fun updateSliders(seconds: Float) {
        for (i in sliders.indices) sliders[i].update(seconds)
        val time = SystemClock.uptimeMillis()
        if (lens.value != renderer.lens) {
            renderer.lens = lens.value
            sliderMoved = time
        }
        if (brightness.value != usedBrightness) {
            usedBrightness = brightness.value
            phoneBrightness = false
            sliderMoved = time
        }
        val wanted = volumeAt(volume.value, maxVolume)
        if (wanted != volumeNow) {
            setVolume(wanted)
            sliderMoved = time
        }
        if (sliderMoved == 0L) return
        if (time - sliderDrawn >= SLIDER_MILLIS) {
            sliderDrawn = time
            applyBrightness()
            drawSliders()
        }
        if (time - sliderMoved > 500) saveSliders()
    }

    /** Shows the sliders of the page as they are now. */
    private fun drawSliders() {
        var changed = false
        for (tile in windowSpec?.tiles ?: return) {
            if (tile.label == PHONE_BRIGHTNESS_LABEL && tile.active != phoneBrightness) { tile.active = phoneBrightness; changed = true }
            if (tile.kind != Tile.Kind.SLIDER) continue
            val value = if (tile.label == VOLUME_LABEL) volumePosition(volumeNow, maxVolume) else sliderOf(tile).value
            val text = when (tile.label) {
                BRIGHTNESS_LABEL -> brightnessText(value, phoneBrightness)
                VOLUME_LABEL -> volumeText(volumeNow, maxVolume)
                else -> ""
            }
            if (tile.value == value && tile.detail == text) continue
            tile.value = value
            tile.detail = text
            changed = true
        }
        if (changed) repaintWindow()
    }

    private fun saveSliders() {
        if (sliderMoved == 0L) return
        sliderMoved = 0L
        settings.edit().putFloat("lens", lens.value).apply()
        saveBrightness()
    }

    private fun saveBrightness() {
        settings.edit().putFloat("brightness", brightness.value).putBoolean("phoneBrightness", phoneBrightness).apply()
    }

    private fun readBrightness() {
        usedBrightness = brightness.value
        phoneBrightness = settings.getBoolean("phoneBrightness", true)
        applyBrightness()
    }

    private fun wantedBrightness() =
        if (phoneBrightness) WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE else screenBrightness(brightness.value)

    /** Sets the brightness of the screen while VR is on it. Android takes it from the topmost window that has one. */
    private fun applyBrightness() {
        val wanted = wantedBrightness()
        if (window.attributes.screenBrightness != wanted) window.attributes = window.attributes.also { it.screenBrightness = wanted }
        val params = view.layoutParams as? WindowManager.LayoutParams ?: return
        if (overlay == null || params.screenBrightness == wanted) return
        params.screenBrightness = wanted
        try { overlay?.updateViewLayout(view, params) } catch (e: IllegalArgumentException) {} // it went with the service
    }

    private fun readVolume() {
        volumeNow = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        volume.set(volumePosition(volumeNow, maxVolume))
    }

    private fun setVolume(to: Int) {
        try { audio.setStreamVolume(AudioManager.STREAM_MUSIC, to, 0) }
        catch (e: SecurityException) { toast("Android refused to change the volume"); repaintDock() }
        volumeNow = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (volumeNow != to) volume.set(volumePosition(volumeNow, maxVolume)) // Android has limits, such as for headphones
    }

    /** A swipe on the DualSense touchpad, as a fraction of its width. */
    private fun swiped(amount: Float) {
        val tile = swipeTile() ?: return
        focus(tile)
        sliderOf(tile).let { it.set(it.value + amount) }
    }

    private fun gaze() {
        val direction = Pose.forward(renderer.view)
        var target: Any? = null
        val tile = tileAt(direction)
        if (windowSpec != null) hitMenu(direction)?.let { gazeX = it.first * PANEL_WIDTH }
        if (tile == null && page == Page.BROWSER && windowSpec == null && popup == null && !touching &&
            hitBar(direction) == null && hitPopup(direction) == null) {
            hitMenu(direction)?.let { (u, v) ->
                val x = u * BROWSER_WIDTH
                val y = v * BROWSER_HEIGHT
                // Small head movements keep the same spot, so a steady gaze can dwell on it.
                val current = spot?.takeIf { hypot(x - it.x, y - it.y) < 36f } ?: Spot(x, y).also { spot = it }
                target = current
            }
        }
        if (page == Page.MEDIA && windowSpec == null && popup == null && hitBar(direction) == null && hitPopup(direction) == null &&
            hitMenu(direction) != null) target = pictureSpot
        if (tile != null) target = tile
        gazed = target
        renderer.dotFar = (inTheatre || watching && mediaPanel == null) && hitBar(direction) == null && hitPopup(direction) == null
        val useGaze = gazeOn()
        // Focus follows the gaze when it moves, so it does not override the controller while the head is still.
        val focusable = if (useGaze) tile else null
        if (focusable !== looked) {
            looked = focusable
            if (focusable != null || page == Page.MEDIA || page == Page.PCVR && windowSpec == null) focus(focusable) // else the bar would stay over a picture
        }
        // A selection may put a new tile under a resting gaze. Look away first, so it is not selected too.
        val last = clicked
        if (last != null && tile?.covers(last) != true) clicked = null
        // While a system prompt covers the menus the activity is paused, and gaze must not select behind it.
        // Nor should it press a video that is only being watched.
        val resting = watching && target is Spot
        val canDwell = useGaze && !resting && clicked == null && !away && (resumed || overlay != null || windows.isNotEmpty())
        if (dwell.update(if (canDwell) target else null, SystemClock.uptimeMillis())) gazeClick()
        renderer.dwell = dwell.progress
    }

    private fun gazeClick() {
        theatre.wake()
        when (val target = gazed) {
            is Tile -> {
                if (target.kind != Tile.Kind.ARROW) clicked = target // resting on an arrow keeps turning pages
                if (gazeOn() && target.kind in listOf(Tile.Kind.APP, Tile.Kind.FILE, Tile.Kind.CARD, Tile.Kind.SLIDER, Tile.Kind.KEY)) focus(target)
                if (target.kind == Tile.Kind.SLIDER) sliderOf(target).set((gazeX - target.trackX) / target.trackWidth)
                target.run()
            }
            is Spot -> if (page == Page.MEDIA) pressMedia() else click(target.x, target.y)
        }
    }

    private val pictureSpot = Spot(0f, 0f) // anywhere on a flat photo or video

    private fun click(x: Float, y: Float) {
        browser?.touch(MotionEvent.ACTION_DOWN, x, y)
        browser?.touch(MotionEvent.ACTION_UP, x, y)
    }

    // The helper has no way to touch another display on Android 8.0.
    private val canTouch = Build.VERSION.SDK_INT != 26

    private fun showPointer() {
        renderer.pointer = if (!onWeb) onSurface(cursor.direction())
            else (if (inTheatre) THEATRE_SCREEN else WINDOW_SHAPE).point(browserPointer.x / BROWSER_WIDTH, browserPointer.y / BROWSER_HEIGHT, renderer.menuYaw)
    }

    /** The pointer's direction, moved nearer to lie on the menu or window under it, as wide ones curve toward the viewer. */
    private fun onSurface(direction: FloatArray): FloatArray {
        val yaw = aim(direction).first
        val away = if (hitPopup(direction) != null) POPUP_SHAPE.distance(wrap(yaw - renderer.popupYaw))
            else if (hitBar(direction) != null) return direction
            else if (!appOpen) menuShape?.takeIf { hitMenu(direction) != null }?.distance(wrap(yaw - renderer.menuYaw)) ?: return direction
            else windowAt(direction)?.at?.let { it.shape.distance(wrap(yaw - it.yaw)) } ?: return direction
        return FloatArray(3) { direction[it] * away / WORKSPACE_RADIUS }
    }

    /** While a Joy-Con points, it is back in the next frame. */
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
        if (x != 0f || y != 0f) theatre.wake()
        if (stickSpeed(x, y) != 0f to 0f) dismissBeam()
        if (!onWeb) cursor.stick(x, y) else browserPointer.stick(x, y)
    }

    /** R2 touches at the pointer, and holding it while moving drags. A saved R2 binding takes priority. */
    private fun trigger(down: Boolean) {
        val token = DualSense.token(DualSense.Button.R2)
        if (!down) { releaseTouch(MotionEvent.ACTION_UP); letGo(token) }
        else if (handOver() || hidden || binding || prefs.contains(token)) press(token)
        else if (appOpen || popup != null || page == Page.BROWSER && pointerShown) pointerDown()
        else press(token) // browser without a pointer: click where you look
    }

    /** Touches at the pointer until [releaseTouch]. If it is hidden, this only shows where it would touch. */
    private fun pointerDown() {
        theatre.wake()
        if (held != null) return
        if (!onWeb) { if (pointing()) pressPointer(hold = true) else summon() }
        else if (!pointerShown) { pointerShown = true; showPointer() }
        else {
            touching = true
            browser?.touch(MotionEvent.ACTION_DOWN, browserPointer.x, browserPointer.y)
        }
    }

    /** Switches between the directions driving the pointer, and moving a highlight or scrolling. */
    private fun switchPointer() {
        val on = !steering.pointer
        steering.pointer = on
        windows.forEach { it.pointer.active = on }
        browser?.showPointerOn(on)
        if (!on) hidePointer() else if (onWeb) { pointerShown = true; showPointer() } else summon()
        toast(if (on) "Pointer on: move it with the directions, press with Select" else "Pointer off")
        repaintDock()
        repaintTitles()
    }

    /** A button, D-pad or stick was released: its token without the value, or empty for all of them. */
    private fun letGo(name: String) {
        if (pcPlays) return pc.session.hands.release(name)
        traveler?.let {
            if (it.aiming && name.isEmpty()) it.cancel()
            else if (it.aiming && Travel.released(name) && it.go()) moved(it)
        }
        sliders.forEach { it.release() }
        winding.release()
        making?.release(name)
        if (steering.release(name)) releaseTouch(MotionEvent.ACTION_UP)
        if (name.isEmpty() && steering.moving) drop()
    }

    /** Presses the menu button or app window under the pointer. */
    private fun pressPointer(hold: Boolean) {
        val direction = cursor.direction()
        val tile = tileAt(direction)
        if (tile != null) {
            if (tile.kind == Tile.Kind.SLIDER) hitMenu(direction)?.let {
                sliderOf(tile).set((it.first * PANEL_WIDTH - tile.trackX) / tile.trackWidth)
            }
            return tile.run()
        }
        if (page == Page.MEDIA && popup == null && hitPopup(direction) == null && hitBar(direction) == null) return pressMedia()
        if (!appOpen || hitPopup(direction) != null) return
        val window = windowAt(direction) ?: return
        toFront(window)
        if (!canTouch || window.at.hit(cursor.yaw, cursor.y) == null) return
        touchApp(window, MotionEvent.ACTION_DOWN)
        if (hold) { touching = true; touched = window } else touchApp(window, MotionEvent.ACTION_UP)
    }

    /** L2 holds the window under the pointer, or the one you look at. A saved L2 binding takes priority. */
    private fun grip(down: Boolean) {
        val token = DualSense.token(DualSense.Button.L2)
        if (!down) {
            letGo(token)
            if (!prefs.contains(token)) drop() // else it may have been a direction that moves the window
            return
        }
        if (hidden || binding || prefs.contains(token) || !appOpen) return press(token)
        hold(target() ?: return)
    }

    /** The window now follows the pointer and the head, until [drop]. */
    private fun hold(window: AppWindow) {
        releaseTouch()
        toFront(window)
        if (!beam.on) summon()
        heldYaw = wrap(window.at.yaw - cursor.yaw)
        heldY = window.at.y - cursor.y
        lastAim = aim(Pose.forward(renderer.view))
        held = window
    }

    private fun drop() {
        if (held != null) session.changed()
        held = null
        if (!steering.moving) return
        steering.stop()
        if (!steering.pointer) hidePointer() // else Select would press the Move button again
    }

    /** The Move button in a window's title. */
    private fun pickUp(window: AppWindow) {
        hold(window)
        steering.grab()
        toast("Move it with the directions or your head, then press Select")
        repaintDock()
    }

    /** The window that buttons act on: under the pointer or, with no pointer, where you look. Otherwise the front one. */
    private fun target(): AppWindow? =
        windowAt(if (pointing()) cursor.direction() else Pose.forward(renderer.view)) ?: windows.lastOrNull()

    private fun toFront(window: AppWindow) {
        if (windows.lastOrNull() === window) return
        windows = windows - window + window
        session.changed()
        renderer.panels = windows.map { it.panel }
        window.id?.let { send("F $it") }
        if (appOpen && keyboard != null) checkFocus()
        repaintTitles()
    }

    /** Resizes the app's display in place, so the app stays open. */
    private fun reshape(window: AppWindow, landscape: Boolean, size: WindowSize) {
        releaseTouch()
        window.panel.reshape(landscape, size)
        window.display?.resize(window.panel.width, window.panel.height, APP_DPI)
        arrange(ordered(), center = rowYaw)
        session.changed()
    }

    private fun rotate(window: AppWindow) = reshape(window, !window.at.landscape, window.at.size)

    /** The Size button in a window's title. */
    private fun resize(window: AppWindow) {
        val size = window.at.size.next()
        toFront(window)
        keepSize(window.pkg, size)
        reshape(window, window.at.landscape, size)
        toast("Window size: ${size.label}")
        repaintDock()
    }

    /** An app opens in the size that it had last. */
    private fun keepSize(pkg: String, size: WindowSize) {
        val edit = windowSizes.edit()
        (if (size == WindowSize.NORMAL) edit.remove(pkg) else edit.putInt(pkg, size.percent)).apply()
    }

    private var opened = listOf<AppWindow>() // in the order they were opened, for the layout
    private fun ordered() = opened.map { it.at }

    private fun launchApp(app: App) {
        if (app === marketApp) { library.opened(app); return openMarket() }
        if (app === photosApp || app === videosApp) { library.opened(app); return openGallery(app === videosApp) }
        if (opensInVr(app)) {
            opening = app
            return if (windows.isEmpty() && helper != null) openVrApp() else go(Page.VR_OPEN)
        }
        val pkg = app.pkg
        windows.lastOrNull { it.pkg == pkg }?.let { library.opened(app); toFront(it); return go(Page.APP) }
        if (helper == null) { toast(NEEDS_HELPER); return repaintDock() }
        if (windows.size >= MAX_WINDOWS) { toast("Close a window first: $MAX_WINDOWS are open"); return repaintDock() }
        withProjection { launch(app) }
    }

    /** Runs [run] once this app may show others, which Android asks the user about before Android 14. */
    private fun withProjection(failed: () -> Unit = {}, run: () -> Unit) {
        if (canOpenWindows) return run()
        pending.add(run to failed)
        if (!asking) askProjection()
    }

    /** Asked when opening a VR app costs something. */
    private fun confirmVr(): WindowSpec {
        val notes = listOfNotNull(
            if (windows.isEmpty()) null else "This closes your open app windows.",
            if (helper != null) null else "The helper is not connected, so no controller button\ncan bring you back here.")
        return WindowSpec("Open ${opening?.label}", "VR app",
            listOf(button("Cancel", 660f) { go(Page.LIBRARY) }, button("Open", 320f) { openVrApp() }),
            R.drawable.ic_vrapp, (notes.ifEmpty { listOf("It takes over the whole screen.") }).joinToString("\n"))
    }

    private var inVrApp = false // one was opened and VR has not come back since

    /** Hands the phone's screen to an app that draws its own VR. The helper watches for the way back. */
    private fun openVrApp() {
        val app = opening ?: return
        opening = null
        inVrApp = true
        if (helper != null) {
            val homes = launchers().filter { it != app.pkg }
            // On a DualSense only PS leaves, as games need the other buttons.
            val buttons = prefs.all.filter { it.value == Action.HOME.name && !it.key.startsWith("ds:") }.keys
            send((listOf("O", app.component, homes.joinToString(",").ifEmpty { "-" }) + buttons).joinToString(" "))
            library.opened(app)
            if (session.reopening) session.discard()
            windows.forEach { removeWindow(it) } // the helper has closed their apps
            leave() // the VR app must be seen
        } else try {
            leave()
            startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
                .setComponent(ComponentName.unflattenFromString(app.component))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED))
            library.opened(app)
        } catch (e: RuntimeException) { // gone, or not open to other apps
            toast("${app.label} did not open: ${e.message}")
            setAway(false)
            updateOverlay()
        }
        go(Page.LIBRARY)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        asking = false
        val waiting = pending.toList()
        pending.clear()
        if (resultCode != RESULT_OK || data == null) { waiting.forEach { it.second() }; toast("Screen permission denied"); return render() }
        try {
            val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            projection = manager.getMediaProjection(resultCode, data)?.also { watchProjection(it) }
        } catch (e: Exception) { waiting.forEach { it.second() }; toast("No screen access: ${e.message}"); return render() }
        waiting.forEach { it.first() }
    }

    /** Android ends screen access when another app starts to record or cast. The windows' displays end with it. */
    private fun watchProjection(watched: MediaProjection) = watched.registerCallback(object : MediaProjection.Callback() {
        override fun onStop() {
            if (projection !== watched) return
            projection = null
            if (windows.isEmpty()) return
            toast("Android ended screen access: app windows closed")
            repaintDock()
            windows.forEach { window -> window.id?.let { send("C $it") } }
            loseWindows()
        }
    }, null)

    /** Takes out all windows because their apps cannot be shown any more, and offers to open them again. */
    private fun loseWindows() {
        val before = snapshot()
        windows.forEach { removeWindow(it) }
        session.lost(before)
        offerAgain()
    }

    private fun launch(app: App) {
        library.opened(app)
        session.moveOn()
        rowYaw = menuYaw // the menu may have been opened facing another way
        openWindow(app.label, app.pkg, app.component) { id -> send("L $id ${app.component}") }
        go(Page.APP)
    }

    /** The app windows as they are now. */
    private fun snapshot() = sessionOf(
        opened.map { SavedWindow(it.pkg, it.component, it.at.landscape, it.at.moved, it.at.yaw, it.at.y) },
        windows.lastOrNull()?.pkg ?: "")

    /** What starts the apps that can have a window, by package. */
    private fun launchable() = apps.filter { !opensInVr(it) }.groupBy({ it.pkg }, { it.component })

    /** The windows to offer again that can be opened now. */
    private fun toReopen(): List<SavedWindow> {
        val offered = session.offered ?: return emptyList()
        return reopenable(offered, launchable(), windows.map { it.pkg }.toSet(), MAX_WINDOWS - windows.size)
    }

    private fun reopen(found: List<SavedWindow>) {
        rowYaw = menuYaw
        session.reopen(found)
        toast(if (helper == null) "Waiting for the helper" else "Opening your apps")
        go(Page.HOME)
    }

    private fun reopenNext(step: Reopen) {
        when (step) {
            is Reopen.Wait -> {}
            is Reopen.Ask -> withProjection({ session.cancel(); offerAgain() }) {}
            is Reopen.Open -> reopenWindow(step.window)
            is Reopen.Drop -> windows.firstOrNull { it.pkg == step.window.pkg }?.let { window ->
                window.id?.let { send("C $it") }
                removeWindow(window)
            }
            is Reopen.Done -> {
                sortRow()
                windows.firstOrNull { it.pkg == step.front }?.let { toFront(it) }
                toast(if (step.opened == 1) "1 app is open again" else "${step.opened} apps are open again")
                repaintDock()
            }
            is Reopen.GiveUp -> { toast("The helper did not connect"); repaintDock(); offerAgain() }
        }
    }

    private fun reopenWindow(saved: SavedWindow) {
        if (windows.any { it.pkg == saved.pkg }) return session.opened(saved.pkg)
        if (windows.size >= MAX_WINDOWS) return session.closed(saved.pkg)
        openWindow(labelOf(saved.pkg), saved.pkg, saved.component, saved) { id -> send("L $id ${saved.component}") }
        if (page == Page.HOME && setup == null && !binding) go(Page.APP) else repaintTitles() // the user may be in a menu by now
    }

    /** Shows the offer to reopen windows, unless the user is busy with something else. */
    private fun offerAgain() { if (page == Page.HOME && setup == null && !binding) home() }

    /** Something opened in a new task: from an open app, a notification or a call. Without a window it would cover VR. */
    private fun adopt(task: String, pkg: String) {
        if (away) return // the user is on the phone's own screen; the helper offers it again if it covers VR later
        if (windows.size >= MAX_WINDOWS) {
            toast("Close a window first: $MAX_WINDOWS are open")
            repaintDock()
            return send("W 0 $task")
        }
        withProjection({ send("W 0 $task") }) {
            openWindow(labelOf(pkg), pkg, "", failed = { send("W 0 $task") }) { id -> send("W $id $task") }
            releaseTouch()
            if (!appOpen && setup == null && !binding) go(Page.APP) else repaintTitles() // it asked for attention
        }
    }

    /**
     * Adds a window next to the others, or where it was [saved]. [component] is what starts its app, or empty if that
     * runs already. [fill] gets the display id once the display exists.
     */
    private fun openWindow(label: String, pkg: String, component: String, saved: SavedWindow? = null, failed: () -> Unit = {},
                           fill: (Int) -> Unit) {
        lateinit var window: AppWindow
        val panel = AppPanel { surface ->
            runOnUiThread {
                val existing = window.display
                if (isDestroyed || window !in windows) { surface.release(); if (existing == null) failed() } // closed before it was ready
                else if (existing != null) existing.surface = surface
                else try {
                    val created = createDisplay(window.panel, surface)
                    window.display = created
                    fill(created.display.displayId)
                } catch (e: Exception) {
                    toast("No virtual display: ${e.message}")
                    failed()
                    removeWindow(window)
                }
            }
        }
        panel.reshape(saved?.landscape == true, WindowSize.of(windowSizes.getInt(pkg, WindowSize.NORMAL.percent)))
        window = AppWindow(label, pkg, component, panel,
            onClose = { closing -> closing.id?.let { send("C $it") }; removeWindow(closing) },
            onKeyboard = { on -> // on another window's title it moves the keyboard there
                val front = windows.lastOrNull() === on
                toFront(on)
                if (front || keyboard == null) toggleKeyboard()
            },
            onMove = { pickUp(it) },
            onPointer = { switchPointer() },
            onSize = { resize(it) })
        window.pointer.active = steering.pointer
        windows = windows + window
        opened = opened + window
        renderer.panels = windows.map { it.panel }
        if (saved != null && session.placed) window.at.putBack(saved, rowYaw)
        else arrange(ordered(), window.at, aim(Pose.forward(renderer.view)).first, rowYaw)
        session.changed()
        watchPopups()
        view.queueEvent { renderer.attach(panel) }
    }

    /** A display for one app window. It is public, so that the helper may put other apps on it. */
    private fun createDisplay(panel: AppPanel, surface: Surface): VirtualDisplay {
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        if (needsProjection)
            return projection!!.createVirtualDisplay("vr-app", panel.width, panel.height, APP_DPI, flags, surface, null, null)!!
        val manager = getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        return manager.createVirtualDisplay("vr-app", panel.width, panel.height, APP_DPI, surface, flags)!!
    }

    /** Takes a window out of the scene. Its app has closed or is about to. */
    private fun removeWindow(window: AppWindow) {
        if (window !in windows) return
        if (touched === window) { touching = false; touched = null }
        if (held === window) drop()
        windows = windows - window
        opened = opened - window
        session.closed(window.pkg)
        session.changed()
        renderer.panels = windows.map { it.panel }
        window.display?.release()
        view.queueEvent { renderer.detach(window.panel) }
        arrange(ordered(), center = rowYaw)
        watchPopups()
        windows.lastOrNull()?.id?.let { send("F $it") }
        if (windows.isEmpty() && appOpen) { go(Page.HOME); offerAgain() } else repaintTitles()
        if (windows.isEmpty() && away && stopped && overlay == null && active) release() // nothing needs VR now
    }

    private fun send(line: String) { if (!io.isShutdown) io.execute { helper?.println(line) } }

    private fun press(token: String) {
        if (hidden) { // only the way back works, so that nothing unseen is pressed
            val bound = prefs.getString(token, null)
            if (if (bound != null) bound == Action.HOME.name else DualSense.defaultAction(token) == Action.HOME) send("M")
            return
        }
        if (handOver()) { // the user's own Home button always leads out, and PS or a held Menu button too
            if (prefs.getString(token, null) == Action.HOME.name) return openPcMenu()
            return pc.session.hands.press(token)
        }
        theatre.wake()
        making?.let { return bind(it, token) }
        if (travels(token)) return
        // A button of the other Joy-Con presses where that one points.
        if (!touching && held == null && ":1:" in token && beam.take(token.substringBefore(":1:"), SystemClock.uptimeMillis())) followBeam()
        // A stick moves a focused slider even if only other buttons are bound to Left and Right.
        if (popup == null && hover?.kind == Tile.Kind.SLIDER && !prefs.contains(token)) {
            val sign = Sticks.sideways(token)
            if (sign != 0) return sliderOf(hover!!).press(sign)
        }
        // A saved binding wins; DualSense works without setup, other controllers are asked to bind first.
        val preset = DualSense.defaultAction(token)
        if (prefs.all.isEmpty() && !token.startsWith("ds:")) {
            if (setup == SetupStep.WELCOME || setup == SetupStep.ROOT) return // the root notice comes first
            if (setup != null) setup = SetupStep.LAYOUT
            startBinding()
            making?.hold(token) // the same push must not count for the first action
            return
        }
        // The phone's own buttons are out of reach in the viewer.
        if (!prefs.contains(token)) when (token) {
            DualSense.token(DualSense.Button.R3) -> return recenter()
            DualSense.token(DualSense.Button.L1) -> return changeVolume(AudioManager.ADJUST_LOWER)
            DualSense.token(DualSense.Button.R1) -> return changeVolume(AudioManager.ADJUST_RAISE)
        }
        if (Sticks.recenters(token) && !prefs.contains(token)) return recenter()
        if (token == DualSense.token(DualSense.Button.SQUARE) && !prefs.contains(token)) {
            if (appOpen) toggleKeyboard()
            else if ((page == Page.LIBRARY || page == Page.MARKET) && setup == null && popup == null) {
                if (keyboard != null) closeSearch()
                else { if (page == Page.MARKET) store.market.startSearch() else library.startSearch(); openSearch() }
            }
            return
        }
        val action = prefs.getString(token, null)?.let { Action.valueOf(it) } ?: preset
            // Unbound R2 selects in the menus and browser.
            ?: (if (token == DualSense.token(DualSense.Button.R2) && !appOpen) Action.SELECT else return)
        // The popup or notification you look at, unless the pointer is in use.
        if (action == Action.SELECT && (onWeb && !beam.on || !pointing()) && layout?.tiles.orEmpty().any { it === gazed }) {
            dwell.consume()
            return gazeClick()
        }
        if (popup != null) when (action) {
            Action.SELECT -> return if (pointing()) pressPointer(hold = false)
                else hover?.takeIf { it in tiles() }?.run?.invoke() ?: focus(tiles().firstOrNull())
            Action.BACK -> return closePopup()
            Action.UP, Action.DOWN, Action.LEFT, Action.RIGHT -> { highlight(); return move(action) }
            Action.HOME, Action.ROTATE -> {}
        }
        if (appOpen || page == Page.BROWSER) when (steering.press(action, token, aiming = beam.on && pointing())) {
            Steered.NO -> {}
            Steered.DIRECTION -> return
            Steered.TOUCH -> { releaseTouch(); return pointerDown() }
            Steered.DROP -> return drop()
        }
        if (appOpen) {
            if (action == Action.HOME) return open(Page.LIBRARY)
            if (action == Action.SELECT) {
                // Many apps ignore D-pad keys, so Select taps while the pointer is visible.
                if (pointing()) { if (!touching && held == null) pressPointer(hold = false); return }
                val key = keyboard?.keys?.firstOrNull { it === hover }
                val seen = gazed as? Tile
                // A highlighted key wins over the key you look at, but not over a window's title buttons.
                if (key != null && (seen == null || seen.kind == Tile.Kind.KEY)) return key.run()
                if (seen != null) { dwell.consume(); return gazeClick() }
            }
            if (keyboard != null) when (action) {
                Action.BACK -> return toggleKeyboard()
                Action.UP, Action.DOWN, Action.LEFT, Action.RIGHT -> { highlight(); return move(action) }
                else -> {}
            }
            val window = target() ?: return
            if (action == Action.ROTATE) return rotate(window)
            toFront(window)
            if (action != Action.BACK) highlight() // back to D-pad navigation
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
                    if (pointerShown && !beam.on) click(browserPointer.x, browserPointer.y)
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
        if (page == Page.MEDIA) return moveMedia(action)
        if (setup != null && (action == Action.BACK || action == Action.HOME)) {
            if (action == Action.BACK) setup?.previous()?.let { showSetup(it) }
            return
        }
        when (action) {
            // With gaze off nothing is highlighted at first: the first press only shows the focus.
            Action.SELECT -> if (pointing()) pressPointer(hold = false) else hover?.run?.invoke() ?: focus(tiles().firstOrNull())
            Action.BACK -> if (page != Page.HOME) back()
            Action.HOME -> home()
            Action.ROTATE -> if (page == Page.LIBRARY && popup == null)
                gridApps[if (pointing()) tileAt(cursor.direction()) else hover]?.let { toggleFavorite(it) }
            else -> { highlight(); move(action) }
        }
    }

    /** Back from pointing to the highlight. */
    private fun highlight() { dismissBeam(); hidePointer() }

    private fun back() = when (page) {
        Page.PICKER -> folderUp()
        Page.JOYCONS -> go(Page.CONTROLLERS)
        Page.BACKGROUND, Page.VIEWER, Page.RESET, Page.VR_APPS, Page.CONTROLLERS -> go(Page.SETTINGS)
        Page.VR_OPEN -> go(Page.LIBRARY)
        Page.QUICK -> if (viewing != null) go(Page.MEDIA) else home()
        Page.GALLERY -> if (gallery.back()) showGallery() else open(Page.LIBRARY)
        Page.MARKET -> if (keyboard != null) closeSearch() else if (store.market.back()) showMarket() else open(Page.LIBRARY)
        Page.MARKET_APP -> leaveMarketApp()
        Page.MEDIA -> leaveMedia()
        Page.FORMAT -> go(Page.MEDIA)
        Page.PCVR -> if (pcFocus.playing) pressPcTile() else home()
        Page.LAYOUTS -> open(Page.QUICK)
        Page.LAYOUT -> open(Page.LAYOUTS)
        Page.LIBRARY -> if (keyboard != null) closeSearch() else if (library.back()) render() else home()
        Page.NOTICE -> open(Page.NOTICES)
        Page.VIEWER_TRIAL -> endTrial(false)
        else -> home()
    }

    /** D-pad focus. Past the side of a grid it turns the page. */
    private fun move(action: Action) {
        if (popup == null && hover?.kind == Tile.Kind.SLIDER && (action == Action.LEFT || action == Action.RIGHT))
            return sliderOf(hover!!).press(if (action == Action.LEFT) -1 else 1)
        val tiles = tiles()
        // The dock is treated as lying below the window.
        val rects = tiles.map { floatArrayOf(it.x, it.y + if (it.kind == Tile.Kind.DOCK) WINDOW_HEIGHT else 0, it.w, it.h) }
        val current = tiles.indexOfFirst { it === hover }
        val next = neighbor(rects, current, action)
        val turns = when (hover?.kind) {
            Tile.Kind.APP, Tile.Kind.FILE -> true
            Tile.Kind.ROW -> page == Page.LAYOUTS || page == Page.NOTICES // a single row is out of reach of the arrows
            else -> false
        }
        if (next == current && turns &&
            (action == Action.LEFT || action == Action.RIGHT)) {
            if (turnPage(if (action == Action.LEFT) -1 else 1)) focus(windowSpec!!.tiles.first())
            return
        }
        focus(tiles.getOrNull(next))
    }

    private fun connect() {
        val mine = ++generation
        if (setup != null) checkRoot() // even with a helper running, which may lack root
        Thread {
            var askedRoot = false
            var replaced = false
            var silent = 0
            var connectedAt = 0L
            while (active && mine == generation) {
                try {
                    val s = Socket("127.0.0.1", PORT)
                    socket = s
                    reached = true
                    s.getOutputStream().write("$GREETING\n".toByteArray())
                    val lines = s.getInputStream().bufferedReader()
                    s.soTimeout = HELPER_WAIT
                    val first = try { lines.readLine() } catch (e: SocketTimeoutException) { null }
                    s.soTimeout = 0
                    // A slow helper is left alone. Ending it would leave Android's settings as it changed them.
                    if (first == null && ++silent < SILENT_TRIES) { s.close(); Thread.sleep(1500); continue }
                    silent = 0
                    // Another build's helper does not understand this one's window commands.
                    if (first != "V " + buildId(packageCodePath, File(packageCodePath).lastModified())) {
                        s.close()
                        if (!replaced) {
                            replaced = true
                            runOnUiThread { toast("Replacing an old helper"); repaintDock() }
                            startHelper()
                        } else runOnUiThread { toast("Old helper running: start it again, or restart the phone"); repaintDock() }
                        Thread.sleep(3000)
                        continue
                    }
                    replaced = false
                    connectedAt = SystemClock.uptimeMillis()
                    helper = PrintWriter(s.getOutputStream(), true)
                    later { if (away) tellSight(); if (motion) send("Z 1"); checkPairings(); render(); watchPopups() }
                    lines.forEachLine { line ->
                        later {
                            if (line.startsWith("B ")) press(line.substring(2))
                            else if (line.startsWith("I ")) { if (storeUsed) store.finished(line.substring(2)) }
                            // Those two end in press() as well, where your own Home button is known.
                            else if (!line.startsWith("R ") && !line.startsWith("G ") && handOver() && pc.session.hands.line(line)) {}
                            else if (line.startsWith("S ")) { toast(line.substring(2)); repaintDock() }
                            else if (line.startsWith("R ")) trigger(line.substring(2) != "0")
                            else if (line.startsWith("Z ")) turnedHand(line)
                            else if (line.startsWith("H ")) joyCons.send(line)
                            else if (line == "K") joyCons.edited()
                            else if (line == "K 1") pairingNeedsFix()
                            else if (line.startsWith("G ")) grip(line.substring(2) != "0")
                            else if (line.startsWith("N ")) line.split(" ").let { adopt(it[1], it[2]) }
                            else if (line.startsWith("X ")) windows.firstOrNull { it.id == line.substring(2).toInt() }?.let { removeWindow(it) }
                            else if (line.startsWith("Y ")) windows.firstOrNull { it.id == line.substring(2).toInt() }?.let { session.opened(it.pkg) }
                            else if (line.startsWith("J ")) controllerCount(line)?.let {
                                if (it < controllers ?: 0) pc.session.hands.clear() // the others come back when they are used
                                controllers = it
                            }
                            else if (line == "U" || line.startsWith("U ")) letGo(line.drop(2))
                            else if (line == "E") { setAway(false); updateOverlay() } // the VR app did not open
                            else if (line.startsWith("D ")) { if (!hidden) swiped(line.substring(2).toFloatOrNull() ?: 0f) }
                            else if (line.startsWith("P ")) line.split(" ").let {
                                val name = it.getOrNull(3) // of a controller whose stick the user can bind instead
                                if (name == null || !binding && Sticks.drivesPointer(name, prefs.all.keys))
                                    stickMoved(it[1].toFloat(), it[2].toFloat())
                            }
                        }
                    }
                } catch (e: Exception) {
                    reached = false
                    // Leaving VR closes the connection too, and must not start another helper.
                    if (!askedRoot && active && mine == generation) { askedRoot = true; runOnUiThread { checkRoot() } }
                }
                val wasConnected = helper != null
                helper = null
                // One that ran for a while may be started again. One that keeps failing would ask for root each time.
                if (wasConnected && SystemClock.uptimeMillis() - connectedAt > 60_000) askedRoot = false
                if (wasConnected) later { render(); watchPopups() }
                later {
                    if (wasConnected) pc.session.hands.clear()
                    if (wasConnected && storeUsed) store.helperGone()
                    making?.release("")
                    if (mine == generation) controllers = null
                    sliders.forEach { it.release() }
                    releaseTouch()
                    drop()
                    steering.stop()
                    if (beam.on) endBeam()
                    beam.clear()
                    cursor.stick(0f, 0f)
                    browserPointer.stick(0f, 0f)
                    if (wasConnected && windows.isNotEmpty()) { // nothing can control or close them now
                        status.note(PhoneStatus.Topic.HELPER, "Helper stopped: app windows closed")
                        loseWindows()
                    }
                }
                Thread.sleep(1500)
            }
        }.start()
    }

    // With an app open this activity may lose focus or be paused, so work stops in onStop only when idle.
    override fun onStart() {
        super.onStart()
        stopped = false
        setAway(false)
        view.onResume()
        if (!active) { // else it goes on, as a restart can move the front
            active = true
            status.restart()
            controllers = null
            startedAt = SystemClock.uptimeMillis()
            registerReceiver(batteryChanges, IntentFilter(Intent.ACTION_BATTERY_CHANGED))?.let { readBattery(it) }
            connect()
            startTracking()
        }
        health.hold(SystemClock.elapsedRealtimeNanos())
        readDisplay()
        if (page == Page.BROWSER) browser?.resume()
        if (page == Page.QUICK) { readVolume(); music.start() }
        if (page == Page.MARKET || page == Page.MARKET_APP) store.open()
        if (!running) { running = true; lastFrame = 0L; nextFrame() }
        updateOverlay()
        render()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        setAway(false)
        updateOverlay()
        updateAmbient()
    }

    override fun onPause() {
        resumed = false
        if (isFinishing) updateOverlay() // Android may take a while to destroy the activity
        updateAmbient()
        super.onPause()
    }

    /** Exit VR, or the phone's Back button. */
    override fun finish() {
        session.end()
        super.finish()
        updateOverlay() // onPause does this too, but not if an app window has the focus
    }

    override fun onStop() {
        stopped = true
        session.flush(snapshot()) // Android may end the app from now on
        // Under the overlay something else is in front, but the user still sees VR.
        if (overlay == null) {
            browser?.pause()
            restMedia()
            if (windows.isEmpty()) release()
        }
        showPc()
        super.onStop()
    }

    private fun release() {
        saveSliders()
        sliders.forEach { it.release() }
        music.stop()
        steering.stop()
        joyCons.stop()
        if (active) unregisterReceiver(batteryChanges)
        active = false
        running = false
        Choreographer.getInstance().removeFrameCallback(frame)
        io.execute { socket?.close() }
        sensors.unregisterListener(this)
        displays.unregisterDisplayListener(displayChanges)
        view.onPause()
    }

    @Suppress("DEPRECATION") // later versions send fewer levels, but still these
    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= TRIM_MEMORY_RUNNING_LOW) browser?.trim()
    }

    override fun onDestroy() {
        if (isFinishing) session.end() else if (session.reopening) session.cancel() else session.flush(snapshot())
        unregisterReceiver(leaving)
        unregisterReceiver(timerDue)
        (getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(timerAlarm)
        timerSound.stop()
        inputs.unregisterInputDeviceListener(inputChanges)
        lower()
        PopupService.current?.watch(null)
        if (PopupService.client === alerts) PopupService.client = null
        if (windows.isNotEmpty()) send("Q") // before release, which disconnects the helper
        release()
        browser?.destroy()
        browser = null
        player.destroy()
        pc.close()
        if (current === this) current = null
        mediaLibrary.close()
        if (storeUsed) store.close()
        homeScene.close()
        ambient?.release()
        ambient = null
        windows.forEach { it.display?.release() }
        projection.also { projection = null }?.stop()
        io.shutdown()
        trackingThread.quit()
        previewRound++
        files.shutdown()
        super.onDestroy()
    }

    // The phone's own Back button leaves a menu page before it leaves VR.
    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (SystemClock.uptimeMillis() < backIgnored) return // meant for a popup that was already gone
        val step = setup
        if (step != null && binding) cancelBinding()
        else if (step?.previous() != null) showSetup(step.previous()!!)
        else if (step != null || page == Page.HOME && !binding) @Suppress("DEPRECATION") super.onBackPressed()
        else if (page == Page.BROWSER) { if (browser?.back() != true) closeBrowser() }
        else if (binding) home()
        else if (appOpen && keyboard != null) toggleKeyboard()
        else if (appOpen) open(Page.LIBRARY)
        else back()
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
        if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP || event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) return volumeKey(event)
        if (!gamepad) return super.dispatchKeyEvent(event)
        if (event.repeatCount != 0) return true
        val pad = event.device
        val token = if (pad == null || !DualSense.matches(pad.vendorId, pad.productId)) "k:${event.keyCode}"
            else dualSenseButton(pad, event)?.let { DualSense.token(it) } ?: return true
        if (event.action == KeyEvent.ACTION_DOWN) press(token) else if (event.action == KeyEvent.ACTION_UP) letGo(token)
        return true
    }

    private var volumeHeld = false // volume up was held, which recentered the view

    /** Changes the volume without Android's own slider, which would cover VR. Holding volume up recenters. */
    private fun volumeKey(event: KeyEvent): Boolean {
        val up = event.keyCode == KeyEvent.KEYCODE_VOLUME_UP
        if (event.action == KeyEvent.ACTION_DOWN) {
            if (event.repeatCount == 0) volumeHeld = false
            else if (up && !volumeHeld) { volumeHeld = true; recenter() }
            if (!up) changeVolume(AudioManager.ADJUST_LOWER)
        } else if (up && event.action == KeyEvent.ACTION_UP && !volumeHeld) changeVolume(AudioManager.ADJUST_RAISE)
        return true
    }

    private fun changeVolume(direction: Int) {
        try { audio.adjustStreamVolume(AudioManager.STREAM_MUSIC, direction, 0) }
        catch (e: SecurityException) { toast("Android refused to change the volume"); return repaintDock() }
        readVolume()
        if (page == Page.QUICK) drawSliders()
        toast("Volume $volumeNow of $maxVolume")
        repaintDock()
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

    // Without the helper, Android turns the DualSense touchpad into a mouse. On pages with sliders it moves one instead.
    private var mouseX = 0f
    private fun touchpadMouse(event: MotionEvent): Boolean {
        val pad = event.device ?: return false
        if (event.source and InputDevice.SOURCE_MOUSE != InputDevice.SOURCE_MOUSE ||
            !DualSense.matches(pad.vendorId, pad.productId)) return false
        val from = mouseX
        mouseX = event.x
        if (swipeTile() == null) return false
        val moved = event.actionMasked == MotionEvent.ACTION_HOVER_MOVE || event.actionMasked == MotionEvent.ACTION_MOVE
        if (moved) swiped((event.x - from) / view.width.coerceAtLeast(1))
        return true
    }

    override fun dispatchTouchEvent(event: MotionEvent) = touchpadMouse(event) || super.dispatchTouchEvent(event)

    private var hatX = 0
    private var hatY = 0
    private var stickX = 0
    private var stickY = 0
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (touchpadMouse(event)) return true
        if (event.source and InputDevice.SOURCE_JOYSTICK != InputDevice.SOURCE_JOYSTICK) return super.dispatchGenericMotionEvent(event)
        val x = Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_X))
        val y = Math.round(event.getAxisValue(MotionEvent.AXIS_HAT_Y))
        val pad = event.device
        val dualSense = pad != null && DualSense.matches(pad.vendorId, pad.productId)
        val plays = handOver()
        if (x != hatX) { hatX = x; turned(true, x, "x", dualSense) }
        if (y != hatY) { hatY = y; turned(false, y, "y", dualSense) }
        // A right Joy-Con reports its only stick on the right stick's axes.
        val rightJoyCon = pad != null && pad.vendorId == 0x057e && pad.productId == 0x2007
        val (axisX, axisY) = if (rightJoyCon)
            (if (pad.getMotionRange(MotionEvent.AXIS_Z) != null) MotionEvent.AXIS_Z to MotionEvent.AXIS_RZ
                else MotionEvent.AXIS_RX to MotionEvent.AXIS_RY)
            else MotionEvent.AXIS_X to MotionEvent.AXIS_Y
        val sx = DualSense.stick(stickX, event.getAxisValue(axisX))
        val sy = DualSense.stick(stickY, event.getAxisValue(axisY))
        if (plays) {
            stickX = sx
            stickY = sy
            pc.session.hands.stick(!rightJoyCon, event.getAxisValue(axisX), event.getAxisValue(axisY))
            if (pad != null && !rightJoyCon) rightStick(pad, dualSense)?.let { (rightX, rightY) ->
                pc.session.hands.stick(false, event.getAxisValue(rightX), event.getAxisValue(rightY))
            }
            pc.session.hands.trigger(true, maxOf(event.getAxisValue(MotionEvent.AXIS_LTRIGGER), event.getAxisValue(MotionEvent.AXIS_BRAKE)))
            pc.session.hands.trigger(false, maxOf(event.getAxisValue(MotionEvent.AXIS_RTRIGGER), event.getAxisValue(MotionEvent.AXIS_GAS)))
            return true
        }
        if (sx != stickX) { stickX = sx; turned(true, sx, "ax", dualSense) }
        if (sy != stickY) { stickY = sy; turned(false, sy, "ay", dualSense) }
        // Without the helper the right stick still drives the pointer in the menus and browser.
        if (pad != null && !rightJoyCon && !binding) rightStick(pad, dualSense)?.let { (rightX, rightY) ->
            stickMoved(event.getAxisValue(rightX), event.getAxisValue(rightY))
        }
        return true
    }

    /** A D-pad or stick went to a side, or back to the middle (0). [axis] is the start of its tokens. */
    private fun turned(horizontal: Boolean, sign: Int, axis: String, dualSense: Boolean) {
        fun button(side: Int) = DualSense.token(DualSense.direction(horizontal, side)!!)
        if (sign != 0) press(if (dualSense) button(sign) else "$axis:$sign")
        else if (dualSense) { letGo(button(-1)); letGo(button(1)) }
        else letGo(axis)
    }

    /** The axes of a gamepad's right stick, or null if unclear: triggers can be on such axes too, and rest at one end. */
    private fun rightStick(pad: InputDevice, dualSense: Boolean): Pair<Int, Int>? {
        fun has(axis: Int) = pad.getMotionRange(axis) != null
        val z = has(MotionEvent.AXIS_Z) && has(MotionEvent.AXIS_RZ)
        val rx = has(MotionEvent.AXIS_RX) && has(MotionEvent.AXIS_RY)
        val triggers = has(MotionEvent.AXIS_LTRIGGER) || has(MotionEvent.AXIS_BRAKE)
        return if (z && (dualSense || !rx || triggers)) MotionEvent.AXIS_Z to MotionEvent.AXIS_RZ
            else if (rx && !z) MotionEvent.AXIS_RX to MotionEvent.AXIS_RY
            else null
    }

    /** Starts the best sensors this phone has, or starts them again. */
    private fun startTracking() {
        sensors.unregisterListener(this)
        fun has(type: Int) = sensors.getDefaultSensor(type) != null
        val source = TrackingSource.choose(has(Sensor.TYPE_GAME_ROTATION_VECTOR), has(Sensor.TYPE_ROTATION_VECTOR),
            has(Sensor.TYPE_GYROSCOPE), has(Sensor.TYPE_ACCELEROMETER), has(Sensor.TYPE_MAGNETIC_FIELD))
        tracker.start(source)
        health.start(source, SystemClock.elapsedRealtimeNanos())
        val types = when (source) { // with a rotation sensor the gyroscope is only for prediction, and may be missing
            TrackingSource.GAME_ROTATION -> listOf(Sensor.TYPE_GAME_ROTATION_VECTOR, Sensor.TYPE_GYROSCOPE)
            TrackingSource.ROTATION -> listOf(Sensor.TYPE_ROTATION_VECTOR, Sensor.TYPE_GYROSCOPE)
            TrackingSource.GYRO_GRAVITY -> listOf(Sensor.TYPE_GYROSCOPE, Sensor.TYPE_ACCELEROMETER)
            TrackingSource.GRAVITY_MAGNET -> listOf(Sensor.TYPE_ACCELEROMETER, Sensor.TYPE_MAGNETIC_FIELD)
            TrackingSource.NONE -> emptyList()
        }
        for (type in types) sensors.getDefaultSensor(type)?.let {
            sensors.registerListener(this, it, SensorManager.SENSOR_DELAY_FASTEST, tracking)
        }
        displays.unregisterDisplayListener(displayChanges)
        displays.registerDisplayListener(displayChanges, null)
    }

    /** Which way up the screen is, and how far ahead to predict for it. */
    private fun readDisplay() {
        @Suppress("DEPRECATION")
        val display = windowManager.defaultDisplay
        tracker.turn = display.rotation
        refreshRate = display.refreshRate
        renderer.lead = Tracker.displayLead(display.refreshRate)
        renderer.framePeriod = (1e9f / display.refreshRate.coerceAtLeast(30f)).toLong()
        @Suppress("DEPRECATION")
        val metrics = DisplayMetrics().also { display.getRealMetrics(it) }
        if (metrics != renderer.metrics) renderer.metrics = metrics
    }

    /** The view is on the phone's screen. */
    private val inSight get() = !stopped || overlay != null
    /** The user went to the phone's own screen while app windows are open, so the helper still sends what is pressed. */
    private val hidden get() = away && stopped

    /** Says when head tracking gets worse or better, and tries to bring back sensors that stopped. */
    private fun checkTracking() {
        val time = SystemClock.elapsedRealtimeNanos()
        if (time - healthChecked < HEALTH_NANOS) return
        healthChecked = time
        // Newer Android versions may send an app in the background no samples.
        if (!inSight) return health.hold(time)
        val arrival = tracker.lastArrival
        if (health.update(time, arrival)) status.note(PhoneStatus.Topic.TRACKING, health.message())
        if (sensorRestart.due(time, health.state, arrival)) startTracking()
    }

    // Both of these run on the tracking thread.
    override fun onSensorChanged(event: SensorEvent) {
        val arrival = SystemClock.elapsedRealtimeNanos()
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> tracker.gyro(event.values, event.timestamp, arrival)
            Sensor.TYPE_ACCELEROMETER -> tracker.gravity(event.values, event.timestamp, arrival)
            Sensor.TYPE_MAGNETIC_FIELD -> tracker.magnet(event.values, event.timestamp, arrival)
            else -> tracker.rotation(event.values, event.timestamp, arrival)
        }
        pc.session.track(tracker, renderer.yawOffset)
    }

    override fun onAccuracyChanged(sensor: Sensor, accuracy: Int) {
        if (sensor.type == Sensor.TYPE_GAME_ROTATION_VECTOR || sensor.type == Sensor.TYPE_ROTATION_VECTOR) health.accuracy(accuracy)
    }

    companion object {
        /** The one there is, for [PcAttached]. Main thread only. */
        var current: MainActivity? = null
            private set
    }
}
