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
 @Test fun silenceAndMono(){
  val m=OfflineTruePeak(1);m.push(0f,1f);assertEquals(0f,m.finish(),0f)
  val x=OfflineTruePeak(1);x.push(-.8f,0f);assertTrue(x.finish()>=.8f)
 }
}
