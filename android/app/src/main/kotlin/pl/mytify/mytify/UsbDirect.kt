package pl.mytify.mytify

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import androidx.media3.exoplayer.audio.AudioOutputProvider
import android.os.Build
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.util.UnstableApi

/** Opt-in platform mixer preference, not a raw USB driver.
 * Accept only exact stereo integer PCM configurations; never infer precision from float.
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
    @Volatile private var encoding=0
    @Volatile private var output:AudioTrack?=null
    private val routeGate=UsbRouteGate()
    private var waitingForRoute=false
    @Volatile private var playbackRequested=false
    @Volatile var routeVerified=false
        private set
    val requestedBits get()=bits(encoding)
    val requestedEncoding get()=encoding
    @Volatile var repacked24=false
        private set
    val armed get()=device!=null
    val requestedRate get()=rate
    fun volume(value:Float){volume=value}
    fun compatibleControls()=volume==1f && !Equalizer.enabled && ReplayGain.mode==ReplayGainMode.OFF && HeadphoneCrossfeed.mode==0
    @Synchronized fun arm(d:AudioDeviceInfo, userVolume:Float) {
        check(Build.VERSION.SDK_INT>=34){"Requires Android 14"}
        volume=userVolume
        check(compatibleControls()){"Set Mytify volume to 100%, disable EQ, ReplayGain and Crossfeed, and use external volume control"}
        clear()
        device=d;configured=false;rate=0;encoding=0;output=null;routeVerified=false;state="armed";repacked24=false
    }
    @Synchronized fun clear() {
        val old=device
        waitingForRoute=false;playbackRequested=false;routeGate.reset()
        device=null;configured=false;rate=0;encoding=0;output=null;routeVerified=false;state="off";repacked24=false
        if(old!=null && Build.VERSION.SDK_INT>=34)clearPreference(old)
    }
    @android.annotation.TargetApi(34)
    private fun clearPreference(d:AudioDeviceInfo) {
        runCatching { UsbAudio.manager(context).clearPreferredMixerAttributes(attributes,d) }
    }
    @Synchronized fun reject(message:String) {
        if(!armed || state=="blocked")return
        configured=false;routeVerified=false;state="blocked"
        fail(message)
    }
    @Synchronized fun configure(format:Format) {
        val d=device ?: return
        if(state=="blocked")return
        configured=false;routeVerified=false;repacked24=false
        if(!compatibleControls() || !eligible(format.sampleRate,format.channelCount,format.pcmEncoding)){
            reject("USB direct requires unmodified stereo integer PCM and unity gain")
            return
        }
        if(Build.VERSION.SDK_INT<34 || !request(d,format.sampleRate,format.pcmEncoding)){
            reject("USB DAC did not accept the exact PCM mixer format")
            return
        }
        rate=format.sampleRate;encoding=format.pcmEncoding;configured=true;state="requested"
    }
    @android.annotation.TargetApi(34)
    private fun request(d:AudioDeviceInfo,rate:Int,encoding:Int):Boolean=runCatching {
        val manager=UsbAudio.manager(context)
        val match=manager.getSupportedMixerAttributes(d).firstOrNull {
            it.mixerBehavior==AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
            it.format.sampleRate==rate && it.format.channelCount==2 &&
            it.format.encoding==encoding &&
            it.format.channelMask==AudioFormat.CHANNEL_OUT_STEREO
        } ?: return false
        manager.setPreferredMixerAttributes(attributes,d,match) &&
            manager.getPreferredMixerAttributes(attributes,d)==match
    }.getOrDefault(false)
    /** Final output configuration check, after Media3's internal PCM processors. */
    @Synchronized fun outputConfig(config:AudioOutputProvider.OutputConfig):AudioOutputProvider.OutputConfig {
        if(!armed)return config
        if(state!="blocked" && configured && !config.isOffload && !config.isTunneling && !config.usePlaybackParameters && config.sampleRate==rate && config.channelMask==AudioFormat.CHANNEL_OUT_STEREO && Pcm24.canBridge(encoding,config.encoding)){
            // Same number of stereo frames; 8 bytes float -> 6 bytes packed PCM24.
            val size=(config.bufferSize/8)*6
            val minSize=AudioTrack.getMinBufferSize(rate,AudioFormat.CHANNEL_OUT_STEREO,AudioFormat.ENCODING_PCM_24BIT_PACKED)
            if(minSize>0 && size>0){
                repacked24=true
                val aligned=((maxOf(size,minSize)+5)/6)*6
                return config.buildUpon().setEncoding(C.ENCODING_PCM_24BIT).setBufferSize(aligned).build()
            }
        }
        if(state=="blocked" || !configured || config.isOffload || config.isTunneling || config.usePlaybackParameters || !matches(rate,encoding,config.sampleRate,config.encoding,config.channelMask)){
            reject("USB direct blocked: Media3 changed the output PCM format")
            throw AudioOutputProvider.InitializationException(IllegalStateException("USB Direct output format mismatch"))
        }
        repacked24=false
        return config
    }
    @Synchronized fun attach(track:AudioTrack?){output=track;routeVerified=false;waitingForRoute=false;routeGate.reset()}
    @Synchronized fun detach(track:AudioTrack?){if(output===track){output=null;routeVerified=false;waitingForRoute=false;routeGate.reset()}}
    /** Poll actual AudioTrack instead of equating requested routing with actual routing. */
    @Synchronized fun observeRoute():Boolean {
        if(!armed)return true
        val track=output ?: return true
        if(track.state!=AudioTrack.STATE_INITIALIZED){
            if(routeVerified){reject("USB direct blocked: confirmed output became unavailable");return false}
            return true
        }
        val actual=track.routedDevice
        if(actual==null && routeVerified){reject("USB direct blocked: confirmed DAC route disappeared");return false}
        routeVerified=actual!=null && actual.id==device?.id
        if(actual!=null && !routeVerified){reject("USB direct blocked: actual output is not the selected DAC");return false}
        return state!="blocked"
    }
    /** A configuration accepted by Android is not evidence of physical routing. */
    fun allowBuffer():Boolean {
        if(!armed)return true
        if(state=="blocked")return false
        if(!configured || !compatibleControls()){
            reject("USB direct stopped: format or audio controls changed")
            return false
        }
        return observeRoute()
    }
    /** Poll playback intent as well as AudioTrack state: Media3 may wait for a
     * first write before play(), so hardware PLAYSTATE alone cannot bound startup. */
    @Synchronized fun pollStartup(requested:Boolean) {
        playbackRequested=requested
        if(!armed || !observeRoute() || !waitingForRoute)return
        val result=routeGate.check(routeVerified,requested,android.os.SystemClock.elapsedRealtime())
        if(result==UsbRouteGate.Result.TIMEOUT)reject("USB direct blocked: DAC route not confirmed before playback")
        if(result==UsbRouteGate.Result.ALLOW)waitingForRoute=false
    }
    /** Final-write gate. No music before OS reports the selected DAC.
     * Do not call AudioTrack.play() or inject frames behind Media3's clock.
     * If a platform requires writes before it reports a route, fail closed.
     */
    @Synchronized fun permitMusic(track:AudioTrack?):Boolean {
        if(!armed || !allowBuffer())return false
        if(track==null || track!==output){
            reject("USB direct blocked: output identity unavailable or changed")
            return false
        }
        waitingForRoute=!routeVerified
        val result=routeGate.check(
            confirmed=routeVerified,
            playing=playbackRequested || track.playState==AudioTrack.PLAYSTATE_PLAYING,
            nowMs=android.os.SystemClock.elapsedRealtime()
        )
        if(result==UsbRouteGate.Result.TIMEOUT){
            reject("USB direct blocked: DAC route not confirmed before playback")
        }
        return result==UsbRouteGate.Result.ALLOW
    }
    companion object {
        fun bits(encoding:Int)=when(encoding){C.ENCODING_PCM_16BIT->16;C.ENCODING_PCM_24BIT->24;C.ENCODING_PCM_32BIT->32;else->0}
        fun eligible(rate:Int,channels:Int,encoding:Int)=rate in 8000..384000 && channels==2 && bits(encoding)!=0
        fun matches(rate:Int,encoding:Int,actualRate:Int,actualEncoding:Int,mask:Int)=rate==actualRate && encoding==actualEncoding && mask==AudioFormat.CHANNEL_OUT_STEREO && bits(encoding)!=0
    }
}
