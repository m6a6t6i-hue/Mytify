package pl.mytify.mytify

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioMixerAttributes
import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi

/** Opt-in platform mixer preference, not a raw USB driver.
 * The initial implementation accepts only exact stereo PCM16 configurations.
 * No fallback to shared mode while armed. No software gain or DSP is permitted.
 */
@UnstableApi
internal class UsbDirect(private val context:Context,private val fail:(String)->Unit) {
    private val attributes=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    @Volatile private var device:AudioDeviceInfo?=null
    @Volatile var state="off"
        private set
    @Volatile private var volume=0f
    @Volatile private var configured=false
    @Volatile private var rate=0
    val armed get()=device!=null
    val requestedRate get()=rate
    fun volume(value:Float){volume=value}
    fun compatibleControls()=volume==1f && !Equalizer.enabled && ReplayGain.mode==ReplayGainMode.OFF
    @Synchronized fun arm(d:AudioDeviceInfo, userVolume:Float) {
        check(Build.VERSION.SDK_INT>=34){"Requires Android 14"}
        volume=userVolume
        check(compatibleControls()){"Set Mytify volume to 100%, disable EQ and ReplayGain, and use external volume control"}
        clear()
        device=d;configured=false;rate=0;state="armed"
    }
    @Synchronized fun clear() {
        val old=device
        device=null;configured=false;rate=0;state="off"
        if(old!=null && Build.VERSION.SDK_INT>=34)clearPreference(old)
    }
    @android.annotation.TargetApi(34)
    private fun clearPreference(d:AudioDeviceInfo) {
        runCatching { UsbAudio.manager(context).clearPreferredMixerAttributes(attributes,d) }
    }
    @Synchronized fun reject(message:String) {
        if(!armed || state=="blocked")return
        configured=false;state="blocked"
        fail(message)
    }
    @Synchronized fun configure(format:Format) {
        val d=device ?: return
        if(state=="blocked")return
        configured=false
        if(!compatibleControls() || !eligible(format.sampleRate,format.channelCount,format.pcmEncoding)){
            reject("USB direct requires unmodified stereo PCM16 and unity gain")
            return
        }
        if(Build.VERSION.SDK_INT<34 || !request(d,format.sampleRate)){
            reject("USB DAC did not accept the exact PCM mixer format")
            return
        }
        rate=format.sampleRate;configured=true;state="requested"
    }
    @android.annotation.TargetApi(34)
    private fun request(d:AudioDeviceInfo,rate:Int):Boolean=runCatching {
        val manager=UsbAudio.manager(context)
        val match=manager.getSupportedMixerAttributes(d).firstOrNull {
            it.mixerBehavior==AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
            it.format.sampleRate==rate && it.format.channelCount==2 &&
            it.format.encoding==AudioFormat.ENCODING_PCM_16BIT &&
            it.format.channelMask==AudioFormat.CHANNEL_OUT_STEREO
        } ?: return false
        manager.setPreferredMixerAttributes(attributes,d,match) &&
            manager.getPreferredMixerAttributes(attributes,d)==match
    }.getOrDefault(false)
    /** A configuration accepted by Android is not evidence of physical routing. */
    fun allowBuffer():Boolean {
        if(!armed)return true
        if(state=="blocked")return false
        if(!configured || !compatibleControls()){
            reject("USB direct stopped: format or audio controls changed")
            return false
        }
        return true
    }
    companion object {
        fun eligible(rate:Int,channels:Int,encoding:Int)=rate in 8000..384000 && channels==2 && encoding==C.ENCODING_PCM_16BIT
    }
}
