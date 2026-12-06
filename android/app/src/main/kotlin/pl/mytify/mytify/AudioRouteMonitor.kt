package pl.mytify.mytify

import android.media.AudioDeviceInfo
import android.media.AudioTrack
import android.os.Build
import java.security.MessageDigest
import java.util.Locale

/** Observe the actual Media3 AudioTrack, never the list of connected devices.
 * Address-derived profile keys stay local; no raw Bluetooth address is exposed.
 * USB bus paths, analog ports and display names are not stable headphone identities.
 */
internal class AudioRouteMonitor {
    @Volatile private var output:AudioTrack?=null
    fun attach(track:AudioTrack?){output=track}
    data class Route(val name:String,val profileId:String?,val kind:String)
    fun current():Route?=runCatching {
        val track=output ?: return null
        if(track.state!=AudioTrack.STATE_INITIALIZED)return null
        val d=track.routedDevice ?: return null
        val kind=when(d.type){
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLE_HEADSET,AudioDeviceInfo.TYPE_BLE_SPEAKER,
            AudioDeviceInfo.TYPE_HEARING_AID -> "Bluetooth"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired"
            AudioDeviceInfo.TYPE_USB_DEVICE,AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Built-in"
            else -> "Other"
        }
        val address=if(Build.VERSION.SDK_INT>=28 && kind=="Bluetooth")d.address else ""
        val key=if(kind=="Bluetooth") bluetoothKey(d.type,address) else null
        if(output!==track)return null
        Route(d.productName?.toString()?.takeIf{it.isNotBlank()} ?: kind,key,kind)
    }.getOrNull()
    companion object {
        fun bluetoothKey(type:Int,address:String):String? {
            val mac=address.trim().uppercase(Locale.ROOT)
            if(!mac.matches(Regex("([0-9A-F]{2}:){5}[0-9A-F]{2}")))return null
            if(mac in listOf("00:00:00:00:00:00","02:00:00:00:00:00","FF:FF:FF:FF:FF:FF"))return null
            val bytes=MessageDigest.getInstance("SHA-256").digest("$type:$mac".toByteArray(Charsets.UTF_8))
            return "android-route:bt:"+bytes.joinToString(""){ "%02x".format(it.toInt() and 255) }
        }
    }
}
