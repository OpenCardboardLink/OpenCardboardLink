package org.opencardboardlink

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.util.Log

/** An Android notification. */
class Notice(
    val key: String, val pkg: String, val title: String, val text: String, val time: Long,
    /** Stays up until it is answered or gone: a call or an alarm. */
    val urgent: Boolean,
    val clearable: Boolean, val closesWhenOpened: Boolean,
    val open: PendingIntent?, val actions: List<Pair<String, PendingIntent>>,
)

/** Passes Android's notifications to an open VR session. It keeps none itself. */
class NoticeService : NotificationListenerService() {
    private val texts = HashMap<String, String>() // what came up before, by key; guarded by itself

    override fun onListenerConnected() {
        // Those from before VR was opened are not new.
        synchronized(texts) { active().forEach { texts[it.key] = words(it) } }
        current = this
        PopupService.client?.servicesChanged()
    }

    override fun onUnbind(intent: Intent?): Boolean { stop(); return super.onUnbind(intent) }
    override fun onDestroy() { stop(); super.onDestroy() }
    private fun stop() {
        if (current !== this) return
        current = null
        PopupService.client?.servicesChanged()
    }

    override fun onNotificationPosted(posted: StatusBarNotification, ranking: RankingMap) {
        val notice = read(posted, listed()) ?: return
        val before = synchronized(texts) { texts.put(notice.key, words(notice)) }
        val rank = Ranking()
        val known = ranking.getRanking(notice.key, rank)
        @Suppress("DEPRECATION") // still set by apps for Android 7 and older
        val important = if (Build.VERSION.SDK_INT >= 24 && known) rank.importance >= NotificationManager.IMPORTANCE_DEFAULT
            else posted.notification.priority >= Notification.PRIORITY_DEFAULT
        PopupService.client?.notice(notice, Alerts.comesUp(notice.urgent, known && !rank.matchesInterruptionFilter(), important,
            posted.isOngoing, before != null, before != words(notice),
            posted.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE != 0))
    }

    override fun onNotificationRemoved(removed: StatusBarNotification) {
        synchronized(texts) { texts.remove(removed.key) }
        PopupService.client?.noticeGone(removed.key)
    }

    private fun words(notice: Notice) = notice.title + "\n" + notice.text

    /** All that Android lists now, the newest first. */
    fun active(): List<Notice> =
        listed().let { all -> all.mapNotNull { read(it, all) } }.sortedByDescending { it.time }

    private fun listed(): List<StatusBarNotification> =
        try { activeNotifications.orEmpty().filterNotNull() }
        catch (e: RuntimeException) { Log.w("Notices", "No notifications", e); emptyList() } // not allowed any more

    private fun read(posted: StatusBarNotification, all: List<StatusBarNotification>): Notice? {
        val notification = posted.notification
        if (posted.packageName == packageName) return null
        // The heading of a group repeats what its members say.
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0 &&
            all.any { it.key != posted.key && it.groupKey == posted.groupKey }) return null
        val extras = notification.extras
        fun extra(name: String) = extras.getCharSequence(name)?.toString()?.trim().orEmpty()
        val title = extra(Notification.EXTRA_TITLE)
        val text = extra(Notification.EXTRA_BIG_TEXT).ifEmpty { extra(Notification.EXTRA_TEXT) }.ifEmpty {
            extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES).orEmpty().filterNotNull().joinToString("\n")
        }
        if (title.isEmpty() && text.isEmpty()) return null
        // Actions that need typed text cannot be used from here.
        val actions = notification.actions.orEmpty().filter { it.remoteInputs.isNullOrEmpty() && !it.title.isNullOrBlank() }
            .mapNotNull { action -> action.actionIntent?.let { action.title.toString() to it } }
        return Notice(posted.key, posted.packageName, title, text, posted.postTime,
            notification.fullScreenIntent != null || notification.category in setOf(Notification.CATEGORY_CALL, Notification.CATEGORY_ALARM),
            posted.isClearable, notification.flags and Notification.FLAG_AUTO_CANCEL != 0, notification.contentIntent, actions)
    }

    companion object {
        /** The running service, which Android starts by itself in this process. */
        @Volatile var current: NoticeService? = null
            private set
    }
}
