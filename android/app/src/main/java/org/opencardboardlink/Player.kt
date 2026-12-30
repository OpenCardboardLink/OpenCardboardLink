package org.opencardboardlink

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.MediaPlayer
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface

enum class PlayState { CLOSED, OPENING, PAUSED, PLAYING, ENDED, FAILED }

/**
 * Plays one video of the phone at a time into the surface of [MediaScene]. Main thread only.
 *
 * @param changed the state or the size of the picture is different now
 * @param message something to tell the user
 */
class VideoPlayer(private val context: Context, private val changed: () -> Unit, private val message: (String) -> Unit) {
    var state = PlayState.CLOSED
        private set
    var item: MediaItem? = null
        private set
    /** The size of the picture after turning, or 0 until it is known. */
    var width = 0
        private set
    var height = 0
        private set
    var duration = 0L
        private set
    val playing get() = state == PlayState.PLAYING
    /** It plays, or will once it has opened or another app's sound is over. */
    val willPlay get() = playing || state == PlayState.OPENING && startPlaying || interrupted

    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var player: MediaPlayer? = null
    private var surface: Surface? = null
    private val aim = SeekAim()
    private var startAt = 0L // once it has opened
    private var startPlaying = false
    private var suspended = false
    private var focused = false
    private var interrupted = false // paused by another app's sound, to go on after it
    private var listening = false
    private var slowTold = false

    /** Where it is, in milliseconds. Asks Android's player, so not for every frame. */
    val position: Long get() = when (state) {
        PlayState.PLAYING, PlayState.PAUSED -> player?.let { aim.shown(it.currentPosition.toLong(), SystemClock.uptimeMillis()) } ?: startAt
        PlayState.ENDED -> duration
        PlayState.OPENING -> startAt
        else -> 0
    }

    /** The scene's surface, or null when it is gone. The one before is released. */
    fun setSurface(next: Surface?) {
        val old = surface
        surface = next
        try {
            player?.setSurface(next)
            // Draws the picture again if nothing moves.
            if (next != null && (state == PlayState.PAUSED || state == PlayState.ENDED)) seek(position)
        } catch (e: IllegalStateException) { fail("the phone's player stopped") }
        old?.release()
    }

    /** Opens a video at a place in it, and starts it if [play] is on. */
    fun open(next: MediaItem, at: Long = 0, play: Boolean = true) {
        close()
        item = next
        startAt = at
        startPlaying = play
        duration = next.millis
        state = PlayState.OPENING
        val opened = MediaPlayer()
        player = opened
        // What an earlier player still had to say is left out.
        fun mine(run: () -> Unit) { if (player === opened) run() }
        opened.setOnPreparedListener { mine { prepared(it) } }
        opened.setOnVideoSizeChangedListener { _, w, h -> mine { if (w > 0 && h > 0) { width = w; height = h; changed() } } }
        opened.setOnSeekCompleteListener { mine { if (aim.arrived()) seekNow() } }
        opened.setOnCompletionListener { mine { ended() } }
        opened.setOnErrorListener { _, what, extra -> mine { fail(playError(what, extra)) }; true }
        opened.setOnInfoListener { _, what, _ -> mine { info(what) }; true }
        try {
            @Suppress("DEPRECATION") opened.setAudioStreamType(AudioManager.STREAM_MUSIC)
            opened.setDataSource(context, next.uri)
            opened.setSurface(surface)
            opened.prepareAsync()
        } catch (e: Exception) { // the file is gone, storage is not allowed, or the player is broken
            Log.w("VideoPlayer", "Cannot open", e)
            return fail("the file cannot be read")
        }
        changed()
    }

    private fun prepared(opened: MediaPlayer) {
        if (opened.duration > 0) duration = opened.duration.toLong()
        state = PlayState.PAUSED
        // Without this a paused video would stay black.
        if (startAt > 0 || !startPlaying) seek(startAt)
        if (startPlaying) play() else changed()
    }

    private fun ended() {
        state = PlayState.ENDED
        aim.reset()
        leaveSound()
        changed()
    }

    private fun info(what: Int) {
        val slow = what == MediaPlayer.MEDIA_INFO_VIDEO_TRACK_LAGGING || what == 805 // MEDIA_INFO_VIDEO_NOT_PLAYING
        if (!slow || slowTold) return
        slowTold = true
        message("This video is too much for the phone to play smoothly")
    }

    private fun fail(why: String) {
        free()
        state = PlayState.FAILED
        message("Cannot play the video: $why")
        changed()
    }

    fun toggle() {
        if (state == PlayState.OPENING) startPlaying = !startPlaying
        else if (state == PlayState.PLAYING) pause() else play()
    }

    fun play() {
        val it = player
        if (state == PlayState.OPENING) { startPlaying = true; return }
        if (it == null) { // suspended, or it failed: try again
            item?.let { again -> open(again, startAt) }
            return
        }
        if (state != PlayState.PAUSED && state != PlayState.ENDED) return
        if (interrupted) focused = false // ask again: the other sound may still be there
        if (!takeSound()) {
            interrupted = false // so that nothing promises to go on by itself
            state = PlayState.PAUSED
            if (position == 0L) seek(0) // or it would stay black
            message("Another app is using the sound")
            return changed()
        }
        interrupted = false
        try { it.setVolume(1f, 1f); it.start() } // it may have been paused while it was turned down
        catch (e: IllegalStateException) { return fail("the phone's player stopped") }
        state = PlayState.PLAYING // from the start if it had ended
        changed()
    }

    fun pause() {
        startPlaying = false
        interrupted = false
        hold()
        leaveSound()
    }

    private fun hold() {
        if (state != PlayState.PLAYING) return
        startAt = position
        try { player?.pause() } catch (e: IllegalStateException) { return fail("the phone's player stopped") }
        state = PlayState.PAUSED
        changed()
    }

    /** Moves by some milliseconds. Presses in quick succession add up. */
    fun skip(delta: Long) {
        if (duration <= 0 || !ready()) return // its length is unknown
        if (aim.by(delta, position, duration, SystemClock.uptimeMillis())) seekNow()
        changed()
    }

    fun seek(millis: Long) {
        if (!ready()) return
        if (aim.to(millis, duration, SystemClock.uptimeMillis())) seekNow()
        changed()
    }

    /** After the end it is paused at the place sought. */
    private fun ready(): Boolean {
        if (state == PlayState.ENDED) state = PlayState.PAUSED
        return player != null && (state == PlayState.PLAYING || state == PlayState.PAUSED)
    }

    private fun seekNow() {
        val it = player ?: return
        try {
            // Before Android 8 it goes to the last full picture before that, which can be seconds earlier.
            if (Build.VERSION.SDK_INT >= 26) it.seekTo(aim.target, MediaPlayer.SEEK_CLOSEST) else it.seekTo(aim.target.toInt())
        } catch (e: IllegalStateException) { fail("the phone's player stopped") }
    }

    /** VR is out of sight: frees the phone's decoder, but remembers the place. */
    fun suspend() {
        if (player == null) return
        startAt = if (state == PlayState.ENDED) 0 else position
        free()
        state = PlayState.PAUSED
        suspended = true
        changed()
    }

    /** VR is back: opens the video again, paused. */
    fun restore() {
        if (!suspended) return
        item?.let { open(it, startAt, play = false) }
    }

    /** Stops and forgets the video. The surface stays for the next one. */
    fun close() {
        free()
        item = null
        state = PlayState.CLOSED
        startAt = 0; duration = 0; width = 0; height = 0
        startPlaying = false
        slowTold = false
    }

    /** Call when VR ends. */
    fun destroy() { close(); surface?.release(); surface = null }

    private fun free() {
        val old = player
        player = null
        suspended = false
        interrupted = false
        aim.reset()
        leaveSound()
        old?.release()
    }

    // Requests with an AudioFocusRequest need Android 8.
    @Suppress("DEPRECATION")
    private fun takeSound(): Boolean {
        if (!focused) focused = audio.requestAudioFocus(focus, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN) ==
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        if (focused && !listening) {
            context.registerReceiver(unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
            listening = true
        }
        return focused
    }

    @Suppress("DEPRECATION")
    private fun leaveSound() {
        if (focused) audio.abandonAudioFocus(focus)
        focused = false
        if (listening) context.unregisterReceiver(unplugged)
        listening = false
    }

    private val focus = AudioManager.OnAudioFocusChangeListener { change ->
        if (focused) when (change) {
            AudioManager.AUDIOFOCUS_LOSS -> pause()
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> if (playing) { hold(); interrupted = state == PlayState.PAUSED }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> player?.setVolume(0.2f, 0.2f)
            AudioManager.AUDIOFOCUS_GAIN -> { player?.setVolume(1f, 1f); if (interrupted) play() }
        }
    }

    /** Headphones were pulled out: the sound would go on aloud. */
    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = pause()
    }
}
