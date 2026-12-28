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
import android.os.Build
import android.os.SystemClock
import android.text.TextUtils
import android.view.*
import android.webkit.*
import android.widget.*

private const val DPI = 200
private const val START = "https://start.opencardboardlink.invalid/"
private val START_PAGE = """
<!DOCTYPE html><html><head><meta name="viewport" content="width=device-width"><title>Start</title><style>
body{margin:0;background:#1c1e23;color:#fff;font-family:sans-serif;text-align:center}
h1{font-weight:500;margin:48px 0 32px}a{display:inline-block;width:180px;margin:12px;padding:40px 0;
border-radius:20px;background:#2d3038;color:#fff;text-decoration:none;font-size:22px}
</style></head><body><h1>Where to?</h1>
<a href="https://duckduckgo.com/">DuckDuckGo</a><a href="https://en.wikipedia.org/">Wikipedia</a>
<a href="https://m.youtube.com/">YouTube</a><a href="https://github.com/">GitHub</a></body></html>
"""

/**
 * A web browser drawn on a private virtual display that the VR scene shows as a panel. It is our own window,
 * so it takes touches directly: no helper, root or screen capture permission. Main thread only.
 */
class Browser(private val activity: Activity, surface: Surface, private val onClose: () -> Unit) {
    private val display: VirtualDisplay
    private val presentation: Presentation
    private lateinit var web: WebView
    private lateinit var address: TextView
    private lateinit var keyboard: View
    private val letters = ArrayList<Button>()
    private var editing: StringBuilder? = null // the address being typed, or null
    private var shift = false
    private var downAt = 0L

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
        web.evaluateJavascript("window.scrollBy({top: window.innerHeight * $screens, behavior: 'smooth'})", null)
    }

    /** Goes back one step: hides the keyboard, then page history. False when there is nothing left. */
    fun back(): Boolean {
        if (keyboard.visibility == View.VISIBLE) { showKeyboard(false); return true }
        if (!web.canGoBack()) return false
        web.goBack()
        return true
    }

    fun pause() { web.onPause() }

    fun resume() {
        if (!presentation.isShowing) presentation.show()
        web.onResume()
    }

    fun destroy() {
        web.stopLoading()
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        presentation.dismiss()
        display.release()
    }

    private fun startPage() {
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
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (Build.VERSION.SDK_INT >= 26) onClose() // the WebView is unusable now
                return true
            }
        }

        address = TextView(context).apply {
            hint = "Search or enter address"
            setHintTextColor(Color.rgb(150, 154, 164))
            setTextColor(Color.WHITE)
            textSize = 18f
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
            button(R.drawable.ic_back, "Back") { if (web.canGoBack()) web.goBack() }
            button(R.drawable.ic_forward, "Forward") { if (web.canGoForward()) web.goForward() }
            button(R.drawable.ic_reload, "Reload") { web.reload() }
            button(R.drawable.ic_home, "Start page") { startPage() }
            addView(address, LinearLayout.LayoutParams(0, 90, 1f))
            button(R.drawable.ic_up, "Scroll up") { scroll(-0.7f) }
            button(R.drawable.ic_down, "Scroll down") { scroll(0.7f) }
            button(R.drawable.ic_keyboard, "Keyboard") { showKeyboard(keyboard.visibility != View.VISIBLE) }
            button(R.drawable.ic_close, "Close browser") { onClose() }
        }
        keyboard = keys(context).apply { visibility = View.GONE }
        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(28, 30, 35))
            addView(toolbar)
            addView(web, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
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
                    textSize = 18f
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
        if (typed.isNotBlank()) web.loadUrl(toUrl(typed))
    }

    private fun press(code: Int) {
        web.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        web.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }
}
