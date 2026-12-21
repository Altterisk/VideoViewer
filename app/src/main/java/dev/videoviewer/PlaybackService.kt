package dev.videoviewer

import android.content.Intent
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService

/** Keeps the player (owned by PlayerHolder) running with a media notification when the app is left. */
@OptIn(UnstableApi::class)
class PlaybackService : MediaSessionService() {
    override fun onCreate() {
        super.onCreate()
        val s = PlayerHolder.session
        if (s == null) stopSelf() else addSession(s)
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? = PlayerHolder.session

    override fun onTaskRemoved(rootIntent: Intent?) {
        // App swiped away: keep going only if something is playing.
        val p = PlayerHolder.player
        if (p == null || !p.playWhenReady) {
            PlayerHolder.release()
            stopSelf()
        }
    }

    override fun onDestroy() {
        PlayerHolder.session?.let { runCatching { removeSession(it) } }
        super.onDestroy()
    }
}
