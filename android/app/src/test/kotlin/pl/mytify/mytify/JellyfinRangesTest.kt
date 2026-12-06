package pl.mytify.mytify

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class JellyfinRangesTest{
    @Test fun acceptsExactRange(){
        assertEquals(123L,JellyfinRanges.validate("bytes 0-0/123",0,0,null))
        assertEquals(123L,JellyfinRanges.validate("bytes 119-122/123",119,122,123))
    }
    @Test fun plainHttpOnlyAtHome(){
        for((typed,url) in listOf("http://192.168.1.20:8096" to "http://192.168.1.20:8096/","192.168.1.20:8096" to "http://192.168.1.20:8096/",
            "nas.local:8096/jellyfin" to "http://nas.local:8096/jellyfin/","jellyfin" to "http://jellyfin/","music.example.com" to "https://music.example.com/","https://10.0.0.5" to "https://10.0.0.5/"))
            assertEquals(url,JellyfinSettings.cleanAddress(typed))
        for(bad in listOf("http://8.8.8.8","http://100.128.0.1","http://local.example.com","http://172.32.0.1","ftp://nas","http://u:p@nas","")){
            try{JellyfinSettings.cleanAddress(bad);fail("Accepted $bad")}catch(_:IllegalArgumentException){}
        }
    }
    @Test fun rejectsWrongOrUnknownRanges(){
        for(h in listOf(null,"bytes 1-3/123","bytes 0-2/123","bytes 0-3/*","bytes 0-3/124","bytes 0-3/3","items 0-3/123")){
            try{JellyfinRanges.validate(h,0,3,123);fail("Accepted $h")}
            catch(_:IllegalArgumentException){}
            catch(_:IllegalStateException){}
        }
    }
}
