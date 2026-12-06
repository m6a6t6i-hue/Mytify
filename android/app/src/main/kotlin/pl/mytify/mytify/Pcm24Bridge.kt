package pl.mytify.mytify

import java.nio.ByteBuffer
import java.nio.ByteOrder
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.ForwardingAudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.C

/** Every signed 24-bit integer divided by 2^23 is exactly representable in float32.
 * Only accept samples on that exact grid; never round, clip or dither.
 * This is a reversible representation change, NOT recovery of 32-bit precision.
 */
internal object Pcm24 {
    fun unpack(sample:Float):Int? {
        val x=sample.toDouble()*8388608.0
        if(!x.isFinite() || x < -8388608.0 || x > 8388607.0)return null
        val i=x.toInt()
        return if(i.toDouble()==x)i else null
    }
    fun put(buffer:ByteBuffer,i:Int) {
        buffer.put(i.toByte()).put((i shr 8).toByte()).put((i shr 16).toByte())
    }
    fun canBridge(source:Int,processed:Int)=source==C.ENCODING_PCM_24BIT && processed==C.ENCODING_PCM_FLOAT
    /** Convert a partial write in packed bytes to complete float samples. */
    fun consumedFloatBytes(packedBytes:Int)=packedBytes/3*4
}

/** Preserve Media3's buffer identity/partial-write contract and frame timestamps. */
@UnstableApi
internal class Pcm24Bridge(output:AudioOutput,private val direct:UsbDirect,private val track:android.media.AudioTrack):
    ForwardingAudioOutput(output) {
    private var source:ByteBuffer?=null
    private var start=0
    private var packed=ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder())
    override fun write(buffer:ByteBuffer,encodedAccessUnitCount:Int,presentationTimeUs:Long):Boolean {
        if(!direct.permitMusic(track))return false
        if(source!==buffer){
            val bytes=buffer.remaining()
            if(bytes%8!=0){
                direct.reject("USB Direct: incomplete stereo float frame");return false
            }
            val need=bytes/4*3
            if(packed.capacity()<need)packed=ByteBuffer.allocateDirect(need).order(ByteOrder.nativeOrder())
            packed.clear()
            val read=buffer.duplicate().order(ByteOrder.nativeOrder())
            while(read.hasRemaining()){
                val sample=Pcm24.unpack(read.float)
                if(sample==null){
                    direct.reject("USB Direct: float sample is not exact PCM24");return false
                }
                Pcm24.put(packed,sample)
            }
            packed.flip()
            source=buffer;start=buffer.position()
        }
        val done=super.write(packed,encodedAccessUnitCount,presentationTimeUs)
        buffer.position(minOf(buffer.limit(),start+Pcm24.consumedFloatBytes(packed.position())))
        if(done){buffer.position(buffer.limit());source=null}
        return done
    }
    override fun flush(){source=null;super.flush()}
    override fun release(){source=null;direct.detach(track);super.release()}
    // Never reuse a bridged output for a different source encoding or rate.
    override fun canReuseAudioOutput(currentConfig:AudioOutputProvider.OutputConfig,newFormat:AudioOutputProvider.FormatConfig,newConfig:AudioOutputProvider.OutputConfig):Boolean=false
}
