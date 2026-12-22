package dev.videoviewer

import android.os.Bundle
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.util.concurrent.Executors

/** The videos of one group, in play order. */
class GroupActivity : ListActivity() {
    private val adapter = VideoAdapter()
    private val io = Executors.newSingleThreadExecutor()
    private var loading = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_group)
        findViewById<View>(R.id.root).padForSystemBars()
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }
        findViewById<RecyclerView>(R.id.list).apply {
            layoutManager = LinearLayoutManager(this@GroupActivity)
            itemAnimator = null
            adapter = this@GroupActivity.adapter
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    override fun onDestroy() {
        super.onDestroy()
        io.shutdown()
    }

    override fun refresh() {
        val id = intent.getStringExtra(EXTRA_GROUP) ?: ""
        val g = if (Library.loaded) Library.group(id) else null
        if (g == null) {
            // Not in memory (the app was restarted, or an opened folder): read it in the background.
            if (loading) return
            loading = true
            adapter.rows = listOf(Row.Header(getString(R.string.loading)))
            io.execute {
                val found = Library.resolve(this, id)
                runOnUiThread {
                    loading = false
                    if (isDestroyed) return@runOnUiThread
                    if (found == null) {
                        Toast.makeText(this, R.string.folder_unavailable, Toast.LENGTH_LONG).show()
                        finish()
                    } else refresh()
                }
            }
            return
        }
        findViewById<TextView>(R.id.headerTitle).text = g.title
        findViewById<View>(R.id.playButton).setOnClickListener {
            val v = g.videos.firstOrNull { prefs.progress(it.key)?.watched != true } ?: g.videos.firstOrNull() ?: return@setOnClickListener
            openPlayer(v.uri, g.id)
        }
        val header = if (g.folder.isEmpty()) resources.getQuantityString(R.plurals.n_videos, g.videos.size, g.videos.size)
            else getString(R.string.videos_count, g.videos.size, g.folder)
        adapter.rows = listOf<Row>(Row.Header(header)) +
            g.videos.map { v -> videoRow(v, prefs, g.id, if (g.id.startsWith("tree:")) v.folder else "", onLongClick = { showVideoActions(v) }) }
    }

    companion object {
        const val EXTRA_GROUP = "group"
    }
}
