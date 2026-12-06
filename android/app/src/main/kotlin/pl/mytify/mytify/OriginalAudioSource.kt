
package pl.mytify.mytify

internal data class OriginalAudioBlock(val bytes:ByteArray,val total:Long)
internal interface OriginalAudioSource{
    fun size(id:String,expected:Long=0):Long
    fun readBytes(id:String,start:Long,length:Int,expected:Long?):OriginalAudioBlock
}

/** Bounded, exact-length reader shared by original-file network downloads.
 * No conversion, no implicit full-file fallback, no reads outside the initial length.
 */
internal fun OriginalAudioSource.originalInput(id:String,total:Long,offset:Long=0):java.io.InputStream{
    require(total>0&&offset in 0..total)
    val source=this
    return object:java.io.InputStream(){
        private var position=offset
        private var block=ByteArray(0)
        private var blockStart=offset
        private var closed=false
        override fun read():Int{
            val b=ByteArray(1)
            return if(read(b,0,1)<0)-1 else b[0].toInt() and 255
        }
        override fun read(b:ByteArray,off:Int,len:Int):Int{
            if(off<0||len<0||off>b.size-len)throw IndexOutOfBoundsException()
            if(closed)throw java.io.IOException("Original audio stream closed")
            if(len==0)return 0
            if(position==total)return -1
            if(position-blockStart>=block.size){
                val want=minOf(524288L,total-position).toInt()
                val next=try{source.readBytes(id,position,want,total)}catch(e:Exception){
                    throw java.io.IOException("Original audio read failed",e)
                }
                if(next.total!=total||next.bytes.size!=want)throw java.io.IOException("Incomplete original audio block")
                block=next.bytes
                blockStart=position
            }
            val at=(position-blockStart).toInt()
            val n=minOf(len,block.size-at)
            System.arraycopy(block,at,b,off,n)
            position+=n
            return n
        }
        override fun close(){closed=true;block=ByteArray(0)}
    }
}
