package dev.videoviewer

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.widget.PopupMenu
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import java.util.concurrent.Executors

class MainActivity : ListActivity() {
    private val adapter = VideoAdapter()
    private val io = Executors.newSingleThreadExecutor()
    private lateinit var searchBar: View
    private lateinit var searchInput: EditText
    private var query = ""

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            // Keep access after restart so it can be reopened from Continue watching.
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            openPlayer(uri)
        }
    }

    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        reload()
    }

    private val closeSearch = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = setSearch(false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        findViewById<View>(R.id.root).padForSystemBars()
        findViewById<RecyclerView>(R.id.list).apply {
            layoutManager = LinearLayoutManager(this@MainActivity)
            itemAnimator = null   // whole-list updates: animations left stale rows drawn
            adapter = this@MainActivity.adapter
        }
        searchBar = findViewById(R.id.searchBar)
        searchInput = findViewById(R.id.searchInput)
        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) { query = s?.toString() ?: ""; render() }
        })
        findViewById<View>(R.id.searchButton).setOnClickListener { setSearch(true) }
        findViewById<View>(R.id.searchClose).setOnClickListener { setSearch(false) }
        findViewById<View>(R.id.openButton).setOnClickListener { picker.launch(arrayOf("video/*")) }
        findViewById<View>(R.id.moreButton).setOnClickListener { showMenu(it) }
        onBackPressedDispatcher.addCallback(this, closeSearch)
        if (!Library.hasPermission(this) && savedInstanceState == null) permission.launch(Library.permissions())
    }

    override fun onResume() {
        super.onResume()
        render()   // quick render from the cached library, then refresh
        reload()
    }

    override fun refresh() = render()

    private fun reload() {
        io.execute {
            Library.load(this)
            runOnUiThread { if (!isDestroyed) render() }
        }
    }

    private fun setSearch(on: Boolean) {
        searchBar.visibility = if (on) View.VISIBLE else View.GONE
        closeSearch.isEnabled = on
        val imm = getSystemService(InputMethodManager::class.java)
        if (on) {
            searchInput.requestFocus()
            imm.showSoftInput(searchInput, 0)
        } else {
            searchInput.setText("")
            imm.hideSoftInputFromWindow(searchInput.windowToken, 0)
        }
    }

    private fun showMenu(anchor: View) {
        PopupMenu(this, anchor).apply {
            menu.add(0, 1, 0, R.string.network_stream)
            menu.add(0, 2, 1, getString(R.string.sort_by) + ": " + Library.SORT_NAMES[prefs.sortMode.coerceIn(Library.SORT_NAMES.indices)])
            menu.add(0, 3, 2, getString(R.string.group_by) + ": " + GROUP_NAMES[prefs.groupMode.coerceIn(GROUP_NAMES.indices)])
            menu.add(0, 4, 3, R.string.settings)
            setOnMenuItemClickListener {
                when (it.itemId) {
                    1 -> showNetworkDialog()
                    2 -> choose(R.string.sort_by, Library.SORT_NAMES, prefs.sortMode) { i -> prefs.sortMode = i; reload() }
                    3 -> choose(R.string.group_by, GROUP_NAMES, prefs.groupMode) { i -> prefs.groupMode = i; reload() }
                    4 -> startActivity(Intent(this@MainActivity, SettingsActivity::class.java))
                }
                true
            }
        }.show()
    }

    private fun choose(title: Int, options: Array<String>, current: Int, onPick: (Int) -> Unit) {
        MaterialAlertDialogBuilder(this)
            .setTitle(title)
            .setSingleChoiceItems(options, current) { d, which -> onPick(which); d.dismiss() }
            .show()
    }

    private fun showNetworkDialog() {
        val input = TextInputEditText(this).apply {
            hint = "https://example.com/video.m3u8"
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_URI
        }
        val box = TextInputLayout(this).apply { addView(input) }
        val wrap = FrameLayout(this).apply {
            val pad = (20 * resources.displayMetrics.density).toInt()
            setPadding(pad, pad / 2, pad, 0)
            addView(box)
        }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.network_stream)
            .setView(wrap)
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Play") { _, _ ->
                val url = input.text?.toString()?.trim().orEmpty()
                val uri = Uri.parse(url)
                if (Library.isNetwork(uri)) openPlayer(uri)
                else Toast.makeText(this, "Enter an http(s) or rtsp link", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun render() {
        val rows = ArrayList<Row>()

        if (query.isNotBlank()) {
            val found = Library.search(query)
            rows += Row.Header("${found.size} result" + if (found.size == 1) "" else "s")
            if (found.isEmpty()) rows += Row.Header(getString(R.string.no_results))
            for (v in found) {
                rows += videoRow(v, prefs, Library.groupOf(v.key)?.id, v.folder, onLongClick = { showVideoActions(v) })
            }
            adapter.rows = rows
            return
        }

        if (!Library.hasFullPermission(this)) {
            rows += Row.Action(getString(R.string.allow_access), getString(R.string.allow)) {
                permission.launch(Library.permissions())
            }
        }

        // Continue watching: recently played and not finished.
        val recents = prefs.recents().mapNotNull { r -> prefs.progress(r.key)?.let { r to it } }
            .filter { !it.second.watched && it.second.position > 0 }
            .take(10)
        if (recents.isNotEmpty()) {
            rows += Row.Header(getString(R.string.continue_watching))
            for ((r, p) in recents) {
                val group = Library.groupOf(r.key)
                rows += Row.Entry(
                    title = r.name.substringBeforeLast('.'),
                    subtitle = "${formatTime(p.position)} / ${formatTime(p.duration)}" +
                        (group?.takeIf { it.videos.size > 1 }?.let { " · ${it.title}" } ?: ""),
                    thumb = if (Library.isNetwork(r.uri)) null else r.uri,
                    badge = if (p.duration > 0) formatTime(p.duration) else "",
                    progress = p.fraction,
                    watched = false,
                    isGroup = false,
                    onClick = { openPlayer(r.uri, group?.id) },
                    onLongClick = {
                        prefs.removeRecent(r.key)
                        Toast.makeText(this, R.string.removed, Toast.LENGTH_SHORT).show()
                        render()
                    },
                )
            }
        }

        if (Library.loaded) {
            rows += Row.Header(getString(R.string.library))
            val groups = Library.groups
            if (groups.isEmpty() && Library.hasPermission(this)) rows += Row.Header(getString(R.string.no_videos))
            for (g in groups) {
                if (g.videos.size == 1) {
                    val v = g.videos[0]
                    rows += videoRow(v, prefs, g.id, g.folder, onLongClick = { showVideoActions(v) })
                } else {
                    val watched = g.videos.count { prefs.progress(it.key)?.watched == true }
                    // Thumbnail and progress of the episode you'd continue with.
                    val next = g.videos.firstOrNull { prefs.progress(it.key)?.watched != true } ?: g.videos[0]
                    rows += Row.Entry(
                        title = g.title,
                        subtitle = getString(R.string.videos_count, g.videos.size, g.folder) +
                            if (watched > 0) " · " + getString(R.string.watched_count, watched, g.videos.size) else "",
                        thumb = next.uri,
                        badge = "${g.videos.size}",
                        progress = prefs.progress(next.key)?.fraction ?: 0f,
                        watched = watched == g.videos.size,
                        isGroup = true,
                        onClick = {
                            startActivity(Intent(this, GroupActivity::class.java).putExtra(GroupActivity.EXTRA_GROUP, g.id))
                        },
                        onLongClick = { showGroupActions(g) },
                    )
                }
            }
        }
        adapter.rows = rows
    }

    companion object {
        val GROUP_NAMES = arrayOf("Series (by name)", "Folder")
    }
}
