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
internal class UsbOutputProvider(context:Context,private val direct:UsbDirect):
    ForwardingAudioOutputProvider(AudioTrackAudioOutputProvider.Builder(context).build()) {
    override fun getAudioOutput(config:AudioOutputProvider.OutputConfig):AudioOutput {
        val actual=direct.outputConfig(config)
        val output=super.getAudioOutput(actual)
        direct.attach((output as? AudioTrackAudioOutput)?.audioTrack)
        return if(direct.armed && Pcm24.canBridge(actual.encoding,config.encoding))Pcm24Bridge(output,direct)
        else if(direct.armed) GuardedUsbOutput(output,direct) else output
    }
}

/** Check at the final write, including retries, not only decoder buffer admission. */
@UnstableApi
internal class GuardedUsbOutput(output:AudioOutput,private val direct:UsbDirect):
    androidx.media3.exoplayer.audio.ForwardingAudioOutput(output) {
    override fun write(buffer:java.nio.ByteBuffer,encodedAccessUnitCount:Int,presentationTimeUs:Long):Boolean {
        if(!direct.armed || !direct.allowBuffer())return false
        return super.write(buffer,encodedAccessUnitCount,presentationTimeUs)
    }
    override fun canReuseAudioOutput(currentConfig:AudioOutputProvider.OutputConfig,newFormat:AudioOutputProvider.FormatConfig,newConfig:AudioOutputProvider.OutputConfig):Boolean=false
}
