
package pl.mytify.mytify

internal data class OriginalAudioBlock(val bytes:ByteArray,val total:Long)
internal interface OriginalAudioSource{
    fun size(id:String,expected:Long=0):Long
    fun readBytes(id:String,start:Long,length:Int,expected:Long?):OriginalAudioBlock
}
