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

// Higher makes pages larger, with less on screen: 280 lays them out about 730 CSS pixels wide.
// Older WebViews ignore it and use the phone screen's density, which PageFrame corrects.
private const val DPI = 280
private const val LIST_REFRESH_MILLIS = 1000L
private const val START = "https://start.opencardboardlink.invalid/"
private val START_PAGE = """
<!DOCTYPE html><html><head><meta name="viewport" content="width=device-width"><title>Start</title><style>
body{margin:0;background:#1c1e23;color:#fff;font-family:sans-serif;text-align:center}
h1{font-weight:500;margin:34px 0 22px}a{display:inline-block;width:130px;margin:8px;padding:28px 0;
border-radius:14px;background:#2d3038;color:#fff;text-decoration:none;font-size:16px}
</style></head><body><h1>Where to?</h1>
<a href="https://duckduckgo.com/">DuckDuckGo</a><a href="https://en.wikipedia.org/">Wikipedia</a>
<a href="https://m.youtube.com/">YouTube</a><a href="https://github.com/">GitHub</a></body></html>
"""

/**
 * A web browser drawn on a private virtual display that the VR scene shows as a panel. It is our own window,
 * so it takes touches directly: no helper, root or screen capture permission. Main thread only.
 */
class Browser(
    private val activity: Activity,
    surface: Surface,
    private val onMessage: (String) -> Unit,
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

    private val downloads: Downloads
    private lateinit var offer: LinearLayout // asks before a file is downloaded
    private lateinit var downloadsPanel: ScrollView
    private lateinit var downloadsPlace: TextView
    private lateinit var downloadRows: LinearLayout
    private val rows = LinkedHashMap<Long, Row>()
    private var deleting = -1L // the finished download whose Delete button was pressed once
    private val main = Handler(Looper.getMainLooper())
    private val refreshList: Runnable = object : Runnable {
        override fun run() { downloads.refresh(); main.postDelayed(this, LIST_REFRESH_MILLIS) }
    }

    private class Row(val status: TextView, val button: Button)

    init {
        val manager = activity.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        display = manager.createVirtualDisplay("vr-browser", BROWSER_WIDTH, BROWSER_HEIGHT, DPI, surface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)!!
        try {
            presentation = Presentation(activity, display.display, android.R.style.Theme_Material_NoActionBar)
            // Taking focus would steal the controller's key events from the VR activity.
            presentation.window!!.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
            presentation.setContentView(build(presentation.context))
            presentation.show()
        } catch (e: RuntimeException) { // no WebView on this device, or the window was refused
            display.release()
            throw e
        }
        downloads = Downloads(activity, { showDownloads(it) }, onMessage)
        startPage()
    }

    fun setSurface(surface: Surface) { display.surface = surface }

    /** A touch in display pixels. [action] is a MotionEvent action. */
    fun touch(action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        if (action == MotionEvent.ACTION_DOWN) downAt = now
        val event = MotionEvent.obtain(downAt, now, action, x, y, 0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        presentation.window?.decorView?.dispatchTouchEvent(event)
        event.recycle()
    }

    fun scroll(screens: Float) {
        if (downloadsOpen) return downloadsPanel.smoothScrollBy(0, (downloadsPanel.height * screens).toInt())
        web.evaluateJavascript("window.scrollBy({top: window.innerHeight * $screens, behavior: 'smooth'})", null)
    }

    /**
     * Goes back one step: hides the keyboard, the download question or the downloads list, then page history.
     * False when there is nothing left.
     */
    fun back(): Boolean {
        if (keyboard.visibility == View.VISIBLE) { showKeyboard(false); return true }
        if (offer.visibility == View.VISIBLE) { offer.visibility = View.GONE; return true }
        if (downloadsOpen) { openDownloads(false); return true }
        if (!web.canGoBack()) return false
        web.goBack()
        return true
    }

    fun pause() {
        web.onPause()
        main.removeCallbacks(refreshList)
    }

    fun resume() {
        if (!presentation.isShowing) presentation.show()
        web.onResume()
        openDownloads(downloadsOpen)
    }

    fun destroy() {
        main.removeCallbacks(refreshList)
        downloads.close()
        web.stopLoading()
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        presentation.dismiss()
        display.release()
    }

    private fun startPage() {
        openDownloads(false)
        web.loadDataWithBaseURL(START, START_PAGE, "text/html", "utf-8", START)
    }

    private fun showAddress(url: String?) {
        if (editing == null) address.text = if (url == null || url == START || url.startsWith("data:")) "" else url
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun build(context: Context): View {
        web = WebView(context)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.settings.allowFileAccess = false
        web.settings.allowContentAccess = false
        web.webViewClient = object : WebViewClient() {
            @Suppress("OVERRIDE_DEPRECATION") // the newer overload is API 24 and calls this one
            override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean =
                !(url.startsWith("http://") || url.startsWith("https://")) // no intent: or other app links
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) = showAddress(url)
            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) = showAddress(url)
            override fun onPageFinished(view: WebView, url: String?) {
                if (measured) return
                measured = true // the first page is our start page, so its answer can be trusted
                view.evaluateJavascript("window.devicePixelRatio") { frame.zoom = pageZoom(it, DPI / 160f) }
            }
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (Build.VERSION.SDK_INT >= 26) onClose() // the WebView is unusable now
                return true
            }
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
        val toolbar = LinearLayout(context).apply {
            setPadding(12, 10, 12, 10)
            gravity = Gravity.CENTER_VERTICAL
            fun button(icon: Int, label: String, run: () -> Unit) = addView(ImageButton(context).apply {
                setImageResource(icon)
                contentDescription = label
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(18, 18, 18, 18)
                background = rounded(Color.TRANSPARENT, 20f)
                setOnClickListener { run() }
            }, LinearLayout.LayoutParams(90, 90))
            button(R.drawable.ic_back, "Back") { if (downloadsOpen) openDownloads(false) else if (web.canGoBack()) web.goBack() }
            button(R.drawable.ic_forward, "Forward") { openDownloads(false); if (web.canGoForward()) web.goForward() }
            button(R.drawable.ic_reload, "Reload") { openDownloads(false); web.reload() }
            button(R.drawable.ic_home, "Start page") { startPage() }
            addView(address, LinearLayout.LayoutParams(0, 90, 1f))
            button(R.drawable.ic_up, "Scroll up") { scroll(-0.7f) }
            button(R.drawable.ic_down, "Scroll down") { scroll(0.7f) }
            button(R.drawable.ic_download, "Downloads") { openDownloads(!downloadsOpen) }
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
        val content = FrameLayout(context).apply { addView(frame); addView(downloadsList(context)) }
        keyboard = keys(context).apply { visibility = View.GONE }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(28, 30, 35))
            addView(toolbar)
            addView(offer)
            addView(content, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(keyboard)
        }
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
        for (line in listOf("1234567890", "qwertyuiop", "asdfghjkl@", "zxcvbnm.-/")) row { key ->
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
        if (!URLUtil.isHttpUrl(url) && !URLUtil.isHttpsUrl(url)) return onMessage("This kind of download is not supported")
        // These say nothing about the file, and would replace a good extension with .bin.
        val type = mimeType?.takeUnless { it.isBlank() || it in listOf("application/octet-stream", "binary/octet-stream",
            "application/force-download", "application/x-download") }
        val name = safeFileName(URLUtil.guessFileName(url, disposition, type))
        val context = offer.context
        val size = if (length > 0) fileSize(length) + " from " else "From "
        offer.removeAllViews()
        offer.addView(LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(context, "Download $name?", 14f))
            addView(label(context, size + Uri.parse(url).host, 11f, Color.rgb(170, 174, 184)))
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        fun button(text: String, run: () -> Unit) = offer.addView(textButton(context, text) {
            offer.visibility = View.GONE
            run()
        }, LinearLayout.LayoutParams(190, 76).apply { setMargins(12, 0, 0, 0) })
        button("Download") { downloads.start(url, name, type, userAgent) }
        button("Cancel") {}
        offer.visibility = View.VISIBLE
    }

    private val downloadsOpen get() = downloadsPanel.visibility == View.VISIBLE

    private fun downloadsList(context: Context): View {
        downloadsPlace = label(context, "", 11f, Color.rgb(170, 174, 184))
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

    private fun openDownloads(open: Boolean) {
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
                val status = label(context, "", 11f, Color.rgb(170, 174, 184))
                val button = textButton(context, "") {}
                rows[item.id] = Row(status, button)
                downloadRows.addView(LinearLayout(context).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, 16, 0, 16)
                    addView(LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(label(context, item.name, 14f))
                        addView(status)
                    }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                    addView(button, LinearLayout.LayoutParams(220, 76).apply { setMargins(20, 0, 0, 0) })
                })
            }
        }
        for (item in list) {
            val row = rows.getValue(item.id)
            row.status.text = item.describe()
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
        if (typed.isNotBlank()) { openDownloads(false); web.loadUrl(toUrl(typed)) }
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
