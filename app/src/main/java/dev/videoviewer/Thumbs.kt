package dev.videoviewer

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import android.util.Size
import android.widget.ImageView
import java.util.concurrent.Executors

/** Loads video thumbnails off the main thread, with a small memory cache. */
object Thumbs {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: Bitmap) = value.byteCount
    }
    private val pool = Executors.newFixedThreadPool(3)
    private val main = Handler(Looper.getMainLooper())

    fun load(view: ImageView, uri: Uri) {
        val k = uri.toString()
        view.tag = k
        cache.get(k)?.let { view.setImageBitmap(it); return }
        view.setImageDrawable(null)
        val ctx = view.context.applicationContext
        pool.execute {
            val bmp = runCatching { make(ctx, uri) }.getOrNull() ?: return@execute
            cache.put(k, bmp)
            main.post { if (view.tag == k) view.setImageBitmap(bmp) }
        }
    }

    private fun make(ctx: Context, uri: Uri): Bitmap? {
        if (Build.VERSION.SDK_INT >= 29) {
            runCatching { return ctx.contentResolver.loadThumbnail(uri, Size(320, 180), null) }
        }
        val r = MediaMetadataRetriever()
        return try {
            r.setDataSource(ctx, uri)
            val frame = r.getFrameAtTime(2_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return null
            val w = 320
            val h = (frame.height * w / frame.width.coerceAtLeast(1)).coerceAtLeast(1)
            Bitmap.createScaledBitmap(frame, w, h, true).also { if (it !== frame) frame.recycle() }
        } finally {
            runCatching { r.release() }
        }
    }
}
