package pl.mytify.mytify

import org.junit.Assert.assertEquals
import org.junit.Assert.fail
import org.junit.Test

class JellyfinRangesTest{
    @Test fun acceptsExactRange(){
        assertEquals(123L,JellyfinRanges.validate("bytes 0-0/123",0,0,null))
        assertEquals(123L,JellyfinRanges.validate("bytes 119-122/123",119,122,123))
    }
    @Test fun rejectsWrongOrUnknownRanges(){
        for(h in listOf(null,"bytes 1-3/123","bytes 0-2/123","bytes 0-3/*","bytes 0-3/124","bytes 0-3/3","items 0-3/123")){
            try{JellyfinRanges.validate(h,0,3,123);fail("Accepted $h")}
            catch(_:IllegalArgumentException){}
            catch(_:IllegalStateException){}
        }
    }
}
