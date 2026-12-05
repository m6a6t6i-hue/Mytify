package pl.mytify.mytify

import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Integer WAV32 input for the isolated USB output path. Never converts samples to float.
 * RIFF/WAVE PCM or WAVE_FORMAT_EXTENSIBLE integer PCM, stereo, 32 valid bits.
 * Reject RF64, compressed formats, float, ambiguous channel layouts and truncated frames.
 */
internal class IntegerPcm32 private constructor(
    private val input:InputStream,
    override val rate:Int,
    override val frames:Long,
):Pcm32Source {
    private val scratch=ByteArray(65536)
    private var remaining=frames*8
    override val remainingFrames get()=remaining/8
    override fun read(target:ByteBuffer):Int {
        val count=minOf(remaining,(target.remaining()/8*8).toLong()).toInt()
        if(count==0)return 0
        var left=count
        while(left>0){
            val n=minOf(left,scratch.size)
            readExact(input,scratch,n)
            target.put(scratch,0,n)
            left-=n;remaining-=n
        }
        return count
    }
    override fun skipFrames(count:Long){
        require(count in 0..remainingFrames)
        skipExact(input,count*8)
        remaining-=count*8
    }
    override fun close()=input.close()

    companion object {
        private fun readExact(input:InputStream,bytes:ByteArray,count:Int=bytes.size){
            var at=0
            while(at<count){
                val n=input.read(bytes,at,count-at)
                if(n<0)throw EOFException("Truncated WAV")
                if(n==0){val one=input.read();if(one<0)throw EOFException("Truncated WAV");bytes[at++]=one.toByte()}
                else at+=n
            }
        }
        private fun skipExact(input:InputStream,count:Long){
            var left=count
            while(left>0){
                val n=input.skip(left)
                if(n>0)left-=n
                else{if(input.read()<0)throw EOFException("Truncated WAV");left--}
            }
        }
        private fun u32(b:ByteBuffer)=b.int.toLong() and 0xffffffffL
        private fun u16(b:ByteBuffer)=b.short.toInt() and 0xffff
        private fun name(bytes:ByteArray,at:Int)=String(bytes,at,4,Charsets.US_ASCII)
        fun open(input:InputStream):IntegerPcm32{
            val header=ByteArray(12);readExact(input,header)
            require(name(header,0)=="RIFF" && name(header,8)=="WAVE"){"Expected RIFF/WAVE"}
            val size=u32(ByteBuffer.wrap(header,4,4).order(ByteOrder.LITTLE_ENDIAN))
            require(size>=4){"Invalid RIFF length"}
            var left=size-4
            var rate=0
            var seenFmt=false
            var chunks=0
            while(left>=8){
                require(++chunks<=4096){"Too many WAV chunks"}
                val h=ByteArray(8);readExact(input,h);left-=8
                val n=u32(ByteBuffer.wrap(h,4,4).order(ByteOrder.LITTLE_ENDIAN))
                val padded=n+(n and 1L)
                require(padded<=left){"WAV chunk exceeds RIFF"}
                when(name(h,0)){
                    "fmt "->{
                        require(!seenFmt && n in 16..4096){"Invalid WAV format chunk"}
                        val f=ByteArray(n.toInt());readExact(input,f)
                        val b=ByteBuffer.wrap(f).order(ByteOrder.LITTLE_ENDIAN)
                        val kind=u16(b);val channels=u16(b);val hz=u32(b);val bytesPerSecond=u32(b)
                        val align=u16(b);val bits=u16(b)
                        require(channels==2 && hz in 8000..384000 && bits==32 && align==8 && bytesPerSecond==hz*8){"Not stereo integer PCM32"}
                        if(kind==0xfffe){
                            require(n>=40 && u16(b)>=22 && u16(b)==32){"Not 32 valid bits"}
                            require(u32(b)==3L){"Unsupported channel layout"}
                            val guid=ByteArray(16);b.get(guid)
                            require(guid.contentEquals(byteArrayOf(1,0,0,0,0,0,16,0,-128,0,0,-86,0,56,-101,113))){"Not integer PCM subtype"}
                        }else require(kind==1){"Not integer PCM"}
                        rate=hz.toInt();seenFmt=true
                        if(n and 1L!=0L)skipExact(input,1)
                    }
                    "data"->{
                        require(seenFmt && n>0 && n%8==0L){"Invalid PCM32 data"}
                        return IntegerPcm32(input,rate,n/8)
                    }
                    else->skipExact(input,padded)
                }
                left-=padded
            }
            error("Missing WAV data")
        }
    }
}
