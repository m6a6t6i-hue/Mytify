package pl.mytify.mytify

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/** Prototype integer-only AudioTrack writer. Not connected to the public player.
 * The controller owns exact mixer preference, focus and explicit user consent.
 * All AudioTrack operations take place on one worker.
 */
internal class IntegerUsbWriter private constructor(
    private val track:AudioTrack,
    private val deviceId:Int,
    private val cancel:AtomicBoolean,
):AutoCloseable {
    private val clock=FrameClock()
    private var primed=0L
    private var submitted=0L
    private var paused=false
    private fun now()=SystemClock.elapsedRealtime()
    private fun head()=clock.update(track.playbackHeadPosition)
    private fun routed()=track.routedDevice?.id==deviceId
    private fun requireRoute(){check(routed()){"USB route not confirmed or lost"}}
    private fun active(){check(!cancel.get()){"PCM32 cancelled"}}

    /** AudioTrack may report no routed device before play(). Use zeros only
     * during the handshake. No music is ever submitted to an unknown route.
     */
    fun start(){
        active()
        check(track.playState!=AudioTrack.PLAYSTATE_PLAYING)
        val frames=minOf(track.bufferSizeInFrames,maxOf(1,track.sampleRate/20))
        val zero=ByteBuffer.allocateDirect(frames*8)
        val bytes=track.write(zero,zero.remaining(),AudioTrack.WRITE_NON_BLOCKING)
        check(bytes>=0 && bytes%8==0){"Cannot prime PCM32 output"}
        primed=bytes/8L
        track.play()
        val end=now()+2000
        while(!routed()){
            active()
            val actual=track.routedDevice
            check(actual==null || actual.id==deviceId){"Wrong USB route"}
            check(now()<end){"USB route handshake timed out"}
            Thread.sleep(5)
        }
    }

    private fun waitWhilePaused(pause:AtomicBoolean,verify:()->Unit){
        if(!pause.get())return
        track.pause();paused=true
        while(pause.get()){
            active();Thread.sleep(10)
        }
        active();verify();track.play();paused=false
        val end=now()+1000
        while(!routed()){
            active()
            val actual=track.routedDevice
            check(actual==null || actual.id==deviceId){"Wrong USB route after resume"}
            check(now()<end){"USB route lost on resume"}
            Thread.sleep(5)
        }
    }

    fun stream(source:IntegerPcm32,pause:AtomicBoolean,verify:()->Unit,onFrames:(Long)->Unit){
        check(track.state==AudioTrack.STATE_INITIALIZED)
        check(track.sampleRate==source.rate && track.audioFormat==AudioFormat.ENCODING_PCM_32BIT && track.channelCount==2)
        val buffer=ByteBuffer.allocateDirect(65536).order(ByteOrder.LITTLE_ENDIAN)
        var lastWrite=now()
        while(source.remainingFrames>0){
            active();verify()
            buffer.clear();source.read(buffer);buffer.flip()
            while(buffer.hasRemaining()){
                active()
                if(pause.get()){waitWhilePaused(pause,verify);lastWrite=now()}
                requireRoute();verify()
                val written=track.write(buffer,buffer.remaining(),AudioTrack.WRITE_NON_BLOCKING)
                check(written>=0 && written%8==0){"Invalid PCM32 write: $written"}
                if(written==0){
                    check(now()-lastWrite<2000){"PCM32 output stalled"}
                    Thread.sleep(2);continue
                }
                lastWrite=now();submitted+=written/8
                onFrames((head()-primed).coerceIn(0,submitted))
            }
        }
        // Submitted frames are not necessarily audible yet. Wait for hardware
        // head progress, including the initial silent frames, before releasing.
        var lastHead=head();var lastProgress=now()
        while(lastHead<primed+submitted){
            active()
            if(pause.get()){waitWhilePaused(pause,verify);lastProgress=now()}
            requireRoute();verify()
            val current=head()
            if(current>lastHead){lastHead=current;lastProgress=now()}
            check(now()-lastProgress<3000){"PCM32 drain stalled"}
            onFrames((lastHead-primed).coerceIn(0,submitted));Thread.sleep(5)
        }
        onFrames(submitted)
    }
    override fun close(){
        runCatching{track.pause()};runCatching{track.flush()};track.release()
    }
    companion object {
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

/** Android's playback head is an unsigned 32-bit counter, not a signed Int. */
internal class FrameClock {
    private var last=0L
    private var total=0L
    fun update(raw:Int):Long {
        val current=raw.toLong() and 0xffffffffL
        val delta=(current-last) and 0xffffffffL
        // A reset or backward jump is not a valid large advance.
        check(delta<=0x7fffffffL){"Unexpected audio playback head reset"}
        total+=delta;last=current;return total
    }
}
