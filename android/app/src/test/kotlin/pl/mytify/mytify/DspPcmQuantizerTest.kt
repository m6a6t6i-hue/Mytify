package pl.mytify.mytify
import org.junit.Test
import org.junit.Assert.*
class DspPcmQuantizerTest {
 @Test fun exactGridAndSilence() {
  val q=DspPcmQuantizer()
  for(i in -32768..32767) assertEquals(i,q.quantize(i/32768.0,16))
  for(i in listOf(Int.MIN_VALUE,-16777217,-1,0,1,16777217,Int.MAX_VALUE)) assertEquals(i,q.quantize(i/2147483648.0,32))
  for(i in listOf(-8388608,-1,0,1,8388607)) assertEquals(i,q.quantize(i/8388608.0,24))
 }
 @Test fun boundsAndRounding() {
  val q=DspPcmQuantizer()
  assertEquals(32767,q.quantize(1.5,16))
  assertEquals(-32768,q.quantize(-1.5,16))
  assertEquals(0,q.quantize(Double.NaN,16))
  assertEquals(1,q.quantize(0.5/32768.0,16,false))
  assertEquals(-1,q.quantize(-0.5/32768.0,16,false))
  repeat(1000){assertTrue(kotlin.math.abs(q.quantize(8192.25/32768.0,16)-8192)<=1)}
 }
}
