package pl.mytify.mytify

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.nio.ByteBuffer

internal interface Pcm32Source:AutoCloseable {
    val rate:Int
    val frames:Long
    val remainingFrames:Long
    fun read(target:ByteBuffer):Int
    fun skipFrames(count:Long)
    companion object {
        fun open(context:Context,uri:Uri):Pcm32Source {
            val stream=BufferedInputStream(context.contentResolver.openInputStream(uri) ?: error("Cannot open local audio"))
            try{
                stream.mark(4)
                val magic=ByteArray(4)
                var n=0
                while(n<4){val got=stream.read(magic,n,4-n);if(got<=0)break;n+=got}
                stream.reset()
                if(n==4 && magic.contentEquals("fLaC".toByteArray(Charsets.US_ASCII))){
                    stream.close()
                    return NativeFlac32.open(context,uri)
                }
                return IntegerPcm32.open(stream)
            }catch(e:Throwable){stream.close();throw e}
        }
    }
}

/** JNI owns a duplicate whole-file descriptor and an integer libFLAC decoder.
 * Only the native PCM32 worker calls these methods. No codec or network fallback.
 */
internal class NativeFlac32 private constructor(private var handle:Long,override val rate:Int,override val frames:Long):Pcm32Source{
    private var pos=0L
    override val remainingFrames get()=frames-pos
    override fun read(target:ByteBuffer):Int{
        check(handle!=0L)
        if(remainingFrames==0L)return 0
        val want=minOf(65536,target.remaining()/8*8,(remainingFrames.coerceAtMost(8192)*8).toInt())
        if(want==0)return 0
        require(target.isDirect)
        val n=nativeRead(handle,target,target.position(),want)
        check(n>0 && n<=want && n%8==0){"Invalid or corrupt FLAC32 stream"}
        target.position(target.position()+n);pos+=n/8
        return n
    }
    override fun skipFrames(count:Long){
        require(count in 0..remainingFrames)
        check(handle!=0L && nativeSeek(handle,pos+count)){"FLAC32 seek failed"}
        pos+=count
    }
    override fun close(){val old=handle;handle=0;if(old!=0L)nativeClose(old)}
    companion object {
        fun open(context:Context,uri:Uri):NativeFlac32{
            System.loadLibrary("mytify_flac32")
            val fd=context.contentResolver.openFileDescriptor(uri,"r") ?: error("No local FLAC descriptor")
            // Temporary owner calls the instance-native API, then transfers ownership.
            val probe=NativeFlac32(0,0,0)
            val h=fd.use{probe.nativeOpen(it.fd)}
            check(h!=0L){"Requires seekable native stereo FLAC with 32 valid bits"}
            try{
                val info=probe.nativeInfo(h)
                check(info.size==2 && info[0] in 8000..384000 && info[1]>0)
                return NativeFlac32(h,info[0].toInt(),info[1])
            }catch(e:Throwable){probe.nativeClose(h);throw e}
        }
    }
    private external fun nativeOpen(fd:Int):Long
    private external fun nativeInfo(handle:Long):LongArray
    private external fun nativeRead(handle:Long,target:ByteBuffer,offset:Int,size:Int):Int
    private external fun nativeSeek(handle:Long,frame:Long):Boolean
    private external fun nativeClose(handle:Long)
}
