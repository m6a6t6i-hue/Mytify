package pl.mytify.mytify
import org.junit.Test
import org.junit.Assert.*
class UsbRouteGateTest {
 @Test fun noMusicUntilConfirmed(){
  val g=UsbRouteGate()
  assertEquals(UsbRouteGate.Result.WAIT,g.check(false,false,0))
  assertEquals(UsbRouteGate.Result.WAIT,g.check(false,true,10000))
  assertEquals(UsbRouteGate.Result.WAIT,g.check(false,true,12999))
  assertEquals(UsbRouteGate.Result.TIMEOUT,g.check(false,true,13000))
  g.reset()
  assertEquals(UsbRouteGate.Result.ALLOW,g.check(true,true,14000))
 }
 @Test fun pauseDoesNotConsumeStartupTimeout(){
  val g=UsbRouteGate()
  g.check(false,true,0)
  g.check(false,false,2500)
  assertEquals(UsbRouteGate.Result.WAIT,g.check(false,true,30000))
  assertEquals(UsbRouteGate.Result.ALLOW,g.check(true,true,31000))
 }
}
