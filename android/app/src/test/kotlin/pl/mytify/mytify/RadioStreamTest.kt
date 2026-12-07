package pl.mytify.mytify

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.TransferListener
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@UnstableApi
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], manifest = Config.NONE)
class RadioStreamTest {
    /** A station that sends three bytes and closes the connection, as a real one does on a restart. */
    private fun readToEnd(headers: Map<String, String>): String =
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { server ->
            val thread = Thread {
                server.accept().use { s ->
                    val input = s.getInputStream().bufferedReader()
                    while (!input.readLine().isNullOrEmpty()) Unit
                    s.getOutputStream().write("HTTP/1.0 200 OK\r\nContent-Type: application/ogg\r\n\r\nabc".toByteArray())
                    s.getOutputStream().flush()
                }
            }
            thread.start()
            val source = StationDataSource.Factory(RuntimeEnvironment.getApplication()).createDataSource()
            val spec = DataSpec.Builder().setUri(Uri.parse("http://127.0.0.1:${server.localPort}/live")).setHttpRequestHeaders(headers).build()
            val out = StringBuilder()
            var end: String? = null
            try {
                assertEquals(C.LENGTH_UNSET.toLong(), source.open(spec))
                val buffer = ByteArray(16)
                while (end == null) {
                    val n = source.read(buffer, 0, buffer.size)
                    if (n == C.RESULT_END_OF_INPUT) end = "|end" else out.append(String(buffer, 0, n))
                }
            } catch (_: IOException) {
                end = "|reconnect"
            } finally {
                source.close()
                thread.join(2000)
            }
            out.append(end).toString()
        }

    @Test fun closedStationReconnectsInsteadOfEnding() = assertEquals("abc|reconnect", readToEnd(mapOf("Icy-MetaData" to "1")))

    @Test fun hlsPartsStillEnd() = assertEquals("abc|end", readToEnd(emptyMap()))

    /** One connection: sends [audio] with titles every [interval] bytes, then breaks or ends. */
    private class Connection(audio: ByteArray, private val interval: Int, private val type: String = "audio/mpeg", private val breaks: Boolean = true, cut: Int = Int.MAX_VALUE) : DataSource {
        private val data: ByteArray
        private var at = 0

        init {
            val out = java.io.ByteArrayOutputStream()
            audio.forEachIndexed { i, b ->
                if (interval > 0 && i > 0 && i % interval == 0) {
                    out.write(2)
                    out.write("StreamTitle='$i';".toByteArray().copyOf(32))
                }
                out.write(b.toInt())
            }
            data = out.toByteArray().let { it.copyOf(minOf(cut, it.size)) }
        }

        override fun addTransferListener(l: TransferListener) = Unit
        override fun open(s: DataSpec) = C.LENGTH_UNSET.toLong()
        override fun getUri(): Uri? = Uri.parse("http://station/live")
        override fun getResponseHeaders() = mapOf("Content-Type" to listOf(type)) + if (interval > 0) mapOf("icy-metaint" to listOf("$interval")) else emptyMap()
        override fun close() = Unit

        override fun read(b: ByteArray, o: Int, l: Int): Int {
            if (at == data.size) if (breaks) throw IOException("no signal") else return C.RESULT_END_OF_INPUT
            val n = minOf(l, data.size - at, 1000)
            data.copyInto(b, o, at, at + n)
            at += n
            return n
        }
    }

    private class NoSignal : DataSource {
        override fun addTransferListener(l: TransferListener) = Unit
        override fun open(s: DataSpec): Long = throw IOException("no network")
        override fun getUri(): Uri? = null
        override fun close() = Unit
        override fun read(b: ByteArray, o: Int, l: Int) = throw IOException("closed")
    }

    private var time = 0L

    /** Plays the connections one after another the way Media3 does and returns audio and titles. */
    private fun play(want: Int, vararg connections: DataSource): Pair<ByteArray, List<String>> {
        val queue = ArrayDeque(connections.toList())
        val source = StationDataSource({ time += 10; time }, { time += it }) { queue.removeFirst() }
        source.open(DataSpec.Builder().setUri(Uri.parse("http://station/live")).setHttpRequestHeaders(mapOf("Icy-MetaData" to "1")).build())
        val titles = mutableListOf<String>()
        val interval = source.responseHeaders["icy-metaint"]?.first()?.toInt() ?: 0
        val input = IcyInput(source, interval) { titles.add(String(it).trimEnd('\u0000')) }
        val out = java.io.ByteArrayOutputStream()
        val buffer = ByteArray(700)
        while (out.size() < want) {
            val n = input.read(buffer, 0, minOf(buffer.size, want - out.size()))
            assertTrue(n > 0)
            out.write(buffer, 0, n)
        }
        return out.toByteArray() to titles
    }

    private val programme = ByteArray(200_000).also { java.util.Random(7).nextBytes(it) }

    @Test fun shortLossOfSignalCostsNoSound() {
        // Breaks inside a title block; the station then resends its last seconds with another interval.
        for (cut in listOf(80_000, 16_000 + 1, 16_000 + 10, 81_234)) {
            val first = Connection(programme, 16_000, cut = cut)
            val second = Connection(programme.copyOfRange(5_000, 150_000), 8_192)
            val third = Connection(programme.copyOfRange(140_000, 200_000), 0)
            val (audio, titles) = play(195_000, first, NoSignal(), NoSignal(), second, third)
            assertArrayEquals("cut $cut", programme.copyOf(195_000), audio)
            assertTrue(titles.isNotEmpty() && titles.all { it.startsWith("StreamTitle='") && it.endsWith("';") })
        }
    }

    @Test fun longerLossContinuesWithWhatIsOnAir() {
        val (audio, _) = play(100_000, Connection(programme.copyOf(50_000), 0), Connection(programme.copyOfRange(120_000, 200_000), 0))
        assertArrayEquals(programme.copyOf(50_000) + programme.copyOfRange(120_000, 170_000), audio)
    }

    @Test fun otherFormatsAndServersThatHangUpAreLeftToThePlayer() {
        assertThrows(IOException::class.java) { play(20_000, Connection(programme.copyOf(10_000), 0, "application/ogg"), Connection(programme, 0, "application/ogg")) }
        assertThrows(IOException::class.java) { play(20_000, Connection(programme.copyOf(10_000), 0), Connection(programme, 0, "audio/aac")) }
        val same = Array(8) { Connection(programme.copyOf(10_000), 0, breaks = false) }
        assertThrows(IOException::class.java) { play(20_000, *same) }
    }

    @Test fun reserveGrowsOnlyOnMobileData() {
        assertEquals(StationPace.SLOW, StationPace.speed(1f, true, 4_000))
        assertEquals(StationPace.SLOW, StationPace.speed(StationPace.SLOW, true, 17_000))
        assertEquals(1f, StationPace.speed(StationPace.SLOW, true, 20_000))
        assertEquals(1f, StationPace.speed(1f, true, 17_000))
        assertEquals(1f, StationPace.speed(StationPace.SLOW, false, 4_000))
    }

    @Test fun stationsBufferMoreAfterABreakButNeverMoreThanHlsHas() {
        assertEquals(3_000_000L, StationLoadControl.needed(false, C.TIME_UNSET))
        assertEquals(8_000_000L, StationLoadControl.needed(true, C.TIME_UNSET))
        assertEquals(3_000_000L, StationLoadControl.needed(true, 6_000_000L))
    }

    @Test fun lostSignalIsTriedForMinutesADeadStationTwice() {
        assertTrue(PlaybackService.retryStation(true, 40, 4 * 60_000))
        assertFalse(PlaybackService.retryStation(true, 1, 5 * 60_000))
        assertTrue(PlaybackService.retryStation(false, 1, 0))
        assertFalse(PlaybackService.retryStation(false, 2, 0))
        assertEquals(60, StationRetryPolicy().getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA_PROGRESSIVE_LIVE))
        assertEquals(3, StationRetryPolicy().getMinimumLoadableRetryCount(C.DATA_TYPE_MEDIA))
    }
}
