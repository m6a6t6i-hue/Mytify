package pl.mytify.mytify

import androidx.media3.exoplayer.audio.AudioSink
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class EqualizerTest {
    @After
    fun off() = Equalizer.set(false, emptyList(), null)

    /** Like DefaultAudioSink: takes half a buffer per call and rejects a different buffer while one is pending. */
    private class SlowSink {
        var pending: ByteBuffer? = null
        var calls = 0
        val sink: AudioSink =
            Proxy.newProxyInstance(AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java)) { _, m, args ->
                when {
                    m.name == "handleBuffer" -> {
                        val b = args[0] as ByteBuffer
                        require(pending == null || pending === b) { "different buffer while pending" }
                        pending = b
                        calls++
                        val take = maxOf(4, b.remaining() / 2 / 4 * 4)
                        b.position(minOf(b.limit(), b.position() + take))
                        val done = !b.hasRemaining()
                        if (done) pending = null
                        done
                    }
                    m.returnType == Boolean::class.javaPrimitiveType -> false
                    m.returnType == Long::class.javaPrimitiveType -> 0L
                    m.returnType == Int::class.javaPrimitiveType -> 0
                    m.returnType == Float::class.javaPrimitiveType -> 0f
                    else -> null
                }
            } as AudioSink
    }

    private fun eqSink(slow: SlowSink): EqSink {
        val s = EqSink(slow.sink)
        EqSink::class.java.getDeclaredField("filter").apply { isAccessible = true }.set(s, EqFilter(44100, 2))
        return s
    }

    private fun pcm(frames: Int): ByteBuffer {
        val b = ByteBuffer.allocateDirect(frames * 4).order(ByteOrder.nativeOrder())
        repeat(frames * 2) { b.putShort(((it * 37) % 2000 - 1000).toShort()) }
        b.flip()
        return b
    }

    @Test
    fun parametricNotchSuppressesCenterAndDisabledIsExact() {
        Equalizer.set(true, emptyList(), null, ParametricEq(listOf(EqBand("notch", 1000f, 0f, 4f)), 0f))
        val filter = EqFilter(48000, 2)
        filter.update()
        var energy = 0.0
        repeat(48000) { i ->
            val x = kotlin.math.sin(2 * kotlin.math.PI * 1000 * i / 48000).toFloat()
            val y = filter.process(x, 0)
            if (i > 24000) energy += y * y
        }
        assertTrue(energy < 0.01)
        Equalizer.set(false, emptyList(), null)
        filter.update()
        repeat(1440){filter.process(0f,0);filter.process(0f,1)}
        assertEquals(0.123456f, filter.process(0.123456f, 0), 0f)
    }

    @Test
    fun changedBandClearsIncompatibleHistory() {
        val filter=EqFilter(48000,2)
        Equalizer.set(true,emptyList(),null,ParametricEq(listOf(EqBand("lowPass",100f,0f,4f)),0f))
        filter.update()
        repeat(4000){filter.process(1f,0)}
        Equalizer.set(true,emptyList(),null,ParametricEq(listOf(EqBand("highPass",8000f,0f,0.707f)),0f))
        filter.update()
        val fresh=EqFilter(48000,2);fresh.update()
        repeat(1440){fresh.process(.1f,0);fresh.process(.1f,1);filter.process(.1f,0);filter.process(.1f,1)}
        repeat(100){assertEquals(fresh.process(.1f,0),filter.process(.1f,0),0f);fresh.process(.1f,1);filter.process(.1f,1)}
    }

    @Test
    fun livePreampTransitionAndExactBypass(){
        Equalizer.set(false,emptyList(),null)
        val f=EqFilter(48000,2);f.update()
        Equalizer.set(true,emptyList(),null,ParametricEq(emptyList(),-12f));f.update()
        var last=.5f
        repeat(1440){
            val l=f.process(.5f,0);val r=f.process(-.5f,1)
            assertEquals(l,-r,0f)
            assertTrue(kotlin.math.abs(last-l)<.001f);last=l
        }
        assertEquals(.1255943f,f.process(.5f,0),.0001f);f.process(-.5f,1)
        Equalizer.set(false,emptyList(),null);f.update()
        assertTrue(f.active)
        repeat(1440){f.process(.5f,0);f.process(-.5f,1)}
        assertTrue(!f.active)
        assertEquals(.5f,f.process(.5f,0),0f)
    }

    @Test
    fun switchingPresetMidBufferKeepsTheSameBuffer() {
        for (start in listOf(false, true)) {
            Equalizer.set(start, List(10) { 6f }, null)
            val slow = SlowSink()
            val sink = eqSink(slow)
            val buffer = pcm(1024)
            var toggles = 0
            while (!sink.handleBuffer(buffer, 0, 1)) {
                // A preset change lands between two calls for the same buffer.
                toggles++
                Equalizer.set(!Equalizer.enabled, List(10) { 6f }, null)
            }
            assertTrue(toggles > 0)
            assertEquals(0, buffer.remaining())
            // The next buffer is decided afresh and also completes.
            val next = pcm(256)
            while (!sink.handleBuffer(next, 0, 1)) Unit
            assertEquals(0, next.remaining())
        }
    }
}
