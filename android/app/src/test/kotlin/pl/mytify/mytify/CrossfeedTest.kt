package pl.mytify.mytify
import org.junit.Test
import org.junit.Assert.*
class CrossfeedTest {
 @Test fun exactOffAndSymmetry() {
  val a=CrossfeedFilter(48000); val b=CrossfeedFilter(48000)
  a.process(.3f,-.7f);assertEquals(.3f,a.left,0f);assertEquals(-.7f,a.right,0f)
  a.set(2);b.set(2)
  repeat(4800){a.process(1f,0f);b.process(0f,1f);assertEquals(a.left,b.right,0f);assertEquals(a.right,b.left,0f)}
  assertEquals(.22f,a.right,.001f)
  repeat(4800){a.process(.5f,.5f)};assertEquals(.5f,a.left,.001f);assertEquals(.5f,a.right,.001f)
  a.set(0);repeat(2000){a.process(0f,0f)};assertFalse(a.active)
  a.process(.3f,-.7f);assertEquals(.3f,a.left,0f)
 }
}
