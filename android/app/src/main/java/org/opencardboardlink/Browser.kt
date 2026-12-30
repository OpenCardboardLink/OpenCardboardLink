package org.opencardboardlink

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.*
import android.webkit.*
import android.widget.*
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

// Higher makes pages larger, with less on screen: 280 lays them out about 730 CSS pixels wide.
// Older WebViews ignore it and use the phone screen's density, which PageFrame corrects.
private const val DPI = 280
private const val LIST_REFRESH_MILLIS = 1000L
private const val START = "https://start.opencardboardlink.invalid/"
private const val MAX_PAGES_FILE = 1_000_000L
private const val SAVE_DELAY_MILLIS = 1000L
private const val COUNT_DELAY_MILLIS = 300L
// The start page is drawn by our own views over this empty page, so titles from web sites are never HTML there and
// no web page can press its buttons. The page itself keeps the start page in the WebView's back history.
private const val START_PAGE = "<!DOCTYPE html><html><head><meta name=\"viewport\" content=\"width=device-width\">" +
    "<title>Start</title></head><body style=\"background:#1c1e23\"></body></html>"
// The WebView opens nothing for dates and times outside an activity's own window. So while such a field has the focus it
// is a text field, which takes what is typed in the format that the page expects.
private const val TYPED_DATES = """(function() {
    if (window.oclTypedDates) return;
    window.oclTypedDates = true;
    var formats = { date: 'YYYY-MM-DD', time: 'HH:MM', month: 'YYYY-MM', week: 'YYYY-W01', 'datetime-local': 'YYYY-MM-DDTHH:MM' };
    function change(e) {
        var field = e.target;
        if (!field || field.tagName !== 'INPUT' || !formats.hasOwnProperty(field.type) || field.disabled || field.readOnly) return;
        var type = field.type, hint = field.getAttribute('placeholder');
        field.type = 'text';
        field.placeholder = formats[type];
        field.addEventListener('blur', function back() {
            field.removeEventListener('blur', back);
            field.type = type;
            if (hint === null) field.removeAttribute('placeholder'); else field.placeholder = hint;
        });
    }
    document.addEventListener('mousedown', change, true);
})()"""
private val SITES = listOf("DuckDuckGo" to "https://duckduckgo.com/", "Wikipedia" to "https://en.wikipedia.org/",
    "YouTube" to "https://m.youtube.com/", "GitHub" to "https://github.com/")
private val DIM = Color.rgb(170, 174, 184)

/**
 * A web browser drawn on a private virtual display that the VR scene shows as a panel. It is our own window,
 * so it takes touches directly: no helper, root or screen capture permission. Main thread only.
 */
class Browser(
    private val activity: Activity,
    surface: Surface,
    private val onMessage: (String) -> Unit,
    /** Called when the user agrees to use the viewer that a link describes. */
    private val onViewer: (Viewer) -> Unit,
    /** Switches the directions between scrolling and driving the pointer. */
    private val onPointer: () -> Unit,
    private val onClose: () -> Unit,
) {
    private val display: VirtualDisplay
    private val presentation: Presentation
    private lateinit var web: WebView
    private lateinit var frame: PageFrame
    private var measured = false // whether the WebView's own density is known
    private lateinit var address: TextView
    private lateinit var keyboard: View
    private val letters = ArrayList<Button>()
    private var editing: StringBuilder? = null // the address being typed, or null
    private var shift = false
    private var downAt = 0L
    private var touched: View? = null // the window a held touch began in
    private var selection: ActionMode? = null // the toolbar for selected text

    private val downloads: Downloads
    private lateinit var offer: LinearLayout // asks before a file is downloaded or a viewer is used
    private lateinit var downloadsPanel: ScrollView
    private lateinit var downloadsPlace: TextView
    private lateinit var downloadRows: LinearLayout
    private val rows = LinkedHashMap<Long, Row>()
    private var deleting = -1L // the finished download whose Delete button was pressed once
    private val main = Handler(Looper.getMainLooper())
    private val refreshList: Runnable = object : Runnable {
        override fun run() { downloads.refresh(); main.postDelayed(this, LIST_REFRESH_MILLIS) }
    }

    private lateinit var fileView: DownloadView // the opened download
    private var opening = -1L // the download being read to show it, or -1

    private lateinit var star: ImageButton
    private lateinit var pointer: ImageButton
    private lateinit var startPanel: ScrollView
    private lateinit var startRows: LinearLayout
    private var removing: String? = null // the bookmark whose Remove button was pressed once
    private var clearing = false // whether Clear history was pressed once
    // Private to this app and left out of Android's backups, because it says which sites were visited.
    private val pagesFile = File(activity.noBackupFilesDir, "browser-pages")
    private val pages = readPages()
    private val saver = Executors.newSingleThreadExecutor()
    private var unsaved = false
    private val save = Runnable { savePages() }

    private val ads = AdBlock()
    private lateinit var shield: ImageButton
    private lateinit var adCount: TextView
    private val countWaiting = AtomicBoolean() // a page can have hundreds of requests blocked at once
    private val showCount = Runnable { countWaiting.set(false); showShield(web.url) }

    private lateinit var stage: FrameLayout // full-screen video, over everything
    private var leaveStage: WebChromeClient.CustomViewCallback? = null
    /** Called when a page's video starts to fill the browser, and when it ends. */
    var onFullScreen: (Boolean) -> Unit = {}
    private val fullScreen get() = stage.visibility == View.VISIBLE

    private class Row(val status: TextView, val open: Button, val button: Button)

    init {
        val manager = activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        display = manager.createVirtualDisplay("vr-browser", BROWSER_WIDTH, BROWSER_HEIGHT, DPI, surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)!!
        try {
            presentation = object : Presentation(activity, display.display, android.R.style.Theme_Material_NoActionBar) {
                override fun onActionModeStarted(mode: ActionMode) { super.onActionModeStarted(mode); selection = mode }
                override fun onActionModeFinished(mode: ActionMode) {
                    super.onActionModeFinished(mode)
                    if (selection === mode) selection = null
                }
            }
            // Web video needs this, and a dialog's window does not always get it from the app.
            presentation.window!!.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
            // Taking focus would steal the controller's key events from the VR activity.
            presentation.window!!.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            presentation.setContentView(build(presentation.context))
            presentation.show()
        } catch (e: RuntimeException) { // no WebView on this device, or the window was refused
            display.release()
            saver.shutdown()
            throw e
        }
        downloads = Downloads(activity, { showDownloads(it) }, onMessage)
        ads.allow(pages.adSites)
        saver.execute {
            try { ads.hosts = activity.assets.open("adblock.txt").bufferedReader().useLines { AdHosts.parse(it) } }
            catch (e: IOException) { main.post { onMessage("Ads are not blocked: ${e.message}") } }
        }
        // Scripts that a site keeps running for all its pages load things without asking the WebViewClient.
        if (Build.VERSION.SDK_INT >= 24) ServiceWorkerController.getInstance().setServiceWorkerClient(object : ServiceWorkerClient() {
            override fun shouldInterceptRequest(request: WebResourceRequest) = intercept(request)
        })
        startPage()
    }

    fun setSurface(surface: Surface) { display.surface = surface }

    /** A touch in display pixels. [action] is a MotionEvent action. */
    fun touch(action: Int, x: Float, y: Float) {
        if (action == MotionEvent.ACTION_DOWN) {
            downAt = SystemClock.uptimeMillis()
            touched = press(x, y)
            return
        }
        val view = touched ?: return
        if (action != MotionEvent.ACTION_MOVE) touched = null
        if (view.isAttachedToWindow) dispatch(view, action, x, y)
    }

    /** Gives a new touch to the window that Android would give it to, and returns that. */
    private fun press(x: Float, y: Float): View {
        val at = IntArray(2)
        for (popup in popups()) {
            val flags = flags(popup)
            if (flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE != 0) continue
            if (modal(popup)) { dispatch(popup, MotionEvent.ACTION_DOWN, x, y); return popup }
            popup.getLocationOnScreen(at)
            val inside = x >= at[0] && y >= at[1] && x < at[0] + popup.width && y < at[1] + popup.height
            if (inside) { if (dispatch(popup, MotionEvent.ACTION_DOWN, x, y)) return popup } // else its empty part was hit
            else if (flags and WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH != 0) dispatch(popup, MotionEvent.ACTION_OUTSIDE, x, y)
        }
        return presentation.window!!.decorView.also { dispatch(it, MotionEvent.ACTION_DOWN, x, y) }
    }

    private fun dispatch(view: View, action: Int, x: Float, y: Float): Boolean {
        val at = IntArray(2).also { view.getLocationOnScreen(it) }
        val event = MotionEvent.obtain(downAt, SystemClock.uptimeMillis(), action, x - at[0], y - at[1], 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        try { return view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    /** All windows of this app, kept up to date by Android, or null if it does not tell. */
    private val appWindows: List<*>? by lazy {
        try {
            val global = Class.forName("android.view.WindowManagerGlobal")
            global.getDeclaredField("mViews").apply { isAccessible = true }.get(global.getMethod("getInstance").invoke(null)) as? List<*>
        } catch (e: ReflectiveOperationException) { null }
    }

    /**
     * What the WebView has opened in windows of their own on the browser's display, the topmost first: the choices of a
     * drop-down list, handles and the toolbar for selected text. Touches have to be given to them one by one.
     */
    private fun popups(): List<View> {
        val page = presentation.window?.decorView
        return appWindows.orEmpty().filterIsInstance<View>().filter {
            it !== page && it.display?.displayId == display.display.displayId && it.isShown && it.layoutParams is WindowManager.LayoutParams
        }.asReversed()
    }

    private fun flags(popup: View) = (popup.layoutParams as WindowManager.LayoutParams).flags

    /** Whether it takes all touches, also those beside it. */
    private fun modal(popup: View) = flags(popup) and
        (WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL) == 0

    /** Cancels the topmost drop-down list or dialog, as Back does on a phone. False if there is none. */
    private fun closePopup(): Boolean {
        val popup = popups().firstOrNull { modal(it) } ?: return false
        popup.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK))
        popup.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK))
        return true
    }

    private fun listIn(view: View): AbsListView? = view as? AbsListView
        ?: (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { listIn(group.getChildAt(it)) } }

    fun showPointerOn(on: Boolean) { pointer.background = rounded(if (on) Color.rgb(70, 76, 92) else Color.TRANSPARENT, 20f) }

    fun scroll(screens: Float) {
        popups().firstOrNull { modal(it) }?.let { popup ->
            listIn(popup)?.let { it.smoothScrollBy((it.height * screens).toInt(), 200) }
            return
        }
        if (fullScreen) return
        if (fileOpen) return fileView.scroll(screens)
        val panel = if (downloadsOpen) downloadsPanel else if (startOpen) startPanel else null
        if (panel != null) return panel.smoothScrollBy(0, (panel.height * screens).toInt())
        web.evaluateJavascript("window.scrollBy({top: window.innerHeight * $screens, behavior: 'smooth'})", null)
    }

    /**
     * Goes back one step: cancels a drop-down list or text selection, leaves full-screen video, hides the keyboard,
     * the question, the opened file or the downloads list, then page history.
     * False when there is nothing left.
     */
    fun back(): Boolean {
        if (closePopup()) return true
        selection?.let { it.finish(); selection = null; return true }
        if (leaveFullScreen()) return true
        if (keyboard.visibility == View.VISIBLE) { showKeyboard(false); return true }
        if (offer.visibility == View.VISIBLE) { offer.visibility = View.GONE; return true }
        if (closeFile()) return true
        if (downloadsOpen) { openDownloads(false); return true }
        if (!web.canGoBack()) return false
        web.goBack()
        return true
    }

    fun pause() {
        leaveFullScreen()
        fileView.pause()
        if (unsaved) savePages()
        web.onPause()
        main.removeCallbacks(refreshList)
    }

    fun resume() {
        if (!presentation.isShowing) presentation.show()
        web.onResume()
        fileView.resume()
        openDownloads(downloadsOpen)
    }

    fun destroy() {
        closePopup() // a window left behind would leak
        selection?.finish()
        leaveFullScreen()
        closeFile()
        main.removeCallbacks(refreshList)
        downloads.close()
        web.stopLoading()
        (web.parent as? ViewGroup)?.removeView(web)
        if (Build.VERSION.SDK_INT >= 24) ServiceWorkerController.getInstance().setServiceWorkerClient(null)
        web.destroy()
        main.removeCallbacks(showCount)
        if (unsaved) savePages()
        saver.shutdown()
        saver.awaitTermination(1, TimeUnit.SECONDS) // so a browser opened next reads what was saved
        presentation.dismiss()
        display.release()
    }

    private fun startPage() {
        openDownloads(false)
        showPage(START)
        fillStart()
        web.loadDataWithBaseURL(START, START_PAGE, "text/html", "utf-8", START)
    }

    private fun isStart(url: String?) = url == null || url == START || url.startsWith("data:")

    private fun showAddress(url: String?) {
        if (editing == null) address.text = if (isStart(url)) "" else url
    }

    /** Shows the start page over the WebView or takes it away, and updates the toolbar. */
    private fun showPage(url: String?) {
        ads.showing(if (isStart(url)) "" else url!!)
        showAddress(url)
        val start = isStart(url)
        if (start != startOpen) {
            startPanel.visibility = if (start) View.VISIBLE else View.GONE
            if (start) { fillStart(); startPanel.scrollTo(0, 0) }
        }
        showStar(url)
        showShield(url)
    }

    private fun showShield(url: String?) {
        shield.setImageResource(if (ads.allowed) R.drawable.ic_shield_off else R.drawable.ic_shield)
        shield.contentDescription = if (ads.allowed) "Ads are allowed on this site" else "Ads are blocked"
        shield.imageAlpha = if (isStart(url)) 90 else 255
        val count = ads.blocked
        adCount.visibility = if (count > 0) View.VISIBLE else View.GONE
        adCount.text = if (count > 99) "99+" else count.toString()
    }

    private fun offerAds() {
        val url = web.url
        if (url == null || isStart(url)) return onMessage("Ads and trackers are blocked. Open a page to change that for its site")
        val allow = !ads.allowed
        val title = if (!allow) "Ads are allowed on this site" else when (ads.blocked) {
            0 -> "No ads or trackers blocked on this page"
            1 -> "1 ad or tracker blocked on this page"
            else -> "${ads.blocked} ads and trackers blocked on this page"
        }
        ask(title, webHost(url), if (allow) "Allow ads" else "Block ads") {
            if (pages.setAds(url, allow)) {
                ads.allow(pages.adSites)
                saveSoon()
                web.reload()
            } else onMessage(if (pages.adSites.size >= MAX_AD_SITES) "Block ads on another site first: $MAX_AD_SITES is the most"
                else "This site cannot be remembered")
        }
    }

    /** For everything a page loads, on a thread of the WebView. Null lets it load. */
    private fun intercept(request: WebResourceRequest): WebResourceResponse? {
        val url = request.url.toString()
        if (isHelperAddress(url)) return WebResourceResponse("text/plain", "utf-8", 403, "Forbidden", emptyMap(), ByteArrayInputStream(ByteArray(0)))
        if (request.isForMainFrame) { ads.open(url); return null } // never the page itself
        val headers = request.requestHeaders.orEmpty()
        if (!ads.isAd(url, headers["Referer"])) return null
        countBlocked()
        val type = blockedType(url, headers["Accept"])
        return WebResourceResponse(type, "utf-8", 200, "OK", mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "no-store"),
            ByteArrayInputStream(if (type == "image/gif") EMPTY_GIF else ByteArray(0)))
    }

    private fun countBlocked() {
        ads.countBlocked()
        if (!countWaiting.getAndSet(true)) main.postDelayed(showCount, COUNT_DELAY_MILLIS)
    }

    /**
     * Keeps a page from being replaced by an ad, which is also what its pop-ups would do here. The user may want to go
     * there, so this asks, unless the page did it by itself ([quiet]) or a video fills the browser. False if it is no ad.
     */
    private fun stopAd(url: String, quiet: Boolean): Boolean {
        if (!ads.isAdLink(url)) return false
        if (quiet || fullScreen) countBlocked()
        else ask("Open this ad or tracking link?", webHost(url), "Open") { web.loadUrl(url) }
        return true
    }

    private fun showStar(url: String?) {
        val marked = pages.isBookmarked(url)
        star.setImageResource(if (marked) R.drawable.ic_star else R.drawable.ic_star_off)
        star.contentDescription = if (marked) "Remove bookmark" else "Add bookmark"
        star.imageAlpha = if (isStart(url)) 90 else 255
    }

    private fun toggleBookmark() {
        val url = web.url
        if (url == null || isStart(url)) return onMessage("Open a page first, then bookmark it")
        if (pages.isBookmarked(url)) { pages.removeBookmark(url); onMessage("Bookmark removed") }
        else if (pages.addBookmark(url, web.title)) onMessage("Bookmark added")
        else return onMessage(if (pages.bookmarks.size >= MAX_BOOKMARKS) "Remove a bookmark first: $MAX_BOOKMARKS is the most"
            else "This page cannot be bookmarked")
        saveSoon()
        showStar(url)
    }

    private fun readPages(): Pages = try {
        if (pagesFile.length() in 1..MAX_PAGES_FILE) Pages.decode(pagesFile.readText()) else Pages()
    } catch (e: IOException) { onMessage("Cannot read bookmarks: ${e.message}"); Pages() }

    /** Pages can change their address and title many times a second, so changes are collected. */
    private fun saveSoon() {
        if (unsaved) return
        unsaved = true
        main.postDelayed(save, SAVE_DELAY_MILLIS)
    }

    private fun savePages() {
        main.removeCallbacks(save)
        unsaved = false
        val text = pages.encode()
        saver.execute {
            try { replaceFile(pagesFile) { it.writeText(text) } }
            catch (e: IOException) { main.post { onMessage("Cannot save bookmarks: ${e.message}") } }
        }
    }

    private fun showFullScreen(view: View, callback: WebChromeClient.CustomViewCallback) {
        if (fullScreen) return callback.onCustomViewHidden()
        showKeyboard(false)
        leaveStage = callback
        stage.addView(view, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        stage.visibility = View.VISIBLE
        onFullScreen(true)
        onMessage("Full screen: Back returns to the page") // so a page cannot pass itself off as something else
    }

    /** False when nothing was full screen. The WebView answers the callback with onHideCustomView, which ends up here again. */
    private fun leaveFullScreen(): Boolean {
        if (!fullScreen) return false
        stage.visibility = View.GONE
        onFullScreen(false)
        stage.removeAllViews()
        val callback = leaveStage
        leaveStage = null
        callback?.onCustomViewHidden()
        return true
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun build(context: Context): View {
        web = WebView(context)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        web.webViewClient = object : WebViewClient() {
            @Suppress("OVERRIDE_DEPRECATION") // Android 6 calls this one, later versions the other
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = offerViewer(url) || refused(url) || stopAd(url, false)
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url.toString()
                return request.isForMainFrame && offerViewer(url) || refused(url) ||
                    request.isForMainFrame && stopAd(url, !request.hasGesture() && !request.isRedirect)
            }
            private fun refused(url: String) =
                !(url.startsWith("http://") || url.startsWith("https://")) || // no intent: or other app links
                    url.startsWith(START) || // only we open the start page
                    isHelperAddress(url)
            /** Not called for where a request is redirected to. */
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest) = intercept(request)
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) { leaveFullScreen(); showPage(url) }
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
                if (url != null && !isStart(url) && !isReload && pages.visit(url)) saveSoon()
                showPage(url)
                changePage(view)
            }
            private fun changePage(view: WebView) {
                view.evaluateJavascript(TYPED_DATES, null)
                if (!ads.allowed) view.evaluateJavascript(HIDE_AD_BOXES, null)
            }
            override fun onPageFinished(view: WebView, url: String?) {
                showPage(view.url)
                changePage(view)
                if (measured) return
                measured = true // the first page is our start page, so its answer can be trusted
                view.evaluateJavascript("window.devicePixelRatio") { frame.zoom = pageZoom(it, DPI / 160f) }
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (Build.VERSION.SDK_INT >= 26) onClose() // the WebView is unusable now
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View, callback: CustomViewCallback) = showFullScreen(view, callback)
            override fun onHideCustomView() { leaveFullScreen() }
            override fun onReceivedTitle(view: WebView, title: String?) {
                val url = view.url
                if (url != null && !isStart(url) && pages.retitle(url, title)) saveSoon()
            }
            // Android's own dialogs for these would open outside VR. Questions are answered with Cancel, as they were
            // before this client existed, but a page may not keep the user from leaving it.
            override fun onJsAlert(view: WebView?, url: String?, message: String?, result: JsResult): Boolean {
                result.cancel(); return true
            }
            override fun onJsConfirm(view: WebView?, url: String?, message: String?, result: JsResult): Boolean {
                result.cancel(); return true
            }
            override fun onJsPrompt(view: WebView?, url: String?, message: String?, value: String?, result: JsPromptResult): Boolean {
                result.cancel(); return true
            }
            override fun onJsBeforeUnload(view: WebView?, url: String?, message: String?, result: JsResult): Boolean {
                result.confirm(); return true
            }
            override fun onGeolocationPermissionsShowPrompt(origin: String?, callback: GeolocationPermissions.Callback) =
                callback.invoke(origin, false, false)
        }

        web.setDownloadListener { url, userAgent, disposition, mimeType, length ->
            offerDownload(url, userAgent, disposition, mimeType, length)
        }

        address = TextView(context).apply {
            hint = "Search or enter address"
            setHintTextColor(Color.rgb(150, 154, 164))
            setTextColor(Color.WHITE)
            textSize = 14f
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.START
            gravity = Gravity.CENTER_VERTICAL
            setPadding(30, 0, 30, 0)
            background = rounded(Color.rgb(45, 48, 56), 45f)
            setOnClickListener { editing = StringBuilder(); text = ""; showKeyboard(true) }
        }
        val toolbar = LinearLayout(context).apply toolbar@{
            setPadding(12, 10, 12, 10)
            gravity = Gravity.CENTER_VERTICAL
            fun button(icon: Int, label: String, run: () -> Unit) = ImageButton(context).apply {
                setImageResource(icon)
                contentDescription = label
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(10, 18, 10, 18)
                background = rounded(Color.TRANSPARENT, 20f)
                setOnClickListener { run() }
                this@toolbar.addView(this, LinearLayout.LayoutParams(74, 90))
            }
            button(R.drawable.ic_back, "Back") { if (!closeFile()) { if (downloadsOpen) openDownloads(false) else if (web.canGoBack()) web.goBack() } }
            button(R.drawable.ic_forward, "Forward") { openDownloads(false); if (web.canGoForward()) web.goForward() }
            button(R.drawable.ic_reload, "Reload") { openDownloads(false); web.reload() }
            button(R.drawable.ic_home, "Start page") { startPage() }
            addView(address, LinearLayout.LayoutParams(0, 90, 1f))
            star = button(R.drawable.ic_star_off, "Add bookmark") { toggleBookmark() }
            shield = button(R.drawable.ic_shield, "Ads are blocked") { offerAds() }
            // The number sits on the shield's lower right corner.
            val place = indexOfChild(shield)
            removeView(shield)
            adCount = label(context, "", 9f).apply {
                setPadding(7, 0, 7, 0)
                background = rounded(Color.rgb(70, 76, 92), 12f)
                visibility = View.GONE
            }
            addView(FrameLayout(context).apply {
                addView(shield, FrameLayout.LayoutParams(74, 90))
                addView(adCount, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.BOTTOM or Gravity.END).apply { bottomMargin = 10 })
            }, place, LinearLayout.LayoutParams(74, 90))
            button(R.drawable.ic_up, "Scroll up") { scroll(-0.7f) }
            button(R.drawable.ic_down, "Scroll down") { scroll(0.7f) }
            pointer = button(R.drawable.ic_pointer, "Pointer") { onPointer() }
            button(R.drawable.ic_download, "Downloads") { if (!closeFile()) openDownloads(!downloadsOpen) }
            button(R.drawable.ic_keyboard, "Keyboard") { showKeyboard(keyboard.visibility != View.VISIBLE) }
            button(R.drawable.ic_close, "Close browser") { onClose() }
        }
        offer = LinearLayout(context).apply {
            setPadding(30, 10, 12, 10)
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(45, 48, 56))
            visibility = View.GONE
        }
        frame = PageFrame(context, web)
        fileView = DownloadView(context) { closeFile(); onMessage("This file cannot be played") }
        val content = FrameLayout(context).apply {
            addView(frame)
            addView(startPanel(context))
            addView(downloadsList(context))
            addView(fileView)
        }
        keyboard = keys(context).apply { visibility = View.GONE }
        stage = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            isClickable = true // keeps touches from reaching the toolbar underneath
            visibility = View.GONE
        }
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(28, 30, 35))
            addView(toolbar)
            addView(offer)
            addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(keyboard)
        }
        return FrameLayout(context).apply { addView(body); addView(stage) }
    }

    private val startOpen get() = startPanel.visibility == View.VISIBLE

    private fun startPanel(context: Context): View {
        startRows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(40, 20, 40, 20) }
        startPanel = ScrollView(context).apply {
            setBackgroundColor(Color.rgb(28, 30, 35))
            isFillViewport = true
            isClickable = true // keeps touches from reaching the page underneath
            visibility = View.GONE
            addView(startRows)
        }
        return startPanel
    }

    /** Lists the bookmarks and history. Forgets a first press on Remove or Clear history unless told to [keep] it. */
    private fun fillStart(keep: Boolean = false) {
        if (!keep) { removing = null; clearing = false }
        val context = startRows.context
        fun params(width: Int) = LinearLayout.LayoutParams(width, 76).apply { setMargins(16, 0, 0, 0) }
        fun heading(text: String) = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 30, 0, 10)
            addView(label(context, text, 18f), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            startRows.addView(this)
        }
        fun row(page: SavedPage) = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 6, 0, 6)
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(24, 12, 24, 12)
                background = rounded(Color.rgb(45, 48, 56), 14f)
                addView(label(context, page.title, 14f))
                addView(label(context, page.url, 11f, DIM))
                setOnClickListener { web.loadUrl(page.url) }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            startRows.addView(this)
        }
        startRows.removeAllViews()
        startRows.addView(LinearLayout(context).apply {
            setPadding(0, 10, 0, 0)
            SITES.forEachIndexed { i, (name, url) ->
                addView(textButton(context, name) { web.loadUrl(url) },
                    LinearLayout.LayoutParams(0, 100, 1f).apply { setMargins(if (i == 0) 0 else 16, 0, 0, 0) })
            }
        })
        heading("Bookmarks")
        if (pages.bookmarks.isEmpty()) startRows.addView(label(context, "The star in the toolbar adds the page you are on", 14f, DIM))
        for (page in pages.bookmarks) row(page).addView(textButton(context, if (removing == page.url) "Really remove?" else "Remove") {
            // Removing takes a second press, so a double press cannot remove the next one in the list too.
            if (removing != page.url) { removing = page.url; clearing = false; fillStart(true) }
            else { pages.removeBookmark(page.url); saveSoon(); fillStart() }
        }, params(220))
        if (pages.history.isEmpty()) return
        heading("History").addView(textButton(context, if (clearing) "Really clear?" else "Clear history") {
            if (!clearing) { clearing = true; removing = null; fillStart(true) }
            else { pages.clearHistory(); saveSoon(); fillStart() }
        }, params(220))
        pages.history.forEach { row(it) }
    }

    private fun keys(context: Context): View {
        val panel = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL; setPadding(8, 8, 8, 8) }
        fun row(add: (key: (String, Float, () -> Unit) -> Button) -> Unit) {
            val row = LinearLayout(context)
            add { label, weight, run ->
                Button(context).apply {
                    text = label
                    isAllCaps = false
                    textSize = 14f
                    setTextColor(Color.WHITE)
                    background = rounded(Color.rgb(55, 59, 69), 14f)
                    setPadding(0, 0, 0, 0)
                    setOnClickListener { run() }
                    row.addView(this, LinearLayout.LayoutParams(0, 70, weight).apply { setMargins(5, 5, 5, 5) })
                }
            }
            panel.addView(row)
        }
        for (line in LETTER_ROWS) row { key ->
            line.forEach { c ->
                lateinit var button: Button
                button = key(c.toString(), 1f) { type(button.text[0]) }
                if (c.isLetter()) letters.add(button)
            }
        }
        row { key ->
            key("Shift", 1.5f) {
                shift = !shift
                letters.forEach { it.text = if (shift) it.text.toString().uppercase() else it.text.toString().lowercase() }
            }
            key("?", 1f) { type('?') }
            key(":", 1f) { type(':') }
            key("Space", 4f) { type(' ') }
            key("Delete", 1.5f) { delete() }
            key("Go", 1.5f) { enter() }
        }
        return panel
    }

    private fun label(context: Context, value: String, size: Float, color: Int = Color.WHITE) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        isSingleLine = true
        ellipsize = TextUtils.TruncateAt.MIDDLE
    }

    private fun textButton(context: Context, value: String, run: () -> Unit) = Button(context).apply {
        text = value
        isAllCaps = false
        textSize = 14f
        setTextColor(Color.WHITE)
        background = rounded(Color.rgb(70, 75, 88), 14f)
        setPadding(0, 0, 0, 0)
        setOnClickListener { run() }
    }

    /** Pages can start downloads by themselves, so nothing is saved until the user agrees. */
    private fun offerDownload(url: String, userAgent: String?, disposition: String?, mimeType: String?, length: Long) {
        // Pages can also build files themselves (blob: and data:), which DownloadManager cannot fetch.
        if (!URLUtil.isHttpUrl(url) && !URLUtil.isHttpsUrl(url) || isHelperAddress(url))
            return onMessage("This kind of download is not supported")
        // These say nothing about the file, and would replace a good extension with .bin.
        val type = mimeType?.takeUnless { it.isBlank() || it in listOf("application/octet-stream", "binary/octet-stream",
            "application/force-download", "application/x-download") }
        val name = safeFileName(URLUtil.guessFileName(url, disposition, type))
        val size = if (length > 0) fileSize(length) + " from " else "From "
        ask("Download $name?", size + Uri.parse(url).host, "Download") { downloads.start(url, name, type, userAgent) }
    }

    /** Offers the viewer that a viewer's own link describes, instead of opening the link. False for any other link. */
    private fun offerViewer(url: String): Boolean {
        val viewer = Viewer.fromLink(url) ?: return false
        ask("Use the viewer \"${viewer.name}\"?", "This link describes a viewer. Settings > Viewer changes it back", "Use viewer") { onViewer(viewer) }
        return true
    }

    /** Asks above the page. A new question replaces the old one. */
    private fun ask(question: String, detail: String, accept: String, run: () -> Unit) {
        val context = offer.context
        offer.removeAllViews()
        offer.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(context, question, 14f))
            addView(label(context, detail, 11f, DIM))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fun button(text: String, run: () -> Unit) = offer.addView(textButton(context, text) {
            offer.visibility = View.GONE
            run()
        }, LinearLayout.LayoutParams(190, 76).apply { setMargins(12, 0, 0, 0) })
        button(accept, run)
        button("Cancel") {}
        showPage(web.url) // a link that was not opened leaves the old page showing
        leaveFullScreen()
        offer.visibility = View.VISIBLE
    }

    private val downloadsOpen get() = downloadsPanel.visibility == View.VISIBLE

    private fun downloadsList(context: Context): View {
        downloadsPlace = label(context, "", 11f, DIM)
        downloadRows = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        downloadsPanel = ScrollView(context).apply {
            setBackgroundColor(Color.rgb(28, 30, 35))
            isFillViewport = true
            isClickable = true // keeps touches from reaching the page underneath
            visibility = View.GONE
            addView(LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(40, 20, 40, 20)
                addView(label(context, "Downloads", 18f))
                addView(downloadsPlace)
                addView(downloadRows)
            })
        }
        return downloadsPanel
    }

    private val fileOpen get() = fileView.visibility == View.VISIBLE

    private fun openFile(item: DownloadInfo) {
        opening = item.id
        downloads.open(item) { file ->
            if (opening == item.id) {
                opening = -1
                if (file != null) fileView.show(item.name, file)
            } else file?.discard() // the user went elsewhere meanwhile
        }
    }

    /** Also forgets a file that is still being read. False when no file was showing. */
    private fun closeFile(): Boolean {
        opening = -1
        val open = fileOpen
        fileView.close()
        return open
    }

    private fun openDownloads(open: Boolean) {
        if (!open) closeFile()
        main.removeCallbacks(refreshList)
        deleting = -1
        downloadsPanel.visibility = if (open) View.VISIBLE else View.GONE
        if (open) { downloadsPlace.text = downloads.place; refreshList.run() }
    }

    /** Updates the rows in place when it can, so a refresh does not interrupt a press on a button. */
    private fun showDownloads(list: List<DownloadInfo>) {
        val context = downloadRows.context
        if (list.isEmpty() || rows.keys.toList() != list.map { it.id }) {
            downloadRows.removeAllViews()
            rows.clear()
            if (list.isEmpty()) downloadRows.addView(label(context, "Nothing downloaded yet", 14f).apply { setPadding(0, 40, 0, 0) })
            for (item in list) {
                val status = label(context, "", 11f, DIM)
                val open = textButton(context, "Open") {}
                val button = textButton(context, "") {}
                rows[item.id] = Row(status, open, button)
                downloadRows.addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 16, 0, 16)
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(label(context, item.name, 14f))
                        addView(status)
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    for (each in listOf(open, button))
                        addView(each, LinearLayout.LayoutParams(220, 76).apply { setMargins(20, 0, 0, 0) })
                })
            }
        }
        for (item in list) {
            val row = rows.getValue(item.id)
            row.status.text = item.describe()
            row.open.visibility = if (item.kind != null) View.VISIBLE else View.GONE
            row.open.setOnClickListener { openFile(item) }
            row.button.text = when {
                item.failed -> "Remove"
                !item.finished -> "Cancel"
                deleting == item.id -> "Really delete?"
                else -> "Delete"
            }
            row.button.setOnClickListener {
                // Deleting a finished file takes a second press.
                if (item.finished && deleting != item.id) { deleting = item.id; showDownloads(list) }
                else { deleting = -1; downloads.remove(item.id) }
            }
        }
    }

    private fun rounded(color: Int, radius: Float) = GradientDrawable().apply { setColor(color); cornerRadius = radius }

    private fun showKeyboard(show: Boolean) {
        keyboard.visibility = if (show) View.VISIBLE else View.GONE
        if (!show && editing != null) { editing = null; showAddress(web.url) }
    }

    private fun type(c: Char) {
        val typed = editing
        if (typed != null) { typed.append(c); address.text = typed.toString(); return }
        val events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(charArrayOf(c)) ?: return
        events.forEach { web.dispatchKeyEvent(it) }
    }

    private fun delete() {
        val typed = editing ?: return press(KeyEvent.KEYCODE_DEL)
        if (typed.isNotEmpty()) typed.setLength(typed.length - 1)
        address.text = typed.toString()
    }

    private fun enter() {
        val typed = editing?.toString() ?: return press(KeyEvent.KEYCODE_ENTER)
        showKeyboard(false)
        if (typed.isBlank()) return
        openDownloads(false)
        val url = toUrl(typed)
        if (!offerViewer(url)) web.loadUrl(url) // the WebView does not ask about addresses it is given
    }

    private fun press(code: Int) {
        web.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        web.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }
}

/**
 * Holds the page at a chosen size whatever density the WebView uses: the page is laid out in a larger or smaller
 * area, then drawn scaled by [zoom] to fill this view. Touches are converted by Android.
 */
@SuppressLint("ViewConstructor")
private class PageFrame(context: Context, private val web: WebView) : FrameLayout(context) {
    var zoom = 1f
        set(value) {
            field = value
            web.scaleX = value
            web.scaleY = value
            requestLayout()
        }

    init {
        web.pivotX = 0f
        web.pivotY = 0f
        addView(web)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        fun size(pixels: Int) = MeasureSpec.makeMeasureSpec(Math.round(pixels / zoom), MeasureSpec.EXACTLY)
        web.measure(size(measuredWidth), size(measuredHeight))
    }
}
