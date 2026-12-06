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
    @Test fun ffmpegReference997Hz(){
        for(rate in listOf(44100,48000,96000))for(channels in 1..2){
            val m=LoudnessMeter(rate,channels)
            repeat(rate*3){i->
                val t=i.toDouble()/rate
                val fade=(min(t,3.0-t)*100).coerceIn(0.0,1.0)
                val x=(.1*fade*sin(2*PI*997*t)).toFloat()
                m.push(x,x)
            }
            assertEquals(if(channels==1)-23.0 else -20.0,m.result().lufs,.15)
        }
    }
    @Test fun measuredGainNeverOverridesEmbeddedTags(){
        val track=LoudnessResult(-24.0,.6f,6f)
        val album=LoudnessResult(-12.0,.9f,-6f)
        val embedded=ReplayGainTags(trackGain=-3f,trackPeak=.8f)
        val merged=LoudnessCache.merge(embedded,track,album)
        assertEquals(-3f,merged.trackGain!!,0f)
        assertEquals(.8f,merged.trackPeak!!,0f)
        assertEquals(-6f,merged.albumGain!!,0f)
        assertEquals(1f, LoudnessCache.merge(ReplayGainTags(),null,null).factor(ReplayGainMode.ALBUM),0f)
    }
    @Test fun pooledGate(){
        val album=LoudnessMeter.integrated(listOf(.1,.1,.001,.001),.8f)
        val loud=LoudnessMeter.integrated(listOf(.1,.1),.8f)
        assertEquals(loud.lufs,album.lufs,.0001)
    }
}
