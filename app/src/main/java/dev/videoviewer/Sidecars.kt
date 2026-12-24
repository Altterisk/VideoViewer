package dev.videoviewer

import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import java.io.File

/**
 * Subtitle files next to a video with the same name: "Show.vtt" or "Show.en.srt" for "Show.mkv".
 * Found for videos from an opened folder, from the library and from plain file paths; a video
 * opened from another app comes alone, without its folder, so nothing is found for it.
 */
object Sidecars {
    data class Sub(val uri: Uri, val name: String, val label: String)

    private val EXT = setOf("srt", "vtt", "ass", "ssa", "ttml", "dfxp")

    /** Lists each folder once per playlist: [cache] is keyed by folder. */
    fun find(ctx: Context, video: Uri, videoName: String, cache: MutableMap<String, List<Pair<String, Uri>>>): List<Sub> {
        val base = videoName.substringBeforeLast('.').lowercase()
        if (base.isEmpty()) return emptyList()
        val siblings = runCatching { siblings(ctx, video, cache) }.getOrNull() ?: return emptyList()
        return siblings.mapNotNull { (name, uri) ->
            val ext = name.substringAfterLast('.', "").lowercase()
            if (ext !in EXT) return@mapNotNull null
            val stem = name.substringBeforeLast('.').lowercase()
            val tag = when {
                stem == base -> ""
                stem.startsWith("$base.") -> name.substringBeforeLast('.').substring(base.length + 1)
                else -> return@mapNotNull null
            }
            Sub(uri, name, tag.ifEmpty { ext.uppercase() })
        }.sortedBy { it.label.length }
    }

    private fun siblings(ctx: Context, video: Uri, cache: MutableMap<String, List<Pair<String, Uri>>>): List<Pair<String, Uri>>? {
        when {
            video.scheme == "file" -> {
                val dir = File(video.path ?: return null).parentFile ?: return null
                return cache.getOrPut("file:${dir.path}") {
                    dir.listFiles()?.filter { it.isFile && it.canRead() }?.map { it.name to Uri.fromFile(it) } ?: emptyList()
                }
            }
            video.scheme == "content" && DocumentsContract.isTreeUri(video) -> {
                // A file inside a folder opened with the system picker: list its parent within the same grant.
                val treeId = DocumentsContract.getTreeDocumentId(video)
                val docId = DocumentsContract.getDocumentId(video)
                val parent = docId.substringBeforeLast('/', "")
                if (parent.isEmpty() || !parent.startsWith(treeId.substringBefore('/'))) return null
                val tree = DocumentsContract.buildTreeDocumentUri(video.authority, treeId)
                return cache.getOrPut("tree:${video.authority}|$parent") {
                    val out = ArrayList<Pair<String, Uri>>()
                    ctx.contentResolver.query(DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent),
                        arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                        null, null, null)?.use { c ->
                        while (c.moveToNext()) {
                            val id = c.getString(0) ?: continue
                            val name = c.getString(1) ?: continue
                            out += name to DocumentsContract.buildDocumentUriUsingTree(tree, id)
                        }
                    }
                    out
                }
            }
            video.authority == MediaStore.AUTHORITY && Build.VERSION.SDK_INT >= 29 -> {
                // Library video: other files in its folder, if the system lets this app read them.
                val (volume, rel) = ctx.contentResolver.query(video,
                    arrayOf(MediaStore.MediaColumns.VOLUME_NAME, MediaStore.MediaColumns.RELATIVE_PATH), null, null, null)?.use {
                    if (it.moveToFirst()) (it.getString(0) ?: return null) to (it.getString(1) ?: return null) else null
                } ?: return null
                return cache.getOrPut("media:$volume|$rel") {
                    val files = MediaStore.Files.getContentUri(volume)
                    val out = ArrayList<Pair<String, Uri>>()
                    ctx.contentResolver.query(files, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                        "${MediaStore.MediaColumns.RELATIVE_PATH} = ?", arrayOf(rel), null)?.use { c ->
                        while (c.moveToNext()) {
                            val name = c.getString(1) ?: continue
                            out += name to android.content.ContentUris.withAppendedId(files, c.getLong(0))
                        }
                    }
                    // Only keep what can actually be opened, or the player would stop on the subtitle.
                    out.filter { (name, uri) ->
                        name.substringAfterLast('.', "").lowercase() in EXT &&
                            runCatching { ctx.contentResolver.openFileDescriptor(uri, "r")?.close(); true }.getOrDefault(false)
                    }
                }
            }
            else -> return null
        }
    }
}
