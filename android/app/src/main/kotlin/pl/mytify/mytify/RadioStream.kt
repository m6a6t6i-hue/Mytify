package pl.mytify.mytify

import android.content.Context
import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Timeline
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.HttpDataSource
import androidx.media3.datasource.TransferListener
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.LoadControl
import androidx.media3.exoplayer.drm.DrmSessionManagerProvider
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.upstream.DefaultAllocator
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy
import java.io.IOException

private fun radio(item: MediaItem) = item.mediaId.startsWith("radio:")

/**
 * Live radio arrives at the speed it plays, so what is buffered at the start is all there is
 * against a weak signal. Stations wait for more than files do, above all after a break.
 */
@UnstableApi
internal class StationLoadControl :
    DefaultLoadControl(
        DefaultAllocator(true, C.DEFAULT_BUFFER_SEGMENT_SIZE),
        /* minBufferMs= */ 30_000,
        /* minBufferForLocalPlaybackMs= */ 30_000,
        /* maxBufferMs= */ 50_000,
        /* maxBufferForLocalPlaybackMs= */ 50_000,
        /* bufferForPlaybackMs= */ 1_000,
        /* bufferForPlaybackForLocalPlaybackMs= */ 1_000,
        /* bufferForPlaybackAfterRebufferMs= */ 3_000,
        /* bufferForPlaybackAfterRebufferForLocalPlaybackMs= */ 3_000,
        DEFAULT_TARGET_BUFFER_BYTES,
        DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS,
        DEFAULT_PRIORITIZE_TIME_OVER_SIZE_THRESHOLDS_FOR_LOCAL_PLAYBACK,
        DEFAULT_BACK_BUFFER_DURATION_MS,
        DEFAULT_RETAIN_BACK_BUFFER_FROM_KEYFRAME,
    ) {
    private val period = Timeline.Period()
    private val window = Timeline.Window()

    override fun shouldStartPlayback(parameters: LoadControl.Parameters): Boolean {
        val t = parameters.timeline
        val index = t.getIndexOfPeriod(parameters.mediaPeriodId.periodUid)
        if (index == C.INDEX_UNSET || !radio(t.getWindow(t.getPeriod(index, period).windowIndex, window).mediaItem))
            return super.shouldStartPlayback(parameters)
        return parameters.bufferedDurationUs >= needed(parameters.rebuffering, parameters.targetLiveOffsetUs)
    }

    companion object {
        const val START_US = 3_000_000L
        const val AFTER_BREAK_US = 8_000_000L

        /** HLS keeps a fixed distance to the live edge: never wait for more than it can have. */
        fun needed(rebuffering: Boolean, liveOffsetUs: Long): Long {
            val want = if (rebuffering) AFTER_BREAK_US else START_US
            return if (liveOffsetUs == C.TIME_UNSET) want else minOf(want, liveOffsetUs / 2)
        }
    }
}

/** A station that played keeps being tried while the phone has no signal (tunnel, countryside). */
@UnstableApi
internal class StationRetryPolicy : DefaultLoadErrorHandlingPolicy() {
    override fun getMinimumLoadableRetryCount(dataType: Int) =
        if (dataType == C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE) 60 else super.getMinimumLoadableRetryCount(dataType)

    override fun getRetryDelayMsFor(info: LoadErrorHandlingPolicy.LoadErrorInfo): Long {
        val code = (info.exception as? HttpDataSource.InvalidResponseCodeException)?.responseCode ?: 0
        // The address is no longer valid: the player asks the directory for the current one.
        if (code in 400..499 && code != 408 && code != 429) return C.TIME_UNSET
        if (super.getRetryDelayMsFor(info) == C.TIME_UNSET) return C.TIME_UNSET
        return ((info.errorCount - 1) * 500L).coerceIn(0, 4_000)
    }
}

/** A live stream has no end: a closed connection is an error to reconnect after, not the next station. */
@UnstableApi
internal class StationDataSource(private val upstream: DataSource) : DataSource {
    private var live = false

    override fun addTransferListener(listener: TransferListener) = upstream.addTransferListener(listener)

    override fun open(dataSpec: DataSpec): Long {
        live = false
        val address = dataSpec.uri.toString()
        var spec = dataSpec
        // Stations further down the list may still point at a .pls/.m3u file: opened when reached.
        if (Radio.http(address) && Radio.playlistPath(address)) {
            val (url, hls) = Radio.resolve(address)
            // An HLS list behind a .m3u needs the HLS source; the error retry resolves it properly.
            if (hls) throw IOException("HLS")
            spec = dataSpec.buildUpon().setUri(Uri.parse(url)).build()
        }
        val length = upstream.open(spec)
        // Media3 asks for ICY titles only for plain streams, never for HLS lists and segments.
        live = length == C.LENGTH_UNSET.toLong() && dataSpec.httpRequestHeaders.keys.any { it.equals("Icy-MetaData", true) }
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = upstream.read(buffer, offset, length)
        if (n == C.RESULT_END_OF_INPUT && live) throw IOException("Station closed the connection")
        return n
    }

    override fun getUri(): Uri? = upstream.uri

    override fun getResponseHeaders(): Map<String, List<String>> = upstream.responseHeaders

    override fun close() = upstream.close()

    class Factory(private val context: Context) : DataSource.Factory {
        // A dead connection (leaving Wi-Fi, changing cells) is noticed before a long silence.
        private val http = DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).setConnectTimeoutMs(6_000).setReadTimeoutMs(5_000)

        override fun createDataSource(): DataSource = StationDataSource(DefaultDataSource(context, http.createDataSource()))
    }
}

/** Stations and files need different reading: each gets its own source. */
@UnstableApi
internal class MytifySources(context: Context) : MediaSource.Factory {
    private val files = DefaultMediaSourceFactory(RoutingDataSource.Factory(context))
    private val stations = DefaultMediaSourceFactory(StationDataSource.Factory(context)).setLoadErrorHandlingPolicy(StationRetryPolicy())

    override fun setDrmSessionManagerProvider(provider: DrmSessionManagerProvider): MediaSource.Factory = this

    override fun setLoadErrorHandlingPolicy(policy: LoadErrorHandlingPolicy): MediaSource.Factory = this

    override fun getSupportedTypes(): IntArray = files.supportedTypes

    override fun createMediaSource(mediaItem: MediaItem): MediaSource =
        (if (radio(mediaItem)) stations else files).createMediaSource(mediaItem)
}
