package pl.mytify.mytify
import org.junit.Test
import org.junit.Assert.*
import kotlin.math.*
class OfflineTruePeakTest {
 @Test fun intersamplePeakAndFinish(){
  val m=OfflineTruePeak(2)
  repeat(4800){i->m.push(.1f,sin(PI/2*i+PI/4).toFloat())}
  val p=m.finish();assertTrue(p in .99f..1.12f);assertEquals(p,m.finish(),0f)
 }
 @Test fun ffmpegReferenceFadedTones(){
  for(rate in listOf(44100,48000,96000)){
   for((relative,phase,reference) in listOf(Triple(.25,PI/4,-1.9),Triple(.4,.37,if(rate==96000)-2.0 else -1.9),Triple(.49,.37,-1.9))){
    val m=OfflineTruePeak(2)
    repeat(rate*3){i->
     val t=i.toDouble()/rate
     val fade=(min(t,3.0-t)*100).coerceIn(0.0,1.0)
     val x=(.8*fade*sin(2*PI*relative*i+phase)).toFloat()
     m.push(x,x)
    }
    assertEquals(reference,20*log10(m.finish().toDouble()),.2)
   }
  }
 }
 @Test fun silenceAndMono(){
  val m=OfflineTruePeak(1);m.push(0f,1f);assertEquals(0f,m.finish(),0f)
  val x=OfflineTruePeak(1);x.push(-.8f,0f);assertTrue(x.finish()>=.8f)
 }
}
