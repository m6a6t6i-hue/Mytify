package pl.mytify.mytify

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject

/** Explicit Android USB routing and reported capabilities; NOT a direct USB driver.
 * AudioDeviceInfo IDs are connection-scoped and must not be persisted as hardware IDs.
 */
internal object UsbAudio {
    fun manager(context:Context):AudioManager =
        context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    fun isUsb(type:Int):Boolean = type==AudioDeviceInfo.TYPE_USB_DEVICE ||
        type==AudioDeviceInfo.TYPE_USB_HEADSET || type==AudioDeviceInfo.TYPE_USB_ACCESSORY
    fun devices(context:Context):List<AudioDeviceInfo> =
        manager(context).getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter{it.isSink && isUsb(it.type)}
    fun id(device:AudioDeviceInfo)="android-usb:"+device.id
    fun isId(id:String)=id.startsWith("android-usb:")
    fun find(context:Context,id:String):AudioDeviceInfo?=devices(context).firstOrNull{this.id(it)==id}
    fun name(device:AudioDeviceInfo)=device.productName?.toString()?.takeIf{it.isNotBlank()} ?: "USB DAC"
    fun list(context:Context):List<JSONObject> = devices(context).map{obj("id" to id(it),"name" to name(it))}
    fun capabilities(context:Context,device:AudioDeviceInfo):JSONObject {
        val formats=if(Build.VERSION.SDK_INT>=34) supported(context,device) else null
        return obj("requested" to true,"routeVerified" to false,
            "rates" to JSONArray(device.sampleRates.filter{it>0}.distinct().sorted()),
            "channels" to JSONArray(device.channelCounts.filter{it>0}.distinct().sorted()),
            "encodings" to JSONArray(device.encodings.toList()),
            "bitPerfectFormats" to formats)
    }
    @android.annotation.TargetApi(34)
    private fun supported(context:Context,device:AudioDeviceInfo):JSONArray? = runCatching {
        JSONArray(manager(context).getSupportedMixerAttributes(device)
            .filter{it.mixerBehavior==AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT}
            .map{val f=it.format;obj("rate" to f.sampleRate,"encoding" to f.encoding,
                "channels" to f.channelCount)})
    }.getOrNull()
}
