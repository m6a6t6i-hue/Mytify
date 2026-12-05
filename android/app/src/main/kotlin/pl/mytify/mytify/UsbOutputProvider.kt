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
 * Reject such conversion in direct mode rather than silently accepting it.
 */
@UnstableApi
internal class UsbOutputProvider(context:Context,private val direct:UsbDirect):
    ForwardingAudioOutputProvider(AudioTrackAudioOutputProvider.Builder(context).build()) {
    override fun getAudioOutput(config:AudioOutputProvider.OutputConfig):AudioOutput {
        direct.checkOutput(config)
        val output=super.getAudioOutput(config)
        direct.attach((output as? AudioTrackAudioOutput)?.audioTrack)
        return output
    }
}
