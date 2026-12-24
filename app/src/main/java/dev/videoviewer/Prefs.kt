package dev.videoviewer

import android.content.Context
import android.net.Uri
import androidx.preference.PreferenceManager
import org.json.JSONArray
import org.json.JSONObject

data class Progress(val position: Long, val duration: Long, val watched: Boolean, val time: Long) {
    val fraction: Float get() = if (watched) 1f else if (duration > 0) position.toFloat() / duration else 0f
}

data class Recent(val uri: Uri, val key: String, val name: String)

/** Settings (shared with the Settings screen) plus per-video progress and the recent list. */
class Prefs(context: Context) {
    private val sp = PreferenceManager.getDefaultSharedPreferences(context)
    private val progress = context.getSharedPreferences("progress", Context.MODE_PRIVATE)

    init {
        PreferenceManager.setDefaultValues(context, R.xml.settings, false)
    }

    // ---- settings ----
    val skipMs: Long get() = (sp.getString("skip_seconds", "10")?.toLongOrNull() ?: 10L) * 1000
    val doubleTapCenter: Boolean get() = sp.getBoolean("double_tap_center", true)
    val holdSpeed: Float get() = sp.getString("hold_speed", "2")?.toFloatOrNull() ?: 2f
    val gestureVolume: Boolean get() = sp.getBoolean("gesture_volume", true)
    val volumeBoost: Boolean get() = sp.getBoolean("volume_boost", true)
    val gestureBrightness: Boolean get() = sp.getBoolean("gesture_brightness", true)
    val gestureSeek: Boolean get() = sp.getBoolean("gesture_seek", true)
    val resume: Boolean get() = sp.getBoolean("resume", true)
    val autoplayNext: Boolean get() = sp.getBoolean("autoplay_next", true)
    val autoPip: Boolean get() = sp.getBoolean("auto_pip", true)
    val longPressVibrate: Boolean get() = sp.getBoolean("long_press_vibrate", true)
    val showStatus: Boolean get() = sp.getBoolean("show_status", true)
    val rememberBrightness: Boolean get() = sp.getBoolean("remember_brightness", false)

    // ---- subtitle style (set in the player's subtitle settings; the old Settings values are the defaults) ----
    var subScale: Float
        get() = sp.getFloat("sub_scale", sp.getString("subtitle_size", "1.0")?.toFloatOrNull() ?: 1f)
        set(v) = sp.edit().putFloat("sub_scale", v).apply()
    /** Background box opacity, 0..100. */
    var subBackground: Int
        get() = sp.getInt("sub_bg_opacity", if (sp.getBoolean("subtitle_background", false)) 60 else 0)
        set(v) = sp.edit().putInt("sub_bg_opacity", v).apply()
    /** Index into the text colors of the subtitle settings. */
    var subColor: Int
        get() = sp.getInt("sub_color", 0)
        set(v) = sp.edit().putInt("sub_color", v).apply()
    /** Index into the edge styles of the subtitle settings. */
    var subEdge: Int
        get() = sp.getInt("sub_edge", 0)
        set(v) = sp.edit().putInt("sub_edge", v).apply()
    var subBold: Boolean
        get() = sp.getBoolean("sub_bold", false)
        set(v) = sp.edit().putBoolean("sub_bold", v).apply()
    /** Height above the bottom of the video, in percent of its height. */
    var subPosition: Int
        get() = sp.getInt("sub_position", 8)
        set(v) = sp.edit().putInt("sub_position", v).apply()
    /** Colors, fonts and positions written in the subtitle file (.ass). */
    var subFileStyles: Boolean
        get() = sp.getBoolean("sub_file_styles", true)
        set(v) = sp.edit().putBoolean("sub_file_styles", v).apply()

    fun resetSubtitleStyle() {
        sp.edit().remove("sub_scale").remove("sub_bg_opacity").remove("sub_color").remove("sub_edge").remove("sub_bold")
            .remove("sub_position").remove("sub_file_styles").remove("subtitle_size").remove("subtitle_background").apply()
    }

    // ---- updates, change log, crash logs ----
    val autoUpdateCheck: Boolean get() = sp.getBoolean("check_updates", true)

    var lastUpdateCheck: Long
        get() = sp.getLong("last_update_check", 0L)
        set(v) = sp.edit().putLong("last_update_check", v).apply()

    /** A version the user chose to skip in the automatic update prompt. */
    var skippedVersion: String?
        get() = sp.getString("skipped_version", null)
        set(v) = sp.edit().putString("skipped_version", v).apply()

    /** The version that last ran, to show what's new once after an update. */
    var lastVersion: String?
        get() = sp.getString("last_version", null)
        set(v) = sp.edit().putString("last_version", v).apply()

    var lastSeenCrash: Long
        get() = sp.getLong("last_seen_crash", 0L)
        set(v) = sp.edit().putLong("last_seen_crash", v).apply()

    var backgroundPlay: Boolean
        get() = sp.getBoolean("background_play", false)
        set(v) = sp.edit().putBoolean("background_play", v).apply()

    var brightness: Float
        get() = sp.getFloat("brightness_value", -1f)
        set(v) = sp.edit().putFloat("brightness_value", v).apply()

    /** Equalizer preset index, -1 = off. */
    var eqPreset: Int
        get() = sp.getInt("eq_preset", -1)
        set(v) = sp.edit().putInt("eq_preset", v).apply()

    /** 0..1000 */
    var bassStrength: Int
        get() = sp.getInt("bass_strength", 0)
        set(v) = sp.edit().putInt("bass_strength", v).apply()

    /** 0..1000 */
    var virtualizerStrength: Int
        get() = sp.getInt("virtualizer_strength", 0)
        set(v) = sp.edit().putInt("virtualizer_strength", v).apply()

    /** Library sort: see Library.SORT_* */
    var sortMode: Int
        get() = sp.getInt("sort_mode", 0)
        set(v) = sp.edit().putInt("sort_mode", v).apply()

    /** Library grouping: 0 = by series name, 1 = by folder. */
    var groupMode: Int
        get() = sp.getInt("group_mode", 0)
        set(v) = sp.edit().putInt("group_mode", v).apply()

    var hiddenFolders: Set<String>
        get() = sp.getStringSet("hidden_folders", emptySet()) ?: emptySet()
        set(v) = sp.edit().putStringSet("hidden_folders", v).apply()

    /** External subtitle file chosen for a video: uri and file name. */
    fun subtitle(key: String): Pair<Uri, String>? {
        val v = progress.getString("sub:$key", null) ?: return null
        val i = v.indexOf('\n')
        return if (i < 0) null else Uri.parse(v.substring(0, i)) to v.substring(i + 1)
    }

    /** Subtitle timing for a video in milliseconds; positive shows them later. */
    fun subtitleDelay(key: String): Long = progress.getLong("subdelay:$key", 0L)

    fun setSubtitleDelay(key: String, ms: Long) {
        progress.edit().apply { if (ms == 0L) remove("subdelay:$key") else putLong("subdelay:$key", ms) }.apply()
    }

    fun setSubtitle(key: String, uri: Uri, name: String) {
        progress.edit().putString("sub:$key", "$uri\n$name").apply()
    }

    var keepPitch: Boolean
        get() = sp.getBoolean("keep_pitch", true)
        set(v) = sp.edit().putBoolean("keep_pitch", v).apply()

    var speed: Float
        get() = sp.getFloat("speed", 1f)
        set(v) = sp.edit().putFloat("speed", v).apply()

    var lastFastSpeed: Float
        get() = sp.getFloat("last_fast", 2f)
        set(v) = sp.edit().putFloat("last_fast", v).apply()

    var resizeMode: Int
        get() = sp.getInt("resize_mode", 0)
        set(v) = sp.edit().putInt("resize_mode", v).apply()

    var rotation: Int
        get() = sp.getInt("rotation", 0)
        set(v) = sp.edit().putInt("rotation", v).apply()

    // ---- progress, keyed by "file name|size" so it survives different ways of opening a file ----
    fun progress(key: String): Progress? {
        val v = progress.getString(key, null) ?: return null
        if (!v.contains('|')) return null
        val p = v.split('|')
        return runCatching { Progress(p[0].toLong(), p[1].toLong(), p[2] == "1", p[3].toLong()) }.getOrNull()
    }

    fun saveProgress(key: String, position: Long, duration: Long) {
        if (duration <= 0 && position <= 0) return
        val old = progress(key)
        val dur = if (duration > 0) duration else old?.duration ?: 0L
        val margin = (dur / 20).coerceIn(1000L, 10_000L)
        val watched = dur > 0 && position >= dur - margin
        put(key, if (watched) 0L else position, dur, watched || (old?.watched == true && position < 3000))
    }

    fun markWatched(key: String, duration: Long) {
        put(key, 0L, if (duration > 0) duration else progress(key)?.duration ?: 0L, true)
    }

    private fun put(key: String, pos: Long, dur: Long, watched: Boolean) {
        progress.edit().putString(key, "$pos|$dur|${if (watched) 1 else 0}|${System.currentTimeMillis()}").apply()
    }

    /** Where to resume, or 0. */
    fun resumePosition(key: String): Long {
        if (!resume) return 0L
        val p = progress(key) ?: return 0L
        return if (!p.watched && p.position > 3000) p.position else 0L
    }

    // ---- recents ----
    fun recents(): List<Recent> {
        val arr = JSONArray(sp.getString("recents", "[]"))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            Recent(Uri.parse(o.getString("u")), o.getString("k"), o.optString("n"))
        }
    }

    fun addRecent(uri: Uri, key: String, name: String) {
        val list = listOf(Recent(uri, key, name)) + recents().filter { it.key != key }
        val arr = JSONArray()
        list.take(MAX_RECENTS).forEach { arr.put(JSONObject().put("u", it.uri.toString()).put("k", it.key).put("n", it.name)) }
        sp.edit().putString("recents", arr.toString()).apply()
    }

    fun removeRecent(key: String) {
        val arr = JSONArray()
        recents().filter { it.key != key }
            .forEach { arr.put(JSONObject().put("u", it.uri.toString()).put("k", it.key).put("n", it.name)) }
        sp.edit().putString("recents", arr.toString()).apply()
    }

    // ---- folders opened with the system folder picker ----
    fun savedFolders(): List<Pair<Uri, String>> {
        val arr = JSONArray(sp.getString("saved_folders", "[]"))
        return (0 until arr.length()).map { arr.getJSONObject(it).let { o -> Uri.parse(o.getString("u")) to o.optString("n") } }
    }

    fun saveFolder(uri: Uri, name: String) = writeFolders(listOf(uri to name) + savedFolders().filter { it.first != uri })

    fun removeFolder(uri: Uri) = writeFolders(savedFolders().filter { it.first != uri })

    private fun writeFolders(list: List<Pair<Uri, String>>) {
        val arr = JSONArray()
        list.take(20).forEach { arr.put(JSONObject().put("u", it.first.toString()).put("n", it.second)) }
        sp.edit().putString("saved_folders", arr.toString()).apply()
    }

    companion object {
        const val MAX_RECENTS = 30
    }
}
