package org.opencardboardlink

import android.content.ComponentName
import android.content.Context
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.ToneGenerator
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Sees and controls what other apps play. Android allows that to apps with a notification listener that is turned on,
 * so it needs [NoticeService]. Main thread only.
 *
 * @param changed called when [now] or [allowed] is different
 */
class MusicControl(private val context: Context, private val changed: () -> Unit) {
    private val manager = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
    private val listener = ComponentName(context, NoticeService::class.java)
    private val handler = Handler(Looper.getMainLooper())
    private var players = emptyList<MediaController>()
    private var player: MediaController? = null
    var now: Music? = null
        private set
    var allowed = false
        private set

    private val sessions = MediaSessionManager.OnActiveSessionsChangedListener { watch(it.orEmpty()) }
    private val callback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) = read()
        override fun onMetadataChanged(metadata: MediaMetadata?) = read()
        override fun onSessionDestroyed() = read() // the list without it follows
    }

    /** Begins to follow the players. Call again when the notification listener has started or stopped. */
    fun start() {
        end()
        val found = try {
            manager.addOnActiveSessionsChangedListener(sessions, listener, handler)
            allowed = true
            manager.getActiveSessions(listener)
        } catch (e: SecurityException) { // the notification listener is off
            Log.i("Music", "Players cannot be seen: ${e.message}")
            end()
            emptyList()
        }
        watch(found)
    }

    fun stop() {
        end()
        now = null
    }

    private fun end() {
        manager.removeOnActiveSessionsChangedListener(sessions)
        players.forEach { it.unregisterCallback(callback) }
        players = emptyList()
        player = null
        allowed = false
    }

    private fun watch(found: List<MediaController>) {
        if (!allowed && found.isNotEmpty()) return // was on its way when this stopped
        players.forEach { it.unregisterCallback(callback) }
        players = found
        players.forEach { it.registerCallback(callback, handler) }
        update(true)
    }

    private fun read() { if (allowed) update(false) }

    private fun update(always: Boolean) {
        player = players.getOrNull(Music.choose(players.map { isPlaying(it.playbackState) }))
        val next = player?.let { from ->
            val metadata = from.metadata
            fun text(vararg keys: String) = keys.firstNotNullOfOrNull { key -> metadata?.getText(key)?.takeIf { it.isNotBlank() } }
            val state = from.playbackState
            Music.of(from.packageName, text(MediaMetadata.METADATA_KEY_TITLE, MediaMetadata.METADATA_KEY_DISPLAY_TITLE),
                text(MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_ALBUM_ARTIST, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE),
                isPlaying(state), (state?.actions ?: 0L) and PlaybackState.ACTION_SKIP_TO_NEXT != 0L)
        }
        // Some players report their position all the time.
        if (next == now && !always) return
        now = next
        changed()
    }

    private fun isPlaying(state: PlaybackState?) =
        state?.state == PlaybackState.STATE_PLAYING || state?.state == PlaybackState.STATE_BUFFERING

    /** The player answers through [changed]. */
    fun toggle() {
        val controls = player?.transportControls ?: return
        if (now?.playing == true) controls.pause() else controls.play()
    }

    fun next() { player?.transportControls?.skipToNext() }
}

/** The sound of the timer, at the volume of music. */
class TimerSound {
    private var tone: ToneGenerator? = null

    /** Rings for as long as [QuickTimer] does. */
    fun start() {
        stop()
        tone = try { ToneGenerator(AudioManager.STREAM_MUSIC, ToneGenerator.MAX_VOLUME) }
            catch (e: RuntimeException) { Log.w("Music", "No sound for the timer", e); null } // the message is still shown
        tone?.startTone(ToneGenerator.TONE_SUP_RINGTONE, QuickTimer.RING_MILLIS.toInt())
    }

    fun stop() {
        tone?.release()
        tone = null
    }
}
