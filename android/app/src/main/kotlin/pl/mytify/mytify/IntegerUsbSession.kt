package pl.mytify.mytify

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean

/** Standalone PCM32 session controller. Not yet a MediaSession player.
 * The future caller must stop/release the existing player and its mixer
 * preference before explicit activation. Never start automatically.
 */
internal class IntegerUsbSession(context:Context) {
    private val app=context.applicationContext
    private val manager=UsbAudio.manager(app)
    private val attributes=AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    data class Status(val phase:String="idle",val rate:Int=0,val positionFrames:Long=0,val totalFrames:Long=0,val error:String?=null)
    @Volatile var status=Status()
        private set
    private class Job {
        val cancelled=AtomicBoolean(false)
        val paused=AtomicBoolean(false)
        @Volatile var reason:String?=null
    }
    @Volatile private var job:Job?=null
    val busy get()=job!=null

    @Synchronized fun start(uri:Uri,device:AudioDeviceInfo,startPositionMs:Long=0,consented:Boolean=false){
        check(Build.VERSION.SDK_INT>=34){"Requires Android 14"}
        check(consented){"External volume consent is required"}
        check(job==null){"PCM32 session already active"}
        require(uri.scheme=="content" || uri.scheme=="file"){"Local WAV required"}
        require(startPositionMs>=0)
        check(UsbAudio.isUsb(device.type) && device.isSink)
        check(!Equalizer.enabled && ReplayGain.mode==ReplayGainMode.OFF){"Disable EQ and ReplayGain"}
        val active=Job();job=active
        status=Status("opening")
        Thread({run(uri,device,startPositionMs,active)},"mytify-pcm32").start()
    }
    fun pause(){job?.paused?.set(true)}
    fun resume(){job?.paused?.set(false)}
    fun stop(){job?.cancelled?.set(true)}
    private fun checkActive(j:Job){
        check(!j.cancelled.get()){j.reason ?: "Stopped"}
        check(!Equalizer.enabled && ReplayGain.mode==ReplayGainMode.OFF){"Audio controls changed"}
    }
    @android.annotation.TargetApi(34)
    private fun run(uri:Uri,device:AudioDeviceInfo,startPositionMs:Long,j:Job){
        var lease:AudioMixerAttributes?=null
        var focus:AudioFocusRequest?=null
        var acquired=false
        var failure:String?=null
        try{
            checkActive(j)
            val stream=app.contentResolver.openInputStream(uri) ?: error("Cannot open WAV")
            stream.use { input ->
                IntegerPcm32.open(input).use { source ->
                    val startFrame=(startPositionMs.coerceAtMost(source.frames*1000/source.rate)*source.rate/1000).coerceIn(0,source.frames)
                    source.skipFrames(startFrame)
                    status=Status("opening",source.rate,startFrame,source.frames)
                    check(UsbAudio.find(app,UsbAudio.id(device))!=null){"USB DAC unavailable"}
                    val format=manager.getSupportedMixerAttributes(device).firstOrNull{
                        it.mixerBehavior==AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT &&
                        it.format.encoding==AudioFormat.ENCODING_PCM_32BIT &&
                        it.format.sampleRate==source.rate &&
                        it.format.channelMask==AudioFormat.CHANNEL_OUT_STEREO
                    } ?: error("Exact PCM32 mixer format unavailable")
                    // Never overwrite a preference that another player already owns.
                    check(manager.getPreferredMixerAttributes(attributes,device)==null){"Release previous mixer preference first"}
                    val request=AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                        .setAudioAttributes(attributes)
                        .setWillPauseWhenDucked(true)
                        .setOnAudioFocusChangeListener({ change ->
                            if(change!=AudioManager.AUDIOFOCUS_GAIN){
                                j.reason="Audio focus lost";j.cancelled.set(true)
                            }
                        },Handler(Looper.getMainLooper())).build()
                    focus=request
                    check(manager.requestAudioFocus(request)==AudioManager.AUDIOFOCUS_REQUEST_GRANTED){"Audio focus unavailable"}
                    acquired=true;checkActive(j)
                    check(manager.setPreferredMixerAttributes(attributes,device,format)){"USB mixer preference rejected"}
                    lease=format
                    check(manager.getPreferredMixerAttributes(attributes,device)==format){"USB mixer preference not confirmed"}
                    var lastVerify=0L
                    fun verify(){
                        checkActive(j)
                        val now=SystemClock.elapsedRealtime()
                        if(now-lastVerify>=250){
                            check(manager.getPreferredMixerAttributes(attributes,device)==format){"USB mixer preference lost"}
                            lastVerify=now
                        }
                    }
                    IntegerUsbWriter.create(source.rate,device,j.cancelled).use { writer ->
                        verify();writer.start()
                        status=Status("playing",source.rate,startFrame,source.frames)
                        writer.stream(source,j.paused,::verify){played ->
                            status=Status(if(j.paused.get())"paused" else "playing",source.rate,startFrame+played,source.frames)
                        }
                    }
                    status=Status("completed",source.rate,source.frames,source.frames)
                }
            }
        }catch(e:Exception){
            failure=if(j.cancelled.get())j.reason else e.message ?: "PCM32 session failed"
        }finally{
            // The writer is closed before clearing the preference.
            if(lease!=null)runCatching{
                if(manager.getPreferredMixerAttributes(attributes,device)==lease)
                    manager.clearPreferredMixerAttributes(attributes,device)
            }
            if(acquired)focus?.let{runCatching{manager.abandonAudioFocusRequest(it)}}
            synchronized(this){
                if(status.phase!="completed")
                    status=status.copy(phase=if(failure==null)"stopped" else "error",error=failure)
                if(job===j)job=null
            }
        }
    }
}
