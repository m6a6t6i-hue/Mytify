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
import java.io.InterruptedIOException
import java.net.SocketTimeoutException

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

/** Reads one station connection: audio only, titles (ICY blocks inside the audio) go to [title]. */
@UnstableApi
internal class IcyInput(private val source: DataSource, private val interval: Int, private val title: (ByteArray) -> Unit) {
    private var left = interval

    fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (interval > 0 && left == 0) {
            val size = ByteArray(1)
            if (!fill(size)) return C.RESULT_END_OF_INPUT
            val block = ByteArray((size[0].toInt() and 0xff) * 16)
            if (!fill(block)) return C.RESULT_END_OF_INPUT
            if (block.isNotEmpty()) title(block)
            left = interval
        }
        val n = source.read(buffer, offset, if (interval > 0) minOf(length, left) else length)
        if (n > 0) left -= n
        return n
    }

    private fun fill(target: ByteArray): Boolean {
        var at = 0
        while (at < target.size) {
            val n = source.read(target, at, target.size - at)
            if (n == C.RESULT_END_OF_INPUT) return false
            at += n
        }
        return true
    }
}

/**
 * A live station as one endless stream. When the connection breaks it is opened again at once,
 * while the player still plays what is buffered (Media3 alone waits until the buffer is empty).
 * Stations resend their last seconds to a new listener: the place where the old connection
 * ended is found there, so a short loss of signal costs no sound at all.
 */
@UnstableApi
internal class StationDataSource(
    private val clock: () -> Long = android.os.SystemClock::elapsedRealtime,
    private val pause: (Long) -> Unit = Thread::sleep,
    private val connection: (readTimeoutMs: Int) -> DataSource,
) : DataSource {
    private val listeners = mutableListOf<TransferListener>()
    private var current: DataSource? = null
    private var input: IcyInput? = null
    private var spec: DataSpec? = null
    private var live = false
    private var type = ""
    private var joinable = false
    private var patience = READ_TIMEOUT
    private var connectedAt = 0L
    private var shortLived = 0

    // What the player was told about the first connection stays true after the next ones.
    private var uri: Uri? = null
    private var headers: Map<String, List<String>> = emptyMap()
    private var interval = 0
    private var untilTitle = 0
    private var title: ByteArray? = null
    private var block = ByteArray(0)
    private var blockAt = 0

    private val tail = ByteArray(TAIL)
    private var tailSize = 0
    private var ahead = ByteArray(0)
    private var aheadAt = 0

    override fun addTransferListener(listener: TransferListener) {
        listeners.add(listener)
    }

    override fun open(dataSpec: DataSpec): Long {
        val address = dataSpec.uri.toString()
        var target = dataSpec
        // Stations further down the list may still point at a .pls/.m3u file: opened when reached.
        if (Radio.http(address) && Radio.playlistPath(address)) {
            val (url, hls) = Radio.resolve(address)
            // An HLS list behind a .m3u needs the HLS source; the error retry resolves it properly.
            if (hls) throw IOException("HLS")
            target = dataSpec.buildUpon().setUri(Uri.parse(url)).build()
        }
        spec = target
        live = false
        // Media3 asks for ICY titles only for plain streams, never for HLS lists and segments.
        val plain = dataSpec.httpRequestHeaders.keys.any { it.equals("Icy-MetaData", true) }
        val length =
            try {
                connect(target, if (plain) patience else SLOW_TIMEOUT)
            } catch (e: IOException) {
                if (!plain || !timedOut(e)) throw e
                // Slow to answer is not the same as gone.
                patience = SLOW_TIMEOUT
                connect(target, patience)
            }
        uri = current?.uri
        headers = current?.responseHeaders ?: emptyMap()
        live = plain && length == C.LENGTH_UNSET.toLong()
        type = contentType()
        // MP3 and AAC (ADTS) can be joined anywhere; OGG and FLAC need their headers again.
        joinable = live && "mpegurl" !in type && listOf("mpeg", "mp3", "aac").any { it in type }
        interval = if (live) metaInterval(headers) else 0
        untilTitle = interval
        return length
    }

    private fun connect(target: DataSpec, timeout: Int): Long {
        closeCurrent()
        val next = connection(timeout)
        listeners.forEach(next::addTransferListener)
        current = next
        val length = next.open(target)
        input = IcyInput(next, metaInterval(next.responseHeaders)) { title = it }
        connectedAt = clock()
        return length
    }

    private fun contentType() = current?.responseHeaders?.entries?.firstOrNull { it.key.equals("Content-Type", true) }?.value?.firstOrNull()?.substringBefore(';')?.trim()?.lowercase() ?: ""

    /** The same lookup as Media3's own, so both agree whether titles are in the stream. */
    private fun metaInterval(h: Map<String, List<String>>) = h["icy-metaint"]?.firstOrNull()?.trim()?.toIntOrNull()?.takeIf { it > 0 } ?: 0

    private fun timedOut(e: Throwable): Boolean = generateSequence(e) { it.cause }.any { it is SocketTimeoutException }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (!live) return current!!.read(buffer, offset, length)
        if (length == 0) return 0
        if (interval > 0 && untilTitle == 0) {
            val t = title
            title = null
            block = if (t == null) ByteArray(1) else byteArrayOf((t.size / 16).toByte()) + t
            blockAt = 0
            untilTitle = interval
        }
        if (blockAt < block.size) {
            val n = minOf(length, block.size - blockAt)
            block.copyInto(buffer, offset, blockAt, blockAt + n)
            blockAt += n
            return n
        }
        val n = audio(buffer, offset, if (interval > 0) minOf(length, untilTitle) else length)
        untilTitle -= n
        return n
    }

    private fun audio(buffer: ByteArray, offset: Int, length: Int): Int {
        while (true) {
            if (aheadAt < ahead.size) {
                val n = minOf(length, ahead.size - aheadAt)
                ahead.copyInto(buffer, offset, aheadAt, aheadAt + n)
                aheadAt += n
                if (aheadAt == ahead.size) {
                    ahead = ByteArray(0)
                    aheadAt = 0
                }
                remember(buffer, offset, n)
                return n
            }
            val lost =
                try {
                    val n = input!!.read(buffer, offset, length)
                    if (n != C.RESULT_END_OF_INPUT) {
                        remember(buffer, offset, n)
                        return n
                    }
                    IOException("Station closed the connection")
                } catch (e: IOException) {
                    e
                }
            if (!joinable) throw lost
            reconnect(lost)
        }
    }

    private fun remember(buffer: ByteArray, offset: Int, n: Int) {
        if (n >= TAIL) {
            buffer.copyInto(tail, 0, offset + n - TAIL, offset + n)
            tailSize = TAIL
            return
        }
        val keep = minOf(tailSize, TAIL - n)
        tail.copyInto(tail, 0, tailSize - keep, tailSize)
        buffer.copyInto(tail, keep, offset, offset + n)
        tailSize = keep + n
    }

    private fun reconnect(lost: IOException) {
        val started = clock()
        // A server that hangs up at once every time is not a weak signal.
        if (started - connectedAt < 2_000) {
            if (++shortLived >= 5) throw lost
            rest(500L * shortLived)
        } else shortLived = 0
        var attempt = 0
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            try {
                connect(spec!!, patience)
                break
            } catch (e: HttpDataSource.InvalidResponseCodeException) {
                // The address expired: the player asks the directory for the current one.
                if (e.responseCode in 400..499 && e.responseCode != 408 && e.responseCode != 429) throw e
            } catch (_: IOException) {}
            if (clock() - started > GIVE_UP) throw lost
            rest(minOf(250L * ++attempt, 2_000L))
        }
        if (contentType() != type) throw lost
        // The network was fine, the station just sends in larger portions: wait longer for it.
        if (attempt == 0 && timedOut(lost)) patience = SLOW_TIMEOUT
        join()
    }

    private fun rest(ms: Long) {
        try {
            pause(ms)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException()
        }
    }

    /** Skips what the player already has; without a match the new connection simply continues. */
    private fun join() {
        val started = clock()
        val data = ByteArray(JOIN_LIMIT)
        var size = 0
        var from = 0
        while (tailSize == TAIL && size < data.size && clock() - started < 1_200) {
            val n =
                try {
                    input!!.read(data, size, minOf(8192, data.size - size))
                } catch (_: IOException) {
                    // Lost again: the next read notices and reconnects.
                    break
                }
            if (n == C.RESULT_END_OF_INPUT) break
            size += n
            val at = find(data, size, from)
            if (at >= 0) {
                ahead = data.copyOfRange(at + TAIL, size)
                aheadAt = 0
                return
            }
            from = maxOf(0, size - TAIL + 1)
        }
        ahead = data.copyOf(size)
        aheadAt = 0
    }

    private fun find(data: ByteArray, size: Int, from: Int): Int {
        for (i in from..size - TAIL) {
            var k = 0
            while (k < TAIL && data[i + k] == tail[k]) k++
            if (k == TAIL) return i
        }
        return -1
    }

    override fun getUri(): Uri? = if (live) uri else current?.uri

    override fun getResponseHeaders(): Map<String, List<String>> = if (live) headers else current?.responseHeaders ?: emptyMap()

    private fun closeCurrent() {
        val old = current
        current = null
        input = null
        runCatching { old?.close() }
    }

    override fun close() {
        closeCurrent()
        live = false
        interval = 0
        title = null
        block = ByteArray(0)
        blockAt = 0
        ahead = ByteArray(0)
        aheadAt = 0
        tailSize = 0
        shortLived = 0
    }

    class Factory(private val context: Context) : DataSource.Factory {
        override fun createDataSource(): DataSource = StationDataSource { timeout ->
            DefaultDataSource(
                context,
                DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true).setConnectTimeoutMs(5_000).setReadTimeoutMs(timeout).createDataSource(),
            )
        }
    }

    companion object {
        const val TAIL = 2048
        private const val JOIN_LIMIT = 512 * 1024
        /** Silence after which a connection counts as dead (changing cells, no signal). */
        private const val READ_TIMEOUT = 3_500
        private const val SLOW_TIMEOUT = 8_000
        private const val GIVE_UP = 5 * 60_000L
    }
}

/**
 * On mobile data a station plays 3 % slower (same pitch) until about 20 s are in reserve:
 * live radio never arrives faster than it plays, so this is the only way to gather more
 * without silence at the start.
 */
internal object StationPace {
    const val SLOW = 0.97f

    fun speed(now: Float, mobile: Boolean, bufferedMs: Long): Float =
        when {
            !mobile || bufferedMs >= 20_000 -> 1f
            bufferedMs < 14_000 -> SLOW
            else -> now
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
