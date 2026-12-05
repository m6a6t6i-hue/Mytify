package pl.mytify.mytify
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

class IntegerPcm32Test {
    private val values=intArrayOf(Int.MIN_VALUE,Int.MAX_VALUE,0x12345679,-1,1,-123456789)
    private fun wav(kind:Int=1,bits:Int=32):ByteArray {
        val b=ByteBuffer.allocate(44+values.size*4).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(b.capacity()-8).put("WAVEfmt ".toByteArray()).putInt(16)
        b.putShort(kind.toShort()).putShort(2).putInt(96000).putInt(96000*8).putShort(8).putShort(bits.toShort())
        b.put("data".toByteArray()).putInt(values.size*4)
        values.forEach{b.putInt(it)}
        return b.array()
    }
    @Test fun preservesLowBitsAndSignedExtremes(){
        IntegerPcm32.open(ByteArrayInputStream(wav())).use{source->
            assertEquals(96000,source.rate)
            assertEquals(3L,source.frames)
            val b=ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(24,source.read(b))
            b.flip()
            val out=IntArray(6){b.int}
            assertArrayEquals(values,out)
            assertEquals(0,source.read(b))
        }
    }
    @Test fun alignedReadsAndSeek(){
        IntegerPcm32.open(ByteArrayInputStream(wav())).use{source->
            source.skipFrames(1)
            val b=ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(8,source.read(b));b.flip()
            assertEquals(values[2],b.int);assertEquals(values[3],b.int)
            assertEquals(1L,source.remainingFrames)
        }
    }
    @Test fun rejectsFloatAndTruncatedData(){
        assertThrows(IllegalArgumentException::class.java){IntegerPcm32.open(ByteArrayInputStream(wav(kind=3)))}
        assertThrows(IllegalArgumentException::class.java){IntegerPcm32.open(ByteArrayInputStream(wav(bits=24)))}
        IntegerPcm32.open(ByteArrayInputStream(wav().dropLast(1).toByteArray())).use{source->
            assertThrows(java.io.EOFException::class.java){source.read(ByteBuffer.allocate(24))}
        }
    }
}
