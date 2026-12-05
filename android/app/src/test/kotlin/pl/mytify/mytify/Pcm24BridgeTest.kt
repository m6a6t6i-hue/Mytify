package pl.mytify.mytify
import org.junit.Assert.*
import org.junit.Test
import androidx.media3.common.C
import java.nio.ByteBuffer
class Pcm24BridgeTest {
    @Test fun allSigned24BitSamplesRoundTripExactly(){
        for(i in -8388608..8388607){
            val value=i/8388608f
            if(Pcm24.unpack(value)!=i)fail("Mismatch at $i")
        }
    }
    @Test fun rejectUnrepresentableFloatAnd32BitSource(){
        assertNull(Pcm24.unpack(Float.NaN))
        assertNull(Pcm24.unpack(Float.POSITIVE_INFINITY))
        assertNull(Pcm24.unpack(1f))
        assertNull(Pcm24.unpack(1f/16777216f))
        assertTrue(Pcm24.canBridge(C.ENCODING_PCM_24BIT,C.ENCODING_PCM_FLOAT))
        assertFalse(Pcm24.canBridge(C.ENCODING_PCM_32BIT,C.ENCODING_PCM_FLOAT))
        assertFalse(Pcm24.canBridge(C.ENCODING_PCM_FLOAT,C.ENCODING_PCM_FLOAT))
    }
    @Test fun littleEndianPackingAndPartialConsumption(){
        val b=ByteBuffer.allocate(9)
        Pcm24.put(b,-8388608);Pcm24.put(b,8388607);Pcm24.put(b,-1)
        assertArrayEquals(byteArrayOf(0,0,-128,-1,-1,127,-1,-1,-1),b.array())
        assertEquals(0,Pcm24.consumedFloatBytes(2))
        assertEquals(4,Pcm24.consumedFloatBytes(3))
        assertEquals(8,Pcm24.consumedFloatBytes(6))
    }
}
