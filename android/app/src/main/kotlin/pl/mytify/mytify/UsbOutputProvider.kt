package pl.mytify.mytify

import android.content.Context
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioOutput
import androidx.media3.exoplayer.audio.AudioOutputProvider
import androidx.media3.exoplayer.audio.AudioTrackAudioOutput
import androidx.media3.exoplayer.audio.AudioTrackAudioOutputProvider
import androidx.media3.exoplayer.audio.ForwardingAudioOutputProvider

/** The final output provider sees the actual post-processor PCM config.
 * The default Media3 provider may convert high-resolution integer PCM to float.
 * Only exact 24-bit integer -> float -> packed 24-bit representation is allowed.
 * Float cannot preserve arbitrary 32-bit integer samples, so that path stays blocked.
 */
@UnstableApi
internal class UsbOutputProvider(context:Context,private val direct:UsbDirect,private val routes:AudioRouteMonitor):
    ForwardingAudioOutputProvider(AudioTrackAudioOutputProvider.Builder(context).build()) {
    override fun getAudioOutput(config:AudioOutputProvider.OutputConfig):AudioOutput {
        val actual=direct.outputConfig(config)
        val output=super.getAudioOutput(actual)
        val track=(output as? AudioTrackAudioOutput)?.audioTrack
        routes.attach(track)
        if(!direct.armed)return output
        if(track==null){
            output.release()
            direct.reject("USB direct blocked: AudioTrack identity unavailable")
            throw AudioOutputProvider.InitializationException(IllegalStateException("USB Direct route unavailable"))
        }
        direct.attach(track)
        return if(Pcm24.canBridge(actual.encoding,config.encoding))Pcm24Bridge(output,direct,track)
        else GuardedUsbOutput(output,direct,track)
    }
}

/** Check at the final write, including retries, not only decoder buffer admission. */
@UnstableApi
internal class GuardedUsbOutput(output:AudioOutput,private val direct:UsbDirect,private val track:android.media.AudioTrack):
    androidx.media3.exoplayer.audio.ForwardingAudioOutput(output) {
    override fun write(buffer:java.nio.ByteBuffer,encodedAccessUnitCount:Int,presentationTimeUs:Long):Boolean {
        if(!direct.permitMusic(track))return false
        return super.write(buffer,encodedAccessUnitCount,presentationTimeUs)
    }
    override fun release(){direct.detach(track);super.release()}
    override fun canReuseAudioOutput(currentConfig:AudioOutputProvider.OutputConfig,newFormat:AudioOutputProvider.FormatConfig,newConfig:AudioOutputProvider.OutputConfig):Boolean=false
}
