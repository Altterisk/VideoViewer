package dev.videoviewer

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import java.io.File

data class Video(
    val uri: Uri,
    val name: String,
    val folderId: String,
    val folder: String,
    val size: Long,
    val duration: Long,
    val dateAdded: Long,
    val width: Int = 0,
    val height: Int = 0,
    val path: String = "",
) {
    val key: String get() = keyOf(name, size)
}

data class Group(val id: String, val title: String, val folder: String, val videos: List<Video>)

fun keyOf(name: String, size: Long) = "$name|$size"

/** Videos on the device (MediaStore), grouped into series by file name. */
object Library {
    @Volatile var groups: List<Group> = emptyList()
        private set
    @Volatile var loaded = false
        private set
    @Volatile var videos: List<Video> = emptyList()
        private set

    const val SORT_NAME = 0
    const val SORT_NAME_DESC = 1
    const val SORT_NEWEST = 2
    const val SORT_OLDEST = 3
    const val SORT_SIZE = 4
    const val SORT_LENGTH = 5
    val SORT_NAMES = arrayOf("Name (A–Z)", "Name (Z–A)", "Newest first", "Oldest first", "Largest first", "Longest first")

    fun permissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
        else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }

    fun hasPermission(ctx: Context) = permissions().any {
        ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED
    }

    /** Full access (not just "selected videos" on Android 14+). */
    fun hasFullPermission(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, permissions()[0]) == PackageManager.PERMISSION_GRANTED

    @Synchronized
    fun load(ctx: Context): List<Group> {
        val prefs = Prefs(ctx)
        val hidden = prefs.hiddenFolders
        videos = if (hasPermission(ctx)) query(ctx).filter { it.folderId !in hidden } else emptyList()
        val built = if (prefs.groupMode == 1) buildFolderGroups(videos) else buildGroups(videos)
        groups = sortGroups(built, prefs.sortMode)
        loaded = true
        return groups
    }

    fun ensureLoaded(ctx: Context) { if (!loaded) load(ctx) }

    fun group(id: String) = groups.firstOrNull { it.id == id }

    fun groupOf(key: String) = groups.firstOrNull { g -> g.videos.any { it.key == key } }

    private fun query(ctx: Context): List<Video> {
        val collection = if (Build.VERSION.SDK_INT >= 29)
            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL)
        else MediaStore.Video.Media.EXTERNAL_CONTENT_URI
        val cols = arrayOf(
            MediaStore.Video.Media._ID,
            MediaStore.Video.Media.DISPLAY_NAME,
            MediaStore.Video.Media.BUCKET_ID,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
            MediaStore.Video.Media.SIZE,
            MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.DATE_ADDED,
            MediaStore.Video.Media.WIDTH,
            MediaStore.Video.Media.HEIGHT,
            if (Build.VERSION.SDK_INT >= 29) MediaStore.Video.Media.RELATIVE_PATH else MediaStore.Video.Media.DATA,
        )
        val out = ArrayList<Video>()
        runCatching {
            ctx.contentResolver.query(collection, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    out += Video(
                        uri = ContentUris.withAppendedId(collection, c.getLong(0)),
                        name = name,
                        folderId = c.getString(2) ?: "",
                        folder = c.getString(3) ?: "",
                        size = c.getLong(4),
                        duration = c.getLong(5),
                        dateAdded = c.getLong(6),
                        width = c.getInt(7),
                        height = c.getInt(8),
                        path = (c.getString(9) ?: "").let { if (Build.VERSION.SDK_INT >= 29) it else it.substringBeforeLast('/') },
                    )
                }
            }
        }
        return out
    }

    // ---------------- grouping by name ----------------

    private val TAGS = Regex(
        """(?i)\b(\d{3,4}[pi]|[248]k|uhd|hdr(10)?|dv|x26[45]|h\.?26[45]|hevc|avc|av1|xvid|divx|aac(2\.0|5\.1)?|ac3|e-?ac3|dts|flac|opus|mp3|ddp?5\.1|web(-?dl|-?rip)?|blu-?ray|bd(rip)?|br(rip)?|hdtv|hdrip|dvd(rip)?|10-?bit|8-?bit|remux|proper|repack|multi|dual[ .-]?audio|subbed|dubbed|raw)\b"""
    )
    private val BRACKETS = Regex("""\[[^\]]*\]|\([^)]*\)|\{[^}]*\}|【[^】]*】""")
    private val SEASON_EP = Regex("""(?i)\b(s\d{1,2})\s*[ex]\s*\d{1,4}""")
    private val EP_WORD = Regex("""(?i)\b(ep(isode)?|e|#|第)\s*\.?\s*\d{1,4}""")
    private val LAST_NUMBER = Regex("""\d+(?!.*\d)""")
    private val NON_WORD = Regex("""[^\p{L}\p{N}]+""")

    private data class Parsed(val key: String, val title: String, val startsWithNumber: Boolean)

    private fun parse(fileName: String): Parsed {
        var s = fileName.substringBeforeLast('.', fileName)
        s = BRACKETS.replace(s, " ")
        s = TAGS.replace(s, " ")
        s = s.replace('_', ' ').replace('.', ' ')
        val startsWithNumber = s.trimStart().firstOrNull()?.isDigit() == true
        val se = SEASON_EP.find(s)
        val ep = EP_WORD.findAll(s).lastOrNull()
        s = when {
            // "Show S01E05 Episode Title" -> "Show S01" (episode titles differ, so drop them)
            se != null -> s.substring(0, se.range.first) + se.groupValues[1]
            // "Show Ep 5 ..." -> "Show"
            ep != null -> s.substring(0, ep.range.first)
            // "Show - 05", "VID_20221220_134528" -> "Show -", "VID 20221220"
            else -> LAST_NUMBER.replace(s, " ")
        }
        val title = s.trim(' ', '-', '–', '—', '_', '~', ',', '+').replace(Regex("\\s+"), " ")
        val key = NON_WORD.replace(title.lowercase(), " ").trim()
        return Parsed(key, title, startsWithNumber)
    }

    private fun buildGroups(videos: List<Video>): List<Group> {
        val result = ArrayList<Group>()
        for ((folderId, inFolder) in videos.groupBy { it.folderId }) {
            val folder = inFolder.first().folder
            val parsed = inFolder.associateWith { parse(it.name) }
            val byKey = inFolder.groupBy { parsed.getValue(it).key }.toMutableMap()
            // Numbered lessons ("01 Intro", "02 Setup") and bare numbers ("01.mp4")
            // have no common name: collect those into one group named after the folder.
            val loose = ArrayList<Video>()
            for ((k, list) in byKey.entries.toList()) {
                if (k.isEmpty() || (list.size == 1 && parsed.getValue(list[0]).startsWithNumber)) {
                    loose += list
                    byKey.remove(k)
                }
            }
            if (loose.isNotEmpty()) {
                val existing = byKey[""].orEmpty()
                byKey[""] = existing + loose
            }
            for ((k, list) in byKey) {
                val sorted = list.sortedWith { a, b -> naturalCompare(a.name, b.name) }
                val title = if (k.isEmpty()) folder.ifEmpty { "Videos" }
                else if (sorted.size == 1) sorted[0].name.substringBeforeLast('.')
                else parsed.getValue(sorted[0]).title
                result += Group("$folderId/$k", title, folder, sorted)
            }
        }
        return result.sortedWith { a, b -> naturalCompare(a.title, b.title) }
    }

    private fun buildFolderGroups(videos: List<Video>): List<Group> =
        videos.groupBy { it.folderId }.map { (id, list) ->
            val sorted = list.sortedWith { a, b -> naturalCompare(a.name, b.name) }
            Group("folder:$id", sorted[0].folder.ifEmpty { "Videos" }, sorted[0].folder, sorted)
        }

    private fun sortGroups(groups: List<Group>, mode: Int): List<Group> = when (mode) {
        SORT_NAME_DESC -> groups.sortedWith { a, b -> naturalCompare(b.title, a.title) }
        SORT_NEWEST -> groups.sortedByDescending { g -> g.videos.maxOf { it.dateAdded } }
        SORT_OLDEST -> groups.sortedBy { g -> g.videos.minOf { it.dateAdded } }
        SORT_SIZE -> groups.sortedByDescending { g -> g.videos.sumOf { it.size } }
        SORT_LENGTH -> groups.sortedByDescending { g -> g.videos.sumOf { it.duration } }
        else -> groups.sortedWith { a, b -> naturalCompare(a.title, b.title) }
    }

    fun search(query: String): List<Video> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()
        return videos.filter { it.name.lowercase().contains(q) }.sortedWith { a, b -> naturalCompare(a.name, b.name) }
    }

    fun video(key: String) = videos.firstOrNull { it.key == key }

    /** Compares names so that "Ep 2" < "Ep 10". */
    fun naturalCompare(a: String, b: String): Int {
        var i = 0; var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]; val cb = b[j]
            if (ca.isDigit() && cb.isDigit()) {
                var ei = i; while (ei < a.length && a[ei].isDigit()) ei++
                var ej = j; while (ej < b.length && b[ej].isDigit()) ej++
                val na = a.substring(i, ei).trimStart('0'); val nb = b.substring(j, ej).trimStart('0')
                if (na.length != nb.length) return na.length - nb.length
                val c = na.compareTo(nb); if (c != 0) return c
                i = ei; j = ej
            } else {
                val c = ca.lowercaseChar().compareTo(cb.lowercaseChar())
                if (c != 0) return c
                i++; j++
            }
        }
        return (a.length - i) - (b.length - j)
    }

    // ---------------- single uri info ----------------

    data class Info(val name: String, val size: Long, val key: String = keyOf(name, size))

    fun isNetwork(uri: Uri) = uri.scheme in setOf("http", "https", "rtsp", "rtmp")

    fun describe(ctx: Context, uri: Uri): Info {
        if (uri.scheme == "file") {
            val f = File(uri.path ?: "")
            return Info(f.name, f.length())
        }
        if (isNetwork(uri)) {
            // Many streams end in "index.m3u8": key on the whole URL instead of the name.
            return Info(uri.lastPathSegment ?: uri.host ?: uri.toString(), -1, uri.toString())
        }
        return runCatching {
            ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use {
                if (it.moveToFirst()) Info(it.getString(0) ?: "", if (it.isNull(1)) -1 else it.getLong(1)) else null
            }
        }.getOrNull() ?: Info(uri.lastPathSegment ?: uri.toString(), -1)
    }
}
