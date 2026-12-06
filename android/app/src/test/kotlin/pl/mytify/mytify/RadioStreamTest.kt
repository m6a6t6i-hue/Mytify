package pl.mytify.mytify

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSpec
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
                    s.getOutputStream().write("HTTP/1.0 200 OK\r\nContent-Type: audio/mpeg\r\n\r\nabc".toByteArray())
                    s.getOutputStream().flush()
                }
            }
            thread.start()
            val source = StationDataSource.Factory(RuntimeEnvironment.getApplication()).createDataSource()
            val spec = DataSpec.Builder().setUri(Uri.parse("http://127.0.0.1:${server.localPort}/live")).setHttpRequestHeaders(headers).build()
            val out = StringBuilder()
            try {
                assertEquals(C.LENGTH_UNSET.toLong(), source.open(spec))
                val buffer = ByteArray(16)
                while (true) {
                    val n = source.read(buffer, 0, buffer.size)
                    if (n == C.RESULT_END_OF_INPUT) return out.append("|end").toString()
                    out.append(String(buffer, 0, n))
                }
                @Suppress("UNREACHABLE_CODE") ""
            } catch (_: IOException) {
                out.append("|reconnect").toString()
            } finally {
                source.close()
                thread.join(2000)
            }
        }

    @Test fun closedStationReconnectsInsteadOfEnding() = assertEquals("abc|reconnect", readToEnd(mapOf("Icy-MetaData" to "1")))

    @Test fun hlsPartsStillEnd() = assertEquals("abc|end", readToEnd(emptyMap()))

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
