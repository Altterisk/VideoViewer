package dev.videoviewer

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.audiofx.BassBoost
import android.media.audiofx.Equalizer
import android.media.audiofx.LoudnessEnhancer
import android.media.audiofx.Virtualizer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.PlayerMessage
import androidx.media3.session.MediaSession
import kotlin.math.roundToInt

data class PlayItem(val uri: Uri, val key: String, val name: String, val keepInRecents: Boolean)

/**
 * Owns the player so playback can continue in the background (PlaybackService) after the
 * player screen is gone. Also keeps progress, audio effects, sleep timer and A-B repeat.
 */
@OptIn(UnstableApi::class)
object PlayerHolder {
    var player: ExoPlayer? = null
        private set
    var session: MediaSession? = null
        private set
    var items: List<PlayItem> = emptyList()
        private set

    private lateinit var app: Context
    private lateinit var prefs: Prefs
    private val handler = Handler(Looper.getMainLooper())
    private var currentIndex = -1
    private var lastPos = 0L
    private var lastDur = 0L
    private var serviceStarted = false

    // audio effects
    private var enhancer: LoudnessEnhancer? = null
    private var equalizer: Equalizer? = null
    private var bassBoost: BassBoost? = null
    private var virtualizer: Virtualizer? = null
    var boost = 0f   // 0..1 => +0..+10 dB on top of the system volume
        private set

    // sleep timer
    var sleepAt = 0L          // SystemClock.elapsedRealtime() deadline, 0 = off
        private set
    var sleepAtEnd = false
        private set

    // A-B repeat
    var abA = -1L
        private set
    var abB = -1L
        private set
    private var abMessage: PlayerMessage? = null

    val currentItem: PlayItem? get() = player?.currentMediaItemIndex?.let { items.getOrNull(it) }

    fun create(ctx: Context, list: List<PlayItem>, startIndex: Int, startPos: Long): ExoPlayer {
        release()
        app = ctx.applicationContext
        prefs = Prefs(app)
        items = list
        val renderers = object : DefaultRenderersFactory(app) {
            override fun buildTextRenderers(context: Context, output: androidx.media3.exoplayer.text.TextOutput,
                                            outputLooper: android.os.Looper, extensionRendererMode: Int,
                                            out: java.util.ArrayList<androidx.media3.exoplayer.Renderer>) =
                SubtitleSources.textRenderers(output, outputLooper, out)
        }.setEnableDecoderFallback(true)
        val p = ExoPlayer.Builder(app, renderers)
            .setSeekBackIncrementMs(prefs.skipMs)
            .setSeekForwardIncrementMs(prefs.skipMs)
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MOVIE).build(),
                /* handleAudioFocus = */ true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
        player = p
        session = runCatching {
            MediaSession.Builder(app, p).setId("player")
                .setSessionActivity(PendingIntent.getActivity(app, 0,
                    Intent(app, PlayerActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
                .build()
        }.getOrNull()
        p.addListener(listener)
        p.pauseAtEndOfMediaItems = !prefs.autoplayNext
        currentIndex = -1
        val folders = HashMap<String, List<Pair<String, Uri>>>()
        p.setMediaSources(list.map { sourceFor(it, folders) }, startIndex, startPos)
        applySpeed(prefs.speed)
        p.prepare()
        attachEffects(p.audioSessionId)
        handler.post(ticker)
        if (prefs.backgroundPlay) startService()
        return p
    }

    fun release() {
        val p = player ?: return
        saveCurrent()
        handler.removeCallbacks(ticker)
        cancelSleep()
        clearAB()
        stopService()
        releaseEffects()
        session?.release()
        session = null
        p.removeListener(listener)
        p.release()
        player = null
    }

    // ---------------------------------------------------------------- background service

    fun startService() {
        if (serviceStarted || player == null) return
        runCatching { app.startService(Intent(app, PlaybackService::class.java)) }
            .onSuccess { serviceStarted = true }
    }

    fun stopService() {
        if (!serviceStarted) return
        serviceStarted = false
        runCatching { app.stopService(Intent(app, PlaybackService::class.java)) }
    }

    // ---------------------------------------------------------------- media items, subtitles

    /** Videos (by key) that have subtitle files, which the timing setting applies to. */
    private val withSubtitleFiles = java.util.Collections.synchronizedSet(HashSet<String>())

    fun hasSubtitleFile(key: String) = key in withSubtitleFiles

    /** [folders] caches folder listings for the subtitle lookup across one playlist. */
    @OptIn(UnstableApi::class)
    private fun sourceFor(item: PlayItem, folders: MutableMap<String, List<Pair<String, Uri>>>): androidx.media3.exoplayer.source.MediaSource {
        val video = MediaItem.Builder().setUri(item.uri).setMediaId(item.key)
            .setMediaMetadata(MediaMetadata.Builder().setTitle(item.name.substringBeforeLast('.')).build())
            .build()
        // A subtitle file the user chose comes first, then same-named files next to the video ("Show.vtt", "Show.en.srt").
        val subs = ArrayList<Pair<Uri, String>>()
        prefs.subtitle(item.key)?.let { (uri, name) -> subs += uri to name }
        for (s in Sidecars.find(app, item.uri, item.name, folders)) if (subs.none { it.first == s.uri }) subs += s.uri to s.name
        if (subs.isNotEmpty()) withSubtitleFiles += item.key else withSubtitleFiles -= item.key
        val files = subs.mapIndexed { i, (uri, name) -> SubtitleSources.File(uri, name, subtitleMime(name), i == 0) }
        return SubtitleSources.build(app, video, files, prefs.subtitleDelay(item.key))
    }

    fun subtitleMime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "vtt" -> MimeTypes.TEXT_VTT
        "ass", "ssa" -> MimeTypes.TEXT_SSA
        "ttml", "xml", "dfxp" -> MimeTypes.APPLICATION_TTML
        else -> MimeTypes.APPLICATION_SUBRIP
    }

    /** Rebuilds the current item (e.g. after adding a subtitle file) and continues where it was. */
    fun reloadCurrent() {
        val p = player ?: return
        val i = p.currentMediaItemIndex
        val item = items.getOrNull(i) ?: return
        val pos = p.currentPosition
        // replaceMediaItem() keeps the old source when only the subtitles differ (same video URI),
        // so the new subtitle would never load: rebuild the playlist at the same spot instead.
        val folders = HashMap<String, List<Pair<String, Uri>>>()
        p.setMediaSources(items.map { sourceFor(it, folders) }, i, pos)
        p.prepare()
    }

    // ---------------------------------------------------------------- progress

    private val ticker = object : Runnable {
        var n = 0
        override fun run() {
            val p = player ?: return
            if (p.playbackState == Player.STATE_READY || p.playbackState == Player.STATE_BUFFERING) {
                lastPos = p.currentPosition
                p.duration.takeIf { it != C.TIME_UNSET }?.let { lastDur = it }
                if (++n % 5 == 0) saveCurrent()
            }
            handler.postDelayed(this, 1000)
        }
    }

    fun saveCurrent() {
        val p = player ?: return
        val i = p.currentMediaItemIndex
        if (i !in items.indices || p.playbackState == Player.STATE_IDLE) return
        val dur = p.duration.takeIf { it != C.TIME_UNSET } ?: lastDur
        if (p.playbackState == Player.STATE_ENDED) prefs.markWatched(items[i].key, dur)
        else prefs.saveProgress(items[i].key, p.currentPosition, dur)
    }

    private val listener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            val p = player ?: return
            val newIndex = p.currentMediaItemIndex
            if (currentIndex in items.indices && currentIndex != newIndex) {
                val prev = items[currentIndex]
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_AUTO) prefs.markWatched(prev.key, lastDur)
                else prefs.saveProgress(prev.key, lastPos, lastDur)
                clearAB()
            }
            val first = currentIndex == -1
            currentIndex = newIndex
            lastPos = 0; lastDur = 0
            val item = items.getOrNull(newIndex) ?: return
            if (item.keepInRecents) prefs.addRecent(item.uri, item.key, item.name)
            if (!first && reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT &&
                reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) {
                val resume = prefs.resumePosition(item.key)
                if (resume > 0) p.seekTo(resume)
            }
        }

        override fun onPlaybackStateChanged(state: Int) {
            if (state == Player.STATE_ENDED) {
                saveCurrent()
                if (sleepAtEnd) cancelSleep()
            }
        }

        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            if (!playWhenReady && reason == Player.PLAY_WHEN_READY_CHANGE_REASON_END_OF_MEDIA_ITEM && sleepAtEnd) {
                cancelSleep()
            }
        }

        override fun onAudioSessionIdChanged(audioSessionId: Int) = attachEffects(audioSessionId)

        override fun onPlaybackParametersChanged(params: PlaybackParameters) {
            // Keep the chosen pitch mode whatever changed the speed.
            val wantedPitch = if (prefs.keepPitch) 1f else params.speed
            if (params.pitch != wantedPitch) player?.playbackParameters = PlaybackParameters(params.speed, wantedPitch)
        }

        override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
            val p = player ?: return
            if (p.hasNextMediaItem()) { p.seekToNextMediaItem(); p.prepare() }
        }
    }

    // ---------------------------------------------------------------- speed

    fun applySpeed(speed: Float) {
        // keepPitch: Sonic time-stretch (normal-sounding voices).
        // !keepPitch: speed == pitch, so the audio is only resampled: no
        // time-stretch artifacts at all, the smoothest option at 3-4x.
        player?.playbackParameters = PlaybackParameters(speed, if (prefs.keepPitch) 1f else speed)
    }

    // ---------------------------------------------------------------- audio effects

    private fun attachEffects(sessionId: Int) {
        releaseEffects()
        if (sessionId == C.AUDIO_SESSION_ID_UNSET || sessionId == 0) return
        enhancer = runCatching { LoudnessEnhancer(sessionId) }.getOrNull()
        equalizer = runCatching { Equalizer(0, sessionId) }.getOrNull()
        bassBoost = runCatching { BassBoost(0, sessionId) }.getOrNull()
        virtualizer = runCatching { Virtualizer(0, sessionId) }.getOrNull()
        setBoost(boost)
        applyEffects()
    }

    private fun releaseEffects() {
        listOf(enhancer, equalizer, bassBoost, virtualizer).forEach { runCatching { it?.release() } }
        enhancer = null; equalizer = null; bassBoost = null; virtualizer = null
    }

    val canBoost get() = enhancer != null

    fun setBoost(b: Float) {
        boost = b.coerceIn(0f, 1f)
        enhancer?.let {
            runCatching {
                it.setTargetGain((boost * 1000).roundToInt())
                it.enabled = boost > 0f
            }
        }
    }

    val presetNames: List<String>
        get() = equalizer?.let { eq ->
            runCatching { (0 until eq.numberOfPresets).map { eq.getPresetName(it.toShort()) } }.getOrNull()
        } ?: emptyList()

    val hasBass get() = bassBoost?.let { runCatching { it.strengthSupported }.getOrDefault(false) } == true
    val hasVirtualizer get() = virtualizer?.let { runCatching { it.strengthSupported }.getOrDefault(false) } == true

    fun applyEffects() {
        if (!::prefs.isInitialized) return
        equalizer?.let { eq ->
            runCatching {
                val preset = prefs.eqPreset
                if (preset in 0 until eq.numberOfPresets) {
                    eq.usePreset(preset.toShort()); eq.enabled = true
                } else eq.enabled = false
            }
        }
        bassBoost?.let { runCatching { if (it.strengthSupported) it.setStrength(prefs.bassStrength.toShort()); it.enabled = prefs.bassStrength > 0 } }
        virtualizer?.let { runCatching { if (it.strengthSupported) it.setStrength(prefs.virtualizerStrength.toShort()); it.enabled = prefs.virtualizerStrength > 0 } }
    }

    // ---------------------------------------------------------------- sleep timer

    private val sleepRunnable = Runnable {
        player?.pause()
        sleepAt = 0
    }

    fun setSleepTimer(minutes: Int) {
        cancelSleep()
        if (minutes <= 0) return
        sleepAt = SystemClock.elapsedRealtime() + minutes * 60_000L
        handler.postDelayed(sleepRunnable, minutes * 60_000L)
    }

    fun setSleepAtEnd() {
        cancelSleep()
        sleepAtEnd = true
        player?.pauseAtEndOfMediaItems = true
    }

    fun cancelSleep() {
        handler.removeCallbacks(sleepRunnable)
        sleepAt = 0
        if (sleepAtEnd) {
            sleepAtEnd = false
            if (::prefs.isInitialized) player?.pauseAtEndOfMediaItems = !prefs.autoplayNext
        }
    }

    // ---------------------------------------------------------------- A-B repeat

    fun setA(pos: Long) { clearAB(); abA = pos }

    fun setB(pos: Long): Boolean {
        val p = player ?: return false
        if (abA < 0 || pos <= abA + 500) return false
        abB = pos
        abMessage = p.createMessage { _, _ -> player?.seekTo(abA) }
            .setPosition(p.currentMediaItemIndex, abB)
            .setLooper(Looper.getMainLooper())
            .setDeleteAfterDelivery(false)
            .send()
        p.seekTo(abA)
        return true
    }

    fun clearAB() {
        abMessage?.cancel()
        abMessage = null
        abA = -1; abB = -1
    }
}
