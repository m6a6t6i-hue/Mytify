package pl.mytify.mytify
import org.junit.Test
import org.junit.Assert.*
class AudioRouteMonitorTest {
 @Test fun stablePrivateIdentity(){
  val a=AudioRouteMonitor.bluetoothKey(8,"ab:cd:ef:12:34:56")
  assertNotNull(a)
  assertEquals(a,AudioRouteMonitor.bluetoothKey(8,"AB:CD:EF:12:34:56"))
  assertNotEquals(a,AudioRouteMonitor.bluetoothKey(8,"AB:CD:EF:12:34:57"))
  assertNotEquals(a,AudioRouteMonitor.bluetoothKey(26,"AB:CD:EF:12:34:56"))
  assertFalse(a!!.contains("AB:CD"))
 }
 @Test fun rejectsUnknownAndRedactedIdentities(){
  for(x in listOf("","Headphones","card=1;device=0","02:00:00:00:00:00","00:00:00:00:00:00","ff:ff:ff:ff:ff:ff"))
   assertNull(AudioRouteMonitor.bluetoothKey(8,x))
 }
}
