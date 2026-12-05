package pl.mytify.mytify
import androidx.media3.common.C
import org.junit.Assert.*
import org.junit.Test
class UsbDirectTest {
    @Test fun exactInitialPcmPolicy(){
        assertTrue(UsbDirect.eligible(44100,2,C.ENCODING_PCM_16BIT))
        assertTrue(UsbDirect.eligible(48000,2,C.ENCODING_PCM_16BIT))
        assertFalse(UsbDirect.eligible(48000,1,C.ENCODING_PCM_16BIT))
        assertFalse(UsbDirect.eligible(48000,2,C.ENCODING_PCM_FLOAT))
        assertFalse(UsbDirect.eligible(48000,2,C.ENCODING_PCM_24BIT))
    }
}
