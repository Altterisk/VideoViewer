package dev.videoviewer

import android.Manifest
import android.content.ContentUris
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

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
    /** Storage volume (MediaStore volume name, or the volume's root path before Android 10). */
    val volume: String = "",
    /** Folder inside the volume, like "Movies/Show"; "" for the volume's top level. */
    val dir: String = "",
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

    /** Playlists that aren't library groups: an opened folder tree, a set of picked files. */
    private val extra = ConcurrentHashMap<String, Group>()

    fun group(id: String): Group? = groups.firstOrNull { it.id == id } ?: extra[id] ?: folderList(id)

    /** "folder:<bucket id>" and "dir:<volume>|<dir>" playlists are built from the library on demand. */
    private fun folderList(id: String): Group? {
        val list = when {
            id.startsWith("folder:") -> id.removePrefix("folder:").let { f -> videos.filter { it.folderId == f } }
            id.startsWith("dir:") -> id.removePrefix("dir:").let { d -> videos.filter { "${it.volume}|${it.dir}" == d } }
            else -> return null
        }
        if (list.isEmpty()) return null
        val sorted = list.sortedWith { a, b -> naturalCompare(a.name, b.name) }
        return Group(id, sorted[0].folder.ifEmpty { "Videos" }, sorted[0].folder, sorted)
    }

    /** The other videos in the same folder as [v], in name order. */
    fun folderOf(v: Video) = group("folder:${v.folderId}")

    fun dirId(volume: String, dir: String) = "dir:$volume|$dir"

    /** Like [group], but can also re-read a folder tree (for example after the app was restarted). Not on the main thread. */
    fun resolve(ctx: Context, id: String): Group? {
        ensureLoaded(ctx)
        group(id)?.let { return it }
        if (id.startsWith("tree:")) return runCatching { loadTree(ctx, Uri.parse(id.removePrefix("tree:"))) }.getOrNull()
        return null
    }

    /** Drops a deleted video from the extra playlists. */
    fun forget(key: String) {
        for ((id, g) in extra) extra[id] = g.copy(videos = g.videos.filter { it.key != key })
    }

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
            if (Build.VERSION.SDK_INT >= 29) MediaStore.Video.Media.VOLUME_NAME else MediaStore.Video.Media.DATA,
        )
        val out = ArrayList<Video>()
        runCatching {
            ctx.contentResolver.query(collection, cols, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    val raw = c.getString(9) ?: ""
                    val volume: String
                    val dir: String
                    if (Build.VERSION.SDK_INT >= 29) {
                        volume = c.getString(10) ?: MediaStore.VOLUME_EXTERNAL_PRIMARY
                        dir = raw.trim('/')
                    } else {
                        val parent = raw.substringBeforeLast('/')
                        volume = VOLUME_ROOT.find(parent)?.value ?: "/"
                        dir = parent.removePrefix(volume).trim('/')
                    }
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
                        path = if (Build.VERSION.SDK_INT >= 29) raw else raw.substringBeforeLast('/'),
                        volume = volume,
                        dir = dir,
                    )
                }
            }
        }
        return out
    }

    private val VOLUME_ROOT = Regex("""^/storage/emulated/\d+|^/storage/[^/]+|^/mnt/media_rw/[^/]+""")
    private val volumeLabels = ConcurrentHashMap<String, String>()

    /** "Internal storage", "SD card" and so on, as the system names the volume. */
    fun volumeLabel(ctx: Context, volume: String): String = volumeLabels.getOrPut(volume) {
        val sm = ctx.getSystemService(StorageManager::class.java)
        val described = runCatching {
            when {
                Build.VERSION.SDK_INT >= 30 -> sm.storageVolumes.firstOrNull { it.mediaStoreVolumeName == volume }?.getDescription(ctx)
                Build.VERSION.SDK_INT < 29 -> sm.getStorageVolume(File(volume))?.getDescription(ctx)
                else -> null
            }
        }.getOrNull()
        described ?: if (isPrimaryVolume(volume)) "Internal storage" else "SD card"
    }

    fun isPrimaryVolume(volume: String) = volume == "external_primary" || volume.startsWith("/storage/emulated")

    /**
     * Asks the system to index these folders again, so videos copied in (or removed) since show up
     * without waiting for it. [dirs] are (volume, dir) pairs as in [Video]. Waits for the scan, at most
     * 10 s. Not on the main thread.
     */
    fun rescan(ctx: Context, dirs: Collection<Pair<String, String>>) {
        val paths = LinkedHashSet<String>()
        for ((vol, dir) in dirs) {
            val root = volumeRoot(ctx, vol) ?: continue
            val folder = if (dir.isEmpty()) root else File(root, dir)
            if (Build.VERSION.SDK_INT >= 29) {
                // Android 10+ scans a folder with everything under it: never the whole volume.
                if (dir.isNotEmpty()) paths += folder.path
            } else {
                // The older scanner does not look inside a folder: give it the files, and the ones it
                // knows about there so deleted files are dropped.
                folder.listFiles()?.filter { it.isFile && isVideoFile(it.name, "") }?.forEach { paths += it.path }
                videos.filter { it.volume == vol && it.dir == dir }.forEach { paths += File(folder, it.name).path }
            }
        }
        if (paths.isEmpty()) return
        val done = CountDownLatch(paths.size)
        runCatching {
            MediaScannerConnection.scanFile(ctx.applicationContext, paths.toTypedArray(), null) { _, _ -> done.countDown() }
            done.await(10, TimeUnit.SECONDS)
        }
    }

    /** Where a volume is mounted, or null if that can't be told (an SD card on Android 10). */
    private fun volumeRoot(ctx: Context, volume: String): File? = when {
        Build.VERSION.SDK_INT < 29 -> File(volume)
        Build.VERSION.SDK_INT >= 30 -> runCatching {
            ctx.getSystemService(StorageManager::class.java).storageVolumes.firstOrNull { it.mediaStoreVolumeName == volume }?.directory
        }.getOrNull()
        isPrimaryVolume(volume) -> @Suppress("DEPRECATION") Environment.getExternalStorageDirectory()
        else -> null
    }

    // ---------------- folders and files from the system picker ----------------

    private val VIDEO_EXT = setOf("mp4", "m4v", "mkv", "webm", "avi", "mov", "3gp", "3g2", "ts", "m2ts", "mts",
        "flv", "wmv", "asf", "mpg", "mpeg", "vob", "ogv", "divx", "rmvb", "f4v")

    private fun isVideoFile(name: String, mime: String) =
        mime.startsWith("video/") || name.substringAfterLast('.', "").lowercase() in VIDEO_EXT

    /**
     * Every video in a folder the user opened with the system folder picker (subfolders
     * included), in name order. Files that are also in the library are taken from it, so
     * they share thumbnails, length and progress. Not on the main thread.
     */
    fun loadTree(ctx: Context, tree: Uri): Group {
        ensureLoaded(ctx)
        val resolver = ctx.contentResolver
        val rootId = DocumentsContract.getTreeDocumentId(tree)
        val title = runCatching {
            resolver.query(DocumentsContract.buildDocumentUriUsingTree(tree, rootId),
                arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            }
        }.getOrNull() ?: rootId.substringAfterLast(':').substringAfterLast('/').ifEmpty { "Folder" }
        val cols = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )
        val found = ArrayList<Pair<String, Video>>()
        fun walk(docId: String, rel: String, depth: Int) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId)
            resolver.query(children, cols, null, null, null)?.use { c ->
                while (c.moveToNext() && found.size < 5000) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    if (name.startsWith(".")) continue
                    val mime = c.getString(2) ?: ""
                    val relName = if (rel.isEmpty()) name else "$rel/$name"
                    if (mime == DocumentsContract.Document.MIME_TYPE_DIR) {
                        if (depth < 4) walk(id, relName, depth + 1)
                        continue
                    }
                    if (!isVideoFile(name, mime)) continue
                    val size = if (c.isNull(3)) -1L else c.getLong(3)
                    val where = if (rel.isEmpty()) title else "$title/$rel"
                    found += relName to (video(keyOf(name, size)) ?: Video(
                        uri = DocumentsContract.buildDocumentUriUsingTree(tree, id),
                        name = name,
                        folderId = "",
                        folder = where,
                        size = size,
                        duration = 0,
                        dateAdded = if (c.isNull(4)) 0 else c.getLong(4) / 1000,
                        path = where,
                    ))
                }
            }
        }
        walk(rootId, "", 0)
        val sorted = found.sortedWith { a, b -> naturalCompare(a.first, b.first) }.map { it.second }
        return Group("tree:$tree", title, title, sorted).also { extra[it.id] = it }
    }

    /** A playlist of files picked in the system file picker, in name order. Not on the main thread. */
    fun picked(ctx: Context, uris: List<Uri>): Group {
        ensureLoaded(ctx)
        val list = uris.map { uri ->
            val info = describe(ctx, uri)
            video(info.key) ?: Video(uri, info.name, "", "", info.size, 0, 0)
        }.distinctBy { it.key }.sortedWith { a, b -> naturalCompare(a.name, b.name) }
        return Group("picked", "Picked videos", "", list).also { extra[it.id] = it }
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
