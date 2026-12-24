package dev.videoviewer

import android.content.Context
import android.net.Uri
import android.os.Looper
import androidx.media3.exoplayer.Renderer
import androidx.media3.exoplayer.source.SingleSampleMediaSource
import androidx.media3.exoplayer.text.TextOutput
import androidx.media3.exoplayer.text.TextRenderer
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.decoder.DecoderInputBuffer
import androidx.media3.exoplayer.FormatHolder
import androidx.media3.exoplayer.LoadingInfo
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaPeriod
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.SampleStream
import androidx.media3.exoplayer.source.TrackGroupArray
import androidx.media3.exoplayer.source.WrappingMediaSource
import androidx.media3.exoplayer.trackselection.ExoTrackSelection
import androidx.media3.exoplayer.upstream.Allocator
import androidx.media3.datasource.DefaultDataSource

/**
 * Builds the player's source for one video with its subtitle files. Each file is one sample holding the
 * whole subtitle (decoded by the text renderer, see [textRenderers]), so the line for any moment is
 * there however the video was started or seeked; with lines as separate samples a line already
 * running when the video starts mid-way is dropped. The sample is wrapped so its time can be moved:
 * that is how subtitle timing works (positive = subtitles appear later).
 */
@OptIn(UnstableApi::class)
object SubtitleSources {
    data class File(val uri: Uri, val name: String, val mime: String, val isDefault: Boolean)

    fun build(ctx: Context, video: MediaItem, files: List<File>, delayMs: Long): MediaSource {
        val main = DefaultMediaSourceFactory(ctx).createMediaSource(video)
        if (files.isEmpty()) return main
        // A file that can't be read is skipped instead of stopping the video.
        val factory = SingleSampleMediaSource.Factory(DefaultDataSource.Factory(ctx)).setTreatLoadErrorsAsEndOfStream(true)
        val subs = files.mapIndexed { i, f ->
            val config = MediaItem.SubtitleConfiguration.Builder(f.uri)
                .setMimeType(f.mime)
                .setLabel(f.name)
                .setSelectionFlags(if (f.isDefault) C.SELECTION_FLAG_DEFAULT else 0)
                .setId("file:$i")
                .build()
            val source = factory.createMediaSource(config, C.TIME_UNSET)
            if (delayMs == 0L) source else OffsetSource(source, delayMs * 1000)
        }
        return if (subs.isEmpty()) main else MergingMediaSource(main, *subs.toTypedArray())
    }

    /** Text renderers that also decode whole subtitle files (the samples built above). */
    fun textRenderers(output: TextOutput, looper: Looper, out: ArrayList<Renderer>) {
        out += TextRenderer(output, looper).apply { experimentalSetLegacyDecodingEnabled(true) }
    }

    /** Shows the wrapped source's samples [offsetUs] later (earlier if negative). */
    private class OffsetSource(source: MediaSource, private val offsetUs: Long) : WrappingMediaSource(source) {
        override fun createPeriod(id: MediaSource.MediaPeriodId, allocator: Allocator, startPositionUs: Long): MediaPeriod =
            OffsetPeriod(mediaSource.createPeriod(id, allocator, startPositionUs - offsetUs), offsetUs)

        override fun releasePeriod(mediaPeriod: MediaPeriod) = mediaSource.releasePeriod((mediaPeriod as OffsetPeriod).child)
    }

    private class OffsetPeriod(val child: MediaPeriod, private val offsetUs: Long) : MediaPeriod, MediaPeriod.Callback {
        private var callback: MediaPeriod.Callback? = null

        private fun out(us: Long) = if (us == C.TIME_UNSET || us == C.TIME_END_OF_SOURCE) us else us + offsetUs

        override fun prepare(callback: MediaPeriod.Callback, positionUs: Long) {
            this.callback = callback
            child.prepare(this, positionUs - offsetUs)
        }

        override fun maybeThrowPrepareError() = child.maybeThrowPrepareError()
        override fun getTrackGroups(): TrackGroupArray = child.trackGroups

        override fun selectTracks(
            selections: Array<out ExoTrackSelection?>, mayRetainStreamFlags: BooleanArray,
            streams: Array<SampleStream?>, streamResetFlags: BooleanArray, positionUs: Long,
        ): Long {
            val inner = arrayOfNulls<SampleStream>(streams.size)
            for (i in streams.indices) inner[i] = (streams[i] as? OffsetStream)?.child
            val start = child.selectTracks(selections, mayRetainStreamFlags, inner, streamResetFlags, positionUs - offsetUs)
            for (i in streams.indices) {
                val s = inner[i]
                streams[i] = when {
                    s == null -> null
                    (streams[i] as? OffsetStream)?.child === s -> streams[i]
                    else -> OffsetStream(s, offsetUs)
                }
            }
            return start + offsetUs
        }

        override fun discardBuffer(positionUs: Long, toKeyframe: Boolean) = child.discardBuffer(positionUs - offsetUs, toKeyframe)
        override fun readDiscontinuity() = out(child.readDiscontinuity())
        override fun seekToUs(positionUs: Long) = child.seekToUs(positionUs - offsetUs) + offsetUs
        override fun getAdjustedSeekPositionUs(positionUs: Long, seekParameters: SeekParameters) =
            child.getAdjustedSeekPositionUs(positionUs - offsetUs, seekParameters) + offsetUs
        override fun getBufferedPositionUs() = out(child.bufferedPositionUs)
        override fun getNextLoadPositionUs() = out(child.nextLoadPositionUs)
        override fun continueLoading(loadingInfo: LoadingInfo) =
            child.continueLoading(loadingInfo.buildUpon().setPlaybackPositionUs(loadingInfo.playbackPositionUs - offsetUs).build())
        override fun isLoading() = child.isLoading
        override fun reevaluateBuffer(positionUs: Long) = child.reevaluateBuffer(positionUs - offsetUs)

        override fun onPrepared(mediaPeriod: MediaPeriod) { callback?.onPrepared(this) }
        override fun onContinueLoadingRequested(source: MediaPeriod) { callback?.onContinueLoadingRequested(this) }
    }

    private class OffsetStream(val child: SampleStream, private val offsetUs: Long) : SampleStream {
        override fun isReady() = child.isReady
        override fun maybeThrowError() = child.maybeThrowError()
        override fun readData(formatHolder: FormatHolder, buffer: DecoderInputBuffer, readFlags: Int): Int {
            val result = child.readData(formatHolder, buffer, readFlags)
            if (result == C.RESULT_BUFFER_READ) buffer.timeUs += offsetUs
            return result
        }
        override fun skipData(positionUs: Long) = child.skipData(positionUs - offsetUs)
    }
}
