package pl.mytify.mytify

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSpec
import java.io.IOException

/** Media3 source of an original Jellyfin file. The future router will supply
 * authenticated clients from the credential store, never from a playback URL.
 * Read-ahead is bounded, no fallback to a full file or a converted stream.
 */
@UnstableApi
internal class JellyfinDataSource(
    private val client:OriginalAudioSource,
    private val itemId:String,
    private val expectedSize:Long=0,
):BaseDataSource(true){
    private var uri:Uri?=null
    private var opened=false
    private var size=0L
    private var position=0L
    private var remaining=0L
    private var blockStart=0L
    private var block=ByteArray(0)
    private fun <T> io(action:()->T):T{
        try{return action()}catch(e:IOException){throw e}
        catch(e:Exception){throw IOException(e.message?:"Jellyfin audio read failed",e)}
    }
    override fun open(dataSpec:DataSpec):Long{
        check(!opened)
        uri=dataSpec.uri
        transferInitializing(dataSpec)
        size=io{client.size(itemId,expectedSize)}
        if(dataSpec.position<0||dataSpec.position>size)throw IOException("Jellyfin seek outside file")
        position=dataSpec.position
        remaining=if(dataSpec.length==C.LENGTH_UNSET.toLong())size-position else minOf(dataSpec.length,size-position)
        block=ByteArray(0)
        opened=true
        transferStarted(dataSpec)
        return remaining
    }
    override fun read(target:ByteArray,offset:Int,length:Int):Int{
        if(length==0)return 0
        if(remaining==0L)return C.RESULT_END_OF_INPUT
        if(!opened)throw IOException("Jellyfin source is closed")
        if(position<blockStart||position-blockStart>=block.size){
            val start=position/BLOCK*BLOCK
            val want=minOf(BLOCK,size-start).toInt()
            val next=io{client.readBytes(itemId,start,want,size).bytes}
            if(next.size!=want)throw IOException("Incomplete Jellyfin block")
            block=next;blockStart=start
        }
        val at=(position-blockStart).toInt()
        val n=minOf(length,block.size-at,remaining.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        System.arraycopy(block,at,target,offset,n)
        position+=n;remaining-=n
        bytesTransferred(n)
        return n
    }
    override fun getUri():Uri?=uri
    override fun close(){
        block=ByteArray(0)
        uri=null
        remaining=0
        if(opened){opened=false;transferEnded()}
    }
    companion object{private const val BLOCK=512*1024L}
}
