package dev.videoviewer

import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

/** The videos of one group, in play order. */
class GroupActivity : ListActivity() {
    private val adapter = VideoAdapter()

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

    override fun refresh() {
        Library.ensureLoaded(this)
        val g = Library.group(intent.getStringExtra(EXTRA_GROUP) ?: "") ?: run { finish(); return }
        findViewById<TextView>(R.id.headerTitle).text = g.title
        adapter.rows = listOf<Row>(Row.Header(getString(R.string.videos_count, g.videos.size, g.folder))) +
            g.videos.map { v -> videoRow(v, prefs, g.id, onLongClick = { showVideoActions(v) }) }
    }

    companion object {
        const val EXTRA_GROUP = "group"
    }
}
