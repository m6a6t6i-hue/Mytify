package pl.mytify.mytify

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/** Prototype integer-only AudioTrack writer. Not connected to the public player.
 * The controller must establish the exact BIT_PERFECT preference and user consent
 * before constructing it, and own audio focus, pause/seek, queue and preference cleanup.
 */
internal class IntegerUsbWriter(
    private val track:AudioTrack,
    private val deviceId:Int,
    private val cancel:AtomicBoolean,
):AutoCloseable {
    fun stream(source:IntegerPcm32,onFrames:(Long)->Unit){
        check(track.state==AudioTrack.STATE_INITIALIZED)
        check(track.sampleRate==source.rate && track.audioFormat==AudioFormat.ENCODING_PCM_32BIT && track.channelCount==2)
        val buffer=ByteBuffer.allocateDirect(65536).order(ByteOrder.LITTLE_ENDIAN)
        var frames=0L
        while(!cancel.get() && source.remainingFrames>0){
            buffer.clear()
            source.read(buffer)
            buffer.flip()
            while(buffer.hasRemaining() && !cancel.get()){
                // A missing route is not permission to send unity-gain samples.
                check(track.routedDevice?.id==deviceId){"USB route not confirmed"}
                val written=track.write(buffer,buffer.remaining(),AudioTrack.WRITE_NON_BLOCKING)
                check(written>=0 && written%8==0){"Invalid PCM32 write: $written"}
                if(written==0){Thread.sleep(2);continue}
                frames+=written/8
                onFrames(frames)
            }
        }
    }
    override fun close(){
        runCatching{track.pause()};runCatching{track.flush()};track.release()
    }
    companion object {
        /** Returns a paused AudioTrack. The caller must verify mixer preference,
         * start/routing handshake and drain the output before releasing it.
         */
        fun create(rate:Int,device:AudioDeviceInfo,cancel:AtomicBoolean):IntegerUsbWriter{
            check(Build.VERSION.SDK_INT>=34)
            require(UsbAudio.isUsb(device.type) && device.isSink)
            val minimum=AudioTrack.getMinBufferSize(rate,AudioFormat.CHANNEL_OUT_STEREO,AudioFormat.ENCODING_PCM_32BIT)
            check(minimum>0){"PCM32 unsupported"}
            val size=((maxOf(minimum,rate/10*8)+7)/8)*8
            val track=AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_32BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(size)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            try{
                check(track.state==AudioTrack.STATE_INITIALIZED && track.setPreferredDevice(device)){"Cannot select USB PCM32 output"}
                return IntegerUsbWriter(track,device.id,cancel)
            }catch(e:Exception){track.release();throw e}
        }
    }
}
