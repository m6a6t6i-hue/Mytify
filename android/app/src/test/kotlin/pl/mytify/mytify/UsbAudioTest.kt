package pl.mytify.mytify
import android.media.AudioDeviceInfo
import org.junit.Assert.*
import org.junit.Test
class UsbAudioTest {
    @Test fun onlyUsbOutputTypes(){
        assertTrue(UsbAudio.isUsb(AudioDeviceInfo.TYPE_USB_DEVICE))
        assertTrue(UsbAudio.isUsb(AudioDeviceInfo.TYPE_USB_HEADSET))
        assertFalse(UsbAudio.isUsb(AudioDeviceInfo.TYPE_BUILTIN_SPEAKER))
        assertFalse(UsbAudio.isUsb(AudioDeviceInfo.TYPE_BLUETOOTH_A2DP))
        assertTrue(UsbAudio.isId("android-usb:42"))
        assertFalse(UsbAudio.isId("auto"))
    }
}
