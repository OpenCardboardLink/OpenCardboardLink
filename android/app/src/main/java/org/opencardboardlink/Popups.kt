package org.opencardboardlink

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo

private const val MAX_DEPTH = 40
private const val MAX_PARTS = 400

/** A window on the phone's screen that VR shows instead: a dialog, a system prompt or another app's screen. */
class Popup(val id: Int, val pkg: String, val focused: Boolean, val card: Card)

/** What the two services tell VR. Called on their threads. */
interface AlertClient {
    /** A service came or went. */
    fun servicesChanged()
    /** The popup to show, or null. Called again when its contents may have changed. */
    fun popup(popup: Popup?)
    /** A launcher is in front on the phone's screen. */
    fun launcherShown()
    /** A short message that Android shows over apps. */
    fun message(text: String)
    /** [comesUp] is whether to put it in front of the user. */
    fun notice(notice: Notice, comesUp: Boolean)
    fun noticeGone(key: String)
}

/**
 * Lets VR lie above everything that Android draws on the phone's screen, and reads what is hidden by that so that it
 * can be shown in VR. Only an accessibility service gets a window that high, and it works the same from Android 6 on.
 *
 * It does nothing unless [watch] was called by an open VR session.
 */
class PopupService : AccessibilityService() {
    private val thread = HandlerThread("popups")
    private lateinit var handler: Handler // reading another app's window waits for that app, so not on the main thread
    private val scan = Runnable { scan() }

    /** What to look for. Replaced, never mutated. */
    class Watch(
        /** The launchers, which are not popups. */
        val homes: Set<String>,
        /** Apps with a VR window, or getting one. */
        val managed: Set<String>,
        /** How long another app's screen must stay: the helper moves most of them into a window. */
        val patience: Long,
    )
    @Volatile private var watch: Watch? = null

    // Used on the handler's thread only.
    private val seen = HashMap<Int, Long>() // windows of apps and when they appeared
    private val hidden = HashSet<Int>() // closed by the user, but still there
    private var closing = -1

    override fun onServiceConnected() {
        if (!thread.isAlive) { thread.start(); handler = Handler(thread.looper) }
        current = this
        client?.servicesChanged()
    }

    override fun onUnbind(intent: Intent?): Boolean { stop(); return super.onUnbind(intent) }
    override fun onDestroy() { stop(); super.onDestroy() }
    private fun stop() {
        if (current !== this) return
        current = null
        watch = null
        thread.quit()
        client?.servicesChanged()
    }

    /** Starts or updates looking for popups, or stops it with null. */
    fun watch(next: Watch?) { watch = next; look(0) }

    private fun look(delay: Long) { handler.removeCallbacks(scan); handler.postDelayed(scan, delay) }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (watch == null) return
        if (event.eventType != AccessibilityEvent.TYPE_NOTIFICATION_STATE_CHANGED) return look(150)
        // Notifications send this too, but those come through NoticeService.
        if (event.packageName == packageName || event.className?.startsWith("android.widget.Toast") != true) return
        val text = event.text.filterNotNull().joinToString(" ").trim()
        if (text.isNotEmpty()) client?.message(text)
    }

    override fun onInterrupt() {}

    private fun scan() {
        val looking = watch ?: return
        val now = SystemClock.uptimeMillis()
        val all = try { windows } catch (e: RuntimeException) { Log.w("Popups", "No windows", e); emptyList() }
        val ids = all.map { it.id }.toSet()
        seen.keys.retainAll(ids)
        hidden.retainAll(ids)
        var waiting = false
        val found = ArrayList<Popup>()
        for (window in all) { // the topmost first
            val app = window.type == AccessibilityWindowInfo.TYPE_APPLICATION
            if (!app && window.type != AccessibilityWindowInfo.TYPE_SYSTEM || window.id in hidden) continue
            val root = window.root ?: continue
            val pkg = root.packageName?.toString() ?: continue
            if (window.isFocused && pkg in looking.homes) client?.launcherShown()
            if (!Alerts.wanted(pkg, app, window.isFocused, packageName, looking.homes, looking.managed)) continue
            if (app && now - seen.getOrPut(window.id) { now } < looking.patience) { waiting = true; continue }
            val card = Alerts.read(element(root, 0, intArrayOf(MAX_PARTS)))
            if (!card.empty) found.add(Popup(window.id, pkg, window.isFocused, card))
        }
        val shown = found.firstOrNull { it.focused } ?: found.firstOrNull()
        if (watch != null) client?.popup(shown)
        if (shown != null || waiting) look(700) // Android does not report every change inside a window
    }

    private fun element(node: AccessibilityNodeInfo, depth: Int, left: IntArray): Element {
        left[0]--
        val children = if (depth >= MAX_DEPTH) emptyList() else (0 until node.childCount).mapNotNull { i ->
            if (left[0] <= 0) null else node.getChild(i)?.takeIf { it.isVisibleToUser }?.let { element(it, depth + 1, left) }
        }
        val text = if (node.isPassword) null else node.text ?: node.contentDescription
        return Element(text?.toString().orEmpty(), node.isClickable && node.isEnabled && !node.isEditable, node.isChecked, children) {
            handler.post { node.performAction(AccessibilityNodeInfo.ACTION_CLICK); look(150) }
        }
    }

    /** Goes back in a popup. One that takes no keys, or did not close the last time, is only hidden. */
    fun close(popup: Popup) = handler.post {
        if (popup.focused && closing != popup.id) { closing = popup.id; performGlobalAction(GLOBAL_ACTION_BACK) }
        else hidden.add(popup.id)
        look(150)
    }

    companion object {
        /** The running service, which Android starts by itself in this process. */
        @Volatile var current: PopupService? = null
            private set
        /** The open VR session, for both services. */
        @Volatile var client: AlertClient? = null
    }
}
