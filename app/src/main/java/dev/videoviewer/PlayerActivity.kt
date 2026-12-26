package dev.videoviewer

import android.Manifest
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Icon
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.format.DateFormat
import android.util.Rational
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.ScaleGestureDetector
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.Lifecycle
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import androidx.media3.ui.SubtitleView
import androidx.media3.ui.TimeBar
import androidx.media3.ui.TrackSelectionDialogBuilder
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.slider.Slider
import com.google.android.material.snackbar.Snackbar
import java.util.Date
import kotlin.math.abs
import kotlin.math.roundToInt

@OptIn(UnstableApi::class)
class PlayerActivity : AppCompatActivity() {

    private lateinit var prefs: Prefs
    private lateinit var audio: AudioManager
    private lateinit var root: View
    private lateinit var playerView: PlayerView
    private lateinit var topBar: View
    private lateinit var sideLeft: View
    private lateinit var sideRight: View
    private lateinit var titleText: TextView
    private lateinit var statusText: TextView
    private lateinit var abChip: TextView
    private lateinit var unlockButton: ImageButton
    private lateinit var seekLeft: TextView
    private lateinit var seekRight: TextView
    private lateinit var indicator: View
    private lateinit var indicatorIcon: ImageView
    private lateinit var indicatorText: TextView
    private lateinit var indicatorBar: ProgressBar
    private lateinit var holdHint: TextView
    private lateinit var scrubPreview: View
    private lateinit var previewImage: ImageView
    private lateinit var previewTime: TextView
    private lateinit var framePreview: FramePreview
    private var timeBar: View? = null

    private val handler = Handler(Looper.getMainLooper())
    private val player: ExoPlayer? get() = PlayerHolder.player

    // what to play when the player has to be (re)created
    private var pendingItems: List<PlayItem> = emptyList()
    private var pendingIndex = 0
    private var pendingPos = 0L
    private var pendingPlay = true
    private var fresh = false            // a new intent asks for a new playlist
    private var showResumeHint = false
    private var attached = false
    private var exiting = false

    // state
    private var locked = false
    private var holding = false
    private var videoW = 0
    private var videoH = 0
    private var speedListener: ((Float) -> Unit)? = null
    private var inPip = false

    private val subtitlePicker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val item = PlayerHolder.currentItem ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        val name = runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment ?: "subtitle.srt"
        prefs.setSubtitle(item.key, uri, name)
        PlayerHolder.reloadCurrent()
        toast("Subtitle loaded: $name")
    }

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    // ------------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_player)
        prefs = Prefs(this)
        audio = getSystemService(AUDIO_SERVICE) as AudioManager
        root = findViewById(R.id.root)
        playerView = findViewById(R.id.playerView)
        topBar = findViewById(R.id.topBar)
        sideLeft = findViewById(R.id.sideLeft)
        sideRight = findViewById(R.id.sideRight)
        titleText = findViewById(R.id.titleText)
        statusText = findViewById(R.id.statusText)
        abChip = findViewById(R.id.abChip)
        unlockButton = findViewById(R.id.unlockButton)
        seekLeft = findViewById(R.id.seekLeft)
        seekRight = findViewById(R.id.seekRight)
        indicator = findViewById(R.id.indicator)
        indicatorIcon = findViewById(R.id.indicatorIcon)
        indicatorText = findViewById(R.id.indicatorText)
        indicatorBar = findViewById(R.id.indicatorBar)
        holdHint = findViewById(R.id.holdHint)
        scrubPreview = findViewById(R.id.scrubPreview)
        previewImage = findViewById(R.id.previewImage)
        previewTime = findViewById(R.id.previewTime)
        framePreview = FramePreview(this) { bmp -> previewImage.setImageBitmap(bmp) }

        volumeControlStream = AudioManager.STREAM_MUSIC
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        hideSystemBars()
        for (v in listOf(topBar, sideLeft, sideRight)) {
            ViewCompat.setOnApplyWindowInsetsListener(v) { view, insets ->
                val cut = insets.getInsets(WindowInsetsCompat.Type.displayCutout())
                if (view === topBar) view.updatePadding(left = cut.left + dp(8), right = cut.right + dp(8), top = cut.top + dp(8))
                else view.updatePadding(left = cut.left, right = cut.right)
                insets
            }
        }
        if (prefs.rememberBrightness && prefs.brightness >= 0f) {
            window.attributes = window.attributes.apply { screenBrightness = prefs.brightness }
        }

        playerView.controllerShowTimeoutMs = 3500
        // The stock hide animation leaves a progress-only state for seconds; our overlays follow
        // the controller, so show and hide everything in one step.
        playerView.setControllerAnimationEnabled(false)
        playerView.resizeMode = RESIZE_MODES[prefs.resizeMode.coerceIn(RESIZE_MODES.indices)]
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { visibility ->
            syncOverlays(visibility == View.VISIBLE)
            if (visibility != View.VISIBLE) hideSystemBars()
        })
        syncOverlays(false)   // until the controller reports otherwise
        setupGestures()
        setupTimeBarPreview()
        // The library's own gear menu has a fixed 0.25x-2x speed list: show ours instead.
        playerView.findViewById<View>(androidx.media3.ui.R.id.exo_settings)?.setOnClickListener { showMoreMenu() }
        applySubtitleStyle()

        findViewById<View>(R.id.backButton).setOnClickListener { exit() }
        findViewById<View>(R.id.moreButton).setOnClickListener { showMoreMenu() }
        findViewById<View>(R.id.lockButton).sideButton(-1) { setLocked(true) }
        unlockButton.setOnClickListener { setLocked(false) }
        findViewById<View>(R.id.rotateButton).sideButton(1) { cycleRotation() }
        findViewById<View>(R.id.resizeButton).sideButton(1) { cycleResize() }
        findViewById<View>(R.id.shotButton).sideButton(1) { takeScreenshot() }
        findViewById<View>(R.id.pipButton).apply {
            visibility = if (pipSupported()) View.VISIBLE else View.GONE
            sideButton(1) { enterPip() }
        }
        abChip.setOnClickListener { PlayerHolder.clearAB(); updateStatus(); toast("A-B repeat off") }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (locked) flashUnlock() else exit()
            }
        })

        ContextCompat.registerReceiver(this, pipReceiver, IntentFilter(ACTION_PIP_TOGGLE), ContextCompat.RECEIVER_NOT_EXPORTED)
        applyRotation()

        if (intent.data != null) loadIntent(intent)
        else if (PlayerHolder.player == null) { finish(); return }   // opened from the notification, nothing playing
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.data == null) return   // back from the notification: keep playing what plays
        detach()
        loadIntent(intent)
        initPlayer()
    }

    override fun onStart() {
        super.onStart()
        initPlayer()
    }

    override fun onPause() {
        super.onPause()
        PlayerHolder.saveCurrent()
    }

    override fun onStop() {
        super.onStop()
        val p = player ?: return
        PlayerHolder.saveCurrent()
        detach()
        if (!exiting && prefs.backgroundPlay && p.isPlaying && !isChangingConfigurations) {
            PlayerHolder.startService()   // keep playing with a media notification
        } else {
            pendingItems = PlayerHolder.items
            pendingIndex = p.currentMediaItemIndex
            pendingPos = p.currentPosition
            pendingPlay = p.playWhenReady
            PlayerHolder.release()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        runCatching { unregisterReceiver(pipReceiver) }
        handler.removeCallbacksAndMessages(null)
        framePreview.release()
    }

    private fun exit() {
        exiting = true
        PlayerHolder.saveCurrent()
        detach()
        PlayerHolder.release()
        finish()
    }

    // ------------------------------------------------------------------ playlist

    private fun loadIntent(intent: Intent) {
        val uri = intent.data ?: return
        val info = Library.describe(this, uri)
        val reopenable = uri.scheme == "file" || Library.isNetwork(uri) ||
            contentResolver.persistedUriPermissions.any { it.uri == uri && it.isReadPermission }

        // Find the group this file belongs to, so the rest of the series plays next.
        Library.ensureLoaded(this)
        // A file that's alone in its series (or opened from another app or the system picker)
        // continues with the rest of its folder.
        val explicit = intent.getStringExtra(EXTRA_GROUP)?.let { Library.group(it) }
            ?.takeIf { g -> g.videos.any { it.key == info.key } }
        val group = explicit?.takeIf { it.videos.size > 1 }
            ?: Library.groupOf(info.key)?.takeIf { it.videos.size > 1 }
            ?: Library.video(info.key)?.let { Library.folderOf(it) }?.takeIf { it.videos.size > 1 }
            ?: explicit ?: Library.groupOf(info.key)
        val start = group?.videos?.indexOfFirst { it.key == info.key } ?: -1

        val list: List<PlayItem>
        val index: Int
        if (group != null && start >= 0) {
            list = group.videos.map { PlayItem(it.uri, it.key, it.name, true) }
            index = start
        } else {
            list = listOf(PlayItem(uri, info.key, info.name, reopenable))
            index = 0
        }
        // Already playing this (e.g. returned from background play)? Then just show it.
        val same = PlayerHolder.player != null &&
            PlayerHolder.items.map { it.key } == list.map { it.key } &&
            PlayerHolder.currentItem?.key == list[index].key
        fresh = !same
        pendingItems = list
        pendingIndex = index
        pendingPos = prefs.resumePosition(list[index].key)
        pendingPlay = true
        showResumeHint = fresh && pendingPos > 0
        titleText.text = list[index].name
    }

    private fun initPlayer() {
        if (attached) return
        var p = PlayerHolder.player
        if (p == null || fresh) {
            if (pendingItems.isEmpty()) { finish(); return }
            p = PlayerHolder.create(this, pendingItems, pendingIndex, pendingPos)
            p.playWhenReady = pendingPlay
            fresh = false
            if (showResumeHint) {
                showResumeHint = false
                val at = pendingPos
                Snackbar.make(root, getString(R.string.resumed_at, formatTime(at)), Snackbar.LENGTH_LONG)
                    .setAction(R.string.start_over) { player?.seekTo(0) }
                    .show()
            }
        }
        attach(p)
    }

    private fun attach(p: ExoPlayer) {
        attached = true
        playerView.player = p
        p.addListener(uiListener)
        val many = PlayerHolder.items.size > 1
        playerView.setShowNextButton(many)
        playerView.setShowPreviousButton(many)
        playerView.setShowShuffleButton(many)
        titleText.text = PlayerHolder.currentItem?.name ?: titleText.text
        p.videoSize.takeIf { it.width > 0 }?.let { uiListener.onVideoSizeChanged(it) }
        framePreview.setSource(PlayerHolder.currentItem?.uri)
        // Show the controls and our buttons together on open; they hide together after the timeout.
        // (Before, our buttons started visible while the controller started hidden, so they stayed.)
        if (!locked && !inPip) playerView.showController()
        syncOverlays(playerView.isControllerFullyVisible)
        handler.removeCallbacks(statusTicker)
        handler.post(statusTicker)
        updatePipParams()
    }

    private fun detach() {
        if (!attached) return
        attached = false
        handler.removeCallbacks(statusTicker)
        player?.removeListener(uiListener)
        playerView.player = null
    }

    private val uiListener = object : Player.Listener {
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            PlayerHolder.currentItem?.let { titleText.text = it.name }
            framePreview.setSource(PlayerHolder.currentItem?.uri)
            updateStatus()
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) = updatePipParams()

        override fun onVideoSizeChanged(size: VideoSize) {
            if (size.width == 0 || size.height == 0) return
            val rotated = size.unappliedRotationDegrees == 90 || size.unappliedRotationDegrees == 270
            val w = (size.width * size.pixelWidthHeightRatio).roundToInt()
            videoW = if (rotated) size.height else w
            videoH = if (rotated) w else size.height
            applyRotation()
            updatePipParams()
        }

        override fun onPlaybackParametersChanged(params: PlaybackParameters) {
            val wantedPitch = if (prefs.keepPitch) 1f else params.speed
            if (params.pitch != wantedPitch || holding) return
            prefs.speed = params.speed
            if (params.speed != 1f) prefs.lastFastSpeed = params.speed
            updateStatus()
            speedListener?.invoke(params.speed)
        }

        // Runs after the player view's own listener (added first), so it can replace the cues it just showed.
        override fun onCues(cueGroup: androidx.media3.common.text.CueGroup) = showCues(cueGroup.cues)

        override fun onPlayerError(error: PlaybackException) {
            Toast.makeText(this@PlayerActivity, getString(R.string.cannot_open) + "\n" + error.errorCodeName,
                Toast.LENGTH_LONG).show()
        }
    }

    // ------------------------------------------------------------------ status line: clock, battery, timers

    private val statusTicker = object : Runnable {
        override fun run() {
            updateStatus()
            handler.postDelayed(this, 1000)
        }
    }

    private fun updateStatus() {
        val parts = ArrayList<String>()
        if (prefs.showStatus) {
            parts += DateFormat.getTimeFormat(this).format(Date())
            val bm = getSystemService(BATTERY_SERVICE) as? BatteryManager
            bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }?.let { parts += "Battery $it%" }
        }
        if (prefs.speed != 1f) parts += "Speed ${fmt(prefs.speed)}×"
        if (PlayerHolder.sleepAt > 0) {
            val left = (PlayerHolder.sleepAt - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            parts += "Sleep in ${formatTime(left)}"
        } else if (PlayerHolder.sleepAtEnd) parts += "Sleep at end"
        statusText.text = parts.joinToString("  ·  ")
        statusText.visibility = if (parts.isEmpty()) View.GONE else View.VISIBLE

        val a = PlayerHolder.abA; val b = PlayerHolder.abB
        abChip.visibility = if (a >= 0) View.VISIBLE else View.GONE
        abChip.text = if (b >= 0) "A-B" else "A"
    }

    // ------------------------------------------------------------------ more menu

    private fun showMoreMenu() {
        val p = player ?: return
        val labels = ArrayList<String>()
        val actions = ArrayList<() -> Unit>()
        fun add(label: String, action: () -> Unit) { labels += label; actions += action }

        add("${getString(R.string.speed)}   ${fmt(prefs.speed)}×") { showSpeedDialog() }
        if (p.currentTracks.groups.any { it.type == C.TRACK_TYPE_AUDIO }) {
            add(getString(R.string.audio_track)) { showTracks(C.TRACK_TYPE_AUDIO, getString(R.string.audio_track)) }
        }
        if (p.currentTracks.groups.any { it.type == C.TRACK_TYPE_TEXT }) {
            add(getString(R.string.subtitles)) { showTracks(C.TRACK_TYPE_TEXT, getString(R.string.subtitles)) }
        }
        add(getString(R.string.load_subtitle)) { subtitlePicker.launch(arrayOf("*/*")) }
        add(getString(R.string.subtitle_settings) + PlayerHolder.currentItem?.key?.let { k ->
            prefs.subtitleDelay(k).takeIf { it != 0L }?.let { "   timing %+.1f s".format(it / 1000f) } }.orEmpty()) { showSubtitleSettings() }
        val a = PlayerHolder.abA; val b = PlayerHolder.abB
        add(getString(R.string.ab_repeat) + when {
            a < 0 -> "   set A here"
            b < 0 -> "   set B here (A at ${formatTime(a)})"
            else -> "   turn off (${formatTime(a)}–${formatTime(b)})"
        }) { abStep() }
        add(getString(R.string.sleep_timer) + when {
            PlayerHolder.sleepAt > 0 -> "   ${formatTime(PlayerHolder.sleepAt - SystemClock.elapsedRealtime())} left"
            PlayerHolder.sleepAtEnd -> "   end of video"
            else -> ""
        }) { showSleepDialog() }
        add(getString(R.string.effects)) { showEffectsDialog() }
        add(getString(R.string.background_play) + if (prefs.backgroundPlay) "   On" else "   Off") { toggleBackgroundPlay() }
        add(getString(R.string.screenshot)) { takeScreenshot() }
        add(getString(R.string.settings)) { startActivity(Intent(this, SettingsActivity::class.java)) }

        MaterialAlertDialogBuilder(this)
            .setItems(labels.toTypedArray()) { _, which -> actions[which]() }
            .setOnDismissListener { hideSystemBars() }
            .show()
            .immersive()
    }

    private fun showTracks(type: Int, title: String) {
        val p = player ?: return
        TrackSelectionDialogBuilder(this, title, p, type)
            .setShowDisableOption(type == C.TRACK_TYPE_TEXT)
            .setAllowAdaptiveSelections(false)
            .build()
            .apply {
                setOnDismissListener { hideSystemBars() }
                show()
                immersive()
            }
    }

    private fun abStep() {
        val p = player ?: return
        when {
            PlayerHolder.abA < 0 -> { PlayerHolder.setA(p.currentPosition); toast("A set at ${formatTime(p.currentPosition)}. Open the menu again at the end point to set B.") }
            PlayerHolder.abB < 0 -> {
                if (PlayerHolder.setB(p.currentPosition)) toast("Repeating ${formatTime(PlayerHolder.abA)} – ${formatTime(PlayerHolder.abB)}")
                else toast("B must be after A")
            }
            else -> { PlayerHolder.clearAB(); toast("A-B repeat off") }
        }
        updateStatus()
    }

    private fun showSleepDialog() {
        val minutes = intArrayOf(0, 15, 30, 45, 60, 90, 120)
        val labels = minutes.map { if (it == 0) "Off" else "$it minutes" } + "End of current video"
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.sleep_timer)
            .setItems(labels.toTypedArray()) { _, which ->
                if (which < minutes.size) {
                    PlayerHolder.setSleepTimer(minutes[which])
                    toast(if (minutes[which] == 0) "Sleep timer off" else "Pausing in ${minutes[which]} minutes")
                } else {
                    PlayerHolder.setSleepAtEnd()
                    toast("Pausing at the end of this video")
                }
                updateStatus()
            }
            .setOnDismissListener { hideSystemBars() }
            .show()
            .immersive()
    }

    private fun showEffectsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_effects, null)
        val presets = view.findViewById<ChipGroup>(R.id.presets)
        val bass = view.findViewById<Slider>(R.id.bass)
        val virt = view.findViewById<Slider>(R.id.virt)
        val names = PlayerHolder.presetNames
        if (names.isEmpty()) {
            view.findViewById<View>(R.id.eqLabel).visibility = View.GONE
            presets.visibility = View.GONE
        }
        (listOf("Off") + names).forEachIndexed { i, name ->
            presets.addView(Chip(this).apply {
                id = View.generateViewId()
                text = name
                isCheckable = true
                isChecked = prefs.eqPreset == i - 1
                setOnClickListener { prefs.eqPreset = i - 1; PlayerHolder.applyEffects() }
            })
        }
        if (!PlayerHolder.hasBass) { view.findViewById<View>(R.id.bassLabel).visibility = View.GONE; bass.visibility = View.GONE }
        if (!PlayerHolder.hasVirtualizer) { view.findViewById<View>(R.id.virtLabel).visibility = View.GONE; virt.visibility = View.GONE }
        if (names.isEmpty() && !PlayerHolder.hasBass && !PlayerHolder.hasVirtualizer) {
            view.findViewById<View>(R.id.unsupported).visibility = View.VISIBLE
        }
        bass.value = (prefs.bassStrength / 50 * 50).toFloat().coerceIn(0f, 1000f)
        virt.value = (prefs.virtualizerStrength / 50 * 50).toFloat().coerceIn(0f, 1000f)
        bass.addOnChangeListener { _, v, _ -> prefs.bassStrength = v.toInt(); PlayerHolder.applyEffects() }
        virt.addOnChangeListener { _, v, _ -> prefs.virtualizerStrength = v.toInt(); PlayerHolder.applyEffects() }
        MaterialAlertDialogBuilder(this)
            .setView(view)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { hideSystemBars() }
            .show()
            .immersive()
    }

    private fun toggleBackgroundPlay() {
        prefs.backgroundPlay = !prefs.backgroundPlay
        if (prefs.backgroundPlay) {
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            PlayerHolder.startService()
            toast("Background play on: keeps playing when you leave the app")
        } else {
            PlayerHolder.stopService()
            toast("Background play off")
        }
        updatePipParams()   // background play replaces auto picture-in-picture
    }

    private fun applySubtitleStyle() {
        SubtitleDialog.applyStyle(playerView.subtitleView, prefs)
        player?.let { showCues(it.currentCues.cues) }
    }

    /** With the file's own styles off, its placement goes too, so the height setting places every line. */
    private fun showCues(cues: List<androidx.media3.common.text.Cue>) {
        if (prefs.subFileStyles) { playerView.subtitleView?.setCues(cues); return }
        playerView.subtitleView?.setCues(cues.map { c ->
            if (c.bitmap != null) c else c.buildUpon()
                .setLine(androidx.media3.common.text.Cue.DIMEN_UNSET, androidx.media3.common.text.Cue.TYPE_UNSET)
                .setLineAnchor(androidx.media3.common.text.Cue.TYPE_UNSET)
                .setPosition(androidx.media3.common.text.Cue.DIMEN_UNSET)
                .setPositionAnchor(androidx.media3.common.text.Cue.TYPE_UNSET)
                .setSize(androidx.media3.common.text.Cue.DIMEN_UNSET)
                .setTextAlignment(android.text.Layout.Alignment.ALIGN_CENTER)
                .build()
        })
    }

    private fun showSubtitleSettings() {
        val key = PlayerHolder.currentItem?.key
        SubtitleDialog.show(this, prefs, key, key != null && PlayerHolder.hasSubtitleFile(key),
            onStyle = { applySubtitleStyle() },
            onTiming = { PlayerHolder.reloadCurrent() },
            onDismiss = { hideSystemBars() }).immersive()
    }

    override fun onResume() {
        super.onResume()
        applySubtitleStyle()   // settings may have changed
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // Coming back (notification shade, dialogs, another app) brings the bars back: hide them again.
        if (hasFocus && !inPip) hideSystemBars()
    }

    // ------------------------------------------------------------------ screenshot

    private fun takeScreenshot() {
        val sv = playerView.videoSurfaceView as? SurfaceView
        if (sv == null || sv.width == 0 || player == null) { toast("Nothing to capture"); return }
        val bmp = Bitmap.createBitmap(sv.width, sv.height, Bitmap.Config.ARGB_8888)
        PixelCopy.request(sv, bmp, { result ->
            if (result == PixelCopy.SUCCESS) saveScreenshot(bmp) else toast("Screenshot failed")
        }, handler)
    }

    private fun saveScreenshot(bmp: Bitmap) {
        val name = "VideoViewer_" + System.currentTimeMillis() + ".jpg"
        val ok = runCatching {
            if (Build.VERSION.SDK_INT >= 29) {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/VideoViewer")
                }
                val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)!!
                contentResolver.openOutputStream(uri)!!.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            } else {
                val dir = getExternalFilesDir(Environment.DIRECTORY_PICTURES)!!
                java.io.File(dir, name).outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            }
        }.isSuccess
        toast(if (ok) "Screenshot saved to Pictures/VideoViewer" else "Could not save screenshot")
        showIndicator(R.drawable.ic_camera, "", -1f)
    }

    // ------------------------------------------------------------------ gestures

    private enum class Drag { NONE, SEEK, VOLUME, BRIGHTNESS }

    private var drag = Drag.NONE
    private var dragStartLevel = 0f
    private var dragStartPos = 0L
    private var dragTarget = 0L
    private var ignoreDrag = false
    private var tapSide = 0            // -1 left, 1 right during a multi-tap seek
    private var tapUntil = 0L
    private var lockedHintAt = 0L
    private var tapTotal = 0L
    private var suppressSingleTap = false
    private var scaling = false

    private fun setupGestures() {
        val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean {
                drag = Drag.NONE
                val edge = dp(40)
                ignoreDrag = e.y < edge || e.y > playerView.height - edge ||
                    e.x < dp(24) || e.x > playerView.width - dp(24)
                return true
            }

            override fun onSingleTapUp(e: MotionEvent): Boolean {
                // Taps that keep coming during a double-tap seek add another skip each.
                val side = sideOf(e.x)
                lastVideoTapAt = System.currentTimeMillis()
                lastVideoTapSide = side
                val pending = pendingButton
                if (pending != null && side != 0 && side == pendingButtonSide) {
                    // First tap hit a side button, this one the video beside it: a double tap.
                    handler.removeCallbacks(pending); pendingButton = null
                    startSkip(side)
                    suppressSingleTap = true
                    return true
                }
                if (System.currentTimeMillis() < tapUntil && side != 0 && side == tapSide) {
                    doubleTapSeek(side)
                    suppressSingleTap = true
                }
                return true
            }

            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (suppressSingleTap) { suppressSingleTap = false; return true }
                if (playerView.isControllerFullyVisible) playerView.hideController() else playerView.showController()
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                val side = sideOf(e.x)
                if (side == 0) {
                    if (prefs.doubleTapCenter) togglePlay()
                    else if (playerView.isControllerFullyVisible) playerView.hideController() else playerView.showController()
                } else {
                    startSkip(side)
                }
                return true
            }

            override fun onLongPress(e: MotionEvent) {
                val p = player ?: return
                val s = prefs.holdSpeed
                if (s <= 0f || !p.isPlaying || drag != Drag.NONE || scaling) return
                holding = true
                if (prefs.longPressVibrate) playerView.performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                PlayerHolder.applySpeed(s)
                holdHint.text = "${fmt(s)}×  ▶▶"
                holdHint.visibility = View.VISIBLE
            }

            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                val start = e1 ?: return false
                if (ignoreDrag || scaling || holding || e2.pointerCount > 1) return false
                val p = player ?: return false
                val totalX = e2.x - start.x
                val totalY = e2.y - start.y
                if (drag == Drag.NONE) {
                    if (abs(totalX) < dp(16) && abs(totalY) < dp(16)) return false
                    drag = if (abs(totalX) > abs(totalY)) {
                        if (prefs.gestureSeek && p.isCurrentMediaItemSeekable) Drag.SEEK else return false
                    } else if (start.x < playerView.width / 2f) {
                        if (prefs.gestureBrightness) Drag.BRIGHTNESS else return false
                    } else {
                        if (prefs.gestureVolume) Drag.VOLUME else return false
                    }
                    when (drag) {
                        Drag.SEEK -> {
                            dragStartPos = p.currentPosition
                            dragTarget = dragStartPos
                            previewImage.setImageDrawable(null)
                        }
                        Drag.VOLUME -> dragStartLevel = volumeLevel()
                        Drag.BRIGHTNESS -> dragStartLevel = brightness()
                        Drag.NONE -> {}
                    }
                }
                when (drag) {
                    Drag.SEEK -> {
                        val dur = p.duration.takeIf { it != C.TIME_UNSET } ?: return true
                        // Full screen width = 2 minutes (or the whole video if shorter).
                        val span = minOf(dur, 120_000L)
                        dragTarget = (dragStartPos + (totalX / playerView.width * span).toLong()).coerceIn(0, dur)
                        val diff = dragTarget - dragStartPos
                        // Seek once on release; meanwhile show the frame and time near the top.
                        showPreview(dragTarget, "${formatTime(dragTarget)}  ·  ${if (diff >= 0) "+" else "−"}${formatTime(abs(diff))}",
                            root.width / 2f, dp(72).toFloat(), above = false)
                    }
                    Drag.VOLUME -> setVolumeLevel(dragStartLevel - totalY / (playerView.height * 0.75f))
                    Drag.BRIGHTNESS -> setBrightness(dragStartLevel - totalY / (playerView.height * 0.75f))
                    Drag.NONE -> {}
                }
                return true
            }
        })

        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            var factor = 1f
            override fun onScaleBegin(d: ScaleGestureDetector): Boolean { scaling = true; factor = 1f; return true }
            override fun onScale(d: ScaleGestureDetector): Boolean { factor *= d.scaleFactor; return true }
            override fun onScaleEnd(d: ScaleGestureDetector) {
                if (factor > 1.15f) setResize(1) else if (factor < 0.87f) setResize(0)
            }
        })

        playerView.setOnTouchListener { _, ev ->
            if (locked) {
                if (ev.actionMasked == MotionEvent.ACTION_UP) {
                    flashUnlock()
                    // Taps that would normally do something: say why nothing happens.
                    val now = System.currentTimeMillis()
                    if (now - lockedHintAt > 4000) { lockedHintAt = now; toast(getString(R.string.locked_tap_hint)) }
                }
                return@setOnTouchListener true
            }
            scale.onTouchEvent(ev)
            if (!scaling) detector.onTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                endGesture()
                scaling = false
            }
            true
        }
    }

    // The lock button (left) and rotate/fit/PiP/screenshot (right) sit where people double-tap to skip.
    // A tap on one waits for the double-tap time: a second tap on it or on the video beside it makes the
    // pair a skip instead, and taps during a skip keep skipping.
    private var pendingButton: Runnable? = null
    private var pendingButtonSide = 0
    private var lastVideoTapAt = 0L
    private var lastVideoTapSide = 0

    private fun View.sideButton(side: Int, action: () -> Unit) = setOnClickListener {
        val now = System.currentTimeMillis()
        val window = android.view.ViewConfiguration.getDoubleTapTimeout()
        val pending = pendingButton
        when {
            now < tapUntil && side == tapSide -> doubleTapSeek(side)
            pending != null && pendingButtonSide == side -> {
                handler.removeCallbacks(pending); pendingButton = null
                startSkip(side)
            }
            now - lastVideoTapAt < window && lastVideoTapSide == side -> {
                suppressSingleTap = true   // the video's tap was the first half of this double tap
                startSkip(side)
            }
            else -> {
                pending?.let { handler.removeCallbacks(it) }
                val r = Runnable { pendingButton = null; action() }
                pendingButton = r
                pendingButtonSide = side
                handler.postDelayed(r, window.toLong())
            }
        }
    }

    /** A new double-tap skip (as opposed to another tap in a running one). */
    private fun startSkip(side: Int) {
        if (System.currentTimeMillis() >= tapUntil || side != tapSide) tapTotal = 0
        doubleTapSeek(side)
    }

    private fun sideOf(x: Float): Int {
        val w = playerView.width
        return when {
            x < w * 0.35f -> -1
            x > w * 0.65f -> 1
            else -> 0
        }
    }

    private fun doubleTapSeek(side: Int) {
        val p = player ?: return
        val step = prefs.skipMs
        tapSide = side
        tapUntil = System.currentTimeMillis() + 700
        tapTotal += step
        val dur = p.duration.takeIf { it != C.TIME_UNSET } ?: Long.MAX_VALUE
        p.seekTo((p.currentPosition + side * step).coerceIn(0, dur))
        val (show, hide) = if (side < 0) seekLeft to seekRight else seekRight to seekLeft
        hide.visibility = View.GONE
        show.text = if (side < 0) "◀◀\n−${tapTotal / 1000}s" else "▶▶\n+${tapTotal / 1000}s"
        show.visibility = View.VISIBLE
        handler.removeCallbacks(hideSeekHints)
        handler.postDelayed(hideSeekHints, 700)
    }

    private val hideSeekHints = Runnable {
        seekLeft.visibility = View.GONE
        seekRight.visibility = View.GONE
        tapTotal = 0
    }

    private fun endGesture() {
        val p = player
        if (drag == Drag.SEEK && p != null) {
            p.seekTo(dragTarget)
            hidePreview()
        } else if (drag != Drag.NONE) hideIndicatorSoon()
        drag = Drag.NONE
        if (holding) {
            holding = false
            holdHint.visibility = View.GONE
            PlayerHolder.applySpeed(prefs.speed)
        }
    }

    // ------------------------------------------------------------------ seek preview

    private fun setupTimeBarPreview() {
        val bar = playerView.findViewById<View>(androidx.media3.ui.R.id.exo_progress) ?: return
        timeBar = bar
        (bar as? TimeBar)?.addListener(object : TimeBar.OnScrubListener {
            override fun onScrubStart(timeBar: TimeBar, position: Long) {
                previewImage.setImageDrawable(null)
                onScrubMove(timeBar, position)
            }

            override fun onScrubMove(timeBar: TimeBar, position: Long) {
                val p = player ?: return
                val dur = p.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: return
                // Where the finger is on the bar, in root coordinates; the bubble goes above it.
                val barLoc = IntArray(2).also { bar.getLocationInWindow(it) }
                val rootLoc = IntArray(2).also { root.getLocationInWindow(it) }
                val left = barLoc[0] - rootLoc[0] + bar.paddingLeft
                val width = bar.width - bar.paddingLeft - bar.paddingRight
                val x = left + width * (position.toFloat() / dur)
                val top = (barLoc[1] - rootLoc[1]).toFloat()
                showPreview(position, "${formatTime(position)} / ${formatTime(dur)}", x, top - dp(8), above = true)
            }

            override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) = hidePreview()
        })
    }

    /**
     * Shows the preview bubble centred on [x]. With [above] its bottom edge sits at [y]
     * (over the time bar, clear of the finger), otherwise its top edge does.
     */
    private fun showPreview(position: Long, label: String, x: Float, y: Float, above: Boolean) {
        previewTime.text = label
        // Frame box follows the video's shape: 176dp wide for landscape, 120dp tall for portrait.
        val lp = previewImage.layoutParams
        if (videoW > 0 && videoH > 0 && videoH > videoW) {
            lp.height = dp(120); lp.width = (dp(120) * videoW / videoH)
        } else {
            lp.width = dp(176)
            lp.height = if (videoW > 0 && videoH > 0) (dp(176) * videoH / videoW).coerceAtMost(dp(132)) else dp(99)
        }
        previewImage.layoutParams = lp
        scrubPreview.visibility = View.VISIBLE
        scrubPreview.measure(View.MeasureSpec.UNSPECIFIED, View.MeasureSpec.UNSPECIFIED)
        val w = scrubPreview.measuredWidth
        val h = scrubPreview.measuredHeight
        val margin = dp(8)
        scrubPreview.translationX = (x - w / 2f).coerceIn(margin.toFloat(), (root.width - w - margin).toFloat().coerceAtLeast(margin.toFloat()))
        scrubPreview.translationY = (if (above) y - h else y).coerceAtLeast(margin.toFloat())
        framePreview.request(position)
    }

    private fun hidePreview() {
        framePreview.cancel()
        scrubPreview.visibility = View.GONE
    }

    private fun togglePlay() {
        val p = player ?: return
        if (p.playbackState == Player.STATE_ENDED) p.seekTo(0)
        p.playWhenReady = !p.playWhenReady
        showIndicator(if (p.playWhenReady) R.drawable.ic_play else R.drawable.ic_pause, "", -1f)
    }

    // ------------------------------------------------------------------ volume & brightness

    /** 0..1 = system volume, 1..2 = boost. */
    private fun volumeLevel(): Float {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        return audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max + PlayerHolder.boost
    }

    private fun setVolumeLevel(level: Float) {
        val maxLevel = if (prefs.volumeBoost && PlayerHolder.canBoost) 2f else 1f
        val l = level.coerceIn(0f, maxLevel)
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val vol = (minOf(l, 1f) * max).roundToInt()
        if (vol != audio.getStreamVolume(AudioManager.STREAM_MUSIC)) {
            runCatching { audio.setStreamVolume(AudioManager.STREAM_MUSIC, vol, 0) }
        }
        PlayerHolder.setBoost((l - 1f).coerceAtLeast(0f))
        val boost = PlayerHolder.boost
        val pct = if (boost > 0f) 100 + (boost * 100).roundToInt() else (vol * 100f / max.coerceAtLeast(1)).roundToInt()
        showIndicator(R.drawable.ic_volume, if (boost > 0f) "Boost $pct%" else "$pct%", l / maxLevel, autoHide = drag == Drag.NONE)
    }

    private fun brightness(): Float {
        val b = window.attributes.screenBrightness
        if (b >= 0f) return b
        return runCatching { Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f }
            .getOrDefault(0.5f)
    }

    private fun setBrightness(v: Float) {
        val b = v.coerceIn(0.01f, 1f)
        window.attributes = window.attributes.apply { screenBrightness = b }
        if (prefs.rememberBrightness) prefs.brightness = b
        showIndicator(R.drawable.ic_brightness, "${(b * 100).roundToInt()}%", b, autoHide = false)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val atMax = audio.getStreamVolume(AudioManager.STREAM_MUSIC) >= max
        val boost = PlayerHolder.boost
        when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> if (atMax && prefs.volumeBoost && PlayerHolder.canBoost) {
                setVolumeLevel(1f + boost + 0.1f); return true
            }
            KeyEvent.KEYCODE_VOLUME_DOWN -> if (boost > 0f) {
                setVolumeLevel(1f + boost - 0.1f); return true
            }
            KeyEvent.KEYCODE_DPAD_LEFT -> { doubleTapSeek(-1); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { doubleTapSeek(1); return true }
            KeyEvent.KEYCODE_SPACE -> { togglePlay(); return true }
        }
        return super.onKeyDown(keyCode, event)
    }

    // ------------------------------------------------------------------ indicator

    private fun showIndicator(icon: Int, text: String, fraction: Float, autoHide: Boolean = true) {
        if (icon != 0) { indicatorIcon.setImageResource(icon); indicatorIcon.visibility = View.VISIBLE }
        else indicatorIcon.visibility = View.GONE
        indicatorText.text = text
        indicatorText.visibility = if (text.isEmpty()) View.GONE else View.VISIBLE
        indicatorBar.visibility = if (fraction < 0f) View.GONE else View.VISIBLE
        indicatorBar.progress = (fraction.coerceIn(0f, 1f) * 1000).toInt()
        indicator.visibility = View.VISIBLE
        handler.removeCallbacks(hideIndicator)
        if (autoHide) handler.postDelayed(hideIndicator, 800)
    }

    private fun hideIndicatorSoon() {
        handler.removeCallbacks(hideIndicator)
        handler.postDelayed(hideIndicator, 500)
    }

    private val hideIndicator = Runnable { indicator.visibility = View.GONE }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    // ------------------------------------------------------------------ lock, resize, rotation

    /** Top bar and side buttons follow the player controls. */
    private fun syncOverlays(controlsVisible: Boolean) {
        val v = if (controlsVisible && !locked && !inPip) View.VISIBLE else View.GONE
        topBar.visibility = v
        sideLeft.visibility = v
        sideRight.visibility = v
    }

    private fun setLocked(lock: Boolean) {
        locked = lock
        if (lock) {
            playerView.hideController()
            playerView.useController = false
            topBar.visibility = View.GONE
            sideLeft.visibility = View.GONE
            sideRight.visibility = View.GONE
            Toast.makeText(this, R.string.locked_hint, Toast.LENGTH_SHORT).show()
            flashUnlock()
        } else {
            unlockButton.visibility = View.GONE
            playerView.useController = true
            playerView.showController()
        }
        updatePipParams()
    }

    private fun flashUnlock() {
        unlockButton.visibility = View.VISIBLE
        handler.removeCallbacks(hideUnlock)
        handler.postDelayed(hideUnlock, 2500)
    }

    private val hideUnlock = Runnable { if (locked) unlockButton.visibility = View.GONE }

    private fun cycleResize() = setResize((prefs.resizeMode + 1) % RESIZE_MODES.size)

    private fun setResize(mode: Int) {
        prefs.resizeMode = mode
        playerView.resizeMode = RESIZE_MODES[mode]
        showIndicator(R.drawable.ic_aspect, RESIZE_NAMES[mode], -1f)
    }

    private fun cycleRotation() {
        prefs.rotation = (prefs.rotation + 1) % ROTATION_NAMES.size
        applyRotation()
        showIndicator(R.drawable.ic_rotate, ROTATION_NAMES[prefs.rotation], -1f)
    }

    private fun applyRotation() {
        requestedOrientation = when (prefs.rotation) {
            ROT_VIDEO -> when {
                videoW == 0 || videoH == 0 -> requestedOrientation
                videoW > videoH -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                videoW < videoH -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                else -> ActivityInfo.SCREEN_ORIENTATION_FULL_USER
            }
            ROT_AUTO -> ActivityInfo.SCREEN_ORIENTATION_FULL_USER
            ROT_LANDSCAPE -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            else -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
    }

    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    // ------------------------------------------------------------------ picture in picture

    private fun pipSupported() =
        Build.VERSION.SDK_INT >= 26 && packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)

    private fun pipParams(): PictureInPictureParams? {
        if (Build.VERSION.SDK_INT < 26 || !pipSupported()) return null
        val b = PictureInPictureParams.Builder()
        if (videoW > 0 && videoH > 0) {
            val r = (videoW.toFloat() / videoH).coerceIn(1 / 2.39f, 2.39f)
            b.setAspectRatio(Rational((r * 1000).roundToInt(), 1000))
        }
        val playing = player?.isPlaying == true
        val action = RemoteAction(
            Icon.createWithResource(this, if (playing) R.drawable.ic_pause else R.drawable.ic_play),
            getString(R.string.play_pause), getString(R.string.play_pause),
            PendingIntent.getBroadcast(this, 0, Intent(ACTION_PIP_TOGGLE).setPackage(packageName),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        )
        b.setActions(listOf(action))
        if (Build.VERSION.SDK_INT >= 31) b.setAutoEnterEnabled(prefs.autoPip && !prefs.backgroundPlay && playing && !locked)
        return b.build()
    }

    private fun updatePipParams() {
        if (Build.VERSION.SDK_INT >= 26) pipParams()?.let { runCatching { setPictureInPictureParams(it) } }
    }

    private fun enterPip() {
        if (Build.VERSION.SDK_INT >= 26) pipParams()?.let { runCatching { enterPictureInPictureMode(it) } }
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        // Android 12+ enters automatically (setAutoEnterEnabled).
        if (Build.VERSION.SDK_INT in 26..30 && prefs.autoPip && !prefs.backgroundPlay && player?.isPlaying == true && !locked) enterPip()
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
        if (inPip) {
            playerView.hideController()
            playerView.useController = false
            topBar.visibility = View.GONE
            sideLeft.visibility = View.GONE
            sideRight.visibility = View.GONE
            indicator.visibility = View.GONE
        } else {
            playerView.useController = !locked
            // PiP window was closed (not expanded): stop and leave.
            if (lifecycle.currentState == Lifecycle.State.CREATED) {
                exiting = true
                PlayerHolder.release()
                finishAndRemoveTask()
            }
        }
    }

    private val pipReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val p = player ?: return
            p.playWhenReady = !p.playWhenReady
            updatePipParams()
        }
    }

    // ------------------------------------------------------------------ speed

    private fun setSpeed(raw: Float) {
        val s = (raw.coerceIn(MIN_SPEED, MAX_SPEED) * 20).roundToInt() / 20f
        prefs.speed = s
        if (player != null) PlayerHolder.applySpeed(s)
    }

    private fun showSpeedDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_speed, null)
        val value = view.findViewById<TextView>(R.id.speedValue)
        val slider = view.findViewById<Slider>(R.id.speedSlider)
        val presets = view.findViewById<ChipGroup>(R.id.presets)
        val pitch = view.findViewById<MaterialSwitch>(R.id.pitchSwitch)

        // Slider works in steps of 0.05x (5..80 => 0.25x..4x) to avoid float step issues.
        slider.setLabelFormatter { fmt(it / 20f) + "×" }
        fun show(s: Float) {
            value.text = fmt(s) + "×"
            val v = (s * 20).roundToInt().toFloat().coerceIn(slider.valueFrom, slider.valueTo)
            if (slider.value != v) slider.value = v
        }
        show(prefs.speed)

        slider.addOnChangeListener { _, v, fromUser -> if (fromUser) setSpeed(v / 20f) }
        view.findViewById<View>(R.id.minusButton).setOnClickListener { setSpeed(prefs.speed - 0.05f) }
        view.findViewById<View>(R.id.plusButton).setOnClickListener { setSpeed(prefs.speed + 0.05f) }
        for (s in PRESETS) {
            presets.addView(Chip(this).apply {
                text = fmt(s) + "×"
                setOnClickListener { setSpeed(s) }
            })
        }
        pitch.isChecked = prefs.keepPitch
        pitch.setOnCheckedChangeListener { _, checked ->
            prefs.keepPitch = checked
            setSpeed(prefs.speed)
        }

        speedListener = { show(it) }
        MaterialAlertDialogBuilder(this)
            .setView(view)
            .setPositiveButton(android.R.string.ok, null)
            .setOnDismissListener { speedListener = null; hideSystemBars() }
            .show()
            .immersive()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    /** Dialogs get their own window: keep the status and navigation bars hidden there too. */
    private fun android.app.Dialog.immersive() {
        window?.let { w ->
            WindowInsetsControllerCompat(w, w.decorView).apply {
                hide(WindowInsetsCompat.Type.systemBars())
                systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    companion object {
        const val EXTRA_GROUP = "group"
        private const val ACTION_PIP_TOGGLE = "dev.videoviewer.PIP_TOGGLE"

        const val MIN_SPEED = 0.25f
        const val MAX_SPEED = 4f
        val PRESETS = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f, 3.5f, 4f)

        private val RESIZE_MODES = intArrayOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
            AspectRatioFrameLayout.RESIZE_MODE_FILL,
        )
        private val RESIZE_NAMES = arrayOf("Fit", "Crop", "Stretch")

        private const val ROT_VIDEO = 0
        private const val ROT_AUTO = 1
        private const val ROT_LANDSCAPE = 2
        private val ROTATION_NAMES = arrayOf("Rotate to video", "Auto-rotate", "Landscape", "Portrait")

        /** 1.0, 1.25, 1.5, 4.0 */
        fun fmt(s: Float): String {
            val t = String.format(java.util.Locale.US, "%.2f", s).trimEnd('0')
            return if (t.endsWith('.')) t + "0" else t
        }
    }
}
