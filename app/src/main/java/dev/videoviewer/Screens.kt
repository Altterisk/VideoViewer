package dev.videoviewer

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.view.View
import android.widget.FrameLayout
import android.widget.Toast
import androidx.swiperefreshlayout.widget.SwipeRefreshLayout
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding

/** Shared helpers for the list screens. */

fun Activity.openPlayer(uri: Uri, groupId: String? = null) {
    startActivity(Intent(this, PlayerActivity::class.java).setData(uri)
        .putExtra(PlayerActivity.EXTRA_GROUP, groupId)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
}

/** Pull-to-refresh spinner in the app's colors; [onPull] runs when the list is pulled down past its top. */
fun SwipeRefreshLayout.onPull(onPull: () -> Unit) {
    setColorSchemeColors(MaterialColors.getColor(this, com.google.android.material.R.attr.colorPrimary))
    setProgressBackgroundColorSchemeColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorSurfaceContainerHigh))
    setOnRefreshListener(onPull)
}

/** Pads the screen root for the status and navigation bars (the app draws edge to edge). */
fun View.padForSystemBars() {
    ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
        val b = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
        v.updatePadding(left = b.left, top = b.top, right = b.right, bottom = b.bottom)
        insets
    }
}

fun formatTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

fun Context.videoRow(v: Video, prefs: Prefs, groupId: String?, subtitle: String = "", onLongClick: (() -> Unit)? = null): Row.Entry {
    val p = prefs.progress(v.key)
    val dur = if (v.duration > 0) v.duration else p?.duration ?: 0L
    val sub = when {
        p?.watched == true -> subtitle
        p != null && p.position > 0 && dur > 0 -> listOf(subtitle, "${formatTime(p.position)} / ${formatTime(dur)}").filter { it.isNotEmpty() }.joinToString(" · ")
        else -> subtitle
    }
    return Row.Entry(
        title = v.name.substringBeforeLast('.'),
        subtitle = sub,
        thumb = v.uri,
        badge = if (dur > 0) formatTime(dur) else "",
        progress = p?.fraction ?: 0f,
        watched = p?.watched == true,
        isGroup = false,
        onClick = { (this as Activity).openPlayer(v.uri, groupId) },
        onLongClick = onLongClick,
    )
}

fun Activity.showNetworkDialog() {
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
