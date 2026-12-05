package pl.mytify.mytify

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class LoudnessTest {
    private fun tone(rate:Int,channels:Int,amplitude:Float):LoudnessResult {
        val m=LoudnessMeter(rate,channels)
        for(i in 0 until rate*3){
            val x=(amplitude*sin(2*PI*997*i/rate)).toFloat()
            m.push(x,x)
        }
        return m.result()
    }
    @Test fun calibrationAndChannelWeights(){
        val mono=tone(48000,1,1f)
        assertEquals(-3.01,mono.lufs,.15)
        assertEquals(3.0103,tone(48000,2,1f).lufs-mono.lufs,.03)
        assertEquals(-6.0206,tone(48000,1,.5f).lufs-mono.lufs,.03)
        assertEquals(mono.lufs,tone(44100,1,1f).lufs,.15)
    }
    @Test fun pooledGate(){
        val album=LoudnessMeter.integrated(listOf(.1,.1,.001,.001),.8f)
        val loud=LoudnessMeter.integrated(listOf(.1,.1),.8f)
        assertEquals(loud.lufs,album.lufs,.0001)
    }
}
