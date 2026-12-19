package com.walkman.tv.playback

import android.app.PendingIntent
import android.content.Intent
import androidx.media3.common.ForwardingPlayer
import androidx.media3.common.Player
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import com.walkman.tv.App
import com.walkman.tv.MainActivity

/**
 * Publishes the shared ExoPlayer as a MediaSession so the TV remote / system media controls
 * (play/pause/next/prev) and background audio work. The player itself is owned by
 * [PlaybackController]; this service only wraps it in a session.
 */
class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null

    override fun onCreate() {
        super.onCreate()
        runCatching {
            val controller = App.container.playbackController
            val sessionActivity = PendingIntent.getActivity(
                this,
                0,
                Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val newSession = MediaSession.Builder(this, QueueAwarePlayer(controller))
                .setSessionActivity(sessionActivity)
                .build()
            session = newSession
            // The TV interface controls ExoPlayer directly, so register even without an
            // external controller binding to the service.
            addSession(newSession)
            running = true
        }.onFailure {
            android.util.Log.e("PlaybackService", "MediaSession init failed", it)
            stopSelf()
        }
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = session

    override fun onDestroy() {
        // Do not release the player here — it is app-owned by PlaybackController.
        session?.release()
        session = null
        running = false
        super.onDestroy()
    }

    companion object {
        @Volatile
        var running = false
            private set
    }
}

/** ExoPlayer holds one resolved track at a time. Route system skip commands to the app queue. */
private class QueueAwarePlayer(private val controller: PlaybackController) :
    ForwardingPlayer(controller.player) {

    private fun hasNext(): Boolean {
        val state = controller.state.value
        return !state.isMv && state.queue.isNotEmpty() &&
            (state.index + 1 < state.queue.size || state.repeatMode != RepeatMode.OFF ||
                (state.shuffle && state.queue.size > 1) ||
                controller.canLoadMoreTracks)
    }

    private fun hasPrevious(): Boolean {
        val state = controller.state.value
        return !state.isMv && state.queue.isNotEmpty() &&
            (state.index > 0 || state.repeatMode != RepeatMode.OFF ||
                (state.shuffle && state.queue.size > 1))
    }

    override fun getAvailableCommands(): Player.Commands =
        super.getAvailableCommands().buildUpon()
            .addIf(Player.COMMAND_SEEK_TO_NEXT, hasNext())
            .addIf(Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM, hasNext())
            .addIf(Player.COMMAND_SEEK_TO_PREVIOUS, hasPrevious())
            .addIf(Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM, hasPrevious())
            .build()

    override fun isCommandAvailable(command: Int): Boolean = availableCommands.contains(command)

    override fun hasNextMediaItem(): Boolean = hasNext()

    override fun hasPreviousMediaItem(): Boolean = hasPrevious()

    override fun seekToNext() {
        if (hasNext()) controller.next()
    }

    override fun seekToNextMediaItem() = seekToNext()

    override fun seekToPrevious() {
        if (hasPrevious()) controller.prev() else super.seekToPrevious()
    }

    override fun seekToPreviousMediaItem() {
        if (hasPrevious()) controller.prev()
    }
}
