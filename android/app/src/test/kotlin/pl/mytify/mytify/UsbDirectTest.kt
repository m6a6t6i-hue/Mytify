package pl.mytify.mytify
import androidx.media3.common.C
import android.media.AudioFormat
import org.junit.Assert.*
import org.junit.Test
class UsbDirectTest {
    @Test fun exactIntegerPcmPolicy(){
        assertTrue(UsbDirect.eligible(44100,2,C.ENCODING_PCM_16BIT))
        assertTrue(UsbDirect.eligible(48000,2,C.ENCODING_PCM_16BIT))
        assertFalse(UsbDirect.eligible(48000,1,C.ENCODING_PCM_16BIT))
        assertFalse(UsbDirect.eligible(48000,2,C.ENCODING_PCM_FLOAT))
        assertTrue(UsbDirect.eligible(96000,2,C.ENCODING_PCM_24BIT))
        assertTrue(UsbDirect.eligible(192000,2,C.ENCODING_PCM_32BIT))
    }
    @Test fun neverAcceptPostProcessorConversion(){
        val stereo=AudioFormat.CHANNEL_OUT_STEREO
        assertTrue(UsbDirect.matches(96000,C.ENCODING_PCM_24BIT,96000,C.ENCODING_PCM_24BIT,stereo))
        assertFalse(UsbDirect.matches(96000,C.ENCODING_PCM_24BIT,96000,C.ENCODING_PCM_FLOAT,stereo))
        assertFalse(UsbDirect.matches(192000,C.ENCODING_PCM_32BIT,192000,C.ENCODING_PCM_16BIT,stereo))
        assertFalse(UsbDirect.matches(96000,C.ENCODING_PCM_24BIT,48000,C.ENCODING_PCM_24BIT,stereo))
    }
}
