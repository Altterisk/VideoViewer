package dev.videoviewer

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import java.util.concurrent.Executors

/**
 * Opens videos: browse storage → folders → videos (from the library, with thumbnails and
 * progress), pick files or a whole folder with the system picker, or open a network stream.
 */
class BrowseActivity : ListActivity() {
    private val adapter = VideoAdapter()
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var list: RecyclerView
    private lateinit var playButton: View
    private lateinit var swipe: SwipeRefreshLayout

    /** null = the start screen. */
    private var volume: String? = null
    private var dir = ""
    private val scroll = HashMap<String, Int>()   // keeps the place in a folder you went back to

    private val pickFiles = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isEmpty()) return@registerForActivityResult
        for (u in uris) keepAccess(u)
        if (uris.size == 1) { openPlayer(uris[0]); return@registerForActivityResult }
        io.execute {
            val g = Library.picked(this, uris)
            runOnUiThread { if (!isDestroyed && g.videos.isNotEmpty()) openPlayer(g.videos[0].uri, g.id) }
        }
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { tree ->
        if (tree == null) return@registerForActivityResult
        keepAccess(tree)
        openTree(tree)
    }

    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { reload() }

    private val up = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = goUp()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_browse)
        findViewById<View>(R.id.root).padForSystemBars()
        list = findViewById(R.id.list)
        list.layoutManager = LinearLayoutManager(this)
        list.itemAnimator = null
        list.adapter = adapter
        playButton = findViewById(R.id.playButton)
        swipe = findViewById(R.id.swipe)
        swipe.onPull { pullRefresh() }
        findViewById<View>(R.id.backButton).setOnClickListener { if (volume == null) finish() else goUp() }
        onBackPressedDispatcher.addCallback(this, up)
        savedInstanceState?.let {
            volume = it.getString("volume")
            dir = it.getString("dir") ?: ""
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("volume", volume)
        outState.putString("dir", dir)
    }

    override fun onResume() {
        super.onResume()
        render()
        reload()
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }

    override fun refresh() = render()

    private fun reload() {
        io.execute {
            Library.load(this)
            runOnUiThread { if (!isDestroyed) render() }
        }
    }

    /** Pulled down: has the system look at the folder on screen again (new or removed videos), then reloads. */
    private fun pullRefresh() {
        val vol = volume ?: singleVolume()
        val d = if (volume == null) "" else dir
        io.execute {
            if (vol != null && Library.hasPermission(this)) Library.rescan(this, listOf(vol to d))
            Library.load(this)
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                swipe.isRefreshing = false
                render()
            }
        }
    }

    private fun keepAccess(uri: Uri) {
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
    }

    // ------------------------------------------------------------------ navigation

    private val videos get() = Library.videos

    private fun volumes(): List<String> = videos.map { it.volume }.distinct()
        .sortedWith(compareBy<String> { !Library.isPrimaryVolume(it) }.thenBy { Library.volumeLabel(this, it) })

    /** With a single storage volume its folders are shown on the start screen. */
    private fun singleVolume(): String? = volumes().singleOrNull()

    private fun place() = "${volume}|$dir"

    private fun go(vol: String?, d: String) {
        scroll[place()] = (list.layoutManager as LinearLayoutManager).findFirstVisibleItemPosition()
        volume = vol
        dir = d
        render()
        (list.layoutManager as LinearLayoutManager).scrollToPositionWithOffset(scroll[place()] ?: 0, 0)
    }

    private fun goUp() {
        val vol = volume ?: return finish()
        when {
            dir.contains('/') -> go(vol, dir.substringBeforeLast('/'))
            dir.isNotEmpty() && singleVolume() != vol -> go(vol, "")
            else -> go(null, "")
        }
    }

    // ------------------------------------------------------------------ list

    private fun render() {
        val single = singleVolume()
        // Folder went away (deleted, hidden, card removed): back to the start.
        if (volume != null && Library.loaded && videos.none { it.volume == volume && (dir.isEmpty() || it.dir == dir || it.dir.startsWith("$dir/")) }) {
            volume = null; dir = ""
        }
        val vol = volume
        up.isEnabled = vol != null
        val rows = ArrayList<Row>()
        val title = findViewById<TextView>(R.id.headerTitle)
        val path = findViewById<TextView>(R.id.headerPath)

        if (vol == null) {
            title.setText(R.string.browse)
            path.visibility = View.GONE
            playButton.visibility = View.GONE
            rows += Row.Nav(R.drawable.ic_video_library, getString(R.string.pick_files), getString(R.string.pick_files_hint),
                { pickFiles.launch(arrayOf("video/*")) })
            rows += Row.Nav(R.drawable.ic_create_folder, getString(R.string.open_folder), getString(R.string.open_folder_hint),
                { runCatching { pickFolder.launch(null) }.onFailure { Toast.makeText(this, R.string.cannot_open, Toast.LENGTH_SHORT).show() } })
            rows += Row.Nav(R.drawable.ic_link, getString(R.string.network_stream), getString(R.string.network_stream_hint),
                { showNetworkDialog() })

            val saved = prefs.savedFolders()
            if (saved.isNotEmpty()) {
                rows += Row.Header(getString(R.string.opened_folders))
                for ((uri, name) in saved) {
                    rows += Row.Nav(R.drawable.ic_folder, name.ifEmpty { uri.lastPathSegment ?: "Folder" }, getString(R.string.opened_folder_hint),
                        { openTree(uri) }, { confirmRemoveFolder(uri, name) })
                }
            }

            if (!Library.hasPermission(this)) {
                rows += Row.Header(getString(R.string.storage))
                rows += Row.Action(getString(R.string.allow_access), getString(R.string.allow)) { permission.launch(Library.permissions()) }
            } else if (single != null) {
                rows += Row.Header(Library.volumeLabel(this, single))
                addFolder(rows, single, "")
            } else if (Library.loaded) {
                rows += Row.Header(getString(R.string.storage))
                for (v in volumes()) {
                    val n = videos.count { it.volume == v }
                    rows += Row.Nav(if (Library.isPrimaryVolume(v)) R.drawable.ic_phone else R.drawable.ic_sd,
                        Library.volumeLabel(this, v), resources.getQuantityString(R.plurals.n_videos, n, n), { go(v, "") })
                }
            }
        } else {
            val label = Library.volumeLabel(this, vol)
            title.text = if (dir.isEmpty()) label else dir.substringAfterLast('/')
            path.visibility = if (dir.isEmpty()) View.GONE else View.VISIBLE
            path.text = (listOf(label) + dir.split('/').dropLast(1)).joinToString(" › ")
            addFolder(rows, vol, dir)
            val here = Library.group(Library.dirId(vol, dir))
            playButton.visibility = if (here != null) View.VISIBLE else View.GONE
            playButton.setOnClickListener { here?.let { playFrom(it) } }
        }
        adapter.rows = rows
    }

    /** Subfolders, then the videos directly in [d]. */
    private fun addFolder(rows: ArrayList<Row>, vol: String, d: String) {
        val inVolume = videos.filter { it.volume == vol }
        val prefix = if (d.isEmpty()) "" else "$d/"
        val sub = inVolume.filter { it.dir.startsWith(prefix) && it.dir.length > prefix.length }
            .groupBy { it.dir.substring(prefix.length).substringBefore('/') }
        val files = inVolume.filter { it.dir == d }.sortedWith { a, b -> Library.naturalCompare(a.name, b.name) }

        if (sub.isNotEmpty() && files.isNotEmpty()) rows += Row.Header(getString(R.string.folders))
        for ((name, inside) in sub.entries.sortedWith { a, b -> Library.naturalCompare(a.key, b.key) }) {
            val ordered = inside.sortedWith { a, b -> Library.naturalCompare(a.dir + "/" + a.name, b.dir + "/" + b.name) }
            val watched = inside.count { prefs.progress(it.key)?.watched == true }
            val next = ordered.firstOrNull { prefs.progress(it.key)?.watched != true } ?: ordered[0]
            rows += Row.Entry(
                title = name,
                subtitle = resources.getQuantityString(R.plurals.n_videos, inside.size, inside.size) +
                    if (watched > 0) " · " + getString(R.string.watched_count, watched, inside.size) else "",
                thumb = next.uri,
                badge = "${inside.size}",
                progress = 0f,
                watched = watched == inside.size,
                isGroup = true,
                onClick = { go(vol, prefix + name) },
            )
        }
        if (files.isNotEmpty()) {
            if (sub.isNotEmpty()) rows += Row.Header(resources.getQuantityString(R.plurals.n_videos, files.size, files.size))
            val id = Library.dirId(vol, d)
            for (v in files) rows += videoRow(v, prefs, id, onLongClick = { showVideoActions(v) })
        }
        if (sub.isEmpty() && files.isEmpty() && Library.loaded) rows += Row.Header(getString(R.string.no_videos_here))
    }

    // ------------------------------------------------------------------ actions

    /** Plays the group from its first unwatched video (resuming it), or from the start when all are watched. */
    private fun playFrom(g: Group) {
        val v = g.videos.firstOrNull { prefs.progress(it.key)?.watched != true } ?: g.videos[0]
        openPlayer(v.uri, g.id)
    }

    private fun openTree(tree: Uri) {
        Toast.makeText(this, R.string.loading, Toast.LENGTH_SHORT).show()
        io.execute {
            val g = runCatching { Library.loadTree(this, tree) }.getOrNull()
            runOnUiThread {
                if (isDestroyed) return@runOnUiThread
                when {
                    g == null -> {
                        Toast.makeText(this, R.string.folder_unavailable, Toast.LENGTH_LONG).show()
                        prefs.removeFolder(tree)
                        render()
                    }
                    g.videos.isEmpty() -> Toast.makeText(this, R.string.no_videos_here, Toast.LENGTH_SHORT).show()
                    else -> {
                        prefs.saveFolder(tree, g.title)
                        startActivity(Intent(this, GroupActivity::class.java).putExtra(GroupActivity.EXTRA_GROUP, g.id))
                    }
                }
            }
        }
    }

    private fun confirmRemoveFolder(uri: Uri, name: String) {
        MaterialAlertDialogBuilder(this)
            .setTitle(name)
            .setMessage(R.string.remove_folder)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.remove) { _, _ ->
                prefs.removeFolder(uri)
                runCatching { contentResolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                render()
            }
            .show()
    }
}
