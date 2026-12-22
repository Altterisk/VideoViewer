package dev.videoviewer

import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView

sealed class Row {
    data class Header(val text: String) : Row()
    data class Action(val text: String, val button: String, val onClick: () -> Unit) : Row()
    /** A place to go: an icon, a title and a line under it. */
    data class Nav(
        val icon: Int,
        val title: String,
        val subtitle: String,
        val onClick: () -> Unit,
        val onLongClick: (() -> Unit)? = null,
    ) : Row()
    data class Entry(
        val title: String,
        val subtitle: String,
        val thumb: Uri?,
        val badge: String,
        val progress: Float,     // 0..1, <= 0 hides the bar
        val watched: Boolean,
        val isGroup: Boolean,
        val onClick: () -> Unit,
        val onLongClick: (() -> Unit)? = null,
    ) : Row()
}

class VideoAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {
    var rows: List<Row> = emptyList()
        set(v) { field = v; notifyDataSetChanged() }

    override fun getItemCount() = rows.size

    override fun getItemViewType(position: Int) = when (rows[position]) {
        is Row.Header -> 0
        is Row.Action -> 1
        is Row.Entry -> 2
        is Row.Nav -> 3
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
        val layout = when (viewType) { 0 -> R.layout.item_header; 1 -> R.layout.item_action; 3 -> R.layout.item_nav; else -> R.layout.item_video }
        return object : RecyclerView.ViewHolder(LayoutInflater.from(parent.context).inflate(layout, parent, false)) {}
    }

    override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
        val v = holder.itemView
        when (val r = rows[position]) {
            is Row.Header -> v.findViewById<TextView>(R.id.text).text = r.text
            is Row.Action -> {
                v.findViewById<TextView>(R.id.text).text = r.text
                v.findViewById<Button>(R.id.button).apply { text = r.button; setOnClickListener { r.onClick() } }
            }
            is Row.Nav -> {
                v.findViewById<ImageView>(R.id.icon).setImageResource(r.icon)
                v.findViewById<TextView>(R.id.title).text = r.title
                v.findViewById<TextView>(R.id.subtitle).apply {
                    text = r.subtitle; visibility = if (r.subtitle.isEmpty()) View.GONE else View.VISIBLE
                }
                v.setOnClickListener { r.onClick() }
                if (r.onLongClick != null) v.setOnLongClickListener { r.onLongClick.invoke(); true }
                else v.setOnLongClickListener(null)
            }
            is Row.Entry -> {
                v.findViewById<TextView>(R.id.title).text = r.title
                v.findViewById<TextView>(R.id.subtitle).apply {
                    text = r.subtitle; visibility = if (r.subtitle.isEmpty()) View.GONE else View.VISIBLE
                }
                v.findViewById<TextView>(R.id.badge).apply {
                    text = r.badge; visibility = if (r.badge.isEmpty()) View.GONE else View.VISIBLE
                }
                v.findViewById<ProgressBar>(R.id.progress).apply {
                    visibility = if (r.progress > 0f && !r.watched) View.VISIBLE else View.GONE
                    progress = (r.progress * 1000).toInt()
                }
                v.findViewById<View>(R.id.check).visibility = if (r.watched) View.VISIBLE else View.GONE
                v.findViewById<View>(R.id.groupIcon).visibility = if (r.isGroup) View.VISIBLE else View.GONE
                val thumb = v.findViewById<ImageView>(R.id.thumb)
                if (r.thumb != null) Thumbs.load(thumb, r.thumb) else { thumb.tag = null; thumb.setImageDrawable(null) }
                v.setOnClickListener { r.onClick() }
                if (r.onLongClick != null) v.setOnLongClickListener { r.onLongClick.invoke(); true }
                else v.setOnLongClickListener(null)
            }
        }
    }
}
