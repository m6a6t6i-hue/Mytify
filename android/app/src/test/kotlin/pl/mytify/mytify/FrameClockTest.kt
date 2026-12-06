package pl.mytify.mytify
import org.junit.Assert.*
import org.junit.Test
class FrameClockTest {
    @Test fun unsignedWrap(){
        val clock=FrameClock()
        assertEquals(0x7fffffffL,clock.update(0x7fffffff))
        assertEquals(0xfffffffeL,clock.update(-2))
        assertEquals(0x100000003L,clock.update(3))
    }
    @Test fun rejectBackwardReset(){
        val clock=FrameClock();clock.update(100)
        assertThrows(IllegalStateException::class.java){clock.update(0)}
    }
}
