package dev.videoviewer

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Decodes preview frames for seeking, off the main thread. Only the latest requested position
 * is decoded: a fast keyframe first, then the exact frame once the finger rests.
 */
class FramePreview(context: Context, private val onFrame: (Bitmap) -> Unit) {
    private val app = context.applicationContext
    private val worker = Executors.newSingleThreadExecutor()
    private val main = Handler(Looper.getMainLooper())
    private val running = AtomicBoolean(false)

    @Volatile private var source: Uri? = null
    @Volatile private var wanted = -1L          // position to show, -1 = nothing

    // worker thread only
    private var retriever: MediaMetadataRetriever? = null
    private var retrieverSource: Uri? = null
    private var failedSource: Uri? = null

    /** The video to take frames from; null when it has none we can read. */
    fun setSource(uri: Uri?) { source = uri }

    fun request(positionMs: Long) {
        wanted = positionMs.coerceAtLeast(0)
        kick()
    }

    fun cancel() { wanted = -1 }

    fun release() {
        cancel()
        worker.execute {
            runCatching { retriever?.release() }
            retriever = null
            retrieverSource = null
        }
        worker.shutdown()
    }

    private fun kick() {
        if (running.compareAndSet(false, true)) runCatching { worker.execute(::work) }.onFailure { running.set(false) }
    }

    private fun work() {
        var handled = -1L
        try {
            var fastDone = -1L
            while (true) {
                val pos = wanted
                if (pos < 0) break
                val r = retrieverFor(source) ?: break
                if (pos != fastDone) {
                    frame(r, pos, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let(::deliver)
                    fastDone = pos
                    continue
                }
                // Finger resting on the same spot: replace the keyframe with the exact frame.
                Thread.sleep(150)
                if (wanted != pos) continue
                frame(r, pos, MediaMetadataRetriever.OPTION_CLOSEST)?.let(::deliver)
                handled = pos
                break
            }
        } catch (_: InterruptedException) {
        } finally {
            running.set(false)
        }
        // A request that came in while we were finishing.
        if (wanted >= 0 && wanted != handled) kick()
    }

    private fun deliver(bmp: Bitmap) = main.post { if (wanted >= 0) onFrame(bmp) }

    private fun retrieverFor(uri: Uri?): MediaMetadataRetriever? {
        if (uri == null || uri == failedSource) return null
        if (uri == retrieverSource) return retriever
        runCatching { retriever?.release() }
        retriever = null
        retrieverSource = null
        val r = MediaMetadataRetriever()
        val ok = runCatching {
            if (uri.scheme == "http" || uri.scheme == "https") r.setDataSource(uri.toString(), HashMap())
            else r.setDataSource(app, uri)
        }.isSuccess
        if (!ok) {
            runCatching { r.release() }
            failedSource = uri
            return null
        }
        retriever = r
        retrieverSource = uri
        return r
    }

    private fun frame(r: MediaMetadataRetriever, posMs: Long, option: Int): Bitmap? = runCatching {
        val us = posMs * 1000
        if (Build.VERSION.SDK_INT >= 27) {
            r.getScaledFrameAtTime(us, option, MAX_SIZE, MAX_SIZE)
        } else {
            val f = r.getFrameAtTime(us, option) ?: return@runCatching null
            val scale = MAX_SIZE.toFloat() / maxOf(f.width, f.height)
            if (scale >= 1f) f
            else Bitmap.createScaledBitmap(f, (f.width * scale).toInt(), (f.height * scale).toInt(), true)
                .also { if (it !== f) f.recycle() }
        }
    }.getOrNull()

    companion object {
        private const val MAX_SIZE = 360
    }
}
